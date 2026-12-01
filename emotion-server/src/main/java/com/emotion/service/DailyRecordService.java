package com.emotion.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.emotion.dto.DailyRecordRequest;
import com.emotion.entity.DailyRecord;
import com.emotion.entity.MarketDaily;
import com.emotion.mapper.DailyRecordMapper;
import com.emotion.util.BoardScoreCalculator;
import com.emotion.util.CycleStageMachine;
import com.emotion.util.ScoreInputs;
import com.emotion.vo.ScoreDetailVO;
import com.emotion.util.ScoringTree;
import com.emotion.util.TemperatureCalculator;
import org.slf4j.Logger;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

@Service
public class DailyRecordService {

    private static final com.fasterxml.jackson.databind.ObjectMapper SCORE_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                    .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final Logger log = LoggerFactory.getLogger(DailyRecordService.class);

    /** 交易日历按北京时间切，JVM 默认时区不可信（前端用的是 UTC，两边会错位）。 */
    private static final ZoneId CN = ZoneId.of("Asia/Shanghai");

    private static LocalDate today() {
        return LocalDate.now(CN);
    }

    private final DailyRecordMapper dailyRecordMapper;
    private final ScoreContextService scoreContext;
    private final MarketDailyStore marketDailyStore;

    public DailyRecordService(DailyRecordMapper dailyRecordMapper, ScoreContextService scoreContext,
                              MarketDailyStore marketDailyStore) {
        this.dailyRecordMapper = dailyRecordMapper;
        this.scoreContext = scoreContext;
        this.marketDailyStore = marketDailyStore;
    }

    @Transactional
    public DailyRecord createOrUpdate(DailyRecordRequest req, Set<String> present) {
        LocalDate date = req.getTradeDate() != null ? req.getTradeDate() : today();

        // 客观九数与用户无关：先落全局 t_market_daily（七数空值守卫、涨跌家数看键在场），
        // 再落主观行。下面 scoreAndPlace 的 fillMarketDefaults 会把同一天刚落的客观值合并进 carrier。
        marketDailyStore.upsertForm(date, req, present);

        DailyRecord existing = rawByDate(date);
        DailyRecord record = existing != null ? existing : blank(date);

        copyFields(record, req, present);
        scoreAndPlace(date, record);

        save(date, record, existing);
        return record;
    }

    /**
     * 复盘 md 导入专用。刻意不走 {@link #createOrUpdate}：
     * {@code copyFields} 的守卫要么看值非 null、要么看 JSON 键在不在场，
     * 而 md 的「键没写」和「键写了空」是两回事——走它就没法表达「这一格我写了空 = 清掉」。
     *
     * <p>mutator 拿到的是<b>从库里读出来的整行</b>，只允许改它点名的那几个字段——
     * 「键没写 = 不动」因此天然成立。派生列一律 ALWAYS 策略，
     * 拿一个只带 id 的半行去 update 会把九个分一并洗成 NULL。
     */
    @Transactional
    public DailyRecord importManual(LocalDate date, Consumer<DailyRecord> mutator) {
        DailyRecord existing = rawByDate(date);
        DailyRecord record = existing != null ? existing : blank(date);

        mutator.accept(record);
        scoreAndPlace(date, record);

        save(date, record, existing);
        return record;
    }

    /**
     * 在一份<b>不落库</b>的副本上跑同一套打分。
     *
     * <p>为的是点确认之前就能看到「导入会把温度从 50.0 改成 52.9」——
     * 主线明确度是第 7 维，真的会动分子和分母，这个可见性是刻意的。
     */
    public DailyRecord scoredCopy(LocalDate date, DailyRecord base) {
        DailyRecord copy = new DailyRecord();
        BeanUtils.copyProperties(base, copy);
        scoreAndPlace(date, copy);
        return copy;
    }

    private void save(LocalDate date, DailyRecord record, DailyRecord existing) {
        if (existing == null) {
            record.setTradeDate(date);
            dailyRecordMapper.insert(record);
        } else {
            dailyRecordMapper.updateById(record);
        }
        dailyRecordMapper.archiveScore(record);
    }

    private DailyRecord blank(LocalDate date) {
        DailyRecord record = new DailyRecord();
        record.setTradeDate(date);
        return record;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * 只重算派生列（九维分、温度、阶段、段号），人工填的那十三项一个字都不动。
     *
     * <p>那天没有记录就返回 null：重算不是录入，凭空造一行会把"这天没复盘"显示成"这天什么都没发生"。
     */
    @Transactional
    public DailyRecord recalc(LocalDate date) {
        DailyRecord record = rawByDate(date);
        if (record == null) {
            return null;
        }
        scoreAndPlace(date, record);
        save(date, record, record);
        return record;
    }

    /**
     * 定时任务专用的录入：<b>只写客观数据</b>。
     *
     * <p>那天没有记录就补一行空壳（只有 trade_date；客观九数由 {@code fillMarketDefaults}
     * 从 t_market_daily 回填，五维/温度/阶段带交给引擎算），有记录就只重算派生列。
     * 十三项主观字段（主线/龙头/轮动/复盘笔记/明日计划/仓位/manual_*）与持仓台账一个字都不碰——
     * 那些归他人工维护，机器代填等于把「没判断」伪装成「判断过了」。
     *
     * <p>刻意不走 {@link #createOrUpdate}：那条路 {@code copyFields} 的 else 分支会把
     * {@code stage_overridden} 洗成 0，一个空请求打上去就抹掉了他改判过的标记。
     *
     * <p>改判过的阶段带按 {@link #importManual} 的同一套读法保住，机器算出来的 stage 盖不上去。
     *
     * @return true = 新建了一行；false = 本来就有（只重算）
     */
    @Transactional
    public boolean ensureObjectiveRecord(LocalDate date) {
        DailyRecord existing = rawByDate(date);
        DailyRecord record = existing != null ? existing : blank(date);

        scoreAndPlace(date, record);

        save(date, record, existing);
        return existing == null;
    }

    /** 按日期升序逐日重算：prevTemperature 读的是上一条，倒着跑会让前一天的温差取自一个还没更新的数。 */
    @Transactional
    public int recalcAll() {
        List<DailyRecord> all = dailyRecordMapper.selectList(
                new LambdaQueryWrapper<DailyRecord>()
                        .orderByAsc(DailyRecord::getTradeDate));
        for (DailyRecord record : all) {
            scoreAndPlace(record.getTradeDate(), record);
            save(record.getTradeDate(), record, record);
        }
        return all.size();
    }

    private void scoreAndPlace(LocalDate date, DailyRecord record) {
        String manualStage = Integer.valueOf(1).equals(record.getStageOverridden()) ? record.getStage() : null;
        // 客观九数已与用户隔离：打分前从全局 t_market_daily 回填 carrier 上还空着的客观字段。
        // carrier 上非空的（本次表单/md 刚提交的）保持不动——upsert 已先落库，两者本就是同一份值。
        fillMarketDefaults(record, date);

        // LIMIT 20 covers both the old 5-record window and the new 20-day turnover baseline.
        // LadderMetricsService reuses this list from ScoreContextService internally; keeping 20 here is harmless
        // for the legacy path (only reads the most recent).
        List<DailyRecord> recent = dailyRecordMapper.selectList(
                new LambdaQueryWrapper<DailyRecord>()
                        .lt(DailyRecord::getTradeDate, date)
                        .orderByDesc(DailyRecord::getTradeDate)
                        .last("LIMIT 20"));

        // 公开读数一次性装配：档位溢价 / 盘面三池 / 阵眼 / 监管 / 五维 metrics；人工 manual_* 叠在最后。
        ScoreInputs in = scoreContext.forDate(date, record);

        // 1) 旧 9 维引擎：仍写 score_height…theme / anchor_score / surv_* / sealed_home_rate 等展示列，
        //    以及临时的 total_score/temperature。Stage 7 前保留，之后随前端一起下线。
        TemperatureCalculator.calculate(record, recent, in);

        if (!recent.isEmpty()) {
            record.setPrevTemperature(recent.get(0).getTemperature());
        }

        // 2) 五维引擎：覆写 total_score / temperature / stage / scored_dims，并写入新增的
        //    score_market…anchor + signal_flags + forced_ebb。也就是说温度计读数的权威口径已切到五维。
        ScoringTree tree = in.getScoringTree() == null ? BoardScoreCalculator.builtinTree() : in.getScoringTree();
        BoardScoreCalculator.Result result = BoardScoreCalculator.evaluate(tree, in.getMetrics());
        applyFiveDimResult(record, result);
        ScoreDetailVO detail = detailOf(date, in, tree, result);
        detail.setScoredAt(java.time.LocalDateTime.now(CN));
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(SCORE_JSON.writeValueAsBytes(tree));
            StringBuilder version = new StringBuilder();
            for (byte b : digest) version.append(String.format("%02x", b & 0xff));
            detail.setModelVersion(version.toString());
            record.setScoreDetailJson(SCORE_JSON.writeValueAsString(detail));
            record.setScoreModelVersion(detail.getModelVersion());
            record.setScoredAt(detail.getScoredAt());
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("评分留档失败", e);
        }
        if (!isBlank(manualStage)) {
            record.setStage(manualStage);
        }
    }

    /**
     * 五维双层引擎：{@link ScoreContextService} 装配好的树 + metrics 交给 {@link BoardScoreCalculator} 纯函数求值，
     * 然后把 5 维分/总分/温度/信号/强制退潮/阶段带写回 record。旧 9 维展示列（score_height…theme、
     * anchor/surv/sealed_home…）不删，仍留着上一轮的值作历史留痕；只是不再参与总分。
     *
     * <p>prev_temperature 直接沿用 {@link #scoreAndPlace} 安排的上一条写入（已是五维口径），方向判定才不会拿
     * 旧 9 维温度对新 5 维温度。
     */
    static void applyFiveDimScore(DailyRecord record, ScoreInputs in) {
        ScoringTree tree = in.getScoringTree() != null ? in.getScoringTree() : BoardScoreCalculator.builtinTree();
        applyFiveDimResult(record, BoardScoreCalculator.evaluate(tree, in.getMetrics()));
    }

    private static void applyFiveDimResult(DailyRecord record, BoardScoreCalculator.Result r) {
        record.setScoreMarket(r.getDimScores().get("market"));
        record.setScoreThemeMain(r.getDimScores().get("theme_main"));
        record.setScoreBoard(r.getDimScores().get("board"));
        record.setScoreFirst(r.getDimScores().get("first"));
        // 2026-09-12 D5 融合：第 5 维 dimKey 由 anchor（龙头分工）换为 high（高位生态）。
        // 旧 score_anchor 列不再写新值（载体上有历史值就保留=留痕；新行自然为 NULL）。
        record.setScoreHigh(r.getDimScores().get("high"));
        record.setSignalFlags(r.getSignalFlags().isEmpty() ? null : String.join(",", r.getSignalFlags()));
        record.setForcedEbb(r.isForcedEbb() ? 1 : 0);
        record.setForcedEbbReason(r.getForcedEbbReason());

        BigDecimal total = r.getTotal();
        record.setScoredDims(r.getDimScores().size());
        record.setTotalScore(total == null ? null : total.setScale(0, RoundingMode.HALF_UP).intValue());
        record.setTemperature(total);

        // stage 仍然落 4 带（高潮/发酵/混沌/退潮）或 "退潮(强制)"；无 total 时空串，不给阶段。
        String stage = r.getStage();
        record.setStage(stage == null ? "" : stage);

        // 方向：与 prev_temperature 相比。>= +3 上升、<= -3 下降、其他横盘；无可比则空串。
        BigDecimal prev = record.getPrevTemperature();
        if (total == null || prev == null) {
            record.setStageDirection("");
        } else {
            BigDecimal delta = total.subtract(prev);
            if (delta.compareTo(new BigDecimal("3")) >= 0) {
                record.setStageDirection("上升");
            } else if (delta.compareTo(new BigDecimal("-3")) <= 0) {
                record.setStageDirection("下降");
            } else {
                record.setStageDirection("横盘");
            }
        }
    }

    /**
     * Stage 9 只读端点：给定日期现装 metrics + tree 走一遍引擎，返回整棵 eval 树 + 结构信号 + 原始读数快照。
     * 不写库；改一 sub 权重或一 ladder 阈值后刷新即可反映（真数据驱动）。
     */
    public ScoreDetailVO scoreDetail(LocalDate date) {
        String stored = dailyRecordMapper.currentScoreDetail(date);
        if (stored != null) {
            try {
                return SCORE_JSON.readValue(stored, ScoreDetailVO.class);
            } catch (java.io.IOException e) {
                log.warn("{} 评分留档无法读取", date, e);
            }
        }
        DailyRecord record = rawByDate(date);
        DailyRecord base = record != null ? record : blank(date);
        fillMarketDefaults(base, date);
        ScoreInputs in = scoreContext.forDate(date, base);
        ScoringTree tree = in.getScoringTree() == null ? BoardScoreCalculator.builtinTree() : in.getScoringTree();
        ScoreDetailVO detail = detailOf(date, in, tree, BoardScoreCalculator.evaluate(tree, in.getMetrics()));
        detail.setPreview(true);
        return detail;
    }

    public List<com.emotion.vo.ScoreHistoryItem> scoreHistory(LocalDate date) {
        return dailyRecordMapper.scoreHistory(date);
    }

    public ScoreDetailVO archivedScore(Long id) {
        String json = dailyRecordMapper.archivedScore(id);
        if (json == null) return null;
        try {
            return SCORE_JSON.readValue(json, ScoreDetailVO.class);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("评分历史无法读取", e);
        }
    }

    private static ScoreDetailVO detailOf(LocalDate date, ScoreInputs in, ScoringTree tree,
                                          BoardScoreCalculator.Result r) {
        ScoreDetailVO vo = new ScoreDetailVO();
        vo.setTradeDate(date);
        vo.setModelKey(tree.getModelKey());
        vo.setDims(r.getDimEvals());
        vo.setTotal(r.getTotal());
        vo.setSignalFlags(r.getSignalFlags());
        vo.setForcedEbb(r.isForcedEbb());
        vo.setForcedEbbReason(r.getForcedEbbReason());
        vo.setEcologyDivergence(r.getEcologyDivergence());
        vo.setEcologyDivergenceLabel(r.getEcologyDivergenceLabel());
        vo.setSource(in.getScoringTree() != null ? "DB" : "BUILTIN");
        if (in.getMetrics() != null) {
            vo.setMetrics(new java.util.LinkedHashMap<>(in.getMetrics()));
        }
        if (in.getMetricNotes() != null) {
            vo.setNotes(new java.util.ArrayList<>(in.getMetricNotes().values()));
        }
        return vo;
    }


    public DailyRecord getToday() {
        return mergeMarket(rawToday());
    }

    private DailyRecord rawToday() {
        return dailyRecordMapper.selectOne(
                new LambdaQueryWrapper<DailyRecord>()
                        .eq(DailyRecord::getTradeDate, today()));
    }

    /**
     * 某天的主观行（不含客观日表数据）。内部写链路用它判断"这天存没存过复盘"，
     * 不要用 {@link #viewByDate}：那个接口在没有主观行时会返回一个 id=null 的客观合成行。
     */
    public DailyRecord rawByDate(LocalDate date) {
        return dailyRecordMapper.selectOne(
                new LambdaQueryWrapper<DailyRecord>()
                        .eq(DailyRecord::getTradeDate, date));
    }

    /**
     * 读接口主力：当天主观行 + 全局客观九数合并。没有主观行时返回 null——
     * "这天没复盘"在历史/曲线/导出里仍按缺一天处理；只想看客观盘面用 {@link #viewByDate}。
     */
    public DailyRecord getByDate(LocalDate date) {
        return mergeMarket(rawByDate(date));
    }

    /**
     * 复盘页/五维明细用的视图：没有主观行但 t_market_daily 有这天的客观数据时，
     * 返回 id=null 的合成 carrier（前端据此走 create 路径保存主观内容）；两边都没有才是 null。
     */
    public DailyRecord viewByDate(LocalDate date) {
        DailyRecord row = rawByDate(date);
        MarketDaily market = marketDailyStore.getByDate(date);
        if (row == null && market == null) {
            return null;
        }
        DailyRecord view = row != null ? row : blank(date);
        mergeMarket(view, market);
        return view;
    }

    /**
     * 把 t_market_daily 当天的客观九数合并进出参 carrier（已在 carrier 上的非空值不覆盖）。
     * 读接口与打分前回填共用这一份映射，保证"客观只有一份真值"。
     */
    private DailyRecord mergeMarket(DailyRecord record) {
        if (record == null) {
            return null;
        }
        mergeMarket(record, marketDailyStore.getByDate(record.getTradeDate()));
        return record;
    }

    /** 打分前回填：只填 carrier 上还空着的客观格，本次请求刚提交的值（含显式清空）原样保留。 */
    private void fillMarketDefaults(DailyRecord record, LocalDate date) {
        if (record == null) {
            return;
        }
        mergeMarket(record, marketDailyStore.getByDate(date));
    }

    /**
     * 逐格 null 填充：永远不拿客观值覆盖 carrier 上已有的值。
     * 保存路径上 carrier 的客观格就是刚写进 t_market_daily 的那份；读路径上它们来自上一次合并。
     */
    private static void mergeMarket(DailyRecord r, MarketDaily m) {
        if (r == null || m == null) {
            return;
        }
        if (r.getMaxConsecutiveLimit() == null) r.setMaxConsecutiveLimit(m.getMaxConsecutiveLimit());
        if (r.getLimitUpCount() == null) r.setLimitUpCount(m.getLimitUpCount());
        if (r.getLimitDownCount() == null) r.setLimitDownCount(m.getLimitDownCount());
        if (r.getUpCount() == null) r.setUpCount(m.getUpCount());
        if (r.getDownCount() == null) r.setDownCount(m.getDownCount());
        if (r.getYesterdayLimitPremium() == null) r.setYesterdayLimitPremium(m.getYesterdayLimitPremium());
        if (r.getBrokenBoardRate() == null) r.setBrokenBoardRate(m.getBrokenBoardRate());
        if (r.getBigLossCount() == null) r.setBigLossCount(m.getBigLossCount());
        if (r.getTotalVolume() == null) r.setTotalVolume(m.getTotalVolume());
    }

    /** 批量合并，避免逐行查一次客观表。 */
    private List<DailyRecord> mergeMarketAll(List<DailyRecord> rows) {
        if (rows == null || rows.isEmpty()) {
            return rows;
        }
        List<LocalDate> dates = new java.util.ArrayList<>();
        for (DailyRecord r : rows) {
            if (r.getTradeDate() != null) {
                dates.add(r.getTradeDate());
            }
        }
        if (dates.isEmpty()) {
            return rows;
        }
        Map<LocalDate, MarketDaily> byDate = marketDailyStore.mapByDates(dates);
        for (DailyRecord r : rows) {
            mergeMarket(r, byDate.get(r.getTradeDate()));
        }
        return rows;
    }

    public List<DailyRecord> getRange(LocalDate start, LocalDate end) {
        return mergeMarketAll(dailyRecordMapper.selectList(
                new LambdaQueryWrapper<DailyRecord>()
                        .ge(DailyRecord::getTradeDate, start)
                        .le(DailyRecord::getTradeDate, end)
                        .orderByAsc(DailyRecord::getTradeDate)));
    }

    public List<DailyRecord> getLatest(int days) {
        return mergeMarketAll(dailyRecordMapper.selectList(
                new LambdaQueryWrapper<DailyRecord>()
                        .orderByDesc(DailyRecord::getTradeDate)
                        .last("LIMIT " + days)));
    }

    /**
     * 表单 → 这一行。三套语义，分界是列的更新策略：
     *
     * <p>① 上面那七格行情读数是空值守卫：发 null 和不发一样，都不动。
     *
     * <p>② 中间这十二格（涨跌家数、我的仓位、对照、八格 {@code manual_*}）列都是 ALWAYS 策略，
     * 所以<b>看的是键在不在场，不是值是不是 null</b>：在场就照发（发 null 是「这格我清回未填 /
     * 退回自动值」，那是真意图），不在场一个字都不动。这两种从 DTO 上分不出来——反序列化出来
     * 都是 null——所以键集合只能从原始 body 拿。少了这道守卫，页面上一删块，
     * md 导入存进去的涨跌家数就会在下一次「更新记录」时被半截请求洗成 NULL。
     *
     * <p>③ 下面那几串（主线 / 龙头 / 轮动 / 明日计划 / 复盘笔记）是 md 导入作者的地盘，
     * 保持空值守卫：页面不发这个键 = 不动它已经写进去的值。
     */
    static void copyFields(DailyRecord record, DailyRecordRequest req, Set<String> present) {
        if (req.getMaxConsecutiveLimit() != null) record.setMaxConsecutiveLimit(req.getMaxConsecutiveLimit());
        if (req.getLimitUpCount() != null) record.setLimitUpCount(req.getLimitUpCount());
        if (req.getLimitDownCount() != null) record.setLimitDownCount(req.getLimitDownCount());
        if (req.getYesterdayLimitPremium() != null) record.setYesterdayLimitPremium(req.getYesterdayLimitPremium());
        if (req.getBrokenBoardRate() != null) record.setBrokenBoardRate(req.getBrokenBoardRate());
        if (req.getBigLossCount() != null) record.setBigLossCount(req.getBigLossCount());
        if (req.getTotalVolume() != null) record.setTotalVolume(req.getTotalVolume());
        if (req.getScoreTheme() != null) record.setScoreTheme(req.getScoreTheme());

        if (present.contains("upCount")) record.setUpCount(req.getUpCount());
        if (present.contains("downCount")) record.setDownCount(req.getDownCount());
        if (present.contains("myPositionPct")) record.setMyPositionPct(req.getMyPositionPct());
        if (present.contains("compareNote")) {
            record.setCompareNote(isBlank(req.getCompareNote()) ? null : req.getCompareNote());
        }
        if (present.contains("manualSealedHomeRate")) record.setManualSealedHomeRate(req.getManualSealedHomeRate());
        if (present.contains("manualResealRate")) record.setManualResealRate(req.getManualResealRate());
        if (present.contains("manualPremiumLowPct")) record.setManualPremiumLowPct(req.getManualPremiumLowPct());
        if (present.contains("manualPremiumMidPct")) record.setManualPremiumMidPct(req.getManualPremiumMidPct());
        if (present.contains("manualPremiumHighPct")) record.setManualPremiumHighPct(req.getManualPremiumHighPct());
        if (present.contains("manualAnchorScore")) record.setManualAnchorScore(req.getManualAnchorScore());
        if (present.contains("manualSurvCount")) record.setManualSurvCount(req.getManualSurvCount());
        if (present.contains("manualSurvPremium")) record.setManualSurvPremium(req.getManualSurvPremium());
        if (present.contains("manualSectorLimitUpCount")) record.setManualSectorLimitUpCount(req.getManualSectorLimitUpCount());
        if (present.contains("manualLadderCompleteScore")) record.setManualLadderCompleteScore(req.getManualLadderCompleteScore());
        if (present.contains("manualSectorPremiumPct")) record.setManualSectorPremiumPct(req.getManualSectorPremiumPct());
        if (present.contains("manualThemePersistenceDays")) record.setManualThemePersistenceDays(req.getManualThemePersistenceDays());
        if (present.contains("manualTopHighTurnoverPct")) record.setManualTopHighTurnoverPct(req.getManualTopHighTurnoverPct());
        if (present.contains("manualFirstPremiumPct")) record.setManualFirstPremiumPct(req.getManualFirstPremiumPct());
        if (present.contains("manualFirstSealedRate")) record.setManualFirstSealedRate(req.getManualFirstSealedRate());
        if (present.contains("manualTopHighBreak")) record.setManualTopHighBreak(req.getManualTopHighBreak());
        if (present.contains("manualAnchorSupervisionDiscount")) record.setManualAnchorSupervisionDiscount(req.getManualAnchorSupervisionDiscount());
        // 旧两市口径人工列：仅存档兼容，不再参与 D2 打分（成交额聚集度固定涨停股口径自动值）。
        if (present.contains("manualAmountGatherPct")) record.setManualAmountGatherPct(req.getManualAmountGatherPct());

        if (req.getMainTheme() != null) record.setMainTheme(req.getMainTheme());
        if (req.getLeadingStock() != null) record.setLeadingStock(req.getLeadingStock());
        if (req.getLeadingStockStatus() != null) record.setLeadingStockStatus(req.getLeadingStockStatus());
        if (req.getMidCapStock() != null) record.setMidCapStock(req.getMidCapStock());

        if (req.getRotationNote() != null) record.setRotationNote(req.getRotationNote());
        if (req.getReviewNote() != null) record.setReviewNote(req.getReviewNote());
        if (req.getTomorrowPlan() != null) record.setTomorrowPlan(req.getTomorrowPlan());

        if (!present.contains("stageOverridden")) return;
        if (Integer.valueOf(1).equals(req.getStageOverridden()) && !isBlank(req.getStage())) {
            record.setStage(req.getStage());
            record.setStageOverridden(1);
        } else {
            record.setStageOverridden(0);
        }
    }
}

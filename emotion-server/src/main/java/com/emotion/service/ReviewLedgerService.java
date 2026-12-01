package com.emotion.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.emotion.dto.PositionRequest;
import com.emotion.dto.PositionMoveRequest;
import com.emotion.exception.BizException;
import com.emotion.vo.PositionEditorVO;
import org.springframework.beans.BeanUtils;
import org.springframework.transaction.annotation.Transactional;
import com.emotion.dto.PredictionRequest;
import com.emotion.entity.Position;
import com.emotion.entity.Prediction;
import com.emotion.entity.Stock;
import com.emotion.entity.MarketStock;
import com.emotion.mapper.StockMapper;
import com.emotion.mapper.MarketStockMapper;
import com.emotion.util.ReviewImportParser;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 复盘页那两张内联台账的写入口：持仓、预判与对答案。
 *
 * <p><b>和 md 导入同一个原语</b>——落库仍然走 {@code PositionStore} / {@code PredictionStore} 的
 * {@code replaceForDate}，这里只多做两件事：校验、以及把"这天就这几行"讲清楚。
 * 开第二个写入口真正的风险不是有两个入口，是两个入口语义不同；这里语义完全相同。
 *
 * <p>校验一律<b>一次抛全</b>：五行的台账里两处坏行，页面要一次看到两行怎么说，
 * 而不是改一个、存一次、再看到下一个。
 */
@Service
public class ReviewLedgerService {

    private static final Pattern CODE = Pattern.compile("\\d{6}");
    /** 库里价格列是 DECIMAL(10,2)，多出来的小数位MySQL也会抹掉，那就由服务端先抹。 */
    private static final int MONEY_SCALE = 2;
    /** 复盘页的表两种 kind 一起编辑、一起存，所以两批一起重写——空表也要重写，才清得干净。 */
    private static final Set<String> BOTH_KINDS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(Prediction.KIND_PLAN, Prediction.KIND_ANSWER)));

    private final PositionStore positionStore;
    private final PredictionStore predictionStore;
    private final StockMapper stockMapper;
    private final MarketStockMapper marketStockMapper;
    private final IndustryClassifyService industryClassifyService;

    public ReviewLedgerService(PositionStore positionStore,
                               PredictionStore predictionStore,
                               StockMapper stockMapper,
                               MarketStockMapper marketStockMapper,
                               IndustryClassifyService industryClassifyService) {
        this.positionStore = positionStore;
        this.predictionStore = predictionStore;
        this.stockMapper = stockMapper;
        this.marketStockMapper = marketStockMapper;
        this.industryClassifyService = industryClassifyService;
    }

    /**
     * 整日替换当天持仓。空表 = "这天清仓了、一行都不剩"——这条是 md 路径走不通的
     * （解析器拒收空的 {@code 持仓:} 键，见 {@code ReviewImportParser:330} 那段），只有这个入口做得到。
     *
     * @return 落库行数
     */
    public int savePositions(Long userId, LocalDate date, List<PositionRequest> rows) {
        List<PositionRequest> incoming = rows == null ? new ArrayList<PositionRequest>() : rows;
        List<String> errors = new ArrayList<>();
        Map<String, String> names = resolveNames(incoming, errors);

        List<Position> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < incoming.size(); i++) {
            PositionRequest r = incoming.get(i);
            if (r == null || blankPosition(r)) {
                continue;
            }
            String at = "第 " + (i + 1) + " 行 ";
            String code = trim(r.getStockCode());
            if (!CODE.matcher(code).matches()) {
                errors.add(at + "代码要是 6 位数字，收到：" + code);
                continue;
            }
            if (!names.containsKey(code)) {
                errors.add(at + "代码 " + code + " 不在 A股代码表里，请从搜索结果里选一只");
                continue;
            }
            if (!seen.add(code)) {
                errors.add(at + "代码 " + code + " 这一批里已经列过一次");
                continue;
            }
            Position p = new Position();
            p.setUserId(userId);
            p.setTradeDate(date);
            p.setStockCode(code);
            p.setStockName(names.get(code));
            p.setCostPrice(money(errors, at, "成本", r.getCostPrice()));
            p.setCurrentPrice(money(errors, at, "现价", r.getCurrentPrice()));
            p.setQuantity(qty(errors, at, r.getQuantity()));
            // 卖价/卖量：宁缺毋滥。留空就是没填，服务端不用收盘价顶替（见 fillClosePrice 里那段说明）。
            BigDecimal sellPrice = money(errors, at, "卖价", r.getSellPrice());
            Integer sellQty = qty(errors, at, r.getSellQty());
            p.setSellPrice(sellPrice);
            p.setSellQty(sellQty);
            if (sellQty != null && r.getQuantity() != null && r.getQuantity() > 0
                    && sellQty > r.getQuantity()) {
                // 报错就到此为止：errors 非空会让整批保存被拒（见本方法末尾），
                // 不把两个字段悄悄置空再存——那等于把用户填的东西吞了还不吭声。
                errors.add(at + "卖出股数 " + sellQty + " 比这一行填的持仓 " + r.getQuantity()
                        + " 还多：减仓只填卖掉的那部分，整批保存已拒绝");
            }
            p.setFloatPct(r.getFloatPct() != null
                    ? round(r.getFloatPct()) : floatPctOf(p.getCostPrice(), p.getCurrentPrice()));
            p.setAction(emptyToNull(r.getAction()));
            p.setPlannedAction(emptyToNull(r.getPlannedAction()));
            String discipline = trim(r.getDiscipline());
            if (!discipline.isEmpty() && !ReviewImportParser.DISCIPLINE.contains(discipline)) {
                errors.add(at + "纪律只能是 遵守/违约/待执行，收到：" + discipline);
                continue;
            }
            p.setDiscipline(discipline.isEmpty() ? null : discipline);
            p.setIndustry(emptyToNull(r.getIndustry()));
            p.setBoardNum(r.getBoardNum());
            String status = trim(r.getStatus());
            if (!status.isEmpty() && !"持仓中".equals(status) && !"今日清仓".equals(status)) {
                errors.add(at + "状态只能是 持仓中/今日清仓，收到：" + status);
                continue;
            }
            p.setStatus(status.isEmpty() ? null : status);
            p.setDelayDays(r.getDelayDays());
            p.setDisciplineScore(rangeScore(errors, at, "纪律分", r.getDisciplineScore()));
            p.setNextDayPlan(emptyToNull(r.getNextDayPlan()));
            p.setPlanOpen(emptyToNull(r.getPlanOpen()));
            p.setPlanBreak(emptyToNull(r.getPlanBreak()));
            p.setPlanLow(emptyToNull(r.getPlanLow()));
            p.setPlanFall(emptyToNull(r.getPlanFall()));
            // executed：前端可不传（默认0=待裁决）；显式传1视为已标记执行
            p.setExecuted(r.getExecuted() == null ? 0 : (r.getExecuted() == 1 ? 1 : 0));
            p.setActualAction(emptyToNull(r.getActualAction()));
            out.add(p);
        }
        throwIfAny(errors);
        return positionStore.replaceForDate(userId, date, out);
    }

    public PositionEditorVO positionEditor(Long userId, LocalDate date) {
        List<Position> rows = positionStore.read(userId, date);
        String revision = PositionStore.revision(rows);
        backfill(rows);
        deriveRealized(userId, rows);
        return new PositionEditorVO(rows, revision);
    }

    @Transactional
    public PositionEditorVO replacePositionEditor(Long userId, LocalDate date,
                                                   List<PositionRequest> rows, String revision) {
        positionStore.lockOwner(userId);
        List<Position> previous = positionStore.checkedRows(userId, date, revision);
        savePositions(userId, date, rows);
        return new PositionEditorVO(previous, PositionStore.revision(positionStore.read(userId, date)));
    }

    @Transactional
    public int recordExits(Long userId, PositionMoveRequest req) {
        LocalDate source = req.getSourceDate();
        LocalDate sell = req.getSellDate();
        if (source == null || sell == null || sell.isBefore(source)
                || sell.isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai")))
                || req.getExits() == null || req.getExits().isEmpty()) {
            throw new BizException("请核对持仓日期、卖出日期和清仓行");
        }
        positionStore.lockOwner(userId);
        List<Position> sourceRows = positionStore.checkedRows(userId, source, req.getSourceRevision());
        Map<String, PositionRequest> target = new LinkedHashMap<>();
        List<Position> existing = source.equals(sell) ? sourceRows : positionStore.read(userId, sell);
        for (Position row : existing) {
            target.put(row.getStockCode(), requestFrom(row));
        }
        Map<String, Position> sourceByCode = new HashMap<>();
        for (Position row : sourceRows) {
            sourceByCode.put(row.getStockCode(), row);
        }
        Set<String> moved = new HashSet<>();
        for (PositionRequest exit : req.getExits()) {
            String code = exit == null ? null : exit.getStockCode();
            Position old = sourceByCode.get(code);
            if (old == null || "今日清仓".equals(old.getStatus()) || !moved.add(code)) {
                throw new BizException("清仓标的在原快照中无有效持仓或重复");
            }
            PositionRequest row = target.get(code);
            if (row == null) {
                row = requestFrom(old);
                row.setExecuted(0);
                row.setActualAction(null);
                row.setNextDayPlan(null);
                row.setPlanOpen(null);
                row.setPlanBreak(null);
                row.setPlanLow(null);
                row.setPlanFall(null);
            }
            if (exit.getSellQty() != null && row.getQuantity() != null && row.getQuantity() > 0
                    && exit.getSellQty() < row.getQuantity()) {
                throw new BizException("清仓卖出量须等于持仓股数，减仓请保留持仓状态");
            }
            row.setStatus("今日清仓");
            row.setSellPrice(exit.getSellPrice());
            row.setSellQty(exit.getSellQty());
            if (exit.getDelayDays() != null) row.setDelayDays(exit.getDelayDays());
            if (exit.getDisciplineScore() != null) row.setDisciplineScore(exit.getDisciplineScore());
            if (exit.getDiscipline() != null) row.setDiscipline(exit.getDiscipline());
            target.put(code, row);
        }
        if (!source.equals(sell) && req.getSourceRows() != null) {
            savePositions(userId, source, req.getSourceRows());
        }
        return savePositions(userId, sell, new ArrayList<>(target.values()));
    }

    private static PositionRequest requestFrom(Position row) {
        PositionRequest out = new PositionRequest();
        BeanUtils.copyProperties(row, out);
        return out;
    }

    /** 读取某日持仓台账（含三段式扩展列 + 次日决策分档/外溢列），日期切换时前端回填编辑表。 */
    public List<Position> readPositions(Long userId, LocalDate date) {
        List<Position> rows = positionStore.read(userId, date);
        backfill(rows);
        deriveRealized(userId, rows);
        return rows;
    }

    /** 跨日/跨行回填：按每行各自 tradeDate 走 {@link #fillClosePrice}（单日行数少，直接复用）。 */
    private void backfill(List<Position> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Map<LocalDate, List<Position>> byDate = new HashMap<>();
        for (Position p : rows) {
            LocalDate d = p.getTradeDate();
            if (d == null) {
                continue;
            }
            byDate.computeIfAbsent(d, k -> new ArrayList<>()).add(p);
        }
        for (Map.Entry<LocalDate, List<Position>> e : byDate.entrySet()) {
            fillClosePrice(e.getKey(), e.getValue());
        }
    }

    /**
     * 现价/行业/板数为空时自动回填（方案 P1：现价自动取行情，不手填；行业/板数同理不让页面留白）。
     *
     * <p>这里<b>只补 current_price，绝不顺手补 sell_price</b>：收盘价不是成交价。
     * 优先取当日涨停池行——industry 与连板数都是当日口径；池里没有（非涨停股）则行业走全市场字典。 */
    private void fillClosePrice(LocalDate date, List<Position> rows) {
        if (rows.isEmpty()) {
            return;
        }
        for (Position p : rows) {
            if (p.getStockCode() == null || p.getStockCode().isEmpty()) {
                continue;
            }
            boolean needPrice = p.getCurrentPrice() == null;
            boolean needIndustry = p.getIndustry() == null || p.getIndustry().isEmpty();
            boolean needBoard = p.getBoardNum() == null;
            if (!needPrice && !needIndustry && !needBoard) {
                continue;
            }
            // t_market_stock 一天一行池内记录，同一只股可能出现在涨停/炸板池；涨停池行信息最全
            List<MarketStock> hits = marketStockMapper.selectList(new LambdaQueryWrapper<MarketStock>()
                    .eq(MarketStock::getTradeDate, date)
                    .eq(MarketStock::getCode, p.getStockCode())
                    .eq(MarketStock::getPool, MarketStock.POOL_LIMIT_UP)
                    .last("LIMIT 1"));
            if (hits.isEmpty() && needPrice) {
                // 非涨停股没有涨停池行，退而取任一池行补收盘价
                hits = marketStockMapper.selectList(new LambdaQueryWrapper<MarketStock>()
                        .eq(MarketStock::getTradeDate, date)
                        .eq(MarketStock::getCode, p.getStockCode())
                        .last("LIMIT 1"));
            }
            MarketStock ms = hits.isEmpty() ? null : hits.get(0);
            if (ms != null && needPrice && ms.getClosePrice() != null) {
                BigDecimal close = ms.getClosePrice();
                p.setCurrentPrice(close);
                // 顺带补算浮动%（原 Supplier 语义：手记值是 final，这里只在确实有空档时反推）
                if (p.getFloatPct() == null) {
                    p.setFloatPct(floatPctOf(p.getCostPrice(), close));
                }
            }
            if (needIndustry) {
                String ind = ms != null && ms.getIndustry() != null ? ms.getIndustry() : null;
                if (ind == null || ind.isEmpty()) {
                    ind = industryClassifyService.of(p.getStockCode());
                }
                if (ind != null && !ind.isEmpty()) {
                    p.setIndustry(ind);
                }
            }
            if (needBoard && ms != null && ms.getConsecutive() != null) {
                p.setBoardNum(ms.getConsecutive());
            }
        }
    }

    /** 最近待裁决持仓（外溢点①：仪表盘「待裁决」卡）。 */
    public Position latestPendingPosition(Long userId, LocalDate beforeOrEqual) {
        Position p = positionStore.latestPending(userId, beforeOrEqual);
        if (p != null) {
            backfill(Collections.singletonList(p));
        }
        return p;
    }

    /** 次日页顶部「昨日遗留决策」：最近一批未执行决策。 */
    public List<Position> pendingPositions(Long userId, LocalDate beforeOrEqual, int limit) {
        List<Position> rows = positionStore.pendingList(userId, beforeOrEqual, limit);
        backfill(rows);
        return rows;
    }

    /**
     * 仪表盘「最近已裁决」痕迹行：已标记执行并回填了实际动作的最近 N 条。
     *
     * <p>刻意不 {@link #backfill}：痕迹行只显示名称、实际动作与决策日，
     * 行情/行业/板数那几次回填在这里是白跑的。
     */
    public List<Position> executedPositions(Long userId, int limit) {
        return positionStore.executedList(userId, limit);
    }

    /**
     * 跨日全量台账（持仓与台账页）：days 缺省=365 自然日，0=不限。
     * 行是各日快照原样返回，按标的聚合生命周期/纪律统计放在页面做——
     * 聚合口径跟着页面改时不用每次都动接口。
     * 多日混合，行情/行业/板数回填按每行各自的 tradeDate 做。
     */
    public List<Position> allPositions(Long userId, Integer days) {
        List<Position> rows = positionStore.readAll(userId, days);
        backfill(rows);
        deriveRealized(userId, rows);
        return rows;
    }

    /** 单日取数时按标的查「上一快照成本」的次数上限——超出就只认本行成本，避免 N+1 拖垮接口。 */

    /**
     * 读取期派生 {@code basisCost} / {@code realizedPct}，两个字段都不落库。
     *
     * <p>为什么要有它：清仓行是<b>新的一行</b>，录的人往往只填股数不重填成本（成本留在上一天的
     * 持仓中行上），于是「以什么价了结、赚了多少」这件事在台账里算不出来。这里按标的把最近一条
     * 有成本的快照当基准补上——<b>只补这一次</b>，库里那列仍然是空的，不篡改你手记的口径。
     *
     * <p>不兜底：没有卖价就没有已实现，缺成本基准也没有，一律留 NULL 让页面显示「—」。
     * 拿收盘价当成交价、或按 0 收益混进统计，都是把「不知道」写成「知道」。
     *
     * <p>入参按 tradeDate 升序（{@code read} / {@code readAll} 都这么排），所以正着走一遍就能拿到
     * 「本行之前最近的成本」；窗口里没有更早的（首日即清仓）才回库查一次。
     */
    public void deriveRealized(Long userId, List<Position> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Map<String, BigDecimal> lastCost = new HashMap<>();
        Map<LocalDate, Set<String>> lookups = new HashMap<>();
        Set<String> seenCostOrClose = new HashSet<>();
        for (Position p : rows) {
            String code = p.getStockCode();
            if (p.getCostPrice() != null) seenCostOrClose.add(code);
            if (p.getSellPrice() != null && seenCostOrClose.add(code)) {
                lookups.computeIfAbsent(p.getTradeDate(), date -> new HashSet<>()).add(code);
            }
            if ("今日清仓".equals(p.getStatus())) seenCostOrClose.add(code);
        }
        for (Map.Entry<LocalDate, Set<String>> e : lookups.entrySet()) {
            lastCost.putAll(positionStore.previousCosts(userId, e.getKey(), e.getValue()));
        }
        for (Position p : rows) {
            String code = p.getStockCode();
            if (p.getCostPrice() != null) lastCost.put(code, p.getCostPrice());
            if (p.getSellPrice() != null) {
                BigDecimal basis = lastCost.get(code);
                p.setBasisCost(basis);
                p.setRealizedPct(realizedPctOf(basis, p.getSellPrice()));
            }
            if ("今日清仓".equals(p.getStatus())) lastCost.remove(code);
        }
    }

    /** 已实现% = (卖价 - 成本基准) / 成本基准；任一侧缺数或成本非正都回 NULL，不猜。 */
    static BigDecimal realizedPctOf(BigDecimal basisCost, BigDecimal sellPrice) {
        if (basisCost == null || sellPrice == null || basisCost.signum() <= 0) {
            return null;
        }
        return sellPrice.subtract(basisCost)
                .multiply(BigDecimal.valueOf(100))
                .divide(basisCost, MONEY_SCALE, RoundingMode.HALF_UP);
    }

    /** 标记某持仓已执行，闭环：回填真实动作，executed 置 1。 */
    public boolean markPositionExecuted(Long userId, Long positionId, String actualAction) {
        String action = emptyToNull(actualAction);
        if (action == null) throw new BizException("请填写实际动作");
        if (!positionStore.markExecuted(userId, positionId, action)) {
            throw new BizException("台账已被更新，请刷新后再裁决");
        }
        return true;
    }

    /**
     * 整日替换当天的预判与对答案，<b>两种 kind 一起换</b>（见 {@link #BOTH_KINDS}）。
     * 所以前端必须把两批一起发回来——只发 PLAN 会把 ANSWER 一起清掉，这是这个端点唯一的口径。
     *
     * <p>预判不是台账：它进分、进复盘文档，全平台共享一份，改它的权限由写门槛统一挡。
     *
     * @return 落库行数
     */
    public int savePredictions(LocalDate date, List<PredictionRequest> rows) {
        List<PredictionRequest> incoming = rows == null ? new ArrayList<PredictionRequest>() : rows;
        List<String> errors = new ArrayList<>();
        List<Prediction> out = new ArrayList<>();
        Map<String, Set<String>> seenByKind = new HashMap<>();
        for (int i = 0; i < incoming.size(); i++) {
            PredictionRequest r = incoming.get(i);
            if (r == null || blankPrediction(r)) {
                continue;
            }
            String at = "第 " + (i + 1) + " 行 ";
            String kind = trim(r.getKind());
            boolean plan = Prediction.KIND_PLAN.equals(kind);
            boolean answer = Prediction.KIND_ANSWER.equals(kind);
            if (!plan && !answer) {
                errors.add(at + "kind 只能是 PLAN/ANSWER，收到：" + kind);
                continue;
            }
            String name = trim(r.getName());
            if (name.isEmpty()) {
                errors.add(at + "路径名必填：次日对答案靠这个名字回填，没名就接不上");
                continue;
            }
            if (!seenByKind.computeIfAbsent(kind, k -> new HashSet<>()).add(name)) {
                errors.add(at + "路径名「" + name + "」这一批里已经有一次，同名两条对答案会撞车");
                continue;
            }
            Prediction p = new Prediction();
            p.setTradeDate(date);
            p.setKind(kind);
            p.setName(name);
            if (plan) {
                if (r.getProb() == null) {
                    errors.add(at + "概率必填：三路径的概率加起来要能看出你留没留意外");
                    continue;
                }
                if (r.getProb() < 0 || r.getProb() > 100) {
                    errors.add(at + "概率是 0-100 的百分数，收到：" + r.getProb());
                    continue;
                }
                p.setProb(r.getProb());
                p.setConditionText(emptyToNull(r.getConditionText()));
            } else {
                String result = trim(r.getResult());
                if (!ReviewImportParser.ANSWER_RESULT.contains(result)) {
                    errors.add(at + "结果只能是 命中/落空/部分/违约，收到：" + result);
                    continue;
                }
                p.setResult(result);
                p.setResultNote(emptyToNull(r.getResultNote()));
            }
            out.add(p);
        }
        throwIfAny(errors);
        return predictionStore.replaceForDate(date, out, BOTH_KINDS);
    }

    /** 代码只查一次，名字以 t_stock 为准——和导入器同一个规矩，两页不该给出两个名。 */
    private Map<String, String> resolveNames(List<PositionRequest> rows, List<String> errors) {
        Set<String> codes = new LinkedHashSet<>();
        for (PositionRequest r : rows) {
            if (r != null && CODE.matcher(trim(r.getStockCode())).matches()) {
                codes.add(trim(r.getStockCode()));
            }
        }
        Map<String, String> names = new HashMap<>();
        if (codes.isEmpty()) {
            return names;
        }
        for (Stock s : stockMapper.selectList(new LambdaQueryWrapper<Stock>()
                .in(Stock::getCode, codes))) {
            names.put(s.getCode(), s.getName());
        }
        return names;
    }

    /**
     * 股数：要么不填（NULL，该行不进金额类汇总），要么是个正整数。
     * 0 不收——它表示「一股没买」，和「不知道买了多少」不是一回事，混在一起市值会平白少一块。
     */
    private static Integer qty(List<String> errors, String at, Integer value) {
        if (value == null) {
            return null;
        }
        if (value <= 0) {
            errors.add(at + "股数要是正整数，收到：" + value);
            return null;
        }
        if (value > 100000000) {
            errors.add(at + "股数大得离谱，收到：" + value + "（上限 1 亿）");
            return null;
        }
        return value;
    }

    private static BigDecimal money(List<String> errors, String at, String label, BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.signum() < 0) {
            errors.add(at + label + "不能是负数：" + value.toPlainString());
            return null;
        }
        return round(value);
    }

    /** 手记值优先，只有留空才由成本/现价反推——你记的可能是含费后的数。 */
    static BigDecimal floatPctOf(BigDecimal cost, BigDecimal current) {
        if (cost == null || current == null || cost.signum() <= 0) {
            return null;
        }
        return current.subtract(cost)
                .multiply(BigDecimal.valueOf(100))
                .divide(cost, MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal round(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private static void throwIfAny(List<String> errors) {
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("；", errors));
        }
    }

    /** 纪律评分校验：0-100 整数，越界或负数告警。 */
    private static Integer rangeScore(List<String> errors, String at, String label, Integer value) {
        if (value == null) {
            return null;
        }
        if (value < 0 || value > 100) {
            errors.add(at + label + "要在 0-100 之间，收到：" + value);
            return null;
        }
        return value;
    }

    private static boolean blankPosition(PositionRequest r) {
        return trim(r.getStockCode()).isEmpty() && trim(r.getAction()).isEmpty()
                && r.getSellPrice() == null && r.getSellQty() == null
                && trim(r.getPlannedAction()).isEmpty() && trim(r.getDiscipline()).isEmpty()
                && r.getCostPrice() == null && r.getCurrentPrice() == null && r.getFloatPct() == null;
    }

    private static boolean blankPrediction(PredictionRequest r) {
        return trim(r.getKind()).isEmpty() && trim(r.getName()).isEmpty() && r.getProb() == null
                && trim(r.getConditionText()).isEmpty() && trim(r.getResult()).isEmpty()
                && trim(r.getResultNote()).isEmpty();
    }

    private static String trim(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String emptyToNull(String raw) {
        String v = trim(raw);
        return v.isEmpty() ? null : v;
    }
}

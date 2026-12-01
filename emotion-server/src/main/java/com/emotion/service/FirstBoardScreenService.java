package com.emotion.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.emotion.entity.FirstBoardScreen;
import com.emotion.entity.MarketStock;
import com.emotion.entity.StockConcept;
import com.emotion.entity.Stock;
import com.emotion.mapper.StockMapper;
import com.emotion.vo.FirstBoardScreenState;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.emotion.exception.BizException;
import com.emotion.mapper.FirstBoardScreenMapper;
import com.emotion.mapper.MarketStockMapper;
import com.emotion.mapper.StockConceptMapper;
import com.emotion.market.TencentClient;
import com.emotion.market.TencentClient.DayBar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 首板筛选器：当天涨停的首板里，哪些<b>站上 250 日均线</b>。
 *
 * <p>判据只剩这一条。它原来还叠着「自己的通达信概念在当日连板天梯里一个都没有」，
 * 2026-10-30 他去了这一条：题材现在<b>不淘汰</b>，改成给同一批通过者<b>排先后</b>——
 * 档① 整个天梯里没有它的任何一个题材、档② 题材撞上了天梯且与当日<strong>最高板</strong>同一口、
 * 档③ 其余（档内比封单强度）。档位随判定一起落 {@code theme_tier}，见迁移 {@code V48}：
 * D9 的首板名额帽（默认 3）是在档位之后才截断的，所以<strong>这一档决定哪 3 只进池</strong>。
 * 题材三列（{@code concepts}／{@code overlap_count}／{@code ladder_concepts}）照写，界面照读。
 *
 * <p>题材口径仍按他定的走通达信<b>概念板块</b>（{@code t_stock_concept}，V33 那份种子），
 * 不是引擎分组用的二级行业：一只票常挂 1~11 个概念。
 *
 * <p>天梯 = 当日涨停池 {@code consecutive>=2}（与 {@code TiantiService} 铺层的口径同一把尺，
 * 那里层是从当日最高板铺到 2 板）。
 *
 * <p><b>取数成本随这条闸一起没了，要说清</b>：原先「先算便宜的、后算贵的」，只有题材空白者
 * 才去打上游，一天个位数往返；现在每只首板都要一年日 K，一趟就是几十次。
 * {@code DailyBarService} 把拉到的都落库、带保鲜期，所以这是<b>一次性</b>成本——
 * 同一只票保鲜期内再判走库；但整年区间回补的头一遍会明显比原来长。
 */
@Service
public class FirstBoardScreenService {

    private static final Logger log = LoggerFactory.getLogger(FirstBoardScreenService.class);

    /** 年线根数：含当日那根收盘。 */
    static final int ANNUAL_LINE_BARS = 250;
    /**
     * 取日 K 往前给的自然日：250 个交易日约 375 个自然日，余量留给停牌与长假。
     * 给少了会让一只停牌不多的票判成「没有年线」，那是判据错了而不是数据缺。
     */
    private static final int LOOKBACK_DAYS = 400;
    /** 复权底对账的容差：千分之五以内算同一个价。见 {@link #fqBaseMismatch}。 */
    private static final BigDecimal FQ_TOLERANCE = new BigDecimal("0.005");

    private final MarketStockMapper marketStockMapper;
    private final StockConceptMapper stockConceptMapper;
    private final FirstBoardScreenMapper screenMapper;
    private final DailyBarService dailyBarService;
    private final IndustryClassifyService industryClassify;
    private final ExecutorService executor;
    private final StockMapper stockMapper;
    private final TransactionTemplate transaction;

    /** 同一时刻只放一个区间回补在跑。见 {@link #startBackfill}。 */
    private final AtomicBoolean backfilling = new AtomicBoolean(false);

    public FirstBoardScreenService(MarketStockMapper marketStockMapper,
                                   StockConceptMapper stockConceptMapper,
                                   FirstBoardScreenMapper screenMapper,
                                   DailyBarService dailyBarService,
                                   IndustryClassifyService industryClassify,
                                   @Qualifier("marketOrchestrator") ExecutorService executor,
                                   StockMapper stockMapper, PlatformTransactionManager txManager) {
        this.marketStockMapper = marketStockMapper;
        this.stockConceptMapper = stockConceptMapper;
        this.screenMapper = screenMapper;
        this.dailyBarService = dailyBarService;
        this.industryClassify = industryClassify;
        this.executor = executor;
        this.stockMapper = stockMapper;
        this.transaction = new TransactionTemplate(txManager);
    }

    /**
     * 判一天并整日替换落库。当天涨停池没落库时<b>直接返回空、一个字都不写</b>：
     * 清掉旧行会被界面读成「今天判定过、一只都没过」，那是假答案。
     */
    public List<FirstBoardScreen> screen(LocalDate date) {
        Integer pool = marketStockMapper.poolBatchStatus(date);
        boolean historical = date.isBefore(LocalDate.now(TradingCalendar.ZONE));
        if (!Integer.valueOf(1).equals(pool) && !(pool == null && historical && marketStockMapper.hasLegacyQuoteRows(date))) {
            screenMapper.mark(date, "WAITING_POOLS", 0, 0, false);
            return list(date);
        }
        List<MarketStock> zt = listPool(date, MarketStock.POOL_LIMIT_UP);
        if (zt.isEmpty()) {
            replace(date, Collections.emptyList());
            return new ArrayList<>();
        }

        List<MarketStock> firsts = new ArrayList<>();
        List<MarketStock> ladder = new ArrayList<>();
        for (MarketStock m : zt) {
            // 名义天梯那批行只有名称和板高，收盘与涨幅都是 NULL：判不出年线（没有当日收盘），
            // 报不出天梯题材（它本来就该被当成缺数而不是「这个题材没人顶板」）。放它进判定，
            // 写出来的是一整页「全部未通过」——看着像结论，其实是缺数。
            if (m.getClosePrice() == null || m.getChangePct() == null) {
                continue;
            }
            int n = m.getConsecutive() == null ? 1 : m.getConsecutive();
            if (n == 1) {
                firsts.add(m);
            } else {
                ladder.add(m);
            }
        }
        if (firsts.isEmpty() && ladder.isEmpty()) {
            log.info("{} 涨停池只有名义天梯行，首板筛选不写（保留旧行）", date);
            screenMapper.mark(date, "WAITING_POOLS", 0, 0, false);
            return list(date);
        }
        if (firsts.isEmpty()) {
            // 当天有真实涨停明细但一只首板都没有：判定确实是「空」，把旧行清掉不留假名单
            replace(date, Collections.emptyList());
            return new ArrayList<>();
        }

        // 一次 IN 查询拿全「首板 + 天梯」的概念行，天梯侧与首板侧共用这一份
        List<String> codes = new ArrayList<>();
        List<String> ladderCodes = new ArrayList<>();
        for (MarketStock m : firsts) {
            codes.add(m.getCode());
        }
        for (MarketStock m : ladder) {
            ladderCodes.add(m.getCode());
        }
        codes.addAll(ladderCodes);
        Map<String, List<String>> conceptsByCode = loadConcepts(codes);
        Set<String> ladderConcepts = new HashSet<>();
        for (String code : ladderCodes) {
            ladderConcepts.addAll(conceptsByCode.getOrDefault(code, Collections.emptyList()));
        }
        // 当日最高板那一口的题材：档位②的对照面。天梯为空时它必然是空集，
        // 那种日子「与最高板同题材」这句话没有对象，谁也不该拿档②。
        Set<String> topBoardConcepts = topBoardConcepts(ladder, conceptsByCode);

        Map<String, LocalDate> listings = new HashMap<>();
        for (Stock stock : stockMapper.selectList(new LambdaQueryWrapper<Stock>().in(Stock::getCode, codes))) {
            listings.put(stock.getCode(), stock.getListedAt());
        }
        List<FirstBoardScreen> rows = new ArrayList<>();
        int missing = 0;
        int mismatch = 0;
        for (MarketStock m : firsts) {
            List<String> own = conceptsByCode.getOrDefault(m.getCode(), Collections.emptyList());
            Series series = closesThrough(m.getCode(), date);
            if (fqBaseMismatch(m.getClosePrice(), series.closeOnDay)) {
                mismatch++;
                continue;
            }
            LocalDate listed = listings.get(m.getCode());
            boolean tooNew = listed != null && listed.plusDays(300).isAfter(date)
                    && !listed.isAfter(date) && !series.prior.isEmpty();
            if ((historical && series.closeOnDay == null)
                    || (series.prior.size() < ANNUAL_LINE_BARS - 1 && !tooNew)) {
                missing++;
                continue;
            }
            rows.add(evaluate(m, own, ladderConcepts, topBoardConcepts, series.prior));
        }
        if (missing > 0 || mismatch > 0) {
            final int missingCount = missing;
            final int mismatchCount = mismatch;
            transaction.executeWithoutResult(tx -> {
                screenMapper.mark(date, "INCOMPLETE", missingCount, mismatchCount, false);
                FirstBoardScreenState state = state(date);
                List<FirstBoardScreen> previous = list(date);
                if (state.getPublishedAt() == null && previous.isEmpty() && !rows.isEmpty()) {
                    screenMapper.insertBatch(rows);
                }
            });
            log.warn("{} 首板筛选输入未齐：日线缺失 {}，复权基准不符 {}", date, missing, mismatch);
            return list(date);
        }

        rows.sort(Comparator.comparing(FirstBoardScreen::getPassed).reversed()
                .thenComparing(r -> r.getThemeTier() == null ? Integer.MAX_VALUE : r.getThemeTier())
                .thenComparing(FirstBoardScreen::getCode));

        replace(date, rows);
        log.info("{} 首板筛选：{} 只首板，天梯覆盖 {} 个题材（最高板那口 {} 个），通过 {} 只",
                date, rows.size(), ladderConcepts.size(), topBoardConcepts.size(), countPassed(rows));
        return rows;
    }

    /** 区间内有真实涨停明细（可判）的交易日，升序。 */
    public List<LocalDate> screenableDates(LocalDate from, LocalDate to) {
        return marketStockMapper.listZtDetailDates(from, to);
    }

    /**
     * 回补一个区间：逐日判定并整日替换落库，<b>在后端进程内异步跑</b>，返回它接管的日子列表。
     *
     * <p>为什么异步：一天几次上游、一个区间几十天，同步等一定撞上 Nginx 给 {@code /api} 的
     * 60s {@code proxy_read_timeout}——活还在跑，人却被报成失败。
     *
     * <p>为什么一次只放一个：不同日子互不相干，但同一个区间点两次会抢同一天的「先删后插」，
     * 删与插交错时唯一键 {@code uk_date_code} 会撞。挡在门口比事后解释便宜。
     *
     * <p>逐日兜异常：某天取数失败不该把其余日子一起带下水，缺口照旧是「那天没有行」，
     * 再提交一次同一区间就补上（{@code screen} 是整日替换，可重复执行）。
     */
    public List<LocalDate> startBackfill(LocalDate from, LocalDate to) {
        if (!backfilling.compareAndSet(false, true)) {
            throw new BizException("已经有一批首板筛选在跑，等它结束再提交（进度看后端日志）");
        }
        List<LocalDate> dates;
        try {
            dates = screenableDates(from, to);
        } catch (RuntimeException e) {
            backfilling.set(false);
            throw e;
        }
        if (dates.isEmpty()) {
            backfilling.set(false);
            return dates;
        }
        try {
            executor.submit(() -> {
            try {
                int done = 0;
                for (LocalDate d : dates) {
                    try {
                        List<FirstBoardScreen> rows = screen(d);
                        log.info("首板回补 {}/{} {}：判 {} 只，通过 {} 只",
                                ++done, dates.size(), d, rows.size(), countPassed(rows));
                    } catch (RuntimeException e) {
                        screenMapper.mark(d, "FAILED", 0, 0, false);
                        log.warn("首板回补 {} 失败：{}", d, e.toString());
                    }
                }
                log.info("首板回补结束：{} 天", dates.size());
            } finally {
                backfilling.set(false);
            }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            backfilling.set(false);
            throw new BizException("行情任务繁忙，请稍后重试");
        }
        return dates;
    }

    private static int countPassed(List<FirstBoardScreen> rows) {
        int passed = 0;
        for (FirstBoardScreen r : rows) {
            if (Boolean.TRUE.equals(r.getPassed())) {
                passed++;
            }
        }
        return passed;
    }

    /** 当日留档（含未通过的）。读侧不打上游、不重算。 */
    public List<FirstBoardScreen> list(LocalDate date) {
        return date == null ? new ArrayList<>() : screenMapper.listByDate(date);
    }

    /** 当日站上 250 日均线的首板：D9 候选池的取数口。 */
    public List<FirstBoardScreen> listPassed(LocalDate date) {
        return date == null ? new ArrayList<>() : screenMapper.listPassedByDate(date);
    }

    // ------------------------------------------------------------------ 判据

    private static int overlap(List<String> own, Set<String> ladderConcepts) {
        int n = 0;
        for (String c : own) {
            if (ladderConcepts.contains(c)) {
                n++;
            }
        }
        return n;
    }

    /**
     * 当日最高板（天梯里 {@code consecutive} 最大的那批，并列全算）覆盖的题材并集。
     *
     * <p>只在<strong>天梯</strong>（2 板及以上）里找最高板：当天没有 2 板及以上时这里返回空集，
     * 于是没有一只首板能拿档②——「与最高板同题材」在那个日子里压根没有对象，
     * 拿首板自己当最高板来对照是本档的口径之外。
     */
    static Set<String> topBoardConcepts(List<MarketStock> ladder, Map<String, List<String>> conceptsByCode) {
        int top = 0;
        for (MarketStock m : ladder) {
            top = Math.max(top, m.getConsecutive() == null ? 0 : m.getConsecutive());
        }
        Set<String> out = new HashSet<>();
        if (top <= 0) {
            return out;
        }
        for (MarketStock m : ladder) {
            int n = m.getConsecutive() == null ? 0 : m.getConsecutive();
            if (n == top) {
                out.addAll(conceptsByCode.getOrDefault(m.getCode(), Collections.emptyList()));
            }
        }
        return out;
    }

    /**
     * 题材档位。它<strong>不决定过与不过</strong>（那是年线一条的事），只决定同一批通过者里的先后：
     * 档① 天梯里完全没有它 → 最前；档② 撞上了天梯且与最高板同一口 → 其次；档③ 其余 → 之间比封单强度。
     *
     * <p>概念索引里没这只票（{@code own} 为空）时返回 {@code null}：答不上来不写成「空白」，
     * 否则一只票会因为 V33 那份种子没覆盖它而白得一个最前位。
     */
    static Integer themeTier(List<String> own, Set<String> ladderConcepts, Set<String> topBoardConcepts) {
        if (own.isEmpty()) {
            return null;
        }
        boolean hitsLadder = false;
        boolean hitsTopBoard = false;
        for (String c : own) {
            if (ladderConcepts.contains(c)) {
                hitsLadder = true;
            }
            if (topBoardConcepts.contains(c)) {
                hitsTopBoard = true;
            }
        }
        if (!hitsLadder) {
            return FirstBoardScreen.TIER_THEME_BLANK;
        }
        return hitsTopBoard ? FirstBoardScreen.TIER_TOP_BOARD_THEME : FirstBoardScreen.TIER_OTHER_THEME;
    }

    /**
     * 一只首板的判定，<b>纯函数</b>：只吃已经取好的数据，不碰库也不碰网络，单测直接喂样本。
     *
     * <p>取舍只看年线：{@code own} 空（索引里没这只票）与撞上当天天梯都照常往下判，
     * 前者档位留 {@code null}、后者按档②／③ 记下来——题材在这版里只排先后，不做淘汰。
     *
     * @param own               该股所属通达信题材简称（可为空＝索引里没有）
     * @param ladderConcepts    当日天梯（2 板及以上）覆盖的题材并集
     * @param topBoardConcepts  当日<strong>最高板</strong>那批覆盖的题材并集（天梯为空时是空集）
     * @param priorCloses       严格早于当天的收盘价，<b>按日期升序</b>；复权底对不上时传 {@code null}
     */
    static FirstBoardScreen evaluate(MarketStock m, List<String> own, Set<String> ladderConcepts,
                                     Set<String> topBoardConcepts, List<BigDecimal> priorCloses) {
        FirstBoardScreen r = new FirstBoardScreen();
        r.setTradeDate(m.getTradeDate());
        r.setCode(m.getCode());
        r.setName(m.getName());
        r.setIndustry(m.getIndustry());
        r.setConcepts(String.join(",", own));
        r.setConceptCount(own.size());
        r.setLadderConcepts(ladderConcepts.size());
        r.setClosePrice(m.getClosePrice());
        r.setPassed(false);
        r.setOverlapCount(overlap(own, ladderConcepts));
        r.setThemeTier(themeTier(own, ladderConcepts, topBoardConcepts));

        if (m.getClosePrice() == null) {
            r.setReason(FirstBoardScreen.REASON_NO_CLOSE);
            return r;
        }
        BigDecimal ma = annualLine(priorCloses, m.getClosePrice());
        if (ma == null) {
            r.setBarsUsed(priorCloses == null ? 0 : Math.min(priorCloses.size(), ANNUAL_LINE_BARS - 1) + 1);
            r.setReason(FirstBoardScreen.REASON_NO_ANNUAL_LINE);
            return r;
        }
        BigDecimal close = m.getClosePrice();
        r.setMa250(ma);
        r.setBarsUsed(ANNUAL_LINE_BARS);
        r.setAbovePct(close.subtract(ma).multiply(BigDecimal.valueOf(100))
                .divide(ma, 2, RoundingMode.HALF_UP));
        boolean above = close.compareTo(ma) > 0;
        r.setPassed(above);
        r.setReason(above ? FirstBoardScreen.REASON_PASS : FirstBoardScreen.REASON_BELOW_MA250);
        return r;
    }

    /**
     * 年线：升序收盘里取最近 {@value #ANNUAL_LINE_BARS} − 1 根，加上当日收盘凑满 250 根求均值。
     *
     * <p>当日那根只能从涨停池的 {@code close_price} 拿：15:30 时腾讯个股日线通常还没发布当天
     * （V31 实测只到 T-3，日 K 缓存对最近三天刻意不留痕），所以年线一律是
     * 「249 根已发布 + 当日真实收盘」。不足 250 根时返回 {@code null} 而不是按现有根数平均——
     * 拿 60 根算出来的东西标成 250 日均线，是造一个假判据。
     */
    static BigDecimal annualLine(List<BigDecimal> priorCloses, BigDecimal todayClose) {
        int need = ANNUAL_LINE_BARS - 1;
        if (todayClose == null || priorCloses == null || priorCloses.size() < need) {
            return null;
        }
        List<BigDecimal> tail = priorCloses.subList(priorCloses.size() - need, priorCloses.size());
        BigDecimal sum = BigDecimal.ZERO;
        for (BigDecimal c : tail) {
            sum = sum.add(c);
        }
        sum = sum.add(todayClose);
        return sum.divide(BigDecimal.valueOf(ANNUAL_LINE_BARS), 3, RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------ 取数

    /** 一批代码 → 通达信题材简称列表。索引是静态的（无 trade_date 列），一天查一次即可。 */
    private Map<String, List<String>> loadConcepts(List<String> codes) {
        Map<String, List<String>> out = new HashMap<>();
        if (codes.isEmpty()) {
            return out;
        }
        List<StockConcept> rows = stockConceptMapper.selectList(
                new LambdaQueryWrapper<StockConcept>().in(StockConcept::getCode, codes)
                        .orderByAsc(StockConcept::getCode));
        for (StockConcept row : rows) {
            String name = row.getConceptCode() == null ? row.getConcept() : row.getConceptCode();
            if (name == null || name.trim().isEmpty()) {
                continue;
            }
            out.computeIfAbsent(row.getCode(), k -> new ArrayList<>()).add(name.trim());
        }
        // 一只票的概念顺序按代码去重后可能重复登记，去重保序，免得交集计数虚高
        for (Map.Entry<String, List<String>> e : out.entrySet()) {
            e.setValue(new ArrayList<>(new LinkedHashSet<>(e.getValue())));
        }
        return out;
    }

    /** 一只票的一段日 K：严格早于当天的收盘（升序），以及序列里<b>当天那根</b>的收盘（没有则 null）。 */
    private static class Series {
        private final List<BigDecimal> prior = new ArrayList<>();
        private BigDecimal closeOnDay;
    }

    /** 取不到就返回空序列（判成「没有年线」，不猜）。 */
    private Series closesThrough(String code, LocalDate date) {
        Series out = new Series();
        List<DayBar> bars;
        try {
            bars = dailyBarService.bars(TencentClient.symbolOf(code),
                    date.minusDays(LOOKBACK_DAYS), date);
        } catch (RuntimeException e) {
            log.warn("首板筛选取日 K 失败 code={} date={}：{}", code, date, e.toString());
            return out;
        }
        if (bars == null) {
            return out;
        }
        for (DayBar b : bars) {
            if (b.getDate() == null || b.getClose() == null) {
                continue;
            }
            if (b.getDate().isBefore(date)) {
                out.prior.add(b.getClose());
            } else if (b.getDate().equals(date)) {
                out.closeOnDay = b.getClose();
            }
        }
        return out;
    }

    /**
     * 复权底对账：日 K 序列是<b>前复权</b>，池子里的 {@code close_price} 是<b>当天真实成交价</b>。
     *
     * <p>判当天时两者天然相等（复权因子就锚在最新一天）；<strong>判历史日不一定</strong>——
     * 只要那天之后发生过除权除息，上游会把这段历史整体缩放，而当日成交价没有。
     * 此时 249 根收盘与当日价不在一个底上，比出来的「站上／跌破年线」是编的，所以宁可判
     * 「没有年线」。取千分之五：四块钱的票上收盘价只录到分，四舍五入的差远够不到这条线，
     * 而一次真正的除权至少差出几个点。
     */
    static boolean fqBaseMismatch(BigDecimal poolClose, BigDecimal seriesClose) {
        if (poolClose == null || seriesClose == null || poolClose.signum() <= 0) {
            return false;
        }
        return seriesClose.subtract(poolClose).abs()
                .compareTo(poolClose.multiply(FQ_TOLERANCE)) > 0;
    }

    private List<MarketStock> listPool(LocalDate date, String pool) {
        List<MarketStock> rows = marketStockMapper.selectList(new LambdaQueryWrapper<MarketStock>()
                .eq(MarketStock::getTradeDate, date)
                .eq(MarketStock::getPool, pool));
        industryClassify.apply(rows);
        return rows;
    }

    /** 整日替换：先删当天再整批插。与候选池同一做法（同一天重跑判定，行数不该累积）。 */
    private void replace(LocalDate date, List<FirstBoardScreen> rows) {
        transaction.executeWithoutResult(tx -> {
            screenMapper.mark(date, "COMPLETE", 0, 0, true);
            screenMapper.deleteByDate(date);
            if (!rows.isEmpty()) screenMapper.insertBatch(rows);
        });
    }

    public FirstBoardScreenState state(LocalDate date) {
        List<FirstBoardScreenState> rows = states(date, date);
        return rows == null || rows.isEmpty() ? null : rows.get(0);
    }

    public List<FirstBoardScreenState> states(LocalDate from, LocalDate to) {
        return screenMapper.states(from, to);
    }

}

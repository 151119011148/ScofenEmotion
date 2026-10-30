package com.emotion.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.emotion.entity.FirstBoardScreen;
import com.emotion.entity.MarketStock;

/**
 * 首板筛选的判据与档位。取舍只看年线；题材只排先后。
 *
 * <p>只钉 {@link FirstBoardScreenService#evaluate} 与 {@link FirstBoardScreenService#topBoardConcepts}
 * 这两个纯函数，不连库不联网——这里最容易写错的几件事：
 * 「判不了」绝不能记成通过（根数不够的年线、没有当日收盘）；
 * 概念为空或撞上当天天梯的票<b>照样</b>判年线（2026-10-30 他去了题材那条闸）；
 * 年线必须含当日收盘、且不足 250 根时不给数而不是按现有根数平均；
 * 档位那边，<b>答不上题材的不能占前排</b>（{@code own} 空＝档位 {@code null}，不是档①），
 * 而「最高板」只在连板天梯（2 板及以上）里找——当天没有梯队时谁也不该拿档②。
 */
class FirstBoardScreenServiceRuleTest {

    private static final LocalDate D = LocalDate.of(2026, 10, 29);

    private static MarketStock first(String code, String close) {
        MarketStock m = new MarketStock();
        m.setTradeDate(D);
        m.setCode(code);
        m.setName("测试票");
        m.setIndustry("汽车配件");
        m.setConsecutive(1);
        m.setClosePrice(close == null ? null : new BigDecimal(close));
        return m;
    }

    /** 天梯里的一只连板股：档位②的对照面就是按这些行的板高挑出来的。 */
    private static MarketStock board(String code, int consecutive) {
        MarketStock m = first(code, "9.900");
        m.setConsecutive(consecutive);
        return m;
    }

    /** n 根同一收盘价的升序序列，用于把均值钉成一个可手算的数。 */
    private static List<BigDecimal> flat(int n, String close) {
        List<BigDecimal> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new BigDecimal(close));
        }
        return out;
    }

    private static Set<String> set(String... concepts) {
        return new HashSet<>(Arrays.asList(concepts));
    }

    /** 够站的年线：249 根 10.000 加当日 12.000，均值 10.008。 */
    private static List<BigDecimal> aboveLine() {
        return flat(249, "10.000");
    }

    /** 收盘 12 对 249 根 10.00 的年线（10.008）：过。 */
    @Test
    void closeAboveAnnualLinePasses() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000001", "12.000"), Collections.singletonList("机器人概念"),
                set("稀土"), set(), aboveLine());

        assertTrue(r.getPassed());
        assertEquals(FirstBoardScreen.REASON_PASS, r.getReason());
        assertEquals(new BigDecimal("10.008"), r.getMa250());
        assertEquals(new BigDecimal("19.90"), r.getAbovePct());
        assertEquals(Integer.valueOf(250), r.getBarsUsed());
        assertEquals(Integer.valueOf(0), r.getOverlapCount());
        assertEquals(Integer.valueOf(1), r.getLadderConcepts());
    }

    /** 收盘正好压在线上是「持平」，不算站上——过与不过要有明确一边。 */
    @Test
    void closeEqualToAnnualLineIsNotAbove() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000002", "10.000"), Collections.singletonList("机器人概念"),
                set("稀土"), set(), flat(250, "10.000"));

        assertFalse(r.getPassed());
        assertEquals(FirstBoardScreen.REASON_BELOW_MA250, r.getReason());
        assertEquals(new BigDecimal("0.00"), r.getAbovePct());
    }

    /** 天梯里没有这个题材＝档①，拍最前。 */
    @Test
    void themeAbsentFromLadderIsTierOne() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000003", "12.000"), Arrays.asList("机器人概念", "消费电子"),
                set("稀土", "固态电池"), set("稀土"), aboveLine());

        assertEquals(FirstBoardScreen.TIER_THEME_BLANK, r.getThemeTier().intValue());
        assertEquals(Integer.valueOf(0), r.getOverlapCount());
        assertTrue(r.getPassed());
    }

    /** 与当日最高板同一口题材＝档②。它撞了天梯，所以 overlap 不是 0，但档位仍要给到二线。 */
    @Test
    void themeOfTheTopBoardIsTierTwo() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000004", "12.000"), Collections.singletonList("稀土"),
                set("稀土", "固态电池"), set("稀土"), aboveLine());

        assertEquals(FirstBoardScreen.TIER_TOP_BOARD_THEME, r.getThemeTier().intValue());
        assertEquals(Integer.valueOf(1), r.getOverlapCount());
    }

    /** 撞上天梯、但不是最高板那一口＝档③：剩下的这批之间才比封单强度。 */
    @Test
    void ladderThemeBelowTopBoardIsTierThree() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000005", "12.000"), Collections.singletonList("固态电池"),
                set("稀土", "固态电池"), set("稀土"), aboveLine());

        assertEquals(FirstBoardScreen.TIER_OTHER_THEME, r.getThemeTier().intValue());
    }

    /** 一只票挂多个概念时，只要有一口撞上最高板就按档②记（重合只数另算）。 */
    @Test
    void anyConceptOnTopBoardMakesItTierTwo() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000006", "12.000"), Arrays.asList("机器人概念", "固态电池", "稀土"),
                set("固态电池", "稀土", "消费电子"), set("稀土"), aboveLine());

        assertEquals(FirstBoardScreen.TIER_TOP_BOARD_THEME, r.getThemeTier().intValue());
        assertEquals(Integer.valueOf(2), r.getOverlapCount());
    }

    /**
     * 索引里没有这只票的概念行：年线该判还是判，但<b>档位留空</b>——
     * 「题材答不上来」记成档①会让它因为 V33 那份种子没覆盖而白得一个最前位。
     */
    @Test
    void stockWithoutConceptRowsStillGetsJudgedOnLineButHasNoTier() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000007", "12.000"), Collections.emptyList(),
                set("稀土"), set("稀土"), aboveLine());

        assertTrue(r.getPassed());
        assertEquals(Integer.valueOf(0), r.getConceptCount());
        assertEquals(new BigDecimal("10.008"), r.getMa250());
        assertNull(r.getThemeTier());
    }

    /** 当天没有 2 板及以上＝没有「最高板」这句话的对象：谁也不给档②，有题材的一律档①。 */
    @Test
    void emptyLadderLeavesEveryConceptualStockAtTierOne() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000008", "12.000"), Collections.singletonList("机器人概念"),
                set(), set(), aboveLine());

        assertEquals(FirstBoardScreen.TIER_THEME_BLANK, r.getThemeTier().intValue());
    }

    /** 最高板只在天梯（2 板及以上）里找：并列全算，次高的题材不算。 */
    @Test
    void topBoardConceptsCoversOnlyTheTallestLadderRows() {
        Map<String, List<String>> concepts = new HashMap<>();
        concepts.put("600001", Collections.singletonList("固态电池"));
        concepts.put("600002", Collections.singletonList("稀土"));
        concepts.put("600003", Arrays.asList("PEEK材料", "稀土"));   // 与 600002 并列 5 板
        concepts.put("600004", Collections.singletonList("机器人概念"));

        // 3 板与 2 板各占一口题材，都不该进对照面
        Set<String> single = FirstBoardScreenService.topBoardConcepts(
                Arrays.asList(board("600001", 3), board("600002", 5), board("600004", 2)), concepts);
        assertEquals(set("稀土"), single);

        // 5 板并列：这两口的题材都算，谁站在最高板上都算「与最高板同题材」；3 板那口的固态电池不算
        Set<String> tied = FirstBoardScreenService.topBoardConcepts(
                Arrays.asList(board("600001", 3), board("600002", 5),
                        board("600003", 5), board("600004", 2)), concepts);
        assertEquals(set("稀土", "PEEK材料"), tied);

        // 当天没有天梯＝没有最高板
        assertTrue(FirstBoardScreenService.topBoardConcepts(
                Collections.<MarketStock>emptyList(), concepts).isEmpty());
    }

    /** 上市不够一年（只有 200 根已发布收盘）：没有年线，也不拿 201 根凑一个假 250 日均线。 */
    @Test
    void tooFewBarsHasNoAnnualLine() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000009", "12.000"), Collections.singletonList("机器人概念"),
                set("稀土"), set(), flat(200, "10.000"));

        assertFalse(r.getPassed());
        assertEquals(FirstBoardScreen.REASON_NO_ANNUAL_LINE, r.getReason());
        assertEquals(Integer.valueOf(201), r.getBarsUsed());
        assertNull(r.getMa250());
    }

    /** 日 K 那一趟整个没拉到：与次新同码，但 bars_used=1（只有当日那根）能把两者分开。 */
    @Test
    void missingBarsShowAsOneRootNotAsAFakeLine() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000010", "12.000"), Collections.singletonList("机器人概念"),
                set("稀土"), set(), Collections.emptyList());

        assertEquals(FirstBoardScreen.REASON_NO_ANNUAL_LINE, r.getReason());
        assertEquals(Integer.valueOf(1), r.getBarsUsed());
    }

    /** 池内当日收盘为空：年线凑不满 250 根，判不了。 */
    @Test
    void missingCloseCannotBeJudged() {
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000011", null), Collections.singletonList("机器人概念"),
                set("稀土", "机器人概念"), set("机器人概念"), flat(249, "10.000"));

        assertFalse(r.getPassed());
        assertEquals(FirstBoardScreen.REASON_NO_CLOSE, r.getReason());
        // 档位是题材侧的读数，年线判不了也照记：这只票撞的正是最高板那一口
        assertEquals(FirstBoardScreen.TIER_TOP_BOARD_THEME, r.getThemeTier().intValue());
    }

    /** 年线取的是最近 249 根：更早的收盘价不该混进来。 */
    @Test
    void annualLineUsesOnlyTheMostRecent249() {
        List<BigDecimal> prior = flat(300, "1.000");
        for (int i = 51; i < 300; i++) {
            prior.set(i, new BigDecimal("10.000"));   // 最近 249 根都是 10，更早的是 1
        }
        FirstBoardScreen r = FirstBoardScreenService.evaluate(
                first("000012", "12.000"), Collections.singletonList("机器人概念"),
                set("稀土"), set(), prior);

        assertEquals(new BigDecimal("10.008"), r.getMa250());
        assertTrue(r.getPassed());
    }

    /** 249 根里只要差一根就是假年线：边界要卡死在「够 249」。 */
    @Test
    void annualLineNeedsExactly249PriorCloses() {
        assertNull(FirstBoardScreenService.annualLine(flat(248, "10.000"), new BigDecimal("12.000")));
        assertEquals(new BigDecimal("10.008"),
                FirstBoardScreenService.annualLine(flat(249, "10.000"), new BigDecimal("12.000")));
    }

    /**
     * 回补历史日时的复权底对账。日 K 是前复权、池内收盘是当天真实成交价：
     * 判当天两者相等（复权因子锚在最新一天），判<b>那之后除过权</b>的日子两者差一个因子，
     * 此时 249 根与当日价不在一个底上，比出来的年线是编的。
     */
    @Test
    void annualLineIsRefusedWhenExRightsShiftedTheSeriesBase() {
        // 当日之后 10 送 10：序列里那天的收盘被缩到一半
        assertTrue(FirstBoardScreenService.fqBaseMismatch(new BigDecimal("12.000"),
                new BigDecimal("6.000")));
        // 判当天（或那之后没除权）：两个来源给的是同一个价，容差之内不算对不上
        assertFalse(FirstBoardScreenService.fqBaseMismatch(new BigDecimal("12.000"),
                new BigDecimal("12.000")));
        // 收盘只录到分，四舍五入的差够不到千分之五这条线
        assertFalse(FirstBoardScreenService.fqBaseMismatch(new BigDecimal("12.000"),
                new BigDecimal("11.995")));
        // 序列里没有当日那根（15:30 上游还没发布当天日线）＝没什么可对账，照常判
        assertFalse(FirstBoardScreenService.fqBaseMismatch(new BigDecimal("12.000"), null));
        assertFalse(FirstBoardScreenService.fqBaseMismatch(null, new BigDecimal("12.000")));
    }
}

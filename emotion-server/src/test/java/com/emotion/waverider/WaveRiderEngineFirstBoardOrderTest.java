package com.emotion.waverider;

import static org.junit.jupiter.api.Assertions.assertEquals;

import static com.emotion.entity.FirstBoardScreen.TIER_OTHER_THEME;
import static com.emotion.entity.FirstBoardScreen.TIER_THEME_BLANK;
import static com.emotion.entity.FirstBoardScreen.TIER_TOP_BOARD_THEME;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.emotion.entity.CandidateStock;

/**
 * 首板来源的先后：先题材档位，档内不动。
 *
 * <p>这一段必须钉住两件事，因为它们直接决定 {@code first_board_limit}（默认 3）截断之后
 * <strong>哪几只进 D9 候选池</strong>——当天站上年的首板实测几十只，帽只放 3 只：
 * ① 档位叠在封单强度之上（档① 先于档② 先于档③，哪怕档③的封单更强）；
 * ② <b>同档内部的相对次序一字不许动</b>——那是 {@code build()} 按 {@code sort_by}
 * （默认封单强度降序）排出来的，「剩下的按封单强度排序」这句话就靠排序的稳定性成立。
 * ③ 没有档位的排最后：V48 之前判的老留档、以及概念索引里没这只票的，都不能被当成「题材空白」抢前排。
 */
class WaveRiderEngineFirstBoardOrderTest {

    private static CandidateStock row(String code) {
        CandidateStock c = new CandidateStock();
        c.setCode(code);
        c.setName("测试票" + code);
        return c;
    }

    private static List<String> codes(List<CandidateStock> rows) {
        List<String> out = new ArrayList<>();
        for (CandidateStock c : rows) {
            out.add(c.getCode());
        }
        return out;
    }

    /** 档①顶掉封单更强的档③；档③内部保持进来的顺序；无档位的垫底。 */
    @Test
    void tierBeatsInTierOrderAndKeepsItStable() {
        List<CandidateStock> rows = new ArrayList<>(Arrays.asList(
                row("000003"),   // 档③，封单强度排第一（build() 已排好）
                row("000001"),   // 档①
                row("000013"),   // 档③，封单强度排第二
                row("000002"),   // 档②
                row("000009"))); // 没档位：老留档行 或 概念索引里没这只票
        Map<String, Integer> tiers = new HashMap<>();
        tiers.put("000003", TIER_OTHER_THEME);
        tiers.put("000001", TIER_THEME_BLANK);
        tiers.put("000013", TIER_OTHER_THEME);
        tiers.put("000002", TIER_TOP_BOARD_THEME);
        tiers.put("000009", null);

        WaveRiderEngine.sortByThemeTier(rows, tiers);

        assertEquals(Arrays.asList("000001", "000002", "000003", "000013", "000009"), codes(rows));
    }

    /** 一整批都没有档位（V48 之前的历史留档重跑选股）：顺序不许变，等于退回纯封单强度。 */
    @Test
    void allRowsWithoutTierKeepTheIncomingOrder() {
        List<CandidateStock> rows = new ArrayList<>(Arrays.asList(row("600002"), row("600001")));
        Map<String, Integer> tiers = new HashMap<>();
        tiers.put("600001", null);
        tiers.put("600002", null);

        WaveRiderEngine.sortByThemeTier(rows, tiers);

        assertEquals(Arrays.asList("600002", "600001"), codes(rows));
    }

    /** 档位是 {@code Integer}，不能直接当排序键：拆箱会 NPE，所以判不了的那一档必须有明确的位次。 */
    @Test
    void missingTierSortsAfterEveryNumberedTier() {
        assertEquals(TIER_OTHER_THEME, WaveRiderEngine.tierRank(TIER_OTHER_THEME));
        assertEquals(Integer.MAX_VALUE, WaveRiderEngine.tierRank(null));
    }
}

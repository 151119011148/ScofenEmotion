package com.emotion.waverider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.emotion.entity.MarketStock;

/**
 * 股价上限那道闸（他 2026-11-02 定的「选股 股价 小于等于 25」）。
 *
 * <p>钉住三条，因为它们决定的是「进不进池」而不是「显不显示」：
 * ① 判的是<strong>涨停池当日收盘价</strong>，不是 T+1 开盘价也不是最新现价——
 *   后两者在选股那一刻都还不存在，用它做门槛等于用未来判现在；
 * ② 边界含等号（25.00 留、25.01 剔），闭区间是他那句话的字面意思；
 * ③ 取不到值一律<strong>不剔</strong>：名义天梯行的收盘价为 NULL 是「不知道」，
 *   跟「超过 25」不是一回事，拿它剔票等于让数据缺失替策略做决定（与次新那道闸同一条取向）。
 */
class WaveRiderEngineMaxPriceGateTest {

    private static MarketStock stock(String price) {
        MarketStock m = new MarketStock();
        m.setCode("000001");
        m.setName("测试票");
        m.setClosePrice(price == null ? null : new BigDecimal(price));
        return m;
    }

    /** 25.00 正好压线：留。25.01：剔。 */
    @Test
    void boundaryIsInclusive() {
        assertTrue(WaveRiderEngine.priceWithinLimit(stock("25.00"), 25.0));
        assertFalse(WaveRiderEngine.priceWithinLimit(stock("25.01"), 25.0));
        assertTrue(WaveRiderEngine.priceWithinLimit(stock("8.42"), 25.0));
    }

    /** NULL 收盘＝名义天梯行，取不到不等于超价。 */
    @Test
    void missingCloseIsNotTreatedAsOverPrice() {
        assertFalse(WaveRiderEngine.priceWithinLimit(stock(null), 25.0));
    }

    /** 上限 {@code <=0} 是「这道闸关掉」的写法，此时无论什么价都留。 */
    @Test
    void nonPositiveLimitDisablesTheGate() {
        assertTrue(WaveRiderEngine.priceWithinLimit(stock("180.00"), 0.0));
        assertTrue(WaveRiderEngine.priceWithinLimit(stock("180.00"), -1.0));
    }

    /**
     * 默认 25 是<strong>生产实际生效的值</strong>：现网 {@code t_strategy_version.config_json}
     * 里没有 {@code filter_max_price} 这个键，反序列化后走字段初始值——和首板名额帽同一回事。
     * 改默认等于改在跑的口径，所以钉在这里。
     */
    @Test
    void defaultLimitIsTwentyFiveAndValidates() {
        WaveRiderConfig cfg = new WaveRiderConfig();
        assertEquals(25.0, cfg.getFilterMaxPrice(), 0.0);
        List<String> errs = cfg.validate();
        assertTrue(errs.isEmpty(), String.valueOf(errs));
    }

    /** 上限写成一个离谱的数（比如手滑少打一个小数点）要在启动／存配置时就停住，而不是静默把池子清空。 */
    @Test
    void absurdLimitIsRejectedByValidation() {
        WaveRiderConfig cfg = new WaveRiderConfig();
        cfg.setFilterMaxPrice(-2.0);
        assertFalse(cfg.validate().isEmpty());
        cfg.setFilterMaxPrice(1000.5);
        assertFalse(cfg.validate().isEmpty());
    }
}

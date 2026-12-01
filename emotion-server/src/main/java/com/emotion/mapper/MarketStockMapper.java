package com.emotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.emotion.entity.MarketStock;
import com.emotion.market.PoolCounts;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;
import java.util.List;

public interface MarketStockMapper extends BaseMapper<MarketStock> {

    @Insert("INSERT IGNORE INTO t_market_pool_batch(trade_date) VALUES(#{date})")
    int ensurePoolBatch(@Param("date") LocalDate date);

    @Select("SELECT closed FROM t_market_pool_batch WHERE trade_date=#{date} FOR UPDATE")
    Integer lockPoolBatch(@Param("date") LocalDate date);

    @Select("SELECT closed FROM t_market_pool_batch WHERE trade_date=#{date}")
    Integer poolBatchStatus(@Param("date") LocalDate date);

    @Update("UPDATE t_market_pool_batch SET closed=#{closed}, written_at=NOW() WHERE trade_date=#{date}")
    int updatePoolBatch(@Param("date") LocalDate date, @Param("closed") boolean closed);

    @Select("SELECT EXISTS(SELECT 1 FROM t_market_stock WHERE trade_date=#{date} "
            + "AND pool='ZT' AND close_price IS NOT NULL AND change_pct IS NOT NULL)")
    boolean hasLegacyQuoteRows(@Param("date") LocalDate date);


    /**
     * 多行 VALUES 一次写一天，而不是逐只 insert：一天三个池 100~200 只，
     * 逐条往返在慢网络下会让"拉取行情"从几秒变成几十秒。
     */
    @Insert("<script>"
            + "INSERT INTO t_market_stock (trade_date, code, name, pool, market, industry, "
            + "consecutive, break_count, change_pct, close_price, limit_price, pullback_pct, big_loss, "
            + "seal_amount, amount, first_seal_time, last_seal_time, float_mv, turnover_rate) VALUES "
            + "<foreach collection='rows' item='r' separator=','>"
            + "(#{r.tradeDate},#{r.code},#{r.name},#{r.pool},#{r.market},#{r.industry},"
            + "#{r.consecutive},#{r.breakCount},#{r.changePct},#{r.closePrice},#{r.limitPrice},"
            + "#{r.pullbackPct},#{r.bigLoss},#{r.sealAmount},#{r.amount},#{r.firstSealTime},#{r.lastSealTime},#{r.floatMv},#{r.turnoverRate})"
            + "</foreach></script>")
    int insertBatch(@Param("rows") List<MarketStock> rows);

    /**
     * 一天三个池的家数聚合，供第 4 维的家数封板率与回封率使用。
     *
     * <p>IFNULL 不是装饰：那天一行明细都没有时 SUM 返回 NULL，直接映射进 int 会得到 0 还是抛异常
     * 取决于驱动，而"没有明细"必须是 {@link com.emotion.market.PoolCounts#isEmpty()} 说出来的话。
     *
     * <p>{@code change_pct IS NOT NULL} 是把"名义天梯"那批行挡在统计外的闸：那些行只有名称+板高
     * （从复盘文档的二板…八板列回填，只补到 2026-08-03 之前），既没有当日行情也没有炸板池。
     * 放它们进分子，炸板家数恒为 0，那一天就被读成 100% 封板率——缺数得继续按缺数走。
     */
    @Select("SELECT IFNULL(SUM(pool='ZT'),0) AS zt_count, IFNULL(SUM(pool='ZB'),0) AS zb_count, "
            + "IFNULL(SUM(pool='ZT' AND IFNULL(break_count,0)>0),0) AS reseal_count, "
            + "IFNULL(SUM(pool='ZT' AND first_seal_time<=93000 AND IFNULL(break_count,0)=0),0) AS yizi_count "
            + "FROM t_market_stock WHERE trade_date=#{date} AND change_pct IS NOT NULL")
    PoolCounts countPools(@Param("date") LocalDate date);

    /**
     * 明细表里严格晚于 {@code date} 的第一个交易日，节点复算用它定 T+1。
     *
     * <p>不打指数的日 K：一来这是纯本地一条 SQL，二来"那天没有明细"和"那天判不了晋级"本来就是
     * 同一件事——拿一个没有明细的日子当 T+1，只会把结论报成"晋级 0 只"这种看着像数、其实是缺数的话。
     */
    @Select("SELECT DISTINCT trade_date FROM t_market_stock WHERE trade_date > #{date} "
            + "ORDER BY trade_date LIMIT 1")
    LocalDate nextDetailDate(@Param("date") LocalDate date);

    /** Latest trade_date strictly before date that has pool detail; serves as yesterday limit-up pool for day-over-day ladder matching. */
    @Select("SELECT DISTINCT trade_date FROM t_market_stock WHERE trade_date < #{date} ORDER BY trade_date DESC LIMIT 1")
    LocalDate prevDetailDate(@Param("date") LocalDate date);

    /**
     * 这只票那天的任一池明细行，只为拿 {@code close_price + change_pct + name} 三样，所以哪个池都一样。
     *
     * <p>两个非空条件是查询的一部分而不是调用方的事：2026-08-03 之前的「名义天梯」行只有名称和板高，
     * 收盘价与涨幅都是 NULL，放它进来就等于把「有涨幅可反推」这句话假报成真的。
     */
    @Select("SELECT id, trade_date, code, name, pool, market, close_price, change_pct "
            + "FROM t_market_stock WHERE code = #{code} AND trade_date = #{date} "
            + "AND close_price IS NOT NULL AND change_pct IS NOT NULL LIMIT 1")
    MarketStock rowOfCodeOn(@Param("code") String code, @Param("date") LocalDate date);

    /**
     * 某天涨停池∪炸板池的个股代码（去重，升序）。盘中数据任务定名单用它。
     *
     * <p>只取这两池、不取跌停池：分钟序列和竞价快照是为了看「活跃资金在哪」，
     * 跌停票的盘口结构没有可读的东西，而每多一只票就多一次上游请求。
     * 炸板票恰恰是最该看的——它的分时能看出是几点几分开的板。
     */
    @Select("SELECT DISTINCT code FROM t_market_stock "
            + "WHERE trade_date=#{date} AND pool IN ('ZT','ZB') ORDER BY code")
    List<String> listHotCodes(@Param("date") LocalDate date);

    /** [from,to] 区间内有盘面明细的交易日，升序；题材持续天数回看用它定窗口内每日是否有数据。 */
    @Select("SELECT DISTINCT trade_date FROM t_market_stock "
            + "WHERE trade_date <= #{to} AND trade_date >= #{from} ORDER BY trade_date")
    List<LocalDate> listDetailDatesBetween(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * [from,to] 内<b>涨停池有真实行情</b>的交易日，升序。首板筛选回补用它定日子。
     *
     * <p>两个非空条件是查询的一部分：2026-08-03 之前的「名义天梯」行只有名称与板高，
     * 收盘价和涨幅都是 NULL。那些天既判不出年线（没有当日收盘）也判不出天梯题材，
     * 放它进回补名单，写出来的是一批「全部未通过」——看着像结论，其实是缺数。
     */
    @Select("SELECT DISTINCT trade_date FROM t_market_stock "
            + "WHERE pool='ZT' AND trade_date BETWEEN #{from} AND #{to} "
            + "AND close_price IS NOT NULL AND change_pct IS NOT NULL ORDER BY trade_date")
    List<LocalDate> listZtDetailDates(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 日期区间内每天的最高连板高度及打到这个高度的个股（涨停池）。供连板高度曲线用，一条 SQL 出 N 天数据，
     * 避免逐日调 snapshot 的 N 次往返。
     *
     * <p>一天<b>可能多行</b>：并列最高板是常态（最高板仅 2 板的那天能并列几十只），
     * 按日收敛成曲线上的一个点在 {@link com.emotion.service.TiantiService#heightRange} 做。
     */
    @Select("SELECT t.trade_date AS tradeDate, t.consecutive AS maxHeight, t.code AS code, t.name AS name "
            + "FROM t_market_stock t "
            + "INNER JOIN (SELECT trade_date, MAX(consecutive) AS max_c "
            + "  FROM t_market_stock WHERE pool='ZT' AND trade_date BETWEEN #{from} AND #{to} "
            + "  GROUP BY trade_date) m ON t.trade_date = m.trade_date AND t.consecutive = m.max_c "
            + "WHERE t.pool='ZT' AND t.trade_date BETWEEN #{from} AND #{to} "
            + "ORDER BY t.trade_date")
    List<MaxBoardRow> listMaxBoardRange(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /** 每日最高板行：日期 / 板高 / 代码 / 名称。 */
    @lombok.Data
    class MaxBoardRow {
        LocalDate tradeDate;
        Integer maxHeight;
        String code;
        String name;
    }

    /**
     * [from,to] 区间内每天 <b>2 板及以上</b>的个股名单及其自身板高（涨停池）。供连板高度曲线的破壁判定用。
     *
     * <p>试探对象放宽到"当天任意一只连板数 ≥ 破壁线"之后，光看并列最高板那几只不够：判定还要查试探股
     * <b>次日自己的板高</b>有没有续上去（追平线的那只当天 5 板、次日 6 板才算破壁成功），
     * 而它次日未必还在最高板名单上。
     */
    @Select("SELECT trade_date AS tradeDate, consecutive AS board, code AS code, name AS name "
            + "FROM t_market_stock WHERE pool='ZT' AND consecutive >= 2 "
            + "AND trade_date BETWEEN #{from} AND #{to} "
            + "ORDER BY trade_date, board DESC, code")
    List<LadderRow> listLadderRange(@Param("from") LocalDate from, @Param("to") LocalDate to);

    /** 连板名单一行：日期 / 该股连板数 / 代码 / 名称。 */
    @lombok.Data
    class LadderRow {
        LocalDate tradeDate;
        Integer board;
        String code;
        String name;
    }
}

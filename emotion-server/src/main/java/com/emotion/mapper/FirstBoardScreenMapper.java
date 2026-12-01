package com.emotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.emotion.entity.FirstBoardScreen;
import com.emotion.vo.FirstBoardScreenState;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/**
 * {@code t_first_board_screen} 的读写口。写侧只有 15:30 选股链路一个调用方，
 * 读侧是 D6 首板生态与 D9 候选池。
 */
public interface FirstBoardScreenMapper extends BaseMapper<FirstBoardScreen> {

    @Insert("INSERT INTO t_first_board_screen_state(trade_date,status,missing_count,mismatch_count,published_at) "
            + "VALUES(#{date},#{status},#{missing},#{mismatch},IF(#{complete},NOW(),NULL)) ON DUPLICATE KEY UPDATE "
            + "status=VALUES(status), missing_count=VALUES(missing_count), mismatch_count=VALUES(mismatch_count), "
            + "updated_at=NOW(), published_at=COALESCE(VALUES(published_at),published_at)")
    int mark(@Param("date") LocalDate date, @Param("status") String status, @Param("missing") int missing,
             @Param("mismatch") int mismatch, @Param("complete") boolean complete);

    @Select("SELECT * FROM t_first_board_screen_state WHERE trade_date BETWEEN #{from} AND #{to} ORDER BY trade_date")
    List<FirstBoardScreenState> states(@Param("from") LocalDate from, @Param("to") LocalDate to);


    /** 整日替换的第一步：当天重算就先把当天旧行清掉，一个交易日对一只票只该有一份判定。 */
    @Delete("DELETE FROM t_first_board_screen WHERE trade_date = #{date}")
    int deleteByDate(@Param("date") LocalDate date);

    /** 整日写入：一票一行，多行 VALUES 一次写一批（一只票一次判定最多几十行，不必再分片）。 */
    @Insert("<script>"
            + "INSERT INTO t_first_board_screen (trade_date, code, name, industry, concepts, concept_count, "
            + "  ladder_concepts, overlap_count, theme_tier, close_price, ma250, above_pct, bars_used, passed, reason) VALUES "
            + "<foreach collection='rows' item='r' separator=','>"
            + "(#{r.tradeDate},#{r.code},#{r.name},#{r.industry},#{r.concepts},#{r.conceptCount},"
            + " #{r.ladderConcepts},#{r.overlapCount},#{r.themeTier},#{r.closePrice},#{r.ma250},#{r.abovePct},#{r.barsUsed},"
            + " #{r.passed},#{r.reason})"
            + "</foreach></script>")
    int insertBatch(@Param("rows") List<FirstBoardScreen> rows);

    /** 当日全部判定（含未通过的），按代码升序，两次刷新顺序稳定。 */
    @Select("SELECT * FROM t_first_board_screen WHERE trade_date = #{date} ORDER BY passed DESC, code")
    List<FirstBoardScreen> listByDate(@Param("date") LocalDate date);

    /**
     * 当日站上 250 日均线的首板——D9 候选池的唯一取数口径。
     *
     * <p>顺序就是他要的那条：<strong>先题材档位、再离年线多远</strong>，
     * {@code theme_tier} 为 NULL（概念索引里没这只票）的垫底——答不上题材的不能占前排。
     * 引擎侧还会按封单强度在档内重排（{@code WaveRiderEngine#sortByThemeTier}），
     * 这里排好是为了翻表的人一眼看到优先级名单，两处口径不冲突。
     */
    @Select("SELECT * FROM t_first_board_screen WHERE trade_date = #{date} AND passed = 1 "
            + "ORDER BY theme_tier IS NULL, theme_tier, above_pct DESC, code")
    List<FirstBoardScreen> listPassedByDate(@Param("date") LocalDate date);
}

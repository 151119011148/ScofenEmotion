package com.emotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.emotion.entity.DailyRecord;
import com.emotion.vo.ScoreHistoryItem;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/** 一个交易日全局一行（uk_date），所以没有任何按账号取数的自定义查询。 */
public interface DailyRecordMapper extends BaseMapper<DailyRecord> {

    @Insert("INSERT INTO t_daily_score_history(trade_date,model_version,scored_at,temperature,detail_json) "
            + "VALUES(#{tradeDate},#{scoreModelVersion},#{scoredAt},#{temperature},#{scoreDetailJson})")
    int archiveScore(DailyRecord record);

    @Select("SELECT score_detail_json FROM t_daily_record WHERE trade_date=#{date}")
    String currentScoreDetail(@Param("date") LocalDate date);

    @Select("SELECT id,trade_date,model_version,scored_at,temperature FROM t_daily_score_history "
            + "WHERE trade_date=#{date} ORDER BY id DESC LIMIT 100")
    List<ScoreHistoryItem> scoreHistory(@Param("date") LocalDate date);

    @Select("SELECT detail_json FROM t_daily_score_history WHERE id=#{id}")
    String archivedScore(@Param("id") Long id);
}

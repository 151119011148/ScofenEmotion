package com.emotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.emotion.entity.CandidateT1;
import org.apache.ibatis.annotations.Insert;

public interface CandidateT1Mapper extends BaseMapper<CandidateT1> {

    @Insert("INSERT INTO t_candidate_t1 (strategy_id, run_id, trade_date, code, board, t1_date, "
            + "t1_open, gap_pct, t1_change_pct, t1_pool, promoted, max_chg, updated_at) VALUES "
            + "(#{strategyId},#{runId},#{tradeDate},#{code},#{board},#{t1Date},"
            + "#{t1Open},#{gapPct},#{t1ChangePct},#{t1Pool},#{promoted},#{maxChg},#{updatedAt}) "
            + "ON DUPLICATE KEY UPDATE t1_date=VALUES(t1_date), t1_open=VALUES(t1_open), gap_pct=VALUES(gap_pct),"
            + " t1_change_pct=VALUES(t1_change_pct), t1_pool=VALUES(t1_pool), promoted=VALUES(promoted),"
            + " max_chg=VALUES(max_chg), updated_at=VALUES(updated_at)")
    int upsert(CandidateT1 row);
}

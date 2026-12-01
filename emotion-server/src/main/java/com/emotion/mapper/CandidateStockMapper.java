package com.emotion.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.emotion.entity.CandidateStock;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.util.List;

/** 历次发布的候选池明细。空批次也应能替换此前的结果。 */
public interface CandidateStockMapper extends BaseMapper<CandidateStock> {

    String PUBLISHED = "dry_run=0 AND status IN ('SUCCESS','EMPTY')";
    String DAY_RUN = "SELECT MAX(id) FROM t_strategy_run WHERE strategy_id=#{strategyId} "
            + "AND trade_date=#{date} AND " + PUBLISHED;

    @Select("SELECT * FROM t_candidate_stock WHERE run_id=(" + DAY_RUN + ") ORDER BY rank_no")
    List<CandidateStock> listOfDay(@Param("strategyId") Long strategyId, @Param("date") LocalDate date);

    @Select("SELECT code FROM t_candidate_stock WHERE run_id=(" + DAY_RUN + ") ORDER BY rank_no")
    List<String> listCodesOfDay(@Param("strategyId") Long strategyId, @Param("date") LocalDate date);

    @Select("SELECT MAX(c.trade_date) FROM t_candidate_stock c "
            + "JOIN (SELECT MAX(id) id FROM t_strategy_run WHERE strategy_id=#{strategyId} AND "
            + PUBLISHED + " GROUP BY trade_date) p ON c.run_id=p.id WHERE c.trade_date < #{date}")
    LocalDate prevCandidateDate(@Param("strategyId") Long strategyId, @Param("date") LocalDate date);

    @Select("SELECT MAX(trade_date) FROM t_strategy_run WHERE strategy_id=#{strategyId} AND " + PUBLISHED)
    LocalDate latestPublishedDate(@Param("strategyId") Long strategyId);

    @Select("SELECT c.* FROM t_candidate_stock c "
            + "JOIN (SELECT MAX(id) id FROM t_strategy_run WHERE strategy_id=#{strategyId} AND "
            + PUBLISHED + " AND trade_date BETWEEN #{from} AND #{to} GROUP BY trade_date) p ON c.run_id=p.id "
            + "ORDER BY c.trade_date,c.rank_no")
    List<CandidateStock> publishedBetween(@Param("strategyId") Long strategyId,
                                          @Param("from") LocalDate from, @Param("to") LocalDate to);
}

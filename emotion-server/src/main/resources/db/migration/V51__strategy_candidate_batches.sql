ALTER TABLE t_candidate_t1
    ADD COLUMN run_id BIGINT DEFAULT NULL,
    DROP INDEX uk_strategy_date_code,
    ADD UNIQUE KEY uk_run_code (run_id, code),
    ADD INDEX idx_strategy_date_code (strategy_id, trade_date, code);

UPDATE t_candidate_t1 t
JOIN t_candidate_stock c ON c.strategy_id=t.strategy_id AND c.trade_date=t.trade_date
    AND c.code=t.code AND c.board <=> t.board
JOIN t_strategy_run r ON r.id=c.run_id AND r.dry_run=0 AND r.status='SUCCESS'
SET t.run_id=c.run_id;

ALTER TABLE t_strategy_run
    ADD INDEX idx_strategy_date_status (strategy_id, trade_date, dry_run, status, id);

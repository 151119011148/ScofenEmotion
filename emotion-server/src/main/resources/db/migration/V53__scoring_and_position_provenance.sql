ALTER TABLE t_daily_record
    ADD COLUMN score_detail_json MEDIUMTEXT DEFAULT NULL,
    ADD COLUMN score_model_version CHAR(64) DEFAULT NULL,
    ADD COLUMN scored_at DATETIME DEFAULT NULL;

ALTER TABLE t_candidate_stock
    ADD COLUMN position_base DECIMAL(14,8) DEFAULT NULL,
    ADD COLUMN position_temperature DECIMAL(6,2) DEFAULT NULL,
    ADD COLUMN position_score_version CHAR(64) DEFAULT NULL,
    ADD COLUMN position_evaluated_at DATETIME DEFAULT NULL;

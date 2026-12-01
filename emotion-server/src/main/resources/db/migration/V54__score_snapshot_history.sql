CREATE TABLE IF NOT EXISTS t_daily_score_history (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    trade_date DATE NOT NULL,
    model_version CHAR(64) NOT NULL,
    scored_at DATETIME NOT NULL,
    temperature DECIMAL(6,2) DEFAULT NULL,
    detail_json MEDIUMTEXT NOT NULL,
    INDEX idx_date_history (trade_date, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE t_candidate_stock
    ADD COLUMN position_score_at DATETIME DEFAULT NULL;

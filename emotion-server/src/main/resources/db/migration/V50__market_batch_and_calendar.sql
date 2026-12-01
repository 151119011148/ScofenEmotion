CREATE TABLE IF NOT EXISTS t_market_pool_batch (
    trade_date DATE PRIMARY KEY,
    closed TINYINT NOT NULL DEFAULT 0,
    written_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO t_trading_holidays (trade_date, reason) VALUES
('2026-02-16', '春节'), ('2026-02-17', '春节'), ('2026-02-18', '春节'),
('2026-02-19', '春节'), ('2026-02-20', '春节'), ('2026-02-23', '春节');

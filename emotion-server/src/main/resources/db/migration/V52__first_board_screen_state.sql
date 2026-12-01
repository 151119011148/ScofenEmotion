CREATE TABLE IF NOT EXISTS t_first_board_screen_state (
    trade_date DATE PRIMARY KEY,
    status VARCHAR(24) NOT NULL,
    missing_count INT NOT NULL DEFAULT 0,
    mismatch_count INT NOT NULL DEFAULT 0,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at DATETIME DEFAULT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

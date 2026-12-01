ALTER TABLE t_position_history
    ADD COLUMN executed TINYINT DEFAULT NULL,
    ADD COLUMN actual_action VARCHAR(60) DEFAULT NULL;

-- 仅在选定的空模拟库内手动执行。先执行 SET @station_id='W-SC' 等，
-- 数据库名由调用方指定。存在旧表时直接报错，不修改已有站点或清空历史。
CREATE TABLE p01_station (
    singleton TINYINT PRIMARY KEY CHECK (singleton = 1),
    station_id VARCHAR(8) NOT NULL CHECK (station_id IN ('W-S', 'W-C', 'W-SC')),
    schema_version INT NOT NULL,
    simulation BOOLEAN NOT NULL
) ENGINE=InnoDB;

-- 阶段 01 的单块原帧日志。后续 02 的明细、序号、指针和事务另建表。
CREATE TABLE p01_sample (
    seq BIGINT AUTO_INCREMENT PRIMARY KEY,
    sample_id CHAR(36) NOT NULL UNIQUE,
    request_id CHAR(36) NOT NULL UNIQUE,
    run_id CHAR(36) NOT NULL,
    bus_id VARCHAR(32) NOT NULL,
    device_id VARCHAR(32) NOT NULL,
    module VARCHAR(16) NOT NULL,
    profile VARCHAR(32) NOT NULL,
    block_code CHAR(3) NOT NULL,
    sent_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    raw_frame VARBINARY(135) NOT NULL,
    INDEX device_history (device_id, module, seq)
) ENGINE=InnoDB;
INSERT INTO p01_station VALUES (1, @station_id, 1, TRUE);

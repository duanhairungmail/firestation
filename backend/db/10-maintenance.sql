-- 单站一库。设置按版本追加，运行账号不能回写旧版本或删除日志。
CREATE TABLE station_settings (
    revision BIGINT PRIMARY KEY,
    refresh_seconds INT NOT NULL CHECK (refresh_seconds IN (1,2,5,10,30)),
    smoke_size INT NOT NULL CHECK (smoke_size IN (2,4,6,8,16)),
    current_size INT NOT NULL CHECK (current_size IN (2,4,6,8,16)),
    view_mode VARCHAR(8) NOT NULL CHECK (view_mode IN ('cards','list')),
    measurements INT NOT NULL CHECK (measurements BETWEEN 1 AND 1200),
    alarms INT NOT NULL CHECK (alarms BETWEEN 1 AND 1200),
    logs INT NOT NULL CHECK (logs BETWEEN 1 AND 1200),
    updated_at BIGINT NOT NULL,
    request_id VARCHAR(36) NOT NULL UNIQUE
);
INSERT INTO station_settings VALUES (1,2,8,6,'cards',6,6,6,0,'initial');

CREATE TABLE station_log (
    request_id VARCHAR(36) PRIMARY KEY,
    logged_at BIGINT NOT NULL,
    category VARCHAR(8) NOT NULL,
    actor VARCHAR(16) NOT NULL,
    action_name VARCHAR(64) NOT NULL,
    target_name VARCHAR(96) NOT NULL,
    http_status INT NOT NULL
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;
CREATE INDEX station_log_time ON station_log(logged_at,request_id);

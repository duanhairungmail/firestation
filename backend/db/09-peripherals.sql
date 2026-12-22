-- 模拟专线的物理设备、读回和低压事件。模块可见性与采样序号独立。
CREATE TABLE peripheral_state (
    kind VARCHAR(2) PRIMARY KEY,
    latest_seq BIGINT NOT NULL DEFAULT 0,
    low_count BIGINT NOT NULL DEFAULT 0,
    interrupted VARCHAR(64) NOT NULL DEFAULT '',
    active_id VARCHAR(36),
    smoke_view VARCHAR(8) NOT NULL DEFAULT 'bound',
    current_view VARCHAR(8) NOT NULL DEFAULT 'bound',
    revision BIGINT NOT NULL DEFAULT 0
);
INSERT INTO peripheral_state(kind) VALUES ('ac'),('dc'),('io');

CREATE TABLE peripheral_sample (
    kind VARCHAR(2) NOT NULL,
    block_seq BIGINT NOT NULL,
    sample_id VARCHAR(36) NOT NULL UNIQUE,
    request_id VARCHAR(36) NOT NULL UNIQUE,
    run_id VARCHAR(36) NOT NULL,
    received_at BIGINT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY(kind,block_seq)
);
CREATE INDEX peripheral_time ON peripheral_sample(kind,received_at,block_seq);

CREATE TABLE meter_alarm (
    alarm_id VARCHAR(36) PRIMARY KEY,
    kind VARCHAR(2) NOT NULL,
    started_at BIGINT NOT NULL,
    recovered_at BIGINT,
    confirmed_at BIGINT,
    confirmed_by VARCHAR(32),
    FOREIGN KEY (alarm_id) REFERENCES peripheral_sample(sample_id)
);
CREATE INDEX meter_time ON meter_alarm(kind,started_at);

CREATE TABLE io_link (
    device_id VARCHAR(32) NOT NULL,
    loop_no INTEGER NOT NULL,
    signal_type VARCHAR(12) NOT NULL,
    channel_no INTEGER NOT NULL CHECK (channel_no BETWEEN 0 AND 4),
    PRIMARY KEY (device_id,loop_no,signal_type)
);
CREATE TABLE peripheral_issue (
    issue_id VARCHAR(36) PRIMARY KEY,
    bus_id VARCHAR(32) NOT NULL,
    request_id VARCHAR(36),
    reason VARCHAR(64) NOT NULL,
    started_at BIGINT NOT NULL,
    ended_at BIGINT NOT NULL,
    event_count BIGINT NOT NULL
);

-- 独立模拟站的增量表。按站分库，不修改原有采集表与 schema_version。
CREATE TABLE sim_alarm (
    alarm_id VARCHAR(36) PRIMARY KEY,
    active_key VARCHAR(96) UNIQUE,
    device_id VARCHAR(32) NOT NULL,
    module VARCHAR(16) NOT NULL,
    loop_no INT NOT NULL,
    location VARCHAR(128),
    alarm_type VARCHAR(32) NOT NULL,
    rule_version VARCHAR(32) NOT NULL,
    first_at BIGINT NOT NULL,
    last_at BIGINT NOT NULL,
    occurrences BIGINT NOT NULL,
    last_batch VARCHAR(36) NOT NULL,
    last_frame VARCHAR(64) NOT NULL,
    confirmed_at BIGINT,
    confirmed_by VARCHAR(32),
    recovered_at BIGINT
);
CREATE INDEX sim_alarm_history ON sim_alarm(first_at, alarm_id);
CREATE INDEX sim_alarm_device ON sim_alarm(device_id, recovered_at);

CREATE TABLE sim_alarm_log (
    alarm_id VARCHAR(36) NOT NULL,
    change_kind VARCHAR(16) NOT NULL,
    changed_at BIGINT NOT NULL,
    actor VARCHAR(32) NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    evidence VARCHAR(64),
    PRIMARY KEY (alarm_id, change_kind),
    FOREIGN KEY (alarm_id) REFERENCES sim_alarm(alarm_id)
);

-- 请求号全站唯一，先持久化再发送。重启时未完成的操作只允许核查，绝不补发。
CREATE TABLE sim_control (
    request_id VARCHAR(36) PRIMARY KEY,
    device_id VARCHAR(32) NOT NULL,
    command_name VARCHAR(24) NOT NULL,
    actor VARCHAR(32) NOT NULL,
    started_at BIGINT NOT NULL,
    finished_at BIGINT,
    outcome VARCHAR(24) NOT NULL,
    -- 12 字参数整组写的 RTU 帧为 33 字节，十六进制保存需要 66 个字符。
    request_frame VARCHAR(96) NOT NULL,
    response_frame VARCHAR(64)
);
CREATE INDEX sim_control_time ON sim_control(started_at, request_id);

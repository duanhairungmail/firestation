-- 单站一库。参考值按级别顺序保存，空值表示尚未设置。
CREATE TABLE alarm_reference (
    config_id INT PRIMARY KEY,
    revision BIGINT NOT NULL,
    level_values VARCHAR(32),
    updated_at BIGINT NOT NULL
);
INSERT INTO alarm_reference(config_id,revision,updated_at) VALUES (1,0,0);

CREATE TABLE alarm_template (
    template_id VARCHAR(36) PRIMARY KEY,
    module VARCHAR(16) NOT NULL,
    signal_type VARCHAR(32) NOT NULL,
    content VARCHAR(200) NOT NULL,
    revision BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    removed INT NOT NULL DEFAULT 0
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;

CREATE TABLE alarm_rule (
    rule_id VARCHAR(36) PRIMARY KEY,
    device_id VARCHAR(32) NOT NULL,
    module VARCHAR(16) NOT NULL,
    loop_no INT NOT NULL CHECK (loop_no BETWEEN 0 AND 6),
    signal_type VARCHAR(32) NOT NULL,
    threshold INT NOT NULL CHECK (threshold BETWEEN 1 AND 5),
    template_id VARCHAR(36),
    sound_enabled INT NOT NULL,
    enabled INT NOT NULL,
    revision BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    removed INT NOT NULL DEFAULT 0,
    FOREIGN KEY (template_id) REFERENCES alarm_template(template_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;
CREATE INDEX alarm_rule_target ON alarm_rule(device_id,removed,signal_type,loop_no);

-- 仅自定义规则产生快照。旧事件及未配置设备继续使用内置判定和声音。
CREATE TABLE alarm_snapshot (
    alarm_id VARCHAR(36) PRIMARY KEY,
    rule_id VARCHAR(36) NOT NULL,
    template_id VARCHAR(36),
    threshold INT NOT NULL CHECK (threshold BETWEEN 1 AND 5),
    content VARCHAR(320) NOT NULL,
    sound_enabled INT NOT NULL,
    FOREIGN KEY (rule_id) REFERENCES alarm_rule(rule_id),
    FOREIGN KEY (template_id) REFERENCES alarm_template(template_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;
CREATE INDEX alarm_snapshot_rule ON alarm_snapshot(rule_id);
CREATE INDEX alarm_snapshot_template ON alarm_snapshot(template_id);

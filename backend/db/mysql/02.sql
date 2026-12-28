-- 仅在全新、独立的模拟库执行一次。故意不写 DROP 或 IF NOT EXISTS，防止半套旧结构被当作新库。
-- 使用有界、区分大小写的标识，UTC 毫秒不经驱动的日期和时区转换。
CREATE TABLE station (
    singleton INT PRIMARY KEY CHECK (singleton = 1),
    station_id VARCHAR(8) NOT NULL UNIQUE,
    mode VARCHAR(2) NOT NULL CHECK (mode IN ('S','C','SC')),
    zone_id VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL,
    schema_version INT NOT NULL,
    simulation INT NOT NULL CHECK (simulation IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE gateway (
    gateway_id VARCHAR(32) PRIMARY KEY,
    station_id VARCHAR(8) NOT NULL,
    gate_key VARCHAR(32) NOT NULL UNIQUE,
    up_topic VARCHAR(128) NOT NULL UNIQUE,
    down_topic VARCHAR(128) NOT NULL UNIQUE,
    CHECK (up_topic <> down_topic),
    FOREIGN KEY (station_id) REFERENCES station(station_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE bus (
    bus_id VARCHAR(32) PRIMARY KEY,
    gateway_id VARCHAR(32) NOT NULL,
    port_no INT NOT NULL CHECK (port_no > 0),
    timeout_ms INT NOT NULL CHECK (timeout_ms > 0),
    guard_ms INT NOT NULL CHECK (guard_ms > 0),
    UNIQUE (gateway_id),
    UNIQUE (bus_id,gateway_id),
    FOREIGN KEY (gateway_id) REFERENCES gateway(gateway_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 固化物理归属。历史批次的复合外键使已有采样的设备不能被原地重绑到其他从站。
CREATE TABLE device (
    device_id VARCHAR(32) PRIMARY KEY,
    bus_id VARCHAR(32) NOT NULL,
    slave_addr INT NOT NULL CHECK (slave_addr BETWEEN 1 AND 247),
    module VARCHAR(16) NOT NULL CHECK (module IN ('smoke','current')),
    name VARCHAR(64) NOT NULL,
    profile_version VARCHAR(32) NOT NULL,
    gateway_id VARCHAR(32) NOT NULL,
    FOREIGN KEY (gateway_id) REFERENCES gateway(gateway_id),
    FOREIGN KEY (bus_id,gateway_id) REFERENCES bus(bus_id,gateway_id),
    UNIQUE (gateway_id,slave_addr),
    UNIQUE (device_id,bus_id,slave_addr,module,profile_version),
    FOREIGN KEY (bus_id) REFERENCES bus(bus_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE device_loop (
    device_id VARCHAR(32) NOT NULL,
    loop_no INT NOT NULL CHECK (loop_no BETWEEN 1 AND 6),
    location VARCHAR(128),
    enabled INT NOT NULL CHECK (enabled IN (0,1)),
    PRIMARY KEY (device_id,loop_no),
    FOREIGN KEY (device_id) REFERENCES device(device_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 注册地址与业务键双向唯一。完整组合键供明细引用，已使用的地址、归属和规则均不能改写。
CREATE TABLE point_definition (
    profile_version VARCHAR(32) NOT NULL,
    block_code VARCHAR(3) NOT NULL,
    address INT NOT NULL CHECK (address BETWEEN 0 AND 65535),
    metric_key VARCHAR(32) NOT NULL,
    scope_no INT NOT NULL CHECK (scope_no BETWEEN 0 AND 6),
    rule_version VARCHAR(32) NOT NULL,
    PRIMARY KEY (profile_version,block_code,address),
    UNIQUE (profile_version,scope_no,metric_key),
    UNIQUE (profile_version,block_code,address,scope_no,metric_key,rule_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE sample_batch (
    sample_id VARCHAR(36) PRIMARY KEY,
    request_id VARCHAR(36) NOT NULL UNIQUE,
    run_id VARCHAR(36) NOT NULL,
    bus_id VARCHAR(32) NOT NULL,
    device_id VARCHAR(32) NOT NULL,
    slave_addr INT NOT NULL,
    module VARCHAR(16) NOT NULL,
    profile_version VARCHAR(32) NOT NULL,
    block_code VARCHAR(3) NOT NULL,
    block_seq BIGINT NOT NULL CHECK (block_seq > 0),
    function_code INT NOT NULL CHECK (function_code IN (3,4)),
    start_addr INT NOT NULL CHECK (start_addr BETWEEN 0 AND 65535),
    word_count INT NOT NULL CHECK (word_count BETWEEN 1 AND 125),
    sent_at BIGINT NOT NULL,
    received_at BIGINT NOT NULL,
    raw_frame BLOB NOT NULL,
    FOREIGN KEY (device_id,bus_id,slave_addr,module,profile_version)
        REFERENCES device(device_id,bus_id,slave_addr,module,profile_version),
    UNIQUE (device_id,block_code,block_seq),
    UNIQUE (device_id,block_code,block_seq,sample_id),
    UNIQUE (sample_id,profile_version,block_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX batch_history ON sample_batch(device_id,block_code,received_at,block_seq,sample_id);
CREATE INDEX device_recent ON sample_batch(device_id,received_at,block_seq,sample_id);

CREATE TABLE sample_value (
    sample_id VARCHAR(36) NOT NULL,
    scope_no INT NOT NULL CHECK (scope_no BETWEEN 0 AND 6),
    metric_key VARCHAR(32) NOT NULL,
    address INT NOT NULL CHECK (address BETWEEN 0 AND 65535),
    raw_uint16 INT NOT NULL CHECK (raw_uint16 BETWEEN 0 AND 65535),
    rule_version VARCHAR(32) NOT NULL,
    quality VARCHAR(16) NOT NULL CHECK (quality IN ('VALID','RAW_ONLY')),
    profile_version VARCHAR(32) NOT NULL,
    block_code VARCHAR(3) NOT NULL,
    PRIMARY KEY (sample_id,scope_no,metric_key),
    UNIQUE (sample_id,address),
    FOREIGN KEY (sample_id,profile_version,block_code)
        REFERENCES sample_batch(sample_id,profile_version,block_code),
    FOREIGN KEY (profile_version,block_code,address,scope_no,metric_key,rule_version)
        REFERENCES point_definition(profile_version,block_code,address,scope_no,metric_key,rule_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 指针冗余序号，允许单条条件 UPDATE。四列一起引用，不能把其他设备或旧批次冒充新序号。
CREATE TABLE latest_block (
    device_id VARCHAR(32) NOT NULL,
    block_code VARCHAR(3) NOT NULL,
    block_seq BIGINT NOT NULL,
    sample_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (device_id,block_code),
    FOREIGN KEY (device_id,block_code,block_seq,sample_id)
        REFERENCES sample_batch(device_id,block_code,block_seq,sample_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 无响应时没有可引用的批次。以请求号追踪故障，区间内多个同类拒收只写一行。
CREATE TABLE acquisition_event (
    event_id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    bus_id VARCHAR(32) NOT NULL,
    request_id VARCHAR(36),
    reason VARCHAR(32) NOT NULL,
    started_at BIGINT NOT NULL,
    ended_at BIGINT NOT NULL,
    event_count BIGINT NOT NULL CHECK (event_count > 0),
    FOREIGN KEY (bus_id) REFERENCES bus(bus_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE INDEX event_timeline ON acquisition_event(bus_id,started_at);

-- END COMMON DDL
-- 只识别三种模拟库名。其他库名触发 NOT NULL，启动校验还会再次核对配置。
INSERT INTO station (singleton,station_id,mode,zone_id,created_at,schema_version,simulation)
SELECT 1, CONCAT('W-',m), m, 'Asia/Shanghai', CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS SIGNED), 2, 1
FROM (SELECT CASE DATABASE() WHEN 'firestation_sim_s' THEN 'S'
       WHEN 'firestation_sim_c' THEN 'C' WHEN 'firestation_sim_sc' THEN 'SC' END AS m) modes;

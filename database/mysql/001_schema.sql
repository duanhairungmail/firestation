-- 仅用于已核实的空库。执行工具必须在首个错误处停止。
CREATE TABLE schema_version (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    version_no INTEGER NOT NULL
) ENGINE=InnoDB;

CREATE TABLE station (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    station_name VARCHAR(128) NOT NULL
) ENGINE=InnoDB;

CREATE TABLE station_module (
    station_id INTEGER NOT NULL,
    module_code VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL CHECK (module_code IN ('smoke', 'current')),
    PRIMARY KEY (station_id, module_code),
    FOREIGN KEY (station_id) REFERENCES station(id)
) ENGINE=InnoDB;

CREATE TABLE station_runtime (
    station_id INTEGER PRIMARY KEY,
    run_epoch BIGINT NOT NULL CHECK (run_epoch >= 0),
    FOREIGN KEY (station_id) REFERENCES station(id)
) ENGINE=InnoDB;

INSERT INTO schema_version (id, version_no) VALUES (1, 1);
-- 站点、启用集合和运行批次初值在安装选择确认后由建站事务写入。

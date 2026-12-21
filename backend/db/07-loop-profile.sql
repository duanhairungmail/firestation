-- 每次电流设备资料提交对应六行快照，原设备删除后修订仍保留，重建同号设备不会继承旧资料。
CREATE TABLE loop_profile (
    revision BIGINT NOT NULL,
    loop_no INT NOT NULL CHECK (loop_no BETWEEN 1 AND 6),
    alias_name VARCHAR(64) NOT NULL,
    location VARCHAR(128) NOT NULL,
    enabled INT NOT NULL CHECK (enabled IN (0,1)),
    start_point VARCHAR(100) NOT NULL,
    end_point VARCHAR(100) NOT NULL,
    cable_model VARCHAR(64) NOT NULL,
    specification VARCHAR(100) NOT NULL,
    PRIMARY KEY (revision,loop_no),
    FOREIGN KEY (revision) REFERENCES network_change(revision)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;

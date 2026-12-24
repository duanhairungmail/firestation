-- 本站用户。保留 admin 为启动环境提供的恢复账号，表内不保存其凭据。
CREATE TABLE station_user (
    account VARCHAR(16) PRIMARY KEY,
    display_name VARCHAR(48) NOT NULL,
    role_code VARCHAR(8) NOT NULL CHECK (role_code IN ('admin','oper','audit')),
    salt_hex VARCHAR(32) NOT NULL,
    verifier VARCHAR(64) NOT NULL,
    revision VARCHAR(36) NOT NULL
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;

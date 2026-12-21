-- 两库通用。每次保存追加一个完整版本，历史行同时记录操作者和请求号。
-- 运行账号仅需 SELECT、INSERT，不授予修改安装配置或改写历史版本的权限。
CREATE TABLE station_profile (
    station_id VARCHAR(8) NOT NULL,
    revision BIGINT NOT NULL CHECK (revision > 0),
    display_name VARCHAR(100) NOT NULL,
    station_code VARCHAR(64) NOT NULL,
    address VARCHAR(256) NOT NULL,
    platform_server VARCHAR(256) NOT NULL,
    platform_mqtt VARCHAR(256) NOT NULL,
    platform_user VARCHAR(64) NOT NULL,
    updated_at BIGINT NOT NULL,
    updated_by VARCHAR(32) NOT NULL,
    request_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (station_id, revision),
    FOREIGN KEY (station_id) REFERENCES station(station_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;

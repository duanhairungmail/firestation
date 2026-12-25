-- 每个站独占一库。保留原有物理外键，附加资料和审计版本随同一笔事务追加。
CREATE TABLE network_change (
    revision BIGINT PRIMARY KEY CHECK (revision > 0),
    station_id VARCHAR(8) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    object_id VARCHAR(32) NOT NULL,
    business_code VARCHAR(32),
    action_name VARCHAR(16) NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    binding_info VARCHAR(256) NOT NULL,
    enabled INT NOT NULL CHECK (enabled IN (0,1)),
    location VARCHAR(100) NOT NULL,
    manufacturer VARCHAR(100) NOT NULL,
    model VARCHAR(100) NOT NULL,
    owner_name VARCHAR(100) NOT NULL,
    phone VARCHAR(32) NOT NULL,
    site_address VARCHAR(100) NOT NULL,
    remarks VARCHAR(256) NOT NULL,
    sort_no INT NOT NULL,
    changed_at BIGINT NOT NULL,
    changed_by VARCHAR(32) NOT NULL,
    request_id VARCHAR(36) NOT NULL UNIQUE,
    FOREIGN KEY (station_id) REFERENCES station(station_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;
CREATE INDEX network_object ON network_change(kind,object_id,revision);

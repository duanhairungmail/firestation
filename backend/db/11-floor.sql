-- 每站共用一棵区域树。先执行本脚本，再按数据库选择对应的 11-image.sql。
CREATE TABLE floor_state (
    station_id VARCHAR(8) PRIMARY KEY,
    revision BIGINT NOT NULL,
    FOREIGN KEY (station_id) REFERENCES station(station_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;
INSERT INTO floor_state SELECT station_id,0 FROM station;

CREATE TABLE floor_area (
    station_id VARCHAR(8) NOT NULL,
    area_id BIGINT NOT NULL,
    parent_id BIGINT,
    area_name VARCHAR(64) NOT NULL,
    PRIMARY KEY (station_id,area_id),
    FOREIGN KEY (station_id) REFERENCES station(station_id),
    FOREIGN KEY (station_id,parent_id) REFERENCES floor_area(station_id,area_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;
-- 0 是不可移动的站点根，显示名称取站点档案。
INSERT INTO floor_area SELECT station_id,0,NULL,station_id FROM station;

CREATE TABLE floor_plan (
    station_id VARCHAR(8) NOT NULL,
    plan_id BIGINT NOT NULL,
    area_id BIGINT NOT NULL,
    plan_name VARCHAR(64) NOT NULL,
    image_version BIGINT NOT NULL,
    mime_type VARCHAR(16) NOT NULL,
    width_px INT NOT NULL,
    height_px INT NOT NULL,
    PRIMARY KEY (station_id,plan_id),
    FOREIGN KEY (station_id,area_id) REFERENCES floor_area(station_id,area_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;

-- 0 仅在库内代表整机。旧点保留标注时的图版，换图不会自动确认。
CREATE TABLE floor_mark (
    station_id VARCHAR(8) NOT NULL,
    device_id VARCHAR(32) NOT NULL,
    scope_no INT NOT NULL CHECK (scope_no BETWEEN 0 AND 6),
    plan_id BIGINT NOT NULL,
    image_version BIGINT NOT NULL,
    pos_x DECIMAL(12,10) NOT NULL CHECK (pos_x BETWEEN 0 AND 1),
    pos_y DECIMAL(12,10) NOT NULL CHECK (pos_y BETWEEN 0 AND 1),
    PRIMARY KEY (station_id,device_id,scope_no),
    FOREIGN KEY (station_id,plan_id) REFERENCES floor_plan(station_id,plan_id),
    FOREIGN KEY (device_id) REFERENCES device(device_id)
) /*! ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin */;

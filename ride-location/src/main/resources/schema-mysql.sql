-- MySQL 8.x 最终形态 schema（docker profile）；H2 默认模式见 schema.sql。位置域无序列。
CREATE TABLE IF NOT EXISTS driver_location (
    driver_id  VARCHAR(32) PRIMARY KEY,
    lat        DOUBLE      NOT NULL,
    lng        DOUBLE      NOT NULL,
    updated_at BIGINT      NOT NULL,
    INDEX idx_driver_location_lat_lng (lat, lng)
);
-- 存量 MySQL 库在线补索引（幂等检查后执行）：
-- ALTER TABLE driver_location ADD INDEX idx_driver_location_lat_lng (lat, lng);

CREATE TABLE IF NOT EXISTS trip_track (
    order_id VARCHAR(32) NOT NULL,
    seq      BIGINT      NOT NULL,
    lat      DOUBLE      NOT NULL,
    lng      DOUBLE      NOT NULL,
    ts       BIGINT      NOT NULL,
    PRIMARY KEY (order_id, seq)
);
START TRANSACTION;
-- 仅用于旧库，停站、备份并核对站库后执行一次。一个网关有多个串口记录时停止升级。
ALTER TABLE bus ADD CONSTRAINT uq_bus_gateway UNIQUE (gateway_id);
ALTER TABLE bus ADD CONSTRAINT uq_bus_pair UNIQUE (bus_id,gateway_id);
ALTER TABLE device ADD COLUMN gateway_id VARCHAR(32);
UPDATE device SET gateway_id=(SELECT b.gateway_id FROM bus b WHERE b.bus_id=device.bus_id);
ALTER TABLE device ALTER COLUMN gateway_id SET NOT NULL;
ALTER TABLE device ADD CONSTRAINT fk_device_gateway FOREIGN KEY (gateway_id) REFERENCES gateway(gateway_id);
ALTER TABLE device ADD CONSTRAINT fk_device_bus_pair FOREIGN KEY (bus_id,gateway_id) REFERENCES bus(bus_id,gateway_id);
ALTER TABLE device ADD CONSTRAINT uq_device_gateway_slave UNIQUE (gateway_id,slave_addr);
COMMIT;

-- 仅在已执行 02-seed.sql 的独立 SC 模拟库中追加第二条线路。
-- 从站 1 与 L1 同号，网关、物理线路、主题和设备标识各自独立。
-- S-B 是初始化编号。追加完成后运行 DeviceIdMigration，再启动站端。
START TRANSACTION;
INSERT INTO gateway SELECT 'GW2',station_id,'sim-b','firetopic/sim-b/up','firetopic/sim-b/down'
FROM station WHERE mode='SC' AND simulation=1;
INSERT INTO bus SELECT 'L2','GW2',1,timeout_ms,guard_ms FROM bus WHERE bus_id='L1';
INSERT INTO device VALUES ('S-B','L2',1,'smoke','极早期二号','SMOKE-V15-R1','GW2');
COMMIT;

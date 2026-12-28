-- 两库共用的模拟台账。先执行目标数据库的 02.sql。必须在同一个选定的模拟库内运行。
-- S-A、C-A 是初始化编号。装完 06、07 表并按需追加 03 后，运行 DeviceIdMigration 换成 UUID 再启动站端。
START TRANSACTION;
INSERT INTO gateway
SELECT 'GW1',station_id,g,CONCAT('firetopic/',g,'/up'),CONCAT('firetopic/',g,'/down')
FROM (SELECT station_id, CASE mode WHEN 'SC' THEN 'sim-a' WHEN 'S' THEN 'sim-s' ELSE 'sim-c' END AS g FROM station) site;
INSERT INTO bus VALUES ('L1','GW1',1,1200,500);
INSERT INTO device SELECT 'S-A','L1',1,'smoke','极早期一号','SMOKE-V15-R1','GW1' FROM station WHERE mode IN ('SC','S');
INSERT INTO device SELECT 'C-A','L1',2,'current','剩余电流一号','CURRENT-RAW-R1','GW1' FROM station WHERE mode IN ('SC','C');
INSERT INTO device_loop
SELECT device_id,n,NULL,1 FROM device CROSS JOIN
    (SELECT 1 AS n UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6) loops
WHERE module='current';

-- 点表是版本字典，单模块站仅安装所启用设备。未映射位置不生成占位测点。
INSERT INTO point_definition (profile_version,block_code,address,metric_key,scope_no,rule_version) VALUES
    ('SMOKE-V15-R1','S01',1,'smokeline',0,'SMOKE-V15-R1'),
    ('SMOKE-V15-R1','S14',14,'tempsign',0,'SMOKE-V15-R1'),
    ('SMOKE-V15-R1','S14',15,'temperature',0,'SMOKE-V15-R1'),
    ('SMOKE-V15-R1','S14',16,'humidity',0,'SMOKE-V15-R1'),
    ('SMOKE-V15-R1','S14',17,'voltage',0,'SMOKE-V15-R1'),
    ('CURRENT-RAW-R1','C00',4,'statusWord4',0,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C00',5,'statusWord5',0,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',75,'totalLeakage',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',81,'resistiveLeakage',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',87,'powerFactor',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',93,'fundamental',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',94,'h3',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',95,'h5',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',96,'h7',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',97,'h9',1,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',76,'totalLeakage',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',82,'resistiveLeakage',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',88,'powerFactor',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',98,'fundamental',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',99,'h3',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',100,'h5',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',101,'h7',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',102,'h9',2,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',77,'totalLeakage',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',83,'resistiveLeakage',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',89,'powerFactor',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',103,'fundamental',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',104,'h3',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',105,'h5',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',106,'h7',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',107,'h9',3,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',78,'totalLeakage',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',84,'resistiveLeakage',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',90,'powerFactor',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',108,'fundamental',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',109,'h3',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',110,'h5',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',111,'h7',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',112,'h9',4,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',79,'totalLeakage',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',85,'resistiveLeakage',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',91,'powerFactor',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',113,'fundamental',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',114,'h3',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',115,'h5',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',116,'h7',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',117,'h9',5,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',80,'totalLeakage',6,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',86,'resistiveLeakage',6,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',92,'powerFactor',6,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',118,'fundamental',6,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',119,'h3',6,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',120,'h5',6,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',121,'h7',6,'CURRENT-RAW-R1'),
    ('CURRENT-RAW-R1','C72',122,'h9',6,'CURRENT-RAW-R1');
COMMIT;

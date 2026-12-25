-- 仅供已安装旧版 06-network.sql 的站库停站升级，执行一次。
ALTER TABLE network_change ADD COLUMN business_code VARCHAR(32);

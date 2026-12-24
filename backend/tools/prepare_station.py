"""生成空白正式站安装文件。仅写入新目录，不连接数据库或网关。"""
import argparse
from pathlib import Path
import re

DB = Path(__file__).resolve().parents[1] / 'db'


def source(name):
    return (DB / name).read_text(encoding='utf-8')


def installation(engine, site, mode):
    if engine not in ('mysql', 'opengauss') or mode not in ('S', 'C', 'SC') or not re.fullmatch('[A-Z][A-Z0-9]{0,7}', site):
        raise ValueError('请核对数据库类型、模块和站号。站号为大写字母开头的 1～8 位大写字母或数字。')
    schema = 'firestation_prod_' + site.lower()
    user = 'station_prod_' + site.lower()
    mysql = engine == 'mysql'
    # 复用现有建表语句和版本字典。严格限定边界，禁止复制模拟站号、设备或回路。
    base = source(f'{engine}/02.sql')
    ddl = base[base.index('CREATE TABLE station'):base.index('-- END COMMON DDL')]
    seed = source('02-seed.sql')
    points = seed[seed.index('INSERT INTO point_definition'):seed.index('COMMIT;')]
    if 'INSERT ' in ddl or points.count('INSERT ') != 1 or not points.strip().endswith(';'):
        raise ValueError('公共表结构或点表边界有变化，停止生成')
    additions = [source(f) for f in ('05-station-profile.sql', '06-network.sql', '07-loop-profile.sql',
                                     '10-maintenance.sql', '11-floor.sql', f'{engine}/11-image.sql', '12-users.sql')]
    if mysql:
        prologue = f'USE {schema};'
        now = 'CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS SIGNED)'
        role = f"'{user}'@'localhost'"
        prefix = schema
    else:
        prologue = (f"START TRANSACTION;\nSELECT 1 / CASE WHEN current_database()='{schema}' THEN 1 ELSE 0 END;\n"
                    "SET LOCAL search_path TO public;")
        now = 'CAST(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP)*1000 AS BIGINT)'
        role = user
        prefix = 'public'
    sql = [prologue, ddl,
           f"INSERT INTO station VALUES (1,'{site}','{mode}','Asia/Shanghai',{now},2,0);",
           points, *additions]
    # 运行账号由部署方预建，口令不经过生成器。历史样本、操作日志和配置版本均只追加。
    rights = {
        'station': 'SELECT', 'point_definition': 'SELECT',
        'gateway': 'SELECT, INSERT, DELETE, UPDATE (gate_key,up_topic,down_topic)',
        'bus': 'SELECT, INSERT, DELETE, UPDATE (gateway_id,port_no,timeout_ms,guard_ms)',
        'device': 'SELECT, INSERT, DELETE, UPDATE (bus_id,slave_addr,name)',
        'device_loop': 'SELECT, INSERT, DELETE, UPDATE (location,enabled)',
        'latest_block': 'SELECT, INSERT, UPDATE (block_seq,sample_id)',
        'station_user': 'SELECT, INSERT, DELETE, UPDATE (display_name,role_code,salt_hex,verifier,revision)',
        'floor_state': 'SELECT, UPDATE (revision)',
        'floor_area': 'SELECT, INSERT, DELETE, UPDATE (parent_id,area_name)',
        'floor_plan': 'SELECT, INSERT, DELETE, UPDATE (plan_name,image_version,mime_type,width_px,height_px,image_data)',
        'floor_mark': 'SELECT, INSERT, DELETE',
    }
    for table in ('sample_batch', 'sample_value', 'acquisition_event', 'station_profile', 'network_change',
                  'loop_profile', 'station_settings', 'station_log'):
        rights[table] = 'SELECT, INSERT'
    sql.extend(f'GRANT {privileges} ON {prefix}.{table} TO {role};' for table, privileges in rights.items())
    if not mysql:
        sql.append('COMMIT;')
    config = f"""# Pre-create database {schema} and local runtime user {user}.
station.id={site}
station.mode={mode}
station.database={engine}
station.schema={schema}
station.db-port={3306 if mysql else 5432}
station.broker-port=1883
station.period-ms=5000
station.timeout-ms=1200
station.guard-ms=500
station.expiry-ms=15000

# No polling until the measured limit and verified models are supplied.
production.acquisition=commissioning
production.residual-limit-ms=0
# production.smoke-models=
# production.current-models=
"""
    return '\n'.join(sql) + '\n', config


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('engine', choices=['mysql', 'opengauss'])
    parser.add_argument('site')
    parser.add_argument('mode', choices=['S', 'C', 'SC'])
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    try:
        sql, config = installation(args.engine, args.site, args.mode)
        args.output.mkdir(parents=True, exist_ok=False)
        (args.output / 'install.sql').write_text(sql, encoding='utf-8')
        (args.output / 'station.properties').write_text(config, encoding='utf-8')
    except (ValueError, OSError) as exc:
        parser.error(str(exc))
    print(f'已生成 {args.output.resolve()}，请先核对站号、库名和运行账号，再在全新独立库执行一次 install.sql。')

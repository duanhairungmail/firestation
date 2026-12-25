"""临时 MySQL 上固定统计与活动明细之间的提交顺序，不开启采集。"""
import os
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'simulator'))
from lab import app, mysql, port, wait_for, HOST, DB_SECRET, APP_SECRETS, _mysql_tools

SCHEMA = 'firestation_sim_sc'


def check(db, sql, api, public):
    def execute(query):
        return sql('USE ' + SCHEMA + ';' + query)

    def snapshot():
        return api.call('live/alerts') if public else api.call('alarms/snapshot')['data']

    execute("DELETE FROM sim_alarm; INSERT INTO sim_alarm VALUES " + ','.join(
        f"('{i}',NULL,'S-A','smoke',0,'','FAULT_1','test',{i},{i},1,'b','f',NULL,NULL,{1 if i==102 else 'NULL'})"
        for i in range(1,103)))
    # 只挡住明细的 JOIN，等第二条查询已提交给 MySQL 才让另一连接确认并替换一条事件。
    with ThreadPoolExecutor(1) as pool, subprocess.Popen(
            [_mysql_tools()[1], '--no-defaults', '--protocol=TCP', '-h', HOST, '-P', str(db),
             '-up01', '-BN', '--unbuffered', SCHEMA], text=True, stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, env=dict(os.environ, MYSQL_PWD=DB_SECRET)) as barrier:
        barrier.stdin.write("LOCK TABLES alarm_snapshot WRITE;\nSELECT 1;\n")
        barrier.stdin.flush()
        assert barrier.stdout.readline().strip() == '1'
        pending = pool.submit(snapshot)
        try:
            wait_for(lambda: 'JOIN alarm_snapshot' in sql('SHOW FULL PROCESSLIST;', user='station_sc',
                                                           password=APP_SECRETS['sc']).stdout, 3)
            execute("START TRANSACTION; UPDATE sim_alarm SET confirmed_at=1000 WHERE alarm_id='1';"
                    "UPDATE sim_alarm SET recovered_at=1000 WHERE alarm_id='2';"
                    "UPDATE sim_alarm SET recovered_at=NULL WHERE alarm_id='102'; COMMIT;")
        finally:
            barrier.stdin.close()
            barrier.wait(timeout=5)
        before = pending.result()
    after = snapshot()
    for data, count, missing in ((before,102,'102'), (after,101,'2')):
        events = {row['alarmId']: row for row in data['active']}
        assert data['unconfirmed'] == count and len(events) == 101 and missing not in events
        assert events['1']['confirmedAt'] == (None if data is before else 1000)
        assert ('confirmedBy' in events['1']) != public
    print('PASS', '公共屏' if public else '管理员', '跨事务确认、等量替换、101 条活动、已恢复未确认')


if __name__ == '__main__':
    with mysql() as (db, sql), app(db, port(), extra=['--simulation.operations-enabled=true',
                                                    '--simulation.polling-enabled=false']) as api:
        check(db, sql, api, True)
        api.login()
        check(db, sql, api, False)

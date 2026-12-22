"""P11 · 仅操作独立临时库。覆盖版本冲突、影响区间、日志脱敏和浏览器交互。"""
import json
import socket
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from threading import Event
from urllib.parse import urlencode

from integration import ADMIN, HOST, app, mysql, simulate, wait_for
from lab import Client


def check(db, sql, port):
    def fixture(statement):
        return sql("USE firestation_sim_sc; " + statement).stdout.strip()

    with app(db, port, name='maintenance.log', period=500) as api:
        for path in ('settings','retention','logs'):
            api.call(path, status=401)
        api.call('retention/preview','POST',{},401)
        api.call('retention','PUT',{},401)
        api.call('settings','PUT',{},401)
        api.call('session','POST',dict(account='private-account', password='private-input'),401)
        station = api.login()
        initial = api.call('settings')
        assert initial['display']==station['display'] and initial['periodMs']==500
        assert initial['policy']==dict(measurements=6,alarms=6,logs=6)
        base = dict(stationId=station['stationId'],version=initial['version'])
        display = base | initial['display'] | dict(refreshSeconds=5,smokeSize=4)
        api.call('settings','PUT',display | dict(refreshSeconds=3),400)
        api.call('settings','PUT',display | dict(stationId='W-C'),400)
        # 拒写审计时不能留下半次保存。
        fixture("CREATE TRIGGER reject_log BEFORE INSERT ON station_log FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test';")
        api.call('settings','PUT',display,503)
        assert api.call('settings')==initial
        fixture("DROP TRIGGER reject_log;")
        saved = api.call('settings','PUT',display)
        assert saved['display']==api.call('station')['display'] and saved['version']==2
        api.call('settings','PUT',display,409)
        draft = dict(base, version=2, measurements=3,alarms=12,logs=1)
        for value in (0,1201,1.5,'6',True):
            api.call('retention/preview','POST',dict(draft,logs=value),400)
        api.call('retention','PUT',draft,400)
        api.call('retention','PUT',dict(draft,proof='bad'),409)
        wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
        def preview():
            return api.call('retention/preview','POST',draft)
        result = preview()
        items = result['items']
        assert items[0]['total']>=4 and items[0]['oldDate'] < items[0]['newDate']
        assert items[1]['oldDate'] > items[1]['newDate'] and items[1]['earliest'] is None
        def millis(day):
            return int(datetime.fromisoformat(day+'T00:00:00+08:00').timestamp()*1000)
        start,end = map(millis,(items[2]['oldDate'],items[2]['newDate']))
        for i,at in enumerate((start-1,start,end-1,end)):
            fixture(f"INSERT INTO station_log VALUES ('edge-{i}',{at},'操作','admin','边界核对','本站',200);")
        assert preview()['items'][2]['affected']==2
        other = Client(api.port)
        other.login()
        payload = dict(draft,proof=result['proof'])
        other.call('retention','PUT',payload,409)
        api.call('retention','PUT',dict(payload,alarms=7),409)
        saved = api.call('retention','PUT',payload)
        assert saved['version']==3 and saved==api.call('retention')
        api.call('retention','PUT',payload,409)
        assert fixture("SELECT COUNT(*) FROM station_log WHERE request_id LIKE 'edge-%';")=='4'
        def logs(**params):
            return api.call('logs?'+urlencode(params))
        entries = logs(limit=100)['items']
        raw = json.dumps(entries)
        assert all(x not in raw for x in (ADMIN,'private-account','private-input',result['proof']))
        assert any(e['action']=='登录' and e['status']==401 and e['actor']=='未认证' for e in entries)
        assert any(e['action']=='站端启动' for e in logs(type='运行')['items'])
        assert len(logs(keyword='边界核对',to=end,**{'from':start})['items'])==2
        assert not logs(keyword='%_')['items']
        assert len(logs(keyword='保存保留策略',type='操作')['items'])>=2
        api.call('logs?type=x',status=400)
        api.call('logs?from=1&to=1',status=400)
        api.call('logs?limit=1&limit=2',status=400)
        for i in range(24):
            fixture(f"INSERT INTO station_log VALUES ('same-{i}',{end},'运行','系统','同毫秒','本站',0);")
        first = logs(keyword='同毫秒',limit=10)
        api.call('logs?cursor='+first['nextCursor'],status=400)
        second = logs(keyword='同毫秒',limit=10,cursor=first['nextCursor'])
        last = logs(keyword='同毫秒',limit=10,cursor=second['nextCursor'])
        assert not last['nextCursor'] and len({e['id'] for p in (first,second,last) for e in p['items']})==24
        # 两个窗口同时基于 v3 保存不同的台数，只能有一个成为 v4。
        def update(client,size):
            body = dict(display,version=saved['version'],currentSize=size)
            return client.call('settings','PUT',body,(200,409))
        with ThreadPoolExecutor(2) as pool:
            changes=list(pool.map(update,(api,other),(4,8)))
        assert len([c for c in changes if c.get('version')==4])==1
        assert len([c for c in changes if c.get('reason')=='MAINTENANCE_409'])==1
        saved=api.call('settings')
        assert saved in changes and saved['policy']['measurements']==3
        fixture("RENAME TABLE station_log TO missing_log;")
        api.call('logs',status=503)
        assert api.call('station')['display']==saved['display']
        fixture("RENAME TABLE missing_log TO station_log;")
        assert logs(keyword='同毫秒')['items']
        print('PASS P11 认证、事务回滚、跨会话、版本冲突、边界、日志脱敏与同毫秒分页',flush=True)
    with app(db, port, name='maintenance-restart.log') as api:
        assert api.login()['display']==saved['display']
        restored=api.call('retention')
        assert restored['periodMs']==2000 and restored==dict(saved,periodMs=2000)
        assert logs(keyword='同毫秒')['items']
        print('PASS 同库重启',flush=True)
        if '--ui' in sys.argv:
            subprocess.run(['node','tests/maintenance-ui.mjs'],input=json.dumps(dict(port=api.port,password=ADMIN)),
                           text=True,check=True,timeout=95)


if __name__=='__main__':
    with mysql() as (db,sql), socket.socket() as listener, ThreadPoolExecutor(1) as pool:
        listener.bind((HOST,0))
        listener.listen()
        stop=Event()
        job=pool.submit(simulate,listener,stop)
        try:
            check(db,sql,listener.getsockname()[1])
        finally:
            stop.set()
            job.result()

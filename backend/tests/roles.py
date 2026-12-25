"""三角色集成回归，只使用 lab 创建的临时数据库和本机模拟站。"""
import json
import secrets
import socket
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from threading import Event

from integration import ADMIN, HOST, app, mysql, simulate
from lab import Client, ROLE_PASSWORDS


def check(db, sql, port):
    with app(db, port, name='roles.log', period=500,
             extra=['--simulation.peripherals-enabled=true',
                    '--simulation.operations-enabled=true']) as root:
        def sign_in(account, password, status=204):
            client = Client(root.port)
            client.call('session','POST',dict(account=account,password=password),status)
            return client

        assert root.call('live/station')['modules']
        public = root.call('live/devices?module=smoke')['items'][0]
        assert set(public)=={'deviceId'}
        device = 'devices/'+public['deviceId']
        assert root.call('live/'+device+'/latest')['siteAddress']==''
        assert 'active' in root.call('live/alerts')
        root.call('alarms/snapshot',status=401)
        root.call(device+'/history?block=S01',status=401)
        root.call('users',status=401)
        root.login()
        assert set(root.call('alarms/snapshot')['data']) == {'status','active','unconfirmed'}
        oper = sign_in('oper',ROLE_PASSWORDS['oper'])
        audit = sign_in('audit',ROLE_PASSWORDS['audit'])
        assert oper.call('workspace')['devices']
        assert set(audit.call('workspace'))=={'name','stationId'}
        for client in (oper,audit):
            for path in ('station','network','settings','users','alarms/snapshot',device+'/frames','retention','station/profile','station/mqtt'):
                client.call(path,status=403)
            for path,method in [('station/profile','PUT'),('station/mqtt','PUT'),('users','POST'),('users','DELETE'),
                                (device+'/controls','POST'),(device+'/settings','POST'),('io/bindings','PUT')]:
                client.call(path,method,{},403)
        oper.call('logs',status=403)
        oper.call('alarms/stats')
        oper.call(device+'/history?block=S01&metric=smokeline')
        assert all(p['type']!='io' for p in oper.call('operator/meters'))
        oper.call('reports/meters?type=ac')
        audit.call('operator/meters',status=403)
        audit.call(device+'/history?block=S01',status=403)
        assert any(row['actor']=='oper' for row in audit.call('logs')['items'])
        audit.call('session','DELETE',status=204)
        audit.call('logs',status=401)
        print('PASS 免登录监控、报表与日志授权、角色隔离',flush=True)

        users = root.call('users')
        assert all(set(u)=={'account','name','role','revision'} for u in users)
        root.call('users','DELETE',next(u for u in users if u['account']=='admin'),400)
        draft = dict(account='shift1',name='测试值班员',role='oper',password=secrets.token_hex(12))
        root.call('users','POST',dict(draft,password='short'),400)
        # 审计记录写入失败时，新增账号也必须一起回滚。
        sql("USE firestation_sim_sc; CREATE TRIGGER reject_user_log BEFORE INSERT ON station_log FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test';")
        try:
            root.call('users','POST',draft,503)
            assert not any(u['account']==draft['account'] for u in root.call('users'))
        finally:
            sql("USE firestation_sim_sc; DROP TRIGGER reject_user_log;")
        saved = root.call('users','POST',draft)
        root.call('users','POST',draft,409)
        member = sign_in(draft['account'], draft['password'])
        member.call('logs',status=403)
        new = root.call('users','PUT',dict(saved,role='audit'))
        member.call('workspace',status=401)
        root.call('users','PUT',saved,409)
        member = sign_in(draft['account'],draft['password'])
        member.call('logs')
        change = dict(new,role='admin',password=secrets.token_hex(12))
        admin = root.call('users','PUT',change)
        member.call('logs',status=401)
        sign_in(draft['account'],draft['password'],401)
        member = sign_in(draft['account'],change['password'])
        member.call('users')
        member.call('users','DELETE',admin,400)
        base = member.call('settings')
        member.call('settings','PUT',dict(base['display'],stationId=base['stationId'],version=base['version'],refreshSeconds=5))
        entries=member.call('logs?keyword=shift1')['items']
        assert any(row['actor']=='shift1' and row['action']=='保存系统设置' for row in entries)
        assert change['password'] not in json.dumps(entries)
        root.call('users','DELETE',admin)
        member.call('station',status=401)
        sign_in(draft['account'],change['password'],401)
        print('PASS 新增、换角色、改密、版本冲突、删除、旧会话失效与操作人',flush=True)
        if '--ui' in sys.argv:
            subprocess.run(['node','tests/roles-ui.mjs'],input=json.dumps(dict(port=root.port,admin=ADMIN,**ROLE_PASSWORDS)),
                           text=True,check=True,timeout=95)
    with app(db,port,mode='c',name='roles-current.log') as restricted:
        assert restricted.call('live/station')['modules']==['current']
        assert restricted.call('live/devices?module=current')['items']
        restricted.call('station',status=401)
        restricted.call('station/profile',status=401)
        restricted.call('session','POST',dict(account='oper',password=ROLE_PASSWORDS['oper']),204)
        restricted.call('operator/meters',status=403)
        restricted.call('reports/meters?type=ac',status=403)
        restricted.call('meters/ac/alarms/confirm','POST',{},403)
        print('PASS 独立站默认只读监测、管理接口需登录、纯剩余电流站无操作员电源权限',flush=True)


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

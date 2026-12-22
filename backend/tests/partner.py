"""V1.1 正文契约与剩余电流扩展。只访问临时站、回环 MQTT 和模拟设备。"""
import http.client
import json
import os
from unittest.mock import patch
import sys
import time
from datetime import datetime, timezone, timedelta
from pathlib import Path
from urllib.parse import urlencode

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "simulator"))
from operations import pumping, station
from lab import ADMIN, ROOT, HOST, TARGET, app, mysql, wait_for
from broker import broker
from gateway import Gateway, TraceRecorder
from devices import DeviceRunner

ROUTES = {
    "W01":"POST /sys/login",
    "W02":"GET /device/deviceinfo/list",
    "W03":"GET /api/getIndexDeviceSummaryList",
    "W04":"GET /index/getDeviceLastData",
    "W05":"GET /index/getDeviceHistoryDataByIdList",
    "W06":"GET /index/getDeviceAlarmList",
    "W07":"GET /index/getAlramHistoryList",
    "W08":"GET /index/getIOLastStatusData",
    "W09":"POST /index/resetAlarm",
    "W10":"POST /index/writeDeviceData",
    "W11":"POST /index/readDeviceData",
    "W12":"GET /index/getMeterLastData",
    "W13":"GET /index/getMeterAlramHistoryList",
    "W14":"POST /index/resetMeterAlarm",
    "C01":"GET /current/device/list",
    "C02":"GET /current/getIndexDeviceSummaryList",
    "C03":"GET /current/getDeviceLastData",
    "C04":"GET /current/getDeviceHistoryDataByIdList",
    "C05":"GET /current/getDeviceAlarmList",
    "C06":"GET /current/getAlarmHistoryList",
    "C07":"POST /current/resetAlarm",
    "C08":"POST /current/writeDeviceData",
}
SPAN = dict(beginDate='2000-01-01 00:00:00', endDate='2099-12-31 23:59:59')


class Partner:
    def __init__(self, api):
        self.api = api
        self.token = ''
        self.covered = set()

    def call(self, key, status=200, **params):
        method, path = ROUTES.get(key,key).split()
        headers = {'Cookie':self.api.cookie}
        if self.token:
            headers['token'] = self.token
        body = urlencode(params,doseq=True)
        if method == 'POST':
            headers['Content-Type'] = 'application/x-www-form-urlencoded'
        elif body:
            path += '?' + body
            body = None
        conn = http.client.HTTPConnection(HOST,self.api.port,timeout=15)
        try:
            conn.request(method,path,body,headers)
            response = conn.getresponse()
            data = response.read()
            assert response.status == status, (key,response.status,status,data[:180] if key!='W01' else '')
            if key not in ROUTES:
                return
            assert response.getheader('Cache-Control')=='no-store'
            payload = json.loads(data)
            if status == 200 or (status==403 and payload['message']=='设备写入未开放'):
                self.covered.add(key)
            if status >= 400:
                assert payload['code']==1 and payload['success'] is False and 'token' not in payload
            return payload
        finally:
            conn.close()

    def login(self):
        self.token = self.call('W01',userName='admin',password=ADMIN)['token']
        assert self.token


def check(api, runner, trace):
    api.login()
    client = Partner(api)
    call = client.call
    # 即使带有登录后的管理员 Cookie，外部入口也必须校验自己的 token。
    for name in ROUTES:
        if name!='W01':
            call(name,401)
    call('W01',401,userName='admin',password='wrong')
    call('W01',400,username='admin',password=ADMIN)
    client.login()
    call('W03',409)
    call('W02',400,pageSize=0)
    call('W02',400,page=[1,2])
    call('W03',409)
    one = call('W02',comAddress=1,pageSize=1)
    assert set(one)=={'code','totalCount','Data'} and one['totalCount']==2
    assert one['Data'][0]['id']=='S-A' and one['Data'][0]['comAddress']=='1'
    assert call('W02',pageSize=1,page=2)['Data'][0]['id']=='S-B'
    assert call('W02',deviceName='不存在')==dict(code=0,totalCount=0,Data=[])
    call('W03',400,deviceType='smoke')
    call('GET /index/getIndexDeviceSummaryList',404)
    call('GET /index/getDeviceReportCurrentMeter',404)
    call('GET /device/deviceinfo/getCableInfo',404)
    other = Partner(api)
    other.login()
    other.call('W03',409)
    call('W04',404,deviceId='C-A')
    call('C03',404,deviceId='S-A')
    call('C03',400,deviceId='C-A',loopNo=7)
    assert call('C01')['Data'][0]['loopNos']==list(range(1,7))
    assert len(call('C02')[0]['loops'])==6
    print('PASS token、清单前置、分页大小写、模块归属与非正文路径',flush=True)

    wait_for(lambda: all(d['comStatus']=='1' and d['alarmType']=='0' for d in call('W03')))
    latest = call('W04',deviceId='S-A')['currentData']
    assert latest['smokeline']=='0' and latest['tempsign']=='1' and latest['temperature']=='325'
    assert latest['humidity']=='0' and latest['voltage']=='2400' and latest['switcha'] is None
    assert latest['alarmtype']=='0' and latest['status']=='0'
    args = dict(deviceId='S-A',deviceType='smoke',
                startTime=datetime.now(timezone(timedelta(hours=8))).strftime('%Y-%m-%d %H:%M:%S'))
    call('W11',400,**(args | dict(startTime='invalid')))
    call('W11',404,**(args | dict(deviceId='C-A')))
    read = call('W11',**args)['currentData']
    assert read['switcha']=='1' and read['fire2flagday']=='200' and read['scene']=='2' and 'test' not in read
    assert call('W04',deviceId='S-A')['currentData']['switcha']=='1'
    assert call('W04',deviceId='S-B')['currentData']['switcha'] is None
    assert len(call('C03',deviceId='C-A')['currentData'])==50
    assert len(call('C03',deviceId='C-A',loopNo=1)['currentData'])==10
    history = dict(SPAN,deviceId='S-A',paramName='smokeline')
    smoke = call('W05',**history)
    assert smoke and all(set(s)=={'dt','paramValue'} and s['paramValue']=='0' for s in smoke)
    assert smoke==sorted(smoke,key=lambda s:s['dt'])
    assert call('W05',**(history | dict(beginDate=smoke[0]['dt'],endDate=smoke[0]['dt'])))
    call('W05',400,**history,deviceType='ac')
    call('W05',400,**(history | dict(paramName='humidity')))
    call('W05',400,deviceId='S-A',paramName='smokeline')
    call('W05',400,**(history | dict(beginDate='2026-02-30 00:00:00')))
    call('W05',400,deviceType='smoke')
    point = call('C04',**SPAN,deviceId='C-A',loopNo=2,paramName='totalLeakage')[0]
    assert point['point']['scopeNo']==2 and str(point['point']['raw'])==point['paramValue']
    call('C04',400,**SPAN,deviceId='C-A',paramName='totalLeakage')
    print('PASS 即时原字、七组主动读参、历史区间、六路及同路径防串查',flush=True)

    assert call('W06')==[] and call('C05')==[]
    runner.inject('S-A',level=3)
    runner.inject('C-A',loops=4,faults=2)
    wait_for(lambda: call('W06') and call('C05'))
    assert [x['alarmType'] for x in call('W06')]==['modbus_smoke_3']
    assert {(e['loopNo'],e['alarmType']) for e in call('C05')}=={(3,'CURRENT_LIMIT'),(0,'FAULT_1')}
    alarm = call('W07',id='S-A')['Data'][0]
    assert alarm['alarmConfirm']=='0' and alarm['alarmData']=='240' and alarm['reset_time'] is None
    assert call('C06',id='C-A')['totalCount']==2
    assert call('W07',id='S-B')['Data']==[]
    call('W07',404,id='C-A')
    for prefix,device,module,addr in [('W','S-A','smoke',1),('C','C-A','current',2)]:
        args = dict(id=device,deviceType=module,address=addr,deviceProtocal='modbus')
        reset,write = ('W09','W10') if prefix=='W' else ('C07','C08')
        call(reset,403,**args,reset=1,resetPwd='test-only')
        call(write,403,**args,switcha=0)
        call(reset,400,**(args | dict(address=7)),reset=1,resetPwd='test-only')
    assert call('W06') and call('C05') and runner.devices['S-A'].resets==0
    assert not [r for r in trace.rows if r['event']=='down' and r['function'] in (5,6,15,16)]
    assert not api.call('devices/S-A/controls')['data']['items']
    event = api.call('alarms/unconfirmed?deviceId=S-A')['data']['items'][0]
    api.call('alarms/'+event['alarmId']+'/confirm','POST',{})
    assert call('W06')==[] and call('C05')
    confirmed = call('W07',id='S-A')['Data'][0]
    assert confirmed['alarmConfirm']=='1' and confirmed['reset_time'] and confirmed['alarmData']=='240'
    assert api.call('alarms/active?deviceId=S-A')['data']['items']
    print('PASS 未确认告警、历史分离和四个设备写入口拒绝，无设备写帧',flush=True)

    io = call('W08')
    assert io['ioStatus']==1 and [io['ioStatus_'+str(i)] for i in range(4)]==[0,0,1,0]
    meters = call('W12')
    assert meters['ac']['dataVoltage']==228.3 and meters['dc']['powerPeak']==8.09
    assert 'powerPeak' not in meters['ac'] and 'dataFrequency' not in meters['dc']
    reading = call('W05',deviceType='ac',pageSize=1,sort='dataTime',dir='asc')
    assert reading['totalCount']>=1 and len(reading['Data'])==1 and reading['Data'][0]['deviceType']=='ac'
    call('W05',400,deviceType='dc',sort='alarmTime')
    runner.peripherals.states.update(ac='low',dc='low')
    wait_for(lambda: all(call('W13',deviceType=k)['totalCount'] for k in ('dc','ac')))
    assert call('W14',deviceType='ac')==dict(success=True,type=0)
    confirmed = call('W13',deviceType='ac')['Data'][0]
    assert confirmed['alarmConfirm']=='1' and confirmed['reset_time']
    assert call('W13',deviceType='dc')['Data'][0]['alarmConfirm']=='0'
    call('W14',deviceType='ac')
    assert call('W13',deviceType='ac')['Data'][0]==confirmed
    assert call('W12')['ac']['alarmStatus']==1
    api.call('peripherals/dc','PUT',dict(revision=0,view='off',module='smoke'))
    assert 'dc' not in call('W12')
    for key in ['W05','W13','W14']:
        call(key,403,deviceType='dc')
    assert client.covered==set(ROUTES),set(ROUTES)-client.covered
    assert all(r['function'] in (1,3,4) for r in trace.rows if r['event']=='down')
    assert client.token not in (TARGET/'operations.log').read_text(encoding='utf-8')
    print('PASS 电表查询、按表确认、重复确认、外设停用、干接点，22 条路径全部覆盖',flush=True)


def seed_history(sql):
    statements = ["USE firestation_sim_sc; START TRANSACTION;",
                  "SET @src=(SELECT sample_id FROM latest_block WHERE device_id='S-A' AND block_code='S01');",
                  "SET @n=(SELECT block_seq FROM sample_batch WHERE sample_id=@src);"]
    for second in range(102):
        t = 946656000000 + second*1000 + 999
        statements.append(f"""SET @id=UUID(); SET @n=@n+1;
            INSERT INTO sample_batch SELECT @id,UUID(),run_id,bus_id,device_id,slave_addr,module,
            profile_version,block_code,@n,function_code,start_addr,word_count,{t},{t},raw_frame
            FROM sample_batch WHERE sample_id=@src;
            INSERT INTO sample_value SELECT @id,scope_no,metric_key,address,raw_uint16,rule_version,
            quality,profile_version,block_code FROM sample_value WHERE sample_id=@src;
            UPDATE latest_block SET sample_id=@id,block_seq=@n WHERE device_id='S-A' AND block_code='S01';""")
    sql('\n'.join(statements)+'COMMIT;')


if __name__=='__main__':
    assert len(set(ROUTES.values()))==22
    runner = DeviceRunner()
    trace = TraceRecorder(TARGET/'partner-mqtt.jsonl')
    with mysql() as (db,sql), broker() as (port,_), Gateway(port,'LIVE',trace,runner=runner) as gw:
        sql('USE firestation_sim_sc;\n'+(ROOT/'db/03-line2.sql').read_text(encoding='utf-8'))
        with pumping(gw), station(db,port) as api:
            check(api,runner,trace)
        # 同库重启且没有本轮采集，电表即时结果为空，历史仍能查。
        with app(db,port,extra=['--simulation.peripherals-enabled=true','--simulation.polling-enabled=false',
                                '--spring.config.additional-location=file:./simulator/two-lines.yml']) as api:
            client = Partner(api)
            client.login()
            assert client.call('W12')=={}
            assert client.call('W05',deviceType='ac')['totalCount']>0
            # 用临时库已有的有效回包复制 101 批，覆盖内部 100 条游标边界和结束秒。
            seed_history(sql)
            rows = client.call('W05',deviceId='S-A',paramName='smokeline',
                               beginDate='2000-01-01 00:00:00',endDate='2000-01-01 00:01:40')
            assert len(rows)==101 and rows[0]['dt']=='2000-01-01 00:00:00' and rows[-1]['dt']=='2000-01-01 00:01:40'
            print('PASS 重启无电表即时值、历史跨页 101 批与时间边界',flush=True)
        for mode,allowed,denied in [('s','W02','C01'),('c','C01','W02')]:
            with app(db,port,mode,extra=['--partner.lifetime=2s','--simulation.polling-enabled=false']) as api:
                client = Partner(api)
                client.login()
                assert client.call(allowed)['totalCount']==1
                client.call(denied,403)
                client.call('W11',403 if mode=='c' else 503,deviceId='S-A',deviceType='smoke',startTime=SPAN['beginDate'])
                time.sleep(2.1)
                client.call(allowed,401)
        print('PASS 单极早期、单剩余电流、令牌过期及停用拒绝',flush=True)
        with patch.dict(os.environ, FIRE_PARTNER_KEY='k'*32,FIRE_PARTNER_IV='i'*16):
            # 隔离的安全检测版不接受明文登录。
            with app(db,port,'s',extra=['--simulation.polling-enabled=false']) as api:
                Partner(api).call('W01',401,userName='admin',password=ADMIN)

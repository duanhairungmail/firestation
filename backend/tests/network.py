"""真实 JAR、隔离 MySQL 和入口的回环 MQTT 模拟器，覆盖在线换线与历史保护。"""
import socket
from concurrent.futures import ThreadPoolExecutor
from threading import Event

from integration import HOST, REQUESTS, app, mysql, simulate, wait_for


def check(db, sql, port, observed):
    gateway = dict(id='GW2', name='东区', key='sim-east')
    line = dict(id='L2', name='东区线路', gatewayId='GW2', port=2, timeoutMs=1000, guardMs=300)
    smoke = dict(id='S-B', name='东区极早期', busId='L2', slave=1, location='配电室', phone='12345678')
    with app(db, port, name='network.log', period=350) as api:
        api.call('network', status=401)
        api.call('gateways', 'POST', {}, 401)
        api.call('current/loops', status=401)
        api.call('devices/C-A/loops', 'PUT', {}, 401)
        api.call('devices/C-A/position', 'PATCH', {}, 401)
        station = api.login()
        version = dict(stationId=station['stationId'], revision=0)

        def change(path, fields=None, status=200):
            method = 'DELETE' if fields is None else 'PATCH' if path.endswith('/position') else 'PUT' if '/' in path else 'POST'
            result = api.call(path, method, version | (fields or {}), status)
            if status == 200:
                version['revision'] += 1
                assert result['revision'] == version['revision']
            assert api.call('station')['networkRevision'] == version['revision']

        wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
        change('gateways', gateway | dict(key='sim-a'), 409)
        change('gateways', gateway | dict(key='sim-+'), 400)
        change('gateways', gateway | dict(stationId='W-C'), 400)
        change('gateways', gateway)
        change('gateways', gateway | dict(revision=0), 409)
        assert api.call('gateways/GW2')['up'] == 'firetopic/sim-east/up'
        change('buses', line)
        assert api.call('gateways/GW2')['buses'] == [line | dict(code='L2')]
        change('buses', line | dict(id='L3', port=3), 409)
        change('gateways/GW2', status=409)
        change('devices', smoke | dict(busId='L1', slave=2), 409)
        change('devices', smoke | dict(slave=248), 400)
        change('devices', smoke | dict(module='unknown'), 400)
        change('devices/C-A', dict(module='smoke',busId='L1',slave=2,name='跨模块'), 400)
        change('devices', smoke | dict(phone='invalid'), 400)
        api.call('devices/S-B', status=404)
        # 让配置审计表在物理写入后拒绝事务，原设备、订阅和计划都应保持有效。
        sql("USE firestation_sim_sc; CREATE TRIGGER reject_network BEFORE INSERT ON network_change "
            "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='network_test';")
        change('devices', smoke, 503)
        assert len(api.call('station')['plans']) == 4
        assert api.call('station')['brokerState'] == 'SUBSCRIBED'
        api.call('devices/S-B', status=404)
        sql('DROP TRIGGER firestation_sim_sc.reject_network;')
        change('devices', smoke | dict(enabled=False))
        change('buses/L2', status=409)
        change('devices/S-B')
        api.call('devices/S-B', status=404)
        change('devices', smoke)
        wait_for(lambda: len(api.call('devices/S-B/frames')) >= 2)
        frames = api.call('devices/S-B/frames')
        assert {x['block'] for x in frames} == {'S01','S14'} and all(x['busId']=='L2' for x in frames)
        for topic in (b'firetopic/sim-a/down', b'firetopic/sim-east/down'):
            assert all((topic, frame) in observed for frame in REQUESTS[:2])
        assert api.call('devices/S-B/latest')['name'] == smoke['name']
        change('gateways/GW2', dict(name='东区', key='sim-east', code='GW-E'))
        change('buses/L2', dict(name='东区线路',gatewayId='GW2',port=2,timeoutMs=1000,guardMs=300,code='L-E'))
        fields = {k:v for k,v in smoke.items() if k != 'id'}
        change('devices/S-B', fields | dict(code='C-A'), 409)
        change('devices/S-B', fields | dict(code='bad!'), 400)
        change('devices/S-B', fields | dict(code='S-E'))
        assert api.call('devices?keyword=S-E')['items'][0]['deviceId']=='S-B'
        assert not api.call('devices?keyword=S-B')['items']
        assert api.call('devices/S-B')['busId']=='L2' and api.call('buses/L2')['gatewayId']=='GW2'
        assert api.call('gateways/GW2')['up']=='firetopic/sim-east/up'
        change('devices/S-B/position', dict(location='配电室'))
        assert api.call('devices/S-B')['code']=='S-E'
        change('devices/S-B', dict(name='东区',busId='L1',slave=3), 409)
        change('buses/L2', dict(name='东线',gatewayId='GW2',port=2,timeoutMs=950,guardMs=350))
        wait_for(lambda: len(api.call('devices/S-B/frames')) > len(frames))
        change('devices/S-B')
        assert not api.call('devices/S-B')['enabled']
        api.call('devices/S-B/latest', status=404)
        assert 'S-B' not in [x['deviceId'] for x in api.call('devices')['items']]
        assert api.call('devices/S-B/history?block=S14&metric=temperature')['items']
        assert api.call('station')['runId'] == station['runId']
        # 回路资料跟随当前设备，不使用列表下标。设备地址冲突须跨模块核查。
        meter = dict(module='current',id='C-B',name='西区电流',busId='L2',slave=2,location='一层',siteAddress='西区楼')
        change('devices',meter | dict(slave=1),409)
        change('devices',meter | dict(enabled=False))
        assert len(api.call('devices/C-B/loops')) == 6
        original_revision=api.call('devices/C-B')['createdRevision']
        change('devices/C-B/position',dict(loopNo=2,location='旧柜'))
        change('devices/C-B')
        api.call('devices/C-B',status=404)
        change('devices',meter)
        assert api.call('devices/C-B')['createdRevision']>original_revision
        assert api.call('devices/C-B/loops/2')['location']==''
        wait_for(lambda: len(api.call('devices/C-B/frames'))>=2)
        assert {p['block'] for p in api.call('station')['plans'] if p['deviceId']=='C-B'} == {'C00','C72'}
        assert all((b'firetopic/sim-east/down',frame) in observed for frame in REQUESTS[2:])
        path='devices/C-B/loops'
        original=api.call(path)
        assert [l['loopNo'] for l in original]==list(range(1,7))
        for wrong in (0,7,2,1.5):
            change(path,dict(loops=[original[0] | dict(loopNo=wrong),*original[1:]]),400)
        change(path,dict(loops=original[:-1]),400)
        change('devices/S-A/loops',dict(loops=original),400)
        change('devices/S-A/position',dict(loopNo=1,location='无效'),400)
        change('devices/C-B/position',dict(loopNo=7,location='无效'),400)
        change('devices/C-B/position',dict(location='无效',slave=99),400)
        updated=original.copy()
        updated[2]=updated[2] | dict(alias='照明',location='三层',startPoint='进线',endPoint='照明柜',model='YJV',specification='4×25')
        updated[5]=updated[5] | dict(enabled=False)
        sql("USE firestation_sim_sc; CREATE TRIGGER reject_loop BEFORE INSERT ON loop_profile "
            "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='loop_test';")
        change(path,dict(loops=updated),503)
        assert api.call(path)==original
        sql('DROP TRIGGER firestation_sim_sc.reject_loop;')
        change(path,dict(loops=updated[::-1]))
        assert api.call(path)==updated
        change('devices/C-B/position',dict(location='一楼配电房'))
        change('devices/C-B/position',dict(loopNo=3,location='东柜'))
        change('devices/C-B/position',dict(loopNo=4,location='东柜'))
        change('devices/C-B/position',dict(loopNo=4,location=''))
        change('devices/S-A/position',dict(location='大厅',siteAddress='东区楼'))
        assert api.call('devices/S-A/latest')['location']=='大厅'
        latest=api.call('devices/C-B/latest')
        assert latest['loopLocations']=={'3':'东柜'} and latest['location']=='一楼配电房' and latest['siteAddress']=='西区楼'
        assert latest['loops'][2]['alias']=='照明' and latest['loops'][2]['model']=='YJV'
        assert api.call(path+'/3')==latest['loops'][2]
        api.call(path+'/7',status=400)
        assert [r['circuit']['loopNo'] for r in api.call('current/loops?deviceId=C-B&location=%E4%B8%9C')]==[3]
        assert not api.call('devices/C-A/latest')['loopLocations']
        points=next(b for b in latest['blocks'] if b['block']=='C72')['reading']['points']
        assert {p['scopeNo'] for p in points if p['enabled'] is False}=={6}
        assert len(api.call('devices/C-B/latest?loopNo=3')['blocks'])==2
        change('devices/C-B')
        assert not api.call('devices/C-B')['enabled']
        assert api.call('devices/C-B/history?block=C72&loopNo=3&metric=totalLeakage')['items']
        api.call('devices/C-B/latest',status=404)
        print('通过电流设备两读块、六路初始化、乱序校验、事务回滚、位置隔离、清除和停用历史',flush=True)
        rows = sql("SELECT COUNT(*), COUNT(DISTINCT request_id) FROM firestation_sim_sc.network_change "
                   "WHERE changed_by='admin';").stdout.split()
        assert rows == [str(version['revision'])] * 2
        print('通过权限、冲突、回滚、审计、跨线同址、重订阅、双块采集、停用和历史保护', flush=True)

    with app(db, port, name='network-restart.log') as api:
        state = api.login()
        assert state['networkRevision'] == version['revision'] and len(state['plans']) == 4
        assert state['deviceCodes']['S-B']=='S-E' and state['busCodes']['L2']=='L-E'
        assert api.call('gateways/GW2')['code']=='GW-E'
        assert api.call('buses/L2')['timeoutMs'] == 950
        assert api.call('devices/C-B/loops')[2]['location']=='东柜'
        assert api.call('devices/C-B/loops')[2]['alias']=='照明'
        device = api.call('devices/S-B')
        assert device['location'] == '配电室' and not device['enabled']
        change('devices/S-B', {k:v for k,v in smoke.items() if k != 'id'} | dict(enabled=True))
        wait_for(lambda: len([p for p in api.call('station')['plans'] if p['freshSampleId']]) == 6)
        # 原编号分配给另一台设备后，两台设备的身份、历史和检索仍分开。
        change('devices', fields | dict(code='S-B',slave=3,enabled=False))
        new = next(d for d in api.call('network')['devices'] if d['code']=='S-B')
        assert new['id']!='S-B' and not new['history']
        assert api.call('devices/S-B')['code']=='S-E'
        assert api.call('devices/S-B/history?block=S14&metric=temperature')['items']
        print('通过重启恢复、重新启用、采集续号及原编号复用隔离', flush=True)
    with app(db, port, mode='c', name='network-current.log') as api:
        state=api.login()
        version=dict(stationId=state['stationId'],revision=state['networkRevision'])
        api.call('devices', 'POST', smoke, 403)
        change('devices',meter | dict(busId='L1',slave=3))
        change('devices/C-B', {k:v for k,v in meter.items() if k!='id'} | dict(busId='L1',slave=3,code='METER-NEW'))
        change('devices/C-B/position',dict(loopNo=6,location='南柜'))
        assert api.call('devices/C-B')['code']=='METER-NEW'
        assert api.call('devices/C-B/loops/6')['location']=='南柜'
        assert len(api.call('current/loops'))==12
        # 模拟外部破坏临时台账，管理接口要拒绝覆盖，不能把缺失资料当成空字符串写回。
        sql("USE firestation_sim_c; DELETE FROM device_loop WHERE device_id='C-B' AND loop_no=4;")
        change('devices/C-B/position',dict(location='禁止覆盖'),503)
        sql("USE firestation_sim_c; INSERT INTO device_loop(device_id,loop_no,location,enabled) VALUES('C-B',4,'',1);")
        assert api.call('devices/C-B/loops/6')['location']=='南柜'
        sql(f"USE firestation_sim_c; DELETE FROM loop_profile WHERE revision={version['revision']} AND loop_no=2;")
        api.call('devices/C-B/loops',status=503)
        change('devices/C-B/position',dict(loopNo=6,location='禁止覆盖'),503)
        print('通过同号重建隔离以及缺路、缺快照时拒绝覆盖', flush=True)
        print('通过单电流站新增、位置维护和禁止新增极早期设备', flush=True)
    with app(db, port, mode='s', name='network-empty.log', extra=['--simulation.polling-enabled=false']) as api:
        api.login()
        version = dict(stationId='W-S', revision=0)
        change('devices',meter,403)
        api.call('devices/S-A/loops',status=403)
        change('devices/S-A')
        change('buses/L1')
        change('gateways/GW1')
        assert not api.call('station')['plans'] and not api.call('devices')['items']
    with app(db, port, mode='s', name='network-restore.log') as api:
        assert not api.login()['plans']
        change('gateways', dict(code='GW2',name='东区',key='sim-east'))
        change('gateways/GW2', dict(name='东区新网关',key='sim-test'))
        change('buses', line)
        change('devices', smoke | dict(slave=247))
        wait_for(lambda: len(api.call('devices/S-B/frames')) >= 2)
        assert api.call('devices/S-B/latest')['slaveAddr'] == 247
        assert any(topic == b'firetopic/sim-test/down' and frame.startswith('f704') for topic,frame in observed)
        print('通过空站重启、新建线路、更换网关标识和地址 247 采集', flush=True)


if __name__ == '__main__':
    with mysql() as (db, sql), socket.socket() as listener, ThreadPoolExecutor(1) as pool:
        listener.bind((HOST, 0))
        listener.listen()
        stop, observed = Event(), set()
        job = pool.submit(simulate, listener, stop, observed)
        try:
            check(db, sql, listener.getsockname()[1], observed)
        finally:
            stop.set()
            job.result()

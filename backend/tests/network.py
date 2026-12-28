"""真实 JAR、隔离 MySQL 和入口的回环 MQTT 模拟器，覆盖在线换线与历史保护。"""
import socket
from uuid import UUID
from concurrent.futures import ThreadPoolExecutor
from threading import Event

from integration import HOST, REQUESTS, app, mysql, simulate, wait_for


def check(db, sql, port, observed):
    gateway = dict(code='GW2', name='东区', port=2, timeoutMs=1000, guardMs=300)
    smoke = dict(code='S-B', name='东区极早期', slave=1, location='配电室', phone='12345678')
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

            return result

        def add_device(fields):
            inventory = change('devices', fields)
            uid = next(d['id'] for d in inventory['devices'] if d['code']==fields['code'])
            assert UUID(uid).version == 4 and UUID(uid).hex == uid and uid != fields['code']
            return uid

        wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
        change('gateways', gateway | dict(key='sim-a'), 400)
        change('gateways', gateway | dict(id='FIXED'), 400)
        change('gateways', gateway | dict(port=0), 400)
        change('gateways', gateway | dict(stationId='W-C'), 400)
        change('gateways', gateway)
        change('gateways', gateway | dict(revision=0), 409)
        change('gateways', gateway, 409)
        east = next(g for g in api.call('gateways') if g['code']=='GW2')
        gid = east['id']
        path_g = 'gateways/'+gid
        assert len(gid)==32 and int(gid,16)>0
        assert east['up']==f'firetopic/{gid}/up' and east['down']==f'firetopic/{gid}/down'
        assert east['port']==2 and east['timeoutMs']==1000 and east['guardMs']==300
        assert api.call('gateways/GW1')['down']=='firetopic/sim-a/down'
        smoke['gatewayId']=gid
        change('devices', smoke | dict(gatewayId='GW1', slave=2), 409)
        change('devices', smoke | dict(gatewayId='missing'), 400)
        change('devices', smoke | dict(busId='L1'), 400)
        change('devices', smoke | dict(slave=248), 400)
        change('devices', smoke | dict(module='unknown'), 400)
        change('devices/C-A', dict(module='smoke',gatewayId='GW1',slave=2,name='跨模块'), 400)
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
        change('devices', smoke | dict(id='FIXED'), 400)
        sid = add_device(smoke | dict(enabled=False))
        change(path_g, status=409)
        change(f'devices/{sid}')
        api.call(f'devices/{sid}', status=404)
        first_sid = sid
        sid = add_device(smoke)
        assert sid != first_sid
        api.call('devices/S-B', status=404)
        wait_for(lambda: len(api.call(f'devices/{sid}/frames')) >= 2)
        frames = api.call(f'devices/{sid}/frames')
        assert {x['block'] for x in frames} == {'S01','S14'} and all(x['busId']==east['busId'] for x in frames)
        for topic in (b'firetopic/sim-a/down', east['down'].encode()):
            assert all((topic, frame) in observed for frame in REQUESTS[:2])
        assert api.call(f'devices/{sid}/latest')['name'] == smoke['name']
        gateway['code']='GW-E'
        change(path_g,gateway)
        change(path_g,gateway | dict(port=3),409)
        fields = {k:v for k,v in smoke.items() if k != 'code'}
        change(f'devices/{sid}', fields | dict(code='C-A'), 409)
        change(f'devices/{sid}', fields | dict(code='bad!'), 400)
        change(f'devices/{sid}', fields | dict(code='S-E'))
        assert api.call('devices?keyword=S-E')['items'][0]['deviceId']==sid
        assert not api.call('devices?keyword=S-B')['items']
        assert api.call(f'devices/{sid}')['gatewayId']==gid
        assert api.call(path_g)['up']==east['up']
        change(f'devices/{sid}/position', dict(location='配电室'))
        assert api.call(f'devices/{sid}')['code']=='S-E'
        change(f'devices/{sid}', dict(name='东区',gatewayId='GW1',slave=3), 409)
        change(path_g, gateway | dict(timeoutMs=950,guardMs=350))
        wait_for(lambda: len(api.call(f'devices/{sid}/frames')) > len(frames))
        change(f'devices/{sid}')
        assert not api.call(f'devices/{sid}')['enabled']
        api.call(f'devices/{sid}/latest', status=404)
        assert sid not in [x['deviceId'] for x in api.call('devices')['items']]
        assert api.call(f'devices/{sid}/history?block=S14&metric=temperature')['items']
        assert api.call('station')['runId'] == station['runId']
        # 回路资料跟随当前设备，不使用列表下标。设备地址冲突须跨模块核查。
        meter = dict(module='current',code='C-B',name='西区电流',gatewayId=gid,slave=2,location='一层',siteAddress='西区楼')
        change('devices',meter | dict(slave=1),409)
        cid = add_device(meter | dict(enabled=False))
        assert len(api.call(f'devices/{cid}/loops')) == 6
        original_revision=api.call(f'devices/{cid}')['createdRevision']
        change(f'devices/{cid}/position',dict(loopNo=2,location='旧柜'))
        change(f'devices/{cid}')
        api.call(f'devices/{cid}',status=404)
        first_cid = cid
        cid = add_device(meter)
        assert cid != first_cid
        assert api.call(f'devices/{cid}')['createdRevision']>original_revision
        assert api.call(f'devices/{cid}/loops/2')['location']==''
        wait_for(lambda: len(api.call(f'devices/{cid}/frames'))>=2)
        assert {p['block'] for p in api.call('station')['plans'] if p['deviceId']==cid} == {'C00','C72'}
        assert all((east['down'].encode(),frame) in observed for frame in REQUESTS[2:])
        path=f'devices/{cid}/loops'
        original=api.call(path)
        assert [l['loopNo'] for l in original]==list(range(1,7))
        for wrong in (0,7,2,1.5):
            change(path,dict(loops=[original[0] | dict(loopNo=wrong),*original[1:]]),400)
        change(path,dict(loops=original[:-1]),400)
        change('devices/S-A/loops',dict(loops=original),400)
        change('devices/S-A/position',dict(loopNo=1,location='无效'),400)
        change(f'devices/{cid}/position',dict(loopNo=7,location='无效'),400)
        change(f'devices/{cid}/position',dict(location='无效',slave=99),400)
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
        change(f'devices/{cid}/position',dict(location='一楼配电房'))
        change(f'devices/{cid}/position',dict(loopNo=3,location='东柜'))
        change(f'devices/{cid}/position',dict(loopNo=4,location='东柜'))
        change(f'devices/{cid}/position',dict(loopNo=4,location=''))
        change('devices/S-A/position',dict(location='大厅',siteAddress='东区楼'))
        assert api.call('devices/S-A/latest')['location']=='大厅'
        latest=api.call(f'devices/{cid}/latest')
        assert latest['loopLocations']=={'3':'东柜'} and latest['location']=='一楼配电房' and latest['siteAddress']=='西区楼'
        assert latest['loops'][2]['alias']=='照明' and latest['loops'][2]['model']=='YJV'
        assert api.call(path+'/3')==latest['loops'][2]
        api.call(path+'/7',status=400)
        assert [r['circuit']['loopNo'] for r in api.call(f'current/loops?deviceId={cid}&location=%E4%B8%9C')]==[3]
        assert not api.call('devices/C-A/latest')['loopLocations']
        points=next(b for b in latest['blocks'] if b['block']=='C72')['reading']['points']
        assert {p['scopeNo'] for p in points if p['enabled'] is False}=={6}
        assert len(api.call(f'devices/{cid}/latest?loopNo=3')['blocks'])==2
        change(f'devices/{cid}')
        assert not api.call(f'devices/{cid}')['enabled']
        assert api.call(f'devices/{cid}/history?block=C72&loopNo=3&metric=totalLeakage')['items']
        api.call(f'devices/{cid}/latest',status=404)
        print('通过电流设备两读块、六路初始化、乱序校验、事务回滚、位置隔离、清除和停用历史',flush=True)
        rows = sql("SELECT COUNT(*), COUNT(DISTINCT request_id) FROM firestation_sim_sc.network_change "
                   "WHERE changed_by='admin';").stdout.split()
        assert rows == [str(version['revision'])] * 2
        print('通过权限、冲突、回滚、审计、跨线同址、重订阅、双块采集、停用和历史保护', flush=True)

    with app(db, port, name='network-restart.log') as api:
        state = api.login()
        assert state['networkRevision'] == version['revision'] and len(state['plans']) == 4
        assert state['deviceCodes'][sid]=='S-E' and state['busCodes'][east['busId']]=='GW-E'
        assert api.call(path_g)['code']=='GW-E'
        assert api.call(path_g)['timeoutMs'] == 950
        assert api.call(f'devices/{cid}/loops')[2]['location']=='东柜'
        assert api.call(f'devices/{cid}/loops')[2]['alias']=='照明'
        device = api.call(f'devices/{sid}')
        assert device['location'] == '配电室' and not device['enabled']
        change(f'devices/{sid}', {k:v for k,v in smoke.items() if k != 'code'} | dict(enabled=True))
        wait_for(lambda: len([p for p in api.call('station')['plans'] if p['freshSampleId']]) == 6)
        # 原编号分配给另一台设备后，两台设备的身份、历史和检索仍分开。
        change('devices', fields | dict(code='S-B',slave=3,enabled=False))
        new = next(d for d in api.call('network')['devices'] if d['code']=='S-B')
        assert new['id']!='S-B' and not new['history']
        assert api.call(f'devices/{sid}')['code']=='S-E'
        assert api.call(f'devices/{sid}/history?block=S14&metric=temperature')['items']
        print('通过重启恢复、重新启用、采集续号及原编号复用隔离', flush=True)
    with app(db, port, mode='c', name='network-current.log') as api:
        state=api.login()
        version=dict(stationId=state['stationId'],revision=state['networkRevision'])
        api.call('devices', 'POST', smoke, 403)
        cid = add_device(meter | dict(gatewayId='GW1',slave=3))
        change(f'devices/{cid}', {k:v for k,v in meter.items() if k!='code'} | dict(gatewayId='GW1',slave=3,code='METER-NEW'))
        change(f'devices/{cid}/position',dict(loopNo=6,location='南柜'))
        assert api.call(f'devices/{cid}')['code']=='METER-NEW'
        assert api.call(f'devices/{cid}/loops/6')['location']=='南柜'
        assert len(api.call('current/loops'))==12
        # 模拟外部破坏临时台账，管理接口要拒绝覆盖，不能把缺失资料当成空字符串写回。
        sql(f"USE firestation_sim_c; DELETE FROM device_loop WHERE device_id='{cid}' AND loop_no=4;")
        change(f'devices/{cid}/position',dict(location='禁止覆盖'),503)
        sql(f"USE firestation_sim_c; INSERT INTO device_loop(device_id,loop_no,location,enabled) VALUES('{cid}',4,'',1);")
        assert api.call(f'devices/{cid}/loops/6')['location']=='南柜'
        sql(f"USE firestation_sim_c; DELETE FROM loop_profile WHERE revision={version['revision']} AND loop_no=2;")
        api.call(f'devices/{cid}/loops',status=503)
        change(f'devices/{cid}/position',dict(loopNo=6,location='禁止覆盖'),503)
        print('通过同号重建隔离以及缺路、缺快照时拒绝覆盖', flush=True)
        print('通过单电流站新增、位置维护和禁止新增极早期设备', flush=True)
    with app(db, port, mode='s', name='network-empty.log', extra=['--simulation.polling-enabled=false']) as api:
        api.login()
        version = dict(stationId='W-S', revision=0)
        change('devices',meter,403)
        api.call('devices/S-A/loops',status=403)
        change('devices/S-A')
        change('gateways/GW1')
        assert not api.call('station')['plans'] and not api.call('devices')['items']
    with app(db, port, mode='s', name='network-restore.log') as api:
        assert not api.login()['plans']
        change('gateways',gateway)
        new_gate=api.call('gateways')[0]
        change('gateways/'+new_gate['id'],gateway | dict(name='东区新网关'))
        sid = add_device(smoke | dict(slave=247,gatewayId=new_gate['id']))
        wait_for(lambda: len(api.call(f'devices/{sid}/frames')) >= 2)
        assert api.call(f'devices/{sid}/latest')['slaveAddr'] == 247
        assert any(topic == new_gate['down'].encode() and frame.startswith('f704') for topic,frame in observed)
        print('通过空站重启、新建网关、自动生成主题和地址 247 采集', flush=True)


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

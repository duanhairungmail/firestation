"""旧站换号回归。仅在一次性 MySQL 中制造历史、失败和重试。"""
import socket
import subprocess
from concurrent.futures import ThreadPoolExecutor
from threading import Event
from uuid import UUID

from integration import HOST, app, mysql, simulate, wait_for
from lab import ROOT, migrate_device_ids


def check(db, sql, port):
    def query(statement):
        return sql("USE firestation_sim_sc; " + statement).stdout.strip()

    with app(db, port, name='uuid-before.log', period=500) as api:
        api.login()
        wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
        api.call('devices/S-A', 'PUT', dict(stationId='W-SC', revision=0, name='探测器',
                 code='SMOKE-NEW', gatewayId='GW1', slave=1, location='东楼'))
        loops = api.call('devices/C-A/loops')
        loops[2].update(location='总柜', alias='照明', model='YJV')
        api.call('devices/C-A/loops', 'PUT', dict(stationId='W-SC', revision=1, loops=loops))

    query((ROOT / 'db/03-line2.sql').read_text(encoding='utf-8'))
    query("""
        INSERT INTO floor_plan VALUES ('W-SC',1,0,'一楼',1,'image/png',100,100,X'00');
        INSERT INTO floor_mark VALUES ('W-SC','C-A',3,1,1,0.2,0.4);
        INSERT INTO alarm_rule VALUES ('rule','C-A','current',3,'LEAKAGE',1,NULL,1,1,1,1,0);
        INSERT INTO io_link VALUES ('C-A',3,'LEAKAGE',1);
        INSERT INTO sim_control VALUES ('req','S-A','MUTE','admin',1,2,'ACKNOWLEDGED','01','02');
        INSERT INTO sim_alarm VALUES
            ('a','C-A/3/LEAKAGE','C-A','current',3,'总柜','LEAKAGE','v1',1,2,1,'b','01',NULL,NULL,NULL),
            ('b',NULL,'C-A','current',3,'总柜','LEAKAGE','v1',1,2,1,'b','01',NULL,NULL,3);
    """)
    samples = "SELECT sample_id,bus_id,block_code,block_seq,HEX(raw_frame) FROM sample_batch ORDER BY sample_id"
    latest = "SELECT sample_id,block_code,block_seq FROM latest_block ORDER BY sample_id"
    gates = "SELECT * FROM gateway ORDER BY gateway_id; SELECT * FROM bus ORDER BY bus_id"
    before = [query(q) for q in (samples, latest, gates)]
    assert len(before[1].splitlines()) == 4
    assert 'pending=3' in migrate_device_ids(db)
    query("""CREATE TRIGGER reject_uuid BEFORE INSERT ON network_change FOR EACH ROW
             SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='rollback_test'""")
    try:
        migrate_device_ids(db, apply=True)
        raise AssertionError('未拒绝换号')
    except subprocess.CalledProcessError as error:
        assert 'rollback_test' in error.stderr, error.stderr
    query('DROP TRIGGER reject_uuid')
    assert query('SELECT device_id FROM device ORDER BY device_id') == 'C-A\nS-A\nS-B'
    assert query('SELECT active_key FROM sim_alarm WHERE alarm_id="a"') == 'C-A/3/LEAKAGE'
    assert before == [query(q) for q in (samples, latest, gates)]
    assert 'committed=3' in migrate_device_ids(db, apply=True)
    assert 'pending=0' in migrate_device_ids(db, apply=True)
    assert before == [query(q) for q in (samples, latest, gates)]
    ids = dict(line.split('\t') for line in query(
        "SELECT business_code,object_id FROM network_change WHERE action_name='UUID'").splitlines())
    assert len(set(ids.values())) == 3
    assert all(UUID(uid).hex == uid and UUID(uid).version == 4 for uid in ids.values())
    sid, cid = ids['SMOKE-NEW'], ids['C-A']
    for name in ('floor_mark','alarm_rule','io_link','sim_alarm','device_loop'):
        assert query(f'SELECT DISTINCT device_id FROM {name}') == cid
    assert query('SELECT device_id FROM sim_control') == sid
    assert query('SELECT active_key FROM sim_alarm ORDER BY alarm_id') == cid+'/3/LEAKAGE\nNULL'
    assert query("SELECT COUNT(*) FROM network_change WHERE object_id IN ('S-A','S-B','C-A')") == '0'
    with app(db, port, name='uuid-after.log', period=500) as api:
        state = api.login()
        assert state['networkRevision'] == 5
        assert state['deviceCodes'] == {v:k for k,v in ids.items()}
        for old in ('S-A','S-B','C-A'):
            api.call('devices/'+old, status=404)
            api.call('devices/'+old+'/latest', status=404)
        assert api.call(f'devices/{cid}/loops') == loops
        assert api.call(f'devices/{sid}')['location'] == '东楼'
        assert api.call(f'devices/{cid}')['activeAlarm']
        assert api.call(f'devices/{sid}/history?block=S14&metric=temperature')['items']
        assert api.call(f'devices/{cid}/history?block=C72&loopNo=3&metric=totalLeakage')['items']
        wait_for(lambda: len([p for p in api.call('station')['plans'] if p['freshSampleId']]) == 6)
    print('通过三台旧设备预检、回滚、换号、重复运行、关联核对、历史读取与重启采集')


if __name__ == '__main__':
    with mysql() as (db, sql), socket.socket() as listener, ThreadPoolExecutor(1) as pool:
        listener.bind((HOST, 0))
        listener.listen()
        stop = Event()
        job = pool.submit(simulate, listener, stop)
        try:
            check(db, sql, listener.getsockname()[1])
        finally:
            stop.set()
            job.result()

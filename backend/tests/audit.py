"""后端审计回归。仅使用 lab 创建的独立实例和回环端口。"""
import json
import socket
import subprocess
from pathlib import Path

from p01 import HOST, TARGET, REPLIES, app, mysql, packet, subscribe, exchange, wait_for
from lab import ADMIN, Client


def run():
    with mysql() as (db, sql), socket.socket() as listener:
        listener.bind((HOST, 0))
        listener.listen()
        listener.settimeout(12)
        port = listener.getsockname()[1]

        def query(stmt):
            result = sql('USE firestation_sim_sc;\n' + stmt, check=False)
            assert not result.returncode, result.stderr
            return result.stdout.strip()

        with app(db, port, name='audit-lines.log', period=3000,
                 extra=['--station.expiry-ms=30000']) as api:
            api.login()
            def line():
                return api.call('station')['lines']['L1']

            def latest():
                return api.call('devices/S-A/latest')['blocks']

            def count():
                return int(query("SELECT COUNT(*) FROM acquisition_event WHERE reason='STORAGE_GAP'"))

            with subscribe(listener, api) as conn:
                for i, reply in enumerate(REPLIES):
                    exchange(conn, i, reply)
                wait_for(lambda: all(p['freshSampleId'] for p in api.call('station')['plans']))
                before = latest()
                # 具名锁仅在触发器内部持有，保证查询落在事件写入中，随后制造事件写入失败。
                query("""DELIMITER //
CREATE TRIGGER stall BEFORE INSERT ON acquisition_event FOR EACH ROW
BEGIN
 IF NEW.reason='TIMEOUT' THEN
  DO GET_LOCK('event_blocked',0);
  DO SLEEP(3);
  DO RELEASE_LOCK('event_blocked');
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture_failure';
 END IF;
END//
DELIMITER ;
""")
                assert packet(conn)[0] == 0x30
                waiting = latest()[0]
                assert waiting['lastResult'] == 'IN_FLIGHT' and waiting['freshness'] == 'FRESH'
                def stalled():
                    return query("SELECT IS_USED_LOCK('event_blocked') IS NOT NULL") == '1'
                wait_for(stalled, 5)
                for blocks in (latest(), api.call('devices?module=smoke')['items'][0]['blocks']):
                    b, other = blocks
                    assert b['sampleId'] == before[0]['sampleId'] and b['receivedAt'] == before[0]['receivedAt']
                    assert (b['lastResult'], b['reason'], b['freshness']) == ('TIMEOUT','TIMEOUT','LAST_KNOWN')
                    assert other['freshness'] == 'FRESH'
                assert stalled()
                wait_for(lambda: line()['storage'] == 'PAUSED')
                assert latest()[0]['reason'] == 'STORAGE_PAUSED'
                query('DROP TRIGGER stall')
                print('R01 blocked event, failed event, independent block PASS', flush=True)
            gap = line()['gapStartedAt']
            wait_for(lambda: line()['storage'] == 'TRIAL')
            assert count() == 0 and line()['gapStartedAt'] == gap
            with subscribe(listener, api) as conn:
                for target in ('INSERT ON sample_value', 'UPDATE ON latest_block'):
                    query("CREATE TRIGGER reject_write BEFORE " + target +
                          " FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='write_failure'")
                    for _ in range(3):
                        exchange(conn, 0, REPLIES[0])
                        wait_for(lambda: line()['storage'] == 'PAUSED')
                        assert count() == 0 and line()['gapStartedAt'] == gap
                        assert latest()[0]['sampleId'] == before[0]['sampleId']
                        assert query('SELECT COUNT(*) FROM sample_batch') == '4'
                        wait_for(lambda: line()['storage'] == 'TRIAL')
                    query('DROP TRIGGER reject_write')
                query("CREATE TRIGGER reject_gap BEFORE INSERT ON acquisition_event "
                      "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='event_failure'")
                exchange(conn, 0, REPLIES[0])
                wait_for(lambda: line()['storage'] == 'PAUSED')
                assert count() == 0 and query('SELECT COUNT(*) FROM sample_batch') == '5'
                query('DROP TRIGGER reject_gap')
                wait_for(lambda: line()['storage'] == 'NOT_PAUSED')
                assert count() == 1 and query('SELECT COUNT(*) FROM sample_batch') == '5'
                assert latest()[0]['sampleId'] != before[0]['sampleId']
                assert query("SELECT started_at,ended_at FROM acquisition_event WHERE reason='STORAGE_GAP'").split() == [
                    str(gap), str(line()['recoveredAt'])]
                print('R04 offline, detail and pointer failures, one continuous gap PASS', flush=True)

        with app(db, port, name='audit-read.log', extra=['--simulation.polling-enabled=false',
                                                         '--admin.session-lifetime=8s']) as api:
            api.login()
            history = 'devices/S-A/history?block=S14'
            sample = api.call(history)['items'][0]['sampleId']
            where = " WHERE sample_id='" + sample + "'"
            query('CREATE TABLE saved AS SELECT * FROM sample_value' + where)
            for change in ('DELETE FROM sample_value' + where + ' AND address=15',
                           'DELETE FROM sample_value' + where + ' AND address=16',
                           'UPDATE sample_value SET raw_uint16=321' + where + ' AND address=15'):
                query(change)
                for suffix in ('', '&metric=temperature'):
                    failure = api.call(history + suffix, status=503)
                    assert failure['reason'] == 'STORAGE_UNAVAILABLE' and sample not in str(failure)
                    trace = failure['requestTraceId']
                    wait_for(lambda: any(trace in row and sample in row for row in
                             (TARGET / 'audit-read.log').read_text(encoding='utf-8').splitlines()))
                query('DELETE FROM sample_value' + where + '; INSERT INTO sample_value SELECT * FROM saved')
            assert api.call(history + '&metric=temperature&to=1')['items'] == []
            # 同一客户端再次登录后，旧会话在原截止时间前也必须失效。
            old = Client(api.port)
            old.cookie = api.cookie
            api.call('session', 'POST', dict(account='admin', password=ADMIN), 204)
            assert old.cookie != api.cookie
            old.call('devices', status=401)
            print('R05/R09 corrupt batch, empty window and trace PASS', flush=True)
            subprocess.run(['node', Path(__file__).with_name('audit-browser.mjs')],
                           input=json.dumps(dict(port=api.port, password=ADMIN)), text=True, check=True)
            api.cookie = ''
            api.login()
            other = Client(api.port)
            for _ in range(5):
                other.call('session','POST',dict(account='admin',password='wrong'),401)
            other.call('session','POST',dict(account='admin',password=ADMIN),401)
            api.call('station')
            print('R08 login cooldown, existing read session unaffected PASS', flush=True)


if __name__ == '__main__':
    run()

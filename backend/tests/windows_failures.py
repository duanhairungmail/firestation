"""Windows 常驻站异常路径。只使用临时目录、受控进程替身及临时状态文件。"""
import json
from pathlib import Path
import subprocess as sp
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
import windows_station as station


class StationFailures(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        home = Path(folder.name)
        self.cfg = {'http': 18080, 'port': 23306}
        self.db = Mock(pid=2)
        self.db.poll.return_value = None
        self.app = Mock(pid=1)
        self.app.poll.return_value = None
        self.guard = Mock()
        local = patch.multiple(station, HOME=home, STATE=home/'shutdown.json', STOP=home/'stop.request',
            CONFIG=home/'instance.json', LOCK=home/'station.lock', logging=Mock(), check_free=Mock(),
            credentials=Mock(return_value={'stop':'test'}), database=Mock(return_value=self.db),
            java_station=Mock(return_value=self.app), sql=Mock(), launch=Mock(), mysql_args=Mock(return_value=[]))
        local.start()
        self.addCleanup(local.stop)
        station.CONFIG.write_text(json.dumps(self.cfg))

    def stop_failure(self, failure):
        def request_stop(_):
            station.publish(station.STOP, 'request1')

        def stop_java(app):
            if app:
                app.poll.return_value = 0

        with patch.object(station, 'lock', return_value=self.guard), patch.object(station, 'wait_for', return_value={'runId':'r'}), \
                patch.object(station, 'stop_java', stop_java), patch.object(station.time, 'sleep', request_stop):
            with self.assertRaises(failure):
                station.supervise(self.cfg)
        self.guard.close.assert_called_once()
        receipt = json.loads(station.STATE.read_text())
        self.assertEqual(receipt['status'], 'failed')
        self.assertEqual(receipt['request'], 'request1')
        self.assertEqual(receipt['java'], 0)
        self.assertEqual(receipt['mysql'], self.db.poll())
        for action in ('stop','restart','start'):
            with patch.object(sys, 'argv', ['station', action]), self.assertRaises(RuntimeError):
                station.main()
        station.launch.assert_not_called()

    def test_sql_error(self):
        station.sql.side_effect = RuntimeError('shutdown failed')
        self.stop_failure(RuntimeError)

    def test_stop_timeout(self):
        self.db.wait.side_effect = sp.TimeoutExpired('db',40)
        self.stop_failure(sp.TimeoutExpired)

    def test_abnormal_exit(self):
        self.db.wait.side_effect = lambda **_: setattr(self.db.poll, 'return_value', 1)
        self.stop_failure(RuntimeError)

    def test_missing_or_stale_receipt(self):
        for state in (None, {'status':'running'}, {'status':'stopped','request':'old','java':0,'mysql':0}):
            if state:
                station.publish(station.STATE, json.dumps(state))
            with patch.object(station, 'running', side_effect=[True,False]), self.assertRaises(RuntimeError):
                station.stop_station(self.cfg)
        station.launch.assert_not_called()

    def test_restart_without_acknowledgement(self):
        station.publish(station.STATE, json.dumps({'status':'running'}))
        station.publish(station.STOP, 'unfinished')
        for action in ('stop','restart','start'):
            with patch.object(sys, 'argv', ['station',action]), self.assertRaises(RuntimeError):
                station.main()
        station.launch.assert_not_called()

    def test_init_failures(self):
        for first, last in [(1, None), (sp.TimeoutExpired('init',120), 1),
                            (sp.TimeoutExpired('init',120),sp.TimeoutExpired('init',30))]:
            init = Mock(pid=3)
            station.launch.return_value = init
            init.poll.return_value = None
            init.wait.side_effect = [first, last]
            with self.assertRaisesRegex(RuntimeError,'初始化'):
                station.initialize(self.cfg, {}, '')
            self.assertEqual(init.wait.call_count, 2 if last else 1)
            self.assertEqual(init.terminate.call_count, 1 if last else 0)
            station.database.assert_not_called()


if __name__ == '__main__':
    unittest.main(verbosity=2)

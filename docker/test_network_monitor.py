import unittest
import json
import tempfile
from pathlib import Path
from unittest.mock import patch
import network_monitor as monitor


class NetworkTest(unittest.TestCase):
    def test_live_namespace_and_mode_must_both_match(self):
        api = ('id', '1', 'running', 'start', 'bridge', 'net1', set())
        def peer(mode, ns):
            return ('peer', '2', 'running', 'start', mode, ns, set())
        self.assertEqual(monitor.state(peer('container:id','net1'),api,True),'SHARED')
        self.assertEqual(monitor.state(peer('container:id','net2'),api,True),'MISMATCH')
        self.assertEqual(monitor.state(peer('container:old','net1'),api,True),'MISMATCH')
        self.assertEqual(monitor.state(peer('none','net2'),api,False),'ISOLATED')

    @patch('network_monitor.run',return_value='192.0.2.5 STREAM temporal')
    def test_wrong_dns_does_not_connect(self, run):
        self.assertEqual(monitor.probe(('id',),'temporal',7233,{'192.0.2.6'}),'WRONG_IP')
        run.assert_called_once()

    @patch('network_monitor.inspect',side_effect=[('id','1','running','a','host','net1',set()),None])
    def test_restart_discards_observation(self, inspect):
        row = monitor.sample({'containers':{'api':'api'}})['containers'][0]
        self.assertEqual(row['state'], 'UNKNOWN')
        self.assertFalse(row['checks'])

    @patch('network_monitor.run', return_value='custom-api api False\njob2 batch False\njob1 batch False\njob3 batch True\nold-db database False')
    def test_site_discovery(self, run):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/'compose.json'
            path.write_text(json.dumps({'name':'site','services':{
                'api':{'depends_on':['database']},
                'database':{'container_name':'db','ports':['15432:5432','53/udp',{'target':5432}]},
                'batch':{'network_mode':'service:api'}}}))
            result = monitor.site_config({},path)
            self.assertIn('label=com.docker.compose.project=site',run.call_args[0])
            self.assertEqual(result['containers'],dict(api='custom-api',database='db',batch='job1',**{'batch.2':'job2'}))
            self.assertEqual(result['shared'],['batch','batch.2'])
            self.assertEqual(result['checks']['api'],[['database','database',5432,'database']])
            self.assertEqual(monitor.site_config({'checks':{'api':[]}},path)['checks']['api'],[])
            monitor.prepare_mount(Path(folder).resolve())
            monitor.prepare_mount(Path(folder).resolve())
            mounts=json.loads(path.read_bytes())['services']['api']['volumes']
            self.assertEqual(len(mounts),1)
            self.assertTrue(mounts[0]['read_only'])
            self.assertEqual(mounts[0]['target'],'/run/ros-runtime-switches')

    def test_explicit_inventory_does_not_require_compose(self):
        config={'containers':{'api':'custom'}}
        self.assertEqual(monitor.site_config(config),config)

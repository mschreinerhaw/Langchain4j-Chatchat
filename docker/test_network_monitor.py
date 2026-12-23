import unittest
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
        with self.assertRaises(RuntimeError):
            monitor.sample({'containers':{'api':'api'}})

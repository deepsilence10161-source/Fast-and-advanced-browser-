import base64
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import p0_live_probe as p0
import emulator_relay_batch as batch


def wire():
    return {'received_to_accepted_ms': 2, 'accepted_to_enqueued_ms': 1,
            'accepted_to_dequeued_ms': 6, 'predecessor_wait_ms': 2,
            'predecessors_ready_to_dequeued_ms': 3, 'dequeued_to_worker_pickup_ms': 1,
            'worker_pickup_to_operation_start_ms': 2, 'dequeued_to_operation_start_ms': 3,
            'received_to_operation_start_ms': 11, 'received_to_operation_start_excluding_predecessor_ms': 9,
            'first_main_hop_queue_ms': 0.5, 'first_main_enter_relative_to_operation_start_ms': -1}


class FakeConnection:
    def __init__(self):
        self.messages = []

    def send(self, raw):
        msg = json.loads(raw)
        ident, op = msg['id'], msg['op']
        if op == 'screencast':
            jpeg = b'\xff\xd8\xff\x00'
            for seq in (1, 2, 3):
                self.messages.append({'type': 'screencast_frame', 'id': ident, 'sequence': seq,
                                      'mime': 'image/jpeg', 'bytes': len(jpeg),
                                      'data_b64': base64.b64encode(jpeg).decode(),
                                      'capture_process_offset_ms': 1000 + seq, 'capture_to_encoded_ms': 5})
            self.messages.append({'type': 'response', 'id': ident, 'status': 200,
                                  'result': {'frame_count': 3, 'frames_dropped': 0}})
        elif ident.startswith('p0-frame-ack-'):
            seq = int(ident.rsplit('-', 1)[-1])
            self.messages.append({'type': 'response', 'id': ident, 'status': 200,
                                  'timing': {'receive_process_offset_ms': 1020 + seq}})
        else:
            self.messages.append({'type': 'response', 'id': ident, 'status': 200, 'timing': wire(), 'result': {}})

    def recv(self, timeout):
        if not self.messages:
            raise AssertionError('No fake message available')
        return json.dumps(self.messages.pop(0))


def envelope(key, ident, op, args):
    return json.dumps({'id': ident, 'op': op, 'args': args})


def receive(connection, pending, timeout=30):
    while True:
        item = json.loads(connection.recv(timeout))
        if item.get('type') == 'response' and item.get('id') in pending:
            return item


def stats(values):
    values = sorted(values)
    return {'n': len(values), 'p50_ms': values[len(values)//2], 'p95_ms': values[-1], 'max_ms': values[-1]}


class P0ProbeTests(unittest.TestCase):
    def test_segment_arithmetic_and_missing_attribution(self):
        parsed = p0.p0_timing({'timing': wire()})
        self.assertEqual(9, parsed['dispatch_excluding_predecessor_ms'])
        missing = wire()
        missing['predecessor_wait_ms'] = None
        with self.assertRaises(AssertionError):
            p0.p0_timing({'timing': missing})
        wrong = wire()
        wrong['accepted_to_dequeued_ms'] = 5
        with self.assertRaises(AssertionError):
            p0.p0_timing({'timing': wrong})

    def test_installer_guard_rejects_phone_and_debuggable_apks(self):
        apk = Path('/fixture/nondebug.apk')
        with patch.dict(batch.os.environ, {'GITHUB_ACTIONS': 'false'}, clear=False):
            with self.assertRaisesRegex(AssertionError, 'Installation requires'):
                batch.require_disposable_ci_emulator(apk)
        def adb(*args):
            if args == ('devices',):
                return 'List of devices attached\nphysical-123 device\n'
            return '1'
        with patch.dict(batch.os.environ, {'GITHUB_ACTIONS': 'true'}, clear=False), patch.object(batch.ui, 'adb', side_effect=adb):
            with self.assertRaisesRegex(AssertionError, 'Exactly one running emulator'):
                batch.require_disposable_ci_emulator(apk)
        def emulator(*args):
            if args == ('devices',):
                return 'List of devices attached\nemulator-5554 device\n'
            return '1'
        with patch.dict(batch.os.environ, {'GITHUB_ACTIONS': 'true', 'ANDROID_HOME': '/fixture'}, clear=False), \
                patch.object(batch.ui, 'adb', side_effect=emulator), \
                patch.object(batch.ui, 'command', return_value="package: name='com.gfbrowser.cibench' versionCode='4'\napplication-debuggable\n"):
            with self.assertRaisesRegex(AssertionError, 'Refusing a debuggable APK'):
                batch.require_disposable_ci_emulator(apk)
        with patch.dict(batch.os.environ, {'GITHUB_ACTIONS': 'true', 'ANDROID_HOME': '/fixture'}, clear=False), \
                patch.object(batch.ui, 'adb', side_effect=emulator), \
                patch.object(batch.ui, 'command', return_value="package: name='com.gfbrowser' versionCode='4'\n"):
            with self.assertRaisesRegex(AssertionError, 'isolated benchmark application ID'):
                batch.require_disposable_ci_emulator(apk)
        # A valid-looking isolated package must reach signature verification.
        with patch.dict(batch.os.environ, {'GITHUB_ACTIONS': 'true', 'ANDROID_HOME': '/fixture'}, clear=False), \
                patch.object(batch.ui, 'adb', side_effect=emulator), \
                patch.object(batch.ui, 'command', side_effect=["package: name='com.gfbrowser.cibench' versionCode='4'\n", '']) as command:
            batch.require_disposable_ci_emulator(apk)
            self.assertEqual(Path(command.call_args.args[0]).name, 'apksigner')
            self.assertEqual(command.call_args.args[1], 'verify')

    def test_incremental_frames_and_ack_upper_bound_without_retaining_jpeg(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(p0.time, 'sleep'):
            path = Path(temp) / 'p0.json'
            result = p0.run_p0(FakeConnection(), 'fixture-only', envelope=envelope,
                               recv_response=receive, check_response=lambda r: None,
                               validate_result=lambda op, r: None, stats=stats, output=path)
            self.assertTrue(result['complete'])
            self.assertEqual(3, result['live_view']['frames_received'])
            self.assertEqual(20, result['live_view']['capture_to_agent_ack_roundtrip_upper_bound']['max_ms'])
            self.assertFalse(result['idle_single_commands']['predecessor_zero_for_all'])
            self.assertNotIn('data_b64', path.read_text())
            self.assertNotIn('fixture-only', path.read_text())


if __name__ == '__main__':
    unittest.main()

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import p0_accuracy_probe as probe


def envelope(key, ident, op, args):
    return json.dumps({'id': ident, 'op': op, 'args': args})


def receive(connection, pending, timeout=30):
    result = json.loads(connection.recv(timeout))
    if result['id'] not in pending:
        raise AssertionError('Unexpected fake response ID')
    return result


def stats(values):
    values = sorted(values)
    return {'n': len(values), 'p50_ms': values[len(values)//2], 'p95_ms': values[-1], 'max_ms': values[-1]}


class FakeAccuracyConnection:
    def __init__(self, *, bad_identity=False, bad_cover=False):
        self.out = []
        self.revision = 0
        self.base = None
        self.limit = None
        self.changed = False
        self.removed = False
        self.cover = False
        self.clicks = 0
        self.bad_identity = bad_identity
        self.bad_cover = bad_cover
        self.cleaned = False

    def next_id(self):
        self.revision += 1
        self.base = 'document:' + str(self.revision)
        return self.base

    def send(self, raw):
        msg = json.loads(raw)
        op, args = msg['op'], msg['args']
        result = {}
        status, reason = 200, None
        if op == 'evaluate':
            js = args['js']
            result = {'result': True}
            if 'acc:rerender' in js:
                self.changed = True
            elif 'acc:click_count' in js:
                result = {'result': self.clicks == 1}
            elif 'acc:cover' in js:
                self.cover = True
            elif 'acc:uncover' in js:
                self.cover = False
                result = {'result': self.clicks == 1}
            elif 'acc:scroll_before' in js:
                result = {'result': 0}
            elif 'acc:scroll_after' in js:
                result = {'result': 150}
            elif 'acc:remove' in js:
                self.removed = True
            elif 'acc:cleanup' in js:
                self.cleaned = True
        elif op == 'snapshot':
            self.limit = args['max_nodes']
            result = {'snapshot_id': self.next_id(), 'nodes': [{'id': 'p0-stable', 'element_id': 'document:id:stable', 'selector': '#p0-stable'}]}
        elif op == 'snapshot_delta':
            base, limit = args['base_snapshot_id'], args['max_nodes']
            if base != self.base:
                result = {'reset': True, 'reason': 'baseline_mismatch', 'snapshot': {}, 'snapshot_id': self.next_id()}
                self.limit = limit
            elif limit != self.limit:
                result = {'reset': True, 'reason': 'limit_changed', 'snapshot': {}, 'snapshot_id': self.next_id()}
                self.limit = limit
            else:
                result = {'reset': False, 'snapshot_id': self.next_id(), 'nodes_added': [], 'nodes_changed': [], 'node_ids_removed': [],
                          'accessibility_added': [], 'accessibility_changed': [], 'accessibility_ids_removed': []}
                if self.removed:
                    result['node_ids_removed'] = ['document:id:stable']
                    self.removed = False
                elif self.changed:
                    element_id = 'different' if self.bad_identity else 'document:id:stable'
                    result['nodes_changed'] = [{'id': 'p0-stable', 'element_id': element_id}]
                    self.changed = False
        elif op == 'human_click':
            if args['selector'] == '#p0-missing':
                status, reason = 404, 'target_not_found'
            elif self.cover and not self.bad_cover:
                status, reason = 409, 'target_obscured'
            else:
                self.clicks += 1
                result = {'verification': 'hit_test_before_touch'}
        elif op == 'human_type':
            if args['selector'] == '#password':
                status, reason = 403, 'credential_field_focused'
            else:
                result = {'verification': 'input_dispatched'}
        elif op == 'human_scroll':
            result = {'verification': 'scroll_state_changed'}
        else:
            raise AssertionError('Unexpected fake operation')
        self.out.append({'type': 'response', 'id': msg['id'], 'status': status, 'reason': reason, 'result': result})

    def recv(self, timeout):
        return json.dumps(self.out.pop(0))


class AccuracyProbeTests(unittest.TestCase):
    def invoke(self, conn, path):
        with patch.object(probe.time, 'sleep'):
            return probe.run_accuracy(conn, 'synthetic-private-key', envelope=envelope,
                                      recv_response=receive, stats=stats, output=path)

    def test_fixture_sequence_and_report_are_sanitized(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'accuracy.json'
            conn = FakeAccuracyConnection()
            report = self.invoke(conn, path)
            self.assertTrue(report['complete'])
            self.assertTrue(conn.cleaned)
            self.assertEqual(report['checks']['unique_anchor_id_survives_rerender'], 'PASS')
            self.assertEqual(report['checks']['human_click_obscured_reason_no_click'], 'PASS')
            self.assertEqual(report['fixture_snapshot_measurement']['unchanged_delta_local_e2e']['n'], 10)
            for private_value in ('synthetic-private-key', '#p0-stable', 'GF42', 'document:id:stable'):
                self.assertNotIn(private_value, path.read_text())

    def test_identity_regression_is_not_reported_as_pass_and_cleanup_runs(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'accuracy.json'
            conn = FakeAccuracyConnection(bad_identity=True)
            with self.assertRaises(AssertionError):
                self.invoke(conn, path)
            report = json.loads(path.read_text())
            self.assertFalse(report['complete'])
            self.assertEqual(report['failure_stage'], 'rerender')
            self.assertEqual(report['cleanup_after_failure'], 'PASS')
            self.assertTrue(conn.cleaned)

    def test_obscured_click_without_rejection_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'accuracy.json'
            conn = FakeAccuracyConnection(bad_cover=True)
            with self.assertRaises(AssertionError):
                self.invoke(conn, path)
            report = json.loads(path.read_text())
            self.assertFalse(report['complete'])
            self.assertEqual(report['failure_stage'], 'obscured_click')
            self.assertTrue(conn.cleaned)


if __name__ == '__main__':
    unittest.main()

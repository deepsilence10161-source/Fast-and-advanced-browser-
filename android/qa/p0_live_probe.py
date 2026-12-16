#!/usr/bin/env python3
"""P0 measurements against the disposable, non-debuggable CI emulator only.

The caller owns an already-authenticated isolated WSS connection and never
stores frame contents. No real relay or user device is contacted.
"""
from __future__ import annotations

import base64
import json
import math
import time
from pathlib import Path


def _number(value, *, signed=False):
    return (not isinstance(value, bool) and isinstance(value, (int, float)) and
            math.isfinite(value) and (signed or value >= 0))


def p0_timing(response: dict) -> dict:
    wire = response.get('timing')
    if not isinstance(wire, dict):
        raise AssertionError('P0 timing missing')
    fields = {
        'receive_to_accept_ms': 'received_to_accepted_ms',
        'accept_to_enqueue_ms': 'accepted_to_enqueued_ms',
        'accept_to_dequeue_ms': 'accepted_to_dequeued_ms',
        'predecessor_wait_ms': 'predecessor_wait_ms',
        'ready_to_dequeue_ms': 'predecessors_ready_to_dequeued_ms',
        'dequeue_to_worker_ms': 'dequeued_to_worker_pickup_ms',
        'worker_to_start_ms': 'worker_pickup_to_operation_start_ms',
        'dequeue_to_start_ms': 'dequeued_to_operation_start_ms',
        'raw_dispatch_ms': 'received_to_operation_start_ms',
        'dispatch_excluding_predecessor_ms': 'received_to_operation_start_excluding_predecessor_ms',
    }
    out = {}
    for name, key in fields.items():
        if not _number(wire.get(key)):
            raise AssertionError('P0 timing boundary missing or invalid')
        out[name] = float(wire[key])
    for name, key, signed in (
        ('first_main_hop_queue_ms', 'first_main_hop_queue_ms', False),
        ('first_main_enter_relative_to_start_ms', 'first_main_enter_relative_to_operation_start_ms', True),
    ):
        value = wire.get(key)
        if value is not None and not _number(value, signed=signed):
            raise AssertionError('Invalid optional main-hop timing')
        out[name] = float(value) if value is not None else None
    checks = [
        (out['accept_to_dequeue_ms'], out['accept_to_enqueue_ms'] + out['predecessor_wait_ms'] + out['ready_to_dequeue_ms']),
        (out['dequeue_to_start_ms'], out['dequeue_to_worker_ms'] + out['worker_to_start_ms']),
        (out['raw_dispatch_ms'], out['dispatch_excluding_predecessor_ms'] + out['predecessor_wait_ms']),
    ]
    if any(not math.isclose(a, b, rel_tol=1e-8, abs_tol=1e-5) for a, b in checks):
        raise AssertionError('P0 timing boundaries do not add up')
    return out


def run_p0(connection, key: str, *, envelope, recv_response, check_response, validate_result, stats, output: Path) -> dict:
    result = {
        'complete': False,
        'scope': 'disposable non-debuggable Android emulator, local WSS via adb reverse; not a phone or production relay',
        'receive_definition': 'on-device OkHttp complete-message callback, not host send or network arrival',
        'predecessor_definition': 'registered predecessor wait after lane enqueue only; not all possible contention',
        'real_relay': 'PENDING (user-run)',
    }
    output.parent.mkdir(parents=True, exist_ok=True)

    def save():
        output.write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')

    def request(ident, op, args):
        connection.send(envelope(key, ident, op, args))
        return recv_response(connection, {ident}, timeout=30)

    args = {
        'evaluate': {'js': '1+1'},
        'type': {'selector': '#plain', 'text': 'x', 'clear': False, 'perKeyDelayMs': 0},
        'click': {'selector': '#clickOnce'},
        'screenshot': {'quality': 65, 'maxWidth': 720, 'fullPage': False},
    }
    # Each command waits for its predecessor's response and then a quiet gap;
    # this is a different experiment from the 30-command throughput burst.
    for i, op in enumerate(('evaluate', 'type', 'click', 'evaluate', 'click')):
        response = request(f'p0-warm-{i}', op, args[op])
        check_response(response)
        validate_result(op, response)
    singles = []
    for i in range(30):
        time.sleep(0.05)
        op = ('evaluate', 'type', 'click')[i % 3]
        response = request(f'p0-single-{i}', op, args[op])
        check_response(response)
        validate_result(op, response)
        singles.append({'operation': op, **p0_timing(response)})
    keys = [name for name, value in singles[0].items() if name != 'operation' and value is not None]
    summary = {name: stats([s[name] for s in singles if s[name] is not None]) for name in keys}
    pred_zero = all(s['predecessor_wait_ms'] < 0.001 for s in singles)
    adjusted = summary['dispatch_excluding_predecessor_ms']
    result['idle_single_commands'] = {
        'definition': '30 sequential evaluate/type/click requests; 50 ms quiet after each completed response; no screenshot load',
        'predecessor_zero_for_all': pred_zero,
        'target_p95_below_10_ms': pred_zero and adjusted['p95_ms'] < 10,
        'target_max_below_20_ms': pred_zero and adjusted['max_ms'] < 20,
        'segments': summary, 'samples': singles,
    }
    save()

    # Screen capture: host request-send to response-read, with actual JPEG.
    for i in range(3):
        response = request(f'p0-shot-warm-{i}', 'screenshot', args['screenshot'])
        check_response(response)
        validate_result('screenshot', response)
    screenshots = []
    for i in range(10):
        before = time.perf_counter_ns()
        response = request(f'p0-shot-{i}', 'screenshot', args['screenshot'])
        elapsed = (time.perf_counter_ns() - before) / 1_000_000
        check_response(response)
        validate_result('screenshot', response)
        screenshots.append(elapsed)
    shot_stats = stats(screenshots)
    result['single_screenshot_local_e2e'] = {
        'definition': 'host request-send to complete response on isolated local WSS, quality 65, max width 720; warmups excluded',
        **shot_stats, 'target_p50_below_300_ms': shot_stats['p50_ms'] < 300,
        'target_p95_below_500_ms': shot_stats['p95_ms'] < 500,
    }
    save()

    # Deliver frames as individual WebSocket messages. Immediately after each
    # received frame, send a signed health acknowledgement. The phone's
    # onMessage timestamp for that ack minus the frame's PixelCopy request
    # timestamp is an upper bound on capture-to-agent receipt (includes the
    # acknowledgement return trip). It avoids comparing host/device clocks.
    ident = 'p0-live-stream'
    started = time.perf_counter_ns()
    connection.send(envelope(key, ident, 'screencast', {'stream': True, 'durationMs': 3000, 'fps': 5,
                                                         'quality': 65, 'maxWidth': 720}))
    received = []
    encoded = []
    pending = {}
    bounds = []
    response = None
    end = time.monotonic() + 40
    while time.monotonic() < end and (response is None or pending):
        message = json.loads(connection.recv(timeout=max(.1, end - time.monotonic())))
        kind, msg_id = message.get('type'), message.get('id')
        if kind == 'screencast_frame' and msg_id == ident:
            if response is not None:
                raise AssertionError('Frame arrived after stream completion')
            sequence = message.get('sequence')
            if not isinstance(sequence, int) or sequence <= (received[-1][0] if received else 0):
                raise AssertionError('Invalid frame sequence')
            if message.get('mime') != 'image/jpeg' or not isinstance(message.get('data_b64'), str):
                raise AssertionError('Invalid live frame envelope')
            raw = base64.b64decode(message['data_b64'], validate=True)
            if not raw.startswith(b'\xff\xd8\xff') or len(raw) != message.get('bytes') or len(raw) > 1_000_000:
                raise AssertionError('Invalid or oversized live JPEG')
            del raw
            at = time.perf_counter_ns()
            received.append((sequence, at))
            capture = message.get('capture_process_offset_ms')
            capture_encode = message.get('capture_to_encoded_ms')
            if not _number(capture) or not _number(capture_encode):
                raise AssertionError('Frame capture timing unavailable')
            encoded.append(float(capture_encode))
            ack_id = f'p0-frame-ack-{sequence}'
            pending[ack_id] = float(capture)
            connection.send(envelope(key, ack_id, 'health', {}))
        elif kind == 'response' and msg_id in pending:
            if message.get('status') != 200:
                raise AssertionError('Frame acknowledgement command failed')
            timing = message.get('timing') or {}
            ack_received = timing.get('receive_process_offset_ms')
            capture = pending.pop(msg_id)
            if not _number(ack_received) or ack_received < capture:
                raise AssertionError('Frame acknowledgement timing invalid')
            bounds.append(float(ack_received) - capture)
        elif kind == 'response' and msg_id == ident:
            if message.get('status') != 200:
                raise AssertionError('Live stream returned a failure')
            response = message
    if response is None or pending or len(received) < 2 or len(bounds) != len(received):
        raise AssertionError('Live frames or acknowledgement timings incomplete')
    final = response.get('result') or {}
    if final.get('frame_count') != len(received) or final.get('frames') is not None:
        raise AssertionError('Live response was not an incremental stream')
    fps = (len(received) - 1) * 1e9 / (received[-1][1] - received[0][1])
    age_stats = stats(bounds)
    result['live_view'] = {
        'definition': 'individual frame messages observed before final response, 3 seconds, requested 5 fps, JPEG q65, max width 720',
        'frames_received': len(received), 'frames_dropped_reported': final.get('frames_dropped'),
        'first_frame_host_e2e_ms': round((received[0][1] - started) / 1e6, 3),
        'observed_fps_between_first_last': round(fps, 3), 'target_fps_4_to_6': 4 <= fps <= 6,
        'capture_to_encoded_on_device': stats(encoded),
        'capture_to_agent_ack_roundtrip_upper_bound': age_stats,
        'upper_bound_definition': 'on-device PixelCopy-request to on-device receipt of immediately returned agent health acknowledgement; includes return trip, no clock synchronization',
        'target_capture_to_agent_under_300_ms_proven_for_all_samples': age_stats['max_ms'] < 300,
    }
    result['complete'] = True
    save()
    return result

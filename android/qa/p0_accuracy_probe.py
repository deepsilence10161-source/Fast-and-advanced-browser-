#!/usr/bin/env python3
"""Exercise P0 snapshots and human input on the isolated Android WebView fixture.

The caller supplies an already-connected *disposable emulator* loopback relay.
No page contents, identifiers, selectors, image bytes, secrets or URLs are saved.
This is a bounded fixture test, not a production-relay or physical-phone test.
"""
from __future__ import annotations

import json
import time
from pathlib import Path


def one_node(nodes, html_id):
    matches = [node for node in nodes if isinstance(node, dict) and node.get('id') == html_id]
    if len(matches) != 1 or not isinstance(matches[0].get('element_id'), str):
        raise AssertionError('Expected one uniquely identified fixture element')
    return matches[0]


def run_accuracy(connection, key: str, *, envelope, recv_response, stats, output: Path) -> dict:
    report = {
        'complete': False,
        'scope': 'disposable non-debuggable Android emulator, inert local fixture and WSS; not phone or production relay',
        'measurement_note': 'small fixture only; request-send to complete response on local WSS, not a general CPU or real-network benchmark',
        'real_relay': 'PENDING (user-run)',
        'checks': {},
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    counter = 0
    stage = 'setup'
    created = False

    def save():
        output.write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')

    def request(op, args, timeout=30):
        nonlocal counter
        counter += 1
        ident = f'p0-accuracy-{counter}'
        sent = time.perf_counter_ns()
        connection.send(envelope(key, ident, op, args))
        response = recv_response(connection, {ident}, timeout=timeout)
        elapsed = (time.perf_counter_ns() - sent) / 1_000_000.0
        return response, elapsed

    def expect(response, status=200, reason=None):
        if response.get('status') != status or (reason is not None and response.get('reason') != reason):
            observed = response.get('status')
            report['observed_http_status'] = observed if isinstance(observed, int) and 100 <= observed <= 599 else None
            observed_reason = response.get('reason')
            known = {'target_not_found', 'target_obscured', 'target_moved', 'target_not_interactable',
                     'target_disabled', 'target_inspection_failed', 'credential_field_focused',
                     'scroll_no_movement', 'result_unknown', 'snapshot_unavailable', 'action_budget_exhausted'}
            report['observed_reason'] = observed_reason if isinstance(observed_reason, str) and observed_reason in known else 'other'
            raise AssertionError('Unexpected response status or reason')
        return response.get('result') or {}

    def evaluate(script):
        response, _ = request('evaluate', {'js': script})
        return expect(response).get('result')

    def passed(name):
        report['checks'][name] = 'PASS'
        save()

    setup = """/* acc:setup */(function(){
      if(location.href!=='http://127.0.0.1:18765/one'||!document.body)return false;
      var prior=document.getElementById('p0-accuracy-root');if(prior)prior.remove();
      var root=document.createElement('div');root.id='p0-accuracy-root';
      root.style.cssText='position:fixed;left:12px;top:12px;width:220px;padding:8px;background:white;z-index:2147483647';
      root.innerHTML='<button id="p0-stable" style="width:180px;height:50px" onclick="window.__p0Clicks=(window.__p0Clicks||0)+1">Initial</button><input id="p0-type" type="text" style="width:180px;height:40px">';
      window.__p0Clicks=0;document.body.appendChild(root);window.scrollTo(0,0);return true;
    })()"""
    cleanup = """/* acc:cleanup */(function(){
      var cover=document.getElementById('p0-accuracy-cover');if(cover)cover.remove();
      var root=document.getElementById('p0-accuracy-root');if(root)root.remove();
      delete window.__p0Clicks;window.scrollTo(0,0);return true;
    })()"""
    save()
    try:
        if evaluate(setup) is not True:
            raise AssertionError('Expected inert fixture unavailable')
        created = True
        stage = 'full_snapshot'
        response, full_ms = request('snapshot', {'max_nodes': 2000})
        full = expect(response)
        base = full.get('snapshot_id')
        if not isinstance(base, str) or not base:
            raise AssertionError('Full snapshot ID unavailable')
        original_base = base
        target = one_node(full.get('nodes') or [], 'p0-stable')
        target_id = target['element_id']
        if target.get('selector') != '#p0-stable':
            raise AssertionError('Expected unique selector missing')
        full_bytes = len(json.dumps(full, separators=(',', ':'), ensure_ascii=False).encode('utf-8'))
        passed('full_snapshot_and_selector')

        stage = 'unchanged_deltas'
        delta_ms, delta_bytes = [], []
        for _ in range(10):
            response, elapsed = request('snapshot_delta', {'base_snapshot_id': base, 'max_nodes': 2000})
            delta = expect(response)
            if delta.get('reset') is not False or any(delta.get(field) for field in (
                'nodes_added', 'nodes_changed', 'node_ids_removed',
                'accessibility_added', 'accessibility_changed', 'accessibility_ids_removed')):
                raise AssertionError('Unchanged fixture produced an unexpected node delta')
            base = delta.get('snapshot_id')
            if not isinstance(base, str) or not base:
                raise AssertionError('Delta snapshot ID unavailable')
            delta_ms.append(elapsed)
            delta_bytes.append(len(json.dumps(delta, separators=(',', ':'), ensure_ascii=False).encode('utf-8')))
        report['fixture_snapshot_measurement'] = {
            'full_response_result_bytes': full_bytes, 'full_local_e2e_ms': round(full_ms, 3),
            'unchanged_delta_result_bytes_min': min(delta_bytes), 'unchanged_delta_result_bytes_max': max(delta_bytes),
            'unchanged_delta_local_e2e': stats(delta_ms),
            'note': 'ten sequential deltas on one small static fixture; implementation scans bounded DOM each time',
        }
        passed('unchanged_delta')

        stage = 'rerender'
        if evaluate("""/* acc:rerender */(function(){var old=document.getElementById('p0-stable');
          if(!old)return false;var next=old.cloneNode(true);next.textContent='Updated';old.replaceWith(next);return true;})()""") is not True:
            raise AssertionError('Fixture re-render failed')
        response, _ = request('snapshot_delta', {'base_snapshot_id': base, 'max_nodes': 2000})
        delta = expect(response)
        changed = one_node(delta.get('nodes_changed') or [], 'p0-stable')
        if delta.get('reset') is not False or changed['element_id'] != target_id or target_id in (delta.get('node_ids_removed') or []):
            raise AssertionError('Stable identity did not survive unique fixture re-render')
        base = delta.get('snapshot_id')
        passed('unique_anchor_id_survives_rerender')

        stage = 'human_click'
        response, _ = request('human_click', {'selector': '#p0-stable', 'seed': 123})
        if expect(response).get('verification') != 'hit_test_before_touch':
            raise AssertionError('Human click was not hit-tested')
        if evaluate('/* acc:click_count */ window.__p0Clicks===1') is not True:
            raise AssertionError('Fixture click did not cause exactly one observable click')
        passed('human_click_observed_once')

        stage = 'obscured_click'
        if evaluate("""/* acc:cover */(function(){var el=document.getElementById('p0-stable');if(!el)return false;
          var r=el.getBoundingClientRect(),c=document.createElement('div');c.id='p0-accuracy-cover';
          c.style.cssText='position:fixed;background:rgba(0,0,0,.1);z-index:2147483647;left:'+r.left+'px;top:'+r.top+'px;width:'+r.width+'px;height:'+r.height+'px';
          document.body.appendChild(c);return true;})()""") is not True:
            raise AssertionError('Fixture cover failed')
        response, _ = request('human_click', {'selector': '#p0-stable', 'seed': 123})
        expect(response, 409, 'target_obscured')
        if evaluate("/* acc:uncover */(function(){var c=document.getElementById('p0-accuracy-cover');if(c)c.remove();return window.__p0Clicks===1})()") is not True:
            raise AssertionError('Obscured click changed fixture state')
        passed('human_click_obscured_reason_no_click')

        stage = 'missing_click'
        response, _ = request('human_click', {'selector': '#p0-missing', 'seed': 123})
        expect(response, 404, 'target_not_found')
        passed('human_click_missing_reason')

        stage = 'human_type'
        response, _ = request('human_type', {'selector': '#p0-type', 'text': 'GF42', 'clear': True, 'perKeyDelayMs': 0})
        if expect(response).get('verification') != 'input_dispatched':
            raise AssertionError('Human type dispatch was not reported')
        if evaluate("/* acc:type_value */ document.getElementById('p0-type').value==='GF42'") is not True:
            raise AssertionError('Fixture input did not contain expected inert text')
        passed('human_type_observed_value')

        stage = 'credential_guard'
        response, _ = request('human_type', {'selector': '#password', 'text': 'x', 'perKeyDelayMs': 0})
        expect(response, 403, 'credential_field_focused')
        if evaluate("/* acc:credential_empty */ document.getElementById('password').value==='' ") is not True:
            raise AssertionError('Fixture credential field unexpectedly changed')
        passed('human_type_credential_rejected')

        stage = 'human_scroll'
        if evaluate("""/* acc:scroll_prepare */(function(){if(document.activeElement)document.activeElement.blur();
          document.getElementById('p0-accuracy-root').style.display='none';window.scrollTo(0,0);return true;})()""") is not True:
            raise AssertionError('Fixture scroll preparation failed')
        time.sleep(.3)
        before = evaluate('/* acc:scroll_before */ window.scrollY')
        if isinstance(before, bool) or not isinstance(before, (int, float)):
            raise AssertionError('Fixture initial scroll unavailable')
        response, _ = request('human_scroll', {'kind': 'reel', 'direction': 1, 'seed': 123})
        if expect(response).get('verification') != 'scroll_state_changed':
            raise AssertionError('Human scroll was not observed')
        after = evaluate('/* acc:scroll_after */ window.scrollY')
        if isinstance(after, bool) or not isinstance(after, (int, float)) or after <= before + 1:
            raise AssertionError('Fixture document did not move down')
        passed('human_scroll_observed_movement')

        stage = 'removal_delta'
        if evaluate("/* acc:remove */(function(){var el=document.getElementById('p0-stable');if(!el)return false;el.remove();return true;})()") is not True:
            raise AssertionError('Fixture removal failed')
        response, _ = request('snapshot_delta', {'base_snapshot_id': base, 'max_nodes': 2000})
        delta = expect(response)
        if delta.get('reset') is not False or target_id not in (delta.get('node_ids_removed') or []):
            raise AssertionError('Fixture removal was not transmitted')
        passed('removed_node_in_delta')

        stage = 'stale_base'
        response, _ = request('snapshot_delta', {'base_snapshot_id': original_base, 'max_nodes': 2000})
        reset = expect(response)
        if reset.get('reset') is not True or reset.get('reason') != 'baseline_mismatch' or not isinstance(reset.get('snapshot'), dict):
            raise AssertionError('Stale baseline did not trigger full reset')
        passed('stale_base_resets')

        stage = 'limit_change'
        response, _ = request('snapshot_delta', {'base_snapshot_id': reset.get('snapshot_id'), 'max_nodes': 100})
        reset = expect(response)
        if reset.get('reset') is not True or reset.get('reason') != 'limit_changed' or not isinstance(reset.get('snapshot'), dict):
            raise AssertionError('Changed limit did not trigger full reset')
        passed('changed_limit_resets')

        stage = 'cleanup'
        if evaluate(cleanup) is not True:
            raise AssertionError('Fixture cleanup not confirmed')
        created = False
        passed('fixture_cleanup')
        report['complete'] = True
        save()
        return report
    except Exception as error:
        report['failure_stage'] = stage
        report['failure_type'] = type(error).__name__
        save()
        raise
    finally:
        if created:
            try:
                response, _ = request('evaluate', {'js': cleanup}, timeout=5)
                report['cleanup_after_failure'] = 'PASS' if response.get('status') == 200 else 'NOT VERIFIED'
            except Exception:
                report['cleanup_after_failure'] = 'NOT VERIFIED'
            save()

#!/usr/bin/env python3
"""Optional real-Chromium test for the exact Kotlin snapshot template.

This is not an Android WebView or physical-device performance test. Requires
Playwright and a Chromium executable. No phone, network, or credentials used.
"""
import json
import os
from pathlib import Path
import re
import textwrap

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / 'android/app/src/main/java/com/gfbrowser/core/SnapshotScripts.kt'
match = re.search(r'private val snapshotTemplate = """\n(.*?)\n    """\.trimIndent\(\)', SOURCE.read_text(), re.S)
if not match:
    raise RuntimeError('snapshot template not found')
TEMPLATE = textwrap.dedent(match.group(1))


def kotlin_js(source, marker):
    text = source.read_text()
    start = text.index('"""', text.index(marker)) + 3
    end = text.index('""".trimIndent()', start)
    return textwrap.dedent(text[start:end])


def render(maximum=2000, base=None):
    return (TEMPLATE.replace('__MAX_NODES__', str(maximum))
            .replace('__WANT_DELTA__', 'true' if base is not None else 'false')
            .replace('__BASE__', json.dumps(base or '', ensure_ascii=True)))


def snap(page, maximum=2000, base=None):
    return json.loads(page.evaluate(render(maximum, base)))


def by_html_id(items, target):
    return next(item for item in items if item.get('id') == target)


def run():
    with sync_playwright() as pw:
        kwargs = {'headless': True, 'args': ['--no-sandbox', '--disable-dev-shm-usage']}
        executable = os.environ.get('PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH')
        if executable:
            kwargs['executable_path'] = executable
        browser = pw.chromium.launch(**kwargs)
        page = browser.new_page(viewport={'width': 900, 'height': 700})
        page.set_default_timeout(5000)
        page.set_default_navigation_timeout(5000)
        page.set_content('<main><button id="save" type="button">Save</button>'
                         '<input data-testid="entry" value="x"><span>unkeyed</span></main>')
        full = snap(page)
        print('probe: full', flush=True)
        button = by_html_id(full['nodes'], 'save')
        first_id = button['element_id']
        assert first_id and full['snapshot_id'] and button['selector'] == '#save'
        test_node = next(n for n in full['nodes'] if (n.get('selector') or '').startswith('[data-testid='))
        assert page.evaluate('(selector) => !!document.querySelector(selector)', test_node['selector'])
        unchanged = snap(page, base=full['snapshot_id'])
        print('probe: unchanged', flush=True)
        assert not unchanged['reset']
        assert not any(unchanged[key] for key in ('nodes_added', 'nodes_changed', 'node_ids_removed',
                                                  'accessibility_added', 'accessibility_changed', 'accessibility_ids_removed'))
        assert not unchanged['metadata_changes']
        assert 'node_order' not in unchanged
        page.eval_on_selector('#save', "el => el.outerHTML = '<button id=\"save\" type=\"button\">Saved</button>'")
        changed = snap(page, base=unchanged['snapshot_id'])
        print('probe: changed', flush=True)
        replacement = by_html_id(changed['nodes_changed'], 'save')
        assert replacement['element_id'] == first_id, 'unique ID should survive a same-kind replacement'
        assert replacement['text'] == 'Saved'
        page.evaluate("document.body.insertAdjacentHTML('beforeend','<button id=\"save\" type=\"button\">duplicate</button>')")
        duplicated = snap(page, base=changed['snapshot_id'])
        print('probe: duplicated', flush=True)
        assert first_id in duplicated['node_ids_removed'], 'ambiguous anchor must be invalidated'
        additions = [n for n in duplicated['nodes_added'] if n.get('id') == 'save']
        assert len(additions) == 2 and len({n['element_id'] for n in additions}) == 2
        assert all(n['element_id'] != first_id for n in additions)
        page.evaluate("document.querySelector('main span').outerHTML='<span>unkeyed</span>'")
        weak = snap(page, base=duplicated['snapshot_id'])
        print('probe: weak', flush=True)
        assert weak['nodes_added'] and weak['node_ids_removed'], 'unkeyed replacement must not reuse an identity'
        stale = snap(page, base=full['snapshot_id'])
        print('probe: stale', flush=True)
        assert stale['reset'] and stale['reason'] == 'baseline_mismatch' and 'nodes' in stale['snapshot']
        changed_limit = snap(page, maximum=5, base=stale['snapshot_id'])
        print('probe: changed_limit', flush=True)
        assert changed_limit['reset'] and changed_limit['reason'] == 'limit_changed'
        # Duplicates outside a truncated snapshot must never make the first ID look unique.
        truncated = changed_limit['snapshot']
        save = next((n for n in truncated['nodes'] if n.get('id') == 'save'), None)
        if save:
            assert ':id:save:' not in save['element_id']
        page.goto('data:text/html,<button id="save" type="button">New document</button>')
        navigation = snap(page, maximum=5, base=changed_limit['snapshot_id'])
        print('probe: navigation', flush=True)
        assert navigation['reset'] and navigation['reason'] == 'baseline_missing'
        assert by_html_id(navigation['snapshot']['nodes'], 'save')['element_id'] != first_id
        # Exercise the exact selector/hit-test and text scripts in a real browser.
        verify = kotlin_js(SOURCE, 'fun verifyClick(')
        webview = ROOT / 'android/app/src/main/java/com/gfbrowser/web/WebViewEngine.kt'
        credentials = kotlin_js(webview, 'private val credentialDetectorJs =')
        focus = kotlin_js(webview, 'val focusScript =')
        insert = kotlin_js(webview, 'private fun insertScript(')
        page.set_content('<button id="target" style="position:absolute;left:20px;top:20px;width:100px;height:50px">Tap</button>'
                         '<input id="q" style="position:absolute;top:100px"><input id="other" style="position:absolute;top:150px">'
                         '<input id="secret" type="password"><input id="disabled" disabled>')
        def click_check(selector, x=50, y=40):
            script = verify.replace('${jsonString(selector)}', json.dumps(selector)).replace('$x', str(x)).replace('$y', str(y))
            return page.evaluate(script)
        assert click_check('#target') == 'ok'
        page.evaluate("document.body.insertAdjacentHTML('beforeend','<div id=overlay style=\"position:absolute;left:20px;top:20px;width:100px;height:50px;z-index:100\"></div>')")
        assert click_check('#target') == 'target_obscured'
        page.eval_on_selector('#overlay', 'el => el.remove()')
        assert click_check('#target', x=300) == 'target_moved'
        assert click_check('[') == 'selector_invalid'
        page.eval_on_selector('#target', 'el => el.disabled=true')
        assert click_check('#target') == 'target_disabled'
        def focus_check(selector, clear=False):
            script = (focus.replace('${credentialDetectorJs}', credentials)
                      .replace('${SnapshotScripts.jsonString(selector)}', json.dumps(selector))
                      .replace('${clear}', str(clear).lower()))
            return page.evaluate(script)
        def insert_check(selector, value):
            script = (insert.replace('${credentialDetectorJs}', credentials)
                      .replace('${SnapshotScripts.jsonString(selector)}', json.dumps(selector))
                      .replace('${SnapshotScripts.jsonString(value)}', json.dumps(value)))
            return page.evaluate(script)
        assert focus_check('#q') == 'ok'
        assert insert_check('#q', 'hello') == 'ok'
        assert page.eval_on_selector('#q', 'el => el.value') == 'hello'
        page.eval_on_selector('#q', 'el => el.setSelectionRange(2, 4)')
        page.evaluate('document.execCommand = () => false')
        assert insert_check('#q', 'X') == 'ok'
        assert page.eval_on_selector('#q', 'el => el.value') == 'heXo'
        page.eval_on_selector('#other', 'el => el.focus()')
        assert insert_check('#q', 'wrong') == 'focus-lost'
        assert page.eval_on_selector('#other', 'el => el.value') == ''
        assert focus_check('#secret') == 'credential'
        assert focus_check('#disabled') == 'disabled'
        print(json.dumps({'result': 'PASS', 'cases': ['unchanged', 'unique-rerender', 'duplicate-id',
              'unkeyed-rerender', 'stale-base', 'limit-change', 'navigation', 'click-hit-test', 'type-focus-guard'],
              'full_fixture_bytes': len(json.dumps(full).encode()),
              'unchanged_delta_bytes': len(json.dumps(unchanged).encode()),
              'environment': 'desktop Chromium; not Android WebView'}))
        browser.close()


if __name__ == '__main__':
    run()

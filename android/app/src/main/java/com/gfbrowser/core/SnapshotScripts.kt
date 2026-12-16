package com.gfbrowser.core

/** JavaScript snippets evaluated inside the WebView by the engine bridge. */
object SnapshotScripts {
    /** Full snapshots and deltas share a document-scoped baseline in the page. */
    fun snapshot(maxNodes: Int): String = snapshotScript(maxNodes, false, "")

    fun snapshotDelta(maxNodes: Int, baseSnapshotId: String): String = snapshotScript(maxNodes, true, baseSnapshotId)

    private fun snapshotScript(maxNodes: Int, delta: Boolean, base: String): String = snapshotTemplate
        .replace("__MAX_NODES__", maxNodes.coerceIn(1, 5000).toString())
        .replace("__WANT_DELTA__", delta.toString())
        .replace("__BASE__", jsonString(base))

    private val snapshotTemplate = """
        (function () {
          var MAX = __MAX_NODES__;
          var WANT_DELTA = __WANT_DELTA__;
          var BASE = __BASE__;
          var SLOT = '__gf_snapshot_state_3f1789_v2';
          var state = window[SLOT];
          function token() {
            var bytes = new Uint8Array(12);
            try { crypto.getRandomValues(bytes); }
            catch (e) { for (var i = 0; i < bytes.length; i++) bytes[i] = Math.floor(Math.random() * 256); }
            return Array.prototype.map.call(bytes, function (b) { return ('0' + b.toString(16)).slice(-2); }).join('');
          }
          if (!state || state.marker !== 'gf-snapshot-v2' || !(state.ids instanceof WeakMap) || !state.doc) {
            state = { marker: 'gf-snapshot-v2', doc: token(), revision: 0, next: 1, ids: new WeakMap(), previous: null };
            try { Object.defineProperty(window, SLOT, { value: state, configurable: true, writable: true }); }
            catch (e) { return JSON.stringify({ snapshot_error: 'snapshot_state_unavailable' }); }
          }
          // Count candidates across the entire light DOM, not only the truncated
          // snapshot. If the scan is too large, use weak node identities instead.
          var candidates = document.querySelectorAll('[id],[data-testid]');
          var countIds = new Map(), countTests = new Map();
          var useAnchors = candidates.length <= 25000;
          function count(map, value) { if (value && value.length <= 128) map.set(value, (map.get(value) || 0) + 1); }
          if (useAnchors) for (var ci = 0; ci < candidates.length; ci++) {
            count(countIds, candidates[ci].getAttribute('id'));
            count(countTests, candidates[ci].getAttribute('data-testid'));
          }
          function escapeKey(value) { try { return encodeURIComponent(value); } catch (e) { return null; } }
          function identity(el) {
            var tag = el.tagName.toLowerCase();
            var kind = '', key = null;
            if (useAnchors && el.getRootNode() === document) {
              var id = el.getAttribute('id'), testid = el.getAttribute('data-testid');
              if (id && id.length <= 128 && countIds.get(id) === 1) { kind = 'id'; key = id; }
              else if (testid && testid.length <= 128 && countTests.get(testid) === 1) { kind = 'testid'; key = testid; }
            }
            if (key !== null) {
              var encoded = escapeKey(key), role = escapeKey(el.getAttribute('role') || ''), type = escapeKey(el.getAttribute('type') || '');
              if (encoded !== null && role !== null && type !== null)
                return state.doc + ':' + kind + ':' + encoded + ':' + tag + ':' + role + ':' + type;
            }
            if (!state.ids.has(el)) state.ids.set(el, state.doc + ':node:' + state.next++);
            return state.ids.get(el);
          }
          function uniqueSelector(el) {
            if (!useAnchors || el.getRootNode() !== document || !window.CSS || typeof CSS.escape !== 'function') return null;
            var id = el.getAttribute('id'), testid = el.getAttribute('data-testid');
            if (id && id.length <= 128 && countIds.get(id) === 1) return '#' + CSS.escape(id);
            if (testid && testid.length <= 128 && countTests.get(testid) === 1) return '[data-testid=' + CSS.escape(testid) + ']';
            return null;
          }
          var nodes = [], ax = [], truncated = false;
          function walk(root) {
            var all = root.querySelectorAll('*');
            for (var i = 0; i < all.length; i++) {
              if (nodes.length >= MAX) { truncated = true; return; }
              var el = all[i], elementId = identity(el), rect = el.getBoundingClientRect(), style = null, text = '';
              try { style = getComputedStyle(el); } catch (e) {}
              try { text = (el.innerText || '').trim().slice(0, 300); } catch (e) {}
              var visible = rect.width > 0 && rect.height > 0 && (!style || style.visibility !== 'hidden') && (!style || style.display !== 'none');
              var box = { x: Math.round(rect.x), y: Math.round(rect.y), width: Math.round(rect.width), height: Math.round(rect.height) };
              nodes.push({ element_id: elementId, selector: uniqueSelector(el), tag: el.tagName.toLowerCase(), id: el.id || null,
                role: el.getAttribute('role'), name: el.getAttribute('aria-label') || el.getAttribute('name') || null,
                type: el.getAttribute('type'), text: text || null, href: el.getAttribute('href'), visible: visible, box: box });
              if (el.matches && el.matches('a, button, input, select, textarea, video, audio, img, h1, h2, h3')) {
                ax.push({ element_id: elementId, role: el.tagName.toLowerCase(),
                  name: el.getAttribute('aria-label') || text.slice(0, 120) || el.getAttribute('href') || null,
                  type: el.getAttribute('type') || null, disabled: !!el.disabled,
                  checked: (el.type === 'checkbox' || el.type === 'radio') ? !!el.checked : null, box: box });
              }
              if (el.shadowRoot) walk(el.shadowRoot);
            }
          }
          var media = [], mediaEls = document.querySelectorAll('video, audio, source');
          for (var m = 0; m < mediaEls.length; m++) {
            var item = mediaEls[m], src = item.currentSrc || item.src || '';
            if (!src) continue;
            media.push({ url: src,
              kind: item.tagName.toLowerCase() === 'audio' ? 'audio' : (item.tagName.toLowerCase() === 'source' ? (item.type || '').split('/')[0] : 'video'),
              content_type: item.type || null,
              duration: (typeof item.duration === 'number' && isFinite(item.duration)) ? item.duration : null,
              reachable: src.indexOf('blob:') !== 0 });
          }
          walk(document);
          var focused = document.activeElement, focusedType = focused && focused.type ? String(focused.type).toLowerCase() : '';
          var sensitive = focusedType === 'password' || /otp|one-time|verification code/i.test((focused && focused.name || '') + ' ' + (focused && focused.id || ''));
          var meta = { url: location.href, title: document.title,
            scroll: { x: window.scrollX, y: window.scrollY, h: document.documentElement.scrollHeight },
            node_count: nodes.length, truncated: truncated, media: media, password_field_focused: sensitive,
            body_text_tail: (document.body ? document.body.innerText : '').slice(-4000) };
          var previous = state.previous, snapshotId = state.doc + ':' + (++state.revision);
          function index(items) {
            var out = new Map();
            for (var i = 0; i < items.length; i++) out.set(items[i].element_id, JSON.stringify(items[i]));
            return out;
          }
          var nodeIndex = index(nodes), axIndex = index(ax);
          var nodeOrder = nodes.map(function (n) { return n.element_id; });
          var axOrder = ax.map(function (n) { return n.element_id; });
          var current = { id: snapshotId, max: MAX, nodes: nodeIndex, ax: axIndex,
            nodeOrder: JSON.stringify(nodeOrder), axOrder: JSON.stringify(axOrder), meta: {} };
          Object.keys(meta).forEach(function (key) { current.meta[key] = JSON.stringify(meta[key]); });
          state.previous = current;
          var full = { snapshot_schema: 'gf_snapshot_v2', snapshot_id: snapshotId };
          Object.keys(meta).forEach(function (key) { full[key] = meta[key]; });
          full.nodes = nodes; full.accessibility = ax;
          if (!WANT_DELTA) return JSON.stringify(full);
          if (!previous || previous.id !== BASE || previous.max !== MAX) {
            return JSON.stringify({ reset: true, reason: !previous ? 'baseline_missing' : (previous.id !== BASE ? 'baseline_mismatch' : 'limit_changed'),
              snapshot_id: snapshotId, snapshot: full });
          }
          function changes(items, before, after) {
            var added = [], changed = [], removed = [];
            for (var i = 0; i < items.length; i++) {
              var id = items[i].element_id;
              if (!before.has(id)) added.push(items[i]);
              else if (before.get(id) !== after.get(id)) changed.push(items[i]);
            }
            before.forEach(function (value, id) { if (!after.has(id)) removed.push(id); });
            return { added: added, changed: changed, removed: removed };
          }
          var n = changes(nodes, previous.nodes, nodeIndex), a = changes(ax, previous.ax, axIndex), metaChanges = {};
          Object.keys(meta).forEach(function (key) { if (current.meta[key] !== previous.meta[key]) metaChanges[key] = meta[key]; });
          var result = { snapshot_schema: 'gf_snapshot_v2', reset: false, base_snapshot_id: BASE, snapshot_id: snapshotId,
            nodes_added: n.added, nodes_changed: n.changed, node_ids_removed: n.removed,
            accessibility_added: a.added, accessibility_changed: a.changed, accessibility_ids_removed: a.removed,
            metadata_changes: metaChanges };
          if (previous.nodeOrder !== current.nodeOrder) result.node_order = nodeOrder;
          if (previous.axOrder !== current.axOrder) result.accessibility_order = axOrder;
          return JSON.stringify(result);
        })()
    """.trimIndent()

    fun bodyText(): String = "(document.body ? document.body.innerText.slice(0, 20000) : '')"

    fun mediaList(): String = """
        (function () {
          var out = [];
          var els = document.querySelectorAll('video, audio, source');
          for (var i = 0; i < els.length; i++) {
            var el = els[i];
            var src = el.currentSrc || el.src || '';
            if (!src) continue;
            var tag = el.tagName.toLowerCase();
            out.push({
              url: src,
              kind: tag === 'audio' ? 'audio' : (tag === 'source' ? (el.type || '').split('/')[0] : 'video'),
              content_type: el.type || null,
              duration: (typeof el.duration === 'number' && isFinite(el.duration)) ? el.duration : null,
              reachable: src.indexOf('blob:') !== 0
            });
          }
          return JSON.stringify(out);
        })()
    """.trimIndent()

    fun locate(selector: String): String = """
        (function () {
          var el;
          try { el = document.querySelector(${jsonString(selector)}); }
          catch (e) { return JSON.stringify({ error: 'selector_invalid' }); }
          if (!el) return JSON.stringify({ error: 'target_not_found' });
          if (el.disabled || el.getAttribute('aria-disabled') === 'true') return JSON.stringify({ error: 'target_disabled' });
          el.scrollIntoView({ block: 'center', inline: 'center' });
          var r = el.getBoundingClientRect(), style = getComputedStyle(el);
          if (!r.width || !r.height || style.visibility === 'hidden' || style.display === 'none' || style.pointerEvents === 'none')
            return JSON.stringify({ error: 'target_not_interactable' });
          return JSON.stringify({ x: r.x, y: r.y, width: r.width, height: r.height });
        })()
    """.trimIndent()

    fun verifyClick(selector: String, x: Double, y: Double): String = """
        (function () {
          var el;
          try { el = document.querySelector(${jsonString(selector)}); } catch (e) { return 'selector_invalid'; }
          if (!el) return 'target_not_found';
          if (el.disabled || el.getAttribute('aria-disabled') === 'true') return 'target_disabled';
          var r = el.getBoundingClientRect(), style = getComputedStyle(el), x = $x, y = $y;
          if (!r.width || !r.height || style.visibility === 'hidden' || style.display === 'none' || style.pointerEvents === 'none') return 'target_not_interactable';
          if (x < r.left || x >= r.right || y < r.top || y >= r.bottom || x < 0 || y < 0 || x >= innerWidth || y >= innerHeight) return 'target_moved';
          var hit = document.elementFromPoint(x, y);
          if (!hit || (hit !== el && !el.contains(hit))) return 'target_obscured';
          return 'ok';
        })()
    """.trimIndent()

    fun clickSelector(selector: String): String = """
        (function () {
          var el = document.querySelector(${jsonString(selector)});
          if (!el) return JSON.stringify({ ok: false, error: 'not_found' });
          el.scrollIntoView({ block: 'center', inline: 'center' });
          var r = el.getBoundingClientRect();
          var x = r.x + r.width / 2, y = r.y + r.height / 2;
          var target = document.elementFromPoint(x, y) || el;
          ['mousedown','mouseup','click'].forEach(function (type) {
            target.dispatchEvent(new MouseEvent(type, { bubbles: true, cancelable: true, view: window, clientX: x, clientY: y, button: 0 }));
          });
          try { if (typeof el.focus === 'function') el.focus(); } catch (e) {}
          return JSON.stringify({ ok: true, x: x, y: y });
        })()
    """.trimIndent()

    /** Scroll helper: works for both document and the largest inner scroller. */
    fun scrollBy(): String = """
        (function (dy, dx, smooth) {
          var behavior = smooth ? 'smooth' : 'auto';
          var before = window.scrollY;
          window.scrollBy({ left: dx || 0, top: dy || 0, behavior: behavior });
          var moved = window.scrollY - before;
          if (Math.abs(moved) < Math.abs(dy) * 0.1) {
            var best = null, bestArea = 0;
            var all = document.querySelectorAll('div, section, main, article');
            for (var i = 0; i < all.length && i < 400; i++) {
              var el = all[i];
              if (el.scrollHeight > el.clientHeight + 40) {
                var area = el.clientWidth * el.clientHeight;
                if (area > bestArea) { bestArea = area; best = el; }
              }
            }
            if (best) best.scrollBy(dx || 0, dy || 0);
          }
          return JSON.stringify({ x: window.scrollX, y: window.scrollY });
        })
    """.trimIndent()

    fun jsonString(value: String): String = org.json.JSONObject.quote(value)
        .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
}

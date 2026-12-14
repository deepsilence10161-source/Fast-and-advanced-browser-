package com.gfbrowser.core

/** JavaScript snippets evaluated inside the WebView by the engine bridge. */
object SnapshotScripts {
    /**
     * Structured DOM outline + accessibility-style node tree + media list.
     * Returns a JSON string (evaluated via the in-page JS bridge, which returns strings).
     */
    fun snapshot(maxNodes: Int): String = """
        (function () {
          var MAX = $maxNodes;
          var nodes = [];
          var ax = [];
          function walk(root, depth) {
            if (nodes.length >= MAX) return;
            var all = root.querySelectorAll('*');
            for (var i = 0; i < all.length; i++) {
              if (nodes.length >= MAX) return;
              var el = all[i];
              var rect = el.getBoundingClientRect();
              var style = null;
              try { style = getComputedStyle(el); } catch (e) {}
              var text = '';
              try {
                text = (el.innerText || '').trim().slice(0, 300);
              } catch (e) {}
              var visible = rect.width > 0 && rect.height > 0 && (!style || style.visibility !== 'hidden') && (!style || style.display !== 'none');
              nodes.push({
                tag: el.tagName.toLowerCase(),
                id: el.id || null,
                role: el.getAttribute('role'),
                name: el.getAttribute('aria-label') || el.getAttribute('name') || null,
                type: el.getAttribute('type'),
                text: text || null,
                href: el.getAttribute('href'),
                visible: visible,
                box: { x: Math.round(rect.x), y: Math.round(rect.y), width: Math.round(rect.width), height: Math.round(rect.height) }
              });
              if (el.matches && el.matches('a, button, input, select, textarea, video, audio, img, h1, h2, h3')) {
                ax.push({
                  role: el.tagName.toLowerCase(),
                  name: el.getAttribute('aria-label') || text.slice(0, 120) || el.getAttribute('href') || null,
                  type: el.getAttribute('type') || null,
                  disabled: !!el.disabled,
                  checked: (el.type === 'checkbox' || el.type === 'radio') ? !!el.checked : null,
                  box: { x: Math.round(rect.x), y: Math.round(rect.y), width: Math.round(rect.width), height: Math.round(rect.height) }
                });
              }
              if (el.shadowRoot) walk(el.shadowRoot, depth + 1);
            }
          }
          var media = [];
          var mediaEls = document.querySelectorAll('video, audio, source');
          for (var m = 0; m < mediaEls.length; m++) {
            var item = mediaEls[m];
            var src = item.currentSrc || item.src || '';
            if (!src) continue;
            media.push({
              url: src,
              kind: item.tagName.toLowerCase() === 'audio' ? 'audio' : (item.tagName.toLowerCase() === 'source' ? (item.type || '').split('/')[0] : 'video'),
              content_type: item.type || null,
              duration: (typeof item.duration === 'number' && isFinite(item.duration)) ? item.duration : null,
              reachable: src.indexOf('blob:') !== 0
            });
          }
          walk(document, 0);
          var focused = document.activeElement;
          var focusedType = focused && focused.type ? String(focused.type).toLowerCase() : '';
          var sensitive = focusedType === 'password' || /otp|one-time|verification code/i.test((focused && focused.name || '') + ' ' + (focused && focused.id || ''));
          return JSON.stringify({
            url: location.href,
            title: document.title,
            scroll: { x: window.scrollX, y: window.scrollY, h: document.documentElement.scrollHeight },
            node_count: nodes.length,
            nodes: nodes,
            accessibility: ax,
            media: media,
            password_field_focused: sensitive,
            body_text_tail: (document.body ? document.body.innerText : '').slice(-4000)
          });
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
          var el = document.querySelector(${jsonString(selector)});
          if (!el) return 'null';
          el.scrollIntoView({ block: 'center', inline: 'center' });
          var r = el.getBoundingClientRect();
          return JSON.stringify({ x: r.x, y: r.y, width: r.width, height: r.height });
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

    fun jsonString(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "")
        return "\"$escaped\""
    }
}

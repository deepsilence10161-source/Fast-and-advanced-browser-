/* Test fixture only: real ProseMirror editor, not shipped in the APK. */
import { schema } from 'prosemirror-schema-basic';
import { EditorState } from 'prosemirror-state';
import { EditorView } from 'prosemirror-view';
const initial = schema.node('doc', null, [schema.node('paragraph', null, schema.text('old content'))]);
window.gfPmEvents = [];
window.gfPmKeyEvents = [];
window.gfPm = new EditorView(document.querySelector('#pm'), {
  state: EditorState.create({ schema, doc: initial }),
});
window.gfPm.dom.addEventListener('input', event => window.gfPmEvents.push({ trusted: event.isTrusted, type: event.inputType || '' }));
window.gfPm.dom.addEventListener('keydown', event => window.gfPmKeyEvents.push({ key: event.key, trusted: event.isTrusted }));
window.gfPmReady = true;

// The studio's code editor: CodeMirror 6 behind the small interface editor.js uses.
// Built into app/src/main/assets/factory/ui/desk/vendor/codemirror.js by scripts/editor/build.mjs.
import { EditorState, Compartment } from '@codemirror/state';
import {
  EditorView, keymap, lineNumbers, highlightActiveLine, highlightActiveLineGutter, drawSelection,
  dropCursor, rectangularSelection, crosshairCursor, highlightSpecialChars
} from '@codemirror/view';
import { defaultKeymap, history, historyKeymap, indentWithTab } from '@codemirror/commands';
import {
  foldGutter, foldKeymap, indentOnInput, bracketMatching, syntaxHighlighting, HighlightStyle, indentUnit,
  ensureSyntaxTree
} from '@codemirror/language';
import { closeBrackets, closeBracketsKeymap, autocompletion, completionKeymap } from '@codemirror/autocomplete';
import { linter, lintGutter, setDiagnostics } from '@codemirror/lint';
import { highlightSelectionMatches } from '@codemirror/search';
import { tags } from '@lezer/highlight';
import { javascript } from '@codemirror/lang-javascript';
import { json } from '@codemirror/lang-json';
import { css } from '@codemirror/lang-css';
import { html } from '@codemirror/lang-html';
import { markdown } from '@codemirror/lang-markdown';

const LANGUAGES = {
  js: () => javascript(), mjs: () => javascript(), cjs: () => javascript(),
  ts: () => javascript({ typescript: true }),
  json: () => json(), webmanifest: () => json(),
  css: () => css(),
  html: () => html(), htm: () => html(), svg: () => html(), xml: () => html(),
  md: () => markdown()
};

// Colours come from the page's tokens, so a theme recolours the code as well.
const colours = HighlightStyle.define([
  { tag: [tags.comment, tags.lineComment, tags.blockComment, tags.docComment], color: 'var(--ae-syntax-comment)' },
  { tag: [tags.keyword, tags.controlKeyword, tags.moduleKeyword, tags.operatorKeyword, tags.definitionKeyword, tags.bool, tags.null, tags.self, tags.atom], color: 'var(--ae-syntax-keyword)' },
  { tag: [tags.string, tags.special(tags.string), tags.regexp, tags.character], color: 'var(--ae-syntax-string)' },
  { tag: [tags.number, tags.integer, tags.float, tags.unit, tags.color], color: 'var(--ae-syntax-number)' },
  { tag: [tags.propertyName, tags.attributeName, tags.definition(tags.propertyName)], color: 'var(--ae-syntax-property)' },
  { tag: [tags.function(tags.variableName), tags.function(tags.propertyName)], color: 'var(--ae-syntax-function)' },
  { tag: [tags.tagName, tags.typeName, tags.className, tags.namespace], color: 'var(--ae-syntax-tag)' },
  { tag: [tags.heading], color: 'var(--ae-syntax-keyword)', fontWeight: '650' },
  { tag: [tags.link, tags.url], color: 'var(--ae-syntax-property)' },
  { tag: [tags.emphasis], fontStyle: 'italic' },
  { tag: [tags.strong], fontWeight: '650' },
  { tag: [tags.invalid], color: 'var(--danger, #ff7b72)' }
]);

const look = EditorView.theme({
  '&': { height: '100%', color: 'var(--ink, #ededed)', backgroundColor: 'transparent', fontSize: '13px' },
  '&.cm-focused': { outline: 'none' },
  '.cm-scroller': { fontFamily: 'var(--mono, ui-monospace, monospace)', lineHeight: 'var(--ae-line, 20px)' },
  '.cm-content': { padding: '14px 0 80px', caretColor: 'var(--accent, #8b7cff)' },
  '.cm-line': { padding: '0 18px 0 8px' },
  '.cm-gutters': { color: 'var(--ink-3, #707070)', backgroundColor: 'transparent', border: 'none' },
  '.cm-lineNumbers .cm-gutterElement': { padding: '0 8px 0 14px', minWidth: '40px' },
  '.cm-gutter.cm-lineNumbers': { paddingTop: '0' },
  '.cm-activeLine': { backgroundColor: 'color-mix(in srgb, var(--surface-2, #252525) 55%, transparent)' },
  '.cm-activeLineGutter': { backgroundColor: 'transparent', color: 'var(--ink-2, #a6a6a6)' },
  '.cm-cursor, .cm-dropCursor': { borderLeftColor: 'var(--accent, #8b7cff)', borderLeftWidth: '2px' },
  '&.cm-focused > .cm-scroller > .cm-selectionLayer .cm-selectionBackground, .cm-selectionBackground, .cm-content ::selection':
    { backgroundColor: 'color-mix(in srgb, var(--accent, #8b7cff) 35%, transparent)' },
  '.cm-selectionMatch': { backgroundColor: 'color-mix(in srgb, var(--accent, #8b7cff) 16%, transparent)' },
  '&.cm-focused .cm-matchingBracket': { backgroundColor: 'color-mix(in srgb, var(--accent, #8b7cff) 24%, transparent)', outline: 'none' },
  '&.cm-focused .cm-nonmatchingBracket': { backgroundColor: 'var(--danger-soft, #3a1f21)' },
  '.cm-foldGutter .cm-gutterElement': { padding: '0 4px', color: 'var(--ink-3, #707070)', cursor: 'pointer' },
  '.cm-foldPlaceholder': { backgroundColor: 'var(--surface-2, #252525)', border: '1px solid var(--line, #2e2e2e)', color: 'var(--ink-2, #a6a6a6)' },
  '.cm-tooltip': { backgroundColor: 'var(--surface, #1a1a1a)', border: '1px solid var(--line, #2e2e2e)', color: 'var(--ink, #ededed)' },
  '.cm-tooltip-autocomplete > ul > li': { padding: '2px 8px' },
  '.cm-tooltip-autocomplete > ul > li[aria-selected]': { backgroundColor: 'var(--accent-soft, #2b2550)', color: 'var(--ink, #ededed)' },
  '.cm-completionDetail': { color: 'var(--ink-3, #707070)', fontStyle: 'normal', marginLeft: '8px' },
  '.cm-completionInfo': { maxWidth: '420px', whiteSpace: 'pre-wrap', padding: '6px 10px', fontFamily: 'var(--font, system-ui)', fontSize: '12px', lineHeight: '1.45' },
  '.cm-diagnostic-error': { borderLeftColor: 'var(--danger, #ff7b72)' },
  '.cm-lintRange-error': { backgroundImage: 'none', textDecoration: 'underline wavy var(--danger, #ff7b72)', textUnderlineOffset: '3px' },
  '.cm-gutter-lint': { width: '10px' },
  '.cm-lint-marker': { width: '8px', height: '8px' }
}, { dark: true });

/** Where the parser gave up: the places Lezer marks as errors, one per line. */
function syntaxProblems(state) {
  const tree = ensureSyntaxTree(state, state.doc.length, 400);
  const found = [];
  if (!tree) return found;
  const lines = new Set();
  tree.iterate({
    enter(node) {
      if (!node.type.isError) return;
      const line = state.doc.lineAt(node.from);
      if (lines.has(line.number)) return;
      lines.add(line.number);
      found.push({ from: node.from, to: Math.max(node.to, Math.min(node.from + 1, line.to)), line: line.number, column: node.from - line.from + 1 });
    }
  });
  return found;
}
const CHECKED = new Set(['js', 'mjs', 'cjs', 'json', 'webmanifest', 'css']);

function create(parent, options) {
  const language = new Compartment();
  const editable = new Compartment();
  const states = new Map();
  let key = null;
  let quiet = false;
  let locked = true;
  const said = text => (options.say ? options.say(text) : text);

  function extensions(extension) {
    const make = LANGUAGES[extension];
    // One source object per document: the completion keeps track of its sources by identity.
    const source = context => options.hints(context, extension);
    const data = [{ autocomplete: source }];
    const hints = options.hints ? [EditorState.languageData.of(() => data)] : [];
    const checks = CHECKED.has(extension) && options.lint !== false ? [
      lintGutter(),
      linter(view => syntaxProblems(view.state).map(problem => ({
        from: problem.from, to: problem.to, severity: 'error', message: said('Синтаксическая ошибка')
      })), { delay: 600 })
    ] : [];
    return [
      ...hints, ...checks,
      autocompletion({ activateOnTyping: true, icons: false }),
      lineNumbers(), highlightActiveLineGutter(), highlightSpecialChars(), history(), foldGutter(), drawSelection(),
      dropCursor(), EditorState.allowMultipleSelections.of(true), indentOnInput(), syntaxHighlighting(colours),
      bracketMatching(), closeBrackets(), rectangularSelection(), crosshairCursor(), highlightActiveLine(),
      highlightSelectionMatches(), indentUnit.of('  '), EditorState.tabSize.of(2), look,
      keymap.of([...closeBracketsKeymap, ...completionKeymap, ...defaultKeymap, ...historyKeymap, ...foldKeymap, indentWithTab]),
      language.of(make ? make() : []),
      editable.of([EditorState.readOnly.of(locked), EditorView.editable.of(!locked)]),
      EditorView.contentAttributes.of(options.attributes || {}),
      EditorView.updateListener.of(update => {
        if (update.docChanged && !quiet) options.change(update.state.doc.toString());
        if (update.docChanged || update.selectionSet) options.cursor();
      })
    ];
  }
  const view = new EditorView({ parent, state: EditorState.create({ doc: '', extensions: extensions('') }) });

  function replace(text) {
    const current = view.state.doc.toString();
    if (current === text) return;
    quiet = true;
    try {
      const head = Math.min(view.state.selection.main.head, text.length);
      view.dispatch({ changes: { from: 0, to: current.length, insert: text }, selection: { anchor: head } });
    } finally { quiet = false; }
  }

  let shownExtension = '';
  return {
    view,
    /** Places where the parser could not go on, for the files it checks: [{ line, column }]. */
    problems() { return CHECKED.has(shownExtension) ? syntaxProblems(view.state).map(p => ({ line: p.line, column: p.column })) : []; },
    get selected() { const range = view.state.selection.main; return view.state.sliceDoc(range.from, range.to); },
    /** Replaces from..to with text as one undoable edit and selects the new text. */
    change(from, to, text) {
      view.dispatch({ changes: { from, to, insert: text }, selection: { anchor: from, head: from + text.length }, scrollIntoView: true });
      view.focus();
    },
    /** The offset where a line begins (lines count from 1; beyond the end, the last line). */
    lineStart(number) {
      const n = Math.max(1, Math.min(view.state.doc.lines, Math.round(number) || 1));
      return view.state.doc.line(n).from;
    },
    lineOf(offset) { return view.state.doc.lineAt(Math.max(0, Math.min(view.state.doc.length, offset))).number; },
    get value() { return view.state.doc.toString(); },
    get length() { return view.state.doc.length; },
    get selectionStart() { return view.state.selection.main.from; },
    get selectionEnd() { return view.state.selection.main.to; },
    get disabled() { return locked; },
    set disabled(on) {
      on = !!on;
      if (on === locked) return;
      locked = on;
      view.dispatch({ effects: editable.reconfigure([EditorState.readOnly.of(on), EditorView.editable.of(!on)]) });
    },
    /** Shows another document, keeping each one's own undo history, selection and scroll. */
    open(next, text, extension) {
      shownExtension = extension || '';
      if (key !== null) states.set(key, { state: view.state, top: view.scrollDOM.scrollTop, left: view.scrollDOM.scrollLeft });
      key = next;
      const saved = next === null ? null : states.get(next);
      if (saved) {
        view.setState(saved.state);
        view.dispatch({ effects: editable.reconfigure([EditorState.readOnly.of(locked), EditorView.editable.of(!locked)]) });
        replace(text);
        view.scrollDOM.scrollTop = saved.top;
        view.scrollDOM.scrollLeft = saved.left;
      } else {
        view.setState(EditorState.create({ doc: text, extensions: extensions(extension) }));
        view.scrollDOM.scrollTop = 0;
        view.scrollDOM.scrollLeft = 0;
      }
    },
    replace,
    forget(old) { states.delete(old); },
    select(from, to) {
      view.dispatch({ selection: { anchor: from, head: to }, effects: EditorView.scrollIntoView(from, { y: 'center' }) });
    },
    position() {
      const head = view.state.selection.main.head;
      const line = view.state.doc.lineAt(head);
      return { line: line.number, column: head - line.from + 1, lines: view.state.doc.lines };
    },
    focus() { view.focus(); },
    contains(node) { return view.dom.contains(node); },
    destroy() { view.destroy(); }
  };
}

window.AxikoCodeMirror = { create };

// Terminals of the phone's Linux. Each tab is a shell kept on the phone (core/Terminal.kt): it
// goes on when the page is closed, and every browser sees the same ones. The visible tab reads
// its output by waiting on the phone (linux.term.read); the others catch up when shown.
import { Terminal } from './vendor/xterm.mjs';
import { FitAddon } from './vendor/addon-fit.mjs';

const h = ui.h;
const $ = id => document.getElementById(id);
const FONT_SIZES = [12, 13, 14, 15, 16, 18, 20];
const SETTINGS = 'axiko.terminal';
const settings = Object.assign({ font: 14, blink: true }, (() => {
  try { return JSON.parse(localStorage.getItem(SETTINGS)) || {}; } catch (error) { return {}; }
})());
const tabs = new Map();
let current = null;
let linux = null;

function saveSettings() {
  try { localStorage.setItem(SETTINGS, JSON.stringify(settings)); } catch (error) { /* this browser keeps nothing */ }
}
function message(error) {
  return (error && error.message ? error.message : String(error)).replace(/^(?:[a-z_][\w$]*\.)+[A-Z][\w$]*: /, '');
}
function css(name, fallback) {
  return getComputedStyle(document.documentElement).getPropertyValue(name).trim() || fallback;
}
function theme() {
  const background = css('--surface', '#16161a');
  document.documentElement.style.setProperty('--term-bg', background);
  return {
    background,
    foreground: css('--ink', '#e8e8ec'),
    cursor: css('--accent', '#8b7cf6'),
    cursorAccent: background,
    selectionBackground: css('--accent-soft', 'rgba(139, 124, 246, .3)')
  };
}
function bytesOf(base64) {
  const text = atob(base64);
  const out = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i++) out[i] = text.charCodeAt(i);
  return out;
}

// ---- what is on screen instead of a terminal --------------------------------------------------

function showState(...content) {
  const node = $('state');
  node.hidden = !content.length;
  node.replaceChildren(...content);
}
function installView(progress) {
  const bar = h('div', { class: 'progress' }, h('span', { style: 'width: 0%' }));
  const note = h('p', {}, progress ? 'Устанавливаю Linux…' : 'Linux на телефоне ещё не установлен');
  const button = h('button', { class: 'btn primary', hidden: !!progress, onclick: async () => {
    button.hidden = true;
    note.textContent = ui.t('Устанавливаю Linux…');
    try {
      await axiko.native('linux.install');
      await start();
    } catch (error) {
      note.textContent = message(error);
      button.hidden = false;
    }
  } }, 'Установить Linux');
  installView.bar = bar;
  installView.note = note;
  showState(note, bar, button);
}
axiko.on('linux.install', event => {
  if (!event || !installView.bar) return;
  if (event.stage === 'download' && event.total > 0) {
    installView.bar.firstChild.style.width = Math.round(event.done / event.total * 100) + '%';
  } else if (event.stage === 'unpack') {
    installView.note.textContent = ui.t('Распаковываю…');
    installView.bar.firstChild.style.width = '100%';
  }
});

// ---- tabs -------------------------------------------------------------------------------------

function makeTab(session) {
  const box = h('div', { class: 'term-one', hidden: true });
  $('view').append(box);
  const term = new Terminal({
    fontFamily: "ui-monospace, 'Cascadia Mono', Consolas, 'DejaVu Sans Mono', 'Liberation Mono', monospace",
    fontSize: settings.font,
    cursorBlink: settings.blink,
    scrollback: 5000,
    allowProposedApi: false,
    theme: theme()
  });
  const fit = new FitAddon();
  term.loadAddon(fit);
  term.open(box);
  const tab = { id: session.id, number: session.number, term, fit, box, offset: 0, reading: false, ended: session.exit !== undefined,
    pending: '', sending: false, resizeTimer: null };
  tab.button = h('button', { class: 'term-tab', role: 'tab', 'aria-selected': 'false', onclick: () => select(tab.id) },
    h('span', {}, ui.t('Терминал {}', session.number)),
    h('span', { class: 'tab-close', role: 'button', 'aria-label': ui.t('Закрыть терминал {}', session.number),
      onclick: event => { event.stopPropagation(); closeTab(tab); } }, ui.icon('close')));
  $('tabs').append(tab.button);
  term.onData(data => send(tab, data));
  term.onResize(size => {
    clearTimeout(tab.resizeTimer);
    tab.resizeTimer = setTimeout(() => {
      axiko.native('linux.term.resize', tab.id, size.cols, size.rows).catch(() => {});
    }, 120);
  });
  // Ctrl+Shift+C and Ctrl+Shift+V copy and paste; plain Ctrl+C stays the terminal's interrupt.
  term.attachCustomKeyEventHandler(event => {
    if (event.type !== 'keydown' || !event.ctrlKey || !event.shiftKey) return true;
    const key = event.key.toLowerCase();
    if (key === 'c' && term.hasSelection()) {
      navigator.clipboard?.writeText(term.getSelection()).catch(() => {});
      event.preventDefault();
      return false;
    }
    if (key === 'v') {
      navigator.clipboard?.readText().then(text => { if (text) term.paste(text); }).catch(() => ui.toast(ui.t('Браузер не дал прочитать буфер обмена')));
      event.preventDefault();
      return false;
    }
    return true;
  });
  tabs.set(tab.id, tab);
  markEnded(tab, session.exit);
  return tab;
}

// The line about the end is written after the last output, by the reading loop (`say`).
function markEnded(tab, exit, say) {
  if (exit === undefined || exit === null) return;
  if (say && !tab.endShown) {
    tab.endShown = true;
    tab.term.write('\r\n\x1b[2m' + ui.t('[Программа завершилась с кодом {}]', exit) + '\x1b[0m\r\n');
  }
  tab.ended = true;
  tab.button.classList.add('ended');
}

function select(id) {
  const tab = tabs.get(id);
  if (!tab) return;
  current = tab;
  tabs.forEach(other => {
    other.box.hidden = other !== tab;
    other.button.setAttribute('aria-selected', String(other === tab));
  });
  tab.button.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  requestAnimationFrame(() => {
    try { tab.fit.fit(); } catch (error) { /* not laid out yet */ }
    axiko.native('linux.term.resize', tab.id, tab.term.cols, tab.term.rows).catch(() => {});
    tab.term.focus();
  });
  read(tab);
}

function forget(tab) {
  tabs.delete(tab.id);
  tab.term.dispose();
  tab.box.remove();
  tab.button.remove();
  if (current === tab) {
    current = null;
    const next = [...tabs.values()].pop();
    if (next) select(next.id); else openTab();
  }
}

async function closeTab(tab) {
  if (!tab.ended && !(await ui.confirm(ui.t('Закрыть терминал {}? Программы в нём будут остановлены.', tab.number), ui.t('Закрыть'), true))) return;
  try { await axiko.native('linux.term.close', tab.id); } catch (error) { /* already gone */ }
  forget(tab);
}

async function openTab() {
  if (linux && (!linux.installed || !linux.supported)) return;
  $('add').disabled = true;
  try {
    const probe = current || null;
    const cols = probe ? probe.term.cols : 100;
    const rows = probe ? probe.term.rows : 30;
    const session = await axiko.native('linux.term.open', cols, rows);
    const tab = tabs.get(session.id) || makeTab(session);
    select(tab.id);
  } catch (error) {
    ui.toast(message(error));
  }
  $('add').disabled = false;
}

// ---- talking to the phone ---------------------------------------------------------------------

async function send(tab, data) {
  if (tab.ended) return;
  tab.pending += data;
  if (tab.sending) return;
  tab.sending = true;
  while (tab.pending) {
    const chunk = tab.pending;
    tab.pending = '';
    try {
      await axiko.native('linux.term.write', tab.id, chunk);
    } catch (error) {
      ui.toast(message(error));
      tab.pending = '';
    }
  }
  tab.sending = false;
}

async function read(tab) {
  if (tab.reading) return;
  tab.reading = true;
  while (current === tab && tabs.has(tab.id) && !document.hidden) {
    let answer;
    try {
      answer = await axiko.native('linux.term.read', tab.id, tab.offset, tab.offset ? 20000 : 0);
    } catch (error) {
      // A terminal closed elsewhere is no longer listed: its tab goes too.
      const list = await axiko.native('linux.term.list').catch(() => null);
      if (Array.isArray(list) && !list.some(item => item.id === tab.id)) { tab.reading = false; forget(tab); return; }
      await new Promise(resolve => setTimeout(resolve, 2000));
      continue;
    }
    if (answer.data) tab.term.write(bytesOf(answer.data));
    tab.offset = answer.to;
    if (answer.exit !== undefined) {
      markEnded(tab, answer.exit, true);
      break;
    }
  }
  tab.reading = false;
}

function sync(list) {
  if (!Array.isArray(list)) return;
  const ids = new Set(list.map(item => item.id));
  list.forEach(session => {
    const tab = tabs.get(session.id);
    if (!tab) makeTab(session);
    else if (session.exit !== undefined && !tab.reading) markEnded(tab, session.exit);
  });
  [...tabs.values()].filter(tab => !ids.has(tab.id)).forEach(tab => {
    if (current === tab) forget(tab);
    else {
      tabs.delete(tab.id);
      tab.term.dispose();
      tab.box.remove();
      tab.button.remove();
    }
  });
}

async function start() {
  try {
    linux = await axiko.native('linux.status');
  } catch (error) {
    showState(h('p', {}, message(error)));
    return;
  }
  if (!linux.supported) { showState(h('p', {}, 'Linux не работает на этом телефоне')); return; }
  if (!linux.installed) { installView(linux.installing); return; }
  showState();
  $('add').hidden = false;
  sync(await axiko.native('linux.term.list'));
  if (!tabs.size) await openTab();
  else select([...tabs.values()].pop().id);
}

// ---- settings ---------------------------------------------------------------------------------

function openOptions() {
  const size = h('select', { class: 'input', 'aria-label': 'Размер шрифта' },
    FONT_SIZES.map(value => h('option', { value: String(value) }, ui.t('{} пт', value))));
  size.value = String(settings.font);
  size.addEventListener('change', () => {
    settings.font = Number(size.value);
    saveSettings();
    tabs.forEach(tab => { tab.term.options.fontSize = settings.font; });
    if (current) current.fit.fit();
  });
  const blink = h('input', { type: 'checkbox', class: 'switch', checked: settings.blink, onchange: () => {
    settings.blink = blink.checked;
    saveSettings();
    tabs.forEach(tab => { tab.term.options.cursorBlink = settings.blink; });
  } });
  ui.sheet(h('div', { class: 'term-options' },
    h('h2', {}, 'Настройки терминала'),
    h('div', { class: 'list' },
      h('label', {}, h('span', { class: 'grow' }, 'Размер шрифта'), size),
      h('label', {}, h('span', { class: 'grow' }, 'Мигающий курсор'), blink)),
    h('p', { class: 'muted' }, 'Копировать — Ctrl+Shift+C, вставить — Ctrl+Shift+V')));
}

$('add').addEventListener('click', openTab);
$('options').addEventListener('click', openOptions);
new ResizeObserver(() => {
  if (!current) return;
  try { current.fit.fit(); } catch (error) { /* hidden */ }
}).observe($('view'));
axiko.on('linux.terminals', list => sync(typeof list === 'string' ? JSON.parse(list) : list));
document.addEventListener('visibilitychange', () => { if (!document.hidden && current) read(current); });
axiko.on('theme', () => tabs.forEach(tab => { tab.term.options.theme = theme(); }));
ui.icons(document);
start();

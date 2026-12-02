// The Linux desktop of the phone (core/Desktop.kt): XFCE on a virtual screen, drawn here by
// noVNC over the hub's WebSocket. The desktop keeps running when the page is closed; the power
// button turns it off.
import RFB from './novnc/core/rfb.js';

const h = ui.h;
const $ = id => document.getElementById(id);
const SETTINGS = 'axiko.desktop';
const QUALITY = [[3, 'Экономное'], [6, 'Обычное'], [9, 'Наилучшее']];
const settings = Object.assign({ fit: 'resize', quality: 6 }, (() => {
  try { return JSON.parse(localStorage.getItem(SETTINGS)) || {}; } catch (error) { return {}; }
})());
let rfb = null;
let status = null;
let log = null;

function saveSettings() {
  try { localStorage.setItem(SETTINGS, JSON.stringify(settings)); } catch (error) { /* this browser keeps nothing */ }
}
function message(error) {
  return (error && error.message ? error.message : String(error)).replace(/^(?:[a-z_][\w$]*\.)+[A-Z][\w$]*: /, '');
}
function showState(...content) {
  $('state').hidden = !content.length;
  $('state').replaceChildren(...content);
}
function controls(on) {
  ['paste', 'full', 'power'].forEach(id => { $(id).hidden = !on; });
  $('paste').hidden = !on || !(navigator.clipboard && navigator.clipboard.readText);
}
function label(text) {
  $('label').textContent = text ? ui.t(text) : '';
}

// ---- what is shown before the picture ---------------------------------------------------------

function action(text, run) {
  const button = h('button', { class: 'btn primary', onclick: async () => {
    button.disabled = true;
    try { await run(); } catch (error) { showState(h('p', {}, message(error)), log && log.textContent ? log : null, retry()); return; }
    button.disabled = false;
  } }, text);
  return button;
}
function retry() {
  return h('button', { class: 'btn', onclick: refresh }, 'Повторить');
}

async function refresh() {
  disconnect();
  controls(false);
  try {
    status = await axiko.native('linux.desktop.status');
  } catch (error) {
    showState(h('p', {}, message(error)), retry());
    return;
  }
  if (axiko.platform !== 'web') { showState(h('p', {}, 'Рабочий стол открывается в хабе на компьютере')); return; }
  if (!status.supported) { showState(h('p', {}, 'Linux не работает на этом телефоне')); return; }
  if (!status.linux) {
    label('');
    showState(h('p', {}, 'Сначала нужен Linux на телефоне'),
      action('Установить Linux', async () => {
        showState(h('p', {}, 'Устанавливаю Linux…'));
        await axiko.native('linux.install');
        await refresh();
      }));
    return;
  }
  if (!status.installed) {
    label('');
    log = h('pre', {});
    if (status.installing) { showState(h('p', {}, 'Устанавливаю рабочий стол XFCE…'), log); return; }
    showState(h('p', {}, 'Рабочий стол XFCE ещё не установлен'),
      action('Установить', async () => {
        showState(h('p', {}, 'Устанавливаю рабочий стол XFCE…'), log);
        // Returns at once; the end comes as the "installed" or "error" event.
        await axiko.native('linux.desktop.install');
      }));
    return;
  }
  if (!status.running && !status.starting) {
    label('Выключен');
    showState(h('p', {}, 'Рабочий стол выключен'), action('Включить', start));
    return;
  }
  connect();
}

async function start() {
  label('Включается…');
  showState(h('p', {}, 'Включаю рабочий стол…'));
  const stage = $('stage');
  status = await axiko.native('linux.desktop.start', Math.round(stage.clientWidth), Math.round(stage.clientHeight));
  connect();
}

// ---- the picture ------------------------------------------------------------------------------

function connect() {
  disconnect();
  label('Подключаюсь…');
  showState(h('p', {}, 'Подключаюсь к рабочему столу…'));
  const url = (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/__axiko/desktop';
  const made = new RFB($('screen'), url, { wsProtocols: ['binary'] });
  rfb = made;
  apply(made);
  made.focusOnClick = true;
  made.addEventListener('connect', () => {
    if (rfb !== made) return;
    label('');
    showState();
    controls(true);
    made.focus();
  });
  made.addEventListener('disconnect', event => {
    if (rfb !== made) return;
    rfb = null;
    controls(false);
    label('');
    if (event.detail && event.detail.clean) { refresh(); return; }
    showState(h('p', {}, 'Связь с рабочим столом прервалась'), h('button', { class: 'btn primary', onclick: refresh }, 'Подключиться снова'));
  });
  made.addEventListener('clipboard', event => {
    const text = event.detail && event.detail.text;
    if (text && navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(text).catch(() => {});
  });
}
function apply(target) {
  if (!target) return;
  target.resizeSession = settings.fit === 'resize';
  target.scaleViewport = settings.fit !== 'resize';
  target.qualityLevel = settings.quality;
  target.compressionLevel = 2;
}
function disconnect() {
  const old = rfb;
  rfb = null;
  if (old) try { old.disconnect(); } catch (error) { /* already gone */ }
}

// ---- the bar ----------------------------------------------------------------------------------

$('paste').addEventListener('click', async () => {
  if (!rfb) return;
  try {
    const text = await navigator.clipboard.readText();
    if (text) rfb.clipboardPasteFrom(text);
    rfb.focus();
  } catch (error) {
    ui.toast(ui.t('Браузер не дал прочитать буфер обмена'));
  }
});
$('full').addEventListener('click', () => {
  if (document.fullscreenElement) document.exitFullscreen();
  else $('stage').requestFullscreen().catch(() => {});
});
$('power').addEventListener('click', async () => {
  if (!(await ui.confirm(ui.t('Выключить рабочий стол? Программы в нём закроются.'), ui.t('Выключить'), true))) return;
  disconnect();
  try { await axiko.native('linux.desktop.stop'); } catch (error) { ui.toast(message(error)); }
  refresh();
});
$('options').addEventListener('click', () => {
  const fit = h('select', { class: 'input', 'aria-label': 'Размер рабочего стола' },
    h('option', { value: 'resize' }, 'Под размер окна'),
    h('option', { value: 'scale' }, 'Уменьшать картинку'));
  fit.value = settings.fit;
  fit.addEventListener('change', () => { settings.fit = fit.value; saveSettings(); apply(rfb); });
  const quality = h('select', { class: 'input', 'aria-label': 'Качество картинки' },
    QUALITY.map(pair => h('option', { value: String(pair[0]) }, pair[1])));
  quality.value = String(QUALITY.some(pair => pair[0] === settings.quality) ? settings.quality : 6);
  quality.addEventListener('change', () => { settings.quality = Number(quality.value); saveSettings(); apply(rfb); });
  ui.sheet(h('div', { class: 'desk-options' },
    h('h2', {}, 'Настройки рабочего стола'),
    h('div', { class: 'list' },
      h('label', {}, h('span', { class: 'grow' }, 'Размер рабочего стола'), fit),
      h('label', {}, h('span', { class: 'grow' }, 'Качество картинки'), quality))));
});

axiko.on('linux.desktop', event => {
  if (!event) return;
  if (event.stage === 'install' && event.line && log) {
    log.textContent = (log.textContent + event.line + '\n').split('\n').slice(-14).join('\n');
    log.scrollTop = log.scrollHeight;
  }
  if (event.stage === 'installed') refresh();
  if (event.stage === 'error') {
    if (log) log.textContent = event.message || '';
    showState(...[h('p', {}, 'Рабочий стол не установился'), log, retry()].filter(Boolean));
  }
});
ui.icons(document);
refresh();

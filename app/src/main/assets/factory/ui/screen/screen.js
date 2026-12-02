// The phone's screen in a browser of the hub. The picture is a stream of frames the shell serves at
// /__axiko/screen for as long as an <img> reads it; what there is to show and who may act comes from
// native('screen.cast.status') and the `screen.cast` events. Touches are traced here and played back
// on the phone when they end; what is typed lands in an unseen field here and goes on to the field
// that is in focus there.
(function () {
  'use strict';
  const h = ui.h;
  const $ = id => document.getElementById(id);
  const lang = () => window.__lang || 'ru';
  const web = !!(window.axiko && axiko.platform === 'web');

  // In the hub's side panel the hub draws the title and the close button itself.
  const panel = new URLSearchParams(location.search).has('panel');
  const docked = web && !panel && window.parent !== window;
  document.documentElement.classList.toggle('cast-in-panel', panel);

  const STREAM = '/__axiko/screen';
  const BLANK = 'data:image/gif;base64,R0lGODlhAQABAAAAACH5BAEKAAEALAAAAAABAAEAAAICTAEAOw==';
  const KEYS = { Enter: 'enter', Backspace: 'backspace', Delete: 'delete', ArrowLeft: 'left', ArrowRight: 'right', Home: 'start', End: 'end' };
  const SIZES = [[480, '480 точек'], [720, '720 точек'], [1080, '1080 точек'], [0, 'Как на телефоне']];
  const QUALITIES = [[50, 'Низкое'], [70, 'Среднее'], [85, 'Высокое']];
  const RATES = [5, 10, 15, 30];
  const HOLDS = [[1, '1 минута'], [5, '5 минут'], [30, '30 минут']];
  const CONTROL_KEY = 'axiko.screen.control';

  const stage = $('stage');
  const sink = $('sink');
  let status = null;
  let seen = true;
  let picture = null;
  let pictureAt = 0;
  let drawn = false;
  let stateKey = '';
  let toured = false;
  let complainedAt = 0;
  let wanted = true;
  try { wanted = localStorage.getItem(CONTROL_KEY) !== 'off'; } catch (error) { wanted = true; }

  function words(error) {
    // The shell names the Java class before its words: "java.lang.IllegalStateException: …".
    return (error && error.message ? error.message : String(error)).replace(/^(?:[a-z_][\w$]*\.)+[A-Z][\w$]*: /, '');
  }
  function report(error) {
    ui.toast(words(error));
  }
  function looking() {
    return seen && !document.hidden;
  }
  /** Whether what is done over the picture goes to the phone. */
  function acting() {
    return !!(status && status.control && status.source && wanted && picture);
  }

  // ---- what was done here, done there, one thing after another -----------------------------

  let chain = Promise.resolve();
  function act(run, quiet) {
    chain = chain.then(run).then(done => {
      if (done === false && !quiet) ui.toast('Телефон не выполнил это действие');
    }, error => {
      // A key held down would say the same thing many times a second.
      if (Date.now() - complainedAt < 3000) return;
      complainedAt = Date.now();
      report(error);
    });
    return chain;
  }
  let typed = '';
  let typedTimer = null;
  function flush() {
    clearTimeout(typedTimer);
    if (!typed) return;
    const text = typed;
    typed = '';
    act(() => axiko.native('screen.input', text));
  }

  // ---- the picture -------------------------------------------------------------------------

  function connect() {
    if (picture) return;
    drawn = false;
    const node = h('img', { class: 'cast-picture', alt: '', draggable: 'false' });
    node.addEventListener('load', () => {
      if (node !== picture) return;
      drawn = true;
      render();
    });
    node.addEventListener('error', () => {
      if (node !== picture) return;
      drop();
      setTimeout(refresh, 1500);
    });
    picture = node;
    pictureAt = Date.now();
    node.src = STREAM + '?t=' + Date.now();
    $('view').replaceChildren(node);
  }
  function drop() {
    if (!picture) return;
    const node = picture;
    picture = null;
    drawn = false;
    // An <img> goes on reading its stream until it is given something else to show.
    node.src = BLANK;
    node.remove();
  }
  function sync() {
    if (web && status && status.source && looking()) connect(); else drop();
    render();
  }

  // ---- what is said over the picture -------------------------------------------------------

  function button(text, run, kind) {
    return h('button', { class: 'btn ' + (kind || ''), onclick: run }, text);
  }
  async function call(method) {
    try { apply(await axiko.native(method)); } catch (error) { report(error); }
  }
  function state() {
    if (!web) return { key: 'phone', nodes: [h('p', {}, 'Раздел открывается в браузере на компьютере')] };
    if (!status) return { key: 'wait', nodes: [h('p', {}, 'Открываю экран…')] };
    if (status.shut) {
      return { key: 'shut', nodes: [h('div', { class: 'cast-title' }, 'Показ остановлен на телефоне'),
        h('div', { class: 'actions' }, button('Показать экран', () => call('screen.cast.open'), 'primary'))] };
    }
    if (!status.source) {
      if (status.projection === 'asking') {
        return { key: 'asking', nodes: [h('div', { class: 'cast-title' }, 'Ответьте на телефоне'),
          h('div', { class: 'actions' }, button('Отмена', () => call('screen.cast.stop')))] };
      }
      return { key: 'none', nodes: [h('div', { class: 'cast-title' }, 'Экран телефона'),
        h('div', { class: 'actions' }, button('Показать экран', () => call('screen.cast.ask'), 'primary'))] };
    }
    if (status.screen && !status.screen.on) {
      return { key: 'off', over: true, nodes: [h('div', { class: 'cast-title' }, 'Экран выключен'),
        h('div', { class: 'actions' }, button('Разбудить', wake, 'primary'))] };
    }
    if (!drawn) return { key: 'wait', nodes: [h('p', {}, 'Открываю экран…')] };
    return null;
  }
  async function wake() {
    try {
      const on = await axiko.native('screen.wake');
      if (!on) ui.toast('Телефон не выполнил это действие');
    } catch (error) { report(error); }
    refresh();
  }

  function render() {
    const shown = state();
    const key = shown ? shown.key : '';
    if (key !== stateKey) {
      stateKey = key;
      $('state').hidden = !shown;
      $('state').className = 'cast-state' + (shown && shown.over ? ' over' : '');
      $('state').replaceChildren(...(shown ? shown.nodes : []));
    }
    const live = !!(web && status && status.source);
    const asking = !!status && status.projection === 'asking';
    const smooth = !!status && status.projection === 'on';
    $('smooth').hidden = !(web && status && !status.shut && (status.source || asking));
    $('smooth').setAttribute('aria-pressed', String(smooth));
    $('smooth-label').textContent = ui.t(asking ? 'Ответьте на телефоне' : 'Плавная картинка');
    // On a narrow screen the button is its icon alone, and still says what it is.
    $('smooth').title = $('smooth-label').textContent;
    $('smooth').setAttribute('aria-label', $('smooth-label').textContent);
    const frame = status && status.frame;
    $('rate').textContent = live && frame && picture
      ? ui.t('{} × {} · кадров в секунду: {}', frame.width, frame.height, Number(status.fps || 0).toLocaleString(lang(), { maximumFractionDigits: 1 }))
      : '';
    $('full').hidden = !live;
    $('options').hidden = !web;
    $('dock').hidden = !docked;
    $('bar').hidden = !live;
    $('bar').classList.toggle('view-only', !(status && status.control));
    $('allow').hidden = !!(status && status.control);
    $('control').checked = wanted;
    $('power-label').textContent = ui.t(status && status.screen && !status.screen.on ? 'Разбудить' : 'Заблокировать');
    stage.classList.toggle('controlled', acting());
    if (live && drawn && !toured) {
      toured = true;
      ui.tour.offer('screen', [
        { target: '#stage', title: 'Экран телефона', text: 'Нажатия и жесты мышью уходят на телефон, клавиатура печатает в поле, которое там в фокусе. Правая кнопка мыши — «Назад».' },
        { target: '#smooth', title: 'Плавная картинка', text: 'Телефон спросит разрешение. До ответа картинка обновляется несколько раз в секунду.' },
        { target: '#keys', title: 'Кнопки телефона', text: '«Назад», «Домой», недавние приложения, шторка и блокировка.' }
      ]);
    }
  }

  function apply(next) {
    if (!next || !next.screen) return;
    const watched = status && status.source && picture;
    status = next;
    // The phone says nobody reads the stream, yet this page shows it: the stream is gone, another is opened.
    if (watched && next.source && next.viewers === 0 && Date.now() - pictureAt > 4000) drop();
    sync();
  }
  async function refresh() {
    if (!web) { render(); return; }
    if (!looking()) { sync(); return; }
    try { apply(await axiko.native('screen.cast.status')); } catch (error) { console.warn('Axiko screen: ' + words(error)); }
  }

  // ---- touches -----------------------------------------------------------------------------

  function place(event) {
    const box = picture.getBoundingClientRect();
    const x = Math.min(1, Math.max(0, (event.clientX - box.left) / box.width));
    const y = Math.min(1, Math.max(0, (event.clientY - box.top) / box.height));
    return [Math.round(x * (status.screen.width - 1)), Math.round(y * (status.screen.height - 1))];
  }
  function mark(event) {
    const box = stage.getBoundingClientRect();
    $('touch').style.left = (event.clientX - box.left) + 'px';
    $('touch').style.top = (event.clientY - box.top) + 'px';
    $('touch').hidden = false;
  }
  let trace = null;
  let startedAt = 0;
  stage.addEventListener('pointerdown', event => {
    if (event.target !== picture || !acting() || event.button !== 0) return;
    event.preventDefault();
    // A finger on a touch screen would call up its keyboard with every tap: the text line below is for it.
    if (event.pointerType === 'mouse') sink.focus({ preventScroll: true });
    flush();
    picture.setPointerCapture(event.pointerId);
    startedAt = performance.now();
    trace = [place(event).concat(0)];
    mark(event);
  });
  stage.addEventListener('pointermove', event => {
    if (!trace || !picture) return;
    const at = place(event).concat(Math.round(performance.now() - startedAt));
    const last = trace[trace.length - 1];
    if (at[2] - last[2] < 8 && Math.abs(at[0] - last[0]) + Math.abs(at[1] - last[1]) < 12) return;
    trace.push(at);
    mark(event);
  });
  function lift(event, cancelled) {
    if (!trace) return;
    const done = trace;
    trace = null;
    $('touch').hidden = true;
    if (cancelled || !picture) return;
    done.push(place(event).concat(Math.round(performance.now() - startedAt)));
    act(() => axiko.native('screen.stroke', done));
  }
  stage.addEventListener('pointerup', event => lift(event, false));
  stage.addEventListener('pointercancel', event => lift(event, true));
  stage.addEventListener('contextmenu', event => {
    if (event.target !== picture) return;
    event.preventDefault();
    if (acting()) act(() => axiko.native('screen.global', 'back'));
  });

  // The wheel scrolls what is under the pointer: a short drag that stops before it lets go.
  let wheel = null;
  let wheelTimer = null;
  stage.addEventListener('wheel', event => {
    if (event.target !== picture || !acting()) return;
    event.preventDefault();
    const box = picture.getBoundingClientRect();
    const scale = event.deltaMode === 1 ? 32 : 1;
    if (!wheel) wheel = { from: place(event), x: 0, y: 0 };
    wheel.x += (event.shiftKey ? event.deltaY : event.deltaX) * scale / box.width * status.screen.width;
    wheel.y += (event.shiftKey ? 0 : event.deltaY) * scale / box.height * status.screen.height;
    clearTimeout(wheelTimer);
    wheelTimer = setTimeout(() => {
      const turn = wheel;
      wheel = null;
      const limit = (value, most) => Math.round(Math.min(most - 1, Math.max(0, value)));
      const far = Math.min(status.screen.width, status.screen.height) * 0.8;
      const toX = limit(turn.from[0] - Math.max(-far, Math.min(far, turn.x)), status.screen.width);
      const toY = limit(turn.from[1] - Math.max(-far, Math.min(far, turn.y)), status.screen.height);
      act(() => axiko.native('screen.stroke', [turn.from.concat(0), [toX, toY, 180], [toX, toY, 300]]), true);
    }, 70);
  }, { passive: false });

  // ---- keys --------------------------------------------------------------------------------

  // Letters, a pasted text and what an input method composed all arrive as the unseen field's text.
  function take() {
    const text = sink.value;
    sink.value = '';
    if (!text || !acting()) return;
    typed += text;
    clearTimeout(typedTimer);
    typedTimer = setTimeout(flush, 80);
  }
  sink.addEventListener('input', event => { if (!event.isComposing) take(); });
  sink.addEventListener('compositionend', take);
  sink.addEventListener('keydown', event => {
    if (!acting() || event.isComposing || event.ctrlKey || event.metaKey || event.altKey) return;
    if (event.key === 'Escape') {
      if (document.fullscreenElement) return;
      event.preventDefault();
      act(() => axiko.native('screen.global', 'back'));
      return;
    }
    if (!KEYS[event.key]) return;
    event.preventDefault();
    take();
    flush();
    act(() => axiko.native('screen.key', KEYS[event.key]));
  });

  $('keys').addEventListener('click', event => {
    const key = event.target.closest('[data-global]');
    if (key) act(() => axiko.native('screen.global', key.dataset.global));
  });
  $('power').addEventListener('click', () => {
    if (status && status.screen && !status.screen.on) wake();
    else act(() => axiko.native('screen.global', 'lock')).then(refresh);
  });
  $('type').addEventListener('submit', event => {
    event.preventDefault();
    const text = $('text').value;
    if (!text) { $('text').focus(); return; }
    $('text').value = '';
    act(() => axiko.native('screen.input', text));
  });
  $('control').addEventListener('change', () => {
    wanted = $('control').checked;
    try { localStorage.setItem(CONTROL_KEY, wanted ? 'on' : 'off'); } catch (error) { /* A browser that keeps nothing asks again next time. */ }
    render();
  });
  $('allow').addEventListener('click', async () => {
    try {
      await axiko.native('sense.open', 'screen');
      ui.toast('Настройка открыта на телефоне');
    } catch (error) { report(error); }
  });

  // ---- the bar above -----------------------------------------------------------------------

  $('smooth').addEventListener('click', () => {
    call(status && status.projection !== 'off' ? 'screen.cast.stop' : 'screen.cast.ask');
  });
  $('dock').addEventListener('click', () => {
    axiko.native('ui.dock', true).catch(report);
  });
  $('full').addEventListener('click', () => {
    const done = document.fullscreenElement ? document.exitFullscreen() : document.documentElement.requestFullscreen();
    if (done && done.catch) done.catch(report);
  });

  function choice(title, pairs, value, change) {
    const select = h('select', { class: 'input', 'aria-label': title }, pairs.map(pair => h('option', { value: String(pair[0]) }, pair[1])));
    select.value = String(value);
    select.addEventListener('change', () => change(Number(select.value)));
    return h('label', { class: 'field' }, h('span', {}, title), select);
  }
  function openOptions() {
    if (!status) return;
    const now = status.settings || {};
    const set = async values => {
      try { apply(await axiko.native('screen.cast.setup', values)); } catch (error) { report(error); }
    };
    const nearest = QUALITIES.reduce((best, pair) => Math.abs(pair[0] - now.quality) < Math.abs(best - now.quality) ? pair[0] : best, 70);
    ui.sheet(h('div', { class: 'cast-options' },
      h('h2', {}, 'Настройки показа'),
      choice('Размер кадра', SIZES, now.size, size => set({ size: size })),
      choice('Качество', QUALITIES, nearest, quality => set({ quality: quality })),
      choice('Кадров в секунду', RATES.map(rate => [rate, ui.raw(String(rate))]), now.fps, fps => set({ fps: fps })),
      choice('Держать разрешение без зрителя', HOLDS, now.hold, hold => set({ hold: hold })),
      h('div', { class: 'list' }, h('label', {}, h('span', { class: 'grow' }, 'Не гасить экран телефона'),
        h('input', { type: 'checkbox', class: 'switch', checked: !!now.awake, onchange: event => set({ awake: event.target.checked }) })))));
  }
  $('options').addEventListener('click', openOptions);

  // ---- looking ------------------------------------------------------------------------------

  axiko.on('screen.cast', apply);
  axiko.on('app.visible', event => {
    seen = !event || event.on !== false;
    refresh();
  });
  document.addEventListener('visibilitychange', refresh);
  window.addEventListener('pagehide', drop);
  setInterval(() => { if (looking()) refresh(); }, 5000);

  render();
  refresh();
})();

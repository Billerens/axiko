// The phone as seen from a computer. The state comes from native('phone.watch'), asked every few
// seconds while this page is in sight; between the asks the shell sends the events `phone`,
// `phone.sensors` and `notices`. A page nobody looks at asks nothing, and the phone stops
// listening to its sensors by itself.
(function () {
  'use strict';
  const h = ui.h;
  const $ = id => document.getElementById(id);
  const lang = () => window.__lang || 'ru';

  const CARDS = [
    { id: 'battery', title: 'Батарея', icon: 'battery' },
    { id: 'network', title: 'Сеть', icon: 'wifi' },
    { id: 'sound', title: 'Звук', icon: 'speaker' },
    { id: 'storage', title: 'Память', icon: 'disk' },
    { id: 'actions', title: 'Действия', icon: 'bolt' },
    { id: 'exchange', title: 'Обмен с телефоном', icon: 'swap' },
    { id: 'sensors', title: 'Датчики', icon: 'gauge' },
    { id: 'device', title: 'Устройство', icon: 'phone' }
  ];
  // What plays, calls, texts, files and the camera live in extras.js.
  const EXTRAS = window.PhoneExtras;
  if (EXTRAS) CARDS.push(...EXTRAS.cards);
  const SENSORS = {
    light: { title: 'Освещённость', unit: '{} лк', digits: 0 },
    pressure: { title: 'Давление', unit: '{} гПа', digits: 1 },
    proximity: { title: 'Приближение', unit: '{} см', digits: 1 },
    temperature: { title: 'Температура воздуха', unit: '{} °C', digits: 1 },
    humidity: { title: 'Влажность', unit: '{}%', digits: 0 },
    hinge: { title: 'Угол раскрытия', unit: '{}°', digits: 0 },
    steps: { title: 'Шаги с включения телефона', unit: '{}', digits: 0 },
    compass: { title: 'Направление', unit: '{}°, {}', digits: 0 },
    accelerometer: { title: 'Ускорение', unit: '{} м/с²', digits: 1 },
    gyroscope: { title: 'Вращение', unit: '{} рад/с', digits: 2 },
    magnet: { title: 'Магнитное поле', unit: '{} мкТл', digits: 0 }
  };
  const SIDES = ['север', 'северо-восток', 'восток', 'юго-восток', 'юг', 'юго-запад', 'запад', 'северо-запад'];
  const SHOWN_SENSORS = ['light', 'pressure', 'proximity', 'temperature', 'humidity', 'hinge', 'compass', 'steps'];
  const RING_TIMES = [[30, '30 секунд'], [60, '1 минута'], [180, '3 минуты'], [600, '10 минут']];
  const PREF = 'phone.panel';
  // The marks of the status bar in the hub's header (ui/desk/hub.js); `prefs.bar` lists the hidden ones.
  const BAR_MARKS = [
    ['battery', 'Заряд'],
    ['network', 'Сеть'],
    ['sound', 'Без звука и «Не беспокоить»'],
    ['notices', 'Число уведомлений'],
    ['screen', 'Блокировка и выключенный экран']
  ];

  // What the owner arranged, kept on the phone so every browser shows the same panel.
  const prefs = { order: [], hidden: [], sensors: null, ring: 60, ongoing: false, muted: [], bar: [] };
  const bodies = {};
  const sliders = {};
  const values = {};
  const drafts = new Map();
  const iconCache = new Map();
  const feed = { active: [], recent: [], when: 'now', app: '', signature: '' };
  let status = null;
  let sensorList = [];
  let arranging = false;
  let seen = true;
  let ringerNode = null;
  let dndSelect = null;
  let feedTimer = null;
  if (EXTRAS) {
    EXTRAS.start({ report: (error, quiet) => report(error, quiet), prefs: prefs, savePrefs: () => savePrefs() });
    Object.assign(bodies, EXTRAS.bodies);
  }

  function report(error, quiet) {
    // The shell names the Java class before its words: "java.lang.IllegalStateException: …".
    const text = (error && error.message ? error.message : String(error)).replace(/^(?:[a-z_][\w$]*\.)+[A-Z][\w$]*: /, '');
    if (quiet) console.warn('Axiko phone: ' + text); else ui.toast(text);
  }

  async function loadPrefs() {
    try {
      const raw = await axiko.native('pref.get', PREF);
      if (raw) Object.assign(prefs, JSON.parse(raw));
    } catch (error) { report(error, true); }
    ['order', 'hidden', 'muted', 'bar'].forEach(key => { if (!Array.isArray(prefs[key])) prefs[key] = []; });
  }
  function savePrefs() {
    return axiko.native('pref.set', PREF, JSON.stringify(prefs)).catch(report);
  }

  // ---- how numbers are said ---------------------------------------------------------------

  function num(value, digits) {
    return Number(value).toLocaleString(lang(), { maximumFractionDigits: digits || 0 });
  }
  function bytes(count) {
    const gb = count / 1073741824;
    return gb >= 1 ? ui.t('{} ГБ', num(gb, gb >= 100 ? 0 : 1)) : ui.t('{} МБ', num(count / 1048576));
  }
  function span(ms) {
    const minutes = Math.max(1, Math.round(ms / 60000));
    const days = Math.floor(minutes / 1440);
    const hours = Math.floor(minutes % 1440 / 60);
    if (days) return ui.t('{} дн {} ч', days, hours);
    return hours ? ui.t('{} ч {} мин', hours, minutes % 60) : ui.t('{} мин', minutes);
  }

  // ---- pieces of a card -------------------------------------------------------------------

  function facts(rows) {
    return h('dl', { class: 'facts' }, rows.filter(Boolean).map(row => [h('dt', {}, row[0]), h('dd', {}, row[1])]));
  }
  function meter(percent, kind) {
    const width = Math.max(0, Math.min(100, Number(percent) || 0));
    return h('div', { class: 'meter ' + (kind || '') }, h('span', { style: 'width: ' + width + '%' }));
  }
  function bars(level, levels) {
    const shown = levels ? Math.round(Math.max(0, level) / levels * 4) : 0;
    return h('span', { class: 'bars', 'data-level': String(shown), 'aria-hidden': 'true' }, h('i'), h('i'), h('i'), h('i'));
  }
  function button(icon, text, run, kind) {
    return h('button', { class: 'btn small ' + (kind || ''), onclick: run }, ui.icon(icon), h('span', {}, text));
  }
  // The phone's notifications shown by this computer: a choice of this browser, kept in it.
  const NOTICES_HERE = 'axiko.notices.here';

  function hereRow() {
    const able = 'Notification' in window && window.isSecureContext;
    const now = able && Notification.permission === 'granted' && localStorage.getItem(NOTICES_HERE) === 'on';
    const value = h('div', { class: 'value' });
    const toggle = h('input', { type: 'checkbox', class: 'switch', checked: now, disabled: !able });
    const say = () => {
      value.textContent = ui.t(!able ? 'Откройте хаб по https' :
        Notification.permission === 'denied' ? 'Уведомления запрещены в настройках браузера' : 'Когда хаб не на виду');
    };
    toggle.onchange = async () => {
      if (toggle.checked && Notification.permission !== 'granted') {
        let answer = 'denied';
        try { answer = await Notification.requestPermission(); } catch (error) { answer = 'denied'; }
        if (answer !== 'granted') toggle.checked = false;
      }
      try { localStorage.setItem(NOTICES_HERE, toggle.checked ? 'on' : 'off'); } catch (error) { toggle.checked = false; }
      say();
    };
    say();
    return h('label', {}, h('span', { class: 'grow' }, 'Показывать на этом компьютере', value), toggle);
  }

  function switchRow(title, on, change) {
    return h('label', {}, h('span', { class: 'grow' }, title),
      h('input', { type: 'checkbox', class: 'switch', checked: !!on, onchange: event => change(event.target.checked) }));
  }

  // ---- the cards --------------------------------------------------------------------------

  function renderBattery(battery) {
    const level = battery.level;
    const state = { charging: 'Заряжается', full: 'Заряжена', discharging: 'Разряжается', idle: 'Не заряжается' }[battery.state];
    const plug = { ac: 'Розетка', usb: 'USB', wireless: 'Беспроводная зарядка', dock: 'Док-станция' }[battery.plug];
    const trouble = { hot: 'Перегрев', cold: 'Переохлаждение', dead: 'Неисправна', overvoltage: 'Перенапряжение', failure: 'Сбой' }[battery.health];
    bodies.battery.replaceChildren(
      h('div', { class: 'headline' }, h('span', { class: 'big' }, level === undefined ? '—' : ui.t('{}%', level)),
        state && h('span', { class: 'muted' }, state)),
      meter(level, level <= 15 ? 'low' : battery.state === 'charging' || battery.state === 'full' ? 'ok' : ''),
      facts([
        plug && ['Источник', plug],
        battery.fullIn && ['До полного заряда', span(battery.fullIn)],
        battery.temperature !== undefined && ['Температура', ui.t('{} °C', num(battery.temperature, 1))],
        battery.voltage && ['Напряжение', ui.t('{} В', num(battery.voltage, 2))],
        battery.saver && ['Энергосбережение', 'Включено'],
        trouble && ['Состояние', trouble]
      ]));
  }

  function renderNetwork(network) {
    const wifi = network.wifi || {};
    const cell = network.cell;
    const kind = { wifi: 'Wi-Fi', cellular: 'Мобильная сеть', ethernet: 'Кабель', none: 'Нет сети' }[network.kind] || 'Сеть';
    const name = network.kind === 'wifi' ? wifi.name : network.kind === 'cellular' && cell ? [cell.operator, cell.type].filter(Boolean).join(' · ') : '';
    const rows = [['Интернет', network.online ? 'Есть' : 'Нет']];
    if (wifi.connected) {
      rows.push(['Сигнал Wi-Fi', [bars(wifi.level, wifi.levels), ui.t('{} дБм', wifi.rssi)]]);
      if (wifi.speed) rows.push(['Скорость', ui.t('{} Мбит/с', num(wifi.speed))]);
      if (wifi.frequency) rows.push(['Диапазон', ui.t('{} ГГц', wifi.frequency >= 5925 ? '6' : wifi.frequency >= 4900 ? '5' : num(2.4, 1))]);
    } else {
      rows.push(['Wi-Fi', wifi.on ? 'Не подключён' : 'Выключен']);
    }
    if (cell) {
      const label = [cell.operator, cell.type].filter(Boolean).join(' · ');
      rows.push(['Мобильная сеть', cell.sim ? [bars(cell.level, cell.levels), ui.raw(label)] : 'Нет SIM-карты']);
      if (cell.roaming) rows.push(['Роуминг', 'Включён']);
      if (cell.sim && cell.data === false) rows.push(['Мобильный интернет', 'Выключен']);
    }
    if (network.addresses && network.addresses.length) rows.push(['Адрес', ui.raw(network.addresses.join(', '))]);
    if (network.vpn) rows.push(['VPN', 'Включён']);
    if (network.airplane) rows.push(['Режим полёта', 'Включён']);
    bodies.network.replaceChildren(
      h('div', { class: 'headline' }, h('span', { class: 'big word' }, kind), name && h('span', { class: 'muted' }, ui.raw(name))),
      facts(rows));
  }

  function buildSound() {
    const rows = [['media', 'Медиа'], ['ring', 'Звонок'], ['notification', 'Уведомления'], ['alarm', 'Будильник']].map(pair => {
      const id = pair[0];
      const input = h('input', { type: 'range', min: '0', max: '1', step: '1', 'aria-label': pair[1] });
      const out = h('span', { class: 'volume-value' });
      input.addEventListener('input', () => { out.textContent = input.value; });
      input.addEventListener('change', async () => {
        try { applySound(await axiko.native('phone.volume', id, Number(input.value)), true); }
        catch (error) { report(error); beat(); }
      });
      sliders[id] = { input: input, out: out };
      return h('label', { class: 'volume' }, h('span', {}, pair[1]), input, out);
    });
    ringerNode = h('dd');
    dndSelect = h('select', { class: 'input', 'aria-label': 'Не беспокоить' },
      [['all', 'Выключен'], ['priority', 'Только важные'], ['alarms', 'Только будильники'], ['none', 'Полная тишина']]
        .map(pair => h('option', { value: pair[0] }, pair[1])));
    dndSelect.addEventListener('change', async () => {
      try { await axiko.native('dnd.set', dndSelect.value); } catch (error) { report(error); }
      beat();
    });
    bodies.sound.replaceChildren(...rows,
      h('dl', { class: 'facts' }, h('dt', {}, 'Режим звонка'), ringerNode),
      h('label', { class: 'field' }, h('span', {}, 'Не беспокоить'), dndSelect));
  }
  function applySound(sound, force) {
    if (!sound || !sliders.media) return;
    Object.keys(sliders).forEach(id => {
      const stream = sound.streams && sound.streams[id];
      const slider = sliders[id];
      // A slider under the owner's finger is theirs until they let go.
      if (!stream || (!force && slider.input.matches(':active'))) return;
      slider.input.min = String(stream.min);
      slider.input.max = String(stream.max);
      slider.input.value = String(stream.value);
      slider.out.textContent = String(stream.value);
    });
    ringerNode.replaceChildren(document.createTextNode(ui.t({ silent: 'Без звука', vibrate: 'Вибрация' }[sound.ringer] || 'Звук')));
    if (sound.dnd && document.activeElement !== dndSelect) dndSelect.value = sound.dnd.filter;
  }

  function renderStorage(storage, memory) {
    const part = (title, data) => {
      const used = data.total ? (data.total - data.free) / data.total * 100 : 0;
      return h('div', { class: 'gauge' },
        h('div', { class: 'gauge-top' }, h('span', {}, title),
          h('span', { class: 'muted' }, ui.t('Свободно {} из {}', bytes(data.free), bytes(data.total)))),
        meter(used, used > 90 ? 'low' : ''));
    };
    bodies.storage.replaceChildren(part('Накопитель', storage), part('Оперативная память', memory));
  }

  function renderActions(state) {
    const torch = state.torch || {};
    bodies.actions.replaceChildren(h('div', { class: 'toggles' },
      h('button', { class: 'toggle' + (state.ringing ? ' on' : ''), 'aria-pressed': String(!!state.ringing), onclick: async () => {
        try { await axiko.native('phone.ring', !state.ringing, prefs.ring); } catch (error) { report(error); }
        beat();
      } }, ui.icon('bell'), h('span', {}, state.ringing ? 'Остановить звонок' : 'Найти телефон')),
      torch.has && h('button', { class: 'toggle' + (torch.on ? ' on' : ''), 'aria-pressed': String(!!torch.on), onclick: async () => {
        try { await axiko.native('phone.torch', !torch.on); } catch (error) { report(error); }
        beat();
      } }, ui.icon('torch'), h('span', {}, 'Фонарик'))));
  }

  function buildExchange() {
    const area = h('textarea', { class: 'input', rows: 3, placeholder: 'Текст или ссылка', 'aria-label': 'Текст или ссылка' });
    const text = () => {
      const value = area.value.trim();
      if (!value) area.focus();
      return value;
    };
    bodies.exchange.replaceChildren(area, h('div', { class: 'exchange-actions' },
      button('send', 'Отправить на телефон', async () => {
        const value = text();
        if (!value) return;
        try {
          await axiko.native('phone.send', value);
          ui.toast('Отправлено на телефон');
        } catch (error) { report(error); }
      }, 'primary'),
      button('copy', 'В буфер телефона', async () => {
        const value = text();
        if (!value) return;
        try {
          await axiko.native('phone.clip.set', value);
          ui.toast('Скопировано в буфер телефона');
        } catch (error) { report(error); }
      }),
      button('download', 'Из буфера телефона', async () => {
        try {
          const clip = await axiko.native('phone.clip.get');
          if (!clip.text) { ui.toast('Буфер телефона пуст'); return; }
          area.value = clip.text;
          let copied = false;
          if (navigator.clipboard && window.isSecureContext) {
            try { await navigator.clipboard.writeText(clip.text); copied = true; } catch (error) { copied = false; }
          }
          if (!copied) {
            area.focus();
            area.select();
            try { copied = document.execCommand('copy'); } catch (error) { copied = false; }
          }
          ui.toast(copied ? 'Скопировано из буфера телефона' : 'Текст из буфера телефона в поле');
        } catch (error) { report(error); }
      }),
      // A secure page may read the computer's clipboard: what was copied there goes to the phone's.
      navigator.clipboard && navigator.clipboard.readText && window.isSecureContext && button('clip', 'Из буфера компьютера', async () => {
        let value = '';
        try { value = await navigator.clipboard.readText(); } catch (error) {
          ui.toast('Браузер не дал прочитать буфер обмена');
          return;
        }
        if (!value) { ui.toast('Буфер компьютера пуст'); return; }
        area.value = value;
        try {
          await axiko.native('phone.clip.set', value);
          ui.toast('Скопировано в буфер телефона');
        } catch (error) { report(error); }
      })));
  }

  function shownSensors() {
    const wanted = Array.isArray(prefs.sensors) ? prefs.sensors : SHOWN_SENSORS;
    return sensorList.map(sensor => sensor.id).filter(id => SENSORS[id] && wanted.includes(id));
  }
  function sensorText(id, reading) {
    const spec = SENSORS[id];
    if (!reading || !reading.length) return '—';
    if (id === 'compass') return ui.t(spec.unit, Math.round(reading[0]) % 360, ui.t(SIDES[Math.round(reading[0] / 45) % 8]));
    if (reading.length > 1) return ui.t(spec.unit, reading.map(value => num(value, spec.digits)).join(' · '));
    return ui.t(spec.unit, num(reading[0], spec.digits));
  }
  function renderSensors() {
    const ids = shownSensors();
    if (!ids.length) {
      bodies.sensors.replaceChildren(h('p', { class: 'muted' }, sensorList.length ? 'Датчики не выбраны' : 'Датчиков нет'));
      return;
    }
    bodies.sensors.replaceChildren(facts(ids.map(id => {
      const sensor = sensorList.find(item => item.id === id);
      if (!sensor.locked) return [SENSORS[id].title, sensorText(id, values[id])];
      return [SENSORS[id].title, h('button', { class: 'btn small', onclick: async () => {
        try {
          const granted = await axiko.call('lib/axiko', 'permission', ['ACTIVITY_RECOGNITION']);
          if (!granted) ui.toast('Откройте Axiko на телефоне');
        } catch (error) { report(error); }
        beat();
      } }, 'Разрешить на телефоне')];
    })));
  }

  function renderDevice(device, screen) {
    const maker = String(device.maker || '');
    bodies.device.replaceChildren(facts([
      ['Модель', ui.raw((maker.charAt(0).toUpperCase() + maker.slice(1) + ' ' + device.model).trim())],
      ['Android', ui.raw(device.android)],
      ['Без перезагрузки', span(device.uptime)],
      ['Экран', !screen.on ? 'Выключен' : screen.locked ? 'Включён, заблокирован' : 'Включён']
    ]));
  }

  function renderAll() {
    if (!status) return;
    renderBattery(status.battery || {});
    renderNetwork(status.network || {});
    applySound(status.sound);
    renderStorage(status.storage || {}, status.memory || {});
    renderActions(status);
    renderSensors();
    renderDevice(status.device || {}, status.screen || {});
  }

  // ---- arranging --------------------------------------------------------------------------

  function order() {
    const known = CARDS.map(card => card.id);
    const mine = prefs.order.filter(id => known.includes(id));
    return mine.concat(known.filter(id => !mine.includes(id)));
  }
  function saveOrder() {
    const shown = [...$('cards').children].map(node => node.dataset.card);
    prefs.order = shown.concat(order().filter(id => !shown.includes(id)));
    savePrefs();
  }
  function startDrag(event, node) {
    if (!arranging) return;
    event.preventDefault();
    const grip = event.currentTarget;
    let last = null;
    let lastAt = 0;
    grip.setPointerCapture(event.pointerId);
    node.classList.add('dragging');
    const move = moved => {
      const under = document.elementFromPoint(moved.clientX, moved.clientY);
      const over = under && under.closest('.pcard');
      if (!over || over === node) return;
      // Cards of different heights can swap back under a resting pointer: one swap per pair at a time.
      if (over === last && Date.now() - lastAt < 300) return;
      const list = [...$('cards').children];
      if (list.indexOf(node) < list.indexOf(over)) over.after(node); else over.before(node);
      last = over;
      lastAt = Date.now();
    };
    const end = () => {
      node.classList.remove('dragging');
      grip.removeEventListener('pointermove', move);
      grip.removeEventListener('pointerup', end);
      grip.removeEventListener('pointercancel', end);
      saveOrder();
    };
    grip.addEventListener('pointermove', move);
    grip.addEventListener('pointerup', end);
    grip.addEventListener('pointercancel', end);
  }
  function moveByKey(event, node) {
    const earlier = event.key === 'ArrowLeft' || event.key === 'ArrowUp';
    const later = event.key === 'ArrowRight' || event.key === 'ArrowDown';
    if (!earlier && !later) return;
    event.preventDefault();
    const beside = earlier ? node.previousElementSibling : node.nextElementSibling;
    if (!beside) return;
    if (earlier) beside.before(node); else beside.after(node);
    event.currentTarget.focus();
    saveOrder();
  }
  // Masonry: a card spans the 2px rows its height takes plus the gap under it (see phone.css).
  const ROW = 2;
  function fitCard(node) {
    const gap = parseFloat(getComputedStyle($('cards')).columnGap) || 0;
    const rows = Math.ceil((node.getBoundingClientRect().height + gap) / ROW);
    const span = 'span ' + Math.max(rows, 1);
    if (node.style.gridRowEnd !== span) node.style.gridRowEnd = span;
  }
  // Spans are set in the next frame: setting them inside the observer's own call makes the browser
  // report a loop of undelivered notifications.
  const unfitted = new Set();
  const cardSizes = new ResizeObserver(entries => {
    if (!unfitted.size) requestAnimationFrame(() => {
      unfitted.forEach(node => { if (node.isConnected) fitCard(node); });
      unfitted.clear();
    });
    entries.forEach(entry => unfitted.add(entry.target));
  });
  function card(id) {
    const spec = CARDS.find(item => item.id === id);
    const body = bodies[id] || (bodies[id] = h('div', { class: 'pcard-body' }));
    const grip = h('button', { class: 'icon-btn pcard-grip', 'aria-label': 'Переместить', title: 'Переместить' }, ui.icon('grip'));
    const node = h('section', { class: 'pcard', 'data-card': id },
      h('div', { class: 'pcard-head' }, ui.icon(spec.icon), h('h2', {}, spec.title),
        h('div', { class: 'pcard-tools' }, grip,
          h('button', { class: 'icon-btn', 'aria-label': 'Скрыть', title: 'Скрыть', onclick: () => {
            prefs.hidden = prefs.hidden.filter(item => item !== id).concat(id);
            savePrefs();
            buildCards();
            beat();
          } }, ui.icon('close')))),
      body);
    grip.addEventListener('pointerdown', event => startDrag(event, node));
    grip.addEventListener('keydown', event => moveByKey(event, node));
    cardSizes.observe(node);
    return node;
  }
  function buildCards() {
    CARDS.forEach(spec => { if (!bodies[spec.id]) bodies[spec.id] = h('div', { class: 'pcard-body' }); });
    [...$('cards').children].forEach(node => cardSizes.unobserve(node));
    $('cards').replaceChildren(...order().filter(id => !prefs.hidden.includes(id)).map(card));
    const spare = CARDS.filter(spec => prefs.hidden.includes(spec.id));
    $('spare').hidden = !arranging || !spare.length;
    $('spare').replaceChildren(...spare.map(spec => h('button', { class: 'chip', onclick: () => {
      prefs.hidden = prefs.hidden.filter(item => item !== spec.id);
      savePrefs();
      buildCards();
      beat();
    } }, ui.icon('plus'), h('span', {}, spec.title))));
  }
  function setArranging(on) {
    arranging = on;
    document.body.classList.toggle('arranging', on);
    $('arrange-label').textContent = on ? 'Готово' : 'Расположить';
    // On a narrow screen the button is its icon alone, and still says what it is.
    $('arrange').title = ui.t(on ? 'Готово' : 'Расположить');
    $('arrange').setAttribute('aria-label', $('arrange').title);
    $('arrange').classList.toggle('primary', on);
    buildCards();
  }

  // ---- notifications ----------------------------------------------------------------------

  function appIcon(packageName) {
    if (!iconCache.has(packageName)) iconCache.set(packageName, axiko.native('notices.icon', packageName).catch(() => null));
    return iconCache.get(packageName);
  }
  function feedItems() {
    const muted = prefs.muted.map(item => item.id);
    const live = new Set(feed.active.map(item => item.key));
    const all = feed.when === 'now' ? feed.active : feed.recent.filter(item => !live.has(item.key));
    return all.filter(item => !muted.includes(item.package) && (prefs.ongoing || !item.ongoing));
  }
  async function loadFeed() {
    if (status && status.notices) {
      try {
        const got = await Promise.all([axiko.native('notices.active'), axiko.native('notices.recent', 150)]);
        feed.active = got[0] || [];
        feed.recent = got[1] || [];
      } catch (error) { report(error, true); }
    } else {
      feed.active = [];
      feed.recent = [];
    }
    renderFeed();
  }
  function scheduleFeed() {
    clearTimeout(feedTimer);
    feedTimer = setTimeout(loadFeed, 250);
  }
  async function act(run, failed) {
    try {
      const done = await run();
      if (done === false && failed) ui.toast(failed);
    } catch (error) { report(error); }
    scheduleFeed();
  }
  function appMenu(item) {
    const close = ui.sheet([
      h('h2', { 'data-raw': '' }, item.app),
      h('div', { class: 'actions' },
        h('button', { class: 'btn', onclick: () => close() }, 'Отмена'),
        h('button', { class: 'btn primary', onclick: () => {
          prefs.muted = prefs.muted.filter(entry => entry.id !== item.package).concat({ id: item.package, title: item.app });
          savePrefs();
          close();
          renderFeed();
        } }, 'Не показывать это приложение'))
    ]);
  }
  function notice(item, gone) {
    const picture = h('img', { alt: '', hidden: true });
    const spare = ui.icon('bell');
    appIcon(item.package).then(source => {
      if (!source) return;
      picture.src = source;
      picture.hidden = false;
      spare.remove();
    });
    const messages = (item.messages || []).slice(-6);
    const title = item.conversationTitle || item.title;
    const node = h('article', { class: 'notice' + (gone ? ' gone' : ''), 'data-key': item.key },
      h('div', { class: 'notice-top' }, picture, spare,
        h('span', { class: 'notice-app', 'data-raw': '' }, item.app),
        h('span', {}, ui.ago(item.time)),
        h('button', { class: 'icon-btn', 'aria-label': 'Действия с приложением', onclick: () => appMenu(item) }, ui.icon('more')),
        !gone && !item.ongoing && h('button', { class: 'icon-btn', 'aria-label': 'Убрать уведомление',
          onclick: () => act(() => axiko.native('notices.dismiss', item.key)) }, ui.icon('close'))),
      title && h('div', { class: 'notice-title', 'data-raw': '' }, title),
      messages.length
        ? h('div', { class: 'notice-messages', 'data-raw': '' }, messages.map(message =>
          h('div', {}, message.sender && h('b', {}, message.sender + ': '), message.text)))
        : item.text && h('div', { class: 'notice-text', 'data-raw': '' }, item.text));
    const buttons = [];
    if (!gone) {
      (item.actions || []).forEach((action, index) => {
        if (action.reply || !action.title) return;
        buttons.push(h('button', { class: 'btn small', 'data-raw': '',
          onclick: () => act(() => axiko.native('notices.act', item.key, index), 'Телефон не выполнил это действие') }, action.title));
      });
    }
    buttons.push(h('button', { class: 'btn small soft',
      onclick: () => act(() => axiko.native('notices.open', item.key), 'Телефон не открыл это уведомление') }, 'Открыть на телефоне'));
    node.appendChild(h('div', { class: 'notice-actions' }, buttons));
    if (!gone && item.canReply) {
      const input = h('input', { class: 'input', type: 'text', placeholder: 'Ответ', 'aria-label': 'Ответ', value: drafts.get(item.key) || '' });
      input.addEventListener('input', () => drafts.set(item.key, input.value));
      const send = () => {
        const text = input.value.trim();
        if (!text) { input.focus(); return; }
        drafts.delete(item.key);
        input.value = '';
        act(async () => {
          await axiko.native('notices.reply', item.key, text);
          ui.toast('Ответ отправлен');
        });
      };
      input.addEventListener('keydown', event => { if (event.key === 'Enter') { event.preventDefault(); send(); } });
      node.appendChild(h('div', { class: 'notice-reply' }, input,
        h('button', { class: 'btn small primary', 'aria-label': 'Отправить ответ', onclick: send }, ui.icon('send'))));
    }
    return node;
  }
  function renderFeed() {
    const list = $('feed-list');
    if (!status) return;
    if (!status.notices) {
      feed.signature = 'off';
      $('feed-apps').hidden = true;
      list.replaceChildren(h('div', { class: 'feed-empty' }, h('span', {}, 'Доступ к уведомлениям выключен'),
        h('button', { class: 'btn small', onclick: async () => {
          try {
            await axiko.native('sense.open', 'notices');
            ui.toast('Настройка открыта на телефоне');
          } catch (error) { report(error); }
        } }, 'Открыть настройку на телефоне')));
      return;
    }
    const items = feedItems();
    const apps = [];
    items.forEach(item => { if (!apps.some(app => app.id === item.package)) apps.push({ id: item.package, title: item.app }); });
    if (feed.app && !apps.some(app => app.id === feed.app)) feed.app = '';
    const shown = feed.app ? items.filter(item => item.package === feed.app) : items;
    // The same list is not drawn anew: a reply being typed keeps its field. The minute is in, so "5 minutes ago" moves on.
    const signature = JSON.stringify([feed.when, feed.app, apps, shown, Math.floor(Date.now() / 60000)]);
    if (signature === feed.signature) return;
    feed.signature = signature;
    $('feed-apps').hidden = apps.length < 2;
    $('feed-apps').replaceChildren(...[{ id: '', title: 'Все' }].concat(apps).map(app =>
      h('button', { class: 'chip' + (feed.app === app.id ? ' on' : ''), onclick: () => { feed.app = app.id; renderFeed(); } },
        app.id ? ui.raw(app.title) : app.title)));
    const focused = document.activeElement && document.activeElement.closest ? document.activeElement.closest('.notice') : null;
    const focusKey = focused && document.activeElement.tagName === 'INPUT' ? focused.dataset.key : null;
    const gone = feed.when !== 'now';
    list.replaceChildren(...(shown.length ? shown.map(item => notice(item, gone))
      : [h('div', { class: 'feed-empty' }, gone ? 'Недавних уведомлений нет' : 'Шторка пуста')]));
    if (focusKey) {
      const again = [...list.children].find(node => node.dataset.key === focusKey);
      const input = again && again.querySelector('.notice-reply input');
      if (input) { input.focus(); input.setSelectionRange(input.value.length, input.value.length); }
    }
  }

  // ---- settings of the panel --------------------------------------------------------------

  function openOptions() {
    const ring = h('select', { class: 'input', 'aria-label': 'Звонить при поиске' },
      RING_TIMES.map(pair => h('option', { value: String(pair[0]) }, pair[1])));
    ring.value = String(RING_TIMES.some(pair => pair[0] === prefs.ring) ? prefs.ring : 60);
    ring.addEventListener('change', () => { prefs.ring = Number(ring.value); savePrefs(); });
    const sensors = sensorList.filter(sensor => SENSORS[sensor.id]).map(sensor =>
      switchRow(SENSORS[sensor.id].title, shownSensors().includes(sensor.id), on => {
        const next = new Set(shownSensors());
        if (on) next.add(sensor.id); else next.delete(sensor.id);
        prefs.sensors = Object.keys(SENSORS).filter(id => next.has(id));
        savePrefs();
        renderSensors();
        beat();
      }));
    const muted = h('div', { class: 'list' });
    const drawMuted = () => {
      muted.hidden = !prefs.muted.length;
      muted.replaceChildren(...prefs.muted.map(entry => h('div', {}, h('span', { class: 'grow', 'data-raw': '' }, entry.title),
        h('button', { class: 'btn small', onclick: () => {
          prefs.muted = prefs.muted.filter(item => item.id !== entry.id);
          savePrefs();
          drawMuted();
          renderFeed();
        } }, 'Показывать'))));
      mutedTitle.hidden = !prefs.muted.length;
    };
    const mutedTitle = h('h3', {}, 'Скрытые приложения');
    const marks = BAR_MARKS.map(([id, title]) => switchRow(title, !prefs.bar.includes(id), on => {
      prefs.bar = prefs.bar.filter(item => item !== id);
      if (!on) prefs.bar.push(id);
      // The hub around this page shows the bar: it reads the settings anew.
      savePrefs().then(() => { try { window.parent.dispatchEvent(new Event('axiko.phone-bar')); } catch (error) { /* not in the hub */ } });
    }));
    ui.sheet(h('div', { class: 'phone-options' },
      h('h2', {}, 'Настройки панели'),
      h('div', { class: 'section' }, h('h3', {}, 'Уведомления'),
        h('div', { class: 'list' }, switchRow('Показывать постоянные', prefs.ongoing, on => {
          prefs.ongoing = on;
          savePrefs();
          renderFeed();
        }), hereRow()),
        mutedTitle, muted),
      h('div', { class: 'section' }, h('h3', {}, 'Строка состояния в хабе'), h('div', { class: 'list' }, marks)),
      h('div', { class: 'section' }, h('h3', {}, 'Поиск телефона'),
        h('label', { class: 'field' }, h('span', {}, 'Звонить при поиске'), ring)),
      sensors.length ? h('div', { class: 'section' }, h('h3', {}, 'Датчики'), h('div', { class: 'list' }, sensors)) : null));
    drawMuted();
  }

  // ---- looking at the phone ---------------------------------------------------------------

  function looking() {
    return seen && !document.hidden;
  }
  function apply(next) {
    if (!next || !next.battery) return;
    const noticesBefore = status ? status.notices : null;
    status = next;
    if (Array.isArray(next.sensors)) sensorList = next.sensors;
    if (next.values) Object.assign(values, next.values);
    renderAll();
    if (EXTRAS) EXTRAS.status(next);
    if (noticesBefore !== status.notices) loadFeed();
  }
  let beating = false;
  async function beat() {
    if (!looking() || beating) return;
    beating = true;
    const known = sensorList.length;
    try {
      apply(await axiko.native('phone.watch', { seconds: 20, sensors: prefs.hidden.includes('sensors') ? [] : shownSensors() }));
    } catch (error) { report(error, true); }
    beating = false;
    if (EXTRAS) EXTRAS.beat();
    // The first answer says which sensors there are; only then can they be asked for.
    if (!known && shownSensors().length && !prefs.hidden.includes('sensors')) beat();
  }

  $('arrange').addEventListener('click', () => setArranging(!arranging));
  $('options').addEventListener('click', openOptions);
  $('switch').addEventListener('click', event => {
    const chip = event.target.closest('[data-view]');
    if (!chip) return;
    $('layout').dataset.view = chip.dataset.view;
    [...$('switch').children].forEach(node => node.classList.toggle('on', node === chip));
  });
  $('feed-when').addEventListener('click', event => {
    const chip = event.target.closest('[data-when]');
    if (!chip) return;
    feed.when = chip.dataset.when;
    [...$('feed-when').children].forEach(node => node.classList.toggle('on', node === chip));
    renderFeed();
  });

  axiko.on('phone', apply);
  axiko.on('phone.sensors', readings => {
    if (!readings) return;
    Object.assign(values, readings);
    if (status) renderSensors();
  });
  axiko.on('notices', scheduleFeed);
  axiko.on('app.visible', event => {
    seen = !event || event.on !== false;
    if (seen) { beat(); scheduleFeed(); }
  });
  document.addEventListener('visibilitychange', () => { if (!document.hidden) { beat(); scheduleFeed(); } });
  setInterval(beat, 8000);
  setInterval(() => { if (looking()) renderFeed(); }, 30000);

  buildCards();
  buildSound();
  buildExchange();
  loadPrefs().then(() => {
    buildCards();
    return beat();
  }).then(() => ui.tour.offer('phone', [
    { title: 'Телефон на большом экране', text: 'Здесь видно, что с телефоном сейчас: заряд, сеть, память, звук, датчики. Данные обновляются, пока экран открыт.' },
    { target: '#arrange', title: 'Свой порядок', text: 'Блоки можно переставить и скрыть лишние. Порядок хранится на телефоне и одинаков во всех браузерах.' },
    { target: '.phone-feed', title: 'Уведомления телефона', text: 'То, что сейчас в шторке: можно ответить, нажать кнопку уведомления или убрать его, не беря телефон в руки.' }
  ]));
})();

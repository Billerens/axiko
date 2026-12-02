/* More cards of the phone panel: what plays, calls, texts, the phone's files and its camera. phone.js arranges them. */
(function () {
  'use strict';
  const h = ui.h;
  const web = Boolean(window.axiko && axiko.platform === 'web');
  const lang = () => window.__lang || 'ru';

  // Shapes the kit has no icon for; drawn in the kit's line style.
  const GLYPHS = {
    next: '<path d="M6 5l9 7-9 7z"/><path d="M18 5v14"/>',
    previous: '<path d="M18 5l-9 7 9 7z"/><path d="M6 5v14"/>',
    upload: '<path d="M12 16V5M7 9l5-5 5 5M5 20h14"/>',
    hangup: '<path d="M3 14c5-5 13-5 18 0l-2 3-4-1v-3c-2-1-4-1-6 0v3l-4 1z"/>',
    missed: '<path d="M4 6l7 7 5-5M16 8v4M16 8h-4"/><path d="M4 18h16"/>',
    incoming: '<path d="M18 6L7 17M7 9v8h8"/>',
    outgoing: '<path d="M6 18L17 7M9 7h8v8"/>',
    up: '<path d="M12 19V5M5 12l7-7 7 7"/>'
  };
  function glyph(name) {
    const holder = document.createElement('span');
    holder.innerHTML = '<svg class="i" viewBox="0 0 24 24" aria-hidden="true">' + GLYPHS[name] + '</svg>';
    return holder.firstChild;
  }

  const CARDS = [
    { id: 'media', title: 'Сейчас играет', icon: 'music' },
    { id: 'calls', title: 'Звонки', icon: 'phone' },
    { id: 'messages', title: 'Сообщения', icon: 'message' },
    { id: 'files', title: 'Файлы телефона', icon: 'folder', web: true },
    { id: 'camera', title: 'Камера', icon: 'camera', web: true }
  ].filter(card => web || !card.web);

  let api = null;
  const bodies = {};
  let phone = null;

  function report(error, quiet) { api.report(error, quiet); }
  function shown(id) { return Boolean(bodies[id] && bodies[id].isConnected); }
  function button(icon, text, run, kind) {
    return h('button', { class: 'btn small ' + (kind || ''), onclick: run }, typeof icon === 'string' ? ui.icon(icon) : icon, h('span', {}, text));
  }
  function iconButton(icon, label, run, kind) {
    return h('button', { class: 'icon-btn ' + (kind || ''), 'aria-label': label, title: label, onclick: run }, typeof icon === 'string' ? ui.icon(icon) : icon);
  }
  async function allow(names) {
    try {
      const granted = await axiko.call('lib/axiko', 'permission', [names]);
      if (!granted) ui.toast('Откройте Axiko на телефоне');
    } catch (error) { report(error); }
  }
  function allowRow(names, then) {
    return h('div', { class: 'extra-empty' }, button('lock', 'Разрешить на телефоне', async () => {
      await allow(names);
      then();
    }));
  }
  function clock(ms) {
    const total = Math.max(0, Math.round(ms / 1000));
    const hours = Math.floor(total / 3600);
    const minutes = Math.floor(total % 3600 / 60);
    const seconds = String(total % 60).padStart(2, '0');
    return hours ? hours + ':' + String(minutes).padStart(2, '0') + ':' + seconds : minutes + ':' + seconds;
  }
  function when(time) {
    const date = new Date(time);
    const today = new Date();
    if (date.toDateString() === today.toDateString()) return date.toLocaleTimeString(lang(), { hour: '2-digit', minute: '2-digit' });
    return date.toLocaleDateString(lang(), { day: 'numeric', month: 'short' });
  }

  // ---- what plays ------------------------------------------------------------------------

  const media = { now: null, at: 0, built: false };
  const mediaParts = {};
  function buildMedia() {
    mediaParts.cover = h('img', { class: 'media-cover', alt: '', hidden: true });
    mediaParts.title = h('div', { class: 'media-title', 'data-raw': '' });
    mediaParts.artist = h('div', { class: 'media-artist muted', 'data-raw': '' });
    mediaParts.app = h('div', { class: 'media-app muted' });
    mediaParts.seek = h('input', { type: 'range', min: '0', max: '1', step: '1', value: '0', 'aria-label': 'Позиция' });
    mediaParts.elapsed = h('span', {});
    mediaParts.length = h('span', {});
    mediaParts.progress = h('div', { class: 'media-progress' }, mediaParts.seek, h('div', { class: 'media-times muted' }, mediaParts.elapsed, mediaParts.length));
    mediaParts.toggle = iconButton('play', 'Играть', () => act('toggle'), 'media-main');
    mediaParts.previous = iconButton(glyph('previous'), 'Предыдущий трек', () => act('previous'));
    mediaParts.next = iconButton(glyph('next'), 'Следующий трек', () => act('next'));
    mediaParts.volume = h('input', { type: 'range', min: '0', max: '1', step: '1', 'aria-label': 'Громкость медиа' });
    mediaParts.volumeValue = h('span', { class: 'volume-value' });
    mediaParts.volume.addEventListener('input', () => { mediaParts.volumeValue.textContent = mediaParts.volume.value; });
    mediaParts.volume.addEventListener('change', async () => {
      try { applyVolume(await axiko.native('phone.volume', 'media', Number(mediaParts.volume.value)), true); }
      catch (error) { report(error); }
    });
    mediaParts.seek.addEventListener('input', () => { mediaParts.elapsed.textContent = clock(Number(mediaParts.seek.value)); });
    mediaParts.seek.addEventListener('change', async () => {
      try { showMedia(await axiko.native('phone.media.seek', Number(mediaParts.seek.value))); }
      catch (error) { report(error); }
    });
    bodies.media.replaceChildren(
      h('div', { class: 'media-now' }, mediaParts.cover,
        h('div', { class: 'media-words' }, mediaParts.title, mediaParts.artist, mediaParts.app)),
      mediaParts.progress,
      h('div', { class: 'media-controls' }, mediaParts.previous, mediaParts.toggle, mediaParts.next),
      h('label', { class: 'volume' }, h('span', {}, 'Громкость'), mediaParts.volume, mediaParts.volumeValue));
    media.built = true;
  }
  function position() {
    const now = media.now;
    if (!now || !now.session) return 0;
    const moved = now.playing ? (Date.now() - media.at) * (now.speed || 1) : 0;
    return Math.min(now.duration || Infinity, now.position + moved);
  }
  function showMedia(now) {
    if (!now) return;
    media.now = now;
    media.at = Date.now();
    if (!media.built) buildMedia();
    const session = now.session;
    mediaParts.title.textContent = session && now.title ? now.title : ui.t(now.playing ? 'Играет' : 'Ничего не играет');
    mediaParts.title.toggleAttribute('data-raw', Boolean(session && now.title));
    mediaParts.artist.textContent = session ? [now.artist, now.album].filter(Boolean).join(' · ') : '';
    mediaParts.artist.hidden = !mediaParts.artist.textContent;
    mediaParts.app.textContent = session && now.app ? now.app : '';
    mediaParts.app.hidden = !mediaParts.app.textContent;
    mediaParts.cover.hidden = !now.art;
    if (now.art && mediaParts.cover.src !== now.art) mediaParts.cover.src = now.art;
    mediaParts.progress.hidden = !(session && now.duration);
    mediaParts.seek.disabled = !now.canSeek;
    if (session && now.duration) {
      mediaParts.seek.max = String(now.duration);
      mediaParts.length.textContent = clock(now.duration);
    }
    tickMedia();
    mediaParts.toggle.replaceChildren(ui.icon(now.playing ? 'pause' : 'play'));
    mediaParts.toggle.setAttribute('aria-label', ui.t(now.playing ? 'Пауза' : 'Играть'));
    mediaParts.toggle.title = mediaParts.toggle.getAttribute('aria-label');
    mediaParts.previous.disabled = session && !now.canPrevious;
    mediaParts.next.disabled = session && !now.canNext;
    if (phone) applyVolume(phone.sound);
  }
  function tickMedia() {
    const now = media.now;
    if (!now || !now.session || !now.duration || mediaParts.seek.matches(':active')) return;
    const at = position();
    mediaParts.seek.value = String(Math.round(at));
    mediaParts.elapsed.textContent = clock(at);
  }
  function applyVolume(sound, force) {
    const stream = sound && sound.streams && sound.streams.media;
    if (!stream || !media.built || (!force && mediaParts.volume.matches(':active'))) return;
    mediaParts.volume.min = String(stream.min);
    mediaParts.volume.max = String(stream.max);
    mediaParts.volume.value = String(stream.value);
    mediaParts.volumeValue.textContent = String(stream.value);
  }
  async function loadMedia() {
    if (!shown('media')) return;
    try { showMedia(await axiko.native('phone.media.now')); } catch (error) { report(error, true); }
  }
  async function act(action) {
    try { showMedia(await axiko.native('phone.media.act', action)); } catch (error) { report(error); }
    // The player takes a moment to say what it does now.
    setTimeout(loadMedia, 700);
  }

  // ---- calls -----------------------------------------------------------------------------

  const calls = { allowed: true, list: [], all: false, call: null, loaded: 0 };
  const CALL_MARKS = {
    in: ['incoming', 'Входящий'],
    out: ['outgoing', 'Исходящий'],
    missed: ['missed', 'Пропущенный'],
    rejected: ['hangup', 'Отклонён'],
    blocked: ['hangup', 'Заблокирован'],
    voicemail: ['incoming', 'Голосовая почта'],
    other: ['incoming', 'Звонок']
  };
  async function loadCalls() {
    if (!shown('calls')) return;
    try {
      const got = await axiko.native('phone.calls.recent', 30);
      calls.allowed = got.allowed;
      calls.list = got.calls || [];
      calls.loaded = Date.now();
    } catch (error) { report(error, true); }
    renderCalls();
  }
  function callNow() {
    const call = calls.call;
    if (!call || call.state === 'idle') return null;
    const who = call.name || call.number;
    const ringing = call.state === 'ringing';
    const actions = [];
    if (call.canAnswer) {
      if (ringing) actions.push(button('phone', 'Ответить', () => callAct('phone.calls.answer'), 'primary'));
      actions.push(button(glyph('hangup'), ringing ? 'Отклонить' : 'Завершить', () => callAct('phone.calls.end'), 'danger'));
    } else {
      actions.push(button('lock', 'Управлять звонками отсюда', async () => {
        await allow(['ANSWER_PHONE_CALLS']);
        try { showCall(await axiko.native('phone.calls.now')); } catch (error) { report(error, true); }
      }));
    }
    return h('div', { class: 'call-now' + (ringing ? ' ringing' : '') },
      h('div', { class: 'call-now-head' }, h('strong', {}, ringing ? 'Входящий звонок' : 'Идёт разговор'),
        who && h('span', { class: 'call-who', 'data-raw': '' }, who)),
      h('div', { class: 'exchange-actions' }, actions));
  }
  async function callAct(method) {
    try { await axiko.native(method); } catch (error) { report(error); }
    try { showCall(await axiko.native('phone.calls.now')); } catch (error) { report(error, true); }
  }
  function renderCalls() {
    if (!bodies.calls) return;
    const now = callNow();
    if (!calls.allowed) {
      bodies.calls.replaceChildren(...[now, allowRow(['READ_CALL_LOG', 'READ_CONTACTS', 'READ_PHONE_STATE'], loadCalls)].filter(Boolean));
      return;
    }
    const list = calls.all ? calls.list : calls.list.slice(0, 6);
    bodies.calls.replaceChildren(...[now,
      list.length ? h('div', { class: 'extra-list' }, list.map(call => {
        const mark = CALL_MARKS[call.type] || CALL_MARKS.other;
        return h('div', { class: 'extra-row' + (call.type === 'missed' ? ' missed' : '') },
          h('span', { class: 'extra-mark', title: ui.t(mark[1]), 'aria-label': ui.t(mark[1]) }, glyph(mark[0])),
          h('div', { class: 'extra-words' },
            h('div', { class: 'extra-name', 'data-raw': '' }, call.name || call.number || ui.t('Номер скрыт')),
            call.name && call.number && h('div', { class: 'muted', 'data-raw': '' }, call.number)),
          h('div', { class: 'extra-side muted' }, h('span', {}, when(call.time)),
            call.duration > 0 && h('span', {}, clock(call.duration * 1000))));
      })) : h('p', { class: 'muted' }, 'Звонков нет'),
      calls.list.length > 6 && h('button', { class: 'btn small soft', onclick: () => { calls.all = !calls.all; renderCalls(); } },
        calls.all ? 'Свернуть' : 'Показать все')].filter(Boolean));
  }
  function showCall(call) {
    const before = calls.call && calls.call.state;
    calls.call = call;
    renderCalls();
    // A call that ended is in the log now.
    if (before && before !== 'idle' && (!call || call.state === 'idle')) setTimeout(loadCalls, 1500);
  }

  // ---- texts -----------------------------------------------------------------------------

  const sms = { allowed: true, threads: [], all: false, loaded: 0 };
  async function loadThreads() {
    if (!shown('messages')) return;
    try {
      const got = await axiko.native('phone.sms.threads', 30);
      sms.allowed = got.allowed;
      sms.threads = got.threads || [];
      sms.loaded = Date.now();
    } catch (error) { report(error, true); }
    renderThreads();
  }
  function renderThreads() {
    if (!bodies.messages) return;
    if (!sms.allowed) {
      bodies.messages.replaceChildren(allowRow(['READ_SMS', 'SEND_SMS', 'READ_CONTACTS'], loadThreads));
      return;
    }
    const list = sms.all ? sms.threads : sms.threads.slice(0, 5);
    bodies.messages.replaceChildren(...[
      h('div', { class: 'exchange-actions' }, button('edit', 'Новое сообщение', () => compose())),
      list.length ? h('div', { class: 'extra-list' }, list.map(thread =>
        h('button', { class: 'extra-row thread' + (thread.unread ? ' unread' : ''), onclick: () => openThread(thread) },
          h('div', { class: 'extra-words' },
            h('div', { class: 'extra-name', 'data-raw': '' }, thread.name || thread.address),
            h('div', { class: 'thread-text', 'data-raw': '' }, (thread.out ? ui.t('Вы: ') : '') + thread.text)),
          h('div', { class: 'extra-side muted' }, h('span', {}, when(thread.time)),
            thread.unread ? h('span', { class: 'badge' }, String(thread.unread)) : null)))) : h('p', { class: 'muted' }, 'Сообщений нет'),
      sms.threads.length > 5 && h('button', { class: 'btn small soft', onclick: () => { sms.all = !sms.all; renderThreads(); } },
        sms.all ? 'Свернуть' : 'Показать все')].filter(Boolean));
  }
  function replyBox(address, sent) {
    const input = h('textarea', { class: 'input', rows: 2, placeholder: 'Сообщение', 'aria-label': 'Сообщение' });
    const send = async () => {
      const text = input.value.trim();
      if (!text) { input.focus(); return; }
      try {
        await axiko.native('phone.sms.send', address(), text);
        input.value = '';
        ui.toast('Сообщение отправлено');
        sent();
      } catch (error) { report(error); }
    };
    input.addEventListener('keydown', event => {
      if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) { event.preventDefault(); send(); }
    });
    return h('div', { class: 'sms-reply' }, input, h('button', { class: 'btn primary', 'aria-label': 'Отправить', title: 'Отправить', onclick: send }, ui.icon('send')));
  }
  async function openThread(thread) {
    const list = h('div', { class: 'sms-list' }, h('p', { class: 'muted' }, 'Загрузка…'));
    const load = async () => {
      try {
        const messages = await axiko.native('phone.sms.thread', thread.thread, 80);
        list.replaceChildren(...messages.map(message => h('div', { class: 'sms' + (message.out ? ' out' : '') + (message.failed ? ' failed' : '') },
          h('div', { class: 'sms-text', 'data-raw': '' }, message.text),
          h('div', { class: 'sms-time muted' }, when(message.time) + (message.failed ? ' · ' + ui.t('Не отправлено') : message.pending ? ' · ' + ui.t('Отправляется') : '')))));
        list.scrollTop = list.scrollHeight;
      } catch (error) { report(error); }
    };
    ui.sheet(h('div', { class: 'sms-sheet' },
      h('div', { class: 'sms-head' }, h('h2', { class: 'sheet-name', 'data-raw': '' }, thread.name || thread.address),
        thread.name && h('span', { class: 'muted', 'data-raw': '' }, thread.address)),
      list,
      replyBox(() => thread.address, () => { setTimeout(load, 1200); setTimeout(loadThreads, 1500); })));
    await load();
  }
  function compose() {
    const to = h('input', { class: 'input', type: 'tel', placeholder: 'Номер телефона', 'aria-label': 'Номер телефона', autocomplete: 'off' });
    let close = null;
    close = ui.sheet(h('div', { class: 'sms-sheet' },
      h('h2', {}, 'Новое сообщение'),
      h('label', { class: 'field' }, h('span', {}, 'Кому'), to),
      replyBox(() => {
        const number = to.value.trim();
        if (!number) { to.focus(); throw new Error(ui.t('Укажите номер')); }
        return number;
      }, () => { if (close) close(); setTimeout(loadThreads, 1500); })));
    to.focus();
  }

  // ---- files -----------------------------------------------------------------------------

  const files = { path: '', entries: [], allowed: true, hidden: false, loading: false, sending: [] };
  const fileParts = {};
  function fileUrl(path, inline) {
    return '/__axiko/phone-file?path=' + encodeURIComponent(path) + (inline ? '&inline=1' : '');
  }
  function size(count) {
    if (count < 1024) return ui.t('{} Б', count);
    const units = ['КБ', 'МБ', 'ГБ', 'ТБ'];
    let value = count / 1024;
    let unit = 0;
    while (value >= 1024 && unit < units.length - 1) { value /= 1024; unit++; }
    return ui.t('{} ' + units[unit], value.toLocaleString(lang(), { maximumFractionDigits: value >= 100 ? 0 : 1 }));
  }
  function buildFiles() {
    fileParts.crumbs = h('div', { class: 'chips files-crumbs' });
    fileParts.list = h('div', { class: 'files-list' });
    fileParts.sending = h('div', { class: 'files-sending' });
    fileParts.picker = h('input', { type: 'file', multiple: true, hidden: true });
    fileParts.picker.addEventListener('change', () => {
      sendFiles([...fileParts.picker.files]);
      fileParts.picker.value = '';
    });
    fileParts.tools = h('div', { class: 'files-tools' },
      iconButton(glyph('up'), 'Папка выше', () => { if (files.path) openFolder(files.path.split('/').slice(0, -1).join('/')); }),
      iconButton('refresh', 'Обновить', () => openFolder(files.path)),
      iconButton('plus', 'Новая папка', newFolder),
      button(glyph('upload'), 'Загрузить', () => fileParts.picker.click(), 'primary'));
    bodies.files.replaceChildren(fileParts.tools, fileParts.crumbs, fileParts.sending, fileParts.list, fileParts.picker);
    // Files dropped on the card go to the folder it shows.
    let depth = 0;
    const carries = event => event.dataTransfer && [...event.dataTransfer.types].includes('Files');
    bodies.files.addEventListener('dragenter', event => {
      if (!carries(event) || !files.allowed) return;
      event.preventDefault();
      depth++;
      bodies.files.classList.add('dropping');
    });
    bodies.files.addEventListener('dragover', event => {
      if (!carries(event) || !files.allowed) return;
      event.preventDefault();
      event.dataTransfer.dropEffect = 'copy';
    });
    bodies.files.addEventListener('dragleave', () => {
      depth = Math.max(0, depth - 1);
      if (!depth) bodies.files.classList.remove('dropping');
    });
    bodies.files.addEventListener('drop', event => {
      if (!carries(event)) return;
      event.preventDefault();
      depth = 0;
      bodies.files.classList.remove('dropping');
      sendFiles([...event.dataTransfer.files]);
    });
  }
  async function openFolder(path) {
    if (!bodies.files) return;
    if (!fileParts.list) buildFiles();
    files.loading = true;
    try {
      const got = await axiko.native('phone.files.list', path, files.hidden);
      files.allowed = got.allowed;
      files.path = got.path || '';
      files.entries = got.entries || [];
      api.prefs.filesPath = files.path;
      api.savePrefs();
    } catch (error) {
      report(error);
      // A folder that went away: back to the storage's root.
      if (path) { files.loading = false; return openFolder(''); }
    }
    files.loading = false;
    renderFiles();
  }
  function renderFiles() {
    if (!fileParts.list) return;
    fileParts.tools.hidden = !files.allowed;
    fileParts.crumbs.hidden = !files.allowed;
    if (!files.allowed) {
      fileParts.list.replaceChildren(h('div', { class: 'extra-empty' }, button('lock', 'Разрешить на телефоне', async () => {
        try {
          await axiko.native('sense.open', 'files');
          ui.toast('Настройка открыта на телефоне');
        } catch (error) { report(error); }
      }), button('refresh', 'Проверить снова', () => openFolder(files.path))));
      return;
    }
    const parts = files.path ? files.path.split('/') : [];
    fileParts.crumbs.replaceChildren(h('button', { class: 'chip' + (parts.length ? '' : ' on'), onclick: () => openFolder('') }, 'Память'),
      ...parts.map((part, index) => h('button', { class: 'chip' + (index === parts.length - 1 ? ' on' : ''), 'data-raw': '',
        onclick: () => openFolder(parts.slice(0, index + 1).join('/')) }, part)));
    fileParts.list.replaceChildren(...(files.entries.length ? files.entries.map(entry => {
      const open = entry.dir ? () => openFolder(entry.path) : () => saveFile(entry);
      return h('div', { class: 'files-row' },
        h('button', { class: 'files-open', onclick: open, title: entry.name },
          ui.icon(entry.dir ? 'folder' : /^image\//.test(entry.type) ? 'image' : /^audio\//.test(entry.type) ? 'music' : 'file'),
          h('span', { class: 'files-name', 'data-raw': '' }, entry.name),
          h('span', { class: 'files-meta muted' }, entry.dir ? when(entry.time) : size(entry.size) + ' · ' + when(entry.time))),
        iconButton('more', 'Действия с файлом', () => fileMenu(entry)));
    }) : [h('p', { class: 'muted files-none' }, 'Папка пуста')]));
  }
  function saveFile(entry) {
    const link = h('a', { href: fileUrl(entry.path), download: entry.name });
    document.body.append(link);
    link.click();
    link.remove();
  }
  function fileMenu(entry) {
    let close = null;
    const done = run => async () => {
      if (close) close();
      try { await run(); } catch (error) { report(error); }
      openFolder(files.path);
    };
    const viewable = !entry.dir && /^(image|video|audio|text)\/|^application\/pdf$/.test(entry.type || '');
    close = ui.sheet([
      h('h2', { class: 'sheet-name', 'data-raw': '' }, entry.name),
      h('div', { class: 'list' },
        !entry.dir && h('button', { onclick: () => { close(); saveFile(entry); } }, ui.icon('download'), h('span', { class: 'grow' }, 'Скачать на компьютер')),
        viewable && h('button', { onclick: () => { close(); window.open(fileUrl(entry.path, true), '_blank', 'noopener'); } },
          ui.icon('eye'), h('span', { class: 'grow' }, 'Открыть в браузере')),
        h('button', { onclick: () => { close(); rename(entry); } }, ui.icon('edit'), h('span', { class: 'grow' }, 'Переименовать')),
        h('button', { class: 'danger', onclick: done(async () => {
          if (!await ui.confirm(ui.t('Удалить «{}» с телефона?', entry.name), 'Удалить', true)) return;
          const gone = await axiko.native('phone.files.remove', entry.path);
          if (gone) ui.toast('Удалено');
        }) }, ui.icon('trash'), h('span', { class: 'grow' }, entry.dir ? 'Удалить пустую папку' : 'Удалить')))
    ]);
  }
  function ask(title, value, yes) {
    return new Promise(resolve => {
      const input = h('input', { class: 'input', type: 'text', value: value || '', 'aria-label': title, autocomplete: 'off' });
      let answer = null;
      const finish = () => { answer = input.value.trim(); close(); };
      input.addEventListener('keydown', event => { if (event.key === 'Enter') { event.preventDefault(); finish(); } });
      const close = ui.sheet([
        h('h2', {}, title),
        input,
        h('div', { class: 'actions' },
          h('button', { class: 'btn', onclick: () => close() }, 'Отмена'),
          h('button', { class: 'btn primary', onclick: finish }, yes))
      ], () => resolve(answer));
      input.focus();
      const dot = (value || '').lastIndexOf('.');
      input.setSelectionRange(0, dot > 0 ? dot : (value || '').length);
    });
  }
  async function rename(entry) {
    const name = await ask('Новое имя', entry.name, 'Переименовать');
    if (!name || name === entry.name) return;
    try { await axiko.native('phone.files.rename', entry.path, name); } catch (error) { report(error); }
    openFolder(files.path);
  }
  async function newFolder() {
    const name = await ask('Новая папка', '', 'Создать');
    if (!name) return;
    try { await axiko.native('phone.files.mkdir', (files.path ? files.path + '/' : '') + name); } catch (error) { report(error); }
    openFolder(files.path);
  }
  const PART = 8 * 1024 * 1024;
  async function sendFiles(list) {
    if (!list.length) return;
    const folder = files.path;
    for (const file of list) {
      const job = { name: file.name, done: 0, total: file.size };
      files.sending.push(job);
      renderSending();
      try {
        let offset = 0;
        do {
          const chunk = file.slice(offset, offset + PART);
          const last = offset + chunk.size >= file.size;
          const response = await fetch('/__axiko/phone-file?path=' + encodeURIComponent((folder ? folder + '/' : '') + file.name) +
            '&offset=' + offset + (last ? '&last=1' : ''), { method: 'POST', body: chunk, credentials: 'same-origin' });
          const answer = await response.json().catch(() => ({ error: ui.t('Телефон не принял файл') }));
          if (answer.error) throw new Error(answer.error);
          offset += chunk.size;
          job.done = offset;
          renderSending();
        } while (offset < file.size);
      } catch (error) {
        report(error);
      }
      files.sending = files.sending.filter(item => item !== job);
      renderSending();
    }
    ui.toast(list.length > 1 ? ui.t('Файлы на телефоне: {}', list.length) : 'Файл на телефоне');
    if (files.path === folder) openFolder(folder);
  }
  function renderSending() {
    if (!fileParts.sending) return;
    fileParts.sending.replaceChildren(...files.sending.map(job => h('div', { class: 'gauge' },
      h('div', { class: 'gauge-top' }, h('span', { 'data-raw': '' }, job.name),
        h('span', { class: 'muted' }, job.total ? Math.round(job.done / job.total * 100) + '%' : '')),
      h('div', { class: 'meter' }, h('span', { style: 'width: ' + (job.total ? job.done / job.total * 100 : 100) + '%' })))));
  }

  // ---- the camera ------------------------------------------------------------------------

  let camera = null;
  function buildCamera() {
    if (camera || !bodies.camera || !window.PhoneCamera) return;
    camera = window.PhoneCamera.mount(bodies.camera, {});
  }

  // ---- with the panel --------------------------------------------------------------------

  function body(id) {
    if (!bodies[id]) bodies[id] = h('div', { class: 'pcard-body' });
    return bodies[id];
  }
  /** The panel's helpers: {report, prefs, savePrefs}. */
  function start(helpers) {
    api = helpers;
    CARDS.forEach(card => body(card.id));
  }
  /** Asks the phone again for what the cards on screen show. */
  function beat() {
    if (shown('media')) {
      if (!media.built) buildMedia();
      loadMedia();
    }
    if (shown('calls') && Date.now() - calls.loaded > 60000) loadCalls();
    if (shown('messages') && Date.now() - sms.loaded > 20000) loadThreads();
    if (shown('files') && !fileParts.list) openFolder(typeof api.prefs.filesPath === 'string' ? api.prefs.filesPath : 'Download');
    if (shown('camera')) buildCamera();
    else if (camera) {
      // A card put away lets the camera go.
      camera.stop();
      camera = null;
    }
  }
  /** The phone's state as the panel got it. */
  function status(next) {
    phone = next;
    applyVolume(next.sound);
    if (next.call !== undefined && JSON.stringify(next.call) !== JSON.stringify(calls.call)) showCall(next.call);
  }

  axiko.on('phone.call', call => { if (call) showCall(call); });
  // A notification may be a new text.
  axiko.on('notices', () => { if (shown('messages')) setTimeout(loadThreads, 1500); });
  setInterval(() => { if (!document.hidden && media.now && media.now.playing) tickMedia(); }, 1000);

  window.PhoneExtras = { cards: CARDS, bodies: bodies, start: start, beat: beat, status: status };
})();

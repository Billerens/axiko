/* Universal browser hub. The factory copy is installed into the editable workspace. */
(function () {
  'use strict';
  const T = window.AxikoTransport;
  const $ = id => document.getElementById(id);
  const h = ui.h;
  const desk = $('desk');
  // The frame written in the page; the shown tab's frame carries the id "page".
  const firstFrame = $('page');
  let frame = firstFrame;
  const chatFrame = $('chat');
  const narrow = window.matchMedia('(max-width: 759px)');
  const state = { mode: 'app', tab: 'code', path: '', modules: [], nav: [], pins: [], tasks: [], recent: [], factory: false, status: null };
  let editor = null;
  let editorLoading = null;
  let requestedEditorFile = null;
  const editorAssets = new Map();
  const dataJobs = new Map();
  const dataErrors = new Map();
  let navSignature = null;
  let modulesOpen = true;
  let modulesSignature = null;
  let recentSignature = null;
  let viewKey = null;
  let viewMotionTicket = 0;
  let refreshTimer = null;
  let journalBusy = false;
  let journalLines = [];
  let journalTimer = null;
  let chatAgent = null;
  let chatReady = false;
  let frameLoadingTimer = null;
  let frameNavigation = null;
  let frameNavigationId = 0;
  // Screens open in the workspace, each in a frame of its own that keeps its state while another is shown.
  // Only so many keep a live page; the rest load again when they are shown.
  const LIVE_TABS = 6;
  const tabs = [];
  let activeTab = null;
  let noticeKind = '';
  let routeApplied = false;
  const subscribers = new Set();
  // Screens the hub offers by itself: the phone as it is seen from a computer.
  const HUB_SCREENS = [
    { title: 'Телефон', icon: 'phone', open: 'ui/phone/index.html' },
    { title: 'Экран', icon: 'cast', open: 'ui/screen/index.html' },
    { title: 'Терминал', icon: 'terminal', open: 'ui/terminal/index.html' },
    { title: 'Рабочий стол', icon: 'desktop', open: 'ui/desktop/index.html' }
  ];
  // Shown in the sidebar until the owner pins their own choice in the menu.
  const DEFAULT_PINS = ['ui/home/index.html', 'ui/tasks/index.html', 'modules/games/ui/index.html', 'ui/store/index.html', 'ui/phone/index.html', 'ui/settings/index.html'];

  function fanout(event) {
    [...subscribers].forEach(callback => {
      try { callback(event); } catch (error) { console.error('Axiko frame event:', error); }
    });
  }
  function visibilityChanged() {
    fanout({ event: 'desk.visibility' });
  }


  function readLocal(key, fallback) {
    try { const value = localStorage.getItem('desk.' + key); return value === null ? fallback : JSON.parse(value); }
    catch (error) { return fallback; }
  }
  function writeLocal(key, value) {
    try { localStorage.setItem('desk.' + key, JSON.stringify(value)); } catch (error) { /* storage can be unavailable */ }
  }
  function toast(text) { ui.toast(String(text)); }
  function notice(text, kind = 'general') {
    // A delayed resource must not replace an actionable data/editor error.
    if (kind === 'frame' && !$('hub-notice').hidden && noticeKind !== 'frame') return;
    noticeKind = kind;
    $('hub-notice').dataset.kind = kind;
    $('hub-notice-text').textContent = String(text);
    $('hub-notice').hidden = false;
  }
  function clearNotice(kind) {
    if (kind && noticeKind !== kind) return;
    noticeKind = '';
    delete $('hub-notice').dataset.kind;
    $('hub-notice').hidden = true;
  }
  function validPath(raw, allowDesk) {
    if (typeof raw !== 'string' || !raw.trim() || /[\u0000-\u001f\\]/.test(raw)) throw new Error('Некорректный адрес экрана');
    if (/^[a-z][a-z0-9+.-]*:/i.test(raw) || raw.startsWith('//')) throw new Error('Откройте локальный экран Axiko');
    const path = raw.replace(/^\/+/, '');
    const pathname = path.split(/[?#]/)[0];
    const parts = pathname.split('/').map(part => decodeURIComponent(part));
    if (parts.some(part => part === '..' || part === '.' || part.includes('/') || part.includes('\\'))) throw new Error('Некорректный путь');
    if (!/^(?:~[a-z0-9]+\/)?(?:ui|modules|artifacts)\//.test(pathname)) throw new Error('Экран должен находиться в ui/, modules/ или artifacts/');
    if (!allowDesk && /^(?:~[a-z0-9]+\/)?ui\/desk(?:\/|$)/.test(pathname)) throw new Error('Интерфейс хаба уже открыт');
    return path;
  }
  function plainPath(path) { return String(path || '').replace(/^~[a-z0-9]+\//, '').split(/[?#]/)[0]; }
  function titleOf(path) {
    const plain = plainPath(path);
    const nav = state.nav.concat(HUB_SCREENS).find(item => plainPath(item.open) === plain);
    if (nav) return nav.title;
    const module = state.modules.find(item => plainPath(item.entry) === plain || plain.startsWith('modules/' + item.id + '/'));
    if (module) return module.title;
    if (plain.startsWith('artifacts/')) return 'Артефакт';
    return plain.split('/').filter(Boolean).slice(-2).join(' / ') || 'Обзор';
  }
  function iconOf(path) {
    const plain = plainPath(path);
    return state.modules.find(item => plain.startsWith('modules/' + item.id + '/')) ||
      state.nav.concat(HUB_SCREENS).find(item => plainPath(item.open) === plain) || { icon: 'file' };
  }
  function mark(item) {
    try { return ui.mark(item || { icon: 'box' }); } catch (error) { return ui.icon('box'); }
  }
  function setNavOpen(on) {
    desk.classList.toggle('nav-open', !!on);
    $('sidebar').inert = narrow.matches && !on;
    $('sidebar-shade').hidden = !on;
    $('mobile-menu').setAttribute('aria-expanded', String(!!on));
  }
  function setChat(on, agent) {
    if (agent) {
      chatAgent = agent;
      if (chatReady && chatFrame.contentWindow && typeof chatFrame.contentWindow.__axikoEmit === 'function') {
        chatFrame.contentWindow.__axikoEmit('chat.agent', agent);
        chatAgent = null;
      }
    }
    if (narrow.matches) {
      desk.classList.toggle('mobile-chat', !!on);
      desk.classList.remove('chat-hidden');
    } else {
      desk.classList.toggle('chat-hidden', !on);
      desk.classList.remove('mobile-chat');
      writeLocal('chatVisible', !!on);
    }
    $('chat-toggle').setAttribute('aria-pressed', String(!!on));
    setNavOpen(false);
    syncFrameLoading();
    visibilityChanged();
  }
  // A request typed for the owner: the chat opens with it and sends it (the studio asks about code this way).
  let chatDraft = null;
  function askChat(text, send) {
    chatDraft = { text: String(text || ''), send: send !== false };
    setChat(true);
    deliverChatDraft();
  }
  function deliverChatDraft() {
    if (!chatDraft || !chatReady || typeof chatFrame.contentWindow?.__axikoEmit !== 'function') return;
    chatFrame.contentWindow.__axikoEmit('chat.draft', chatDraft);
    chatDraft = null;
  }
  // The phone's screen can sit in a panel of its own beside the workspace, like the chat.
  const SCREEN = 'ui/screen/index.html';
  function screenDocked() { return desk.classList.contains('screen-docked'); }
  function setScreenWidth(width, save) {
    const chat = desk.classList.contains('chat-hidden') ? 0 : $('chat-panel').getBoundingClientRect().width + 12;
    const max = Math.max(260, Math.min(720, window.innerWidth - 460 - chat));
    width = Math.max(260, Math.min(max, Number(width) || 360));
    desk.style.setProperty('--desk-screen', width + 'px');
    $('screen-divider').setAttribute('aria-valuenow', String(Math.round(width)));
    if (save !== false) writeLocal('screenWidth', width);
    return width;
  }
  function setScreenDock(on, save) {
    on = !!on && !narrow.matches;
    const screenFrame = $('screen-frame');
    const loaded = !!screenFrame.getAttribute('src') && screenFrame.getAttribute('src') !== 'about:blank';
    desk.classList.toggle('screen-docked', on);
    $('screen-toggle').setAttribute('aria-pressed', String(on));
    if (on) {
      setScreenWidth(readLocal('screenWidth', 360), false);
      if (!loaded) screenFrame.src = '/' + SCREEN + '?panel=1';
      // One picture of the phone at a time: the screen leaves the workspace for the panel.
      if (state.mode === 'app' && plainPath(state.path) === SCREEN) overview();
      tabs.filter(tab => plainPath(tab.path) === SCREEN).forEach(closeTab);
    } else if (loaded) {
      // A page left in a hidden panel would go on reading the phone's picture.
      screenFrame.src = 'about:blank';
    }
    if (save !== false) writeLocal('screenDocked', on);
    visibilityChanged();
    return true;
  }
  function stage(on) {
    if (on && !state.path) return false;
    desk.classList.toggle('stage', !!on);
    $('stage-exit').hidden = !on;
    visibilityChanged();
    return true;
  }
  function currentPath() {
    if (!state.path) return '';
    try {
      const location = frame.contentWindow.location;
      if (location.origin === window.location.origin && location.pathname !== '/ui/desk/index.html') {
        return location.pathname.replace(/^\/+/, '') + location.search + location.hash;
      }
    } catch (error) { /* frame is navigating */ }
    return state.path;
  }
  function saveRoute(replace) {
    const params = new URLSearchParams();
    if (state.path) params.set('screen', state.path);
    if (state.mode === 'studio') params.set('studio', state.tab);
    const hash = params.toString() ? '#' + params.toString() : '#home';
    if (location.hash !== hash) history[replace ? 'replaceState' : 'pushState'](null, '', location.pathname + location.search + hash);
    writeLocal('route', { path: state.path, mode: state.mode, tab: state.tab });
  }
  function remember(path) {
    state.recent = [{ path, at: Date.now() }].concat(state.recent.filter(item => item.path !== path)).slice(0, 8);
    writeLocal('recent', state.recent);
    renderRecent();
  }
  function documentPath(path) {
    try {
      const url = new URL('/' + String(path || '').replace(/^\/+/, ''), location.origin);
      return url.pathname + url.search;
    } catch (error) { return ''; }
  }
  function stopFrameWaiting() {
    clearTimeout(frameLoadingTimer);
    frameLoadingTimer = null;
    $('frame-loading').hidden = true;
    clearNotice('frame');
  }
  function syncFrameLoading() {
    const visible = !!state.path && (state.mode !== 'studio' || state.tab === 'preview') &&
      !(narrow.matches && desk.classList.contains('mobile-chat')) && !document.hidden;
    if (!visible || !frameNavigation || frameNavigation.ready) {
      stopFrameWaiting();
      if (!visible && frameNavigation) frameNavigation.warned = false;
      return;
    }
    if (frameLoadingTimer !== null || frameNavigation.warned) return;
    const pending = frameNavigation;
    $('frame-loading').hidden = false;
    frameLoadingTimer = setTimeout(() => {
      frameLoadingTimer = null;
      if (pending !== frameNavigation || pending.ready) return;
      pending.warned = true;
      $('frame-loading').hidden = true;
      notice('Экран открывается дольше обычного. Проверьте соединение или нажмите «Обновить».', 'frame');
    }, 15000);
  }
  function frameReady(sourceWindow, path) {
    if (sourceWindow !== frame.contentWindow) {
      const behind = tabs.find(tab => tab.el && tab.el.contentWindow === sourceWindow);
      if (!behind) return false;
      behind.nav = Object.assign(behind.nav || {}, { ready: true, previousDocument: null });
      return true;
    }
    const expected = documentPath(frame.dataset.route);
    if (!expected || documentPath(path) !== expected) return false;
    try {
      const actual = sourceWindow.location;
      const doc = sourceWindow.document;
      if (actual.origin !== location.origin || actual.pathname + actual.search !== expected || doc.readyState === 'loading') return false;
      // A same-URL reload still has the previous document until navigation commits.
      if (frameNavigation && !frameNavigation.ready && doc === frameNavigation.previousDocument) return false;
    } catch (error) { return false; }
    if (frameNavigation) {
      frameNavigation.ready = true;
      frameNavigation.previousDocument = null;
    }
    stopFrameWaiting();
    return true;
  }
  function setFrame(path, force = false) {
    if (!force && frame.dataset.route === path) return;
    let previousDocument = null;
    let sameDocument = false;
    try {
      previousDocument = frame.contentDocument;
      sameDocument = !force && (!frameNavigation || frameNavigation.ready) &&
        documentPath(frame.dataset.route) === documentPath(path) &&
        frame.contentWindow.location.pathname + frame.contentWindow.location.search === documentPath(path) &&
        previousDocument.readyState !== 'loading';
    } catch (error) { /* a previous navigation may not have committed */ }
    stopFrameWaiting();
    frame.dataset.route = path;
    frameNavigation = { id: ++frameNavigationId, ready: sameDocument, warned: false, previousDocument };
    frame.src = '/' + path;
    syncFrameLoading();
  }
  function reloadFrame() {
    const path = frame.dataset.route || state.path;
    if (path) setFrame(path, true);
  }

  // ---- tabs of the workspace -----------------------------------------------------------------------
  function makeFrame() {
    const element = document.createElement('iframe');
    element.className = 'page-frame';
    element.title = ui.t('Экран модуля');
    element.setAttribute('allow', 'clipboard-read; clipboard-write; fullscreen; microphone');
    element.setAttribute('allowfullscreen', '');
    element.hidden = true;
    watchFrame(element);
    $('frame-stage').append(element);
    return element;
  }
  /** Shows the screen in its tab: the tab it already has, or a new one next to the shown tab. */
  function showTab(path, options) {
    // The same page with another query (a section of the settings) is the same tab.
    const page = value => String(value).split(/[?#]/)[0];
    let tab = tabs.find(item => item.path === path) || tabs.find(item => page(item.path) === page(path));
    if (!tab && options && options.replace && activeTab) tab = activeTab;
    if (!tab) {
      tab = { path, el: null, nav: null, used: 0 };
      const at = activeTab ? tabs.indexOf(activeTab) + 1 : tabs.length;
      tabs.splice(at, 0, tab);
    }
    tab.path = path;
    activateTab(tab);
  }
  function activateTab(tab) {
    if (activeTab && activeTab !== tab && activeTab.el) {
      activeTab.nav = frameNavigation;
      activeTab.el.hidden = true;
    }
    activeTab = tab;
    tab.used = Date.now();
    if (!tab.el) {
      // The first tab takes the frame that is already in the page.
      const spare = firstFrame.dataset.route || tabs.some(item => item.el === firstFrame) ? null : firstFrame;
      tab.el = spare || makeFrame();
      tab.nav = null;
    }
    const named = document.getElementById('page');
    if (named && named !== tab.el) named.removeAttribute('id');
    tab.el.id = 'page';
    tab.el.hidden = false;
    frame = tab.el;
    frameNavigation = tab.nav;
    if (frame.dataset.route !== tab.path) setFrame(tab.path);
    else syncFrameLoading();
    unloadIdleTabs();
    saveTabs();
    renderTabs();
    visibilityChanged();
  }
  /** Pages behind the shown one beyond the limit are let go; their tabs stay and load again. */
  function unloadIdleTabs() {
    const live = tabs.filter(tab => tab.el && tab !== activeTab).sort((a, b) => b.used - a.used);
    live.slice(Math.max(0, LIVE_TABS - 1)).forEach(dropFrame);
  }
  function dropFrame(tab) {
    if (!tab.el) return;
    if (tab.el === firstFrame) {
      tab.el.hidden = true;
      tab.el.removeAttribute('src');
      delete tab.el.dataset.route;
    } else tab.el.remove();
    tab.el = null;
    tab.nav = null;
  }
  function closeTab(tab) {
    const at = tabs.indexOf(tab);
    if (at < 0) return;
    tabs.splice(at, 1);
    dropFrame(tab);
    if (tab === activeTab) {
      activeTab = null;
      const next = tabs[at] || tabs[at - 1];
      if (next && state.mode === 'app' && state.path) openScreen(next.path, { replace: false });
      else if (state.mode === 'app') overview();
    }
    saveTabs();
    renderTabs();
  }
  function saveTabs() {
    writeLocal('tabs', tabs.map(tab => tab.path));
  }
  function renderTabs() {
    const strip = $('work-tabs');
    const shown = state.mode === 'app' && tabs.length > 0 && !desk.classList.contains('stage');
    strip.hidden = !shown;
    $('work-tab-add').hidden = !shown;
    // The shown tab names the screen; on the overview the title stays beside the tabs.
    desk.classList.toggle('has-tabs', shown && !!state.path);
    if (!shown) return;
    $('work-tabs-scroll').replaceChildren(...tabs.map(tab => {
      const on = tab === activeTab && !!state.path;
      const title = titleOf(tab.path);
      const open = h('button', { class: 'work-tab-open', role: 'tab', 'aria-selected': String(on), title },
        mark(iconOf(tab.path)), h('span', { class: 'work-tab-title' }, title));
      open.addEventListener('click', () => openScreen(tab.path));
      open.addEventListener('auxclick', event => { if (event.button === 1) { event.preventDefault(); closeTab(tab); } });
      const close = h('button', { class: 'work-tab-close', title: ui.t('Закрыть вкладку'), 'aria-label': ui.t('Закрыть вкладку {}', title) });
      close.append(ui.icon('close'));
      close.addEventListener('click', () => closeTab(tab));
      const item = h('div', { class: 'work-tab' + (on ? ' on' : ''), draggable: 'true' }, open, close);
      dragTab(item, tab);
      return item;
    }));
    fitTabs();
  }
  /**
   * When the tabs do not fit, the ones behind show only their icons (the name stays in the hint);
   * if even that is too wide, the strip scrolls and fades at the edge with more tabs.
   */
  function fitTabs() {
    const scroller = $('work-tabs-scroll');
    if ($('work-tabs').hidden) return;
    scroller.classList.remove('compact');
    scroller.classList.toggle('compact', scroller.scrollWidth > scroller.clientWidth + 1);
    const active = scroller.querySelector('.work-tab.on');
    if (active) {
      // Bring the shown tab into view without scrolling the page around it.
      const left = active.offsetLeft;
      if (left < scroller.scrollLeft) scroller.scrollLeft = left - 24;
      else if (left + active.offsetWidth > scroller.scrollLeft + scroller.clientWidth) scroller.scrollLeft = left + active.offsetWidth - scroller.clientWidth + 24;
    }
    fadeTabs();
  }
  /** Tabs are put in another order by dragging one onto its new place. */
  let draggedTab = null;
  function dragTab(item, tab) {
    item.addEventListener('dragstart', event => {
      draggedTab = tab;
      item.classList.add('dragging');
      event.dataTransfer.effectAllowed = 'move';
      event.dataTransfer.setData('text/plain', titleOf(tab.path));
    });
    item.addEventListener('dragend', () => {
      draggedTab = null;
      $('work-tabs-scroll').querySelectorAll('.work-tab').forEach(other => other.classList.remove('dragging', 'drop-before', 'drop-after'));
    });
    item.addEventListener('dragover', event => {
      if (!draggedTab || draggedTab === tab) return;
      event.preventDefault();
      event.dataTransfer.dropEffect = 'move';
      const box = item.getBoundingClientRect();
      const before = event.clientX < box.left + box.width / 2;
      item.classList.toggle('drop-before', before);
      item.classList.toggle('drop-after', !before);
    });
    item.addEventListener('dragleave', () => item.classList.remove('drop-before', 'drop-after'));
    item.addEventListener('drop', event => {
      if (!draggedTab || draggedTab === tab) return;
      event.preventDefault();
      const before = item.classList.contains('drop-before');
      tabs.splice(tabs.indexOf(draggedTab), 1);
      tabs.splice(tabs.indexOf(tab) + (before ? 0 : 1), 0, draggedTab);
      draggedTab = null;
      saveTabs();
      renderTabs();
    });
  }
  /** The strip fades out at an edge where more tabs are hidden. */
  function fadeTabs() {
    const strip = $('work-tabs-scroll');
    const end = strip.scrollWidth - strip.clientWidth;
    strip.classList.toggle('more-left', strip.scrollLeft > 1);
    strip.classList.toggle('more-right', strip.scrollLeft < end - 1);
  }
  $('work-tabs-scroll').addEventListener('scroll', fadeTabs, { passive: true });
  $('work-tabs-scroll').addEventListener('wheel', event => {
    const strip = $('work-tabs-scroll');
    if (strip.scrollWidth <= strip.clientWidth || Math.abs(event.deltaX) > Math.abs(event.deltaY)) return;
    event.preventDefault();
    strip.scrollLeft += event.deltaY;
  }, { passive: false });
  $('work-tab-add').addEventListener('click', () => openCommands());
  // The header narrows with the window, the chat and the screen panel.
  new ResizeObserver(() => fitTabs()).observe(document.querySelector('.workspace-head'));
  function restoreTabs() {
    const saved = readLocal('tabs', []);
    if (!Array.isArray(saved)) return;
    saved.forEach(path => {
      try { path = validPath(path); } catch (error) { return; }
      // One tab per page: two sections of the settings are the same tab.
      const page = value => String(value).split(/[?#]/)[0];
      if (!tabs.some(tab => page(tab.path) === page(path))) tabs.push({ path, el: null, nav: null, used: 0 });
    });
  }
  function openScreen(path, options) {
    options = options || {};
    try { path = validPath(path); } catch (error) { notice(error.message); return false; }
    if (plainPath(path) === SCREEN && screenDocked()) setScreenDock(false);
    state.path = path;
    state.mode = options.studio ? 'studio' : 'app';
    if (options.studio) state.tab = 'preview';
    stage(false);
    showTab(path, options);
    if (!options.restore) remember(path);
    if (!options.noHistory) saveRoute(!!options.replace);
    renderView();
    setNavOpen(false);
    if (narrow.matches) setChat(false);
    return true;
  }
  function overview(options) {
    state.mode = 'app';
    state.path = '';
    stage(false);
    if (!options || !options.noHistory) saveRoute(false);
    renderView();
    setNavOpen(false);
    if (narrow.matches) setChat(false);
  }
  function back() {
    if (location.hash !== '#home' && history.length > 1) history.back();
    else overview();
  }
  function studio(tab, options) {
    state.mode = 'studio';
    state.tab = tab || 'code';
    if (state.tab === 'preview' && !state.path) {
      state.path = 'ui/home/index.html';
      showTab(state.path);
    }
    stage(false);
    if (!options || !options.noHistory) saveRoute(false);
    renderView();
    setNavOpen(false);
    if (narrow.matches) setChat(false);
  }
  function openEditorPreview(path) {
    try { path = validPath(path, true); } catch (error) { notice(error.message); return; }
    if (/^(?:~[a-z0-9]+\/)?ui\/desk\//.test(path)) {
      window.open('/' + path, '_blank', 'noopener');
    } else openScreen(path, { studio: true });
  }
  function editorAsset(path, style) {
    if (editorAssets.has(path)) return editorAssets.get(path);
    const promise = new Promise((resolve, reject) => {
      const existing = document.querySelector(style ? 'link[href="' + path + '"]' : 'script[src="' + path + '"]');
      if (existing) { resolve(); return; }
      const node = document.createElement(style ? 'link' : 'script');
      if (style) { node.rel = 'stylesheet'; node.href = path; }
      else node.src = path;
      let finished = false;
      const finish = error => {
        if (finished) return;
        finished = true;
        clearTimeout(timer);
        node.onload = node.onerror = null;
        if (error) { node.remove(); editorAssets.delete(path); reject(error); }
        else resolve();
      };
      const timer = setTimeout(() => finish(new Error('Загрузка редактора заняла слишком много времени. Повторите попытку.')), 15000);
      node.onload = () => finish();
      node.onerror = () => finish(new Error('Не удалось загрузить редактор. Проверьте соединение.'));
      document.head.append(node);
    });
    editorAssets.set(path, promise);
    return promise;
  }
  function forgetEditorScript(path, name) {
    editorAssets.delete(path);
    document.querySelectorAll('script[src="' + path + '"]').forEach(node => node.remove());
    delete window[name];
  }
  function mountEditor() {
    if (editor) return Promise.resolve(editor);
    if (editorLoading) return editorLoading;
    $('studio-editor').replaceChildren(h('p', { class: 'empty-copy editor-loading', role: 'status' }, 'Открываю редактор…'));
    editorLoading = (async () => {
      if (!window.AxikoEditor) {
        await Promise.all([
          editorAsset('/ui/desk/editor.css', true),
          window.AxikoEditorModel ? Promise.resolve() : editorAsset('/ui/desk/editor-model.js', false),
          window.AxikoCodeMirror ? Promise.resolve() : editorAsset('/ui/desk/vendor/codemirror.js', false),
          window.AxikoStudio ? Promise.resolve() : editorAsset('/ui/desk/studio.js', false)
        ]);
        if (typeof window.AxikoCodeMirror?.create !== 'function') {
          forgetEditorScript('/ui/desk/vendor/codemirror.js', 'AxikoCodeMirror');
          throw new Error('Редактор не загрузился. Повторите попытку.');
        }
        if (typeof window.AxikoStudio?.diff !== 'function') {
          forgetEditorScript('/ui/desk/studio.js', 'AxikoStudio');
          throw new Error('Редактор не загрузился. Повторите попытку.');
        }
        if (typeof window.AxikoEditorModel?.create !== 'function') {
          forgetEditorScript('/ui/desk/editor-model.js', 'AxikoEditorModel');
          throw new Error('Модель редактора не загрузилась. Повторите попытку.');
        }
        await editorAsset('/ui/desk/editor.js', false);
      }
      if (typeof window.AxikoEditor?.mount !== 'function') {
        forgetEditorScript('/ui/desk/editor.js', 'AxikoEditor');
        throw new Error('Редактор не загрузился. Повторите попытку.');
      }
      try {
        editor = window.AxikoEditor.mount($('studio-editor'), { rpc: (payload, options) => T.rpc(payload, options), open: openEditorPreview, ask: askChat, toast });
        if (!editor) throw new Error('Редактор не открылся. Повторите попытку.');
      } catch (error) {
        forgetEditorScript('/ui/desk/editor.js', 'AxikoEditor');
        throw error;
      }
      return editor;
    })().catch(error => {
      const retry = h('button', { class: 'plain-action', type: 'button' }, 'Попробовать ещё раз');
      retry.addEventListener('click', () => requestedEditorFile ? openEditorFile(requestedEditorFile.path, requestedEditorFile.options) : mountEditor());
      $('studio-editor').replaceChildren(h('div', { class: 'empty-copy editor-error', role: 'status' }, h('p', {}, error.message), retry));
      return null;
    }).finally(() => { editorLoading = null; });
    return editorLoading;
  }
  function openEditorFile(path, options) {
    const wanted = { path, options };
    requestedEditorFile = wanted;
    studio('code');
    return mountEditor().then(instance => {
      if (!instance || requestedEditorFile !== wanted) return;
      requestedEditorFile = null;
      return instance.openFile(path, options);
    });
  }
  function enterView(element, key) {
    if (key === viewKey) return;
    viewKey = key;
    const ticket = ++viewMotionTicket;
    ['overview', 'screen-view', 'studio-view', 'journal-view'].forEach(id => $(id).classList.remove('is-entering'));
    if (document.hidden || window.matchMedia('(prefers-reduced-motion: reduce)').matches) return;
    requestAnimationFrame(() => {
      if (ticket === viewMotionTicket && !element.hidden) element.classList.add('is-entering');
    });
  }
  function renderView() {
    const isStudio = state.mode === 'studio';
    const isPreview = isStudio && state.tab === 'preview';
    const showScreen = !!state.path && (!isStudio || isPreview);
    $('overview').hidden = isStudio || !!state.path;
    $('screen-view').hidden = !showScreen;
    $('studio-bar').hidden = !isStudio;
    $('studio-view').hidden = !isStudio || state.tab !== 'code';
    $('journal-view').hidden = !isStudio || state.tab !== 'journal';
    $('preview-bar').hidden = !isPreview;
    $('stage-toggle').hidden = !showScreen;
    $('location-eyebrow').textContent = isStudio ? 'Студия' : 'Рабочее место';
    $('location-title').textContent = isStudio ? ({ code: 'Файлы и код', preview: 'Просмотр экрана', journal: 'Журнал' }[state.tab]) : titleOf(state.path);
    $('preview-path').textContent = state.path || 'Выберите экран';
    $('draft-label').hidden = !/^~[a-z0-9]+\//.test(state.path);
    document.querySelectorAll('[data-studio]').forEach(button => button.setAttribute('aria-selected', String(button.dataset.studio === state.tab)));
    document.querySelectorAll('.nav-item[data-route]').forEach(button => {
      const active = !isStudio && (button.dataset.route === 'overview' ? !state.path : plainPath(button.dataset.route) === plainPath(state.path));
      button.classList.toggle('active', active);
      if (active) button.setAttribute('aria-current', 'page'); else button.removeAttribute('aria-current');
    });
    $('studio-open').classList.toggle('active', isStudio);
    const width = isPreview ? readLocal('previewWidth', 'auto') : 'auto';
    applyWidth(width, false);
    if (isStudio && state.tab === 'code') mountEditor();
    clearInterval(journalTimer);
    if (isStudio && state.tab === 'journal') {
      readJournal();
      journalTimer = setInterval(readJournal, 4000);
    }
    const activeView = isStudio ? (isPreview ? 'screen-view' : state.tab === 'code' ? 'studio-view' : 'journal-view') : showScreen ? 'screen-view' : 'overview';
    enterView($(activeView), activeView + (showScreen ? ':' + state.path : ''));
    renderTabs();
    syncFrameLoading();
    visibilityChanged();
  }

  // Installed before any iframe gets a src: every nested module shares one event connection.
  window.axikoDesk = {
    rpc: payload => T.rpc(payload),
    subscribe: callback => {
      subscribers.add(callback);
      return () => subscribers.delete(callback);
    },
    reconnect: () => T.reconnect(),
    where: currentPath,
    ready: frameReady,
    open: path => openScreen(path),
    back,
    chat: setChat,
    stage,
    dock: on => setScreenDock(on !== false),
    openFile: openEditorFile,
    ask: askChat,
    // A page inside the hub reports its console here; the studio keeps what its preview says.
    pageLog: entry => { if (editor && typeof editor.pageLog === 'function') editor.pageLog(entry); }
  };
  window.dispatchEvent(new Event('axiko-desk-ready'));

  function navButton(item, route) {
    const button = h('button', { class: 'nav-item', title: item.title, 'data-route': route },
      mark(item), h('span', { class: 'nav-label' }, item.title));
    button.addEventListener('click', () => route === 'overview' ? overview() : openScreen(route));
    return button;
  }
  // Every screen of the app itself, in the order the menu shows them.
  function sections() {
    const known = new Set();
    const list = [];
    const items = state.nav.slice();
    if (!items.some(item => plainPath(item.open) === 'modules/games/ui/index.html')) {
      items.splice(1, 0, { title: 'Игротека', icon: 'play', open: 'modules/games/ui/index.html' });
    }
    if (!items.some(item => plainPath(item.open) === 'ui/store/index.html')) {
      items.splice(2, 0, { title: 'Магазин', icon: 'box', open: 'ui/store/index.html' });
    }
    HUB_SCREENS.forEach((screen, index) => {
      if (!items.some(item => plainPath(item.open) === screen.open)) items.splice(3 + index, 0, screen);
    });
    items.forEach(item => {
      let route;
      try { route = validPath(item.open); } catch (error) { return; }
      if (known.has(route)) return;
      known.add(route);
      const shown = Object.assign({}, item, { route, device: HUB_SCREENS.some(screen => screen.open === plainPath(route)) });
      if (plainPath(route) === 'ui/home/index.html') shown.title = 'Домашний экран';
      list.push(shown);
    });
    return list;
  }
  function moduleItems() {
    const known = new Set(sections().map(item => item.route));
    known.add('modules/store/ui/index.html');
    return state.modules.filter(module => !known.has(module.entry)).map(module => Object.assign({}, module, { route: module.entry }));
  }
  function setPins(pins) {
    state.pins = pins;
    writeLocal('pins', pins);
    renderNav();
  }
  function togglePin(route) {
    setPins(state.pins.includes(route) ? state.pins.filter(item => item !== route) : state.pins.concat(route));
  }
  function setModulesOpen(on) {
    modulesOpen = !!on;
    writeLocal('modulesOpen', modulesOpen);
    $('modules-toggle').setAttribute('aria-expanded', String(modulesOpen));
    $('module-nav').hidden = !modulesOpen;
  }
  function renderNav() {
    const signature = JSON.stringify([state.nav, state.modules, state.pins]);
    if (signature === navSignature) return;
    navSignature = signature;
    const all = sections().concat(moduleItems());
    const pinned = state.pins.map(route => all.find(item => item.route === route)).filter(Boolean);
    $('primary-nav').replaceChildren(navButton({ title: 'Обзор', icon: 'grid' }, 'overview'), ...pinned.map(item => navButton(item, item.route)));
    const modules = moduleItems().filter(item => !state.pins.includes(item.route));
    $('side-count').textContent = String(state.modules.length);
    $('module-nav').replaceChildren(...(modules.length ? modules.map(module => navButton(module, module.route)) :
      state.modules.length ? [] : [h('p', { class: 'sidebar-note' }, 'Модули появятся здесь после установки.')]));
    if ($('command-dialog').open && !$('command-input').value.trim()) renderCommands();
    renderView();
  }
  function renderModules() {
    const query = $('module-filter').value.trim().toLocaleLowerCase();
    const modules = state.modules.filter(module => (module.title + ' ' + module.description).toLocaleLowerCase().includes(query));
    $('module-count').textContent = String(state.modules.length);
    const signature = JSON.stringify([query, modules]);
    if (signature === modulesSignature) return;
    modulesSignature = signature;
    $('module-grid').classList.toggle('modules-enter', !query);
    $('module-grid').replaceChildren(...(modules.length ? modules.map((module, index) => {
      let tone = 0;
      for (const letter of module.id) tone = ((tone * 31) + letter.charCodeAt(0)) >>> 0;
      const button = h('button', { class: 'module-tile', 'data-module': module.id, title: module.title },
        h('span', { class: 'module-symbol' }, mark(module)),
        h('span', { class: 'module-description' }, h('strong', {}, module.title), h('small', {}, module.description || 'Открыть модуль')));
      button.dataset.tone = ['violet', 'mint', 'warm', 'blue'][tone % 4];
      button.style.setProperty('--tile-index', String(Math.min(index, 7)));
      if (!query && !window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
        button.classList.add('tile-enter');
        button.addEventListener('animationend', () => button.classList.remove('tile-enter'), { once: true });
      }
      button.addEventListener('click', () => openScreen(module.entry));
      return button;
    }) : [h('p', { class: 'empty-copy' }, query ? 'По этому запросу модулей не найдено.' : 'Модулей пока нет. Попросите агента создать нужную функцию.')]));
  }
  function renderRecent() {
    const items = state.recent.filter(item => {
      try { validPath(item.path); return true; } catch (error) { return false; }
    });
    const signature = JSON.stringify(items.slice(0, 6).map(item => [item.path, titleOf(item.path), iconOf(item.path)]));
    if (signature === recentSignature) return;
    recentSignature = signature;
    $('recent-section').hidden = !items.length;
    $('recent-list').replaceChildren(...items.slice(0, 6).map(item => {
      const button = h('button', { class: 'recent-item', title: titleOf(item.path) }, mark(iconOf(item.path)), h('span', {}, titleOf(item.path)));
      button.addEventListener('click', () => openScreen(item.path));
      return button;
    }));
  }
  function renderTasks() {
    const active = state.tasks.filter(task => task.state === 'run' && !task.parent).length;
    $('task-summary').textContent = active ? 'В работе: ' + active : 'Работа агента';
    renderHeroStatus();
  }
  function renderHeroStatus() {
    const status = $('hero-status');
    if (!status) return;
    const active = state.tasks.filter(task => task.state === 'run' && !task.parent).length;
    const connection = state.status?.state;
    status.textContent = connection === 'online' ? (active ? 'В работе: ' + active : 'На связи с вашим телефоном') :
      connection === 'auth-required' ? 'Нужно войти снова' : connection === 'offline' || connection === 'closed' ? 'Жду соединения с телефоном' : 'Подключаюсь к Axiko…';
    status.dataset.state = connection || 'connecting';
  }
  function setIdentity(status) {
    state.factory = !!status.factory;
    $('brand-name').textContent = status.name || 'Axiko';
    document.title = ui.t('{} — ваше пространство', status.name || 'Axiko');
    $('factory-label').hidden = !state.factory;
    $('factory-switch').textContent = state.factory ? 'Вернуться к своей версии' : 'Заводской интерфейс';
  }
  function reportDataErrors() {
    const error = dataErrors.values().next().value;
    if (error) notice('Часть данных пока недоступна: ' + (error.message || error), 'data');
    else clearNotice('data');
  }
  const dataSources = {
    modules: {
      request: () => T.native('modules.list'),
      apply: value => {
        state.modules = (Array.isArray(value) ? value : []).filter(item => item && item.id && item.entry)
          .map(item => Object.assign({}, item, { title: String(item.title || item.id), description: String(item.description || '') }))
          .sort((a, b) => a.title.localeCompare(b.title, 'ru'));
        renderModules(); renderNav(); renderRecent();
      }
    },
    nav: {
      request: () => T.eval('require("lib/axiko").files.read("ui/nav.json")'),
      apply: value => {
        const nav = typeof value === 'string' ? JSON.parse(value) : value;
        state.nav = Array.isArray(nav?.items) ? nav.items : [];
        renderNav(); renderRecent();
      }
    },
    tasks: { request: () => T.native('tasks.list'), apply: value => { state.tasks = Array.isArray(value) ? value : []; renderTasks(); } },
    identity: { request: () => T.rpc({ op: 'desk.status' }), apply: value => setIdentity(value || {}) }
  };
  function refreshDataSource(name) {
    let job = dataJobs.get(name);
    if (job?.pending) { job.again = true; return job.pending; }
    if (!job) { job = { pending: null, again: false }; dataJobs.set(name, job); }
    const source = dataSources[name];
    job.pending = Promise.resolve().then(source.request).then(value => {
      source.apply(value);
      dataErrors.delete(name);
    }).catch(error => {
      dataErrors.set(name, error);
      if (name === 'modules' && !state.modules.length) {
        modulesSignature = null;
        $('module-grid').replaceChildren(h('p', { class: 'empty-copy' }, 'Модули не загрузились. Восстановите соединение и повторите.'));
      }
    }).finally(() => {
      job.pending = null;
      reportDataErrors();
      if (job.again) { job.again = false; return refreshDataSource(name); }
    });
    return job.pending;
  }
  function refreshData() {
    // Independent results paint immediately; a slow journal/task backend cannot hold the catalog.
    return Promise.allSettled(Object.keys(dataSources).map(refreshDataSource));
  }
  function scheduleRefresh() {
    clearTimeout(refreshTimer);
    refreshTimer = setTimeout(refreshData, 180);
  }
  function onStatus(status) {
    state.status = status;
    $('connection').dataset.state = status.state;
    const labels = { connecting: 'Подключаюсь…', online: 'Телефон подключён', offline: 'Нет связи с телефоном', 'auth-required': 'Войдите снова', closed: 'Соединение закрыто' };
    $('connection-label').textContent = labels[status.state] || 'Соединение';
    $('connection-detail').textContent = status.state === 'online' ? 'Изменения доступны сразу' :
      status.state === 'auth-required' ? 'Нажмите, чтобы войти' : 'Данные и правки остаются на месте';
    $('connection').setAttribute('aria-label', labels[status.state] || 'Соединение');
    renderHeroStatus();
  }
  function applyWidth(value, save) {
    const width = ['344', '690'].includes(String(value)) ? String(value) : 'auto';
    $('frame-stage').classList.toggle('sized', width !== 'auto');
    $('frame-stage').style.setProperty('--preview-width', width === 'auto' ? '100%' : width + 'px');
    document.querySelectorAll('[data-width]').forEach(button => button.setAttribute('aria-pressed', String(button.dataset.width === width)));
    if (save !== false) writeLocal('previewWidth', width);
  }
  function setChatWidth(width, save) {
    const screen = screenDocked() ? $('screen-panel').getBoundingClientRect().width + 12 : 0;
    const max = Math.max(300, Math.min(640, window.innerWidth - 460 - screen));
    width = Math.max(300, Math.min(max, Number(width) || 380));
    desk.style.setProperty('--desk-chat', width + 'px');
    $('chat-divider').setAttribute('aria-valuenow', String(Math.round(width)));
    if (save !== false) writeLocal('chatWidth', width);
    return width;
  }
  function restoreRoute() {
    const hash = location.hash.slice(1);
    const params = new URLSearchParams(hash);
    const stored = !routeApplied && !hash ? readLocal('route', null) : null;
    routeApplied = true;
    const path = params.get('screen') || stored?.path || '';
    const tab = params.get('studio') || (stored?.mode === 'studio' ? stored.tab : '');
    if (path) openScreen(path, { restore: true, noHistory: true, studio: !!tab });
    else { state.path = ''; state.mode = 'app'; }
    if (['code', 'preview', 'journal'].includes(tab)) studio(tab, { noHistory: true });
    else { state.mode = 'app'; renderView(); }
    saveRoute(true);
  }

  async function readJournal() {
    if (journalBusy || document.hidden || state.mode !== 'studio' || state.tab !== 'journal') return;
    journalBusy = true;
    try {
      const lines = await T.native('log.engine', 500);
      journalLines = Array.isArray(lines) ? lines : [];
      renderJournal();
      $('journal-meta').textContent = 'Последние ' + journalLines.length + ' сообщений · обновлено ' + new Date().toLocaleTimeString(window.__lang || 'ru', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
    } catch (error) { $('journal-meta').textContent = 'Журнал недоступен: ' + error.message; }
    finally { journalBusy = false; }
  }
  /** An engine line is "[level] message"; lines without the mark are judged by their words. */
  function journalEntry(line) {
    const text = String(line);
    const match = /^\[(\w+)\]\s?/.exec(text);
    const tag = match ? match[1].toLowerCase() : '';
    const level = tag === 'error' || (!tag && /error|ошибк/i.test(text)) ? 'error' :
      tag === 'warn' || tag === 'warning' || (!tag && /warn|предупрежд/i.test(text)) ? 'warn' : 'info';
    return { level, tag: tag || level, message: match ? text.slice(match[0].length) : text };
  }
  let journalShown = '';
  function renderJournal() {
    const query = $('journal-search').value.toLocaleLowerCase();
    const level = $('journal-level').value;
    const wanted = level === 'warning' ? 'warn' : level;
    const entries = journalLines.map(journalEntry).filter(entry =>
      (!query || entry.message.toLocaleLowerCase().includes(query)) && (wanted === 'all' || entry.level === wanted));
    const box = $('journal-lines');
    // Redrawn only when something changed: the journal is read every few seconds.
    const shown = [query, level, journalLines.length, journalLines[journalLines.length - 1]].join('\n');
    if (shown === journalShown) return;
    journalShown = shown;
    const pinned = box.scrollHeight - box.scrollTop - box.clientHeight < 50;
    if (!entries.length) {
      box.replaceChildren(h('p', { class: 'journal-empty' }, journalLines.length ? 'Нет сообщений по выбранному фильтру.' : 'Журнал пока пуст.'));
      return;
    }
    box.replaceChildren(...entries.map(entry => h('div', { class: 'journal-line ' + entry.level, 'data-raw': '' },
      h('span', { class: 'journal-tag' }, ui.raw(entry.tag)), h('span', { class: 'journal-text' }, ui.raw(entry.message)))));
    if (pinned) box.scrollTop = box.scrollHeight;
  }

  // Sections of the settings screen, opened straight from the menu.
  const SETTINGS_TABS = [['models', 'Модели'], ['agents', 'Агенты'], ['voice', 'Голос'], ['assistant', 'Ассистент'], ['look', 'Вид'],
    ['phone', 'Телефон'], ['links', 'Связи'], ['modules', 'Модули'], ['system', 'Система']];
  // Themes and routines live on the phone: read when the menu opens.
  const menuExtras = { themes: [], routines: [], at: 0 };
  async function loadMenuExtras() {
    if (Date.now() - menuExtras.at < 30000) return;
    menuExtras.at = Date.now();
    const [themes, routines] = await Promise.all([
      native('theme.list').catch(() => null),
      T.rpc({ op: 'eval', draft: null, code: 'require("lib/routines").list().map(function (r) { return { id: r.id, title: r.title, on: r.enabled !== false }; })' }).catch(() => null)
    ]);
    if (Array.isArray(themes)) menuExtras.themes = themes;
    if (Array.isArray(routines)) menuExtras.routines = routines;
    if ($('command-dialog').open && $('command-input').value.trim()) renderCommands();
  }
  async function restartModule(item) {
    const path = 'modules/' + item.id + '/main.js';
    try {
      const started = await T.rpc({ op: 'eval', draft: null, code: '(function () { var files = require("lib/axiko").files; if (!files.exists(' + JSON.stringify(path) + ')) return false; ' +
        'var m = require(' + JSON.stringify(path) + '); if (typeof m.stop === "function") m.stop(); if (typeof m.start === "function") { m.start(); return true; } return false; })()' });
      tabs.filter(tab => plainPath(tab.path).startsWith('modules/' + item.id + '/') && tab.el).forEach(tab => {
        if (tab === activeTab) reloadFrame(); else dropFrame(tab);
      });
      toast(started ? ui.t('Модуль «{}» запущен заново', item.title) : ui.t('Экраны модуля «{}» загружены заново', item.title));
    } catch (error) { toast(error.message); }
  }
  function commands() {
    return [
      { title: 'Обзор', icon: 'grid', kind: 'Раздел', run: overview },
      { title: 'Студия: файлы и код', icon: 'code', kind: 'Действие', run: () => studio('code') },
      { title: 'Студия: журнал', icon: 'list', kind: 'Действие', run: () => studio('journal') },
      { title: 'Поговорить с агентом', icon: 'message', kind: 'Действие', run: () => setChat(true) },
      { title: 'Экран телефона в панели справа', icon: 'cast', kind: 'Действие', run: () => setScreenDock(!screenDocked()) }
    ].concat(sections().map(item => ({ title: item.title, icon: item, kind: 'Раздел', run: () => openScreen(item.route) })),
      SETTINGS_TABS.map(([id, title]) => ({ title: ui.t('Настройки: {}', ui.t(title)), icon: 'settings', kind: 'Раздел', run: () => openScreen('ui/settings/index.html?tab=' + id) })),
      state.modules.map(item => ({ title: item.title, icon: item, kind: 'Модуль', run: () => openScreen(item.entry) })),
      state.modules.map(item => ({ title: ui.t('Перезапустить: {}', item.title), icon: 'refresh', kind: 'Модуль', run: () => restartModule(item) })),
      [{ id: '', name: ui.t('Исходный вид') }].concat(menuExtras.themes).map(theme => ({
        title: ui.t('Тема: {}', theme.name || theme.id), icon: 'moon', kind: theme.active ? 'Сейчас' : 'Тема',
        run: () => native('theme.set', theme.id).then(() => { menuExtras.at = 0; toast(ui.t('Тема «{}» надета', theme.name || theme.id)); }).catch(error => toast(error.message))
      })),
      menuExtras.routines.map(routine => ({
        title: ui.t('Рутина: {}', routine.title), icon: 'bolt', kind: 'Запустить',
        run: () => T.rpc({ op: 'eval', draft: null, code: 'spawn(function () { require("lib/routines").run(' + JSON.stringify(routine.id) + ', "запуск из хаба"); }); true' })
          .then(() => toast(ui.t('Рутина «{}» выполняется. Ответ придёт уведомлением.', routine.title))).catch(error => toast(error.message))
      })));
  }
  // The menu: every section and module as tiles, each of which can be pinned to the sidebar.
  function startTile(item) {
    const route = item.route;
    const open = h('button', { class: 'start-open', type: 'button', title: item.title }, h('span', { class: 'start-mark' }, mark(item)), h('span', { class: 'start-title' }, item.title));
    open.addEventListener('click', () => { $('command-dialog').close(); route === 'overview' ? overview() : openScreen(route); });
    const tile = h('div', { class: 'start-tile' }, open);
    if (route === 'overview') return tile;
    const pinned = state.pins.includes(route);
    const pin = h('button', { class: 'start-pin', type: 'button', 'data-pin': route, 'aria-pressed': String(pinned),
      title: pinned ? 'Открепить от боковой панели' : 'Закрепить в боковой панели', 'aria-label': (pinned ? 'Открепить: ' : 'Закрепить: ') + item.title }, ui.icon('tack'));
    pin.addEventListener('click', () => {
      togglePin(route);
      $('command-results').querySelector('[data-pin="' + CSS.escape(route) + '"]')?.focus();
    });
    tile.append(pin);
    return tile;
  }
  function startGroups() {
    const list = sections();
    return [
      ['Приложение', [{ title: 'Обзор', icon: 'grid', route: 'overview' }].concat(list.filter(item => !item.device))],
      ['Телефон и компьютер', list.filter(item => item.device)],
      ['Модули', moduleItems()]
    ].filter(([, items]) => items.length).map(([title, items]) => h('section', { class: 'start-group' },
      h('h3', {}, title), h('div', { class: 'start-grid' }, ...items.map(startTile))));
  }
  function renderCommands() {
    const query = $('command-input').value.trim().toLocaleLowerCase();
    if (!query) {
      $('command-results').replaceChildren(...startGroups());
      return;
    }
    const list = commands().filter(item => item.title.toLocaleLowerCase().includes(query)).slice(0, 18);
    $('command-results').replaceChildren(...(list.length ? list.map(item => {
      const button = h('button', { class: 'command-result', type: 'button' }, mark(typeof item.icon === 'string' ? { icon: item.icon } : item.icon), h('span', {}, item.title), h('small', {}, item.kind));
      button.addEventListener('click', () => { $('command-dialog').close(); item.run(); });
      return button;
    }) : [h('p', { class: 'empty-copy' }, 'Ничего не найдено.')]));
  }
  function openCommands() {
    if (narrow.matches) setNavOpen(false);
    else $('command-dialog').style.setProperty('--start-left', Math.round($('sidebar').getBoundingClientRect().right + 6) + 'px');
    $('command-input').value = '';
    renderCommands();
    loadMenuExtras();
    if (!$('command-dialog').open) $('command-dialog').showModal();
    $('command-results').scrollTop = 0;
    $('command-input').focus();
  }

  $('brand').addEventListener('click', () => overview());
  $('collapse-nav').addEventListener('click', () => {
    if (narrow.matches) { setNavOpen(false); return; }
    desk.classList.toggle('compact');
    writeLocal('compact', desk.classList.contains('compact'));
    $('collapse-nav').setAttribute('aria-label', desk.classList.contains('compact') ? 'Развернуть навигацию' : 'Свернуть навигацию');
  });
  $('mobile-menu').addEventListener('click', () => setNavOpen(!desk.classList.contains('nav-open')));
  $('sidebar-shade').addEventListener('click', () => setNavOpen(false));
  $('chat-toggle').addEventListener('click', () => setChat(narrow.matches ? !desk.classList.contains('mobile-chat') : desk.classList.contains('chat-hidden')));
  $('chat-close').addEventListener('click', () => setChat(false));
  $('create-prompt').addEventListener('click', () => setChat(true));
  $('studio-open').addEventListener('click', () => studio('code'));
  $('quick-studio').addEventListener('click', () => studio('code'));
  $('leave-studio').addEventListener('click', () => { state.mode = 'app'; saveRoute(false); renderView(); });
  document.querySelectorAll('[data-route]').forEach(button => button.addEventListener('click', () => openScreen(button.dataset.route)));
  document.querySelectorAll('[data-studio]').forEach(button => button.addEventListener('click', () => studio(button.dataset.studio)));
  document.querySelectorAll('[data-width]').forEach(button => button.addEventListener('click', () => applyWidth(button.dataset.width)));
  $('module-filter').addEventListener('input', renderModules);
  $('clear-recent').addEventListener('click', () => { state.recent = []; writeLocal('recent', []); renderRecent(); });
  $('notice-close').addEventListener('click', () => clearNotice());
  $('hub-retry').addEventListener('click', () => noticeKind === 'frame' ? reloadFrame() : refreshData());
  $('reload').addEventListener('click', () => {
    if (state.mode === 'studio' && state.tab === 'code') mountEditor().then(instance => instance?.refresh());
    else if (state.mode === 'studio' && state.tab === 'journal') readJournal();
    else if (state.path) reloadFrame();
    else refreshData();
  });
  $('stage-toggle').addEventListener('click', () => stage(true));
  $('stage-exit').addEventListener('click', () => stage(false));
  $('follow-agent').checked = readLocal('follow', false);
  $('follow-agent').addEventListener('change', () => writeLocal('follow', $('follow-agent').checked));
  $('search-open').addEventListener('click', openCommands);
  $('modules-toggle').addEventListener('click', () => setModulesOpen(!modulesOpen));
  $('command-input').addEventListener('input', renderCommands);
  $('command-dialog').addEventListener('click', event => { if (event.target === $('command-dialog')) $('command-dialog').close(); });
  $('command-dialog').addEventListener('keydown', event => {
    const buttons = [...$('command-results').querySelectorAll('.command-result, .start-open')];
    const at = buttons.indexOf(document.activeElement);
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault();
      const index = event.key === 'ArrowDown' ? Math.min(buttons.length - 1, at + 1) : Math.max(0, at - 1);
      buttons[index]?.focus();
    } else if (event.key === 'Enter' && document.activeElement === $('command-input')) {
      event.preventDefault();
      buttons[0]?.click();
    }
  });
  document.addEventListener('keydown', event => {
    if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') { event.preventDefault(); openCommands(); }
    if (event.key === 'Escape') { stage(false); setNavOpen(false); }
  });
  $('journal-search').addEventListener('input', renderJournal);
  $('journal-level').addEventListener('change', renderJournal);
  $('journal-refresh').addEventListener('click', readJournal);
  $('journal-download').addEventListener('click', () => {
    const url = URL.createObjectURL(new Blob([journalLines.join('\n')], { type: 'text/plain;charset=utf-8' }));
    const link = h('a', { href: url, download: 'axiko-journal.txt' });
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  });
  $('connection').addEventListener('click', async () => {
    if (state.status?.state === 'auth-required') {
      if (!editor || !editor.canLeave || await editor.canLeave()) T.login();
    } else refreshData();
  });
  // This browser leaves: its session ends on the phone, the next visit starts at the sign-in page.
  $('sign-out').addEventListener('click', async () => {
    if (editor?.canLeave && !await editor.canLeave()) return;
    try {
      await fetch('/__axiko/signout', { method: 'POST', credentials: 'same-origin', redirect: 'manual' });
    } catch (error) {
      notice('Не удалось выйти: телефон не отвечает', 'sign-out');
      return;
    }
    location.assign('/');
  });
  $('factory-switch').addEventListener('click', async () => {
    if (editor?.canLeave && !await editor.canLeave()) return;
    location.href = '/?factory=' + (state.factory ? '0' : '1') + location.hash;
  });
  $('chat-divider').addEventListener('pointerdown', event => {
    if (narrow.matches) return;
    const start = event.clientX;
    const initial = $('chat-panel').getBoundingClientRect().width;
    const handle = $('chat-divider');
    desk.classList.add('resizing');
    handle.setPointerCapture(event.pointerId);
    const move = next => setChatWidth(initial + start - next.clientX, false);
    const end = () => {
      desk.classList.remove('resizing');
      writeLocal('chatWidth', $('chat-panel').getBoundingClientRect().width);
      handle.removeEventListener('pointermove', move);
      handle.removeEventListener('pointerup', end);
      handle.removeEventListener('pointercancel', end);
    };
    handle.addEventListener('pointermove', move);
    handle.addEventListener('pointerup', end);
    handle.addEventListener('pointercancel', end);
  });
  $('screen-divider').addEventListener('pointerdown', event => {
    const start = event.clientX;
    const initial = $('screen-panel').getBoundingClientRect().width;
    const handle = $('screen-divider');
    desk.classList.add('resizing');
    handle.setPointerCapture(event.pointerId);
    const move = next => setScreenWidth(initial + start - next.clientX, false);
    const end = () => {
      desk.classList.remove('resizing');
      writeLocal('screenWidth', $('screen-panel').getBoundingClientRect().width);
      handle.removeEventListener('pointermove', move);
      handle.removeEventListener('pointerup', end);
      handle.removeEventListener('pointercancel', end);
    };
    handle.addEventListener('pointermove', move);
    handle.addEventListener('pointerup', end);
    handle.addEventListener('pointercancel', end);
  });
  $('screen-divider').addEventListener('keydown', event => {
    if (!['ArrowLeft', 'ArrowRight'].includes(event.key)) return;
    event.preventDefault();
    setScreenWidth($('screen-panel').getBoundingClientRect().width + (event.key === 'ArrowLeft' ? 20 : -20));
  });
  $('screen-toggle').addEventListener('click', () => setScreenDock(!screenDocked()));
  $('screen-close').addEventListener('click', () => setScreenDock(false));
  $('screen-expand').addEventListener('click', () => openScreen(SCREEN));
  $('chat-divider').addEventListener('keydown', event => {
    if (!['ArrowLeft', 'ArrowRight'].includes(event.key)) return;
    event.preventDefault();
    setChatWidth($('chat-panel').getBoundingClientRect().width + (event.key === 'ArrowLeft' ? 20 : -20));
  });
  narrow.addEventListener('change', () => {
    setChat(narrow.matches ? false : readLocal('chatVisible', true));
    setScreenDock(narrow.matches ? false : readLocal('screenDocked', false), false);
    setNavOpen(false);
  });
  window.addEventListener('resize', () => {
    if (narrow.matches) return;
    if (screenDocked()) setScreenWidth(readLocal('screenWidth', 360), false);
    if (!desk.classList.contains('chat-hidden')) setChatWidth(readLocal('chatWidth', 380), false);
  });
  window.addEventListener('hashchange', restoreRoute);
  window.addEventListener('popstate', restoreRoute);
  function watchFrame(element) {
    element.addEventListener('load', () => {
      try {
        const actual = element.contentWindow.location;
        const candidate = validPath(actual.pathname + actual.search + actual.hash);
        const tab = tabs.find(item => item.el === element);
        if (element !== frame) {
          // A tab behind the shown one followed a link of its own.
          if (tab && candidate !== tab.path) { tab.path = candidate; element.dataset.route = candidate; saveTabs(); renderTabs(); }
          frameReady(element.contentWindow, candidate);
          return;
        }
        // A late load from the previous document cannot finish a newer navigation.
        if (frameNavigation && !frameNavigation.ready && documentPath(candidate) !== documentPath(frame.dataset.route)) return;
        if (state.path && candidate !== state.path) {
          state.path = candidate; frame.dataset.route = candidate;
          if (tab) { tab.path = candidate; saveTabs(); }
          saveRoute(true); renderView();
        }
        frameReady(frame.contentWindow, candidate);
      } catch (error) { /* about:blank during creation */ }
      visibilityChanged();
    });
  }
  watchFrame(frame);
  restoreTabs();
  chatFrame.addEventListener('load', () => { chatReady = true; if (chatAgent) setChat(true, chatAgent); visibilityChanged(); setTimeout(deliverChatDraft, 300); });
  document.addEventListener('visibilitychange', () => { syncFrameLoading(); visibilityChanged(); if (!document.hidden) { refreshData(); readJournal(); } });
  window.addEventListener('desk.file.saved', () => scheduleRefresh());
  ['overview', 'screen-view', 'studio-view', 'journal-view'].forEach(id => {
    const element = $(id);
    element.addEventListener('animationend', event => {
      if (event.target === element) element.classList.remove('is-entering');
    });
  });

  // ---- the mascot: in the brand mark and in the middle of the overview, where it shows what an
  // agent is doing right now. With the mascot off both places keep their spark.
  const TOOL_POSE = { web_search: 'searching', web_read: 'searching', fs_read: 'searching', fs_list: 'searching', base_find: 'searching',
    agent_run: 'building', subtasks: 'building', draft_begin: 'building', ask_owner: 'asking', plan_propose: 'plan', plan_step: 'plan' };
  let heroMascot = null;
  let cheer = null;
  function drawMascot(config) {
    [['.brand-mark', 'head', false], ['.core-center', 'hello', true]].forEach(([place, pose, hero]) => {
      const holder = document.querySelector(place);
      if (!holder) return;
      holder.querySelectorAll('.mascot').forEach(old => old.remove());
      holder.classList.toggle('has-mascot', Boolean(config));
      const spark = holder.querySelector('svg.i');
      if (spark) spark.style.display = config ? 'none' : '';
      if (!config) { if (hero) heroMascot = null; return; }
      const figure = ui.mascot(pose);
      holder.append(figure);
      if (hero) heroMascot = figure;
    });
  }
  // ---- telling the owner, outside the browser, that the agent is done or waits ----------------------
  const AGENT_NOTIFY = 'agentNotify';
  function notifyAvailable() { return 'Notification' in window && window.isSecureContext; }
  function renderAgentNotify() {
    const button = $('agent-notify');
    if (!notifyAvailable()) { button.hidden = true; return; }
    const on = readLocal(AGENT_NOTIFY, false) && Notification.permission === 'granted';
    button.hidden = false;
    button.setAttribute('aria-pressed', String(on));
    button.classList.toggle('on', on);
    const title = Notification.permission === 'denied' ? ui.t('Уведомления для этой страницы запрещены в браузере') :
      on ? ui.t('Не сообщать о работе агента') : ui.t('Сообщать, когда агент закончит или будет ждать ответа');
    button.title = title;
    button.setAttribute('aria-label', title);
  }
  async function toggleAgentNotify() {
    if (!notifyAvailable()) return;
    if (readLocal(AGENT_NOTIFY, false) && Notification.permission === 'granted') {
      writeLocal(AGENT_NOTIFY, false);
    } else {
      const answer = Notification.permission === 'default' ? await Notification.requestPermission() : Notification.permission;
      writeLocal(AGENT_NOTIFY, answer === 'granted');
    }
    renderAgentNotify();
  }
  function agentNotice(event) {
    if (!notifyAvailable() || Notification.permission !== 'granted' || !readLocal(AGENT_NOTIFY, false)) return;
    if (!document.hidden && document.hasFocus()) return;
    let title = null, body = '';
    if (event.type === 'idle' && !event.more) title = ui.t('Агент закончил');
    else if (event.type === 'ask') { title = ui.t('Агент ждёт ответа'); body = event.form && event.form.title || ''; }
    else if (event.type === 'error') { title = ui.t('Агент остановился с ошибкой'); body = event.message || event.text || ''; }
    if (!title) return;
    try {
      // Every tab of the hub hears the same event: one tag keeps one notification.
      const shown = new Notification(title, { body: String(body), tag: 'axiko-agent', icon: '/ui/desk/icon-192.png' });
      shown.onclick = () => { window.focus(); setChat(true); shown.close(); };
    } catch (error) { /* a browser that shows notifications only from a service worker */ }
  }
  $('agent-notify').addEventListener('click', toggleAgentNotify);
  renderAgentNotify();

  function followAgent(event) {
    if (!heroMascot) return;
    clearTimeout(cheer);
    const show = pose => ui.mascot.pose(heroMascot, pose);
    if (event.type === 'idle') {
      // The work is done: a moment of joy, then back to the greeting.
      show('celebrating');
      cheer = setTimeout(() => show('hello'), 2600);
    } else if (event.type === 'error') show('oops');
    else if (event.type === 'ask') show('asking');
    else if (event.type === 'tool' && event.status === 'run') show(TOOL_POSE[event.name] || 'working');
    else if (event.type === 'user' || event.type === 'thought') show('thinking');
  }

  // ---- the phone's notifications shown by the computer --------------------------------------------
  // Turned on per browser in the phone's panel; the key is shared with it (see ui/phone/phone.js).
  const NOTICES_HERE = 'axiko.notices.here';
  const noticeApps = { icons: new Map() };
  const panel = { at: 0, prefs: {} };

  function unwrap(value) {
    for (let i = 0; i < 3 && typeof value === 'string'; i++) {
      // A string that is not JSON is the value itself (an icon's data address).
      try { value = JSON.parse(value); } catch (error) { return value; }
    }
    return value;
  }

  function native(method, ...args) {
    return T.rpc({ op: 'native', method, args: JSON.stringify(args) }).then(unwrap);
  }

  // What the owner arranged in the phone's panel (ui/phone/phone.js), kept on the phone.
  async function panelPrefs(maxAge) {
    if (Date.now() - panel.at > maxAge) {
      panel.at = Date.now();
      try {
        const prefs = await native('pref.get', 'phone.panel');
        panel.prefs = prefs && typeof prefs === 'object' ? prefs : {};
      } catch (error) { /* the last ones stay */ }
    }
    return panel.prefs;
  }

  // The apps the owner hid in the panel's feed are not shown here either.
  async function mutedApps() {
    const prefs = await panelPrefs(60000);
    return Array.isArray(prefs.muted) ? prefs.muted.map(entry => entry && typeof entry === 'object' ? entry.id : entry) : [];
  }

  function appIcon(packageName) {
    if (!noticeApps.icons.has(packageName)) {
      noticeApps.icons.set(packageName, T.rpc({ op: 'native', method: 'notices.icon', args: JSON.stringify([packageName]) })
        .then(unwrap).catch(() => null));
    }
    return noticeApps.icons.get(packageName);
  }

  async function showNotice(item) {
    if (!item || !item.key || !('Notification' in window) || Notification.permission !== 'granted') return;
    if (localStorage.getItem(NOTICES_HERE) !== 'on') return;
    // While the owner looks at the hub, its own feed is enough.
    if (!document.hidden && document.hasFocus()) return;
    if ((await mutedApps()).includes(item.package)) return;
    const icon = await appIcon(item.package);
    try {
      const shown = new Notification(item.title || item.app || 'Axiko', {
        body: item.title ? item.text : '',
        // Every tab of the hub hears the same event: one tag keeps one notification.
        tag: 'axiko-' + item.key,
        icon: typeof icon === 'string' ? icon : undefined
      });
      shown.onclick = () => {
        window.focus();
        openScreen('ui/phone/index.html');
        shown.close();
      };
    } catch (error) { /* a browser that shows notifications only from a service worker */ }
  }

  // ---- the phone at a glance: a status bar in the header -------------------------------------------
  // The same state the phone's panel shows, asked every few seconds while the hub is in sight; a
  // click opens the panel. Which marks are shown is chosen in the panel's settings (`bar`: hidden ids).
  const bar = { status: null, count: null, beating: false, countTimer: null };
  const BAR_SECONDS = 15;

  function barShows(id) {
    return !(Array.isArray(panel.prefs.bar) && panel.prefs.bar.includes(id));
  }
  function barMark(icon, text, kind) {
    return h('span', { class: 'bar-mark' + (kind ? ' ' + kind : '') }, ui.icon(icon), text ? h('span', { 'data-raw': '' }, text) : null);
  }
  function renderBar() {
    const node = $('phone-bar');
    const status = bar.status;
    const online = state.status && state.status.state === 'online';
    if (!status || !status.battery || !online) { node.hidden = true; return; }
    const marks = [];
    const said = [];
    const battery = status.battery;
    if (barShows('battery') && battery.level !== undefined) {
      const charging = battery.state === 'charging' || battery.state === 'full';
      marks.push(barMark(charging ? 'bolt' : 'battery', ui.t('{}%', battery.level), battery.level <= 15 && !charging ? 'low' : charging ? 'ok' : ''));
      said.push(ui.t(charging ? 'Заряд {}%, заряжается' : 'Заряд {}%', battery.level));
    }
    const network = status.network || {};
    if (barShows('network')) {
      if (network.kind === 'wifi') {
        marks.push(barMark('wifi', '', network.online ? '' : 'low'));
        said.push(network.wifi && network.wifi.name ? ui.t('Wi-Fi {}', network.wifi.name) : ui.t('Wi-Fi'));
      } else if (network.kind === 'cellular') {
        const type = network.cell && network.cell.type;
        marks.push(barMark('globe', type || '', network.online ? '' : 'low'));
        said.push(ui.t('Мобильная сеть'));
      } else if (network.kind === 'ethernet') {
        marks.push(barMark('globe', '', network.online ? '' : 'low'));
        said.push(ui.t('Кабель'));
      } else {
        marks.push(barMark('globe', ui.t('Нет сети'), 'low'));
        said.push(ui.t('Нет сети'));
      }
      if (network.online === false && network.kind !== 'none') said.push(ui.t('Без интернета'));
    }
    const sound = status.sound || {};
    if (barShows('sound')) {
      const filter = sound.dnd && sound.dnd.filter;
      if (filter && filter !== 'all') {
        marks.push(barMark('moon'));
        said.push(ui.t('Не беспокоить'));
      }
      if (sound.ringer === 'silent' || sound.ringer === 'vibrate') {
        marks.push(barMark('mute'));
        said.push(ui.t(sound.ringer === 'silent' ? 'Звук выключен' : 'Вибрация'));
      }
    }
    if (barShows('notices') && status.notices && bar.count) {
      marks.push(barMark('bell', String(bar.count)));
      said.push(ui.t('Уведомлений: {}', bar.count));
    }
    if (barShows('screen') && status.screen) {
      if (status.screen.locked) {
        marks.push(barMark('lock'));
        said.push(ui.t('Телефон заблокирован'));
      } else if (status.screen.on === false) {
        marks.push(barMark('power'));
        said.push(ui.t('Экран выключен'));
      }
    }
    node.hidden = !marks.length;
    node.replaceChildren(...marks);
    const label = said.join(' · ');
    node.title = label;
    node.setAttribute('aria-label', ui.t('Телефон: {}', label));
  }
  async function countNotices() {
    clearTimeout(bar.countTimer);
    if (!bar.status || !bar.status.notices || !barShows('notices')) { bar.count = null; renderBar(); return; }
    try {
      const prefs = panel.prefs;
      const muted = await mutedApps();
      const active = await native('notices.active');
      bar.count = (Array.isArray(active) ? active : [])
        .filter(item => !muted.includes(item.package) && (prefs.ongoing || !item.ongoing)).length;
    } catch (error) { /* the last count stays */ }
    renderBar();
  }
  function scheduleCount() {
    clearTimeout(bar.countTimer);
    bar.countTimer = setTimeout(countNotices, 800);
  }
  function applyPhone(next) {
    if (!next || !next.battery) return;
    const noticesBefore = bar.status ? bar.status.notices : null;
    bar.status = next;
    renderBar();
    if (noticesBefore !== next.notices) scheduleCount();
  }
  async function beatPhone() {
    if (document.hidden || bar.beating || !state.status || state.status.state !== 'online') return;
    bar.beating = true;
    try {
      await panelPrefs(BAR_SECONDS * 1000);
      if (['battery', 'network', 'sound', 'notices', 'screen'].some(barShows)) {
        applyPhone(await native('phone.watch', { seconds: BAR_SECONDS * 2, sensors: [] }));
      } else {
        bar.status = null;
        renderBar();
      }
    } catch (error) { /* the bar keeps what it showed */ }
    bar.beating = false;
  }
  $('phone-bar').addEventListener('click', () => openScreen('ui/phone/index.html'));
  // The panel, open in the frame, says when its settings of the bar changed.
  window.addEventListener('axiko.phone-bar', () => { panel.at = 0; beatPhone().then(countNotices); });
  document.addEventListener('visibilitychange', () => { if (!document.hidden) beatPhone(); });
  setInterval(beatPhone, BAR_SECONDS * 1000);
  T.onStatus(onStatus);
  T.onStatus(status => {
    if (status.state === 'online') beatPhone(); else renderBar();
  });
  T.subscribe(event => {
    if (!event || !event.event) return;
    fanout(event);
    if (event.event === 'notice') showNotice(event.data);
    if (event.event === 'phone') applyPhone(unwrap(event.data));
    if (event.event === 'notices') scheduleCount();
    if (['nav', 'modules', 'workspace.changed', 'desk.reconnected'].includes(event.event)) scheduleRefresh();
    if (event.event === 'tasks') refreshDataSource('tasks');
    if (event.event === 'agent' && event.data?.type === 'changes') scheduleRefresh();
    if (event.event === 'agent' && event.data) { followAgent(event.data); agentNotice(event.data); }
    if (event.event === 'mascot') ui.mascot.ready(true).then(drawMascot);
    if (event.event === 'ui.opened' && $('follow-agent').checked) {
      const path = typeof event.data === 'string' ? event.data : event.data?.path;
      if (path) openScreen(path);
    }
  });

  state.recent = readLocal('recent', []);
  state.recent = Array.isArray(state.recent) ? state.recent.filter(item => item && typeof item.path === 'string') : [];
  desk.classList.toggle('compact', readLocal('compact', false));
  const pins = readLocal('pins', DEFAULT_PINS);
  state.pins = Array.isArray(pins) ? pins.filter(item => typeof item === 'string') : DEFAULT_PINS.slice();
  setModulesOpen(readLocal('modulesOpen', true));
  setChatWidth(readLocal('chatWidth', 380), false);
  setChat(narrow.matches ? false : readLocal('chatVisible', true));
  setScreenDock(readLocal('screenDocked', false), false);
  state.nav = [
    { title: 'Домашний экран', icon: 'home', open: 'ui/home/index.html' },
    { title: 'Задачи', icon: 'list', open: 'ui/tasks/index.html' },
    { title: 'История', icon: 'history', open: 'ui/history/index.html' },
    { title: 'Настройки', icon: 'settings', open: 'ui/settings/index.html' }
  ];
  renderNav();
  restoreRoute();
  chatFrame.src = '/ui/chat/index.html';
  refreshData();
  ui.icons(document);
  ui.mascot.ready().then(drawMascot);
  // The first time the hub is opened it is shown around.
  ui.tour.offer('desk', [
    { title: 'Рабочее место на компьютере', text: 'Это то же приложение, что на телефоне, — на большом экране. Всё, что вы делаете здесь, происходит на телефоне, и наоборот.' },
    { target: '#create-prompt', title: 'С чего начать', text: 'Нажмите — и откроется чат. Скажите, что сделать или изменить, и приложение изменится.' },
    { target: '#search-open', title: 'Меню', text: 'Все разделы и модули в одном меню, с поиском. Ctrl+K открывает его с клавиатуры. Значок булавки закрепляет пункт в боковой панели.' },
    { target: '#primary-nav', title: 'Закреплённое', text: 'Разделы и модули, которые вы закрепили в меню.' },
    { target: '.sidebar-modules', title: 'Модули', text: 'Всё, что появилось в приложении по вашим просьбам или из магазина. Заголовок сворачивает список.' },
    { target: '#studio-open', title: 'Студия', text: 'Файлы приложения, просмотр экранов в размере телефона и журнал. Здесь можно править приложение руками — каждая правка сохраняется в истории.' },
    { target: '#chat-panel', title: 'Чат всегда рядом', text: 'Разговор с ассистентом идёт сбоку от экрана. «Следовать» открывает экраны, которые он проверяет, пока работает.' },
    { target: '#connection', title: 'Связь с телефоном', text: 'Хаб работает, пока приложение на телефоне открыто и оба устройства в одной сети.' },
  ], { askAt: '#chat-panel' });
})();

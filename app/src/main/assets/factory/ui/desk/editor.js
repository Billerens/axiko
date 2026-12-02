/* The studio's editor: an explorer of the workspace, documents in tabs, revision-aware saves,
   a preview beside the code with its console, search in every file, the engine's console,
   a file's history and help from the agent with the code in front of you. */
(function () {
  'use strict';
  var PREFIX = 'axiko.desk.buffer:';
  var RECENT = 'axiko.desk.recent-files';
  var SETTINGS = 'axiko.desk.studio';
  var CONSOLE_HISTORY = 'axiko.desk.console-history';
  var LANGUAGES = { js: 'JavaScript', mjs: 'JavaScript', json: 'JSON', html: 'HTML', htm: 'HTML', css: 'CSS', md: 'Markdown', txt: 'Текст', svg: 'SVG', xml: 'XML', kt: 'Kotlin', py: 'Python', sh: 'Shell' };
  // Where the empty editor offers to start: folders of the workspace and what is in them.
  var STARTS = [
    { icon: 'grid', title: 'Web-хаб', text: 'Этот интерфейс: страница, стили, студия', path: 'ui/desk/' },
    { icon: 'phone', title: 'Экраны', text: 'Чат, настройки, панель телефона и другие', path: 'ui/' },
    { icon: 'box', title: 'Модули', text: 'Установленные и созданные агентом', path: 'modules/' },
    { icon: 'book', title: 'Агент', text: 'Инструкции, память и описание библиотеки', path: 'agent/' }
  ];
  // Widths the preview can take, in CSS pixels; 0 is the whole pane.
  var SIZES = [['phone', 'Телефон', 390], ['tablet', 'Планшет', 768], ['fill', 'По ширине', 0]];

  /** A text put together here, in the interface's language (the kit translates what lands on the page by itself). */
  function said(text) {
    var ui = window.ui;
    var values = Array.prototype.slice.call(arguments, 1);
    return ui ? ui.t.apply(null, arguments) : text.replace(/\{\}/g, function () { return values.length ? String(values.shift()) : ''; });
  }
  function icon(name) {
    return window.ui && window.ui.icon ? window.ui.icon(name) : document.createElement('span');
  }
  function el(tag, attrs, children) {
    var node = document.createElement(tag);
    Object.keys(attrs || {}).forEach(function (key) {
      if (key === 'class') node.className = attrs[key];
      else if (key.indexOf('on') === 0) node.addEventListener(key.slice(2), attrs[key]);
      else if (key in node && key !== 'role') node[key] = attrs[key];
      else node.setAttribute(key, attrs[key]);
    });
    (Array.isArray(children) ? children : children == null ? [] : [children]).forEach(function (child) {
      if (child == null || child === false) return;
      node.append(child instanceof Node ? child : document.createTextNode(String(child)));
    });
    return node;
  }
  function button(text, action, className) {
    return el('button', { type: 'button', class: className || 'ae-button', onclick: action }, text);
  }
  /** A square button with an icon; its name is for screen readers and the tooltip. */
  function tool(name, label, action, className) {
    var node = el('button', { type: 'button', class: 'ae-tool' + (className ? ' ' + className : ''), onclick: action, title: label, 'aria-label': label }, icon(name));
    return node;
  }
  /** Text the page must not translate: file names, paths, the owner's code. */
  function raw(text) {
    return el('span', { 'data-raw': '' }, text);
  }
  function readJson(key, fallback) {
    try { var value = JSON.parse(localStorage.getItem(key) || 'null'); return value === null ? fallback : value; } catch (_) { return fallback; }
  }
  function writeJson(key, value) {
    try { localStorage.setItem(key, JSON.stringify(value)); } catch (_) { /* private mode */ }
  }
  function readRecovery(key) {
    return readJson(PREFIX + key, null);
  }
  function readRecent() {
    var list = readJson(RECENT, []);
    return Array.isArray(list) ? list.filter(function (item) { return item && typeof item.path === 'string'; }) : [];
  }
  function remember(path, draft) {
    var list = readRecent().filter(function (item) { return !(item.path === path && (item.draft || null) === (draft || null)); });
    list.unshift({ path: path, draft: draft || null });
    writeJson(RECENT, list.slice(0, 8));
  }
  function extension(path) {
    var name = path.split('/').pop();
    return name.indexOf('.') > 0 ? name.split('.').pop().toLowerCase() : '';
  }
  function fileIcon(path) {
    var kind = extension(path);
    if (kind === 'html' || kind === 'htm') return 'grid';
    if (kind === 'md' || kind === 'txt') return 'note';
    if (kind === 'json') return 'list';
    if (kind === 'png' || kind === 'jpg' || kind === 'jpeg' || kind === 'webp' || kind === 'svg') return 'image';
    return kind ? 'code' : 'file';
  }
  /** The screen a file belongs to: itself for a page, the folder's index.html, a module's screen. */
  function pageFor(path) {
    if (/\.html?$/i.test(path)) return path;
    var module = /^(modules\/[^/]+)\//.exec(path);
    if (module && !/\/ui\//.test(path)) return module[1] + '/ui/index.html';
    var folder = path.split('/').slice(0, -1).join('/');
    return /^(ui|modules\/[^/]+\/ui|artifacts\/[^/]+)(\/[^/]+)*$/.test(folder) && folder.split('/').length >= 2 ? folder + '/index.html' : null;
  }
  function when(time) {
    try {
      return new Date(time).toLocaleString(window.__lang || 'ru', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' });
    } catch (_) { return new Date(time).toISOString(); }
  }

  function mount(container, options) {
    var active = null, alive = true, treeTicket = 0, recoveryTimer = 0, lintTimer = 0;
    var shownKey = null;
    var rows = [], folders = new Map();
    var rpc = options.rpc;
    var toast = options.toast || function () {};
    var settings = Object.assign({ preview: false, size: 'phone', previewWidth: 440, panel: false, panelTab: 'page', panelHeight: 220 }, readJson(SETTINGS, {}));
    var hints = null;
    var allFiles = null;
    function saveSettings() { writeJson(SETTINGS, settings); }

    // ---- the explorer ----------------------------------------------------------------------------
    var tree = el('nav', { class: 'ae-tree', 'aria-label': 'Файлы приложения' });
    var filter = el('input', { type: 'search', placeholder: 'Найти в открытых папках', 'aria-label': 'Фильтр файлов' });
    var newInput = el('input', { type: 'text', spellcheck: false, autocomplete: 'off', placeholder: 'ui/new-page.html', 'aria-label': 'Путь нового файла относительно рабочей папки' });
    var newBox = el('form', { class: 'ae-new', hidden: true }, [
      el('label', { class: 'ae-field' }, [icon('file'), newInput]),
      el('p', {}, 'Enter — создать, Esc — отменить')
    ]);
    var moduleId = el('input', { type: 'text', spellcheck: false, autocomplete: 'off', placeholder: 'my-module', 'aria-label': 'Идентификатор модуля латиницей' });
    var moduleTitle = el('input', { type: 'text', autocomplete: 'off', placeholder: 'Название', 'aria-label': 'Название модуля' });
    var moduleBox = el('form', { class: 'ae-new', hidden: true }, [
      el('label', { class: 'ae-field' }, [icon('box'), moduleId]),
      el('label', { class: 'ae-field' }, [icon('edit'), moduleTitle]),
      el('p', {}, 'Экран, движок и module.json. Enter — создать, Esc — отменить'),
      el('button', { type: 'submit', hidden: true })
    ]);
    var filesPane = el('div', { class: 'ae-pane', role: 'tabpanel' }, [
      el('label', { class: 'ae-field ae-search' }, [icon('search'), filter]),
      newBox, moduleBox, tree
    ]);
    var searchInput = el('input', { type: 'search', placeholder: 'Текст во всех файлах', 'aria-label': 'Поиск во всех файлах' });
    var searchCase = el('button', { type: 'button', class: 'ae-flag', 'aria-pressed': 'false', title: said('Учитывать регистр'), 'aria-label': said('Учитывать регистр') }, raw('Aa'));
    var searchRegex = el('button', { type: 'button', class: 'ae-flag', 'aria-pressed': 'false', title: said('Регулярное выражение'), 'aria-label': said('Регулярное выражение') }, raw('.*'));
    var searchNote = el('p', { class: 'ae-tree-note ae-search-note', role: 'status' });
    var searchResults = el('div', { class: 'ae-results' });
    var searchForm = el('form', { class: 'ae-search-form' }, [el('label', { class: 'ae-field' }, [icon('search'), searchInput]), searchCase, searchRegex]);
    var searchPane = el('div', { class: 'ae-pane', role: 'tabpanel', hidden: true }, [searchForm, searchNote, searchResults]);
    var filesTab = el('button', { type: 'button', class: 'ae-side-tab', role: 'tab', onclick: function () { sideView('files'); } }, 'Файлы');
    var searchTab = el('button', { type: 'button', class: 'ae-side-tab', role: 'tab', title: said('Поиск во всех файлах (Ctrl+Shift+F)'), onclick: function () { sideView('search'); } }, 'Поиск');
    var side = el('aside', { class: 'ae-side', 'aria-label': 'Проводник' }, [
      el('div', { class: 'ae-side-head' }, [
        el('div', { class: 'ae-side-tabs', role: 'tablist' }, [filesTab, searchTab]),
        tool('plus', 'Новый файл', showNew),
        tool('box', 'Новый модуль', showNewModule),
        tool('refresh', 'Обновить дерево файлов', function () { allFiles = null; refresh(); })
      ]),
      filesPane, searchPane
    ]);

    // ---- the document ----------------------------------------------------------------------------
    var tabs = el('div', { class: 'ae-tabs', role: 'tablist', 'aria-label': 'Открытые файлы' });
    var crumbs = el('div', { class: 'ae-crumbs' });
    var stateLabel = el('span', { class: 'ae-state', role: 'status' });
    var findTool = tool('search', 'Найти в файле (Ctrl+F)', openFind);
    var historyTool = tool('history', 'История файла', openHistory);
    var askTool = tool('spark', 'Спросить агента о коде', function () { askMenu(askTool); });
    var reloadTool = tool('undo', 'Перечитать с телефона', reloadActive);
    var splitTool = tool('dock', 'Предпросмотр рядом с кодом', function () { setPreview(!settings.preview); }, 'ae-split');
    var previewTool = tool('eye', 'Открыть экран', function () {
      var doc = selected(); if (doc) options.open((doc.draft ? '~' + doc.draft + '/' : '') + doc.path);
    });
    var saveButton = el('button', { type: 'button', class: 'ae-save', onclick: saveActive }, [icon('check'), el('span', {}, 'Сохранить')]);
    var bar = el('div', { class: 'ae-bar' }, [
      tool('grid', 'Показать или скрыть проводник', function () { root.classList.toggle(narrow() ? 'ae-tree-open' : 'ae-tree-closed'); }, 'ae-side-toggle'),
      crumbs, stateLabel,
      el('div', { class: 'ae-bar-tools' }, [findTool, historyTool, askTool, reloadTool, splitTool, previewTool, saveButton])
    ]);
    var trouble = el('div', { class: 'ae-trouble', role: 'alert', hidden: true });
    var findInput = el('input', { type: 'search', placeholder: 'Текст в файле', 'aria-label': 'Поиск в файле' });
    var findCount = el('span', { class: 'ae-find-count' });
    var findBar = el('div', { class: 'ae-find', hidden: true }, [
      el('label', { class: 'ae-field' }, [icon('search'), findInput]), findCount,
      tool('down', 'Предыдущее совпадение (Shift+Enter)', function () { find(-1); }, 'ae-up'),
      tool('down', 'Следующее совпадение (Enter)', function () { find(1); }),
      tool('close', 'Закрыть поиск', closeFind)
    ]);
    var surface = el('div', { class: 'ae-code', 'data-raw': '' });
    var empty = el('div', { class: 'ae-empty' });
    var buffer = el('div', { class: 'ae-buffer' }, [surface, empty]);

    // ---- the preview beside the code ---------------------------------------------------------------
    var previewFrame = el('iframe', { class: 'ae-preview-frame', title: said('Предпросмотр экрана') });
    var previewStage = el('div', { class: 'ae-preview-stage' }, previewFrame);
    var previewName = el('span', { class: 'ae-preview-name', 'data-raw': '' });
    var sizeChips = SIZES.map(function (size) {
      return el('button', { type: 'button', class: 'ae-chip', 'data-size': size[0], 'aria-pressed': 'false', onclick: function () { settings.size = size[0]; saveSettings(); sizePreview(); } }, size[1]);
    });
    var previewDivider = el('div', { class: 'ae-divider', role: 'separator', tabindex: '0', 'aria-orientation': 'vertical', 'aria-label': said('Ширина предпросмотра') });
    var preview = el('section', { class: 'ae-preview', 'aria-label': said('Предпросмотр') }, [
      el('div', { class: 'ae-preview-head' }, [
        previewName,
        tool('refresh', 'Перезагрузить предпросмотр', reloadPreview),
        tool('right', 'Открыть в рабочей области', function () { if (previewPage) options.open((previewPage.draft ? '~' + previewPage.draft + '/' : '') + previewPage.path); }),
        tool('close', 'Закрыть предпросмотр', function () { setPreview(false); }),
        el('div', { class: 'ae-chips', role: 'group', 'aria-label': said('Ширина экрана') }, sizeChips)
      ]),
      previewStage
    ]);
    var work = el('div', { class: 'ae-work' }, [buffer, previewDivider, preview]);
    var previewPage = null;

    // ---- the panel under the code: the page's console and the engine's --------------------------------
    var pageLog = el('div', { class: 'ae-log', role: 'log', 'aria-label': said('Консоль страницы') });
    var engineLog = el('div', { class: 'ae-log', role: 'log', 'aria-label': said('Ответы движка') });
    var engineInput = el('textarea', { class: 'ae-eval', rows: 1, spellcheck: false, placeholder: 'android.os.Build.MODEL', 'aria-label': said('Код для движка телефона'), 'data-raw': '' });
    var engineForm = el('form', { class: 'ae-eval-form' }, [
      el('span', { class: 'ae-prompt', 'aria-hidden': 'true' }, '›'), engineInput,
      el('button', { type: 'submit', class: 'ae-button' }, 'Выполнить')
    ]);
    var pageCount = el('span', { class: 'ae-count' });
    var pageTab = el('button', { type: 'button', class: 'ae-panel-tab', role: 'tab', onclick: function () { panelTab('page'); } }, [el('span', {}, 'Консоль страницы'), pageCount]);
    var engineTab = el('button', { type: 'button', class: 'ae-panel-tab', role: 'tab', onclick: function () { panelTab('engine'); } }, 'Движок');
    var pageBody = el('div', { class: 'ae-panel-body', role: 'tabpanel' }, pageLog);
    var engineBody = el('div', { class: 'ae-panel-body', role: 'tabpanel' }, [engineLog, engineForm]);
    var panelDivider = el('div', { class: 'ae-divider ae-divider-row', role: 'separator', tabindex: '0', 'aria-orientation': 'horizontal', 'aria-label': said('Высота панели консоли') });
    var panel = el('section', { class: 'ae-panel', 'aria-label': said('Консоль') }, [
      el('div', { class: 'ae-panel-head' }, [
        el('div', { class: 'ae-panel-tabs', role: 'tablist' }, [pageTab, engineTab]),
        el('span', { class: 'ae-grow' }),
        tool('trash', 'Очистить', clearPanel),
        tool('close', 'Скрыть консоль (Ctrl+J)', function () { setPanel(false); })
      ]),
      pageBody, engineBody
    ]);

    var where = el('span', {});
    var size = el('span', {});
    var language = el('span', {});
    var problemsButton = el('button', { type: 'button', class: 'ae-problems', hidden: true, onclick: firstProblem });
    var consoleButton = el('button', { type: 'button', class: 'ae-status-button', title: said('Консоль (Ctrl+J)'), onclick: function () { setPanel(!settings.panel); } }, [icon('terminal'), el('span', {}, 'Консоль')]);
    var hint = el('span', { class: 'ae-hint' }, 'Ctrl+P — файл, Ctrl+S — сохранить');
    var footer = el('footer', { class: 'ae-status' }, [where, size, problemsButton, el('span', { class: 'ae-grow' }), language, hint, consoleButton]);
    var main = el('div', { class: 'ae-main' }, [tabs, bar, trouble, findBar, work, panelDivider, panel, footer]);
    var root = el('section', { class: 'axiko-editor', 'aria-label': 'Редактор файлов' }, [side, main]);
    container.replaceChildren(root);
    var code = AxikoCodeMirror.create(surface, {
      attributes: { 'aria-label': said('Код файла'), 'aria-description': said('Tab — отступ, Esc и затем Tab — перейти к панели редактора') },
      say: said,
      hints: function (context, kind) { return hints ? hints(context, kind) : null; },
      change: function (text) {
        var doc = selected(); if (!doc) return;
        doc.recovered = false; store.update(doc, text);
        clearTimeout(lintTimer); lintTimer = setTimeout(showProblems, 900);
      },
      cursor: function () { updateLines(); }
    });

    var store = AxikoEditorModel.create(rpc, {
      changed: function (doc) {
        if (!alive) return;
        renderTabs();
        if (active === doc.key) renderDocument();
        clearTimeout(recoveryTimer);
        recoveryTimer = setTimeout(persistAll, 200);
      },
      saved: function (doc) {
        window.dispatchEvent(new CustomEvent('desk.file.saved', { detail: { path: doc.path, draft: doc.draft } }));
      }
    });
    function selected() { return store.docs.get(active); }
    function persistAll() {
      store.docs.forEach(function (doc) {
        if (doc.loading || (doc.error && doc.revision === null && !doc.isNew)) return;
        try {
          if (!store.dirty(doc)) localStorage.removeItem(PREFIX + doc.key);
          else localStorage.setItem(PREFIX + doc.key, JSON.stringify({ text: doc.text, revision: doc.revision, at: Date.now() }));
        } catch (_) { if (doc.key === active) toast(said('Браузер не смог сохранить резервную копию текста')); }
      });
    }

    // ---- drawing -----------------------------------------------------------------------------------
    function renderEmpty() {
      var recent = readRecent();
      empty.replaceChildren.apply(empty, [
        el('div', { class: 'ae-empty-head' }, [
          el('span', { class: 'ae-empty-mark' }, icon('code')),
          el('strong', {}, 'Здесь можно менять Axiko'),
          el('p', {}, 'Откройте файл в проводнике или начните отсюда. Правки остаются во вкладках, пока вы их не сохраните.')
        ]),
        el('div', { class: 'ae-starts' }, STARTS.map(function (start) {
          return el('button', { type: 'button', class: 'ae-start', onclick: function () { reveal(start.path); } }, [
            el('span', { class: 'ae-start-mark' }, icon(start.icon)),
            el('span', { class: 'ae-start-copy' }, [el('strong', {}, start.title), el('small', {}, start.text)]),
            el('code', { 'data-raw': '' }, start.path)
          ]);
        }).concat([
          el('button', { type: 'button', class: 'ae-start', onclick: showNewModule }, [
            el('span', { class: 'ae-start-mark' }, icon('plus')),
            el('span', { class: 'ae-start-copy' }, [el('strong', {}, 'Новый модуль'), el('small', {}, 'Экран, движок и module.json по образцу')]),
            el('code', { 'data-raw': '' }, 'modules/')
          ])
        ])),
        recent.length ? el('div', { class: 'ae-recent' }, [
          el('h3', {}, 'Недавние файлы'),
          el('div', { class: 'ae-recent-list' }, recent.slice(0, 6).map(function (item) {
            return el('button', { type: 'button', class: 'ae-recent-item', title: item.path, onclick: function () { openFile(item.path, item.draft ? { draft: item.draft } : undefined); } }, [
              icon(fileIcon(item.path)),
              raw(item.path.split('/').pop()),
              el('small', { 'data-raw': '' }, (item.draft ? '~' + item.draft + ' / ' : '') + item.path.split('/').slice(0, -1).join('/'))
            ]);
          }))
        ]) : null
      ].filter(Boolean));
    }
    function renderTabs() {
      tabs.replaceChildren();
      tabs.hidden = !store.docs.size;
      store.docs.forEach(function (doc) {
        var on = active === doc.key;
        var open = el('button', { type: 'button', class: 'ae-tab-label', role: 'tab', 'aria-selected': String(on), title: doc.key, onclick: function () {
          active = doc.key; renderTabs(); renderDocument(); markTree(); followPreview();
        } }, [icon(fileIcon(doc.path)), raw(doc.path.split('/').pop())]);
        var dirty = store.dirty(doc);
        var close = el('button', { type: 'button', class: 'ae-tab-close' + (dirty ? ' dirty' : ''), title: said('Закрыть {}', doc.path), 'aria-label': said('Закрыть {}', doc.path), onclick: function () { closeDoc(doc); } }, icon('close'));
        tabs.append(el('div', { class: 'ae-tab' + (on ? ' on' : '') }, [open, close]));
      });
      var current = tabs.querySelector('.ae-tab.on');
      if (current) current.scrollIntoView({ block: 'nearest', inline: 'nearest' });
    }
    function renderCrumbs(doc) {
      crumbs.replaceChildren();
      if (!doc) return;
      if (doc.draft) crumbs.append(el('span', { class: 'ae-draft' }, said('Черновик {}', doc.draft)));
      var parts = doc.path.split('/');
      parts.forEach(function (part, index) {
        if (index) crumbs.append(el('span', { class: 'ae-sep', 'aria-hidden': 'true' }, '/'));
        var last = index === parts.length - 1;
        if (last) crumbs.append(el('span', { class: 'ae-crumb on', 'data-raw': '' }, part));
        else {
          var folder = parts.slice(0, index + 1).join('/') + '/';
          crumbs.append(el('button', { type: 'button', class: 'ae-crumb', 'data-raw': '', title: folder, onclick: function () { reveal(folder); } }, part));
        }
      });
    }
    function renderDocument() {
      var doc = selected();
      renderCrumbs(doc);
      if (!doc) {
        code.disabled = true; code.open(null, '', ''); empty.hidden = false; renderEmpty(); shownKey = null;
        bar.classList.add('ae-idle');
        stateLabel.textContent = ''; stateLabel.dataset.state = '';
        saveButton.disabled = previewTool.disabled = reloadTool.disabled = findTool.disabled = historyTool.disabled = askTool.disabled = true;
        trouble.hidden = true; closeFind(); updateLines(); showProblems(); return;
      }
      bar.classList.remove('ae-idle');
      empty.hidden = true;
      if (shownKey !== doc.key) {
        // Another document: its own text from the top, not the last one's scroll.
        shownKey = doc.key;
        code.open(doc.key, doc.text, extension(doc.path));
        clearTimeout(lintTimer); lintTimer = setTimeout(showProblems, 300);
      } else if (code.value !== doc.text) {
        code.replace(doc.text);
      }
      code.disabled = doc.loading || !!(doc.error && doc.revision === null && !doc.isNew);
      saveButton.disabled = doc.loading || doc.saving || (!store.dirty(doc)) || code.disabled;
      saveButton.lastChild.textContent = doc.saving ? said('Сохраняется…') : said('Сохранить');
      previewTool.disabled = !/\.html?$/i.test(doc.path) || doc.isNew;
      reloadTool.disabled = doc.loading || doc.saving || doc.isNew;
      findTool.disabled = askTool.disabled = code.disabled;
      historyTool.disabled = doc.loading || !!doc.draft;
      stateLabel.textContent = doc.loading ? said('Загрузка…') : doc.saving ? said('Сохраняется…') :
        doc.error ? said('Не сохранено') : doc.recovered ? said('Восстановлены правки') : doc.isNew ? said('Новый файл') :
        store.dirty(doc) ? said('Есть изменения') : said('Сохранено');
      stateLabel.dataset.state = doc.error ? 'error' : doc.loading || doc.saving ? 'busy' : store.dirty(doc) || doc.isNew ? 'dirty' : 'saved';
      trouble.replaceChildren();
      trouble.hidden = !doc.error;
      if (doc.error) {
        trouble.append(icon('info'), el('span', { class: 'ae-grow' }, doc.error.message || String(doc.error)));
        if (doc.error.code === 'conflict') trouble.append(button('Сравнить версии', function () { compare(doc); }));
        else trouble.append(button('Повторить загрузку', reloadActive));
      }
      updateLines();
    }
    function updateLines() {
      var doc = selected();
      if (!doc) {
        where.textContent = said('Файлы из рабочей папки Axiko');
        size.textContent = ''; language.textContent = '';
        return;
      }
      var at = code.position();
      where.textContent = said('Строка {}, столбец {}', at.line, at.column);
      size.textContent = said('{} символов', code.length.toLocaleString(window.__lang || 'ru'));
      language.textContent = said(LANGUAGES[extension(doc.path)] || 'Текст');
    }
    function showProblems() {
      var doc = selected();
      var found = doc && !code.disabled ? code.problems() : [];
      problemsButton.hidden = !found.length;
      problemsButton.replaceChildren(icon('info'), el('span', {}, said('Синтаксис: строка {}', found.length ? found[0].line : 0)));
      problemsButton.title = found.length > 1 ? said('Ещё мест с ошибками: {}', found.length - 1) : said('Перейти к ошибке');
    }
    function firstProblem() {
      var found = code.problems();
      if (found.length) goTo(found[0].line, found[0].column);
    }
    function goTo(line, column) {
      var start = code.lineStart(line);
      var end = code.value.indexOf('\n', start);
      if (end < 0) end = code.length;
      var at = Math.min(start + Math.max(0, (column || 1) - 1), end);
      code.select(at, at);
      code.focus();
      updateLines();
    }

    // ---- the explorer's work --------------------------------------------------------------------
    function depthOf(path) {
      return path.replace(/\/$/, '').split('/').length - 1;
    }
    async function list(path, into, ticket) {
      into.replaceChildren(el('span', { class: 'ae-tree-note', style: '--depth: ' + depthOf(path + 'x') }, 'Загрузка…'));
      try {
        var names = await rpc({ op: 'eval', draft: null, code: 'require("lib/axiko").files.list(' + JSON.stringify(path) + ')' });
        if (!alive || ticket !== treeTicket) return;
        names = names.slice().sort(function (a, b) { return Number(b.endsWith('/')) - Number(a.endsWith('/')) || a.localeCompare(b, 'ru'); });
        into.replaceChildren();
        names.forEach(function (name) {
          var isFolder = name.endsWith('/'), full = path + name;
          var row = el('button', { type: 'button', class: 'ae-row' + (isFolder ? ' ae-folder' : ''), title: full, style: '--depth: ' + depthOf(full), onclick: function () {
            if (isFolder) toggle(full); else openFile(full);
          } }, [
            el('span', { class: 'ae-chevron' }, isFolder ? icon('right') : null),
            icon(isFolder ? 'folder' : fileIcon(full)),
            raw(isFolder ? name.slice(0, -1) : name)
          ]);
          row.dataset.path = full;
          if (isFolder) row.setAttribute('aria-expanded', 'false');
          var box = el('div', { class: 'ae-branch', hidden: true });
          rows.push({ row: row, path: full });
          into.append(row);
          if (isFolder) { into.append(box); folders.set(full, { row: row, box: box, loaded: false }); }
        });
        if (!names.length) into.append(el('span', { class: 'ae-tree-note', style: '--depth: ' + depthOf(path + 'x') }, 'Папка пуста'));
        filterTree();
        markTree();
      } catch (error) {
        if (!alive || ticket !== treeTicket) return;
        into.replaceChildren(el('p', { class: 'ae-tree-note' }, error.message), button('Повторить', function () { list(path, into, ticket); }));
      }
    }
    async function toggle(path, open) {
      var folder = folders.get(path); if (!folder) return;
      var show = open === undefined ? folder.box.hidden : open;
      folder.box.hidden = !show;
      folder.row.setAttribute('aria-expanded', String(show));
      if (show && !folder.loaded) {
        folder.loaded = true;
        await list(path, folder.box, treeTicket);
      }
    }
    /** Opens every folder down to the path and shows it in the explorer. */
    async function reveal(path) {
      root.classList.remove('ae-tree-closed');
      if (narrow()) root.classList.add('ae-tree-open');
      sideView('files');
      var parts = path.replace(/\/$/, '').split('/');
      for (var i = 1; i <= parts.length; i++) {
        var folder = parts.slice(0, i).join('/') + '/';
        if (!folders.has(folder)) break;
        await toggle(folder, true);
      }
      var row = rows.find(function (item) { return item.path === path; });
      if (row) { row.row.scrollIntoView({ block: 'nearest' }); row.row.focus(); }
    }
    function markTree() {
      var doc = selected();
      rows.forEach(function (item) {
        var on = !!doc && !doc.draft && item.path === doc.path;
        item.row.classList.toggle('on', on);
        if (on) item.row.setAttribute('aria-current', 'true'); else item.row.removeAttribute('aria-current');
      });
    }
    function filterTree() {
      var query = filter.value.trim().toLowerCase();
      rows.forEach(function (item) { item.row.hidden = !!query && !item.path.toLowerCase().includes(query) && !item.row.classList.contains('ae-folder'); });
    }
    async function refresh() {
      treeTicket++; rows = []; folders.clear();
      await list('', tree, treeTicket);
    }
    function narrow() { return window.matchMedia('(max-width: 700px)').matches; }
    function openSide() {
      root.classList.remove('ae-tree-closed');
      if (narrow()) root.classList.add('ae-tree-open');
    }
    function showNew() {
      openSide(); sideView('files');
      moduleBox.hidden = true;
      newBox.hidden = false;
      var doc = selected();
      newInput.value = doc ? doc.path.split('/').slice(0, -1).join('/') + '/' : 'ui/';
      newInput.focus();
      newInput.setSelectionRange(newInput.value.length, newInput.value.length);
    }
    function showNewModule() {
      openSide(); sideView('files');
      newBox.hidden = true;
      moduleBox.hidden = false;
      moduleId.value = ''; moduleTitle.value = '';
      moduleId.focus();
    }
    function sideView(view) {
      var search = view === 'search';
      filesPane.hidden = search; searchPane.hidden = !search;
      filesTab.classList.toggle('on', !search); searchTab.classList.toggle('on', search);
      filesTab.setAttribute('aria-selected', String(!search)); searchTab.setAttribute('aria-selected', String(search));
      if (search) {
        openSide();
        var picked = code.disabled ? '' : code.selected;
        if (picked && picked.indexOf('\n') < 0) searchInput.value = picked;
        searchInput.focus(); searchInput.select();
      }
    }

    // ---- search in every file ----------------------------------------------------------------------
    var searchTicket = 0;
    async function searchAll() {
      var query = searchInput.value;
      var ticket = ++searchTicket;
      searchResults.replaceChildren();
      if (!query.trim()) { searchNote.textContent = ''; return; }
      var flags = { caseSensitive: searchCase.getAttribute('aria-pressed') === 'true', regex: searchRegex.getAttribute('aria-pressed') === 'true' };
      if (flags.regex) {
        try { new RegExp(query); } catch (error) { searchNote.textContent = said('Выражение не разобрано: {}', error.message); return; }
      }
      searchNote.textContent = said('Ищу на телефоне…');
      try {
        var found = await rpc({ op: 'eval', draft: null, code: AxikoStudio.searchCode(query, flags) }, { timeoutMs: 120000 });
        if (!alive || ticket !== searchTicket) return;
        searchNote.textContent = !found.hits.length ? said('Ничего не найдено. Просмотрено файлов: {}', found.scanned) :
          found.more ? said('Показаны первые совпадения: {}, файлов: {}', found.hits.length, found.files) : said('Совпадений: {}, файлов: {}', found.hits.length, found.files);
        var byFile = new Map();
        found.hits.forEach(function (hit) {
          if (!byFile.has(hit.path)) byFile.set(hit.path, []);
          byFile.get(hit.path).push(hit);
        });
        byFile.forEach(function (hits, path) {
          var group = el('div', { class: 'ae-result-group' }, [
            el('button', { type: 'button', class: 'ae-result-file', title: path, onclick: function () { openFile(path); } }, [
              icon(fileIcon(path)), raw(path.split('/').pop()), el('small', { 'data-raw': '' }, path.split('/').slice(0, -1).join('/')), el('span', { class: 'ae-count' }, String(hits.length))
            ])
          ]);
          hits.forEach(function (hit) {
            var line = hit.text, at = Math.max(0, line.toLowerCase().indexOf(flags.regex ? '' : query.toLowerCase()));
            var text = el('span', { class: 'ae-result-text', 'data-raw': '' });
            if (!flags.regex && at >= 0 && line.toLowerCase().indexOf(query.toLowerCase()) >= 0) {
              text.append(line.slice(0, at).replace(/^\s+/, ''), el('mark', {}, line.slice(at, at + query.length)), line.slice(at + query.length));
            } else text.textContent = line.trim();
            group.append(el('button', { type: 'button', class: 'ae-result', title: said('Строка {}', hit.line), onclick: function () {
              openFile(path).then(function () { goTo(hit.line, hit.column); });
            } }, [el('span', { class: 'ae-result-line' }, String(hit.line)), text]));
          });
          searchResults.append(group);
        });
      } catch (error) {
        if (ticket === searchTicket) searchNote.textContent = error.message;
      }
    }

    // ---- going to a file or a line -------------------------------------------------------------------
    async function filesList() {
      if (allFiles) return allFiles;
      allFiles = rpc({ op: 'eval', draft: null, code: AxikoStudio.listCode('') }, { timeoutMs: 60000 }).catch(function (error) { allFiles = null; throw error; });
      return allFiles;
    }
    function score(path, query) {
      var name = path.split('/').pop().toLowerCase(), full = path.toLowerCase();
      if (name === query) return 0;
      if (name.indexOf(query) === 0) return 1;
      if (name.indexOf(query) > 0) return 2;
      if (full.indexOf(query) >= 0) return 3;
      var at = 0;
      for (var i = 0; i < query.length; i++) {
        at = full.indexOf(query[i], at);
        if (at < 0) return -1;
        at++;
      }
      return 4;
    }
    function quickOpen(start) {
      var dialog = el('dialog', { class: 'ae-quick', 'aria-label': said('Перейти к файлу или строке') });
      var input = el('input', { type: 'text', spellcheck: false, autocomplete: 'off', placeholder: said('Имя файла, или : и номер строки'), 'aria-label': said('Имя файла, или : и номер строки'), 'data-raw': '' });
      var listBox = el('div', { class: 'ae-quick-list', role: 'listbox' });
      var note = el('p', { class: 'ae-quick-note', role: 'status' });
      var items = [], index = 0, files = [];
      dialog.append(el('label', { class: 'ae-field' }, [icon('search'), input]), note, listBox);
      function close() { dialog.close(); dialog.remove(); }
      function pick(item) {
        close();
        if (!item) return;
        if (item.line) goTo(item.line, 1); else openFile(item.path);
      }
      function draw() {
        var query = input.value.trim();
        listBox.replaceChildren(); items = []; index = 0;
        var line = /^:(\d+)$/.exec(query);
        if (query.charAt(0) === ':') {
          note.textContent = selected() ? (line ? said('Строка {} в {}', line[1], selected().path.split('/').pop()) : said('Номер строки')) : said('Сначала откройте файл');
          if (line && selected()) items = [{ line: Number(line[1]) }];
          return;
        }
        var lower = query.toLowerCase();
        var recent = readRecent().map(function (item) { return item.path; });
        var ranked = !lower ? recent.concat(files.filter(function (path) { return recent.indexOf(path) < 0; })).slice(0, 50) :
          files.map(function (path) { return { path: path, rank: score(path, lower) }; })
            .filter(function (item) { return item.rank >= 0; })
            .sort(function (a, b) { return a.rank - b.rank || a.path.length - b.path.length; })
            .slice(0, 50).map(function (item) { return item.path; });
        note.textContent = files.length || recent.length ? (ranked.length ? '' : said('Нет такого файла')) : said('Загружаю список файлов…');
        ranked.forEach(function (path, at) {
          var row = el('button', { type: 'button', class: 'ae-quick-item', role: 'option', 'aria-selected': String(at === 0), onclick: function () { pick({ path: path }); } }, [
            icon(fileIcon(path)), raw(path.split('/').pop()), el('small', { 'data-raw': '' }, path.split('/').slice(0, -1).join('/'))
          ]);
          items.push({ path: path, row: row });
          listBox.append(row);
        });
      }
      function move(step) {
        if (!items.length || !items[0].row) return;
        items[index].row.setAttribute('aria-selected', 'false');
        index = (index + step + items.length) % items.length;
        items[index].row.setAttribute('aria-selected', 'true');
        items[index].row.scrollIntoView({ block: 'nearest' });
      }
      input.addEventListener('input', draw);
      input.addEventListener('keydown', function (event) {
        if (event.key === 'ArrowDown') { event.preventDefault(); move(1); }
        if (event.key === 'ArrowUp') { event.preventDefault(); move(-1); }
        if (event.key === 'Enter') { event.preventDefault(); pick(items[index]); }
      });
      dialog.addEventListener('cancel', function () { dialog.remove(); });
      dialog.addEventListener('click', function (event) { if (event.target === dialog) close(); });
      document.body.append(dialog);
      dialog.showModal();
      input.value = start || '';
      draw();
      input.focus();
      if (!start) filesList().then(function (list) { files = list; if (dialog.isConnected) draw(); }).catch(function (error) { note.textContent = error.message; });
    }

    // ---- documents ---------------------------------------------------------------------------------
    async function openFile(path, settingsOfFile) {
      var a;
      try { a = store.address(path, settingsOfFile && settingsOfFile.draft); } catch (error) { toast(error.message); return; }
      active = a.key;
      root.classList.remove('ae-tree-open');
      var wasOpen = store.docs.has(a.key);
      var promise = store.open(path, settingsOfFile);
      renderTabs(); renderDocument(); markTree();
      var doc = await promise;
      if (!alive || store.docs.get(doc.key) !== doc) return;
      if (!wasOpen && !doc.error) {
        var local = readRecovery(doc.key);
        if (local && typeof local.text === 'string' && local.text !== doc.saved) {
          store.update(doc, local.text);
          doc.recovered = true;
          if (local.revision !== doc.revision) {
            doc.error = Object.assign(new Error(said('На телефоне уже другая версия. Сравните её с восстановленным текстом.')), { code: 'conflict' });
          }
        }
      }
      if (!doc.error || doc.revision !== null) remember(doc.path, doc.draft);
      renderTabs();
      if (active === doc.key) {
        renderDocument(); code.focus();
        if (settingsOfFile && settingsOfFile.line) goTo(settingsOfFile.line, settingsOfFile.column);
        followPreview();
      }
      return doc;
    }
    async function saveActive() {
      var doc = selected(); if (!doc) return;
      if (doc.error && doc.error.code === 'conflict') return compare(doc);
      var problems = code.problems();
      if (problems.length && !window.confirm(said('Синтаксическая ошибка в строке {}. Сохранить всё равно?', problems[0].line))) {
        goTo(problems[0].line, problems[0].column);
        return;
      }
      try { await store.save(doc); doc.recovered = false; persistAll(); renderTabs(); renderDocument(); }
      catch (error) { toast(error.message); }
    }
    async function reloadActive() {
      var doc = selected(); if (!doc) return;
      if (store.dirty(doc) && !window.confirm(said('Загрузить версию с телефона и отбросить несохранённые правки в {}?', doc.path))) return;
      try { doc.recovered = false; await store.reload(doc); persistAll(); }
      catch (error) { toast(error.message); }
    }
    function closeDoc(doc) {
      if (doc.saving) { toast(said('Дождитесь завершения сохранения')); return; }
      if (store.dirty(doc) && !window.confirm(said('Закрыть {} без сохранения?', doc.path))) return;
      // A pending/failed read has not offered the stored recovery text to the user yet.
      // Closing that tab must not silently discard an earlier editing session.
      var unreadRecovery = doc.loading || !!(doc.error && doc.revision === null && !doc.isNew);
      store.close(doc);
      code.forget(doc.key);
      if (!unreadRecovery) {
        try { localStorage.removeItem(PREFIX + doc.key); } catch (_) {}
      }
      if (active === doc.key) active = Array.from(store.docs.keys()).pop() || null;
      renderTabs(); renderDocument(); markTree();
    }
    async function compare(doc) {
      var remote;
      try { remote = await store.remote(doc); } catch (error) { toast(error.message); return; }
      var dialog = el('dialog', { class: 'ae-compare' });
      var body = el('div', { class: 'ae-compare-grid' }, [
        el('label', {}, [el('span', {}, 'На телефоне'), el('textarea', { readOnly: true, value: remote.text, 'aria-label': 'Версия на телефоне', 'data-raw': '' })]),
        el('label', {}, [el('span', {}, 'Ваши правки'), el('textarea', { readOnly: true, value: doc.text, 'aria-label': 'Ваши правки', 'data-raw': '' })])
      ]);
      var finish = function () { dialog.close(); dialog.remove(); };
      dialog.append(el('h2', {}, said('Файл изменился: {}', doc.path)), el('p', {}, 'Выберите версию или закройте сравнение, чтобы объединить правки вручную.'), body,
        el('div', { class: 'ae-compare-actions' }, [
          button('Вернуться к редактированию', finish),
          el('span', { class: 'ae-grow' }),
          button('Оставить версию телефона', function () { store.adopt(doc, remote, false); doc.recovered = false; persistAll(); finish(); }),
          button('Сохранить мои правки', async function () {
            try { store.adopt(doc, remote, true); await store.save(doc); doc.recovered = false; persistAll(); finish(); }
            catch (error) { toast(error.message); finish(); }
          }, 'ae-button ae-primary')
        ]));
      dialog.addEventListener('cancel', function () { dialog.remove(); });
      document.body.append(dialog); dialog.showModal();
    }

    // ---- a file through time ---------------------------------------------------------------------------
    async function openHistory() {
      var doc = selected(); if (!doc || doc.draft) return;
      var dialog = el('dialog', { class: 'ae-compare ae-history' });
      var versions = el('div', { class: 'ae-versions', role: 'listbox', 'aria-label': said('Версии файла') });
      var view = el('div', { class: 'ae-history-view' });
      var restore = button('Вернуть в редактор', null, 'ae-button ae-primary');
      var note = el('p', { class: 'ae-history-note' });
      var chosen = null;
      var finish = function () { dialog.close(); dialog.remove(); };
      dialog.append(
        el('div', { class: 'ae-dialog-head' }, [el('h2', {}, said('История: {}', doc.path)), tool('close', 'Закрыть', finish)]),
        el('div', { class: 'ae-history-grid' }, [versions, view]),
        el('div', { class: 'ae-compare-actions' }, [note, el('span', { class: 'ae-grow' }), button('Закрыть', finish), restore]));
      dialog.addEventListener('cancel', function () { dialog.remove(); });
      document.body.append(dialog); dialog.showModal();
      restore.disabled = true;
      restore.addEventListener('click', function () {
        if (!chosen || chosen.text === undefined || code.disabled) return;
        code.change(0, code.length, chosen.text);
        finish();
        toast(said('Версия в редакторе. Сохраните, чтобы она стала рабочей.'));
      });
      async function show(item, row) {
        Array.prototype.forEach.call(versions.children, function (child) { child.setAttribute('aria-selected', String(child === row)); });
        chosen = item; restore.disabled = true;
        view.replaceChildren(el('p', { class: 'ae-tree-note' }, 'Загрузка…'));
        try {
          if (item.text === undefined) item.text = await item.load();
          if (chosen !== item) return;
          if (item.text === null) { view.replaceChildren(el('p', { class: 'ae-tree-note' }, 'В этой версии файла не было')); return; }
          view.replaceChildren(AxikoStudio.diffView(item.text, code.value));
          var same = item.text.replace(/\r\n/g, '\n') === code.value;
          note.textContent = same ? said('Совпадает с текстом в редакторе') : '';
          restore.disabled = same;
        } catch (error) {
          if (chosen === item) view.replaceChildren(el('p', { class: 'ae-tree-note' }, error.message));
        }
      }
      var items = [];
      if (store.dirty(doc)) items.push({ title: said('Сохранённая версия'), note: said('на телефоне сейчас'), text: doc.saved });
      try {
        var list = await rpc({ op: 'native', method: 'snap.versions', args: JSON.stringify([doc.path]) });
        (list || []).forEach(function (version) {
          items.push({ title: when(version.time), note: version.label || '', load: function () {
            return rpc({ op: 'native', method: 'snap.file', args: JSON.stringify([version.id, doc.path]) });
          } });
        });
      } catch (error) { note.textContent = error.message; }
      items.push({ title: said('Заводская версия'), note: said('как пришла с приложением'), load: function () {
        return rpc({ op: 'native', method: 'files.factory', args: JSON.stringify([doc.path]) });
      } });
      items.forEach(function (item) {
        var row = el('button', { type: 'button', class: 'ae-version', role: 'option', 'aria-selected': 'false', onclick: function () { show(item, row); } }, [
          el('strong', {}, item.title), item.note ? el('small', {}, item.note) : null
        ]);
        versions.append(row);
      });
      if (items.length === 1) versions.append(el('p', { class: 'ae-tree-note' }, 'Снимков с этим файлом пока нет'));
      show(items[0], versions.firstChild);
    }

    // ---- the agent, with the code in front of it ----------------------------------------------------------
    function fragment() {
      var doc = selected(); if (!doc) return null;
      var from = code.selectionStart, to = code.selectionEnd;
      if (from === to) { from = 0; to = code.length; }
      return { doc: doc, from: from, to: to, text: code.value.slice(from, to), first: code.lineOf(from), last: code.lineOf(Math.max(from, to - 1)), whole: from === 0 && to === code.length };
    }
    function fence(path, text) {
      var kind = extension(path) || 'text';
      var ticks = /```/.test(text) ? '````' : '```';
      return ticks + kind + '\n' + text + '\n' + ticks;
    }
    function askMenu(anchor) {
      var part = fragment(); if (!part) return;
      menu(anchor, [
        [part.whole ? 'Объяснить файл' : 'Объяснить выделенное', 'Агент ответит в чате', function () { explain(part); }],
        [part.whole ? 'Изменить файл' : 'Изменить выделенное', 'Правку можно проверить до применения', function () { changeWith(part); }]
      ]);
    }
    function explain(part) {
      var where = part.whole ? part.doc.path : part.doc.path + ', ' + said('строки {}–{}', part.first, part.last);
      var text = said('Объясни, что делает этот код ({}), и укажи, если в нём есть ошибки:', where) + '\n\n' + fence(part.doc.path, part.text);
      if (options.ask) options.ask(text);
    }
    function changeWith(part) {
      var dialog = el('dialog', { class: 'ae-compare ae-fix' });
      var task = el('textarea', { class: 'ae-task', rows: 3, placeholder: said('Например: найди и исправь ошибку, упрости, добавь проверку'), 'aria-label': said('Что сделать с кодом') });
      var view = el('div', { class: 'ae-history-view', hidden: true });
      var note = el('p', { class: 'ae-history-note', role: 'status' });
      var go = button('Предложить правку', null, 'ae-button ae-primary');
      var apply = button('Применить', null, 'ae-button ae-primary');
      var proposal = null, busy = false;
      apply.hidden = true;
      var finish = function () { busy = false; dialog.close(); dialog.remove(); };
      var where = part.whole ? part.doc.path : part.doc.path + ', ' + said('строки {}–{}', part.first, part.last);
      dialog.append(
        el('div', { class: 'ae-dialog-head' }, [el('h2', {}, said('Правка с агентом: {}', where)), tool('close', 'Закрыть', finish)]),
        task, view,
        el('div', { class: 'ae-compare-actions' }, [note, el('span', { class: 'ae-grow' }), button('Отмена', finish), go, apply]));
      dialog.addEventListener('cancel', function () { dialog.remove(); });
      document.body.append(dialog); dialog.showModal();
      task.focus();
      task.addEventListener('keydown', function (event) {
        if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) { event.preventDefault(); go.click(); }
      });
      go.addEventListener('click', async function () {
        if (busy) return;
        busy = true; go.disabled = true; note.textContent = said('Агент готовит правку…');
        var context = part.whole ? '' : said('Весь файл для справки:') + '\n' + fence(part.doc.path, code.value.slice(0, 60000)) + '\n\n';
        var prompt = context + said('Фрагмент, который нужно изменить (строки {}–{}):', part.first, part.last) + '\n' + fence(part.doc.path, part.text) +
          '\n\n' + said('Задача: {}', task.value.trim() || said('найди и исправь ошибки'));
        var system = 'Ты правишь код приложения Axiko в файле ' + part.doc.path + '. Ответь только новым текстом фрагмента целиком, ' +
          'без пояснений и без ограждений ```. Сохрани отступы и стиль файла. Если менять нечего, верни фрагмент как есть.';
        try {
          var answer = await rpc({ op: 'eval', draft: part.doc.draft || null, code: 'require("lib/ai").ask(' + JSON.stringify({ role: 'studio.code', system: system, prompt: prompt }) + ')' }, { timeoutMs: 300000 });
          if (!dialog.isConnected) return;
          proposal = String(answer == null ? '' : answer).replace(/^\s*`{3,}[\w-]*\n/, '').replace(/\n`{3,}\s*$/, '');
          if (part.text.endsWith('\n') && !proposal.endsWith('\n')) proposal += '\n';
          view.hidden = false;
          view.replaceChildren(AxikoStudio.diffView(part.text, proposal));
          note.textContent = proposal === part.text ? said('Агент не нашёл, что менять') : '';
          apply.hidden = proposal === part.text;
          go.textContent = said('Предложить заново');
        } catch (error) {
          note.textContent = error.message;
        } finally {
          busy = false; go.disabled = false;
        }
      });
      apply.addEventListener('click', function () {
        if (proposal === null) return;
        if (selected() !== part.doc || code.value.slice(part.from, part.to) !== part.text) {
          note.textContent = said('Код изменился, пока агент думал. Выделите фрагмент снова.');
          return;
        }
        code.change(part.from, part.to, proposal);
        finish();
      });
    }
    /** A small list of actions under a button; Esc or a click elsewhere closes it. */
    function menu(anchor, entries) {
      var box = el('div', { class: 'ae-menu', role: 'menu' });
      function close() { box.remove(); document.removeEventListener('pointerdown', outside, true); document.removeEventListener('keydown', escape, true); }
      function outside(event) { if (!box.contains(event.target) && event.target !== anchor && !anchor.contains(event.target)) close(); }
      function escape(event) { if (event.key === 'Escape') { event.stopPropagation(); close(); anchor.focus(); } }
      entries.forEach(function (entry) {
        box.append(el('button', { type: 'button', role: 'menuitem', onclick: function () { close(); entry[2](); } }, [el('strong', {}, entry[0]), el('small', {}, entry[1])]));
      });
      var rect = anchor.getBoundingClientRect();
      box.style.top = Math.round(rect.bottom + 6) + 'px';
      box.style.right = Math.round(Math.max(8, window.innerWidth - rect.right)) + 'px';
      document.body.append(box);
      document.addEventListener('pointerdown', outside, true);
      document.addEventListener('keydown', escape, true);
      box.querySelector('button').focus();
    }

    // ---- a new module from the template ----------------------------------------------------------------------
    async function createModule() {
      var id = moduleId.value.trim().toLowerCase();
      var title = moduleTitle.value.trim() || id;
      if (!/^[a-z][a-z0-9-]{1,40}$/.test(id)) { toast(said('Идентификатор: латинские буквы, цифры и дефис, с буквы')); moduleId.focus(); return; }
      try {
        var taken = await rpc({ op: 'eval', draft: null, code: 'require("lib/axiko").files.exists(' + JSON.stringify('modules/' + id + '/module.json') + ')' });
        if (taken) { toast(said('Модуль {} уже есть', id)); moduleId.focus(); return; }
        var files = AxikoStudio.moduleFiles(id, title);
        for (var path in files) await rpc({ op: 'desk.write', path: path, text: files[path], expectedRevision: null });
        moduleBox.hidden = true;
        allFiles = null;
        await refresh();
        await reveal('modules/' + id + '/');
        await openFile('modules/' + id + '/main.js');
        await openFile('modules/' + id + '/ui/index.html');
        setPreview(true);
        toast(said('Модуль {} создан', title));
      } catch (error) { toast(error.message); }
    }

    // ---- the preview -------------------------------------------------------------------------------------
    function setPreview(on) {
      settings.preview = !!on; saveSettings();
      root.classList.toggle('ae-previewing', settings.preview);
      splitTool.setAttribute('aria-pressed', String(settings.preview));
      if (settings.preview) followPreview(true);
      else { previewPage = null; previewFrame.src = 'about:blank'; previewName.textContent = ''; }
    }
    function followPreview(force) {
      if (!settings.preview) return;
      var doc = selected();
      var page = doc ? pageFor(doc.path) : null;
      if (!page && previewPage && !force) return;
      if (!page) { previewName.textContent = said('Откройте страницу или файл экрана'); return; }
      var next = { path: page, draft: doc && doc.draft || null };
      if (previewPage && previewPage.path === next.path && previewPage.draft === next.draft && !force) return;
      if (previewPage && previewPage.path === next.path && previewPage.draft === next.draft && previewFrame.src !== 'about:blank') return;
      previewPage = next;
      previewName.textContent = page;
      previewName.title = page;
      logNote(said('Открыт {}', page));
      previewFrame.src = '/' + (next.draft ? '~' + next.draft + '/' : '') + page;
    }
    function reloadPreview() {
      if (!previewPage) return;
      logNote(said('Перезагрузка'));
      try { previewFrame.contentWindow.location.reload(); } catch (_) { previewFrame.src = previewFrame.src; }
    }
    function sizePreview() {
      var chosen = SIZES.find(function (size) { return size[0] === settings.size; }) || SIZES[0];
      preview.style.setProperty('--ae-frame', chosen[2] ? chosen[2] + 'px' : '100%');
      sizeChips.forEach(function (chip) { chip.setAttribute('aria-pressed', String(chip.dataset.size === chosen[0])); });
    }
    function setPreviewWidth(width, save) {
      var max = Math.max(280, work.getBoundingClientRect().width - 280);
      width = Math.max(280, Math.min(max, Number(width) || 440));
      root.style.setProperty('--ae-preview', width + 'px');
      previewDivider.setAttribute('aria-valuenow', String(Math.round(width)));
      if (save !== false) { settings.previewWidth = width; saveSettings(); }
    }
    function onSaved(event) {
      var detail = event.detail || {};
      if (!previewPage || (detail.draft || null) !== previewPage.draft) return;
      reloadPreview();
    }

    // ---- the console panel ----------------------------------------------------------------------------------
    function setPanel(on, tab) {
      settings.panel = !!on; if (tab) settings.panelTab = tab; saveSettings();
      root.classList.toggle('ae-panel-open', settings.panel);
      consoleButton.setAttribute('aria-pressed', String(settings.panel));
      panelTab(settings.panelTab);
    }
    function panelTab(tab) {
      settings.panelTab = tab === 'engine' ? 'engine' : 'page'; saveSettings();
      var engine = settings.panelTab === 'engine';
      pageBody.hidden = engine; engineBody.hidden = !engine;
      pageTab.classList.toggle('on', !engine); engineTab.classList.toggle('on', engine);
      pageTab.setAttribute('aria-selected', String(!engine)); engineTab.setAttribute('aria-selected', String(engine));
      if (engine && settings.panel) engineInput.focus();
      if (!engine) { unread = 0; pageCount.textContent = ''; }
    }
    function setPanelHeight(height, save) {
      var max = Math.max(120, main.getBoundingClientRect().height - 180);
      height = Math.max(100, Math.min(max, Number(height) || 220));
      root.style.setProperty('--ae-panel', height + 'px');
      if (save !== false) { settings.panelHeight = height; saveSettings(); }
    }
    function clearPanel() {
      (settings.panelTab === 'engine' ? engineLog : pageLog).replaceChildren();
      unread = 0; pageCount.textContent = '';
    }
    var unread = 0;
    function logRow(into, level, content, place) {
      var row = el('div', { class: 'ae-log-row', 'data-level': level });
      row.append(el('span', { class: 'ae-log-mark', 'aria-hidden': 'true' }), content);
      if (place) row.append(place);
      into.append(row);
      while (into.childElementCount > 500) into.firstElementChild.remove();
      into.scrollTop = into.scrollHeight;
      return row;
    }
    function logNote(text) {
      var row = el('div', { class: 'ae-log-row ae-log-note' }, text);
      pageLog.append(row);
      pageLog.scrollTop = pageLog.scrollHeight;
    }
    /** A line the previewed page wrote to its console or an error it met. */
    function onPageLog(entry) {
      if (!alive || !entry || entry.source !== previewFrame.contentWindow) return;
      var place = null, at = entry.file ? AxikoStudio.pathOf(entry.file) : null;
      if (at && entry.line) {
        place = el('button', { type: 'button', class: 'ae-log-place', title: said('Открыть {} на строке {}', at.path, entry.line), onclick: function () {
          openFile(at.path, { draft: at.draft || undefined, line: entry.line, column: entry.column });
        } }, raw(at.path.split('/').pop() + ':' + entry.line));
      }
      logRow(pageLog, entry.level, el('span', { class: 'ae-log-text', 'data-raw': '' }, entry.text), place);
      if (entry.level === 'error' || entry.level === 'warn') {
        if (!settings.panel) setPanel(true, 'page');
        else if (settings.panelTab !== 'page') { unread++; pageCount.textContent = String(unread); }
      }
    }
    var typed = readJson(CONSOLE_HISTORY, []), typedAt = -1;
    async function runEngine() {
      var source = engineInput.value.trim();
      if (!source) return;
      typed = [source].concat(typed.filter(function (item) { return item !== source; })).slice(0, 50);
      writeJson(CONSOLE_HISTORY, typed); typedAt = -1;
      engineInput.value = ''; growInput();
      logRow(engineLog, 'input', el('span', { class: 'ae-log-text', 'data-raw': '' }, source));
      var doc = selected();
      var pending = logRow(engineLog, 'busy', el('span', { class: 'ae-log-text' }, said('Выполняется…')));
      try {
        var value = await rpc({ op: 'eval', draft: doc && doc.draft || null, code: source }, { timeoutMs: 120000 });
        pending.replaceWith(logRow(engineLog, 'result', el('span', { class: 'ae-log-text', 'data-raw': '' }, value === undefined ? 'undefined' : JSON.stringify(value, null, 2))));
      } catch (error) {
        pending.replaceWith(logRow(engineLog, 'error', el('span', { class: 'ae-log-text', 'data-raw': '' }, error.message)));
      }
      engineLog.scrollTop = engineLog.scrollHeight;
    }
    function growInput() {
      engineInput.style.height = 'auto';
      engineInput.style.height = Math.min(160, engineInput.scrollHeight) + 'px';
    }

    // ---- finding in the file ---------------------------------------------------------------------
    function openFind() {
      if (code.disabled) return;
      findBar.hidden = false;
      var picked = code.value.slice(code.selectionStart, code.selectionEnd);
      if (picked && picked.indexOf('\n') < 0) findInput.value = picked;
      findInput.focus(); findInput.select();
      countMatches();
    }
    function closeFind() {
      if (findBar.hidden) return;
      findBar.hidden = true;
      findCount.textContent = '';
      if (!code.disabled) code.focus();
    }
    function matches() {
      var needle = findInput.value.toLocaleLowerCase();
      if (!needle) return [];
      var hay = code.value.toLocaleLowerCase(), found = [], at = hay.indexOf(needle);
      while (at >= 0 && found.length < 10000) { found.push(at); at = hay.indexOf(needle, at + needle.length); }
      return found;
    }
    function countMatches(current) {
      var all = matches();
      findCount.dataset.none = String(!!findInput.value && !all.length);
      findCount.textContent = !findInput.value ? '' : !all.length ? said('Текст не найден') :
        current === undefined ? said('{} совпадений', all.length) : said('{} из {}', current + 1, all.length);
      return all;
    }
    function find(direction) {
      if (!findInput.value || code.disabled) return;
      var all = countMatches();
      if (!all.length) return;
      var index;
      if (direction < 0) {
        index = all.length - 1;
        for (var i = all.length - 1; i >= 0; i--) { if (all[i] < code.selectionStart) { index = i; break; } }
      } else {
        index = 0;
        for (var j = 0; j < all.length; j++) { if (all[j] >= code.selectionEnd) { index = j; break; } }
      }
      var at = all[index];
      code.select(at, at + findInput.value.length);
      countMatches(index);
      updateLines();
      findInput.focus();
    }

    // ---- dragging the dividers -------------------------------------------------------------------------
    function drag(divider, read, apply, keys) {
      divider.addEventListener('pointerdown', function (event) {
        event.preventDefault();
        divider.setPointerCapture(event.pointerId);
        root.classList.add('ae-dragging');
        var move = function (e) { apply(read(e), false); };
        var up = function (e) {
          apply(read(e), true);
          root.classList.remove('ae-dragging');
          divider.removeEventListener('pointermove', move);
          divider.removeEventListener('pointerup', up);
          divider.removeEventListener('pointercancel', up);
        };
        divider.addEventListener('pointermove', move);
        divider.addEventListener('pointerup', up);
        divider.addEventListener('pointercancel', up);
      });
      divider.addEventListener('keydown', function (event) {
        var step = keys[event.key];
        if (step === undefined) return;
        event.preventDefault();
        step();
      });
    }
    drag(previewDivider, function (event) { return work.getBoundingClientRect().right - event.clientX; }, setPreviewWidth, {
      ArrowLeft: function () { setPreviewWidth(settings.previewWidth + 24); },
      ArrowRight: function () { setPreviewWidth(settings.previewWidth - 24); }
    });
    drag(panelDivider, function (event) { return footer.getBoundingClientRect().top - event.clientY; }, setPanelHeight, {
      ArrowUp: function () { setPanelHeight(settings.panelHeight + 24); },
      ArrowDown: function () { setPanelHeight(settings.panelHeight - 24); }
    });

    // ---- input ------------------------------------------------------------------------------------
    filter.addEventListener('input', filterTree);
    findInput.addEventListener('input', function () { countMatches(); });
    findInput.addEventListener('keydown', function (event) {
      if (event.key === 'Enter') { event.preventDefault(); find(event.shiftKey ? -1 : 1); }
      if (event.key === 'Escape') { event.preventDefault(); closeFind(); }
    });
    newBox.addEventListener('submit', function (event) {
      event.preventDefault();
      var path = newInput.value.trim();
      if (!path || path.endsWith('/')) { newInput.focus(); return; }
      newBox.hidden = true;
      allFiles = null;
      openFile(path, { create: true });
    });
    newInput.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') { event.preventDefault(); newBox.hidden = true; }
    });
    moduleBox.addEventListener('submit', function (event) { event.preventDefault(); createModule(); });
    moduleBox.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') { event.preventDefault(); moduleBox.hidden = true; }
    });
    moduleTitle.addEventListener('input', function () {
      if (moduleId.dataset.touched) return;
      var latin = moduleTitle.value.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '');
      if (latin) moduleId.value = latin;
    });
    moduleId.addEventListener('input', function () { moduleId.dataset.touched = '1'; });
    searchForm.addEventListener('submit', function (event) { event.preventDefault(); searchAll(); });
    [searchCase, searchRegex].forEach(function (flag) {
      flag.addEventListener('click', function () {
        flag.setAttribute('aria-pressed', String(flag.getAttribute('aria-pressed') !== 'true'));
        if (searchInput.value.trim()) searchAll();
      });
    });
    engineForm.addEventListener('submit', function (event) { event.preventDefault(); runEngine(); });
    engineInput.addEventListener('input', growInput);
    engineInput.addEventListener('keydown', function (event) {
      if (event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); runEngine(); return; }
      var single = engineInput.value.indexOf('\n') < 0;
      if (event.key === 'ArrowUp' && single && typed.length) {
        event.preventDefault(); typedAt = Math.min(typed.length - 1, typedAt + 1); engineInput.value = typed[typedAt]; growInput();
      }
      if (event.key === 'ArrowDown' && single && typedAt >= 0) {
        event.preventDefault(); typedAt--; engineInput.value = typedAt >= 0 ? typed[typedAt] : ''; growInput();
      }
    });
    function keydown(event) {
      if (!root.isConnected || !root.getClientRects().length) return;
      var key = event.key.toLowerCase(), mod = event.ctrlKey || event.metaKey;
      if (!mod) return;
      if (key === 's') { event.preventDefault(); saveActive(); }
      else if (key === 'f' && event.shiftKey) { event.preventDefault(); sideView('search'); }
      else if (key === 'f' && root.contains(document.activeElement)) { event.preventDefault(); openFind(); }
      else if (key === 'p' && !event.shiftKey) { event.preventDefault(); quickOpen(''); }
      else if (key === 'g' && !event.shiftKey) { event.preventDefault(); if (selected()) quickOpen(':'); }
      else if (key === 'j') { event.preventDefault(); setPanel(!settings.panel); }
    }
    function beforeUnload(event) { persistAll(); if (hasUnsaved()) { event.preventDefault(); event.returnValue = ''; } }
    function hasUnsaved() { return Array.from(store.docs.values()).some(store.dirty); }
    document.addEventListener('keydown', keydown);
    window.addEventListener('beforeunload', beforeUnload);
    window.addEventListener('desk.file.saved', onSaved);
    sideView('files');
    sizePreview();
    setPreviewWidth(settings.previewWidth, false);
    setPanelHeight(settings.panelHeight, false);
    setPreview(settings.preview);
    setPanel(settings.panel);
    renderTabs(); renderDocument(); refresh();
    // The library's description gives the hints for axiko.*, ui.* and the operations of the shell.
    rpc({ op: 'desk.read', path: 'agent/api.md' }).then(function (file) {
      if (alive && file && file.text && window.AxikoStudio) hints = AxikoStudio.hints(file.text);
    }).catch(function () { /* hints are a convenience */ });
    return {
      openFile: openFile, refresh: refresh, hasUnsaved: hasUnsaved, pageLog: onPageLog,
      canLeave: function () { persistAll(); return !hasUnsaved() || window.confirm(said('Есть несохранённые правки. Они останутся в этом браузере. Продолжить?')); },
      dispose: function () {
        persistAll(); alive = false; clearTimeout(recoveryTimer); clearTimeout(lintTimer); treeTicket++;
        code.destroy();
        document.removeEventListener('keydown', keydown); window.removeEventListener('beforeunload', beforeUnload);
        window.removeEventListener('desk.file.saved', onSaved);
        container.replaceChildren();
      }
    };
  }
  window.AxikoEditor = { mount: mount };
})();

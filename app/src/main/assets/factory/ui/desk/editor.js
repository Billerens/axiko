/* The studio's editor: an explorer of the workspace, documents in tabs, revision-aware saves. */
(function () {
  'use strict';
  var PREFIX = 'axiko.desk.buffer:';
  var RECENT = 'axiko.desk.recent-files';
  var LINE = 20;
  var LANGUAGES = { js: 'JavaScript', mjs: 'JavaScript', json: 'JSON', html: 'HTML', htm: 'HTML', css: 'CSS', md: 'Markdown', txt: 'Текст', svg: 'SVG', xml: 'XML', kt: 'Kotlin', py: 'Python', sh: 'Shell' };
  // Where the empty editor offers to start: folders of the workspace and what is in them.
  var STARTS = [
    { icon: 'grid', title: 'Web-хаб', text: 'Этот интерфейс: страница, стили, студия', path: 'ui/desk/' },
    { icon: 'phone', title: 'Экраны', text: 'Чат, настройки, панель телефона и другие', path: 'ui/' },
    { icon: 'box', title: 'Модули', text: 'Установленные и созданные агентом', path: 'modules/' },
    { icon: 'book', title: 'Агент', text: 'Инструкции, память и описание библиотеки', path: 'agent/' }
  ];

  /** A text put together here, in the interface's language (the kit translates what lands on the page by itself). */
  function said(text) {
    var ui = window.ui;
    return ui ? ui.t.apply(null, arguments) : text.replace(/\{\}/g, function () { return ''; });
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
  function readRecovery(key) {
    try { return JSON.parse(localStorage.getItem(PREFIX + key) || 'null'); } catch (_) { return null; }
  }
  function readRecent() {
    try {
      var list = JSON.parse(localStorage.getItem(RECENT) || '[]');
      return Array.isArray(list) ? list.filter(function (item) { return item && typeof item.path === 'string'; }) : [];
    } catch (_) { return []; }
  }
  function remember(path, draft) {
    var list = readRecent().filter(function (item) { return !(item.path === path && (item.draft || null) === (draft || null)); });
    list.unshift({ path: path, draft: draft || null });
    try { localStorage.setItem(RECENT, JSON.stringify(list.slice(0, 8))); } catch (_) { /* private mode */ }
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

  function mount(container, options) {
    var active = null, alive = true, treeTicket = 0, recoveryTimer = 0;
    var shownKey = null;
    var rows = [], folders = new Map();
    var rpc = options.rpc;
    var toast = options.toast || function () {};

    // ---- the explorer ----------------------------------------------------------------------------
    var tree = el('nav', { class: 'ae-tree', 'aria-label': 'Файлы приложения' });
    var filter = el('input', { type: 'search', placeholder: 'Найти в открытых папках', 'aria-label': 'Фильтр файлов' });
    var newInput = el('input', { type: 'text', spellcheck: false, autocomplete: 'off', placeholder: 'ui/new-page.html', 'aria-label': 'Путь нового файла относительно рабочей папки' });
    var newBox = el('form', { class: 'ae-new', hidden: true }, [
      el('label', { class: 'ae-field' }, [icon('file'), newInput]),
      el('p', {}, 'Enter — создать, Esc — отменить')
    ]);
    var side = el('aside', { class: 'ae-side', 'aria-label': 'Проводник' }, [
      el('div', { class: 'ae-side-head' }, [
        el('strong', {}, 'Файлы'),
        tool('plus', 'Новый файл', showNew),
        tool('refresh', 'Обновить дерево файлов', function () { refresh(); })
      ]),
      el('label', { class: 'ae-field ae-search' }, [icon('search'), filter]),
      newBox,
      tree
    ]);

    // ---- the document ----------------------------------------------------------------------------
    var tabs = el('div', { class: 'ae-tabs', role: 'tablist', 'aria-label': 'Открытые файлы' });
    var crumbs = el('div', { class: 'ae-crumbs' });
    var stateLabel = el('span', { class: 'ae-state', role: 'status' });
    var findTool = tool('search', 'Найти в файле (Ctrl+F)', openFind);
    var reloadTool = tool('undo', 'Перечитать с телефона', reloadActive);
    var previewTool = tool('eye', 'Открыть экран', function () {
      var doc = selected(); if (doc) options.open((doc.draft ? '~' + doc.draft + '/' : '') + doc.path);
    });
    var saveButton = el('button', { type: 'button', class: 'ae-save', onclick: saveActive }, [icon('check'), el('span', {}, 'Сохранить')]);
    var bar = el('div', { class: 'ae-bar' }, [
      tool('grid', 'Показать или скрыть проводник', function () { root.classList.toggle(narrow() ? 'ae-tree-open' : 'ae-tree-closed'); }, 'ae-side-toggle'),
      crumbs, stateLabel,
      el('div', { class: 'ae-bar-tools' }, [findTool, reloadTool, previewTool, saveButton])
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
    var code = el('textarea', { class: 'ae-code', spellcheck: false, wrap: 'off', disabled: true, 'aria-label': 'Код файла', 'aria-description': 'Tab — отступ, Shift+Tab — перейти к панели редактора', autocapitalize: 'off', autocomplete: 'off', 'data-raw': '' });
    var gutter = el('pre', { class: 'ae-lines', 'aria-hidden': 'true', 'data-raw': '' }, '1');
    var empty = el('div', { class: 'ae-empty' });
    var buffer = el('div', { class: 'ae-buffer' }, [gutter, code, empty]);
    var where = el('span', {});
    var size = el('span', {});
    var language = el('span', {});
    var hint = el('span', { class: 'ae-hint' }, 'Ctrl+S — сохранить');
    var footer = el('footer', { class: 'ae-status' }, [where, size, el('span', { class: 'ae-grow' }), language, hint]);
    var main = el('div', { class: 'ae-main' }, [tabs, bar, trouble, findBar, buffer, footer]);
    var root = el('section', { class: 'axiko-editor', 'aria-label': 'Редактор файлов' }, [side, main]);
    container.replaceChildren(root);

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
        })),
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
          active = doc.key; renderTabs(); renderDocument(); markTree();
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
        code.value = ''; code.disabled = true; empty.hidden = false; renderEmpty(); shownKey = null;
        bar.classList.add('ae-idle');
        stateLabel.textContent = ''; stateLabel.dataset.state = '';
        saveButton.disabled = previewTool.disabled = reloadTool.disabled = findTool.disabled = true;
        trouble.hidden = true; closeFind(); updateLines(); return;
      }
      bar.classList.remove('ae-idle');
      empty.hidden = true;
      if (shownKey !== doc.key) {
        // Another document: its own text from the top, not the last one's scroll.
        shownKey = doc.key;
        code.value = doc.text;
        code.setSelectionRange(0, 0);
        code.scrollTop = 0; code.scrollLeft = 0;
      } else if (code.value !== doc.text) {
        var top = code.scrollTop, left = code.scrollLeft, start = code.selectionStart, end = code.selectionEnd;
        code.value = doc.text;
        code.setSelectionRange(Math.min(start, doc.text.length), Math.min(end, doc.text.length));
        code.scrollTop = top; code.scrollLeft = left;
      }
      code.disabled = doc.loading || !!(doc.error && doc.revision === null && !doc.isNew);
      saveButton.disabled = doc.loading || doc.saving || (!store.dirty(doc)) || code.disabled;
      saveButton.lastChild.textContent = doc.saving ? said('Сохраняется…') : said('Сохранить');
      previewTool.disabled = !/\.html?$/i.test(doc.path) || doc.isNew;
      reloadTool.disabled = doc.loading || doc.saving || doc.isNew;
      findTool.disabled = code.disabled;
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
      var count = code.value.split('\n').length;
      if (gutter.dataset.count !== String(count)) {
        gutter.dataset.count = String(count);
        gutter.textContent = Array.from({ length: count }, function (_, i) { return i + 1; }).join('\n');
      }
      gutter.scrollTop = code.scrollTop;
      var doc = selected();
      if (!doc) {
        where.textContent = said('Файлы из рабочей папки Axiko');
        size.textContent = ''; language.textContent = ''; hint.hidden = true;
        return;
      }
      hint.hidden = false;
      var before = code.value.slice(0, code.selectionStart);
      where.textContent = said('Строка {}, столбец {}', before.split('\n').length, before.length - before.lastIndexOf('\n'));
      size.textContent = said('{} символов', code.value.length.toLocaleString(window.__lang || 'ru'));
      language.textContent = said(LANGUAGES[extension(doc.path)] || 'Текст');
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
    function showNew() {
      root.classList.remove('ae-tree-closed');
      if (narrow()) root.classList.add('ae-tree-open');
      newBox.hidden = false;
      var doc = selected();
      newInput.value = doc ? doc.path.split('/').slice(0, -1).join('/') + '/' : 'ui/';
      newInput.focus();
      newInput.setSelectionRange(newInput.value.length, newInput.value.length);
    }

    // ---- documents ---------------------------------------------------------------------------------
    async function openFile(path, settings) {
      var a;
      try { a = store.address(path, settings && settings.draft); } catch (error) { toast(error.message); return; }
      active = a.key;
      root.classList.remove('ae-tree-open');
      var wasOpen = store.docs.has(a.key);
      var promise = store.open(path, settings);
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
      renderTabs(); if (active === doc.key) { renderDocument(); code.focus(); }
      return doc;
    }
    async function saveActive() {
      var doc = selected(); if (!doc) return;
      if (doc.error && doc.error.code === 'conflict') return compare(doc);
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
      code.focus(); code.setSelectionRange(at, at + findInput.value.length);
      code.scrollTop = Math.max(0, (code.value.slice(0, at).split('\n').length - 4) * LINE);
      countMatches(index);
      updateLines();
      findInput.focus();
    }

    // ---- input ------------------------------------------------------------------------------------
    code.addEventListener('input', function () {
      var doc = selected(); if (!doc) return;
      doc.recovered = false; store.update(doc, code.value);
    });
    code.addEventListener('scroll', function () { gutter.scrollTop = code.scrollTop; });
    code.addEventListener('click', updateLines);
    code.addEventListener('keyup', updateLines);
    code.addEventListener('keydown', function (event) {
      if (event.key === 'Tab' && !event.shiftKey && !event.ctrlKey && !event.metaKey) {
        event.preventDefault();
        code.setRangeText('  ', code.selectionStart, code.selectionEnd, 'end');
        code.dispatchEvent(new Event('input'));
      }
    });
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
      openFile(path, { create: true });
    });
    newInput.addEventListener('keydown', function (event) {
      if (event.key === 'Escape') { event.preventDefault(); newBox.hidden = true; }
    });
    function keydown(event) {
      if (!root.isConnected || !root.getClientRects().length) return;
      var key = event.key.toLowerCase();
      if ((event.ctrlKey || event.metaKey) && key === 's') { event.preventDefault(); saveActive(); }
      if ((event.ctrlKey || event.metaKey) && key === 'f' && root.contains(document.activeElement)) { event.preventDefault(); openFind(); }
    }
    function beforeUnload(event) { persistAll(); if (hasUnsaved()) { event.preventDefault(); event.returnValue = ''; } }
    function hasUnsaved() { return Array.from(store.docs.values()).some(store.dirty); }
    document.addEventListener('keydown', keydown);
    window.addEventListener('beforeunload', beforeUnload);
    renderTabs(); renderDocument(); refresh();
    return {
      openFile: openFile, refresh: refresh, hasUnsaved: hasUnsaved,
      canLeave: function () { persistAll(); return !hasUnsaved() || window.confirm(said('Есть несохранённые правки. Они останутся в этом браузере. Продолжить?')); },
      dispose: function () {
        persistAll(); alive = false; clearTimeout(recoveryTimer); treeTicket++;
        document.removeEventListener('keydown', keydown); window.removeEventListener('beforeunload', beforeUnload);
        container.replaceChildren();
      }
    };
  }
  window.AxikoEditor = { mount: mount };
})();

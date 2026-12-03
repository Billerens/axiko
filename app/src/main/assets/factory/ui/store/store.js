// The editable store screen. Validation, downloads and installation live in the shell.
(function () {
  'use strict';
  const h = ui.h, tr = (...args) => ui.t(...args), raw = value => ui.raw(String(value == null ? '' : value));
  const $ = id => document.getElementById(id);
  const PORTION = 24;
  const state = { tab: 'catalog', sources: [], items: [], total: 0, counts: { all: 0, updates: 0 }, tags: [], kinds: [], tag: '', sort: 'title', view: 'grid', listing: false, listSerial: 0, installed: [], plans: [], bans: [], query: '', kind: 'all', source: 'all', sourceUrl: '', loaded: false, operations: new Set(), pending: null, reviewTask: null, dialog: null, token: 0, acknowledged: new Set(), poll: null, visible: true, loadSerial: 0, picked: new Set(), batch: null, batchAck: '' };
  const api = (method, ...args) => axiko.native('store.' + method, ...args);
  const listOf = (value, key) => Array.isArray(value) ? value : value && Array.isArray(value[key]) ? value[key] : [];
  const packageId = item => item.packageId || item.id;
  const installationKey = item => item.installationKey || item.key;
  // The licenses this store's own packages use, by name; any other identifier is shown as it is.
  const LICENSE_NAMES = { 'LicenseRef-Axiko-Store-1.0': 'Лицензия Axiko Store 1.0', UNLICENSED: 'Без лицензии' };
  function licenseName(id) { return id ? (LICENSE_NAMES[id] ? tr(LICENSE_NAMES[id]) : id) : ''; }
  function bytes(value) { const n = Number(value) || 0; return n < 1024 ? tr('{} Б', n) : n < 1048576 ? tr('{} КиБ', Math.round(n / 1024)) : tr('{} МиБ', (n / 1048576).toFixed(1)); }
  function errorText(error) { return error && error.message ? error.message : String(error || tr('Не удалось выполнить действие')); }
  function button(text, fn, options) { return h('button', Object.assign({ class: 'btn small', type: 'button', onclick: fn }, options || {}), text); }
  function note(text) { return h('p', { class: 'store-note' }, text); }
  const PREPARE_PHASES = {
    manifest: 'Получаем манифест пакета…',
    download: 'Загружаем архив…',
    verify: 'Проверяем содержимое архива…',
    extract: 'Размещаем проверенные файлы…',
    compare: 'Сравниваем файлы с установленной версией…',
    stage: 'Готовим файлы для установки…',
    finalize: 'Завершаем подготовку плана…',
    review: 'Проверяем, можно ли установить пакет…',
    install: 'Устанавливаем пакет…'
  };
  function packageProgress() {
    const phase = h('span', { class: 'store-package-phase', role: 'status' });
    const amount = h('span', { class: 'store-package-amount', 'aria-hidden': 'true' });
    const meter = h('progress', { 'aria-label': tr('Ход подготовки пакета') });
    const node = h('div', { class: 'store-package-progress' }, phase, amount, meter);
    function paint(progress) {
      const step = progress?.phase || 'waiting';
      const label = tr(PREPARE_PHASES[step] || 'Подготавливаем пакет…');
      if (phase.textContent !== label) phase.textContent = label;
      node.dataset.phase = step;
      const done = progress?.done, total = progress?.total;
      if (!Number.isFinite(done) || !Number.isFinite(total) || total <= 0) {
        meter.removeAttribute('value');
        meter.removeAttribute('aria-valuetext');
        amount.hidden = true;
        return;
      }
      const count = Math.max(0, Math.min(done, total));
      const text = step === 'download' ? tr('{} из {} · {}%', bytes(count), bytes(total), Math.floor(100 * count / total)) : tr('{} из {} файлов', count, total);
      meter.max = total;
      meter.value = count;
      meter.setAttribute('aria-valuetext', text);
      amount.textContent = text;
      amount.hidden = false;
    }
    function fail(message) {
      phase.textContent = phase.textContent.replace(/…$/, '');
      meter.hidden = meter.position < 0;
      node.append(h('p', { class: 'store-package-error', role: 'alert' }, raw(message)));
    }
    paint();
    return { node, paint, fail };
  }
  async function requestPreparation(item, paint) {
    const id = packageId(item), sourceId = item.sourceId;
    const requestId = Array.from(crypto.getRandomValues(new Uint32Array(4)), word => word.toString(16)).join('-');
    const unsubscribe = axiko.on?.('store.prepare.progress', progress => {
      if (progress?.requestId === requestId && progress.sourceId === sourceId && progress.packageId === id) paint(progress);
    });
    try { return await api('prepare', sourceId, id, unmanaged(item), requestId); }
    finally { unsubscribe?.(); }
  }
  // What a review found, one item per rule: the level, where it is in the code, what it means and what is proposed.
  // Titles are the shell's own words; explanations are a model's or the installer's and are shown as written.
  function findingItem(finding) {
    if (typeof finding === 'string') return h('li', { class: 'store-finding' }, h('p', {}, raw(finding)));
    const evidence = finding.evidence || {}, place = evidence.path ? evidence.path + (evidence.line ? ':' + evidence.line : '') : '';
    return h('li', { class: 'store-finding', 'data-finding': finding.rule || '', 'data-severity': finding.severity || '' },
      h('div', { class: 'store-finding-head' },
        finding.severity ? h('span', { class: 'store-chip ' + (finding.severity === 'violation' ? 'problem' : 'changed') }, tr(finding.severity === 'violation' ? 'Нарушение' : 'Подозрение')) : null,
        h('strong', {}, finding.title ? tr(finding.title) : raw(finding.rule || finding.code || ''))),
      h('p', {}, raw(finding.explanation || finding.message || '')),
      place ? h('code', { class: 'store-finding-place' }, raw(place)) : null,
      finding.resolution ? h('p', { class: 'store-note' }, tr('Что предлагается:'), ' ', raw(finding.resolution)) : null);
  }
  function findingList(findings) { return h('ul', { class: 'store-findings' }, findings.map(findingItem)); }
  function banNotice(ban, earlier) {
    const violations = Array.isArray(ban.violations) ? ban.violations : [];
    return h('div', { class: 'store-notice danger', 'data-ban': ban.artifactSha256 || '', 'data-ban-earlier': earlier ? 'true' : 'false' },
      h('strong', {}, earlier ? tr('Версия {} этого пакета была забанена', ban.version || '') : tr('Этот выпуск забанен за нарушение правил магазина')),
      violations.length ? findingList(violations) : ban.reason ? h('p', {}, raw(ban.reason)) : null,
      note(earlier ? tr('Новая версия — другой архив: она проверяется заново.') : tr('Подготовить, проверить повторно и установить его нельзя. Снять бан может только владелец в разделе «Источники».')));
  }
  function installReview(review) {
    const findings = Array.isArray(review.findings) ? review.findings : [], unknowns = Array.isArray(review.unknowns) ? review.unknowns : [];
    if (review.ownerDecision) return h('div', { class: 'store-notice', 'data-install-review': 'warnings' },
      h('strong', {}, tr('Установлен с предупреждениями')), note(tr('Проверка нашла подозрительные места, и вы решили установить пакет: {}', ui.ago(Number(review.ownerDecision.at)))),
      findings.length ? findingList(findings) : null, unknowns.length ? note(tr('Не проверено:'), ' ', raw(unknowns.join('; '))) : null);
    return h('p', { class: 'store-note', 'data-install-review': review.verdict || 'none' }, tr(review.verdict === 'pass' ? 'Перед установкой агент проверил пакет по правилам магазина: находок нет.' : 'Установлен без проверки агентом.'));
  }
  // The review's conversation opens in the chat panel over this screen, as any other chat does:
  // the phone slides it up, the web hub shows its own side panel. Closing it returns here.
  async function openReviewChat(task) {
    const agent = task.agent || 'axiko';
    if (task.thread) await axiko.native('agent.openThread', agent, task.thread);
    await axiko.native('ui.chat', true, agent);
  }
  function icon(kind) {
    const paths = kind === 'hosted' ? '<path d="M12 3 4 7.5v9L12 21l8-4.5v-9L12 3Z"/><path d="M4 7.5 12 12l8-4.5M12 12v9"/>' : kind === 'source' ? '<path d="m12 3 9 5v8l-9 5-9-5V8l9-5Zm-9 5 9 5 9-5m-9 5v8"/>' : '<rect x="4" y="4" width="7" height="7" rx="2"/><rect x="14" y="4" width="6" height="7" rx="2"/><rect x="4" y="14" width="7" height="6" rx="2"/><path d="M14 17h7m-3.5-3.5v7"/>';
    // All markup below is a local constant. Repository SVG/HTML is never inserted here.
    return h('span', { class: 'store-icon ' + kind, 'aria-hidden': 'true', html: '<svg viewBox="0 0 24 24">' + paths + '</svg>' });
  }
  function status(text, failed, retry) {
    const root = $('store-status'); root.hidden = !text; root.className = 'store-status' + (failed ? ' error' : '');
    root.replaceChildren(h('span', { class: 'grow' }, raw(text)));
    if (retry) root.append(button(tr('Повторить'), retry));
  }
  async function operation(key, control, fn) {
    if (state.operations.has(key)) return;
    state.operations.add(key); if (control) control.disabled = true;
    try { return await fn(); }
    catch (error) { if (state.dialog) dialogStatus(errorText(error), true); else status(errorText(error), true); }
    finally { state.operations.delete(key); if (control && control.isConnected) control.disabled = false; }
  }
  function listed() { return state.tab === 'catalog' || state.tab === 'updates'; }
  function pickTab(tab, focus) {
    state.tab = tab;
    document.querySelectorAll('.store-tabs [data-tab]').forEach(node => { const selected = node.dataset.tab === tab; node.setAttribute('aria-selected', String(selected)); node.tabIndex = selected ? 0 : -1; });
    $('store-content').setAttribute('aria-labelledby', 'store-tab-' + tab);
    document.querySelector('.store-intro').hidden = tab !== 'catalog';
    $('store-controls').hidden = tab === 'sources';
    if (listed()) relist(); else render();
    if (focus) $('store-tab-' + tab).focus({ preventScroll: true });
  }
  function updateCount(name, value) { document.querySelector('[data-count="' + name + '"]').textContent = value ? String(value) : ''; }
  // A module that stands on the device without the store's record: the catalog cannot tell its version,
  // so it is offered for taking over next to the real updates instead of being called absent.
  function unmanaged(item) { return item.status === 'unmanaged'; }
  function installedFor(item) { return state.installed.find(entry => entry.sourceId === item.sourceId && packageId(entry) === packageId(item)); }
  function sourceName(id) { const source = state.sources.find(item => item.id === id); return source ? source.title || source.repositoryId || id : tr('Источник удалён'); }
  function entryPath(item) { const value = item.entryPath || ''; return /^(?:modules|ui)\/[a-zA-Z0-9_./-]+\.html?$/i.test(value) && !value.split('/').includes('..') ? value : ''; }
  function openInstalled(item) { const path = entryPath(item); if (path) axiko.open(path); else status(tr('У пакета нет отдельного экрана.'), false); }
  function empty(title, text, action, run) {
    return h('div', { class: 'store-empty' }, icon('source'), h('h3', {}, title), h('p', {}, text), action ? button(action, run, { class: 'btn primary' }) : null);
  }
  function matches(item) {
    return (state.kind === 'all' || item.kind === state.kind) && (state.source === 'all' || item.sourceId === state.source) &&
      (!state.query || [item.title, item.summary, item.publisher, packageId(item), ...(item.tags || [])].join(' ').toLocaleLowerCase().includes(state.query));
  }
  function filtered() { return !!state.query || state.kind !== 'all' || state.source !== 'all' || !!state.tag; }

  // The catalog is never asked for or drawn whole: the shell cuts it into portions over what it keeps
  // on disk, and the next portion is asked for when the end of the list comes near.
  // The catalog tab offers what is not on the device yet: what stands is under «Установленные», its new
  // versions under «Обновления». Updates come as one list to pick from, not in portions.
  function listOptions(offset) { return { query: state.query, kind: state.kind, sourceId: state.source, tag: state.tag, only: state.tab === 'updates' ? 'updates' : state.tab === 'catalog' ? 'notInstalled' : '', sort: state.sort, offset: offset, limit: state.tab === 'updates' ? 200 : PORTION }; }
  async function list(reset) {
    if (!listed()) return;
    if (!reset && (state.listing || state.items.length >= state.total)) return;
    // A newer request (another tab, another search) makes an older answer void.
    const serial = reset ? ++state.listSerial : state.listSerial;
    state.listing = true;
    try {
      const page = await api('catalog', listOptions(reset ? 0 : state.items.length));
      if (serial !== state.listSerial) return;
      const items = listOf(page, 'items');
      state.items = reset ? items : state.items.concat(items);
      state.total = Number(page && page.total) || state.items.length;
      if (page && page.counts) state.counts = page.counts;
      state.tags = listOf(page, 'tags'); state.kinds = listOf(page, 'kinds');
      state.listing = false;
      // What is picked is what the owner sees: a package that left the list is no longer picked.
      if (reset && state.tab === 'updates') { const here = new Set(state.items.map(pickKey)); [...state.picked].forEach(key => { if (!here.has(key)) state.picked.delete(key); }); }
      if (reset) render(); else extend(items);
    } finally { if (serial === state.listSerial) state.listing = false; }
  }
  function relist() { state.items = []; state.total = 0; state.listing = true; render(); return list(true).catch(error => { state.listing = false; render(); status(errorText(error), true, relist); }); }

  // What the catalog can be narrowed by comes from the catalog itself: the kinds and tags its packages
  // carry. Nothing here is a fixed list: a kind is named by the module that hosts its packages, and
  // the shell passes those words along with the counts.
  function kindRow(kind) { return state.kinds.find(row => row.kind === kind) || { kind: kind }; }
  function kindTitle(kind) { const row = kindRow(kind); return row.title ? tr(row.title) : String(kind || ''); }
  function kindItem(kind) { const row = kindRow(kind); return row.item ? tr(row.item) : String(kind || ''); }
  function hosted(kind) { return !!kindRow(kind).host; }
  function fill(select, first, rows, chosen) {
    select.replaceChildren(h('option', { value: first[0] }, first[1]), ...rows.map(row => h('option', { value: row[0] }, raw(row[1]))));
    select.value = rows.some(row => row[0] === chosen) ? chosen : first[0];
    return select.value;
  }
  function facets() {
    state.source = fill($('store-source'), ['all', tr('Все источники')], state.sources.map(source => [source.id, source.title || source.repositoryId]), state.source);
    const kinds = state.tab === 'installed' ? [...new Set(state.installed.map(item => item.kind))].map(kind => ({ kind: kind })) : state.kinds;
    state.kind = fill($('store-kind'), ['all', tr('Все разделы')], kinds.map(row => [row.kind, kindTitle(row.kind) + (row.count ? ' · ' + row.count : '')]), state.kind);
    const tags = $('store-tag'); tags.hidden = !listed() || !state.tags.length && !state.tag;
    // A tag is its catalog text, which the shell counts and filters by; `label` is the word to show for it in this language.
    const known = state.tags.map(row => [row.tag, (row.label || row.tag) + ' · ' + row.count]);
    if (state.tag && !known.some(row => row[0] === state.tag)) known.unshift([state.tag, state.tag]);
    state.tag = fill(tags, ['', tr('Все теги')], known, state.tag);
    $('store-sort').hidden = !listed(); $('store-sort').value = state.sort;
    $('store-view').hidden = state.tab === 'updates';
    document.querySelectorAll('#store-view [data-view]').forEach(node => node.setAttribute('aria-pressed', String(node.dataset.view === state.view)));
  }

  function render() {
    updateCount('catalog', state.counts.notInstalled != null ? state.counts.notInstalled : state.counts.all); updateCount('installed', state.installed.length); updateCount('updates', state.counts.updates); updateCount('sources', state.sources.length);
    facets(); renderPending();
    const content = $('store-content'); content.setAttribute('aria-busy', String(!state.loaded || listed() && state.listing && !state.items.length));
    if (!state.loaded) return;
    if (state.tab === 'sources') { renderSources(content); return; }
    if (listed() && state.listing && !state.items.length) { content.replaceChildren(h('div', { class: 'store-loading' }, tr('Загружаем каталог…'))); return; }
    const items = state.tab === 'installed' ? state.installed.filter(matches) : state.items;
    if (state.tab === 'updates' && (items.length || state.batch)) { renderUpdates(content, items); return; }
    if (!items.length) {
      if (filtered()) content.replaceChildren(empty(tr('Ничего не найдено'), tr('Попробуйте другое название или измените фильтры.')));
      else if (state.tab === 'updates') content.replaceChildren(empty(tr('Всё актуально'), tr('Когда в подключённых источниках появятся новые версии, они будут здесь.'), tr('Проверить источники'), refreshSources));
      else if (state.tab === 'catalog' && state.counts.all && state.counts.notInstalled != null) content.replaceChildren(empty(tr('Всё из каталога уже установлено'), tr('Установленное — во вкладке «Установленные», новые версии — в «Обновлениях».'), tr('Открыть установленные'), () => pickTab('installed', true)));
      else if (state.tab === 'installed') content.replaceChildren(empty(tr('Пакетов из каталога пока нет'), tr('Ваши существующие модули остаются на месте. Здесь появятся пакеты, установленные через магазин.'), tr('Открыть каталог'), () => pickTab('catalog', true)));
      else content.replaceChildren(empty(tr(state.sources.length ? 'В источниках пока нет пакетов' : 'Подключите первый источник'), tr(state.sources.length ? 'Проверьте, включён ли источник, и обновите его каталог.' : 'Добавьте GitHub-репозиторий или ссылку на index.json. Каталог проверит формат перед подключением.'), tr('Добавить источник'), () => pickTab('sources', true)));
      return;
    }
    content.replaceChildren(h('div', { class: 'store-grid', id: 'store-list', 'data-view': state.view }, items.map(item => packageCard(item, state.tab === 'installed'))));
    more(content);
  }
  // The next portion is appended to what is already on the screen; nothing drawn is drawn again.
  function extend(items) {
    const grid = $('store-list'); if (!grid || !listed()) { render(); return; }
    items.forEach(item => grid.append(state.tab === 'updates' ? updateRow(item) : packageCard(item, false)));
    more($('store-content'));
    if (state.tab === 'updates') paintPicks();
  }
  let nearEnd = null;
  function more(content) {
    const old = $('store-more'); if (old) old.remove();
    if (nearEnd) { nearEnd.disconnect(); nearEnd = null; }
    if (!listed() || state.items.length >= state.total) return;
    const next = () => list(false).catch(error => status(errorText(error), true));
    const node = h('div', { class: 'store-more', id: 'store-more' }, h('span', { id: 'store-shown' }, tr('Показано {} из {}', state.items.length, state.total)), button(tr('Показать ещё'), next, { id: 'store-more-button' }));
    const bar = $('store-batch'); if (bar) bar.before(node); else content.append(node);
    if (typeof IntersectionObserver === 'function') { nearEnd = new IntersectionObserver(entries => { if (entries.some(entry => entry.isIntersecting)) next(); }, { rootMargin: '800px 0px' }); nearEnd.observe(node); }
  }

  // Pictures of listings come through the shell as data, by the reference of the checked catalog, and only
  // for what is near the screen. One picture is asked for once, however many cards show it.
  const pictures = new Map();
  const nearScreen = typeof IntersectionObserver === 'function' ? new IntersectionObserver(entries => entries.forEach(entry => {
    if (!entry.isIntersecting) return; nearScreen.unobserve(entry.target);
    const job = entry.target.storePicture; entry.target.storePicture = null; if (job) job();
  }), { rootMargin: '400px 0px' }) : null;
  function picture(node, key, fetch, place) {
    node.storePicture = () => {
      let promise = pictures.get(key);
      if (!promise) { promise = fetch(); pictures.set(key, promise); promise.catch(() => pictures.delete(key)); }
      promise.then(url => {
        if (!/^data:image\/(?:png|jpeg|webp|svg\+xml);base64,[A-Za-z0-9+/=]+$/.test(String(url)) || !node.isConnected) return;
        place(h('img', { src: url, alt: '', decoding: 'async' }));
      }).catch(() => {});
    };
    if (nearScreen) nearScreen.observe(node); else node.storePicture();
  }
  function stencil(url) {
    const prefix = 'data:image/svg+xml;base64,';
    if (String(url).slice(0, prefix.length) !== prefix) return false;
    try { return /currentColor/i.test(atob(url.slice(prefix.length))); } catch (_) { return false; }
  }
  function isMod(item) { return !!item && item.kind === 'mod'; }
  // Taking a mod off is a plan like any other: it shows what goes back, and nothing changes before the owner agrees.
  function removeMod(packageKey, modKey, control) {
    return operation('remove-mod-' + modKey, control, async () => { const plan = await api('mod.remove', packageKey, modKey); state.pending = plan; showPlan(plan); renderPending(); });
  }
  // The mod that stands, handed to an agent again: after the package was updated under it, or when the first carry-over did not please.
  function againMod(packageKey, modKey, control) {
    return operation('again-mod-' + modKey, control, async () => { const plan = await api('mod.again', packageKey, modKey); state.pending = plan; showPlan(plan); renderPending(); });
  }
  // «Поделиться доработкой»: the owner's own changes to a package become the draft of a mod for the owner's own source.
  function shareMod(installed) {
    const current = dialog(tr('Поделиться доработкой')), own = Array.isArray(installed.modifiedFiles) ? installed.modifiedFiles : [];
    const id = h('input', { type: 'text', id: 'store-share-id', value: String(installed.id || '') + '.mine', autocapitalize: 'off', spellcheck: false, autocomplete: 'off' });
    const title = h('input', { type: 'text', id: 'store-share-title', placeholder: tr('Например: ночная тема'), autocomplete: 'off' });
    const summary = h('textarea', { id: 'store-share-summary', rows: 3, placeholder: tr('Одно-два предложения: что меняет доработка') });
    const field = (label, control) => h('label', { class: 'store-field' }, h('span', {}, tr(label)), control);
    current.body.append(note(tr('Ваши изменения в пакете «{}» станут черновиком доработки: изменённые файлы, их вид в выпуске и заготовка задания для агента, который будет переносить её другим. Ничего не публикуется: черновик остаётся на устройстве.', installed.title || installed.id || '')),
      h('details', {}, h('summary', {}, tr('Ваших изменённых файлов: {}', own.length)), h('ul', { class: 'store-plain-list' }, own.map(path => h('li', {}, h('code', {}, raw(path)))))),
      field('ID доработки', id), field('Название', title), field('Что она меняет', summary));
    current.footer.append(h('div', { class: 'store-dialog-actions' }, button(tr('Собрать черновик'), event => operation('share-' + installationKey(installed), event.currentTarget, async () => {
      showDraft(await api('mod.draft', installationKey(installed), { id: id.value.trim(), title: title.value.trim(), summary: summary.value.trim() }));
    }), { class: 'btn primary', id: 'store-share-make' })));
  }
  function showDraft(made) {
    const current = dialog(tr('Черновик доработки готов'));
    const list = (title, items) => Array.isArray(items) && items.length ? h('details', {}, h('summary', {}, tr(title, items.length)), h('ul', { class: 'store-plain-list' }, items.map(path => h('li', {}, h('code', {}, raw(path)))))) : null;
    current.root.setAttribute('data-draft', made.id || '');
    current.body.append(...[h('p', { class: 'store-notice' }, tr('Черновик лежит в папке {}. Положите её в репозиторий своего магазина: сборщик каталога соберёт из неё доработку.', made.path || '')),
      list('Изменено файлов: {}', made.changed), list('Добавлено файлов: {}', made.added), list('Удалено файлов: {}', made.removed),
      note(tr('Осталось задание — файл mod/brief.md: что меняется, зачем и что важно сохранить дословно. Его может написать агент по вашим изменениям; чего не поймёт, спросит у вас.'))].filter(Boolean));
    current.footer.append(h('div', { class: 'store-dialog-actions' }, button(tr('Готово'), closeDialog), button(tr('Попросить агента написать задание'), event => operation('brief-' + made.id, event.currentTarget, async () => {
      const started = await api('mod.draftBrief', made.id);
      try { await openReviewChat(started); } catch (error) { dialogStatus(tr('Агент пишет задание, но чат открыть не удалось: {}', errorText(error)), true); }
    }), { class: 'btn primary', id: 'store-draft-brief' })));
  }
  // How a mod stands on its package: as its author made it, or carried over to this version by an agent.
  function howLaid(layer) { return layer.mode === 'ported' ? tr('Перенесена агентом на версию {}', layer.targetVersion || '') : tr('Как у автора'); }
  // What others made of this package: the mods that connected sources offer for it, and those that stand on it.
  async function modsOf(current, box, item, installed) {
    const token = current.token, layers = installed && Array.isArray(installed.mods) ? installed.mods : [];
    const page = await api('catalog', { extends: packageId(item), limit: 50 }).catch(() => null);
    if (!state.dialog || state.dialog.token !== token) return;
    const offered = listOf(page, 'items');
    const gone = layers.filter(layer => !offered.some(mod => mod.modKey === layer.key));
    if (!offered.length && !gone.length) return;
    const row = (title, version, text, chips, action) => h('div', { class: 'store-plan-file store-mod', 'data-mod': title },
      h('div', { class: 'grow' }, h('strong', {}, raw(title + (version ? ' · ' + version : ''))), text ? note(raw(text)) : null, chips.length ? h('div', { class: 'store-meta' }, chips) : null), action);
    box.append(h('div', { class: 'store-mods', id: 'store-mods' }, h('h3', {}, tr('Доработки')),
      note(tr('То, что другие сделали поверх этого пакета. Доработка накладывается как у автора, если у вас та же версия пакета и те же файлы. Иначе её переносит на ваш пакет агент.')),
      h('div', { class: 'store-plan-list' },
        offered.map(mod => { const on = mod.status === 'installed' || mod.status === 'update', layer = layers.find(item => item.key === mod.modKey); return row(mod.title || packageId(mod), mod.version, mod.summary,
          [on ? h('span', { class: 'store-chip success' }, tr('Установлено')) : null, on && layer ? h('span', { class: 'store-chip', 'data-mod-mode': layer.mode || '' }, howLaid(layer)) : null,
            mod.status === 'update' ? h('span', { class: 'store-chip' }, tr('Есть версия {}', mod.version)) : null, mod.status === 'banned' ? h('span', { class: 'store-chip problem' }, tr('Забанен')) : null].filter(Boolean),
          on ? h('div', { class: 'store-plan-choice' }, [mod.status === 'update' ? button(tr('Обновить'), event => prepare(mod, event.currentTarget), { 'data-install-mod': packageId(mod), disabled: mod.compatible === false }) : null,
              button(tr('Перенести заново'), event => againMod(mod.installationKey, mod.modKey, event.currentTarget), { 'data-again-mod': packageId(mod) }),
              button(tr('Снять'), event => removeMod(mod.installationKey, mod.modKey, event.currentTarget), { 'data-remove-mod': packageId(mod) })].filter(Boolean))
            : button(tr('Установить'), event => prepare(mod, event.currentTarget), { 'data-install-mod': packageId(mod), disabled: mod.compatible === false || mod.status === 'banned' || mod.status === 'targetMissing' })); }),
        gone.map(layer => row(layer.title || layer.id, layer.version, tr('Источник этой доработки больше не предлагает её.'), [h('span', { class: 'store-chip success' }, tr('Установлено')), h('span', { class: 'store-chip', 'data-mod-mode': layer.mode || '' }, howLaid(layer))],
          h('div', { class: 'store-plan-choice' }, button(tr('Перенести заново'), event => againMod(installed.key, layer.key, event.currentTarget), { 'data-again-mod': layer.id }),
            button(tr('Снять'), event => removeMod(installed.key, layer.key, event.currentTarget), { 'data-remove-mod': layer.id })))))));
  }
  function packageIcon(item, installedView) {
    const node = icon(hosted(item.kind) ? 'hosted' : 'module');
    const reference = installedView ? item.catalogEntry && item.catalogEntry.icon : item.icon;
    if (reference && reference.sha256 && item.sourceId) picture(node, reference.sha256, () => api('media', item.sourceId, packageId(item), 'icon'), img => {
      // A line icon drawn in "the current colour" has no colour of its own: as a picture it would come out
      // black on any theme. It is used as a stencil and painted with the colour of the theme instead.
      if (stencil(img.src)) { node.classList.add('tinted'); node.style.setProperty('--store-stencil', 'url("' + img.src + '")'); node.replaceChildren(h('span', { class: 'store-icon-stencil' })); }
      else { node.classList.add('picture'); node.replaceChildren(img); }
    });
    return node;
  }
  function packageCard(item, installedView) {
    const installed = installedView ? item : installedFor(item);
    // A mod has no folder of its own: it stands on the package it changes, and is taken off it.
    const standing = isMod(item) && (item.status === 'installed' || item.status === 'update');
    const shown = installedView && item.catalogEntry ? Object.assign({}, item.catalogEntry, item) : item;
    const title = shown.title || packageId(item), card = h('article', { class: 'store-card', 'data-package': packageId(item), 'data-source': item.sourceId });
    // The head of a card is what opens the package: in the grid a card is a tile, and the tile is the way in.
    card.append(h('button', { class: 'store-card-open', type: 'button', 'data-details': packageId(item), onclick: event => operation('details-' + item.sourceId + ':' + packageId(item), event.currentTarget, () => showPackage(item, installed)) },
      packageIcon(item, installedView), h('span', { class: 'store-card-name' }, h('span', { class: 'store-card-title' }, raw(title)), h('span', { class: 'store-meta' }, h('span', {}, raw(kindItem(item.kind))), h('span', {}, raw(item.version || ''))))));
    card.append(h('p', { class: 'store-description' }, raw(shown.summary || (installedView ? tr('Установлено через каталог Axiko') : ''))));
    const badges = h('div', { class: 'store-meta store-badges' });
    if (item.status === 'update' || item.updateAvailable) badges.append(h('span', { class: 'store-chip update' }, tr('Есть обновление')));
    else if (installed || standing) badges.append(h('span', { class: 'store-chip success' }, tr('Установлено')));
    if (item.status === 'targetMissing') badges.append(h('span', { class: 'store-chip changed', 'data-target-missing': '' }, tr('Нужен пакет «{}»', item.extends || '')));
    else if (unmanaged(item)) badges.append(h('span', { class: 'store-chip changed', 'data-unmanaged': '' }, tr('Стоит без магазина')));
    if (item.localModified || installed && installed.localModified) badges.append(h('span', { class: 'store-chip changed' }, tr('Есть свои правки')));
    if (item.ban || item.status === 'banned') badges.append(h('span', { class: 'store-chip problem', 'data-banned': '' }, tr('Забанен')));
    else if (Array.isArray(item.previousBans) && item.previousBans.length) badges.append(h('span', { class: 'store-chip changed', 'data-previous-ban': '' }, tr('Прежняя версия забанена')));
    if (installedView && item.review && item.review.ownerDecision) badges.append(h('span', { class: 'store-chip changed', 'data-installed-warnings': '' }, tr('Установлен с предупреждениями')));
    if (item.status === 'sourceConflict') badges.append(h('span', { class: 'store-chip problem' }, tr('Конфликт источников')));
    else if (item.status === 'changedRelease') badges.append(h('span', { class: 'store-chip problem' }, tr('Выпуск изменён')));
    else if (item.status !== 'banned' && (item.compatible === false || item.status === 'incompatible')) badges.append(h('span', { class: 'store-chip problem' }, tr('Нужна другая версия Axiko')));
    (Array.isArray(shown.tags) ? shown.tags : []).slice(0, 3).forEach(tag => badges.append(h('span', { class: 'store-tag' }, raw('#' + tag))));
    if (item.archive && item.archive.size) badges.append(h('span', { class: 'store-size' }, bytes(item.archive.size)));
    if (isMod(item)) card.append(h('div', { class: 'store-mod-target', 'data-mod-target': item.extends || '' }, tr('Для пакета «{}»', item.targetTitle || item.extends || '')));
    card.append(badges, h('div', { class: 'store-source-line' }, raw(item.sourceTitle || sourceName(item.sourceId))));
    const actions = h('div', { class: 'store-card-actions' });
    if (standing) {
      if (item.status === 'update') actions.append(button(tr('Обновить'), event => prepare(item, event.currentTarget), { class: 'btn primary', 'data-install': packageId(item), disabled: item.compatible === false }));
      actions.append(button(tr('Снять'), event => removeMod(item.installationKey, item.modKey, event.currentTarget), { 'data-remove-mod': packageId(item) }));
    }
    else if (installedView && entryPath(item)) actions.append(button(tr('Открыть'), () => openInstalled(item), { class: 'btn primary', 'data-open-package': packageId(item) }));
    else if (!installed || item.status === 'update' || item.updateAvailable) actions.append(button(tr(installed ? 'Обновить' : unmanaged(item) ? 'Принять модуль' : 'Установить'), event => listOf(item, 'dependencies').length || listOf(item, 'optionalDependencies').length ? showPackage(item, installed) : prepare(item, event.currentTarget), { class: 'btn primary', disabled: item.compatible === false || item.status === 'incompatible' || item.status === 'banned' || item.status === 'targetMissing', 'data-install': packageId(item) }));
    else if (entryPath(installed)) actions.append(button(tr('Открыть'), () => openInstalled(installed), { class: 'btn primary' }));
    card.append(actions); return card;
  }

  // «Обновления» is a list to pick from. What is picked goes, one package after another, the way the owner's
  // own «Обновить» goes: a plan, then the owner's install of exactly that plan and digest. Whatever needs a
  // decision — a conflict with the owner's edits, an obstacle, warnings of an earlier review, a mod an agent has
  // to carry over — stays a prepared plan and is listed for the owner; nothing is decided for them here. An agent
  // installs only through a review of its own (store_review_start): this screen is the owner's, not its way round.
  function pickKey(item) { return item.sourceId + ':' + packageId(item); }
  function pickable(item) { return item.compatible !== false && (item.status === 'update' || item.status === 'unmanaged'); }
  function versions(item) { return unmanaged(item) ? tr('без версии → {}', item.version || '') : (item.installedVersion || '?') + ' → ' + (item.version || ''); }
  function shownUpdates() { return state.tab === 'updates' ? state.items.filter(pickable) : []; }
  function chosen() { return shownUpdates().filter(item => state.picked.has(pickKey(item))); }
  // The owner's permission is for these packages at these versions: picking another one asks for it again.
  function chosenSign(items) { return items.map(item => pickKey(item) + '@' + item.version).sort().join('|'); }
  function running() { return !!state.batch && state.batch.running; }
  function newer(a, b) {
    const parse = value => String(value || '').split(/[-+]/)[0].split('.').map(part => Number(part) || 0);
    const x = parse(a), y = parse(b);
    for (let i = 0; i < 3; i++) if ((x[i] || 0) !== (y[i] || 0)) return (x[i] || 0) > (y[i] || 0);
    return false;
  }
  // What changed since the installed version, from the package's listing, read when the owner asks for it.
  function news(item) {
    if (!item.details) return null;
    const body = h('div', { class: 'store-update-news-body', 'aria-busy': 'true' });
    const node = h('details', { class: 'store-update-news', 'data-news': packageId(item) }, h('summary', {}, tr('Что нового')), body);
    node.addEventListener('toggle', () => {
      if (!node.open || node.dataset.loaded) return;
      node.dataset.loaded = '1';
      api('details', item.sourceId, packageId(item)).then(details => {
        const all = listOf(details, 'changes'), since = item.installedVersion ? all.filter(change => newer(change.version, item.installedVersion)) : all.slice(0, 1);
        body.replaceChildren(...(since.length ? since.slice(0, 5).map(change => h('div', { class: 'store-change', 'data-change': change.version },
          h('strong', {}, raw(change.version + (change.date ? ' · ' + change.date : ''))), authorText(change.notes))) : [note(tr('Автор не описал, что изменилось.'))]));
      }).catch(error => { delete node.dataset.loaded; body.replaceChildren(note(tr('Описание не загрузилось: {}', errorText(error)))); })
        .then(() => body.setAttribute('aria-busy', 'false'));
    });
    return node;
  }
  const OUTCOMES = { queued: 'В очереди', working: 'Обновляется…', done: 'Обновлено', attention: 'Ждёт вашего решения', error: 'Не удалось', skipped: 'Пропущено' };
  function resultChip(result) {
    const tone = { done: ' success', attention: ' changed', error: ' problem' }[result.state] || '';
    return h('span', { class: 'store-chip' + tone, 'data-outcome': result.state }, tr(OUTCOMES[result.state] || result.state));
  }
  function updateRow(item) {
    const id = pickKey(item), title = item.title || packageId(item), result = running() && state.batch.results.get(id);
    const box = h('input', { type: 'checkbox', 'data-pick': packageId(item), checked: state.picked.has(id), disabled: !pickable(item) || running(), 'aria-label': tr('Выбрать «{}»', title) });
    box.addEventListener('change', () => { if (box.checked) state.picked.add(id); else state.picked.delete(id); paintPicks(); });
    const chips = [];
    if (unmanaged(item)) chips.push(h('span', { class: 'store-chip changed', 'data-unmanaged': '' }, tr('Стоит без магазина')));
    if (item.localModified) chips.push(h('span', { class: 'store-chip changed' }, tr('Есть свои правки')));
    if (item.compatible === false) chips.push(h('span', { class: 'store-chip problem' }, tr('Нужна другая версия Axiko')));
    if (Array.isArray(item.previousBans) && item.previousBans.length) chips.push(h('span', { class: 'store-chip changed', 'data-previous-ban': '' }, tr('Прежняя версия забанена')));
    // The first line is what the row is: the tick, the icon, the name and «было → станет». The rest goes under it
    // across the whole row, so a narrow screen is not left with an empty strip under the tick and the icon.
    return h('li', { class: 'store-update', 'data-package': packageId(item), 'data-source': item.sourceId, 'data-key': id },
      h('label', { class: 'store-update-pick' }, box),
      packageIcon(item, false),
      h('div', { class: 'store-update-head' },
        h('button', { class: 'store-update-title', type: 'button', 'data-details': packageId(item), onclick: event => operation('details-' + id, event.currentTarget, () => showPackage(item, installedFor(item))) }, raw(title)),
        h('div', { class: 'store-meta' }, h('span', {}, raw(kindItem(item.kind))), h('span', { class: 'store-versions', 'data-versions': '' }, raw(versions(item))),
          item.archive && item.archive.size ? h('span', {}, bytes(item.archive.size)) : null, h('span', { 'data-row-result': '' }, result ? resultChip(result) : null))),
      h('div', { class: 'store-update-body' },
        isMod(item) ? h('div', { class: 'store-mod-target', 'data-mod-target': item.extends || '' }, tr('Для пакета «{}»', item.targetTitle || item.extends || '')) : null,
        chips.length ? h('div', { class: 'store-meta store-badges' }, chips) : null,
        h('div', { class: 'store-update-foot' }, news(item),
          button(tr(unmanaged(item) ? 'Принять модуль' : 'Обновить'), event => prepare(item, event.currentTarget), { 'data-install': packageId(item), disabled: !pickable(item) || running() }))));
  }
  function renderUpdates(content, items) {
    const report = batchReport();
    if (!items.length) {
      content.replaceChildren(...[report, filtered() ? empty(tr('Ничего не найдено'), tr('Попробуйте другое название или измените фильтры.'))
        : empty(tr('Всё актуально'), tr('Когда в подключённых источниках появятся новые версии, они будут здесь.'), tr('Проверить источники'), refreshSources)].filter(Boolean));
      return;
    }
    const toggle = button('', () => {
      const all = shownUpdates(), every = all.length > 0 && all.every(item => state.picked.has(pickKey(item)));
      all.forEach(item => { if (every) state.picked.delete(pickKey(item)); else state.picked.add(pickKey(item)); });
      document.querySelectorAll('#store-list [data-key]').forEach(row => { const box = row.querySelector('[data-pick]'); if (box) box.checked = state.picked.has(row.dataset.key); });
      paintPicks();
    }, { id: 'store-pick-all' });
    content.replaceChildren(...[report,
      h('div', { class: 'store-updates-head' }, toggle, h('span', { class: 'store-note', id: 'store-picked', 'aria-live': 'polite' })),
      h('ul', { class: 'store-updates', id: 'store-list' }, items.map(updateRow)),
      h('div', { class: 'store-batch', id: 'store-batch' })].filter(Boolean));
    more(content); paintPicks();
  }
  function paintPicks() {
    const all = shownUpdates(), picked = chosen(), count = $('store-picked'), toggle = $('store-pick-all');
    if (count) count.replaceChildren(raw(tr('Выбрано {} из {}', picked.length, all.length)));
    if (toggle) { toggle.replaceChildren(raw(tr(all.length > 0 && picked.length === all.length ? 'Снять все' : 'Выбрать все'))); toggle.disabled = !all.length || running(); }
    paintBar();
  }
  // The bar under the list: the owner's permission and the button while nothing runs, the progress while it does.
  function paintBar() {
    const bar = $('store-batch'); if (!bar) return;
    const batch = state.batch, busy = running(), mode = busy ? 'running' : 'idle';
    // The bar stays in sight while there is something to do with it; with nothing picked it waits at the end of the list.
    bar.classList.toggle('armed', busy || chosen().length > 0);
    if (bar.dataset.mode !== mode) {
      bar.dataset.mode = mode;
      if (busy) {
        batch.progress = packageProgress();
        bar.replaceChildren(h('div', { class: 'store-batch-progress' }, h('progress', { id: 'store-batch-meter', 'aria-label': tr('Обновлено пакетов') }),
          h('span', { id: 'store-batch-step', role: 'status' }), batch.progress.node),
          button('', () => { if (state.batch) state.batch.stop = true; paintBar(); }, { id: 'store-batch-stop' }));
      }
      else {
        const ack = h('input', { type: 'checkbox', id: 'store-batch-ack' });
        ack.addEventListener('change', () => { state.batchAck = ack.checked ? chosenSign(chosen()) : ''; paintBar(); });
        bar.replaceChildren(h('label', { class: 'store-trust' }, ack, h('span', {}, tr('Разрешаю запуск выбранных пакетов с возможностями Axiko'),
          h('small', {}, tr('Для этих версий. Пакет с конфликтом ваших правок или с подозрениями проверки не ставится: он останется подготовленным, решение за вами.')))),
          button('', event => runBatch(event.currentTarget), { class: 'btn primary', id: 'store-batch-run' }));
      }
    }
    if (busy) {
      const meter = $('store-batch-meter'), now = batch.current, stop = $('store-batch-stop');
      meter.max = batch.total; meter.value = batch.done;
      $('store-batch-step').replaceChildren(raw(now ? tr('Обновляем {} из {}: {}', batch.done + 1, batch.total, now.title || packageId(now)) : tr('Обновлено {} из {}', batch.done, batch.total)));
      batch.progress.node.hidden = !now;
      if (now) batch.progress.paint(batch.phase);
      stop.disabled = batch.stop; stop.replaceChildren(raw(tr(batch.stop ? 'Остановим после текущего' : 'Остановить')));
      return;
    }
    const picked = chosen(), agreed = picked.length > 0 && state.batchAck === chosenSign(picked), ack = $('store-batch-ack'), run = $('store-batch-run');
    ack.checked = agreed; ack.disabled = !picked.length;
    run.replaceChildren(raw(picked.length ? tr('Обновить выбранные ({})', picked.length) : tr('Отметьте, что обновить')));
    run.disabled = !agreed;
  }
  function paintRow(id) {
    const row = [...document.querySelectorAll('#store-list [data-key]')].find(node => node.dataset.key === id), result = state.batch && state.batch.results.get(id);
    if (row && result) row.querySelector('[data-row-result]').replaceChildren(resultChip(result));
  }
  function blockerText(reason) { return typeof reason === 'string' ? reason : reason && (reason.message || reason.reason) || JSON.stringify(reason); }
  // One package of the picked ones, prepared as the owner's own «Обновить» prepares it and installed only when
  // there is nothing to decide. Everything else is answered with why it waits; its plan stays for the owner.
  async function updateOne(item, paint) {
    const plan = await requestPreparation(item, paint);
    paint({ phase: 'review' });
    const report = await api('review', plan.id).catch(() => null);
    const waits = text => ({ state: 'attention', text: text, planId: plan.id });
    if (plan.status === 'banned' || plan.ban) return { state: 'error', text: tr('Этот выпуск забанен'), planId: plan.id };
    const blockers = Array.isArray(plan.blockers) ? plan.blockers : [];
    if (plan.status === 'blocked' || blockers.length) return waits(tr('Препятствие: {}', blockers.length ? blockerText(blockers[0]) : ''));
    if (plan.status === 'carrying') return waits(tr('Доработку нужно перенести на ваш пакет с агентом'));
    const conflicts = Array.isArray(plan.conflicts) ? plan.conflicts.filter(conflict => !conflict.resolved) : [];
    if (plan.status === 'conflicts' || conflicts.length) return waits(tr(plan.adoption ? 'Файлы отличаются от выпуска ({}): решите, что оставить' : 'Конфликт с вашими правками, файлов: {}', conflicts.length));
    const verdict = report && report.status === 'pending' && report.inherited ? report.inherited : report;
    if (verdict && verdict.status === 'reject') return { state: 'error', text: tr('Проверка отклонила этот выпуск'), planId: plan.id };
    if (verdict && verdict.status === 'needsAttention') return waits(tr('Прежняя проверка этого выпуска нашла подозрения'));
    if (plan.status !== 'ready') return waits(tr('План ждёт вашего решения'));
    paint({ phase: 'install' });
    try { await api('apply', plan.id, plan.digest, true); } catch (error) { return { state: 'error', text: errorText(error), planId: plan.id }; }
    return { state: 'done' };
  }
  async function runBatch(control) {
    const items = chosen();
    if (!items.length || state.batchAck !== chosenSign(items) || running()) return;
    await operation('batch', control, async () => {
      const batch = state.batch = { running: true, stop: false, total: items.length, done: 0, current: null, results: new Map() };
      items.forEach(item => batch.results.set(pickKey(item), { item: item, state: 'queued' }));
      render();
      try {
        for (const item of items) {
          const id = pickKey(item);
          if (batch.stop) { batch.results.set(id, { item: item, state: 'skipped' }); paintRow(id); continue; }
          batch.current = item; batch.phase = null; batch.results.set(id, { item: item, state: 'working' }); paintRow(id); paintBar();
          // One package that fails does not stop the others.
          let outcome;
          try {
            outcome = await updateOne(item, phase => { batch.phase = phase; batch.progress.paint(phase); });
          } catch (error) { outcome = { state: 'error', text: errorText(error) }; }
          batch.results.set(id, Object.assign({ item: item, progress: outcome.state === 'error' ? batch.phase : null }, outcome)); batch.done++; batch.current = null;
          paintRow(id); paintBar();
        }
      } finally {
        batch.running = false; batch.current = null; state.picked.clear(); state.batchAck = '';
        await load({ keepStatus: true });
      }
    });
  }
  // What came of the last run, kept until the owner hides it. A plan the owner installed afterwards counts as done.
  function outcomeOf(row) {
    const now = row.state !== 'done' && installedFor(row.item);
    return now && now.version === row.item.version ? Object.assign({}, row, { state: 'done', text: '' }) : row;
  }
  function outcomeDetail(row) {
    if (row.state !== 'error' || !row.progress) return row.text ? note(raw(row.text)) : null;
    const progress = packageProgress();
    progress.paint(row.progress);
    progress.fail(row.text);
    return progress.node;
  }
  function batchReport() {
    const batch = state.batch; if (!batch || batch.running) return null;
    const rows = [...batch.results.values()].map(outcomeOf), count = name => rows.filter(row => row.state === name).length;
    const waiting = count('attention'), failed = count('error'), skipped = count('skipped');
    return h('section', { class: 'store-batch-report', id: 'store-batch-report', 'aria-label': tr('Итог обновления') },
      h('div', { class: 'store-batch-report-head' }, h('strong', {}, raw(tr('Обновлено {} из {}', count('done'), rows.length))), button(tr('Скрыть'), () => { state.batch = null; render(); }, { id: 'store-batch-hide' })),
      waiting ? note(tr('Ждут вашего решения: {}. Их планы подготовлены: откройте план, посмотрите, что мешает, и решите сами.', waiting)) : null,
      failed ? note(tr('Не удалось: {}. Остальные пакеты это не остановило.', failed)) : null,
      skipped ? note(tr('Пропущено после остановки: {}', skipped)) : null,
      h('ul', { class: 'store-batch-results' }, rows.map(row => h('li', { class: 'store-batch-result', 'data-result': packageId(row.item), 'data-outcome': row.state },
        h('div', { class: 'grow' }, h('div', { class: 'store-batch-result-head' }, h('strong', {}, raw(row.item.title || packageId(row.item))), h('span', { class: 'store-versions' }, raw(versions(row.item))), resultChip(row)),
          outcomeDetail(row)),
        row.planId && row.state !== 'done' ? button(tr('Открыть план'), event => openPlan(row.planId, event.currentTarget), { 'data-open-plan': packageId(row.item) }) : null))));
  }
  function openPlan(id, control) {
    return operation('open-plan-' + id, control, async () => {
      const [plan, review] = await Promise.allSettled([api('plan', id), api('review', id)]);
      if (plan.status === 'rejected' || !plan.value) {
        await load({ keepStatus: true });
        if (plan.status === 'rejected') throw plan.reason;
        throw new Error(tr('Этого плана больше нет: подготовьте обновление заново.'));
      }
      if (state.operations.has('discard-' + id)) return;
      showPlan(plan.value, review.value, review.status === 'rejected' ? errorText(review.reason) : null);
    });
  }
  const pendingPlan = plan => ['ready','conflicts','blocked','carrying','banned'].includes(plan.status);
  async function load(options) {
    const serial = ++state.loadSerial;
    const pendingAtStart = state.pending;
    const results = await Promise.allSettled([api('sources'), api('installed'), api('plans'), api('bans')]);
    if (serial !== state.loadSerial) return;
    if (results[0].status === 'fulfilled') state.sources = listOf(results[0].value, 'sources');
    if (results[1].status === 'fulfilled') state.installed = listOf(results[1].value, 'installed');
    if (results[2].status === 'fulfilled') {
      const plans = listOf(results[2].value, 'plans');
      state.plans = plans;
      // A preparation can finish while this list is loading. Reconcile only the plan seen when the request started.
      if (state.pending === pendingAtStart) {
        state.pending = plans.find(plan => plan.id === pendingAtStart?.id && pendingPlan(plan)) || plans.find(pendingPlan) || null;
      }
      if (state.pending && state.pending.reviewTask && state.pending.reviewTask.status === 'running' && state.pending.status !== 'applied') state.reviewTask = Object.assign({ planId: state.pending.id }, state.pending.reviewTask);
    }
    if (results[3].status === 'fulfilled') state.bans = listOf(results[3].value, 'bans');
    let failed = results.find(result => result.status === 'rejected');
    // The counts of the tabs come with a portion of the catalog, so one is asked for whatever tab is open.
    try {
      if (listed()) { state.loaded = true; await list(true); }
      else { const page = await api('catalog', { limit: 1 }); if (page && page.counts) state.counts = page.counts; }
    } catch (error) { failed = failed || { reason: error }; }
    state.loaded = true; state.listing = false; render();
    if (failed) status(errorText(failed.reason), true, () => load());
    else if (!(options && options.keepStatus)) status('');
    schedulePoll();
  }
  async function refreshSources(event) {
    const control = event && event.currentTarget;
    await operation('refresh-sources', control, async () => {
      const enabled = state.sources.filter(source => source.enabled !== false);
      if (!enabled.length) { await load(); return; }
      status(tr('Проверяем обновления в источниках…'));
      const errors = [];
      for (const source of enabled) { try { await api('source.refresh', source.id); } catch (error) { errors.push(errorText(error)); } }
      await load({ keepStatus: true }); status(errors.length ? errors.join('\n') : tr('Каталоги обновлены'), !!errors.length);
    });
  }
  function renderSources(content) {
    const input = h('input', { type: 'url', id: 'store-source-url', value: state.sourceUrl, placeholder: 'https://github.com/author/repository', autocomplete: 'url', 'aria-label': tr('Адрес репозитория или index.json'), required: true, oninput: event => { state.sourceUrl = event.target.value; } });
    const submit = button(tr('Добавить'), null, { class: 'btn primary', type: 'submit', id: 'store-source-add' });
    const form = h('form', { class: 'store-source-form', onsubmit: event => {
      event.preventDefault(); let url = input.value.trim(); if (/^github\.com\//i.test(url)) url = 'https://' + url;
      operation('add-source', submit, async () => {
        if (!/^https:\/\//i.test(url)) throw new Error(tr('Укажите HTTPS-ссылку на репозиторий или index.json.'));
        const source = await api('source.add', url); state.sourceUrl = ''; await load({ keepStatus: true }); status(tr('Источник «{}» добавлен', source.title || source.repositoryId || ''));
      });
    } }, h('h3', {}, tr('Подключить репозиторий')), h('p', {}, tr('В репозитории обязателен index.json по правилам Axiko. Подойдут GitHub и другие HTTPS-источники.')), h('div', { class: 'store-source-inputs' }, input, submit));
    content.replaceChildren(h('div', { class: 'store-sources' }, form, state.sources.map(source => sourceCard(source))));
    if (!state.sources.length) content.firstChild.append(note(tr('Источников пока нет. Установка публичных пакетов не требует GitHub-аккаунта.')));
    if (state.bans.length) content.firstChild.append(h('section', { class: 'store-bans', id: 'store-bans', 'aria-label': tr('Забаненные выпуски') },
      h('h3', {}, tr('Забаненные выпуски')), note(tr('Эти выпуски нарушили правила магазина. Их нельзя подготовить, проверить повторно и установить, пока вы сами не снимете бан.')),
      state.bans.map(ban => banCard(ban))));
  }
  function banCard(ban) {
    const sha = ban.artifactSha256;
    return h('article', { class: 'store-ban', 'data-ban-card': sha },
      h('div', { class: 'grow' }, h('h4', {}, raw((ban.title || ban.packageId || '') + ' · ' + (ban.version || ''))),
        h('div', { class: 'store-meta' }, h('span', {}, raw(ban.sourceTitle || '')), h('span', {}, tr(ban.origin === 'validator' ? 'Отклонён установщиком' : 'Отклонён проверкой агента')), ban.bannedAt ? h('span', {}, ui.ago(Number(ban.bannedAt))) : null),
        findingList(Array.isArray(ban.violations) ? ban.violations : [])),
      h('div', { class: 'store-source-actions' }, button(tr('Снять бан'), event => operation('unban-' + sha, event.currentTarget, async () => {
        status(tr('Подтвердите решение в окне Axiko на экране телефона.'));
        const result = await api('unban', sha); await load({ keepStatus: true });
        status(result && result.status === 'lifted' ? tr('Бан снят. Выпуск можно подготовить и проверить заново.') : tr('Бан не снят: решение не подтверждено.'));
      }), { 'data-unban': sha })));
  }
  function sourceCard(source) {
    const address = source.indexUrl || source.url || '';
    const details = h('div', { class: 'grow' }, h('h3', {}, raw(source.title || source.repositoryId || source.id)), h('p', { class: 'store-source-address' }, raw(address)),
      h('div', { class: 'store-meta' }, h('span', {}, tr(source.enabled === false ? 'Выключен' : 'Подключён')), h('span', {}, tr('Пакетов: {}', source.packageCount || 0)), h('span', {}, source.lastSuccess ? tr('Обновлено: {}', ui.ago(Number(source.lastSuccess))) : tr('Ещё не обновлялся'))));
    if (source.error) details.append(h('p', { class: 'store-source-error' }, raw(source.error)), note(tr('Последний полученный каталог сохранён.')));
    if (Array.isArray(source.problems) && source.problems.length) details.append(h('div', { class: 'store-notice', 'data-source-problems': source.id }, h('strong', {}, tr('Замечания к источнику')),
      h('ul', { class: 'store-plain-list' }, source.problems.map(problem => h('li', {}, raw((problem.packageId || '') + ' ' + (problem.version || '') + ': ' + (problem.message || ''))))),
      note(tr('Архив или манифест не совпали с каталогом источника. Пакет за это не банится: обновите источник или сообщите его автору.'))));
    const actions = h('div', { class: 'store-source-actions' },
      button(tr('Обновить'), event => operation('source-' + source.id, event.currentTarget, async () => { try { await api('source.refresh', source.id); } finally { await load({ keepStatus: true }); } }), { 'data-refresh-source': source.id }),
      button(tr(source.enabled === false ? 'Включить' : 'Выключить'), event => operation('source-' + source.id, event.currentTarget, async () => { await api('source.enable', source.id, source.enabled === false); await load(); }), { 'data-enable-source': source.id }),
      button(tr('Удалить источник'), event => operation('source-' + source.id, event.currentTarget, async () => { await api('source.remove', source.id); await load({ keepStatus: true }); status(tr('Источник удалён. Установленные пакеты и данные сохранены.')); }), { 'data-remove-source': source.id }));
    return h('article', { class: 'store-source' + (source.enabled === false ? ' disabled' : ''), 'data-source-card': source.id }, details, actions);
  }
  function closeDialog() {
    const dialog = state.dialog; if (!dialog || dialog.locked) return;
    document.removeEventListener('keydown', dialog.keydown, true); dialog.backdrop.remove(); state.dialog = null; state.token++;
    if (dialog.origin && dialog.origin.isConnected) dialog.origin.focus({ preventScroll: true }); else $('store-tab-' + state.tab).focus({ preventScroll: true });
  }
  function dialog(title) {
    closeDialog(); const token = ++state.token, origin = document.activeElement;
    const heading = h('h2', { id: 'store-dialog-title' }, raw(title));
    const close = button(tr('Закрыть'), closeDialog, { id: 'store-dialog-close' });
    const header = h('div', { class: 'store-dialog-header' }, heading, close);
    const body = h('div', { class: 'store-dialog-body' }), footer = h('div', { class: 'store-dialog-footer' });
    const root = h('section', { class: 'store-dialog', role: 'dialog', 'aria-modal': 'true', 'aria-labelledby': 'store-dialog-title' }, header, body, footer);
    const backdrop = h('div', { class: 'store-dialog-backdrop', onclick: event => { if (event.target === backdrop) closeDialog(); } }, root);
    const keydown = event => {
      if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); closeDialog(); return; }
      if (event.key !== 'Tab') return;
      const targets = [...root.querySelectorAll('button:not([disabled]),input:not([disabled]),select,a[href],summary,[tabindex="0"]')].filter(node => node.getClientRects().length && !node.closest('[hidden]') && ![...root.querySelectorAll('details:not([open])')].some(d => d.contains(node) && !d.querySelector('summary').contains(node)));
      if (!targets.length) return;
      const first = targets[0], last = targets[targets.length - 1];
      if (event.shiftKey && (document.activeElement === first || !root.contains(document.activeElement))) { event.preventDefault(); last.focus(); }
      else if (!event.shiftKey && (document.activeElement === last || !root.contains(document.activeElement))) { event.preventDefault(); first.focus(); }
    };
    document.body.append(backdrop); document.addEventListener('keydown', keydown, true);
    state.dialog = { token, origin, backdrop, root, body, footer, header, heading, close, keydown, locked: false };
    close.focus({ preventScroll: true }); return state.dialog;
  }
  function dialogStatus(text, failed) {
    const current = state.dialog; if (!current) return status(text, failed);
    let node = current.body.querySelector('#store-dialog-status');
    if (!node) { node = h('div', { id: 'store-dialog-status', role: 'status', 'aria-live': 'polite' }); current.body.prepend(node); }
    node.className = 'store-notice' + (failed ? ' danger' : ''); node.replaceChildren(raw(text));
  }
  function facts(rows) { return h('dl', { class: 'store-details' }, rows.filter(row => row[1] !== undefined && row[1] !== '').map(([label,value]) => h('div', {}, h('dt', {}, tr(label)), h('dd', {}, raw(value))))); }
  function safeHttps(value) { try { const url = new URL(value); return url.protocol === 'https:' && !url.username && !url.password && !url.hash ? url.href : null; } catch (_) { return null; } }
  // Text from a repository is the author's, not ours: it goes through the kit's Markdown, which escapes
  // everything first, and its links open outside, without telling the site where the reader came from.
  function authorText(source) {
    const node = h('div', { class: 'store-text', html: ui.md(String(source || '')) });
    node.querySelectorAll('a').forEach(link => { if (safeHttps(link.getAttribute('href'))) { link.target = '_blank'; link.rel = 'noopener noreferrer'; link.referrerPolicy = 'no-referrer'; } else link.replaceWith(document.createTextNode(link.textContent)); });
    return node;
  }
  // What is read when a package is opened: fetched then, not with the list.
  async function about(current, box, item) {
    const token = current.token;
    try {
      const details = await api('details', item.sourceId, packageId(item));
      if (!state.dialog || state.dialog.token !== token) return;
      const shots = listOf(details, 'screenshots');
      if (shots.length) box.append(h('div', { class: 'store-shots', role: 'list', 'aria-label': tr('Снимки экрана') }, shots.map((shot, index) => {
        const frame = h('figure', { class: 'store-shot', role: 'listitem', 'data-shot': String(index), style: 'aspect-ratio:' + (Number(shot.width) || 9) + '/' + (Number(shot.height) || 16) }, shot.caption ? h('figcaption', {}, raw(shot.caption)) : null);
        picture(frame, shot.sha256, () => api('media', item.sourceId, packageId(item), 'screenshot', index), img => { img.alt = shot.caption || ''; frame.prepend(img); });
        return frame;
      })));
      if (details.description) box.append(authorText(details.description));
      const changes = listOf(details, 'changes');
      if (changes.length) box.append(h('details', { class: 'store-changes', open: true }, h('summary', {}, tr('Что нового')),
        changes.map(change => h('div', { class: 'store-change', 'data-change': change.version }, h('strong', {}, raw(change.version + (change.date ? ' · ' + change.date : ''))), authorText(change.notes)))));
      const links = Object.entries(details.links || {}).map(([kind, url]) => [({ homepage: 'Сайт', source: 'Исходники', support: 'Поддержка' })[kind], safeHttps(url)]).filter(row => row[0] && row[1]);
      if (links.length) box.append(h('div', { class: 'store-links' }, links.map(([label, url]) => h('a', { href: url, target: '_blank', rel: 'noopener noreferrer', referrerpolicy: 'no-referrer' }, tr(label)))));
    } catch (error) { if (state.dialog && state.dialog.token === token) box.append(note(tr('Описание не загрузилось: {}', errorText(error)))); }
    finally { box.setAttribute('aria-busy', 'false'); }
  }
  // A package is installed as a set: the packages it cannot work without (the card's dependencies) go first, from
  // the same source, with their own required ones; neighbours it works with are offered to the owner.
  async function catalogEntry(sourceId, id) {
    const page = await api('catalog', { query: id, sourceId: sourceId, limit: 50 }).catch(() => null);
    return listOf(page, 'items').find(entry => packageId(entry) === id) || null;
  }
  function newer(a, b) {
    const parts = text => String(text || '').split(/[-+]/)[0].split('.').map(Number);
    const x = parts(a), y = parts(b);
    for (let i = 0; i < 3; i++) if ((x[i] || 0) !== (y[i] || 0)) return (x[i] || 0) > (y[i] || 0) ? 1 : -1;
    return 0;
  }
  function satisfied(entry, wanted) {
    const have = entry.installedVersion, version = String(wanted || '');
    if (!have) return false;
    return version.startsWith('>=') ? newer(have, version.slice(2)) >= 0 : !version || newer(have, version) === 0;
  }
  const settable = entry => entry.compatible !== false && ['available', 'update'].includes(entry.status);
  async function companions(item) {
    const seen = new Set([packageId(item)]), required = [], missing = [];
    async function walk(card) {
      for (const dependency of listOf(card, 'dependencies')) {
        if (seen.has(dependency.id)) continue;
        seen.add(dependency.id);
        const entry = await catalogEntry(item.sourceId, dependency.id);
        if (!entry) { missing.push(dependency.id); continue; }
        await walk(entry);
        if (!satisfied(entry, dependency.version)) required.push(entry);
      }
    }
    await walk(item);
    const optional = [];
    for (const dependency of listOf(item, 'optionalDependencies')) {
      if (seen.has(dependency.id)) continue;
      const entry = await catalogEntry(item.sourceId, dependency.id);
      if (entry) optional.push(entry);
    }
    return { required, optional, missing };
  }
  function companionRow(entry, control) {
    const done = !!entry.installedVersion && entry.status !== 'update';
    return h('li', { class: 'store-set-row', 'data-set': packageId(entry) }, control || null, packageIcon(entry),
      h('div', { class: 'grow' }, h('strong', {}, raw(entry.title || packageId(entry))), h('div', { class: 'store-note' }, raw(entry.summary || ''))),
      h('span', { class: 'store-versions' }, done ? tr('Установлено') : raw(entry.version || '')));
  }
  // What the dialog shows about the set and what the owner picked in it; `ready` settles once the catalog was read.
  function setSection(current, item) {
    const box = h('div', { class: 'store-set', 'aria-busy': 'true' });
    const choice = { picked: new Set(), agreed: false, required: [], optional: [], missing: [], paint: () => {} };
    choice.ready = companions(item).then(found => {
      Object.assign(choice, found);
      if (!state.dialog || state.dialog !== current) return choice;
      const parts = [];
      if (found.missing.length) parts.push(h('p', { class: 'store-notice danger' }, tr('В источнике нет пакета, без которого этот не работает: {}', found.missing.join(', '))));
      if (found.required.length) parts.push(h('div', { 'data-set-required': '' }, h('strong', {}, tr('Установится вместе с ним')),
        h('ul', { class: 'store-set-list' }, found.required.map(entry => companionRow(entry)))));
      if (found.optional.length) parts.push(h('div', { 'data-set-optional': '' }, h('strong', {}, tr('Работает вместе с')),
        h('ul', { class: 'store-set-list' }, found.optional.map(entry => {
          if (!settable(entry)) return companionRow(entry);
          const box = h('input', { type: 'checkbox', 'aria-label': entry.title || packageId(entry) });
          box.addEventListener('change', () => { if (box.checked) choice.picked.add(packageId(entry)); else choice.picked.delete(packageId(entry)); choice.paint(); });
          return companionRow(entry, box);
        }))));
      const ack = h('input', { type: 'checkbox', id: 'store-set-ack' });
      ack.addEventListener('change', () => { choice.agreed = ack.checked; choice.paint(); });
      const trust = h('label', { class: 'store-trust', id: 'store-set-trust' }, ack, h('span', {}, tr('Разрешаю запуск пакетов набора с возможностями Axiko'),
        h('small', {}, tr('Пакет с конфликтом ваших правок или с подозрениями проверки не ставится: он останется подготовленным, решение за вами.'))));
      parts.push(trust);
      box.replaceChildren(...parts);
      choice.paint = () => { trust.hidden = !choice.required.length && !choice.picked.size; };
      choice.paint();
      return choice;
    }).finally(() => box.setAttribute('aria-busy', 'false'));
    return { node: box, choice: choice };
  }
  // The rest of the set, deepest first, then the package itself through its usual plan.
  async function installSet(display, set, control) {
    const choice = await set.choice.ready;
    if (choice.missing.length) { dialogStatus(tr('В источнике нет пакета, без которого этот не работает: {}', choice.missing.join(', ')), true); return; }
    const queue = choice.required.slice(), queued = entry => packageId(entry) === packageId(display) || queue.some(item => packageId(item) === packageId(entry));
    for (const entry of choice.optional.filter(entry => choice.picked.has(packageId(entry)))) {
      const deeper = await companions(entry);
      if (deeper.missing.length) { dialogStatus(tr('В источнике нет пакета, без которого этот не работает: {}', deeper.missing.join(', ')), true); return; }
      deeper.required.filter(other => !queued(other)).forEach(other => queue.push(other));
      if (!queued(entry)) queue.push(entry);
    }
    if (queue.length && !choice.agreed) { dialogStatus(tr('Отметьте разрешение на запуск пакетов набора'), true); return; }
    if (!queue.length) return prepare(display, control);
    let finished = false;
    await operation('set-' + display.sourceId + ':' + packageId(display), control, async () => {
      const current = state.dialog, progress = packageProgress(), step = h('p', { class: 'store-note', role: 'status' });
      current.footer.querySelector('.store-package-progress')?.remove();
      current.footer.prepend(h('div', { class: 'store-set-progress' }, step, progress.node));
      for (let index = 0; index < queue.length; index++) {
        const entry = queue[index];
        step.replaceChildren(raw(tr('Ставим {} из {}: {}', index + 1, queue.length + 1, entry.title || packageId(entry))));
        let outcome;
        try { outcome = await updateOne(entry, progress.paint); } catch (error) { outcome = { state: 'error', text: errorText(error) }; }
        if (outcome.state !== 'done') {
          await load({ keepStatus: true });
          if (state.dialog !== current) return;
          progress.fail(tr('{} не установлен: {}', entry.title || packageId(entry), outcome.text || ''));
          if (outcome.planId) current.footer.querySelector('.store-dialog-actions')?.prepend(button(tr('Открыть план'), event => openPlan(outcome.planId, event.currentTarget), { 'data-open-plan': packageId(entry) }));
          return;
        }
      }
      await load({ keepStatus: true });
      finished = state.dialog === current;
      if (finished) current.footer.querySelector('.store-set-progress')?.remove();
    });
    if (finished) return prepare(display, control);
  }
  async function showPackage(item, installed) {
    let display = item;
    // An installed record is opened with what the catalog offers for it now, if its source still lists it.
    if (!item.status && item.sourceId) {
      const page = await api('catalog', { query: packageId(item), sourceId: item.sourceId, limit: 50 }).catch(() => null);
      display = listOf(page, 'items').find(entry => packageId(entry) === packageId(item)) || (item.catalogEntry ? Object.assign({}, item.catalogEntry, item) : item);
    }
    const current = dialog(display.title || packageId(item));
    const banned = display.status === 'banned' || !!display.ban && !installed;
    const compatible = !banned && display.compatible !== false && display.status !== 'incompatible';
    current.body.append(h('p', {}, raw(display.summary || '')), facts([
      ['Тип', kindItem(display.kind)], ['Для пакета', isMod(display) ? (display.targetTitle || display.extends) + (display.targetVersion ? ' ' + display.targetVersion : '') : ''], ['Версия', display.version], ['Установлена', installed && installed.version], ['Выпуск от', display.updated], ['Автор', display.publisher], ['Лицензия', licenseName(display.license)], ['Источник', display.sourceTitle || sourceName(item.sourceId)], ['Загрузка', display.archive && bytes(display.archive.size)], ['После распаковки', display.archive && bytes(display.archive.unpackedSize)]
    ]));
    if (Array.isArray(display.tags) && display.tags.length) current.body.append(h('div', { class: 'store-meta', 'data-tags': '' }, display.tags.map(tag => h('span', { class: 'store-tag' }, raw('#' + tag)))));
    if (display.compatibility) current.body.append(note(tr('API Axiko: от {}', display.compatibility.minAxikoApi) + Object.keys(display.compatibility).filter(key => key !== 'minAxikoApi').map(key => ' · ' + kindTitle(display.kind) + ': ' + display.compatibility[key]).join('')));
    if (display.ban) current.body.append(banNotice(display.ban));
    else if (!compatible) current.body.append(h('p', { class: 'store-notice danger' }, raw(display.compatibilityError || tr('Пакет несовместим с установленной версией Axiko.'))));
    (Array.isArray(display.previousBans) ? display.previousBans : []).forEach(ban => current.body.append(banNotice(ban, true)));
    if (installed && installed.review) current.body.append(installReview(installed.review));
    if (installed && installed.localModified) current.body.append(h('p', { class: 'store-notice' }, tr('В пакете есть ваши доработки. Перед обновлением покажем изменения и возможные конфликты.')));
    if (!installed && unmanaged(display)) current.body.append(h('p', { class: 'store-notice', 'data-unmanaged-note': '' }, tr('Этот модуль уже стоит на устройстве, но установлен не через магазин. Каталог не знает его версии и не обновляет его. Примите его под управление магазина: файлы, совпавшие с выпуском, останутся как есть, по остальным решите вы.')));
    const standing = isMod(display) && (display.status === 'installed' || display.status === 'update');
    if (isMod(display)) current.body.append(h('p', { class: 'store-notice', 'data-mod-note': '' }, tr('Доработка ставится поверх пакета и меняет его файлы. Если у вас та же версия пакета, на которой её сделал автор, и те же файлы, она накладывается как есть. Иначе её переносит на ваш пакет агент: для этого нужна модель, а результат может отличаться от образца.')));
    if (display.status && display.details) { const box = h('div', { class: 'store-about', 'aria-busy': 'true' }); current.body.append(box); about(current, box, display); }
    if (display.status && !isMod(display)) { const box = h('div', { class: 'store-about' }); current.body.append(box); modsOf(current, box, display, installed); }
    const offered = compatible && display.status && display.status !== 'targetMissing' && !isMod(display) && (!installed || display.status === 'update' || display.updateAvailable);
    const set = offered && (listOf(display, 'dependencies').length || listOf(display, 'optionalDependencies').length) ? setSection(current, display) : null;
    if (set) current.body.append(set.node);
    current.body.append(note(tr('Перед установкой загрузим конкретную версию, проверим структуру и хеши. Код пакета на этом шаге не запускается.')));
    const controls = h('div', { class: 'store-dialog-actions' });
    if (standing) {
      const newer = display.status === 'update' && compatible;
      if (newer) controls.append(button(tr('Подготовить обновление'), event => prepare(display, event.currentTarget), { class: 'btn primary', id: 'store-prepare' }));
      controls.append(button(tr('Снять доработку'), event => removeMod(display.installationKey, display.modKey, event.currentTarget), { class: newer ? 'btn' : 'btn primary', id: 'store-remove-mod' }));
    }
    else if (compatible && display.status && display.status !== 'targetMissing' && (!installed || display.status === 'update' || display.updateAvailable)) controls.append(button(tr(installed ? 'Подготовить обновление' : unmanaged(display) ? 'Принять под управление магазина' : 'Подготовить установку'), event => set ? installSet(display, set, event.currentTarget) : prepare(display, event.currentTarget), { class: 'btn primary', id: 'store-prepare' }));
    if (installed && entryPath(installed)) controls.append(button(tr('Открыть пакет'), () => { closeDialog(); openInstalled(installed); }));
    if (installed && !isMod(display) && installed.localModified) controls.append(button(tr('Поделиться доработкой'), () => shareMod(installed), { id: 'store-share-mod' }));
    if (installed && installed.rollbackAvailable) controls.append(button(tr('Вернуть предыдущую версию'), event => operation('prepare-rollback', event.currentTarget, async () => {
      const plan = await api('rollback', installationKey(installed)); state.pending = plan; showPlan(plan); renderPending();
    }), { id: 'store-rollback' }));
    current.footer.append(controls);
  }
  async function prepare(item, control) {
    await operation('prepare-' + item.sourceId + ':' + packageId(item), control, async () => {
      const current = state.dialog || dialog(tr('Подготовка пакета'));
      const progress = packageProgress();
      current.footer.querySelector('.store-package-progress')?.remove();
      current.footer.prepend(progress.node);
      try {
        const plan = await requestPreparation(item, progress.paint);
        state.pending = plan; renderPending();
        progress.paint({ phase: 'review' });
        // An archive that was already reviewed brings its warnings along.
        const report = await api('review', plan.id).catch(() => null);
        if (state.dialog === current) showPlan(plan, report || undefined); else status(tr('Пакет подготовлен. Можно продолжить установку.'));
      } catch (error) {
        if (state.dialog === current) progress.fail(errorText(error));
        else status(errorText(error), true);
      }
    });
  }
  function discardButton(plan, text, options) {
    return button(text, event => operation('discard-' + plan.id, event.currentTarget, async () => {
      await api('discard', plan.id);
      if (state.pending?.id === plan.id) state.pending = null;
      if (state.reviewTask?.planId === plan.id) state.reviewTask = null;
      state.plans = state.plans.filter(item => item.id !== plan.id);
      if (state.dialog?.planId === plan.id) closeDialog();
      renderPending();
      await load({ keepStatus: true });
      status(tr('Пакет не установлен. Подготовленный план убран.'));
    }), options);
  }
  function renderPending() {
    const node = $('store-pending');
    const plan = state.pending && pendingPlan(state.pending) ? state.pending : state.plans.find(pendingPlan);
    node.hidden = !plan; if (!plan) { node.replaceChildren(); return; }
    const reviewRunning = state.reviewTask?.planId === plan.id;
    const heading = plan.status === 'carrying' ? (plan.carryTask?.status === 'running' ? 'Агент переносит доработку' : 'Доработка ждёт переноса')
      : reviewRunning ? 'Агент проверяет пакет' : 'Подготовленная установка';
    node.replaceChildren(h('div', { class: 'store-pending' },
      h('div', {}, h('strong', {}, tr(heading)), h('p', {}, raw((plan.title || plan.manifest?.id || plan.packageId || '') + ' · ' + (plan.version || '')))),
      h('div', { class: 'store-pending-actions' },
        button(tr('Продолжить'), event => openPlan(plan.id, event.currentTarget), { id: 'store-resume-plan', class: 'btn primary small' }),
        discardButton(plan, tr('Убрать подготовленный план'), { id: 'store-discard-pending' }))));
  }
  function readableStatus(value) { return tr(({ pass: 'Проверка завершена: находок нет', needsAttention: 'Найдены подозрения: решение за вами', reject: 'Нарушение правил: выпуск забанен', running: 'Агент проверяет пакет', pending: 'Проверка ещё не завершена', applied: 'Установка завершена' })[value] || value || 'Проверка ещё не завершена'); }
  function reviewCard(report, task, brief) {
    const stopped = report.agentStatus === 'stopped' || task && task.status === 'stopped';
    const waiting = ['pending','running'].includes(report.status), earlier = waiting && report.inherited && report.inherited.status === 'needsAttention' ? report.inherited : null;
    const shown = earlier || report;
    const card = h('section', { class: 'store-review ' + (shown.status || ''), 'data-review-status': report.status || 'pending', 'data-review-inherited': earlier ? 'true' : 'false' },
      h('strong', {}, earlier ? tr('Прежняя проверка этого выпуска нашла подозрения') : stopped && waiting ? tr('Проверка остановлена') : report.status === 'reject' && report.banned === false ? tr('Нарушение правил при переносе: план отклонён, выпуск автора не забанен') : readableStatus(report.status)));
    if (stopped && waiting && !earlier) card.append(note(tr('Можно открыть диалог или запустить проверку заново. Пакет пока не установлен.')));
    if (shown.summary) card.append(note(raw(shown.summary)));
    const findings = Array.isArray(shown.findings) ? shown.findings : [];
    if (findings.length && !brief) card.append(findingList(findings));
    if (Array.isArray(shown.unknowns) && shown.unknowns.length) card.append(h('div', { class: 'store-unknowns' }, h('strong', {}, tr('Не проверено')), h('ul', { class: 'store-plain-list' }, shown.unknowns.map(text => h('li', {}, raw(text))))));
    if (shown.ownerDecision) card.append(note(tr('Вы решили установить этот выпуск, несмотря на предупреждения: {}', ui.ago(Number(shown.ownerDecision.at)))));
    if (task && task.thread) card.append(button(tr('Открыть диалог с агентом'), () => operation('open-review', null, () => openReviewChat(task)), { id: 'store-open-review' }));
    return card;
  }
  function showPlan(plan, report, reviewError) {
    const previous = state.dialog, origin = previous && previous.origin;
    const adoption = !!plan.adoption, mod = plan.mod || null, removal = !!(mod && mod.removal);
    const current = dialog(plan.status === 'applied' ? tr('Готово') : tr(plan.rollback || plan.operation === 'rollback' ? 'Возврат версии' : removal ? 'Снятие доработки' : mod && plan.status === 'carrying' ? 'Перенос доработки' : mod ? 'Установка доработки' : adoption ? 'Принятие под управление магазина' : 'Проверка перед установкой'));
    if (origin) current.origin = origin; current.planId = plan.id;
    state.pending = plan; renderPending();
    const manifest = plan.manifest || {}, conflicts = Array.isArray(plan.conflicts) ? plan.conflicts.filter(c => !c.resolved) : [];
    const blockers = Array.isArray(plan.blockers) ? plan.blockers : [];
    const blocked = plan.status === 'blocked' || blockers.length > 0;
    const changes = Array.isArray(plan.changes) ? plan.changes : [];
    const about = facts([['Пакет', plan.title || manifest.id || plan.packageId], ['Версия', plan.version || manifest.version], ['Автор', manifest.publisher], ['Лицензия', licenseName(manifest.license)]]);
    current.body.append(about);
    if (plan.status === 'applied') {
      current.body.append(h('p', { class: 'store-notice' }, removal ? tr('Доработка снята: файлы пакета «{}» такие, какими были до неё. Сохранения и настройки на месте.', mod.targetTitle || mod.extends || '') : mod ? tr('Доработка установлена поверх пакета «{}». Сохранения и настройки на месте; снять её можно в карточке пакета.', mod.targetTitle || mod.extends || '') : tr(adoption ? 'Модуль принят под управление магазина: теперь каталог знает его версию и покажет обновления. Сохранения, настройки и оставленные вами файлы на месте.' : 'Пакет установлен. Сохранения, настройки и сохранённые локальные правки остались на месте.')));
      const completedReport = report || plan.review;
      if (completedReport && completedReport.completed && completedReport.historicalOnly) current.body.append(reviewCard(completedReport, plan.reviewTask || completedReport));
      const installed = state.installed.find(item => installationKey(item) === plan.installationKey);
      current.footer.append(entryPath(installed || plan) ? button(tr('Открыть пакет'), () => { closeDialog(); openInstalled(installed || plan); }, { class: 'btn primary' }) : button(tr('Готово'), closeDialog, { class: 'btn primary' })); return;
    }
    const task = plan.reviewTask || (state.reviewTask && state.reviewTask.planId === plan.id ? state.reviewTask : null);
    const currentReport = report || plan.review;
    const discard = (text, options) => discardButton(plan, text, options);
    if (plan.status === 'banned' || plan.ban) {
      // A banned release has one way out of this dialog: away. Lifting the ban is in «Источники».
      current.root.setAttribute('data-plan-banned', '');
      if (currentReport && currentReport.status === 'reject') current.body.append(reviewCard(currentReport, task, true));
      current.body.append(banNotice(plan.ban || {}));
      current.footer.append(h('div', { class: 'store-dialog-actions' }, discard(tr('Убрать подготовленный план'), { class: 'btn primary', id: 'store-discard' })));
      return;
    }
    (Array.isArray(plan.previousBans) ? plan.previousBans : []).forEach(ban => current.body.append(banNotice(ban, true)));
    current.body.append(note(removal ? tr('Файлы пакета «{}» вернутся к тому, какими были до доработки. Личные данные и сохранения не затрагиваются.', mod.targetTitle || mod.extends || '')
      : mod && plan.status === 'carrying' ? tr('Доработка ещё не перенесена на ваш пакет «{}» {}. Личные данные и сохранения не затрагиваются.', mod.targetTitle || mod.extends || '', mod.targetVersion || '')
      : mod && mod.carry ? tr('Доработка перенесена агентом на ваш пакет «{}» {}. Результат может отличаться от образца автора. Личные данные и сохранения не затрагиваются.', mod.targetTitle || mod.extends || '', mod.targetVersion || '')
      : mod && mod.replaces ? tr('Новая версия доработки заменяет прежнюю {} на пакете «{}» {}: версия пакета та же, файлы совпали. Личные данные и сохранения не затрагиваются.', mod.replaces, mod.targetTitle || mod.extends || '', mod.targetVersion || '')
      : mod ? tr('Доработка накладывается на пакет «{}» {} как у автора: версия та же, файлы совпали. Личные данные и сохранения не затрагиваются.', mod.targetTitle || mod.extends || '', mod.targetVersion || '')
      : adoption ? tr('Модуль уже стоит на устройстве. Файлов, совпавших с выпуском {}: {}. Личные данные и сохранения не заменяются.', plan.version || manifest.version || '', Number(plan.matchingFiles) || 0) : tr('Обновляется код пакета. Личные данные и сохранения не заменяются.')));
    if (blocked) current.body.append(h('div', { class: 'store-notice danger', 'data-plan-blocked': '' }, h('strong', {}, tr('Сначала нужно устранить препятствия')), h('ul', { class: 'store-plain-list' }, blockers.length ? blockers.map(reason => h('li', {}, raw(typeof reason === 'string' ? reason : reason.message || reason.reason || JSON.stringify(reason)))) : h('li', {}, tr('Подготовьте пакет заново после обновления источника.')))));
    const carry = mod && !removal && mod.carry ? mod.carry : null;
    if (carry && plan.status !== 'carrying' && mod.report) current.body.append(carryReport(mod));
    if (carry && (plan.status === 'carrying' || blocked && carry.state === 'open')) {
      // The sample does not fit as it is. Nothing is laid over until an agent has carried the mod over, in a
      // conversation of its own, and the owner has looked at what came of it.
      const job = plan.carryTask || null, running = !!job && job.status === 'running';
      state.carryShown = job ? job.status : '';
      current.root.setAttribute('data-plan-carrying', running ? 'running' : job ? 'stopped' : 'waiting');
      current.body.append(h('div', { class: 'store-notice', 'data-carry-reasons': '' }, h('strong', {}, tr('Эту доработку нельзя наложить как у автора')),
        h('ul', { class: 'store-plain-list' }, (Array.isArray(carry.reasons) ? carry.reasons : []).map(reason => h('li', {}, raw(reason))))));
      current.body.append(note(tr('Агент перенесёт доработку на ваш пакет: прочитает задание и образец автора, сохранит ваши правки и при необходимости спросит вас. Для этого нужна модель и запросы к ней, а результат может отличаться от образца. Пакет не меняется, пока вы не посмотрите изменения и не установите их.')));
      if (running) current.body.append(h('p', { class: 'store-notice', 'data-carry-running': '' }, tr('Агент переносит доработку. Его вопросы появятся в диалоге с ним.')));
      else if (job) current.body.append(h('p', { class: 'store-notice', 'data-carry-stopped': '' }, tr('Перенос остановлен и не сдан. Его можно продолжить: сделанное сохранено.')));
      const start = button(tr(job ? 'Продолжить перенос' : 'Перенести с агентом'), event => operation('carry-' + plan.id, event.currentTarget, async () => {
        const started = await api('mod.carryStart', plan.id);
        const fresh = await api('plan', plan.id); state.pending = fresh; showPlan(fresh);
        try { await openReviewChat(started); } catch (error) { dialogStatus(tr('Перенос идёт, но чат открыть не удалось: {}', errorText(error)), true); }
      }), { class: 'btn primary', id: 'store-carry-start', disabled: blocked });
      const open = job && job.thread ? button(tr('Открыть диалог с агентом'), () => operation('open-review', null, () => openReviewChat(job)), { id: 'store-open-carry', class: running ? 'btn primary' : 'btn' }) : null;
      current.footer.append(h('div', { class: 'store-dialog-actions' }, [discard(tr('Не устанавливать'), { id: 'store-discard' }), running ? null : start, open].filter(Boolean)));
      if (running) watchCarry(plan.id);
      return;
    }
    if (Array.isArray(plan.dependencies) && plan.dependencies.length) current.body.append(h('details', { open: blocked }, h('summary', {}, tr('Зависимости: {}', plan.dependencies.length)), h('ul', { class: 'store-plain-list' }, plan.dependencies.map(item => h('li', {}, raw(item.id + ' ' + (item.version || '')), ' · ', tr(item.satisfied ? 'Установлено' : item.optional ? 'Необязательная связь' : 'Не установлено'))))));
    if (plan.rollback || plan.operation === 'rollback') current.body.append(h('p', { class: 'store-notice' }, tr('Возвращается предыдущий код. Данные сохраняются; старый код может не поддерживать более новый формат сохранения.')));
    if (conflicts.length) {
      // One file: the owner's copy stays, or the release's own file takes its place. Both go through the
      // shell, which checks the hash the choice was made about; a snapshot is taken before anything is replaced.
      const settle = (conflict, incoming) => incoming
        ? api('resolve', plan.id, conflict.path, conflict.localSha || conflict.localHash || 'missing', null, false, true)
        : api('resolve', plan.id, conflict.path, conflict.localSha || conflict.localHash || 'missing', null, true);
      const one = (conflict, incoming) => event => operation('resolve-' + plan.id, event.currentTarget, async () => { const next = await settle(conflict, incoming); state.pending = next; showPlan(next); });
      const every = incoming => event => operation('resolve-' + plan.id, event.currentTarget, async () => {
        let next = plan;
        try { for (const conflict of conflicts) next = await settle(conflict, incoming); }
        finally { state.pending = next; showPlan(next); }
      });
      current.body.append(h('p', { class: 'store-notice' }, tr(removal
        ? 'Эти файлы меняли уже после доработки. Выберите для каждого: оставить как сейчас или вернуть, каким он был до неё. Ничего не заменено.'
        : adoption
        ? 'Эти файлы у вас отличаются от выпуска магазина, и неизвестно, чья версия новее. Выберите для каждого, что оставить. Ничего не заменено; перед заменой будет сделан снимок.'
        : 'Есть конфликт с вашими доработками. Сохраните свою версию файла, возьмите версию магазина или поручите агенту разобраться. Ничего не заменено.')));
      if (conflicts.length > 1) current.body.append(h('div', { class: 'store-dialog-actions', 'data-resolve-all': '' },
        button(tr(removal ? 'Вернуть все прежние' : 'Взять все из магазина'), every(true), { 'data-take-all': '' }), button(tr(removal ? 'Оставить все как сейчас' : 'Оставить все мои'), every(false), { 'data-keep-all': '' })));
      current.body.append(h('div', { class: 'store-plan-list' }, conflicts.map(conflict => h('div', { class: 'store-plan-file store-plan-conflict', 'data-conflict': conflict.path },
        h('div', { class: 'grow' }, h('code', {}, raw(conflict.path)), note(tr(removal ? 'Изменён после доработки' : adoption ? 'Отличается от выпуска магазина' : 'Изменён и у вас, и в новой версии'))),
        h('div', { class: 'store-plan-choice' },
          button(tr(removal ? 'Оставить как сейчас' : adoption ? 'Оставить мою' : 'Сохранить мою версию'), one(conflict, false), { 'data-keep-local': conflict.path }),
          button(tr(removal ? 'Вернуть прежний' : 'Взять из магазина'), one(conflict, true), { 'data-take-incoming': conflict.path }))))));
    }
    const preserved = changes.filter(change => change.localModified || /preserv|keep|local/i.test(change.kind || ''));
    if (preserved.length && !adoption) current.body.append(note(tr('Локальных правок будет сохранено: {}', preserved.length)));
    const extras = adoption ? changes.filter(change => change.kind === 'keep-local') : [];
    if (extras.length) current.body.append(note(tr('Ваших файлов, которых нет в выпуске, останется: {}', extras.length)));
    const fileList = h('details', {}, h('summary', {}, tr('Изменения файлов: {}', changes.length)), h('ul', { class: 'store-plain-list' }, changes.map(change => h('li', {}, h('code', {}, raw(change.path)), ' · ', raw(change.kind || change.action || '')))));
    current.body.append(fileList);
    const requests = (manifest.capabilities || []).concat((manifest.networkDomains || []).map(domain => 'https://' + domain));
    if (requests.length) current.body.append(h('details', {}, h('summary', {}, tr('Заявленные возможности и сеть: {}', requests.length)), h('ul', { class: 'store-plain-list' }, requests.map(item => h('li', {}, raw(item))))));
    current.body.append(h('p', { class: 'store-notice' }, tr('Этот пакет выполняется с возможностями Axiko. Изоляция доступа модулей пока не включена. Проверка агентом помогает изучить код, но не создаёт такую изоляцию.')));
    if (reviewError) dialogStatus(tr('Не удалось получить состояние проверки: {}', reviewError), true);
    const agentRunning = !!task && task.status !== 'stopped' && (!currentReport || currentReport.agentStatus !== 'stopped');
    const decisionUnavailable = blocked || agentRunning || Boolean(reviewError);
    // Suspicions leave the decision to the owner: the report itself, or the last one made about this same archive.
    const verdict = currentReport && currentReport.status === 'pending' && currentReport.inherited ? currentReport.inherited : currentReport;
    const warned = !!verdict && verdict.status === 'needsAttention';
    if (currentReport && (currentReport.status !== 'pending' || currentReport.inherited || task) || task) {
      const card = reviewCard(currentReport || { status: 'running' }, task);
      // What the owner has to decide about is read first, before the lists of files.
      if (warned) about.after(card); else current.body.append(card);
    }
    const ackKey = plan.id + ':' + plan.digest;
    const ack = h('input', { type: 'checkbox', id: 'store-trust-ack', checked: state.acknowledged.has(ackKey) });
    const direct = button(tr(plan.rollback || plan.operation === 'rollback' ? 'Вернуть версию' : removal ? 'Снять доработку' : mod ? 'Установить доработку' : adoption ? 'Принять модуль' : 'Установить'), event => operation('apply-' + plan.id, event.currentTarget, async () => {
      if (!state.acknowledged.has(ackKey) || conflicts.length || decisionUnavailable) return;
      current.locked = true; current.close.disabled = true; dialogStatus(tr('Устанавливаем проверенный пакет…'));
      try {
        const result = await api('apply', plan.id, plan.digest, true);
        const completed = Object.assign({}, plan, result, { id: plan.id, status: 'applied' });
        state.pending = completed; state.reviewTask = null;
        current.locked = false; current.close.disabled = false; await load({ keepStatus: true }); showPlan(completed); status(tr('Установка завершена'));
      } finally { current.locked = false; current.close.disabled = false; }
    }), { class: 'btn primary', id: 'store-apply', disabled: decisionUnavailable || !ack.checked || conflicts.length > 0 || currentReport && currentReport.status === 'reject' });
    const agent = button(tr(warned ? 'Проверить заново с агентом' : 'Проверить и установить с агентом'), event => operation('review-' + plan.id, event.currentTarget, async () => {
      if (!state.acknowledged.has(ackKey) || decisionUnavailable) return;
      const started = await api('reviewStart', plan.id, true); state.reviewTask = Object.assign({ planId: plan.id }, started); showPlan(plan, { status: 'running' }); schedulePoll();
      // The conversation is shown at once, over this dialog; the card under it keeps the status.
      try { await openReviewChat(started); } catch (error) { dialogStatus(tr('Проверка идёт, но чат открыть не удалось: {}', errorText(error)), true); }
    }), { id: 'store-review-agent', disabled: decisionUnavailable || !ack.checked });
    ack.addEventListener('change', () => {
      if (ack.checked) state.acknowledged.add(ackKey); else state.acknowledged.delete(ackKey);
      direct.disabled = decisionUnavailable || !ack.checked || conflicts.length > 0 || currentReport && currentReport.status === 'reject';
      agent.disabled = decisionUnavailable || !ack.checked;
    });
    const trust = h('label', { class: 'store-trust' }, ack, h('span', {}, tr('Разрешаю запуск этого пакета с возможностями Axiko'), h('small', {}, tr('Для этой версии и показанного плана установки.'))));
    // Taking a mod off brings back files that were there before: there is nothing new for an agent to review.
    if (removal || !warned) {
      current.footer.append(trust, h('div', { class: 'store-dialog-actions' },
        discard(tr('Убрать подготовленный план'), { id: 'store-discard' }), direct, removal ? null : agent));
      return;
    }
    // The agent does not install a release it has doubts about, and no page or model can say yes for the owner:
    // the shell asks in its own dialog, bound to this plan and digest.
    const accept = button(tr('Установить, несмотря на предупреждения'), event => operation('accept-' + plan.id, event.currentTarget, async () => {
      if (conflicts.length || decisionUnavailable) return;
      current.locked = true; current.close.disabled = true; dialogStatus(tr('Подтвердите решение в окне Axiko на экране телефона.'));
      try {
        const result = await api('acceptWarnings', plan.id, plan.digest);
        if (!result || result.ok === false || result.status === 'cancelled') { dialogStatus(tr('Пакет не установлен: решение не подтверждено.')); return; }
        state.reviewTask = null; current.locked = false; current.close.disabled = false;
        await load({ keepStatus: true });
        const [fresh, done] = await Promise.all([api('plan', plan.id), api('review', plan.id)]);
        showPlan(fresh, done); status(tr('Пакет установлен с предупреждениями'));
      } finally { current.locked = false; current.close.disabled = false; }
    }), { class: 'btn danger', id: 'store-accept-warnings', disabled: decisionUnavailable || conflicts.length > 0 });
    current.footer.append(h('p', { class: 'store-note', id: 'store-warned-note' }, tr('Агент не устанавливает пакет с подозрениями. Решение за вами.')),
      h('div', { class: 'store-dialog-actions' }, discard(tr('Не устанавливать'), { class: 'btn primary', id: 'store-decline' }), accept),
      h('details', { class: 'store-recheck' }, h('summary', {}, tr('Проверить ещё раз')), trust, h('div', { class: 'store-dialog-actions' }, agent)));
  }
  function visible() { return state.visible && !document.hidden; }
  // What the agent says of a mod it carried over: read before the lists of files, like a review's findings.
  function carryReport(mod) {
    const report = mod.report || {}, list = value => Array.isArray(value) ? value : [];
    const card = h('section', { class: 'store-review', 'data-carry-report': '' }, h('strong', {}, tr('Отчёт о переносе')), note(raw(report.summary || '')));
    const section = (title, items, key, open) => { if (items.length) card.append(h('details', { 'data-carry': key, open: !!open }, h('summary', {}, tr(title, items.length)), h('ul', { class: 'store-plain-list' }, items))); };
    const paths = value => list(value).map(path => h('li', {}, h('code', {}, raw(path))));
    section('Сделано иначе, чем у автора: {}', list(report.adapted).map(item => h('li', {}, h('code', {}, raw(item.path)), ' — ', raw(item.note))), 'adapted', true);
    section('Не перенесено: {}', list(report.skipped).map(text => h('li', {}, raw(text))), 'skipped', true);
    section('Здесь были ваши правки, посмотрите внимательнее: {}', paths(mod.ownerEdits), 'owner', true);
    section('Перенесено без исходного вида файла, посмотрите внимательнее: {}', paths(report.withoutBase), 'without-base', true);
    section('Вопросы к вам: {}', list(report.questions).map(text => h('li', {}, raw(text))), 'questions', false);
    section('Взято у автора как есть: {}', paths(report.verbatim), 'verbatim', false);
    return card;
  }
  // While the agent carries a mod over, the open plan is asked again now and then: when the work is handed in
  // or left, the dialog shows it without the owner having to reopen it.
  function watchCarry(planId) {
    if (state.carryPoll) clearTimeout(state.carryPoll);
    state.carryPoll = setTimeout(async () => {
      state.carryPoll = null;
      if (!visible() || !state.dialog || state.dialog.planId !== planId) return;
      try {
        const fresh = await api('plan', planId);
        if (!state.dialog || state.dialog.planId !== planId) return;
        if (fresh.status !== 'carrying' || (fresh.carryTask ? fresh.carryTask.status : '') !== state.carryShown) { state.pending = fresh; showPlan(fresh, await api('review', planId).catch(() => null)); return; }
      } catch (error) { return; }
      watchCarry(planId);
    }, 4000);
  }
  function schedulePoll() {
    if (state.poll) clearTimeout(state.poll); state.poll = null;
    if (!visible() || !state.reviewTask) return;
    state.poll = setTimeout(pollReview, 5000);
  }
  async function pollReview() {
    state.poll = null; if (!visible() || !state.reviewTask) return;
    const task = state.reviewTask;
    try {
      const [plan, report] = await Promise.all([api('plan', task.planId), api('review', task.planId)]);
      if (!state.reviewTask || state.reviewTask.planId !== task.planId) return;
      state.pending = plan;
      if (plan.status === 'applied') { state.reviewTask = null; await load({ keepStatus: true }); status(tr('Агент проверил и установил пакет')); }
      else if (['reject','needsAttention'].includes(report.status) || report.agentStatus === 'stopped') state.reviewTask = null;
      if (plan.status === 'banned' && !state.bans.some(ban => ban.artifactSha256 === plan.artifactSha256)) await load({ keepStatus: true });
      if (state.dialog && state.dialog.planId === task.planId) {
        // Poll results only replace the dialog when report or plan materially changed.
        const signature = JSON.stringify([plan.digest,plan.status,report]);
        if (state.dialog.reviewSignature !== signature) { showPlan(Object.assign({}, plan, { reviewTask: plan.reviewTask || Object.assign({}, task, { status: report.agentStatus || task.status }) }), report); if (state.dialog) state.dialog.reviewSignature = signature; }
      }
      renderPending();
    } catch (error) { status(tr('Не удалось получить состояние проверки: {}', errorText(error)), true); }
    schedulePoll();
  }
  document.querySelectorAll('.store-tabs [data-tab]').forEach(node => node.addEventListener('click', () => pickTab(node.dataset.tab)));
  document.querySelector('.store-tabs').addEventListener('keydown', event => {
    if (!['ArrowLeft','ArrowRight','Home','End'].includes(event.key)) return;
    const buttons = [...document.querySelectorAll('.store-tabs [data-tab]')], index = buttons.indexOf(event.target); if (index < 0) return;
    event.preventDefault(); const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1 : (index + (event.key === 'ArrowRight' ? 1 : buttons.length - 1)) % buttons.length;
    pickTab(buttons[next].dataset.tab, true); buttons[next].scrollIntoView({ block: 'nearest', inline: 'nearest' });
  });
  const again = () => { if (listed()) relist(); else render(); };
  const remember = (key, value) => { Promise.resolve(axiko.native('pref.set', key, value)).catch(() => {}); };
  let typing = null;
  $('store-search').addEventListener('input', event => { state.query = event.target.value.trim().toLocaleLowerCase(); if (typing) clearTimeout(typing); typing = setTimeout(again, listed() ? 250 : 0); });
  $('store-kind').addEventListener('change', event => { state.kind = event.target.value; again(); });
  $('store-source').addEventListener('change', event => { state.source = event.target.value; again(); });
  $('store-tag').addEventListener('change', event => { state.tag = event.target.value; again(); });
  $('store-sort').addEventListener('change', event => { state.sort = event.target.value; remember('store.sort', state.sort); again(); });
  document.querySelectorAll('#store-view [data-view]').forEach(node => node.addEventListener('click', () => {
    state.view = node.dataset.view; remember('store.view', state.view);
    const grid = $('store-list'); if (grid) grid.dataset.view = state.view; facets();
  }));
  $('store-reload').addEventListener('click', refreshSources); $('store-back').addEventListener('click', () => axiko.back());
  document.addEventListener('visibilitychange', schedulePoll);
  window.addEventListener('pagehide', () => { if (state.poll) clearTimeout(state.poll); state.poll = null; });
  if (axiko.on) {
    axiko.on('app.visible', event => { state.visible = !event || event.on !== false; schedulePoll(); });
    // While picked updates are installed one by one, each install says the store changed: the list is read once, when they are done.
    axiko.on('store.changed', () => { if (visible() && !running()) load({ keepStatus: true }).catch(error => status(errorText(error), true)); });
  }
  // How the list looks is the owner's habit, kept between visits.
  Promise.all([axiko.native('pref.get', 'store.view', 'grid'), axiko.native('pref.get', 'store.sort', 'title')]).then(([view, sort]) => {
    if (['grid', 'list', 'compact'].includes(view)) state.view = view;
    if (['title', 'updated'].includes(sort)) state.sort = sort;
  }).catch(() => {}).then(() => load()).catch(error => { state.loaded = true; state.listing = false; render(); status(errorText(error), true, () => load()); }).then(() => ui.tour && ui.tour.offer('store', [
    { target: '#store-tab-catalog', title: 'Каталог', text: 'Готовые модули и игры из подключённых источников. Установка идёт через план: сначала видно, какие файлы изменятся, и только потом что-то меняется.' },
    { target: '#store-tab-sources', title: 'Источники', text: 'Откуда берётся каталог. Источник — это репозиторий с модулями; добавляйте только те, авторам которых доверяете: пакеты работают с возможностями всего приложения.' },
    { target: '#store-tab-updates', title: 'Обновления и откат', text: 'Новые версии установленного. Отметьте нужные и обновите их разом: пакет с конфликтом ваших правок или с подозрениями проверки останется вам на решение. Данные и правки сохраняются, а прежнюю версию можно вернуть.' },
  ]));
})();

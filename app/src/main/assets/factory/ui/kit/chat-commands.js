(() => {
  'use strict';

  const commandLine = /^\/([a-z][a-z0-9-]*|)(?:[ \t]+([\s\S]*))?$/i;
  const tr = text => window.ui?.t?.(text) || text;

  function element(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text != null) node.textContent = text;
    return node;
  }

  function button(className, label, icon) {
    const node = element('button', className);
    node.type = 'button';
    if (icon && window.ui) node.append(ui.icon(icon));
    else node.textContent = tr(label);
    node.setAttribute('aria-label', tr(label));
    node.title = tr(label);
    return node;
  }

  function parse(text) {
    const match = String(text).match(commandLine);
    if (!match || !match[1] && match[2] != null) return null;
    return { name: match[1].toLowerCase(), args: match[2] ?? '', hasArgs: match[2] != null };
  }

  function literal(text) {
    return text.startsWith('//') ? text.slice(1) : text;
  }

  let widgetId = 0;

  function mount({ input, container, request, actions, current, complete = () => '', changed = () => {}, error = () => {} }) {
    const listId = 'chat-command-items-' + ++widgetId;
    const list = element('div', 'chat-command-items');
    list.id = listId;
    list.setAttribute('role', 'listbox');
    list.setAttribute('aria-label', tr('Команды'));
    const message = element('p', 'chat-command-message');
    message.setAttribute('role', 'status');
    container.classList.add('chat-command-popup');
    container.replaceChildren(list, message);
    container.hidden = true;
    input.setAttribute('aria-controls', listId);
    input.setAttribute('aria-autocomplete', 'list');
    input.setAttribute('aria-expanded', 'false');

    let rows = [];
    let entries = [];
    let listScope;
    let listing;
    let timer;
    let serial = 0;
    let active = -1;
    let composing = false;
    let dismissedValue;
    let running = false;
    let inCommand = Boolean(parse(input.value));
    let picked;

    async function registry() {
      const scope = current?.() ?? '';
      if (listScope === scope && !listing) return entries;
      if (listing?.scope === scope) return listing.promise;
      const task = { scope };
      task.promise = Promise.resolve().then(() => request('list')).then(result => {
        const values = Array.isArray(result) ? result : [];
        if (listing === task) { listScope = scope; entries = values; }
        return values;
      }).finally(() => { if (listing === task) listing = null; });
      listing = task;
      return task.promise;
    }

    function paintActive(move) {
      for (let i = 0; i < list.children.length; ++i) {
        list.children[i].setAttribute('aria-selected', String(i === active));
      }
      if (active < 0) input.removeAttribute('aria-activedescendant');
      else {
        const selected = list.children[active];
        input.setAttribute('aria-activedescendant', selected.id);
        if (move) selected.scrollIntoView({block: 'nearest'});
      }
    }

    function hide() {
      rows = [];
      active = -1;
      container.hidden = true;
      input.setAttribute('aria-expanded', 'false');
      input.removeAttribute('aria-activedescendant');
      changed();
    }

    function show(items, status = '') {
      rows = items;
      active = -1;
      list.replaceChildren(...items.map((row, index) => {
        const option = button('chat-command-item', row.label);
        option.textContent = '';
        option.id = listId + '-' + index;
        option.setAttribute('role', 'option');
        option.tabIndex = -1;
        const title = element('strong', 'chat-command-label', row.label);
        option.append(title);
        if (row.description) option.append(element('small', 'chat-command-description', row.description));
        option.addEventListener('pointerdown', event => event.preventDefault());
        option.addEventListener('click', () => apply(index));
        return option;
      }));
      visibleStatus(status);
      container.hidden = !items.length && !status;
      input.setAttribute('aria-expanded', String(!container.hidden));
      paintActive(false);
      changed();
    }

    function visibleStatus(text) {
      message.textContent = text;
      message.hidden = !text;
      list.hidden = !rows.length;
    }

    function apply(index) {
      const row = rows[index];
      if (!row) return;
      // End the keyboard's edit before replacing the text with a tapped suggestion.
      if (composing) input.blur();
      input.value = row.insert;
      input.focus();
      input.setSelectionRange(input.value.length, input.value.length);
      input.dispatchEvent(new Event('input', { bubbles: true }));
      picked = row.suggestion ? { input: input.value, suggestion: row.suggestion } : null;
      refresh(true);
    }

    async function load(ticket, original, line, scope) {
      try {
        const all = await registry();
        if (ticket !== serial || input.value !== original || scope !== (current?.() ?? '')) return;
        const commands = all.filter(entry => entry.enabled !== false && entry.available !== false);
        if (!line.hasArgs) {
          const candidates = commands.filter(entry => entry.name.startsWith(line.name));
          candidates.sort((a,b) => Number(b.name === line.name) - Number(a.name === line.name));
          show(candidates.map(entry => ({
            label: '/' + entry.name + (entry.argument ? ' ' + tr(entry.argument) : ''),
            description: tr(entry.description),
            insert: '/' + entry.name + (entry.argument ? ' ' : ''),

          })), candidates.length ? '' : tr('Команда не найдена'));
          return;
        }
        const entry = commands.find(item => item.name === line.name);
        if (!entry) { show([], tr('Команда не найдена')); return; }
        if (!entry.suggestions) { hide(); return; }
        const result = await request('suggest', entry.name, line.args.trim());
        if (ticket !== serial || input.value !== original || scope !== (current?.() ?? '')) return;
        const candidates = Array.isArray(result) ? result : [];
        show(candidates.map(item => ({
          label: String(item.label ?? item.value ?? ''),
          description: item.description ? tr(String(item.description)) : '',
          insert: '/' + entry.name + ' ' + String(item.value ?? ''),
          suggestion: item,
        })));
      } catch {
        if (ticket === serial) show([], tr('Не удалось загрузить команды'));
      }
    }

    function refresh(immediate = false) {
      clearTimeout(timer);
      const ticket = ++serial;
      const original = input.value;
      const line = parse(original);
      if (!line || document.activeElement !== input || dismissedValue === original || running) {
        hide();
        return;
      }
      const scope = current?.() ?? '';
      if (line.hasArgs) hide();
      if (immediate) load(ticket, original, line, scope);
      else timer = setTimeout(() => load(ticket, original, line, scope), line.hasArgs ? 110 : 0);
    }

    function reset() {
      ++serial;
      clearTimeout(timer);
      dismissedValue = undefined;
      picked = null;
      listScope = undefined;
      listing = null;
      hide();
    }

    input.addEventListener('input', () => {
      dismissedValue = undefined;
      picked = null;
      const command = Boolean(parse(input.value));
      if (command && !inCommand) {
        listScope = undefined;
        listing = null;
      }
      inCommand = command;
      refresh();
    });
    function invalidate() {
      listScope = undefined;
      listing = null;
      refresh(true);
    }

    input.addEventListener('focus', invalidate);
    input.addEventListener('blur', () => {
      composing = false;
      ++serial;
      clearTimeout(timer);
      hide();
    });
    input.addEventListener('compositionstart', () => { composing = true; refresh(); });
    input.addEventListener('compositionend', () => { composing = false; refresh(true); });
    input.addEventListener('keydown', event => {
      if (composing || event.isComposing || event.keyCode === 229 || container.hidden) return;
      if (event.key === 'Escape') {
        dismissedValue = input.value;
        hide();
      } else if (rows.length && (event.key === 'ArrowDown' || event.key === 'ArrowUp')) {
        const step = event.key === 'ArrowDown' ? 1 : -1;
        if (active < 0) active = step > 0 ? 0 : rows.length - 1;
        else active = (active + step + rows.length) % rows.length;
        paintActive(true);
      } else if (rows.length && !event.shiftKey && !event.ctrlKey && !event.metaKey &&
          (event.key === 'Tab' || event.key === 'Enter' && (active >= 0 || !parse(input.value)?.hasArgs &&
           !entries.some(entry => entry.name === parse(input.value)?.name && entry.enabled !== false && entry.available !== false)))) {
        apply(Math.max(0, active));
      } else return;
      event.preventDefault();
      event.stopImmediatePropagation();
    }, true);

    async function submit() {
      const typed = input.value;
      const line = parse(typed.trimEnd());
      if (!line) return false;
      if (composing || running) return true;
      running = true;
      ++serial;
      hide();
      const scope = current?.() ?? '';
      try {
        const all = await registry();
        if (typed !== input.value || scope !== (current?.() ?? '')) return true;
        const matches = all.filter(item => item.name === line.name);
        const entry = matches.find(item => item.enabled !== false && item.available !== false) || matches[0];
        if (!line.name) { running = false; refresh(true); return true; }
        if (!entry) throw new Error(tr('Команда не найдена'));
        if (entry.enabled === false || entry.available === false) throw new Error(tr(entry.reason || 'Команда сейчас недоступна'));
        const action = entry.builtin ? actions[entry.name] : actions.custom;
        if (!action) throw new Error(tr('Команда сейчас недоступна'));
        const selected = picked?.input === typed ? picked.suggestion : undefined;
        const accepted = await action(line.args.trim(), entry, selected);
        if (accepted !== false && input.value === typed && scope === (current?.() ?? '')) {
          input.value = complete();
          input.dispatchEvent(new Event('input', { bubbles: true }));
        }
      } catch (failure) {
        if (scope === (current?.() ?? '')) error(failure.message || tr('Не удалось выполнить команду'));
      } finally {
        running = false;
      }
      return true;
    }

    return { submit, refresh, reset, invalidate, hide: () => { ++serial; clearTimeout(timer); hide(); } };
  }

  function mark(text, query) {
    const fragment = document.createDocumentFragment();
    const fold = value => value.toLocaleLowerCase().replaceAll('ё', 'е');
    const at = fold(text).indexOf(fold(query));
    if (at < 0) fragment.append(text);
    else fragment.append(text.slice(0, at), element('mark', '', text.slice(at, at + query.length)), text.slice(at + query.length));
    return fragment;
  }

  function search({ button: toggle, container, request, target, changed = () => {} }) {
    const field = element('input', 'input chat-search-field');
    const id = 'chat-search-' + ++widgetId;
    field.type = 'search';
    field.maxLength = 160;
    field.placeholder = tr('Поиск в разговоре');
    field.setAttribute('aria-label', field.placeholder);
    container.id ||= id;
    toggle.setAttribute('aria-controls', container.id);
    const previous = button('icon-btn', 'Предыдущее совпадение', 'back');
    const next = button('icon-btn', 'Следующее совпадение', 'right');
    const closeButton = button('icon-btn', 'Закрыть поиск', 'close');
    const number = element('span', 'chat-search-count');
    number.setAttribute('role', 'status');
    const result = element('p', 'chat-search-result');
    const row = element('div', 'chat-search-row');
    row.append(field, number, previous, next, closeButton);
    container.classList.add('chat-search');
    container.replaceChildren(row, result);
    container.hidden = true;
    toggle.setAttribute('aria-expanded', 'false');
    let timer;
    let serial = 0;
    let total = 0;
    let items = [];
    let selected = -1;
    let match;
    let composing = false;

    function select(index, scroll = true) {
      match?.classList.remove('chat-search-hit');
      match = null;
      selected = index;
      const item = items[index];
      if (item) {
        const query = field.value.trim();
        result.replaceChildren(mark(String(item.excerpt || item.text || ''), query));
        number.textContent = (index + 1) + ' / ' + items.length + (total > items.length ? '+' : '');
        match = target?.(item, query) || null;
        if (match) {
          match.classList.add('chat-search-hit');
          if (scroll) match.scrollIntoView({ block: 'nearest' });
        }
      } else {
        result.replaceChildren();
        number.textContent = '';
      }
      result.hidden = !item || !!match;
      next.disabled = previous.disabled = items.length <= 1;
      changed();
    }

    async function run(ticket, query) {
      try {
        const value = await request(query);
        if (ticket !== serial || container.hidden) return;
        items = Array.isArray(value?.items) ? value.items : [];
        total = Number(value?.total) || items.length;
        select(items.length ? 0 : -1);
        if (!items.length) number.textContent = tr('Совпадений нет');
      } catch {
        if (ticket === serial) number.textContent = tr('Поиск не удался');
      }
    }

    function query() {
      clearTimeout(timer);
      const ticket = ++serial;
      items = [];
      select(-1);
      const text = field.value.trim();
      if (text && !composing) timer = setTimeout(() => run(ticket, text), 120);
    }

    function move(step) {
      if (items.length) select((selected + step + items.length) % items.length);
    }

    function open(text = '') {
      container.hidden = false;
      toggle.setAttribute('aria-expanded', 'true');
      field.value = String(text).slice(0, field.maxLength);
      field.focus();
      query();
      changed();
    }

    function close(restoreFocus = true) {
      ++serial;
      clearTimeout(timer);
      container.hidden = true;
      toggle.setAttribute('aria-expanded', 'false');
      items = [];
      select(-1);
      if (restoreFocus) toggle.focus();
    }

    previous.addEventListener('click', () => move(-1));
    next.addEventListener('click', () => move(1));
    closeButton.addEventListener('click', () => close());
    toggle.addEventListener('click', () => container.hidden ? open() : close());
    field.addEventListener('input', query);
    field.addEventListener('compositionstart', () => { composing = true; });
    field.addEventListener('compositionend', () => { composing = false; query(); });
    field.addEventListener('keydown', event => {
      if (event.isComposing || composing || event.keyCode === 229) return;
      if (event.key === 'Escape') close();
      else if (event.key === 'Enter') move(event.shiftKey ? -1 : 1);
      else return;
      event.preventDefault();
      event.stopPropagation();
    });

    return {
      open, close, reset: () => close(false),
      active: () => !container.hidden,
      reapply: () => { if (!container.hidden && selected >= 0) select(selected, false); },
    };
  }

  window.ChatCommands = { mount, search, parse, literal };
})();

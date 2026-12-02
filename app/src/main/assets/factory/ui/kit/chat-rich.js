(function () {
  'use strict';

  const kit = window.ui;
  const t = value => kit?.t(value) || value;
  const escape = value => String(value ?? '').replace(/[&<>"']/g, character => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  })[character]);

  let markdownParser;
  let markdownLoad;
  let mermaidLoad;
  let mermaidTheme;
  let diagramId = 0;
  let diagramQueue = Promise.resolve();
  let mediaQueue = Promise.resolve();
  const imageCache = new Map();

  function httpsUrl(value) {
    try {
      const url = new URL(value);
      return /^https?:$/.test(url.protocol) && url.hostname && !url.username && !url.password ? url.href : '';
    } catch {
      return '';
    }
  }

  function parser() {
    if (!markdownLoad) markdownLoad = import('/ui/kit/chat-rich-vendor/markdown-it.mjs').then(module => {
      const md = new module.default({ html: false, linkify: true, maxNesting: 20 });
      md.validateLink = value => Boolean(httpsUrl(value));
      md.renderer.rules.link_open = (tokens, index, options, env, renderer) => {
        tokens[index].attrSet('target', '_blank');
        tokens[index].attrSet('rel', 'noopener noreferrer');
        return renderer.renderToken(tokens, index, options);
      };
      md.renderer.rules.image = (tokens, index, options, env, renderer) => {
        const token = tokens[index];
        const label = renderer.renderInlineAsText(token.children, options, env) || t('Изображение');
        const url = httpsUrl(token.attrGet('src') || '');
        if (!url) return escape(label);
        return '<button type="button" class="btn chat-rich-remote-image" data-image-url="' + escape(url) + '">' +
          escape(t('Показать изображение') + ' · ' + label) + '</button>';
      };
      const fence = md.renderer.rules.fence;
      md.renderer.rules.fence = (tokens, index, options, env, renderer) => {
        const token = tokens[index];
        if (token.info.trim().toLowerCase() !== 'mermaid') return fence(tokens, index, options, env, renderer);
        return '<figure class="chat-rich-diagram"><pre><code>' + escape(token.content) + '</code></pre></figure>';
      };
      markdownParser = md;
      return md;
    });
    return markdownLoad;
  }

  function markdown(source) {
    const rawText = String(source ?? '');
    const pending = markdownParser ? '' : ' data-chat-markdown="' + escape(rawText) + '"';
    const html = markdownParser ? markdownParser.render(rawText) : (kit?.md(rawText) || escape(rawText));
    return '<div class="chat-rich-markdown"' + pending + '>' + html + '</div>';
  }

  function allowedDiagram(source) {
    return source.length <= 20_000 &&
      !/^\s*---[\t ]*(?:\r?\n|$)/.test(source) &&
      !/%%\s*\{|^\s*(?:click|links?)\s+|\b(?:img|icon)\s*:|\b(?:href|src)\s*=|@import\b|\burl\s*\(|<\/?(?:img|image|iframe|script|style|link)\b|(?:https?|javascript|file):\/|data:(?:image|text)|\/\/[^/\s]/im.test(source);
  }

  async function drawDiagram(figure, source, actions) {
    if (!figure.isConnected) return;
    try {
      if (!allowedDiagram(source)) throw new Error(t('Этот синтаксис Mermaid здесь не поддерживается.'));
      mermaidLoad ||= import('/ui/kit/chat-rich-vendor/mermaid.esm.mjs').then(module => module.default);
      const mermaid = await mermaidLoad;
      if (!figure.isConnected) return;
      const dark = getComputedStyle(document.documentElement).colorScheme.includes('dark') ||
        window.matchMedia('(prefers-color-scheme: dark)').matches;
      const theme = dark ? 'dark' : 'default';
      if (mermaidTheme !== theme) {
        mermaid.initialize({
          startOnLoad: false, securityLevel: 'strict', logLevel: 'fatal',
          htmlLabels: false, suppressErrorRendering: true, maxTextSize: 20_000, maxEdges: 200,
          theme
        });
        mermaidTheme = theme;
      }
      const stage = node('div', 'chat-rich-diagram-stage');
      stage.setAttribute('aria-hidden', 'true');
      document.body.append(stage);
      let svg;
      try {
        ({ svg } = await mermaid.render('chat-diagram-' + ++diagramId, source, stage));
      } finally {
        stage.remove();
      }
      if (!figure.isConnected) return;
      const blob = new Blob([svg], { type: 'image/svg+xml' });
      const image = blobImage(blob, t('Диаграмма Mermaid'));
      const opener = button('', () => previewDiagram(blob, actions), 'chat-rich-diagram-open');
      opener.setAttribute('aria-label', t('Открыть диаграмму Mermaid'));
      opener.append(image);
      figure.replaceChildren(opener);
    } catch {
      if (figure.isConnected) figure.prepend(node('figcaption', 'chat-rich-muted', t('Не удалось построить диаграмму Mermaid.')));
    }
  }

  function blobImage(blob, label) {
    const image = node('img');
    const url = URL.createObjectURL(blob);
    const release = () => URL.revokeObjectURL(url);
    image.addEventListener('load', release, { once: true });
    image.addEventListener('error', release, { once: true });
    image.src = url;
    image.alt = label;
    return image;
  }

  function previewDiagram(blob, actions) {
    const content = node('div', 'chat-rich-stack');
    const view = node('div', 'chat-rich-diagram-view');
    const image = blobImage(blob, t('Диаграмма Mermaid'));
    const controls = node('div', 'chat-rich-actions');
    let scale = 1;
    function zoom(next) {
      scale = Math.min(4, Math.max(0.5, next));
      image.style.width = (scale * 100) + '%';
      reset.textContent = Math.round(scale * 100) + '%';
    }
    const shrink = button('−', () => zoom(scale - 0.25));
    const reset = button('100%', () => zoom(1));
    const enlarge = button('+', () => zoom(scale + 0.25));
    shrink.setAttribute('aria-label', t('Уменьшить'));
    reset.setAttribute('aria-label', t('Исходный масштаб'));
    enlarge.setAttribute('aria-label', t('Увеличить'));
    controls.append(shrink, reset, enlarge);
    view.append(image);
    content.append(controls, view);
    present(t('Диаграмма Mermaid'), content, actions);
  }

  function nativeLink(anchor, url, actions) {
    if (window.__axiko && actions?.action) {
      anchor.addEventListener('click', event => {
        event.preventDefault();
        request(actions, 'openUrl', { url });
      });
    }
  }

  function completeMarkdown(element, actions) {
    for (const anchor of element.querySelectorAll('a[href]')) {
      if (anchor.dataset.nativeBound) continue;
      const url = httpsUrl(anchor.href);
      if (!url) continue;
      anchor.dataset.nativeBound = 'true';
      nativeLink(anchor, url, actions);
    }
    for (const trigger of element.querySelectorAll('.chat-rich-remote-image[data-image-url]')) {
      if (trigger.dataset.bound) continue;
      trigger.dataset.bound = 'true';
      trigger.addEventListener('click', () => {
        const url = httpsUrl(trigger.dataset.imageUrl);
        if (!url) return;
        const image = node('img', 'chat-rich-inline-image');
        image.alt = trigger.textContent;
        image.referrerPolicy = 'no-referrer';
        image.decoding = 'async';
        image.onerror = () => {
          const link = node('a', 'chat-rich-label', t('Открыть изображение по ссылке'));
          link.href = url;
          link.target = '_blank';
          link.rel = 'noopener noreferrer';
          nativeLink(link, url, actions);
          image.replaceWith(link);
        };
        image.src = url;
        trigger.replaceWith(image);
      });
    }
    if (actions?.live) return;
    for (const figure of element.querySelectorAll('.chat-rich-diagram')) {
      if (figure.dataset.queued) continue;
      figure.dataset.queued = 'true';
      const source = figure.textContent;
      diagramQueue = diagramQueue.then(() => drawDiagram(figure, source, actions)).catch(() => {});
    }
  }

  function enhance(container, actions) {
    if (!container?.querySelectorAll) return;
    const marked = Array.from(container.querySelectorAll('.chat-rich-markdown'));
    if (container.matches?.('.chat-rich-markdown')) marked.unshift(container);
    for (const element of marked) {
      if (!Object.hasOwn(element.dataset, 'chatMarkdown')) {
        completeMarkdown(element, actions);
        continue;
      }
      const source = element.dataset.chatMarkdown;
      delete element.dataset.chatMarkdown;
      parser().then(md => {
        if (!element.isConnected) return;
        element.innerHTML = md.render(source);
        completeMarkdown(element, actions);
      }).catch(() => {});
    }
  }

  function node(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text !== undefined) element.textContent = text;
    return element;
  }

  function button(label, callback, className = 'btn') {
    const control = node('button', className, label);
    control.type = 'button';
    control.addEventListener('click', callback);
    return control;
  }

  function glyph(name) {
    const icon = node('span', 'chat-rich-glyph');
    if (kit?.icon) {
      const svg = kit.icon(name);
      if (svg instanceof Node) icon.append(svg);
      else if (typeof svg === 'string') icon.innerHTML = svg;
    }
    icon.setAttribute('aria-hidden', 'true');
    return icon;
  }

  function present(title, content, actions) {
    if (actions?.present) return actions.present(title, content) || (() => {});
    const header = node('header', 'chat-rich-sheet-header');
    const label = node('h3', '', title);
    const close = button(t('Готово'), () => dismiss(), 'btn');
    const panel = node('section', 'chat-rich-sheet');
    header.append(label, close);
    panel.append(header, content);
    const dismiss = kit.sheet(panel);
    return dismiss;
  }

  async function request(actions, method, payload) {
    try {
      const response = await actions.action(method, payload);
      if (response?.error) throw new Error(response.error);
      if (response === undefined || response === null || response === false) throw new Error(t('Действие недоступно.'));
      return response;
    } catch (error) {
      kit?.toast(error?.message || String(error));
      return null;
    }
  }

  function bytes(size) {
    if (!Number.isFinite(size)) return '';
    const units = ['Б', 'КБ', 'МБ', 'ГБ'];
    const unit = Math.min(size > 0 ? Math.floor(Math.log(size) / Math.log(1024)) : 0, units.length - 1);
    return new Intl.NumberFormat(undefined, { maximumFractionDigits: unit ? 1 : 0 }).format(size / Math.pow(1024, unit)) + ' ' + t(units[unit]);
  }

  function markdownNode(text, actions) {
    const content = node('div', 'chat-rich-document');
    content.innerHTML = markdown(text);
    queueMicrotask(() => enhance(content, actions));
    return content;
  }

  function notePreview(original, card, actions) {
    const content = node('div', 'chat-rich-stack');
    content.append(markdownNode(original.body, actions));
    if (card && Number.isInteger(original.rev)) {
      content.append(button(t('Редактировать'), () => {
        close();
        noteEditor({ title: original.title, text: original.body, id: card.id, rev: original.rev }, actions);
      }));
    }
    const close = present(original.title || card?.title || t('Заметка'), content, actions);
  }

  function noteEditor(initial, actions) {
    const content = node('div', 'chat-rich-stack');
    const title = node('input', 'chat-rich-input');
    title.value = initial.title || '';
    title.placeholder = t('Заголовок');
    title.maxLength = 180;
    title.setAttribute('aria-label', title.placeholder);
    const body = node('textarea', 'chat-rich-input chat-rich-editor');
    body.value = initial.text || '';
    body.placeholder = t('Текст заметки в Markdown');
    body.maxLength = 262144;
    body.setAttribute('aria-label', body.placeholder);
    const save = button(t('Сохранить в Notes'), async () => {
      if (!title.value.trim()) { title.focus(); return; }
      save.disabled = true;
      try {
        const data = { title: title.value.trim(), body: body.value };
        const original = initial.id
          ? await request(actions, 'editNote', { ...data, id: initial.id, rev: initial.rev })
          : await request(actions, 'saveNote', data);
        if (!original) return;
        close();
        notePreview(original, initial.id ? { id: initial.id, title: data.title } : null, actions);
        kit?.toast(t('Заметка сохранена'));
      } finally {
        save.disabled = false;
      }
    }, 'btn primary');
    content.append(title, body, save);
    const close = present(t(initial.id ? 'Редактировать заметку' : 'Новая заметка'), content, actions);
  }

  function note(card, body, actions) {
    if (card.text) body.append(markdownNode(card.text, actions));
    if (card.noteId) {
      body.append(button(t('Читать заметку'), async () => {
        const original = await request(actions, 'openNote', { id: card.id });
        if (original) notePreview(original, card, actions);
      }));
    } else if (card.text) {
      body.append(button(t('Сохранить в Notes'), () => noteEditor(card, actions)));
    }
  }

  function links(card, body, actions) {
    for (const link of card.links || []) {
      const url = httpsUrl(link.url);
      if (!url) continue;
      const row = node('a', 'chat-rich-row');
      row.href = url;
      row.target = '_blank';
      row.rel = 'noopener noreferrer';
      nativeLink(row, url, actions);
      const info = node('span', 'chat-rich-row-text');
      info.append(node('strong', 'chat-rich-label', link.title || new URL(url).hostname));
      info.append(node('span', 'chat-rich-muted chat-rich-label', link.description || url));
      row.append(glyph('link'), info, glyph('right'));
      body.append(row);
    }
  }

  const rasterData = /^data:image\/(?:png|jpeg|webp);base64,[a-z0-9+/]+=*$/i;

  function filePointer(card, index) {
    return { id: card.id, index, path: card.files[index]?.path };
  }

  function loadImage(target, image, card, index, actions) {
    target.textContent = t('Загрузка…');
    const key = card.id + '/' + (card.files[index]?.path || index);
    let loading = imageCache.get(key);
    if (!loading) {
      loading = mediaQueue.then(() => request(actions, 'fileMedia', filePointer(card, index)));
      mediaQueue = loading.catch(() => {});
      imageCache.set(key, loading);
      if (imageCache.size > 16) imageCache.delete(imageCache.keys().next().value);
    }
    return loading.then(result => {
      if (rasterData.test(result?.image || '')) {
        image.src = result.image;
        target.remove();
      } else {
        imageCache.delete(key);
        target.textContent = t('Предпросмотр недоступен');
      }
    });
  }

  async function download(card, index, actions) {
    const file = await request(actions, 'downloadFile', { ...filePointer(card, index), browser: !window.__axiko });
    if (!file?.download?.startsWith('data:application/octet-stream;base64,')) return;
    const contents = await fetch(file.download).then(response => response.blob());
    const url = URL.createObjectURL(contents);
    const anchor = node('a');
    anchor.href = url;
    anchor.download = file.name || 'file';
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
    setTimeout(() => URL.revokeObjectURL(url), 2000);
  }

  function openImage(card, index, actions) {
    const files = card.files || [];
    const images = files.map((file, fileIndex) => file.image ? fileIndex : -1).filter(fileIndex => fileIndex >= 0);
    const content = node('div', 'chat-rich-stack');
    const viewport = node('div', 'chat-rich-image-view');
    const controls = node('div', 'chat-rich-actions');
    const status = node('span', 'chat-rich-muted');
    let current = images.indexOf(index);
    const previous = button('‹', () => show(current - 1));
    const next = button('›', () => show(current + 1));
    previous.setAttribute('aria-label', t('Предыдущее изображение'));
    next.setAttribute('aria-label', t('Следующее изображение'));
    controls.append(previous, status, next, button(t(window.__axiko ? 'Поделиться файлом' : 'Сохранить файл'), () => download(card, images[current], actions)));
    content.append(viewport, controls);
    function show(position) {
      if (position < 0 || position >= images.length) return;
      current = position;
      const image = node('img');
      image.alt = files[images[current]].name;
      const caption = node('span', 'chat-rich-muted');
      viewport.replaceChildren(image, caption);
      loadImage(caption, image, card, images[current], actions);
      status.textContent = (current + 1) + ' / ' + images.length;
      previous.disabled = current === 0;
      next.disabled = current === images.length - 1;
    }
    present(card.title, content, actions);
    show(current);
  }

  async function openFile(card, index, actions) {
    const file = await request(actions, 'openFile', filePointer(card, index));
    if (!file) return;
    const content = node('div', 'chat-rich-stack');
    if (typeof file.text === 'string') content.append(node('pre', 'chat-rich-file-text', file.text));
    if (file.truncated) content.append(node('span', 'chat-rich-muted', t('Показано начало файла.')));
    content.append(node('span', 'chat-rich-muted', bytes(file.bytes)),
      button(t(window.__axiko ? 'Поделиться файлом' : 'Сохранить файл'), () => download(card, index, actions)));
    present(file.name || card.title, content, actions);
  }

  function files(card, body, actions) {
    const gallery = node('div', 'chat-rich-gallery');
    body.append(gallery);
    for (const [index, file] of (card.files || []).entries()) {
      if (file.image) {
        const entry = button('', () => openImage(card, index, actions), 'chat-rich-photo');
        entry.setAttribute('aria-label', file.name);
        const preview = node('span', 'chat-rich-photo-preview');
        const icon = glyph('image');
        preview.append(icon);
        entry.append(preview, node('span', 'chat-rich-label', file.name));
        gallery.append(entry);
        observeImage(entry, preview, icon, file, card, index, actions);
      } else {
        const row = button('', () => openFile(card, index, actions), 'chat-rich-row');
        const info = node('span', 'chat-rich-row-text');
        info.append(node('strong', 'chat-rich-label', file.name));
        info.append(node('span', 'chat-rich-muted chat-rich-label', file.description || bytes(file.bytes)));
        row.append(glyph('file'), info, glyph('right'));
        body.append(row);
      }
    }
    if (!gallery.childElementCount) gallery.remove();
  }

  function observeImage(entry, preview, icon, file, card, index, actions) {
    if (!('IntersectionObserver' in window)) return;
    const observer = new IntersectionObserver(entries => {
      if (!entries.some(item => item.isIntersecting)) return;
      observer.disconnect();
      const image = node('img');
      image.alt = file.name;
      preview.prepend(image);
      loadImage(icon, image, card, index, actions);
    });
    observer.observe(entry);
  }

  function artifact(card, body, actions) {
    // In the browser hub the artifact opens and saves on the computer, not on the phone.
    const browser = !window.__axiko && window.axiko?.platform === 'web' && card.artifact;
    const rows = [['eye', 'Открыть', 'openArtifact', 'artifacts.open'], ['share', browser ? 'Сохранить файл' : 'Поделиться', 'shareArtifact', 'artifacts.share']];
    for (const [icon, label, method, local] of rows) {
      const row = button('', () => browser ? window.axiko.native(local, card.artifact).catch(error => kit?.toast(error?.message || String(error)))
        : request(actions, method, { id: card.id }), 'chat-rich-row');
      const info = node('span', 'chat-rich-row-text');
      info.append(node('strong', 'chat-rich-label', t(label)));
      row.append(glyph(icon), info, glyph('right'));
      body.append(row);
    }
  }

  function poll(card, body, actions) {
    let last = (card.selected || []).slice();
    const name = 'chat-poll-' + card.id + '-' + Math.random().toString(36).slice(2);
    const inputs = (card.options || []).map((label, index) => {
      const input = node('input');
      input.type = card.multiple ? 'checkbox' : 'radio';
      input.name = name;
      input.value = String(index);
      input.checked = last.includes(index);
      const option = node('label', 'chat-rich-option');
      option.append(input, node('span', '', label));
      body.append(option);
      return input;
    });
    const selected = () => inputs.filter(input => input.checked).map(input => Number(input.value));
    const changed = () => selected().join(',') !== last.join(',');
    const status = node('span', 'chat-rich-muted', last.length ? t('Ответ сохранён') : '');
    const vote = button(t('Ответить'), async () => {
      const values = selected();
      vote.disabled = true;
      const result = await request(actions, 'vote', { id: card.id, selected: values });
      if (result) {
        last = values;
        status.textContent = t('Ответ сохранён');
      }
      update();
    }, 'btn primary');
    function update() { vote.disabled = !selected().length || !changed(); }
    inputs.forEach(input => input.addEventListener('change', update));
    const controls = node('div', 'chat-rich-actions');
    controls.append(vote, status);
    body.append(controls);
    update();
  }

  function renderCard(card, actions) {
    const panel = node('article', 'chat-rich-card');
    panel.dataset.cardId = card.id;
    const title = node('div', 'chat-rich-card-title');
    const kind = { note: 'file', links: 'link', files: 'folder', artifact: 'box', poll: 'list' }[card.type];
    title.append(glyph(kind), node('strong', '', card.title));
    const body = node('div', 'chat-rich-stack');
    panel.append(title, body);
    ({ note, links, files, artifact, poll })[card.type]?.(card, body, actions);
    return panel;
  }

  async function open(kind, actions) {
    if (kind === 'notes') kind = 'note';
    const labels = { note: 'Заметки', links: 'Ссылки', files: 'Файлы' };
    if (!labels[kind]) return false;
    const list = node('div', 'chat-rich-stack');
    list.append(node('div', 'chat-rich-muted', t('Загрузка…')));
    const content = node('div', 'chat-rich-stack');
    const title = t(labels[kind]);
    const close = present(title, content, actions);
    if (kind === 'note') {
      content.append(button(t('Новая заметка'), async () => {
        const current = await actions.latest?.();
        const initial = typeof current === 'string' ? { text: current } : (current || {});
        if (initial.text) initial.text = String(initial.text).slice(0, 24000);
        close();
        noteEditor(initial, actions);
      }, 'btn primary'));
    }
    content.append(list);
    try {
      const cards = await actions.list(kind);
      if (cards?.error) throw new Error(cards.error);
      list.replaceChildren();
      if (!Array.isArray(cards) || !cards.length) {
        list.append(node('p', 'chat-rich-muted', t('В этом чате пока ничего нет.')));
      } else {
        list.append(...cards.slice().reverse().map(card => renderCard(card, actions)));
      }
    } catch (error) {
      list.replaceChildren(node('p', 'chat-rich-muted', error?.message || String(error)));
    }
    return true;
  }

  window.ChatRich = { markdown, enhance, renderCard, open };
}());

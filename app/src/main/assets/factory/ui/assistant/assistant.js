(() => {
  'use strict';

  const { h, t, raw } = ui;
  const byId = name => document.getElementById('assistant-' + name);
  const native = (name, ...args) => axiko.native('assistant.' + name, ...args);
  const panel = byId('panel');
  const content = byId('content');
  const input = byId('input');
  const send = byId('send');
  const mic = byId('mic');
  const app = byId('app');
  const sessionList = byId('sessions-list');
  const sessionSearch = byId('session-search');
  const participantList = byId('participant-list');
  const actionRow = byId('actions');
  const attachments = byId('attachments');
  const file = byId('file');
  const camera = byId('camera');
  const speechPreview = byId('speech-preview');
  const speechText = byId('speech-text');
  let state = null;
  let audio = {};
  let audioVersion = 0;
  let pane = '';
  let commandTitle = '';
  let commands;
  let workPanel;
  let historySearch;
  let sending = false;
  let switching = false;
  let attachmentAction = false;
  let attachmentKey = '';
  let mascot;
  let actionError = '';
  let logKey = '';
  let logTailKey = '';
  let questionKey = '';
  let refreshTimer = null;
  let refreshAt = Infinity;
  let refreshing = false;
  let refreshAgain = false;
  let sessionListRequest = 0;
  let sessionSearchTimer;
  let participantOptions = [];
  let participantKey = '';

  const bubbleTimers = {};
  let nextBubbleIndex = 0;
  let pendingReplyKey = '';
  let draft = { thread: null, agent: null, text: '', revision: -1, audioRevision: 0 };
  let pendingDraft = null;
  let writingDraft = null;
  let draftTimer;
  let draftWrites = null;
  let hitFrame;
  let lastHitLayout = '';

  function visibleText(node, value) {
    if (node.textContent !== value) node.textContent = value;
    node.hidden = !value;
  }

  function label(node, value) {
    const translated = t(value);
    node.setAttribute('aria-label', translated);
    node.setAttribute('title', translated);
  }

  function errorText(message) {
    actionError = message || '';
    renderError();
  }

  function renderError() {
    const failure = state?.retry?.phase === 'failed' && !state.busy ? state.retry.message || t('Ответ прерван') : '';
    visibleText(byId('error'), actionError || audio.error || state?.error || failure);
    queueHitAreas();
  }

  function inputState() {
    const ready = Boolean(state?.id);
    const attachmentBusy = !ready || switching || sending || attachmentAction || Boolean(state?.attachmentsPicking);
    input.disabled = !ready || switching;
    send.disabled = attachmentBusy || !input.value.trim();
    input.placeholder = t(state?.attachments?.length || state?.restoredAttachments ? 'Что с этим сделать?' :
      state?.context?.attached ? 'Что сделать с этим экраном?' : 'Написать или сказать…');
    for (const button of [file, camera, ...(attachments?.querySelectorAll('button') || [])]) {
      if (button) button.disabled = attachmentBusy;
    }
    for (const button of [mic, byId('chat'), byId('sessions'), byId('expand')]) {
      button.disabled = !ready || switching;
    }
    if (app) app.disabled = !ready || switching;
  }

  function renderAttachments() {
    for (const button of [file, camera]) {
      if (button) button.hidden = !state?.attachmentsAvailable;
    }
    if (!attachments) return;
    const items = Array.isArray(state?.attachments) ? state.attachments : [];
    const restored = Number(state?.restoredAttachments) || 0;
    const key = JSON.stringify([state?.id, state?.thread, state?.agent, items, restored]);
    if (key === attachmentKey) return;
    attachmentKey = key;
    attachments.replaceChildren(...items.map(item => {
      const remove = h('button', {
        type: 'button', class: 'assistant-icon', onclick: () => changeAttachments('removeAttachment', item.id),
      }, ui.icon('close'));
      remove.setAttribute('aria-label', t('Убрать вложение {}', item.name));
      remove.title = t('Не прикладывать');
      const name = h('span', { class: 'assistant-attachment-name', 'data-raw': '' }, raw(item.name));
      name.title = item.name;
      return h('li', { class: 'assistant-attachment' }, ui.icon(item.kind === 'image' ? 'image' : 'clip'), name, remove);
    }));
    if (restored) {
      const remove = h('button', {
        type: 'button', class: 'assistant-icon', onclick: async () => {
          if (await run('commands.action', 'queue.dropAttachments')) await readState();
        },
      }, ui.icon('close'));
      label(remove, 'Убрать возвращённые вложения');
      attachments.append(h('li', { class: 'assistant-attachment' }, ui.icon('clip'),
        h('span', { class: 'assistant-attachment-name' }, t('Возвращённые вложения ({})', restored)), remove));
    }
    attachments.hidden = !items.length && !restored;
  }

  function renderSpeechPreview() {
    if (!speechPreview || !speechText) return;
    const view = sheet();
    const inDrawer = view === 'history' || view === 'text';
    const text = audio.active && (!view || inDrawer) && typeof audio.transcript === 'string'
      ? audio.transcript : '';
    if (!text) {
      speechPreview.hidden = true;
      speechText.textContent = '';
      return;
    }
    const container = byId(inDrawer ? 'drawer' : 'bubbles');
    const moved = speechPreview.parentElement !== container;
    if (moved) {
      if (inDrawer) content.after(speechPreview);
      else container.prepend(speechPreview);
    }
    if (moved || speechPreview.hidden || speechText.textContent !== text) {
      speechPreview.hidden = false;
      speechText.textContent = text;
      speechText.scrollTop = speechText.scrollHeight;
    }
  }

  function renderAudio() {
    const phase = audio.state === 'speaking' || audio.state === 'hearing' ? audio.state
      : state?.question ? 'asking'
        : state?.busy || audio.state === 'thinking' ? 'thinking'
          : audio.active ? 'listening' : 'idle';
    panel.dataset.phase = phase;
    const level = Math.max(0, Math.min(1, Number(audio.level) || 0));
    panel.style.setProperty('--assistant-level', level.toFixed(3));

    const conversation = Boolean(state?.conversation || audio.conversation);
    const listening = state?.mode === 'text' ? 'Диктую' : 'Слушаю';
    const status = {
      idle: state ? 'Готов к разговору' : 'Открываю разговор…',
      listening, hearing: listening, thinking: 'Работаю', speaking: 'Говорю', asking: 'Нужен ваш ответ',
    }[phase];
    const retrying = ['waiting', 'retrying'].includes(state?.retry?.phase);
    const activity = retrying && phase !== 'speaking' ? t('Повторяю запрос') : t(status);
    visibleText(byId('status'), conversation ? t('Режим разговора') + ' · ' + activity : activity);
    byId('activity').hidden = phase === 'idle' && Boolean(state);
    visibleText(byId('work'), state?.work || '');

    const pose = { idle: 'idle', listening: 'listening', hearing: 'listening', thinking: 'working', speaking: 'idle', asking: 'asking' }[phase];
    if (mascot && mascot.dataset.pose !== pose) ui.mascot.pose(mascot, pose);
    const micAction = phase === 'speaking' ? 'Остановить озвучку' : conversation ? 'Завершить разговор' : state?.mode === 'text'
      ? (audio.active ? 'Остановить диктовку' : 'Продиктовать текст')
      : (audio.active ? 'Выключить микрофон' : 'Включить микрофон');
    label(mic, micAction);
    if (!conversation) mic.title += ' · ' + t('Удерживайте для режима разговора');
    mic.setAttribute('aria-pressed', String(Boolean(audio.active)));
    byId('silence').hidden = phase !== 'speaking';
    renderSpeechPreview();
    renderError();
  }

  function showBubble(role, text, live = false) {
    const node = byId(role === 'user' ? 'user-bubble' : 'reply-bubble');
    const paragraph = byId(role === 'user' ? 'utterance' : 'reply');
    clearTimeout(bubbleTimers[role]);
    node.classList.remove('leaving');
    node.hidden = !text;
    paragraph.textContent = text;
    if (text && !live) {
      bubbleTimers[role] = setTimeout(() => {
        node.classList.add('leaving');
        bubbleTimers[role] = setTimeout(() => { node.hidden = true; }, 230);
      }, 4200 + Math.min(3300, text.length * 18));
    }
  }

  function transcript() {
    const messages = Array.isArray(state?.messages) ? state.messages : [];
    const reply = state?.busy && typeof state.reply === 'string' ? state.reply : '';
    const latest = messages.at(-1);
    const live = reply && (reply !== latest?.text || latest?.role !== 'assistant') ? reply : '';
    return { messages, live };
  }

  function renderBubbles(changedThread) {
    const { messages, live } = transcript();
    // The panel receives only the last 24 messages. Their positions in this array shift
    // on every turn, while their source indices in the chat stay stable.
    const end = (messages.at(-1)?.index ?? messages.length - 1) + 1;
    if (changedThread) {
      showBubble('user', '');
      showBubble('assistant', '');
      nextBubbleIndex = state.previewFrom ?? end;
    }
    const added = messages.filter((message, index) => (message.index ?? index) >= nextBubbleIndex);
    nextBubbleIndex = end;
    const user = added.findLast(message => message.role === 'user');
    if (user) showBubble('user', user.text);

    const partial = (state?.retry?.phase === 'failed' || state?.retry?.phase === 'waiting') ? state.retry.partial : '';
    const pending = live ? 'live|' + live : partial ? 'partial|' + partial : '';
    visibleText(byId('name'), (!pending && messages.at(-1)?.author) || state.agentTitle || 'Axiko');
    if (pending) {
      const showPending = changedThread ? Boolean(live) : pending !== pendingReplyKey;
      if (showPending) showBubble('assistant', live || partial, Boolean(live));
    } else if (added.length || pendingReplyKey) {
      // When a stream stops or a new turn starts, never fall back to a previous answer.
      const answer = added.at(-1);
      showBubble('assistant', answer?.role === 'assistant' ? answer.text : '');
    }
    pendingReplyKey = pending;
  }

  function messageRow(message, index) {
    const own = message.role === 'user';
    const body = h('div', { 'data-raw': '' });
    if (!own && window.ChatRich && index != null) {
      body.className = 'assistant-rich-message';
      body.innerHTML = ChatRich.markdown(message.text || '');
    } else {
      body.className = 'assistant-message-text';
      body.textContent = message.text || '';
    }
    return h('article', {
      class: 'assistant-message' + (own ? ' user' : ' reply'),
      'data-role': message.role,
      'data-index': message.index ?? index,
    }, h('span', { class: 'assistant-author' }, raw(own ? t('Вы') : message.author || state.agentTitle || 'Axiko')), body);
  }

  function renderTranscript() {
    const log = byId('log');
    if (log.hidden) return;
    const { messages, live } = transcript();
    const partial = !live && ['failed', 'waiting'].includes(state?.retry?.phase) ? state.retry.partial : '';
    const cards = Array.isArray(state?.cards) ? state.cards : [];
    const key = JSON.stringify([state?.agent, state?.thread, messages, cards]);
    const tail = live || partial || '';
    const tailKey = (live ? 'live:' : 'partial:') + tail;
    const baseChanged = key !== logKey;
    if (!baseChanged && tailKey === logTailKey) return;
    const follow = content.scrollHeight - content.scrollTop - content.clientHeight < 36;
    if (baseChanged) {
      const rows = messages.map(messageRow);
      const cardsApi = cardActions();
      if (window.ChatRich) rows.push(...cards.map(card => ChatRich.renderCard(card, cardsApi)));
      if (!rows.length) rows.push(h('p', { class: 'assistant-empty', 'data-empty-transcript': '' }, 'В этом разговоре ещё нет реплик.'));
      log.replaceChildren(...rows);
      window.ChatRich?.enhance(log, cardsApi);
      logKey = key;
    } else {
      log.querySelector('[data-reply-draft]')?.remove();
    }
    const empty = log.querySelector('[data-empty-transcript]');
    if (empty) empty.hidden = Boolean(tail);
    if (tail) {
      const author = partial ? t('Фрагмент ответа') : null;
      const pending = messageRow({ role: 'assistant', text: tail, author });
      pending.setAttribute('data-reply-draft', '');
      log.append(pending);
    }
    logTailKey = tailKey;
    if (follow && !state?.question && !historySearch?.active()) content.scrollTop = content.scrollHeight;
    if (baseChanged) historySearch?.reapply();
  }


  function sheet() {
    return pane || (state?.question ? 'question' : state?.mode === 'text' ? 'text' : '');
  }

  function renderSheet() {
    const next = sheet();
    const drawer = byId('drawer');
    const newSheet = drawer.dataset.sheet !== next;
    drawer.dataset.sheet = next;
    panel.dataset.sheet = next;
    panel.dataset.mode = state?.mode || 'voice';
    drawer.hidden = !next;
    byId('drawer-close').hidden = next === 'question';
    const transcriptVisible = next === 'text' || next === 'history';
    workPanel?.allowCreate(transcriptVisible && Boolean(state?.thread));
    byId('log').hidden = !transcriptVisible;
    const searchToggle = byId('history-search-toggle');
    if (searchToggle) searchToggle.hidden = !transcriptVisible;
    if (!transcriptVisible && historySearch?.active()) historySearch.reset();
    if (next !== 'text') commands?.hide();
    const commandView = byId('command-view');
    if (commandView) commandView.hidden = next !== 'commands';
    byId('composer').hidden = next !== 'text';
    byId('question').hidden = next !== 'question';
    sessionList.hidden = next !== 'sessions';
    if (sessionSearch) sessionSearch.hidden = next !== 'sessions';
    if (participantList) participantList.hidden = next !== 'participants';
    if (byId('participants')) byId('participants').hidden = next !== 'text' && next !== 'history';
    byId('new').hidden = next !== 'sessions';
    byId('resume').hidden = next !== 'sessions' || !state?.canResume || !sessionList.dataset.failed;
    byId('open').hidden = !state?.canOpenChat || !next || next === 'question';
    byId('drawer-title').textContent = next === 'commands' ? commandTitle
      : t(({ text: 'Текстовый чат', history: 'Переписка', sessions: 'Сессии', participants: 'Участники чата', question: 'Нужен ваш ответ' })[next] || 'Переписка');
    byId('sessions').setAttribute('aria-expanded', String(next === 'sessions'));
    byId('chat').setAttribute('aria-pressed', String(next === 'text'));
    label(byId('chat'), next === 'text' ? 'Вернуться к голосовому режиму' : 'Текстовый чат');
    const expand = byId('expand');
    if (actionRow.contains(expand)) {
      const { messages, live } = transcript();
      expand.hidden = !messages.length && !live;
    }
    expand.setAttribute('aria-expanded', String(next === 'history'));
    label(expand, next === 'history' ? 'Скрыть переписку' : 'Показать переписку');
    renderTranscript();
    renderSpeechPreview();
    if (next === 'participants') renderParticipants();
    if (newSheet) content.scrollTop = transcriptVisible ? content.scrollHeight : 0;
    queueHitAreas();
  }

  async function showSessions(query = '') {
    pane = 'sessions';
    const ticket = ++sessionListRequest;
    sessionList.replaceChildren(h('p', { class: 'assistant-empty' }, 'Загрузка…'));
    delete sessionList.dataset.failed;
    renderSheet();
    try {
      const sessions = await native('sessions', ...(query ? [query] : []));
      if (ticket !== sessionListRequest || pane !== 'sessions') return;
      if (!Array.isArray(sessions)) throw new Error(t('Не удалось выполнить действие'));
      sessionList.replaceChildren(...sessions.map(session => {
        const current = (!query && session.current) || (session.id === state?.thread && (!session.agent || session.agent === state.agent));
        const details = [current ? t('Текущая сессия') : '', session.agentTitle, session.busy ? t('Работаю') : '',
          Number(session.time) > 0 ? ui.ago(Number(session.time)) : ''].filter(Boolean).join(' · ');
        const button = h('button', {
          type: 'button', class: 'assistant-session', 'data-thread': session.id, 'data-agent': session.agent || null,
          'aria-current': current ? 'true' : null,
          onclick: () => {
            if (current) { pane = ''; renderSheet(); }
            else changeDialog('selectSession', session.id, ...(session.agent ? [session.agent] : []));
          },
        }, h('span', {},
          h('strong', {}, raw(session.title || t('Новый разговор'))),
          details ? h('small', {}, raw(details)) : null,
          session.snippet ? h('small', {}, raw(session.snippet)) : null), current ? ui.icon('check') : ui.icon('right'));
        return button;
      }));
      if (!sessions.length) sessionList.append(h('p', { class: 'assistant-empty' }, 'Чаты не найдены'));
    } catch (error) {
      if (ticket !== sessionListRequest || pane !== 'sessions') return;
      sessionList.dataset.failed = 'true';
      sessionList.replaceChildren(h('p', { class: 'assistant-empty', 'data-raw': '' }, raw(error.message)));
    }
    renderSheet();
  }

  function renderParticipants() {
    if (!participantList) return;
    const joined = new Set((state?.participants || []).map(agent => agent.id));
    const key = JSON.stringify([participantOptions, [...joined]]);
    if (participantKey === key) return;
    participantKey = key;
    participantList.replaceChildren(h('p', { class: 'assistant-empty' }, participantOptions.length
      ? 'Вопрос участнику можно адресовать через @имя.' : 'Других агентов пока нет.'),
    ...participantOptions.map(agent => {
      const included = joined.has(agent.id);
      return h('button', { type: 'button', class: 'assistant-session', 'aria-pressed': String(included),
        onclick: async event => {
          const button = event.currentTarget;
          button.disabled = true;
          if (await run('participant', agent.id, !included)) await refresh();
          button.disabled = false;
        },
      }, h('span', {}, h('strong', {}, raw(agent.title)), h('small', {}, included ? 'Убрать участника' : 'Позвать агента')),
      ui.icon(included ? 'check' : 'plus'));
    }));
  }

  function acceptDraft(next) {
    const snapshot = {
      thread: next.thread,
      agent: next.agent,
      text: typeof next.draft === 'string' ? next.draft : '',
      revision: Number(next.draftRevision) || 0,
      audioRevision: Number(next.draftAudioRevision) || 0,
    };
    if (draft.thread !== snapshot.thread || draft.agent !== snapshot.agent) {
      pendingDraft = null;
      input.value = snapshot.text;
    } else if (window.ChatCommands?.parse(input.value)) {
      if (snapshot.revision >= draft.revision) draft = snapshot;
      return;
    } else if (snapshot.revision < draft.revision) return;
    else if (pendingDraft && snapshot.audioRevision > pendingDraft.audioRevision) {
      // Carry the dictation appended by Android into the user's newer local edit.
      const prefix = [draft.text, writingDraft?.text, pendingDraft.text]
        .filter(value => typeof value === 'string' && snapshot.text.startsWith(value))
        .sort((a, b) => b.length - a.length)[0] || '';
      const spoken = snapshot.text.slice(prefix.length).trim();
      if (spoken) input.value = (input.value.trimEnd() + ' ' + spoken).trimStart().slice(0, input.maxLength);
      pendingDraft = { thread: snapshot.thread, agent: snapshot.agent, text: input.value, audioRevision: snapshot.audioRevision };
      queueDraft();
    } else if (!pendingDraft) input.value = snapshot.text;
    draft = snapshot;
    inputState();
  }

  function queueDraft() {
    clearTimeout(draftTimer);
    draftTimer = setTimeout(() => flushDraft(), 90);
  }

  function flushDraft() {
    clearTimeout(draftTimer);
    if (!pendingDraft) return draftWrites || Promise.resolve(true);
    if (!draftWrites) {
      draftWrites = (async () => {
        while (pendingDraft) {
          const next = pendingDraft;
          writingDraft = next;
          const accepted = await native('setDraft', next.text, next.thread, next.audioRevision, ...(next.agent ? [next.agent] : []));
          const snapshot = await native('status');
          if (snapshot?.thread === next.thread && snapshot.agent === next.agent) acceptDraft(snapshot);
          writingDraft = null;
          if (pendingDraft === next) {
            if (!accepted) throw new Error(t('Не удалось выполнить действие'));
            pendingDraft = null;
          }
        }
        return true;
      })().catch(error => { errorText(error.message); return false; })
        .finally(() => { writingDraft = null; draftWrites = null; });
    }
    return draftWrites;
  }

  function draftChanged() {
    if (!state?.thread) return;
    inputState();
    if (window.ChatCommands?.parse(input.value)) return;
    pendingDraft = { thread: state.thread, agent: state.agent, text: input.value, audioRevision: draft.audioRevision };
    queueDraft();
  }
  function renderQuestion(question) {
    const container = byId('question');
    if ((question?.id || '') === questionKey) return;
    questionKey = question?.id || '';
    container.replaceChildren();
    container.hidden = sheet() !== 'question';
    if (!questionKey) return;

    const decide = async (action, ...args) => {
      const controls = Array.from(container.querySelectorAll('button, input, textarea'));
      controls.forEach(control => { control.disabled = true; });
      await run(action, question.id, ...args);
      controls.forEach(control => { control.disabled = false; });
    };

    if (question.type === 'plan' && question.plan) {
      const plan = question.plan;
      const change = h('textarea', { class: 'input', rows: 2, maxlength: 2000, placeholder: 'Что изменить в плане', 'aria-label': 'Что изменить в плане' });
      container.append(
        h('strong', {}, raw(plan.title || t('План'))),
        h('ul', {}, (plan.steps || []).map(step => h('li', {}, raw(step.text || '')))),
        change,
        h('div', { class: 'assistant-actions' },
          h('button', { class: 'assistant-action', type: 'button', onclick: () => {
            if (!change.value.trim()) { change.focus(); return; }
            decide('planAction', 'revise', change.value.trim());
          } }, 'Изменить'),
          h('button', { class: 'btn primary small', type: 'button', onclick: () => decide('planAction', 'approve') }, 'Начать')));
    } else {
      const form = question.form || {};
      const fields = (form.questions || []).map((item, index) => {
        const options = Array.isArray(item.options) ? item.options : [];
        const choiceInputs = options.map(option => h('input', { type: item.multiple ? 'checkbox' : 'radio', name: 'q-' + index, value: String(option) }));
        const answer = h('input', {
          class: 'input', maxlength: 2000,
          placeholder: options.length ? 'Свой вариант' : 'Ваш ответ',
          'aria-label': options.length ? 'Свой вариант' : 'Ваш ответ',
        });
        return {
          title: String(item.question || ''), answer, choiceInputs,
          element: h('fieldset', {},
            h('legend', {}, raw(item.question || '')),
            choiceInputs.map((choice, i) => h('label', { class: 'assistant-option' }, choice, h('span', {}, raw(options[i])))), answer),
        };
      });
      const formElement = h('form', { onsubmit: event => {
        event.preventDefault();
        const rows = fields.map(field => {
          const values = field.choiceInputs.filter(choice => choice.checked).map(choice => choice.value);
          if (field.answer.value.trim()) values.push(field.answer.value.trim());
          return values.join(', ');
        });
        const incomplete = rows.findIndex(value => !value);
        if (incomplete >= 0) { fields[incomplete].answer.focus(); return; }
        const text = fields.map((field, index) => field.title + '\n— ' + rows[index]).join('\n');
        if (text.trim()) decide('answer', { text });
      } }, fields.map(field => field.element), h('button', { class: 'btn primary small', type: 'submit' }, 'Ответить'));
      container.append(h('strong', {}, raw(form.title || t('Нужен ваш ответ'))), formElement);
    }
    content.scrollTop = content.scrollHeight;
  }


  let statusRequest = 0;
  let statusSeen = 0;

  function render(next, seenAudioVersion) {
    if (!next?.id) throw new Error(t('Сессия ассистента завершена'));
    const changedThread = state?.id !== next.id || state?.thread !== next.thread || state?.agent !== next.agent;
    if (changedThread) {
      logKey = '';
      questionKey = '';
      if (pane === 'participants' || pane === 'commands') pane = '';
      commands?.reset();
      historySearch?.reset();
      workPanel?.reset();
    }
    state = next;
    workPanel?.setState({ goal: next.goal || null, plan: next.plan || next.question?.plan || null,
      planRequestId: next.planRequestId || (next.question?.type === 'plan' ? next.question.id : null), busy: Boolean(next.busy) });
    acceptDraft(next);
    if (seenAudioVersion === audioVersion || next.audio?.generation > (audio.generation ?? -1)) audio = next.audio || {};
    const profile = state.profile || {};
    const opacity = Number(profile.opacity ?? 90);
    panel.style.setProperty('--assistant-opacity', (Number.isFinite(opacity) ? Math.max(0, Math.min(100, opacity)) : 90) + '%');
    panel.dataset.motion = String(profile.animation !== false);
    const emblem = byId('mascot');
    if (profile.mascot !== false && !mascot) {
      mascot = ui.mascot('idle', { size: 19 });
      emblem.append(mascot);
    }
    emblem.hidden = profile.mascot === false || !mascot;
    visibleText(byId('name'), state.agentTitle || 'Axiko');

    const context = state.context || {};
    const screen = byId('screen');
    screen.hidden = !context.available && !context.attached;
    screen.setAttribute('aria-pressed', String(Boolean(context.attached)));
    screen.title = context.app || '';
    visibleText(byId('screen-label'), t(context.attached ? 'Экран добавлен' : 'Добавить экран'));
    renderAttachments();
    byId('cancel').hidden = !state.busy;
    if (byId('retry')) byId('retry').hidden = !state.retry?.available || state.busy;
    renderAudio();
    renderBubbles(changedThread);
    renderSheet();
    renderQuestion(state.question);
    inputState();
  }

  async function readState() {
    const ticket = ++statusRequest;
    const seenAudioVersion = audioVersion;
    const next = await native('status');
    if (ticket >= statusSeen) {
      statusSeen = ticket;
      render(next, seenAudioVersion);
    }
  }

  async function refresh() {
    if (refreshing) { refreshAgain = true; return; }
    refreshing = true;
    try {
      await readState();
    } finally {
      refreshing = false;
      if (refreshAgain) { refreshAgain = false; schedule(); }
      else if (state?.busy) schedule(1600);
    }
  }

  function schedule(delay = 120) {
    if (document.hidden) return;
    const at = Date.now() + delay;
    if (refreshTimer !== null && refreshAt <= at) return;
    clearTimeout(refreshTimer);
    refreshAt = at;
    refreshTimer = setTimeout(() => {
      refreshTimer = null;
      refreshAt = Infinity;
      refresh().catch(error => errorText(error.message));
    }, delay);
  }

  async function run(method, ...args) {
    errorText('');
    try {
      const result = await native(method, ...args);
      if (result === false) {
        await readState();
        if (!state?.error) errorText(t('Не удалось выполнить действие'));
      }
      return result !== false;
    } catch (error) {
      errorText(error.message || t('Не удалось выполнить действие'));
      return false;
    } finally {
      schedule(0);
    }
  }

  async function submit() {
    if (sending || switching || attachmentAction || state?.attachmentsPicking || !state?.id || !input.value.trim()) return;
    if (commands && await commands.submit()) return;
    await sendMessage();
  }

  async function sendMessage(explicit) {
    if (explicit === '' || sending || switching) return false;
    const scope = commandScope();
    sending = true;
    inputState();
    try {
      if (audio.active && !await run('stopVoice')) return false;
      if (!await flushDraft() || scope !== commandScope()) return false;
      const typed = input.value.trim();
      const message = explicit ?? window.ChatCommands?.literal(typed) ?? typed;
      if (!message) return false;
      const thread = state.thread;
      const agent = state.agent;
      if (!await run('send', message, thread, ...(agent ? [agent] : []))) return false;
      await readState();
      return true;
    } catch (error) {
      errorText(error.message);
      return false;
    } finally {
      sending = false;
      inputState();
    }
  }

  async function changeAttachments(method, value) {
    if (!state?.id || switching || sending || attachmentAction || state.attachmentsPicking) return;
    attachmentAction = true;
    inputState();
    try {
      if (method === 'pickAttachment' && !await flushDraft()) return;
      if (await run(method, value)) await readState();
    } catch (error) {
      errorText(error.message);
    } finally {
      attachmentAction = false;
      inputState();
    }
  }

  async function changeDialog(method, ...args) {
    if (switching || sending) return false;
    switching = true;
    inputState();
    try {
      if (!await flushDraft() || !await run(method, ...args)) return false;
      pane = '';
      await readState();
      return true;
    } catch (error) {
      errorText(error.message);
      return false;
    } finally {
      switching = false;
      inputState();
    }
  }

  function toggleText() {
    if (pane && state?.mode === 'text') {
      pane = '';
      renderSheet();
      return;
    }
    // The composer appears without forcing the keyboard, so the centered mic stays available.
    changeDialog('setMode', state?.mode === 'text' ? 'voice' : 'text');
  }

  async function toggleVoice() {
    if (audio.state === 'speaking') {
      await run('stopSpeaking');
    } else if (audio.active) {
      await run('stopVoice');
    } else if (await flushDraft()) {
      await run('startVoice');
    }
  }

  function micActions() {
    let press;
    let suppressClick = false;
    let longPressTimer;
    const cancel = () => { clearTimeout(longPressTimer); press = null; };
    const start = async () => {
      if (switching || sending || mic.disabled || !await flushDraft()) return;
      if (await run('startConversation')) await readState();
    };
    mic.onpointerdown = event => {
      if (!event.isPrimary || event.button !== 0 || mic.disabled) return;
      suppressClick = false;
      press = event;
      longPressTimer = setTimeout(() => {
        press = null;
        suppressClick = true;
        start().catch(error => errorText(error.message));
      }, 550);
    };
    mic.onpointermove = event => {
      if (press && Math.hypot(event.clientX - press.clientX, event.clientY - press.clientY) > 14) cancel();
    };
    mic.onpointerup = mic.onpointercancel = mic.onpointerleave = cancel;
    mic.oncontextmenu = event => event.preventDefault();
    mic.onkeydown = event => {
      if (event.key !== 'Enter' || !event.shiftKey || event.repeat) return;
      event.preventDefault();
      start().catch(error => errorText(error.message));
    };
    mic.onclick = event => {
      if (suppressClick && event.detail !== 0) { suppressClick = false; return; }
      toggleVoice().catch(error => errorText(error.message));
    };
  }

  async function openApp() {
    if (switching) return;
    switching = true;
    inputState();
    try {
      if (await flushDraft()) await run('openApp');
    } finally {
      switching = false;
      inputState();
    }
  }

  function queueHitAreas() {
    if (hitFrame !== undefined) return;
    hitFrame = requestAnimationFrame(() => {
      hitFrame = undefined;
      const width = window.innerWidth;
      const height = window.innerHeight;
      if (!width || !height) return;
      const targets = [...panel.querySelectorAll('[data-assistant-touch]')];
      if (getComputedStyle(actionRow).overflowX === 'auto' && actionRow.scrollWidth > actionRow.clientWidth) {
        targets.push(actionRow);
      }
      const rects = [];
      for (const node of targets) {
        if (targets.at(-1) === actionRow && node !== actionRow && actionRow.contains(node)) continue;
        const box = node.getBoundingClientRect();
        const left = Math.max(0, Math.floor(box.left));
        const top = Math.max(0, Math.floor(box.top));
        const right = Math.min(width, Math.ceil(box.right));
        const bottom = Math.min(height, Math.ceil(box.bottom));
        if (left >= right || top >= bottom) continue;
        const rounded = parseFloat(getComputedStyle(node).borderTopLeftRadius) || 0;
        const radius = Math.min(rounded, (right - left) / 2, (bottom - top) / 2);
        rects.push({ left, top, right, bottom, radius });
      }
      const layout = { width, height, rects };
      const key = JSON.stringify(layout);
      if (!rects.length || key === lastHitLayout) return;
      lastHitLayout = key;
      native('hitAreas', layout).catch(() => {});
    });
  }


  const commandScope = () => JSON.stringify([state?.id, state?.agent, state?.thread]);
  const command = (operation, ...args) => native('commands.' + operation, ...args);
  const commandAction = (...args) => command('action', ...args);
  const emptyCommand = text => h('p', { class: 'assistant-empty' }, text);
  const commandButton = (title, onclick, tone = '') => h('button', {
    type: 'button',
    class: 'btn small' + (tone ? ' ' + tone : ''),
    onclick: async event => {
      const button = event.currentTarget;
      button.disabled = true;
      try { await onclick(); }
      catch (error) { errorText(error.message || t('Не удалось выполнить команду')); }
      finally { button.disabled = false; }
    },
  }, title);

  function presentCommand(title, nodes) {
    const view = byId('command-view');
    if (!view) return () => {};
    const displayed = Array.isArray(nodes) ? nodes : [nodes];
    commandTitle = title;
    view.replaceChildren(...displayed.filter(Boolean));
    pane = 'commands';
    renderSheet();
    content.scrollTop = 0;
    return () => {
      if (pane !== 'commands' || view.firstChild !== displayed[0]) return;
      pane = '';
      renderSheet();
    };
  }

  function cardActions() {
    const scope = commandScope();
    const check = () => {
      if (scope !== commandScope()) throw new Error(t('Текущая сессия изменилась'));
    };
    return {
      list(kind) { check(); return native('cards.list', kind || ''); },
      action(method, payload) { check(); return native('cards.action', method, payload); },
      latest: () => transcript().messages.findLast(message => message.role === 'assistant')?.text || '',
      present(title, nodes) { check(); return presentCommand(title, nodes); },
    };
  }

  function commandRow(title, subtitle, children = []) {
    return h('div', { class: 'assistant-session' },
      h('span', {}, h('strong', {}, raw(title)), subtitle && h('small', {}, raw(subtitle))), children);
  }

  function setCommandInput(text) {
    pane = '';
    renderSheet();
    input.value = text;
    input.focus();
    input.setSelectionRange(text.length, text.length);
    input.dispatchEvent(new Event('input', { bubbles: true }));
  }

  async function showHelp(query) {
    const scope = commandScope();
    const name = query.toLowerCase().replace(/^\//, '');
    const registry = await command('list');
    if (scope !== commandScope()) return false;
    const entries = registry.filter(entry => !name || entry.name.includes(name));
    presentCommand(t('Команды'), entries.length ? entries.map(entry => {
      const available = entry.enabled !== false && entry.available !== false;
      const title = '/' + entry.name + (entry.argument ? ' ' + t(entry.argument) : '');
      const description = [t(entry.description), entry.moduleTitle, !available && t(entry.reason || 'Команда сейчас недоступна')]
        .filter(Boolean).join(' · ');
      return commandRow(title, description, available && commandButton('Вставить', () =>
        setCommandInput('/' + entry.name + (entry.argument ? ' ' : ''))));
    }) : [emptyCommand('Команда не найдена')]);
  }

  async function showCommandAgent(query) {
    const scope = commandScope();
    const agents = await command('suggest', 'agent', query);
    if (scope !== commandScope()) return false;
    presentCommand(t('Агенты'), agents.length ? agents.map(agent => {
      const active = agent.value === state.agent;
      const joined = state.participants?.some(item => item.id === agent.value);
      return commandRow(agent.label, active ? t('Текущий агент') : agent.value, active ? [] : [
        commandButton('Переключиться', () => changeDialog('commands.action', 'agent', agent.value)),
        commandButton(joined ? 'Убрать участника' : 'Позвать агента', async () => {
          if (!await run('participant', agent.value, !joined)) return;
          await readState();
          await showCommandAgent(query);
        }),
      ]);
    }) : [emptyCommand('Агенты не найдены')]);
  }

  async function showCommandModel() {
    const scope = commandScope();
    const { state: model, providers, roles } = await commandAction('model');
    if (scope !== commandScope()) return false;
    if (!providers.length) {
      presentCommand(t('Модель этого чата'), [emptyCommand('Сначала добавьте провайдера моделей в настройках')]);
      return true;
    }
    const usual = roles?.['agent:' + state.agent] || roles?.main || {};
    const field = (title, control) => h('label', { class: 'field' }, h('span', {}, title), control);
    const providerInput = h('select', { class: 'input' }, providers.map(item => h('option', { value: item.id }, raw(item.name))));
    providerInput.value = providers.some(item => item.id === model.provider) ? model.provider : providers[0].id;
    const name = h('input', { class: 'input mono', value: model.model || '', placeholder: 'Название модели',
      autocomplete: 'off', autocapitalize: 'off' });
    const vision = h('input', { type: 'checkbox', class: 'switch', checked: model.vision !== false });
    const efforts = [
      ['', 'Как решит провайдер'], ['none', 'Без размышлений'], ['minimal', 'Минимальное'], ['low', 'Низкое'],
      ['medium', 'Среднее'], ['high', 'Высокое'], ['xhigh', 'Максимальное'],
    ];
    const effortInput = h('select', { class: 'input' }, efforts.map(([value, label]) => h('option', { value }, label)));
    effortInput.value = model.effort || '';
    const suggestions = h('div', { class: 'chips' });
    const known = Object.values(roles || {}).filter(item => item?.model && providers.some(provider => provider.id === item.provider));
    const unique = known.filter((item, index) => known.findIndex(other => other.model === item.model && other.provider === item.provider) === index);
    suggestions.replaceChildren(...unique.slice(0, 8).map(item => h('button', {
      type: 'button', class: 'chip', onclick: () => {
        providerInput.value = item.provider;
        name.value = item.model;
        vision.checked = item.vision !== false;
        effortInput.value = item.effort || '';
      },
    }, raw(item.model))));
    const apply = async choice => {
      if (scope !== commandScope() || !await run('commands.action', 'model.set', choice)) return;
      close();
    };
    const save = () => {
      const modelName = name.value.trim();
      if (!modelName) { errorText(t('Укажите модель')); return; }
      const same = modelName === usual.model && providerInput.value === usual.provider;
      const choice = same ? {} : { provider: providerInput.value, model: modelName, vision: vision.checked };
      if (same && vision.checked !== (usual.vision !== false)) choice.vision = vision.checked;
      if (effortInput.value !== (same ? usual.effort || '' : '')) choice.effort = effortInput.value;
      return apply(Object.keys(choice).length ? choice : null);
    };
    const close = presentCommand(t('Модель этого чата'), [
      suggestions,
      field('Провайдер', providerInput),
      field('Модель', name),
      field('Усилие размышления', effortInput),
      h('label', { class: 'row' }, vision, h('span', {}, 'Понимает изображения')),
      h('div', { class: 'row' },
        model.own && commandButton('Как в настройках', () => apply(null)),
        commandButton('Применить', save, 'primary')),
    ]);
  }

  function showCommandRetry() {
    const status = state.retry;
    if (!status?.available || state.busy) {
      presentCommand(t('Повторить запрос'), [emptyCommand('Нет запроса для повтора')]);
      return;
    }
    const scope = commandScope();
    presentCommand(t('Повторить запрос'), [
      status.requestText && h('p', { class: 'assistant-message-text' }, raw(status.requestText)),
      status.message && h('p', { class: 'assistant-empty' }, raw(status.message)),
      commandButton('Повторить запрос', async () => {
        if (scope !== commandScope() || state.retry?.requestId !== status.requestId) return;
        if (!await run('retry', ...(status.requestId ? [status.requestId] : []))) return;
        pane = '';
        await readState();
      }, 'primary'),
    ]);
  }

  async function showCommandQueue() {
    const scope = commandScope();
    const items = await commandAction('queue');
    if (scope !== commandScope()) return false;
    presentCommand(t('Очередь сообщений'), items.length ? items.map((item, index) => {
      const move = delta => async () => {
        if (scope !== commandScope() || !await run('commands.action', 'queue.move', item.id, delta)) return;
        await showCommandQueue();
      };
      const restore = async () => {
        if (scope !== commandScope()) return;
        const result = await commandAction('queue.restore', item.id);
        if (scope !== commandScope() || result === false || result == null) return;
        const text = typeof result === 'string' ? result : result.text;
        const original = pendingDraft?.text ?? draft.text;
        setCommandInput([original, text].filter(Boolean).join('\n\n'));
        await readState();
      };
      return h('section', { class: 'card' },
        h('p', { class: 'assistant-message-text' }, raw(item.text)),
        h('p', { class: 'muted small' }, item.steer ? 'Между шагами работы' : 'После завершения работы'),
        h('div', { class: 'row' },
          index > 0 && commandButton('Выше', move(-1)),
          index + 1 < items.length && commandButton('Ниже', move(1)),
          commandButton('Вернуть в поле ввода', restore)));
    }) : [emptyCommand('Очередь пуста')]);
  }

  function showCommandAttach() {
    const choose = type => async () => {
      pane = '';
      renderSheet();
      await changeAttachments('pickAttachment', type);
    };
    const buttons = state.attachmentsAvailable ? [
      commandButton('Файл или картинка', choose('file')),
      commandButton('Снять фото', choose('camera')),
    ] : [];
    if (state.context?.available || state.context?.attached) {
      buttons.push(commandButton(state.context?.attached ? 'Убрать экран' : 'Добавить экран', async () => {
        if (!await run('attachScreen', !state.context?.attached)) return;
        pane = '';
        await readState();
      }));
    }
    presentCommand(t('Вложения'), buttons.length ? buttons : [emptyCommand('Вложения сейчас недоступны')]);
  }

  async function showCommandChanges() {
    const scope = commandScope();
    const history = await commandAction('changes');
    if (scope !== commandScope()) return false;
    const items = history.flatMap(item => {
      const draftChange = item.type === 'draft';
      const change = draftChange ? item.draft : item;
      const id = draftChange ? change?.id : change?.snapshot;
      const nodes = (change?.files || []).map(file => {
        const readDiff = async () => {
          if (scope !== commandScope()) return;
          const diff = await commandAction(draftChange ? 'draft.diff' : 'change.diff', id, file.path);
          if (scope !== commandScope()) return;
          presentCommand(file.path, [
            commandButton('К изменениям', showCommandChanges),
            h('pre', { class: 'assistant-command-diff' }, raw(diff || t('Нет текстовых изменений'))),
          ]);
        };
        const kind = ({ added: 'Добавлено', changed: 'Изменено', removed: 'Удалено' })[file.kind];
        return commandRow(file.path, [draftChange ? t('Черновик') : null, kind && t(kind)].filter(Boolean).join(' · '),
          commandButton('Посмотреть', readDiff));
      });
      if (!draftChange && id && nodes.length) {
        nodes.push(commandButton('Восстановить снимок', () => {
          presentCommand(t('Восстановить снимок?'), [
            emptyCommand('Файлы приложения вернутся к состоянию на момент снимка.'),
            h('div', { class: 'row' },
              commandButton('Назад', showCommandChanges),
              commandButton('Восстановить', async () => {
                if (scope !== commandScope() || !await run('commands.action', 'change.restore', id)) return;
                await showCommandChanges();
              }, 'danger')),
          ]);
        }));
      }
      return nodes;
    });
    presentCommand(t('Изменения агента'), items.length ? items : [emptyCommand('В этой сессии изменений ещё нет')]);
  }

  async function showCommandTools(query) {
    const scope = commandScope();
    const tools = await command('tools', query);
    if (scope !== commandScope()) return false;
    presentCommand(t('Инструменты'), tools.length ? tools.map(tool => {
      const properties = Object.entries(tool.parameters?.properties || {});
      const required = new Set(tool.parameters?.required || []);
      return h('details', { class: 'card', open: tools.length === 1 },
        h('summary', {}, raw(tool.name)),
        h('p', { class: 'small muted' }, raw(tool.description)),
        properties.length ? h('dl', { class: 'assistant-command-stats' }, properties.flatMap(([name, schema]) => [
          h('dt', {}, raw(name + (required.has(name) ? ' *' : ''))),
          h('dd', {}, raw(schema.description || schema.type || '')),
        ])) : null);
    }) : [emptyCommand('Инструменты не найдены')]);
  }

  function stats(values) {
    return h('dl', { class: 'assistant-command-stats' }, values.flatMap(([title, value]) => [
      h('dt', {}, title),
      h('dd', {}, raw(typeof value === 'number' ? value.toLocaleString(document.documentElement.lang) : value ?? t('Нет данных'))),
    ]));
  }

  async function showCommandStats(operation) {
    const scope = commandScope();
    const value = await command(operation);
    if (scope !== commandScope()) return false;
    if (operation === 'context') {
      presentCommand(t('Контекст сессии'), [stats([
        ['Лимит токенов', value.window],
        ['Занято токенов', value.used],
        ['Сообщений в контексте', value.messages],
        ['История сжата', t(value.compacted ? 'Да' : 'Нет')],
      ])]);
    } else {
      const measured = value.calls > 0;
      const cost = typeof value.cost === 'number' ? new Intl.NumberFormat(document.documentElement.lang,
        { style: 'currency', currency: 'USD', maximumFractionDigits: 6 }).format(value.cost) : null;
      presentCommand(t('Расход сессии'), measured ? [stats([
        ['Запросы', value.calls],
        ['Входные токены', value.input],
        ['Выходные токены', value.output],
        ['Токены из кэша', value.cached],
        ['Стоимость', cost],
      ])] : [emptyCommand('В этой сессии нет данных о расходе')]);
    }
  }

  function mountCommands() {
    const workContainer = byId('work-panel');
    if (workContainer && window.ChatWork) workPanel = ChatWork.mount({
      container: workContainer, createVisible: false,
      current: commandScope, request: (method, ...args) => native('work.' + method, ...args),
      present: presentCommand, changed: queueHitAreas, error: errorText,
      decidePlan: (id, text) => text ? native('planAction', id, 'revise', text) : native('planAction', id, 'approve'),
      compacted: () => schedule(0),
    });
    if (!window.ChatCommands) return;
    const popup = byId('command-popup');
    const toggle = byId('history-search-toggle');
    const host = byId('history-search');
    if (toggle && host) {
      historySearch = ChatCommands.search({
        button: toggle, container: host,
        request: query => native('search', query),
        target: item => {
          const log = byId('log');
          if (!Number.isInteger(item.sourceIndex)) return null;
          const visible = state.messages?.find(message => message.index === item.sourceIndex);
          if (!visible || visible.role !== item.role || visible.text !== item.text) return null;
          return log.querySelector('[data-index="' + item.sourceIndex + '"]');
        },
        changed: queueHitAreas,
      });
    }
    if (!popup) return;
    const openCards = (kind, argument) => {
      if (!window.ChatRich) throw new Error(t('Команда сейчас недоступна'));
      if (kind === 'note' && argument) {
        return sendMessage(t('Изучи тему и подготовь содержательную заметку Markdown. Если нужна дополнительная информация, сначала уточни её у меня. Покажи готовую заметку карточкой через chat_present с типом note. Тема: {}', argument));
      }
      return ChatRich.open(kind, cardActions());
    };
    commands = ChatCommands.mount({
      input, container: popup, current: commandScope, request: command, changed: queueHitAreas,
      complete: () => pendingDraft?.text ?? draft.text,
      error: errorText,
      actions: {
        help: showHelp,
        new: () => changeDialog('newSession'),
        chats: async (query, entry, suggestion) => {
          if (suggestion?.thread) return changeDialog('selectSession', suggestion.thread, suggestion.agent);
          if (sessionSearch) sessionSearch.value = query;
          await showSessions(query);
        },
        find: query => {
          if (!historySearch) return false;
          if (sheet() !== 'text') { pane = 'history'; renderSheet(); }
          historySearch.open(query);
        },
        agent: showCommandAgent,
        model: showCommandModel,
        stop: async () => {
          if (state.busy) return run('cancel');
          if (audio.state === 'speaking') return run('stopSpeaking');
          presentCommand(t('Остановить ответ'), [emptyCommand('Сейчас ответ не выполняется')]);
        },
        retry: showCommandRetry,
        queue: showCommandQueue,
        attach: showCommandAttach,
        changes: showCommandChanges,
        tools: showCommandTools,
        context: () => showCommandStats('context'),
        usage: () => showCommandStats('usage'),
        ...workPanel?.commands,
        note: query => openCards('note', query),
        links: () => openCards('links'),
        files: () => openCards('files'),
        custom: async (argument, entry) => {
          const scope = commandScope();
          const result = await command('resolve', entry.name, argument);
          if (scope !== commandScope()) return false;
          if (result.action === 'open') {
            return await flushDraft() && scope === commandScope() && run('commands.action', 'openPath', entry.name);
          }
          if (!result.prompt) return false;
          return sendMessage(result.prompt);
        },
      },
    });
  }

  function actions() {
    byId('expand').onclick = () => {
      pane = pane === 'history' ? '' : 'history';
      renderSheet();
    };
    byId('sessions').onclick = () => {
      clearTimeout(sessionSearchTimer);
      if (pane === 'sessions') { pane = ''; renderSheet(); }
      else {
        if (sessionSearch) sessionSearch.value = '';
        showSessions();
      }
    };
    if (sessionSearch) sessionSearch.oninput = () => {
      clearTimeout(sessionSearchTimer);
      sessionListRequest++;
      sessionSearchTimer = setTimeout(() => {
        if (pane === 'sessions') showSessions(sessionSearch.value.trim());
      }, 175);
    };
    if (byId('participants')) byId('participants').onclick = async () => {
      const { agent, thread } = state;
      try {
        const options = await native('agents');
        if (state.agent !== agent || state.thread !== thread || !['text', 'history'].includes(sheet())) return;
        participantOptions = Array.isArray(options) ? options : [];
        pane = 'participants';
        renderSheet();
      } catch (error) { errorText(error.message); }
    };
    byId('chat').onclick = toggleText;
    byId('drawer-close').onclick = () => {
      if (pane) { pane = ''; renderSheet(); }
      else if (state?.mode === 'text') toggleText();
    };
    byId('new').onclick = () => changeDialog('newSession');
    if (app) app.onclick = openApp;
    byId('close').onclick = async () => { if (await flushDraft()) run('close'); };
    micActions();
    byId('silence').onclick = () => run('stopSpeaking');
    if (byId('retry')) byId('retry').onclick = async event => {
      const button = event.currentTarget;
      button.disabled = true;
      try { if (await run('retry')) await readState(); }
      catch (error) { errorText(error.message); }
      finally { button.disabled = false; }
    };
    byId('cancel').onclick = () => run('cancel');
    byId('screen').onclick = () => run('attachScreen', !state?.context?.attached);
    if (file) file.onclick = () => changeAttachments('pickAttachment', 'file');
    if (camera) camera.onclick = () => changeAttachments('pickAttachment', 'camera');
    byId('resume').onclick = () => changeDialog('resume');
    byId('open').onclick = async () => { if (await flushDraft()) run('openChat'); };
    byId('composer').onsubmit = event => { event.preventDefault(); submit(); };
    input.oninput = draftChanged;
    input.onkeydown = event => {
      if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return;
      event.preventDefault();
      submit();
    };
  }

  function start() {
    const field = byId('wave-field');
    [5, 9, 12, 16, 11, 8, 5].forEach((height, index) => field.append(h('span', {
      style: '--height:' + height + 'px;--delay:' + (-index * .11) + 's',
    })));
    ui.icons(panel);
    mountCommands();
    actions();
    axiko.on('assistant', () => { schedule(); workPanel?.refreshTasks(); });
    axiko.on('tasks', () => workPanel?.refreshTasks());
    axiko.on('chat.commands.changed', () => commands?.invalidate());
    axiko.on('assistant.audio', event => {
      if (!event || (event.id && event.id !== state?.id)) return;
      if (event.generation !== undefined && event.generation < (audio.generation ?? -1)) return;
      audioVersion++;
      if (event.generation !== undefined && event.generation !== audio.generation) audio = {};
      audio = { ...audio, ...event };
      if (event.state) audio.error = event.error || '';
      renderAudio();
    });
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) {
        clearTimeout(refreshTimer);
        refreshTimer = null;
        refreshAt = Infinity;
      } else schedule(0);
    });
    const resize = new ResizeObserver(queueHitAreas);
    for (const node of [panel, ...panel.children]) resize.observe(node);
    window.addEventListener('resize', queueHitAreas);
    queueHitAreas();
    readState().then(() => native('ready')).catch(error => errorText(error.message));
  }

  start();
})();

(() => {
  'use strict';

  const { h, t, raw, icon } = ui;
  const goalLabels = { active: 'В работе', paused: 'На паузе', done: 'Достигнута' };
  const taskLabels = {
    run: 'В работе', done: 'Готово', stopped: 'Остановлено', error: 'Ошибка', interrupted: 'Прервано', queued: 'В очереди',
  };
  const stepLabels = { todo: 'Ожидает', doing: 'В работе', done: 'Готово', skipped: 'Пропущен' };
  const stepIcons = { todo: 'box', doing: 'right', done: 'check', skipped: 'close' };
  const goalLabel = goal => goal.status === 'active' && !goal.running ? 'Активна' : goalLabels[goal.status];
  const canContinue = goal => goal.status === 'paused' || (goal.status === 'active' && !goal.running);
  const empty = text => h('p', { class: 'chat-work-muted' }, text);
  const button = (text, action, kind = '') => h('button', {
    class: 'btn small' + (kind ? ' ' + kind : ''), type: 'button', onclick: action,
  }, text);
  const iconButton = (text, glyph, action) => h('button', {
    class: 'chat-work-quick', type: 'button', title: t(text), 'aria-label': t(text), onclick: action,
  }, icon(glyph));

  function planSummary(plan) {
    const steps = Array.isArray(plan.steps) ? plan.steps : [];
    const finished = steps.filter(step => step.status === 'done' || step.status === 'skipped').length;
    const current = steps.find(step => step.status === 'doing') || steps.find(step => step.status === 'todo');
    const label = plan.state === 'proposed' ? 'На согласовании' : plan.state === 'dropped' ? 'Отменён' :
      steps.length && !current ? 'Завершён' : '';
    return { steps, finished, current, label };
  }

  function mount({ container, current, request, present, decidePlan, error, changed = () => {}, compacted = () => {},
    createVisible = true, openSession = null }) {
    let work = { goal: null, plan: null, planRequestId: null, busy: false, sessions: null };
    let version = 0;
    let view = null;
    let signature;
    let goalChanging = false;
    let deciding = false;
    let taskTimer;
    let taskRequest = 0;
    const taskRetrying = new Set();

    function valid(scope) { return scope === current(); }

    function closeView() {
      const open = view;
      view = null;
      if (open) open.close();
    }

    function activeView(kind) {
      return view?.kind === kind && valid(view.scope) && Boolean(view.host.getClientRects().length) ? view : null;
    }

    function openView(kind, title) {
      closeView();
      const host = h('div', { class: 'chat-work-view', 'data-work-view': kind });
      const entry = { kind, host, scope: current(), close: null };
      view = entry;
      entry.close = present(t(title), host, () => { if (view === entry) view = null; });
      return entry;
    }

    function badge(text, state) {
      return text && h('span', { class: 'chat-work-badge', 'data-state': state }, text);
    }

    function renderBar() {
      const { goal, plan, busy } = work;
      // The pieces of work the chat handed out, each a conversation that can be opened.
      const sessions = openSession && work.sessions?.total ? work.sessions : null;
      const key = JSON.stringify([goal, plan, busy, goalChanging, createVisible, sessions]);
      if (signature === key) return;
      signature = key;
      container.hidden = !goal && !plan && !createVisible && !sessions;
      const blocks = [];
      if (goal) {
        const resume = canContinue(goal);
        const control = resume ? iconButton('Продолжить цель', 'play', () => directGoal('resume')) :
          goal.status === 'active' ? iconButton('Приостановить цель', 'pause', () => directGoal('pause')) : null;
        if (control) control.disabled = goalChanging || (resume && busy);
        blocks.push(h('div', { class: 'chat-work-item', 'data-work-item': 'goal' },
          h('button', { type: 'button', class: 'chat-work-open', title: goal.objective, onclick: showGoal },
            icon('flag'), h('span', { class: 'chat-work-row-text' },
              h('strong', {}, 'Цель'), h('span', { class: 'truncate' }, raw(goal.objective))),
            badge(goalLabel(goal), goal.status)), control));
      } else if (createVisible) {
        blocks.push(h('button', { type: 'button', class: 'chat-work-add', onclick: () => showEditor() },
          icon('flag'), 'Задать цель', icon('plus')));
      }
      if (plan) {
        const summary = planSummary(plan);
        const text = summary.label ? plan.title : summary.current?.text || plan.title;
        blocks.push(h('div', { class: 'chat-work-item', 'data-work-item': 'plan' },
          h('button', { type: 'button', class: 'chat-work-open', title: text, onclick: showPlan },
            icon('list'), h('span', { class: 'chat-work-row-text' },
              h('strong', {}, 'План'), text && h('span', { class: 'truncate' }, raw(text))),
            badge(summary.label || (summary.steps.length ? t('{} из {}', summary.finished, summary.steps.length) : ''),
              plan.state === 'approved' && summary.current ? 'active' : plan.state))));
      }
      if (sessions) {
        blocks.push(h('div', { class: 'chat-work-item', 'data-work-item': 'sessions' },
          h('button', { type: 'button', class: 'chat-work-open', onclick: showSessions },
            icon('bot'), h('span', { class: 'chat-work-row-text' }, h('strong', {}, 'Субсессии')),
            badge(sessions.running ? t('В работе: {}', sessions.running) : String(sessions.total), sessions.running ? 'active' : 'done'))));
      }
      container.replaceChildren(...blocks);
      changed();
    }

    function setState(next) {
      if (!next) return;
      const revised = { ...work, ...next };
      const goalChanged = work.busy !== revised.busy || JSON.stringify(work.goal) !== JSON.stringify(revised.goal);
      const planChanged = work.planRequestId !== revised.planRequestId || JSON.stringify(work.plan) !== JSON.stringify(revised.plan);
      const sessionsChanged = JSON.stringify(work.sessions) !== JSON.stringify(revised.sessions);
      if (!goalChanged && !planChanged && !sessionsChanged) return;
      ++version;
      work = revised;
      renderBar();
      const goalView = goalChanged && activeView('goal');
      if (goalView) renderGoal(goalView);
      const planView = planChanged && activeView('plan');
      if (planView && !deciding) renderPlan(planView);
    }

    async function refresh() {
      const scope = current();
      const ticket = ++version;
      const next = await request('state');
      if (valid(scope) && ticket === version) setState(next);
    }

    async function directGoal(action, payload, scope = current(), setError = error) {
      if (!valid(scope) || goalChanging) return false;
      goalChanging = true;
      renderBar();
      try {
        const next = await request('goal', action, payload || {});
        if (!valid(scope)) return false;
        setState(next);
        return true;
      } catch (failure) {
        if (valid(scope)) setError(failure.message || t('Не удалось обновить цель'));
        return false;
      } finally {
        goalChanging = false;
        renderBar();
        const details = activeView('goal');
        if (details) renderGoal(details);
      }
    }

    function showEditor({ objective, edit = false } = {}) {
      const details = openView('goal-edit', edit ? 'Изменить цель' : 'Задать цель');
      const goal = edit ? work.goal : null;
      const goalInput = h('textarea', { class: 'input', name: 'objective', rows: 3, maxlength: 2000,
        placeholder: 'Какого результата вы хотите?', required: true });
      goalInput.value = objective ?? goal?.objective ?? '';
      const criterionInput = h('textarea', { class: 'input', name: 'criterion', rows: 2, maxlength: 2000,
        placeholder: 'По чему будет понятно, что цель достигнута?', required: true });
      criterionInput.value = goal?.criterion || '';
      const status = h('p', { class: 'chat-work-error', role: 'alert', hidden: true });
      const save = h('button', { class: 'btn primary', type: 'submit' }, edit ? 'Сохранить цель' : 'Сохранить и начать');
      details.host.append(h('form', { class: 'chat-work-fields', onsubmit: async event => {
        event.preventDefault();
        if (!goalInput.value.trim()) { goalInput.focus(); return; }
        if (!criterionInput.value.trim()) { criterionInput.focus(); return; }
        status.hidden = true;
        save.disabled = true;
        const ok = await directGoal(edit ? 'edit' : 'set', { objective: goalInput.value.trim(), criterion: criterionInput.value.trim() },
          details.scope, message => { status.textContent = message; status.hidden = false; changed(); });
        if (ok && view === details) showGoal();
        else save.disabled = false;
      } }, h('label', { class: 'field' }, 'Цель', goalInput),
      h('label', { class: 'field' }, 'Критерий готовности', criterionInput), status,
      h('div', { class: 'chat-work-actions' }, save, button('Отмена', () => goal ? showGoal() : closeView()))));
      changed();
    }

    function showClear() {
      const details = openView('goal-clear', 'Снять цель');
      const remove = button('Снять цель', async () => {
        remove.disabled = true;
        if (await directGoal('clear', {}, details.scope) && view === details) closeView();
        else remove.disabled = false;
      }, 'danger');
      details.host.append(empty('Снять цель в этом чате? История разговора и план сохранятся.'),
        h('div', { class: 'chat-work-actions' }, remove, button('Отмена', showGoal)));
      changed();
    }

    function renderGoal(details) {
      const goal = work.goal;
      if (!goal) {
        details.host.replaceChildren(empty('Цель в этом чате ещё не задана.'),
          button('Задать цель', () => showEditor(), 'primary'));
        changed();
        return;
      }
      const pause = goal.status === 'active' ? button('Приостановить цель', () => directGoal('pause', {}, details.scope)) : null;
      const resume = canContinue(goal) ? button('Продолжить цель', () => directGoal('resume', {}, details.scope), 'primary') : null;
      if (pause) pause.disabled = goalChanging;
      if (resume) resume.disabled = goalChanging || work.busy;
      const edit = button('Изменить цель', () => showEditor({ edit: true }));
      const clear = button('Снять цель', showClear);
      edit.disabled = clear.disabled = goalChanging;
      details.host.replaceChildren(badge(goalLabel(goal), goal.status),
        h('p', { class: 'chat-work-objective' }, raw(goal.objective)),
        goal.criterion && h('div', {}, h('strong', {}, 'Критерий готовности'), h('p', { class: 'chat-work-preserve' }, raw(goal.criterion))),
        goal.progress && h('div', {}, h('strong', {}, 'Прогресс'), h('p', { class: 'chat-work-preserve' }, raw(goal.progress))),
        h('div', { class: 'chat-work-actions' }, ...[resume, pause, edit, clear, button('Задачи чата', showTasks)].filter(Boolean)));
      changed();
    }

    function showGoal() { renderGoal(openView('goal', 'Цель')); }

    function goalCommand(text) {
      const action = text.trim().toLowerCase();
      if (!action || action === 'status') return showGoal();
      if (!work.goal && ['pause', 'resume', 'clear'].includes(action)) { showGoal(); return; }
      if (action === 'pause' || action === 'resume') return directGoal(action);
      if (action === 'clear') return showClear();
      return showEditor({ objective: text });
    }

    function renderPlan(details) {
      const plan = work.plan;
      if (!plan) {
        details.host.replaceChildren(empty('В этом чате пока нет плана.'));
        changed();
        return;
      }
      const summary = planSummary(plan);
      const steps = h('ol', { class: 'chat-work-steps' }, ...summary.steps.map(step => h('li', {
        'data-state': step.status, 'aria-current': step === summary.current && plan.state === 'approved' ? 'step' : null,
      }, icon(stepIcons[step.status] || 'box'), h('div', {}, h('strong', {}, raw(step.text || '')),
        h('small', { class: 'chat-work-muted' }, stepLabels[step.status] || ''),
        step.note && h('p', { class: 'chat-work-preserve' }, raw(step.note))))));
      const nodes = [plan.title && h('p', { class: 'chat-work-objective' }, raw(plan.title)),
        badge(summary.label || t('{} из {}', summary.finished, summary.steps.length), plan.state), steps];
      const id = work.planRequestId;
      if (id && decidePlan && plan.state === 'proposed') {
        const revision = h('textarea', { class: 'input', rows: 2, placeholder: 'Что изменить в плане' });
        const approach = async (text, action) => {
          if (!valid(details.scope) || deciding) return;
          deciding = true;
          action.disabled = true;
          try {
            if (await decidePlan(id, text) && valid(details.scope)) setState({ planRequestId: null });
          } catch (failure) { if (valid(details.scope)) error(failure.message || t('Не удалось ответить на план')); }
          finally { deciding = false; if (view === details && valid(details.scope)) renderPlan(details); }
        };
        const approve = button('Принять план', () => approach('', approve), 'primary');
        const revise = button('Уточнить план', () => {
          if (!revision.value.trim()) { revision.focus(); return; }
          approach(revision.value.trim(), revise);
        });
        nodes.push(h('div', { class: 'chat-work-actions' }, approve),
          h('details', { class: 'chat-work-revise' }, h('summary', {}, 'Попросить изменить план'), revision, revise));
      }
      nodes.push(h('div', { class: 'chat-work-actions' }, button('Задачи чата', showTasks)));
      details.host.replaceChildren(...nodes.filter(Boolean));
      changed();
    }

    function showPlan() { renderPlan(openView('plan', 'План')); }

    function taskTree(rows, details) {
      const keys = new Set(rows.map(row => row.key));
      const printed = new Set();
      const open = new Set(Array.from(details.host.querySelectorAll('details[open]'), node => node.dataset.task));
      const draw = row => {
        printed.add(row.key);
        const retry = row.canRetry && button('Повторить подзадачу', async () => {
          if (!valid(details.scope) || taskRetrying.has(row.key)) return;
          taskRetrying.add(row.key);
          retry.disabled = true;
          try {
            const accepted = await request('task.retry', row.key);
            if (!valid(details.scope)) return;
            if (!accepted) error(t('Подзадачу сейчас нельзя повторить'));
            await loadTasks(details);
          } catch (failure) { if (valid(details.scope)) error(failure.message || t('Не удалось повторить подзадачу')); }
          finally { taskRetrying.delete(row.key); retry.disabled = false; }
        });
        if (retry) retry.disabled = taskRetrying.has(row.key);
        const children = rows.filter(child => child.parent === row.key && !printed.has(child.key)).map(draw);
        const enter = row.session && openSession && button('Открыть субсессию', () => { closeView(); openSession(row.key); });
        const report = row.note || row.result || retry || enter;
        return h('li', {}, h('div', { class: 'chat-work-task' },
          h('div', { class: 'chat-work-task-title' }, h('strong', {}, raw(row.title)), badge(taskLabels[row.state] || '', row.state)),
          h('small', { class: 'chat-work-muted' }, raw([row.agentTitle || row.agent || '', row.model].filter(Boolean).join(' · ')),
            row.step ? ' · ' + t('Шаг {}', row.step) : ''),
          report && h('details', { 'data-task': row.key, open: open.has(row.key) || ((row.state === 'run' || row.canRetry) && !details.ready) },
            h('summary', {}, 'Подробности'), row.note && h('p', { class: 'chat-work-preserve' }, raw(row.note)),
            row.result && h('p', { class: 'chat-work-preserve' }, raw(row.result)),
            (retry || enter) && h('div', { class: 'chat-work-actions' }, enter, retry))),
          children.length > 0 && h('ul', { class: 'chat-work-tasks' }, ...children));
      };
      const roots = rows.filter(row => !keys.has(row.parent)).map(draw);
      return h('ul', { class: 'chat-work-tasks' }, ...roots, ...rows.filter(row => !printed.has(row.key)).map(draw));
    }

    async function loadTasks(details) {
      if (!valid(details.scope) || view !== details) return;
      const ticket = ++taskRequest;
      try {
        const rows = await request('tasks');
        if (ticket !== taskRequest || !valid(details.scope) || view !== details) return;
        const key = JSON.stringify(rows);
        if (details.key === key) return;
        details.key = key;
        const list = Array.isArray(rows) && rows.length ? taskTree(rows, details) : empty('В этом чате пока нет задач.');
        details.ready = true;
        details.list.replaceChildren(list);
      } catch (failure) {
        if (ticket === taskRequest && valid(details.scope) && view === details) details.list.replaceChildren(empty(failure.message));
      }
      changed();
    }

    function showTasks() {
      const details = openView('tasks', 'Задачи чата');
      details.list = h('div', {}, empty('Загрузка…'));
      details.host.append(h('div', { class: 'chat-work-actions chat-work-task-controls' },
        iconButton('Обновить задачи', 'refresh', () => loadTasks(details))), details.list);
      loadTasks(details);
      changed();
    }

    /** The kept conversations of handed-out work: those going on first, then the latest. */
    async function loadSessions(details) {
      if (!valid(details.scope) || view !== details) return;
      const ticket = ++taskRequest;
      try {
        const rows = (await request('tasks')).filter(row => row.session);
        if (ticket !== taskRequest || !valid(details.scope) || view !== details) return;
        const key = JSON.stringify(rows.map(row => [row.key, row.state, row.step, row.model]));
        if (details.key === key) return;
        details.key = key;
        rows.sort((a, b) => (b.state === 'run') - (a.state === 'run') || b.started - a.started);
        details.list.replaceChildren(rows.length ? h('ul', { class: 'chat-work-tasks' }, ...rows.map(row => h('li', {},
          h('button', { type: 'button', class: 'chat-work-session', onclick: () => { closeView(); openSession(row.key); } },
            h('span', { class: 'chat-work-row-text' }, h('strong', {}, raw(row.title)),
              h('small', { class: 'chat-work-muted' }, raw([row.agentTitle || row.agent || '', row.model].filter(Boolean).join(' · ')),
                row.step ? ' · ' + t('Шаг {}', row.step) : '')),
            badge(taskLabels[row.state] || '', row.state), icon('right'))))) : empty('В этом чате пока нет субсессий.'));
      } catch (failure) {
        if (ticket === taskRequest && valid(details.scope) && view === details) details.list.replaceChildren(empty(failure.message));
      }
      changed();
    }

    function showSessions() {
      const details = openView('sessions', 'Субсессии');
      details.list = h('div', {}, empty('Загрузка…'));
      details.host.append(details.list);
      loadSessions(details);
      changed();
    }

    function refreshTasks() {
      if (taskTimer) return;
      taskTimer = setTimeout(() => {
        taskTimer = null;
        const details = activeView('tasks');
        if (details) loadTasks(details);
        const list = activeView('sessions');
        if (list) loadSessions(list);
        // A piece of work has begun or ended: the panel counts them.
        if (openSession) refresh().catch(() => {});
      }, 350);
    }

    function showResult(kind, title, waiting, args) {
      const details = openView(kind, title);
      details.host.append(h('p', { class: 'chat-work-muted', role: 'status' }, waiting));
      changed();
      request(kind, ...args).then(result => {
        if (!valid(details.scope)) return;
        if (kind === 'compact' && result?.compacted) compacted();
        if (view !== details) return;
        if (kind === 'summarize' && result?.text) {
          const markdown = h('div', { class: 'md', 'data-raw': '' });
          markdown.innerHTML = window.ChatRich?.markdown(result.text) ?? ui.md(result.text);
          window.ChatRich?.enhance(markdown);
          details.host.replaceChildren(markdown);
        } else details.host.replaceChildren(empty(result?.message ||
          (result?.compacted ? 'Контекст сжат. История чата сохранена.' : kind === 'compact' ? 'Контекст пока не требует сжатия.' : 'Сводка пока недоступна.')));
        changed();
      }).catch(failure => {
        if (view === details && valid(details.scope)) {
          details.host.replaceChildren(h('p', { class: 'chat-work-error', role: 'alert' }, raw(failure.message)));
          changed();
        }
      });
    }

    function reset() {
      closeView();
      ++version;
      clearTimeout(taskTimer);
      taskTimer = null;
      ++taskRequest;
      setState({ goal: null, plan: null, planRequestId: null, busy: false, sessions: null });
    }

    renderBar();
    return { setState, refresh, reset, refreshTasks,
      allowCreate(value) { if (createVisible !== value) { createVisible = value; renderBar(); } },
      commands: {
        goal: goalCommand, plan: showPlan, tasks: showTasks, sessions: showSessions,
        summarize: focus => showResult('summarize', 'Сводка разговора', 'Готовлю сводку…', [focus]),
        compact: () => showResult('compact', 'Сжатие контекста', 'Сжимаю контекст…', []),
      },
    };
  }

  window.ChatWork = { mount };
})();

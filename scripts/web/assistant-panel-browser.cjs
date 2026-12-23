const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');

const factory = path.resolve(__dirname, '../../app/src/main/assets/factory');
const english = JSON.parse(fs.readFileSync(path.join(factory, 'ui/i18n/en.json'), 'utf8'));

async function main() {
  const browser = await chromium.launch({
    headless: true,
    executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE || undefined,
  });
  try {
    const page = await browser.newPage({ viewport: { width: 360, height: 405 }, reducedMotion: 'reduce' });
    page.setDefaultTimeout(5000);
    const errors = [];
    let light = false;
    page.on('pageerror', error => errors.push(error.message));
    await page.route('https://axiko.local/**', route => {
      const file = path.resolve(factory, '.' + new URL(route.request().url()).pathname);
      if (light && file === path.join(factory, 'ui/kit/kit.css')) {
        const tokens = ':root { color-scheme: light; --bg: #f0f3f7; --surface: #f9fafc; --surface-2: #edf1f5; ' +
          '--ink: #182331; --ink-2: #455266; --line: #becadc; --accent: #2367a7; --accent-ink: #ffffff; ' +
          '--accent-soft: #dbeafe; --radius: 24px; --radius-s: 12px; }';
        return route.fulfill({ body: fs.readFileSync(file, 'utf8') + '\n' + tokens + '\nbody { font-family: Georgia, serif; }', contentType: 'text/css' });
      }
      return file.startsWith(factory + path.sep) && fs.existsSync(file)
        ? route.fulfill({ path: file }) : route.fulfill({ status: 404 });
    });
    await page.addInitScript(dictionary => {
      window.__lang = 'en';
      window.__i18n = dictionary;
      const listeners = new Map();
      const state = {
        id: 'panel-session', thread: 'current-thread', agent: 'axiko', agentTitle: 'Axiko', busy: false, messages: [],
        conversation: false, retry: { phase: 'idle', available: false },
        mode: 'voice', draft: '', draftRevision: 0, draftAudioRevision: 0, saved: true,
        audio: { active: false, state: 'off' }, context: { available: true, attached: false, app: 'Calendar' },
        attachmentsAvailable: true, attachmentsPicking: false, attachments: [],
        profile: { opacity: 84, animation: true, mascot: false }, canOpenChat: false, canResume: true,
      };
      const drafts = new Map([['older-thread', {
        title: 'Earlier assistant conversation', draft: 'Earlier draft', draftRevision: 1, draftAudioRevision: 0,
        messages: [{ role: 'assistant', text: 'Earlier answer' }], saved: true,
      }], ['creatine-thread', {
        title: 'Creatine dosing', agent: 'nora', agentTitle: 'Nora',
        draft: '', draftRevision: 0, draftAudioRevision: 0,
        messages: [{ role: 'assistant', text: 'Notes from Nora' }], saved: true,
      }]]);
      let sequence = 0;
      const switchTo = (thread, next) => {
        drafts.set(state.thread, { title: state.messages[0]?.text || 'Current conversation', messages: state.messages,
          agent: state.agent, agentTitle: state.agentTitle, draft: state.draft, draftRevision: state.draftRevision,
          draftAudioRevision: state.draftAudioRevision, saved: state.saved, goal: state.goal, plan: state.plan });
        Object.assign(state, { agent: 'axiko', agentTitle: 'Axiko', goal: null, plan: null, question: null }, next, { thread, busy: false, reply: '', work: '',
          audio: { active: false, state: 'off' }, conversation: false, retry: { phase: 'idle', available: false },
          attachmentsPicking: false, attachments: [] });
        push();
      };
      const calls = [];
      const launches = [];
      const push = (name = 'assistant', value) => (listeners.get(name) || []).forEach(listener => listener(value));
      const profile = {
        role: false, agent: 'axiko', activation: 'manual', history: 'save',
        layout: 'bottom', opacity: 91, animation: true, mascot: true, screen: true, voice: 'default', conversationIdleSeconds: 180,
      };
      const settingsData = {
        'sys.info': { safeMode: false },
        'models.providers': [], 'agent.list': [{ id: 'axiko', title: 'Axiko' }], 'modules.list': [],
        'speech.status': { engine: 'system' }, 'local.status': [], 'theme.list': [], 'launcher.icons': [],
        'backup.status': { auto: { mode: 'off' } }, 'secret.names': [], 'mcp.servers': [],
        'lang.status': { language: 'en', setting: 'en', languages: [{ name: 'English', code: 'en' }] },
        'usage.summary': { days: [] }, 'bubble.looks': null, 'ui.scale': null,
      };
      const finishAttachment = item => {
        state.attachmentsPicking = false;
        if (item) state.attachments.push(item);
        push();
      };
      window.fixture = { calls, launches, state, push, profile, finishAttachment, failSend: false, deferDraft: false };
      window.axiko = {
        platform: 'android',
        on(name, listener) { listeners.set(name, [...(listeners.get(name) || []), listener]); },
        async native(method, ...args) {
          calls.push([method, ...args]);
          if (method === 'assistant.status' || method === 'assistant.ready') return structuredClone(state);
          if (method === 'assistant.hitAreas') return true;

          if (method === 'assistant.work.goal') {
            const [action, value] = args;
            if (action === 'set') state.goal = { ...value, status: 'active', progress: 'First checkpoint', running: true };
            if (action === 'edit') state.goal = { ...state.goal, ...value };
            if (action === 'pause') Object.assign(state.goal, { status: 'paused', running: false });
            if (action === 'resume') Object.assign(state.goal, { status: 'active', running: true });
            if (action === 'clear') state.goal = null;
            push();
            return { goal: structuredClone(state.goal), plan: structuredClone(state.plan), busy: state.busy };
          }
          if (method === 'assistant.work.tasks') return state.workItems || [];
          if (method === 'assistant.work.task.retry') {
            state.workItems = state.workItems.map(item => item.key === args[0] ? { ...item, state: 'run', canRetry: false } : item);
            push();
            return true;
          }

          if (method === 'assistant.commands.list') return [
            { name: 'new', description: 'Start a new session', enabled: true, builtin: true },
            { name: 'note', description: 'Draft a note', argument: '[topic]', enabled: true, builtin: true },
            { name: 'tools', description: 'Tools available in this chat', argument: '[tool]', suggestions: true, enabled: true, builtin: true },
            { name: 'find', description: 'Search this conversation', argument: '[text]', enabled: true, builtin: true },
            { name: 'links', description: 'Inspect links', enabled: true, builtin: true },
            { name: 'chats', description: 'Open a session', argument: '[query]', suggestions: true, enabled: true, builtin: true },
            ...['goal', 'plan', 'tasks', 'summarize', 'compact'].map(name => ({ name, builtin: true, enabled: true })),
          ];
          if (method === 'assistant.commands.suggest') {
            if (args[0] === 'tools') return [{ value: 'chat_present', label: 'chat_present' }];
            if (args[0] === 'chats') return [
              { value: 'Creatine dosing', label: 'Creatine dosing', description: 'Axiko', agent: 'axiko', thread: 'older-thread' },
              { value: 'Creatine dosing', label: 'Creatine dosing', description: 'Nora', agent: 'nora', thread: 'creatine-thread' },
            ];
            return [];
          }
          if (method === 'assistant.commands.tools') return [{ name: 'chat_present', description: 'Show a result', parameters: {} }];
          if (method === 'assistant.search') {
            const matches = state.messages.flatMap((message, index) => message.text.includes(args[0]) ? [{
              index, sourceIndex: message.index, role: message.role, text: message.text, excerpt: message.text,
            }] : []);
            return { total: matches.length, items: matches };
          }
          if (method === 'assistant.cards.list') return state.cards || [];

          if (method === 'assistant.setMode') {
            state.mode = args[0];
            state.conversation = false;
            state.audio = { active: false, state: state.audio.state === 'speaking' ? 'speaking' : 'off' };
            push();
            return true;
          }
          if (method === 'assistant.setDraft') {
            if (window.fixture.deferDraft) await new Promise(resolve => setTimeout(resolve, 35));
            if (args[1] !== state.thread || (args.length > 2 && args[2] !== state.draftAudioRevision)) return false;
            if (state.draft !== args[0]) state.draftRevision++;
            state.draft = args[0];
            return true;
          }
          if (method === 'assistant.openApp') {
            launches.push({ thread: state.thread, saved: state.saved, draft: state.draft });
            return true;
          }
          if (method === 'assistant.sessions') {
            if (args[0]) return args[0] === 'creatine' ? [{
              id: 'creatine-thread', agent: 'nora', agentTitle: 'Nora', title: 'Creatine dosing',
              current: true, snippet: 'Creatine dosage notes',
            }] : [];
            const rows = [...drafts.entries()].filter(([id, data]) => id !== state.thread &&
              (data.agent ?? 'axiko') === state.agent).map(([id, data]) => ({
              id, title: data.title || 'Assistant conversation', time: 1, current: false, saved: data.saved, busy: false,
            }));
            return [{ id: state.thread, title: state.title || 'Current conversation', time: 2, current: true, saved: state.saved, busy: state.busy }, ...rows];
          }
          if (method === 'assistant.selectSession') {
            if (args[0] === state.thread) return true;
            const chosen = drafts.get(args[0]);
            if (!chosen || (chosen.agent ?? 'axiko') !== (args[1] ?? state.agent)) return false;
            switchTo(args[0], chosen);
            return true;
          }
          if (method === 'assistant.newSession') {
            switchTo('new-thread-' + ++sequence, { draft: '', draftRevision: 0, draftAudioRevision: 0,
              messages: [], title: '', saved: profile.history !== 'temporary' });
            return true;
          }
          if (method === 'assistant.attachScreen') state.context.attached = args[0];
          if (method === 'assistant.pickAttachment') state.attachmentsPicking = true;
          if (method === 'assistant.removeAttachment') state.attachments = state.attachments.filter(item => item.id !== args[0]);
          if (method === 'assistant.startVoice') state.audio = { active: true, state: 'listening' };
          if (method === 'assistant.startConversation') {
            state.conversation = true;
            state.audio = { active: true, state: 'listening' };
          }
          if (method === 'assistant.stopVoice') {
            state.conversation = false;
            state.audio = { active: false, state: 'off' };
          }
          if (method === 'assistant.stopSpeaking') state.audio.state = state.audio.active ? 'listening' : 'off';
          if (method === 'assistant.retry') {
            if (!state.retry.available || state.busy) return false;
            state.retry = { ...state.retry, phase: 'retrying', available: false };
            state.busy = true;
          }
          if (method === 'assistant.send') {
            if (window.fixture.failSend) throw new Error('Send failed');
            if ((args[1] && args[1] !== state.thread) || (args[2] && args[2] !== state.agent)) return false;
            state.messages.push({ role: 'user', text: args[0] });
            state.context.attached = false;
            state.attachments = [];
            if (state.draft.trim() === args[0].trim()) {
              state.draft = '';
              state.draftRevision++;
            }
          }
          if (method === 'assistant.answer' || method === 'assistant.planAction') delete state.question;
          if (method === 'assistant.pref.get') return structuredClone(profile);
          if (method === 'assistant.pref.set') return structuredClone(Object.assign(profile, args[0]));
          if (method === 'pref.get') return args[0] === 'tours.done' ? 'settings' : args[1];
          if (Object.hasOwn(settingsData, method)) return settingsData[method];
          if (!method.startsWith('assistant.')) return {};
          return true;
        },
      };
    }, english);
    await page.goto('https://axiko.local/ui/assistant/index.html');
    const called = (name, ...args) => page.waitForFunction(([method, ...args]) => window.fixture.calls.some(call =>
      JSON.stringify(call) === JSON.stringify(['assistant.' + method, ...args])), [name, ...args]);
    await called('ready');
    const countCalls = name => page.evaluate(method => window.fixture.calls.filter(([call]) => call === method).length, 'assistant.' + name);
    const composer = page.locator('#assistant-input');
    const reply = page.locator('#assistant-reply');
    const panel = page.locator('#assistant-panel');
    const mic = page.locator('#assistant-mic');
    const openApp = page.locator('#assistant-app');
    const speechPreview = page.locator('#assistant-speech-preview');
    const speechText = page.locator('#assistant-speech-text');
    const transcript = page.locator('#assistant-expand');
    assert.equal(await panel.evaluate(node => node.style.getPropertyValue('--assistant-opacity')), '84%');
    assert.equal(await page.locator('#assistant-name').textContent(), 'Axiko');
    assert.equal(await page.locator('#assistant-status').textContent(), 'Ready to talk');
    assert.equal(await page.locator('#assistant-open').isVisible(), false);
    assert.equal(await page.getByRole('button', { name: 'Open Axiko', exact: true }).isEnabled(), true);
    assert.equal(await transcript.isVisible(), false);
    assert.equal(await composer.isVisible(), false);
    const darkColor = await mic.evaluate(node => getComputedStyle(node).backgroundColor);
    assert.equal(await panel.evaluate(node => getComputedStyle(node).backgroundColor), 'rgba(0, 0, 0, 0)');
    assert.equal(await page.evaluate(() => getComputedStyle(document.body).backgroundColor), 'rgba(0, 0, 0, 0)');
    await page.waitForFunction(() => window.fixture.calls.some(call => call[0] === 'assistant.hitAreas'));
    const hitAreas = await page.evaluate(() => window.fixture.calls.filter(call => call[0] === 'assistant.hitAreas').at(-1)[1]);
    assert.ok(hitAreas.width > 0 && hitAreas.height > 0 && hitAreas.rects.length);
    const covers = (x, y) => hitAreas.rects.some(({ left, top, right, bottom }) => x > left && x < right && y > top && y < bottom);
    const bounds = await mic.boundingBox();
    assert.ok(covers(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2), 'the microphone should be touchable');
    const appBounds = await openApp.boundingBox();
    assert.ok(appBounds && covers(appBounds.x + appBounds.width / 2, appBounds.y + appBounds.height / 2),
      'the main app button should be visible and touchable in an empty conversation');
    const file = page.getByRole('button', { name: 'File or picture', exact: true });
    const camera = page.getByRole('button', { name: 'Take photo', exact: true });
    for (const button of [file, camera]) {
      const point = await button.boundingBox();
      assert.ok(point && covers(point.x + point.width / 2, point.y + point.height / 2), 'attachment actions are touchable in voice mode');
    }
    assert.ok(!covers(hitAreas.width / 2, hitAreas.height / 8), 'the top of the viewport should remain touch-through');
    await openApp.click();
    await called('openApp');
    assert.deepEqual(await page.evaluate(() => window.fixture.launches), [{ thread: 'current-thread', saved: true, draft: '' }]);
    await page.locator('#assistant-close').click();
    await called('close');

    await page.locator('#assistant-screen').click();
    await called('attachScreen', true);
    await page.waitForFunction(() => document.querySelector('#assistant-screen').getAttribute('aria-pressed') === 'true');
    await page.locator('#assistant-screen').click();
    await called('attachScreen', false);
    await page.waitForFunction(() => document.querySelector('#assistant-screen').getAttribute('aria-pressed') === 'false');

    await mic.click();
    await called('startVoice');
    await page.waitForFunction(() => document.querySelector('#assistant-panel').dataset.phase === 'listening');
    await page.evaluate(() => {
      window.fixture.push('assistant.audio', { active: true, state: 'hearing', level: 0.7, generation: 2 });
      window.fixture.push('assistant.audio', { transcript: '<b>Words so far', generation: 2 });
    });
    assert.equal(await panel.getAttribute('data-phase'), 'hearing');
    assert.equal(await panel.evaluate(node => Number(node.style.getPropertyValue('--assistant-level'))), 0.7);
    assert.equal(await speechPreview.isVisible(), true);
    assert.equal(await speechText.textContent(), '<b>Words so far');
    assert.equal(await speechText.locator('b').count(), 0);
    assert.deepEqual(await page.evaluate(() => window.fixture.state.messages), []);
    await page.evaluate(() => window.fixture.push('assistant.audio', { transcript: 'Previous turn', generation: 1 }));
    assert.equal(await speechText.textContent(), '<b>Words so far');
    await page.evaluate(() => window.fixture.push('assistant.audio', { transcript: '', generation: 2 }));
    assert.equal(await speechPreview.isVisible(), false);
    await mic.click();
    await called('stopVoice');
    await page.waitForFunction(() => document.querySelector('#assistant-panel').dataset.phase === 'idle');

    await mic.hover();
    await page.mouse.down();
    await called('startConversation');
    await page.mouse.up();
    await page.getByRole('button', { name: 'End conversation', exact: true }).waitFor();
    assert.equal(await countCalls('startConversation'), 1);
    assert.equal(await countCalls('startVoice'), 1, 'Releasing a long press should not send a regular start');
    assert.equal(await countCalls('stopVoice'), 1, 'Releasing a long press should leave the conversation active');

    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.audio = { active: true, state: 'speaking' };
      push();
    });
    await page.waitForFunction(() => document.querySelector('#assistant-panel').dataset.phase === 'speaking');
    await mic.click();
    await called('stopSpeaking');
    await page.getByRole('button', { name: 'End conversation', exact: true }).waitFor();
    assert.equal(await mic.getAttribute('aria-pressed'), 'true');
    assert.equal(await countCalls('stopVoice'), 1, 'Interrupting speech should keep the microphone open');
    await mic.click();
    await page.waitForFunction(() => document.querySelector('#assistant-panel').dataset.phase === 'idle');
    assert.equal(await countCalls('stopVoice'), 2);

    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.busy = true;
      state.work = 'Looking at the calendar';
      window.stream = setInterval(() => {
        state.reply = 'Streaming ' + ((Number(state.reply?.split(' ')[1]) || 0) + 1);
        push();
      }, 25);
    });
    // During sustained invalidations, the UI updates without waiting for a quiet gap.
    await page.waitForFunction(() => document.querySelector('#assistant-reply').textContent.startsWith('Streaming '), undefined, { timeout: 1500 });
    const firstReply = await reply.textContent();
    await page.waitForFunction(first => document.querySelector('#assistant-reply').textContent !== first, firstReply, { timeout: 1500 });
    await page.evaluate(() => clearInterval(window.stream));
    assert.equal(await page.locator('#assistant-work').textContent(), 'Looking at the calendar');
    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.reply = '';
      state.busy = false;
      state.work = '';
      state.messages.push({ role: 'assistant', text: 'Finished appointment' });
      push();
    });
    await page.locator('#assistant-bubbles').getByText('Finished appointment', { exact: true }).waitFor();
    assert.ok((await page.locator('#assistant-reply-bubble').boundingBox()).height < 70, 'short replies stay compact');
    await reply.waitFor({ state: 'hidden', timeout: 10000 });
    await transcript.click();
    await page.locator('#assistant-log').getByText('Finished appointment', { exact: true }).waitFor();
    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.audio = { active: true, state: 'speaking' };
      push();
    });
    await page.waitForFunction(() => document.querySelector('#assistant-panel').dataset.phase === 'speaking');
    const stopsBeforeText = await countCalls('stopSpeaking');
    const micStopsBeforeText = await countCalls('stopVoice');
    await page.locator('#assistant-chat').click();
    await called('setMode', 'text');
    await composer.waitFor();
    await page.locator('#assistant-log').getByText('Finished appointment', { exact: true }).waitFor();
    await composer.fill('In progress, unsent');
    await page.waitForFunction(() => window.fixture.state.draft === 'In progress, unsent');
    assert.equal(await panel.getAttribute('data-phase'), 'speaking', 'Opening text mode keeps current narration playing');
    assert.equal(await mic.getAttribute('aria-pressed'), 'false', 'Opening text mode stops the voice microphone');
    assert.equal(await countCalls('stopSpeaking'), stopsBeforeText);
    assert.equal(await countCalls('stopVoice'), micStopsBeforeText);
    const silence = page.locator('#assistant-silence');
    assert.equal(await silence.isVisible(), true, 'Text mode keeps an explicit narration stop action');
    await silence.click();
    await page.waitForFunction(() => document.querySelector('#assistant-panel').dataset.phase === 'idle');
    assert.equal(await countCalls('stopSpeaking'), stopsBeforeText + 1);
    await mic.click();
    await page.waitForFunction(() => window.fixture.calls.filter(([method]) => method === 'assistant.startVoice').length === 2);
    await page.waitForFunction(() => document.querySelector('#assistant-mic').getAttribute('aria-pressed') === 'true');
    await page.evaluate(() => window.fixture.push('assistant.audio', { transcript: 'Voice draft so far' }));
    assert.equal(await speechPreview.isVisible(), true);
    assert.equal(await speechPreview.evaluate(node => node.parentElement.id), 'assistant-drawer');
    assert.equal(await composer.inputValue(), 'In progress, unsent');
    assert.equal(await page.locator('#assistant-log').getByText('Voice draft so far').count(), 0);
    await page.evaluate(() => {
      const { state, push } = window.fixture;
      push('assistant.audio', { transcript: '' });
      state.draft += ' with dictated text';
      state.draftRevision++;
      state.draftAudioRevision++;
      push();
    });
    await page.waitForFunction(() => document.querySelector('#assistant-input').value === 'In progress, unsent with dictated text');
    assert.equal(await page.evaluate(() => window.fixture.calls.filter(([method]) => method === 'assistant.send').length), 0);
    await mic.click();
    await page.waitForFunction(() => window.fixture.calls.filter(([method]) => method === 'assistant.stopVoice').length === 3);

    await page.locator('#assistant-sessions').click();
    await page.locator('#assistant-sessions-list').getByText('Earlier assistant conversation', { exact: true }).click();
    await called('selectSession', 'older-thread');
    await page.waitForFunction(() => document.querySelector('#assistant-input').value === 'Earlier draft');
    await page.locator('#assistant-log').getByText('Earlier answer', { exact: true }).waitFor();
    await page.locator('#assistant-sessions').click();
    await page.locator('.assistant-session[data-thread="current-thread"]').click();
    await called('selectSession', 'current-thread');
    await page.waitForFunction(() => document.querySelector('#assistant-input').value === 'In progress, unsent with dictated text');

    await page.evaluate(() => { window.fixture.failSend = true; });
    await composer.press('Enter');
    await page.getByText('Send failed', { exact: true }).waitFor();
    assert.equal(await composer.inputValue(), 'In progress, unsent with dictated text');
    await page.evaluate(() => { window.fixture.failSend = false; });
    await composer.press('Enter');
    await page.waitForFunction(() => document.querySelector('#assistant-input').value === '');
    await called('send', 'In progress, unsent with dictated text', 'current-thread', 'axiko');

    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.retry = { phase: 'failed', available: true, partial: 'Here is the beginning', message: 'Network timeout' };
      push();
    });
    const retry = page.getByRole('button', { name: 'Retry request', exact: true });
    const log = page.locator('#assistant-log');
    const partial = log.getByText('Here is the beginning', { exact: true });
    await partial.waitFor();
    assert.equal(await log.getByText('Partial response', { exact: true }).count(), 1);
    await retry.click();
    await called('retry');
    await retry.waitFor({ state: 'hidden' });
    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.messages.push({ role: 'assistant', text: 'Here is the completed answer' });
      state.retry = { phase: 'idle', available: false };
      state.busy = false;
      push();
    });
    await log.getByText('Here is the completed answer', { exact: true }).waitFor();
    assert.equal(await partial.count(), 0);
    assert.equal(await log.getByText('In progress, unsent with dictated text', { exact: true }).count(), 1);
    assert.equal(await countCalls('send'), 2, 'Retry should use its own operation, alongside the failed and successful sends');
    assert.equal(await countCalls('retry'), 1);

    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.messages.push({ role: 'assistant', text: '<img src=x onerror=alert(1)>' });
      state.reply = '';
      push();
    });
    await page.locator('#assistant-log').getByText('<img src=x onerror=alert(1)>', { exact: true }).waitFor();
    assert.equal(await page.locator('#assistant-log img').count(), 0);
    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.question = {
        type: 'ask', id: 'choice',
        form: { questions: [{ question: 'Which day?', options: ['Tuesday', 'Friday'] }] },
      };
      push();
    });
    await page.getByLabel('Friday').check();
    await page.locator('#assistant-question button').click();
    await called('answer', 'choice', { text: 'Which day?\n— Friday' });
    await page.locator('#assistant-question').waitFor({ state: 'hidden' });

    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.question = { type: 'plan', id: 'plan', plan: { title: 'Review proposal', steps: [{ text: 'Draft the schedule' }] } };
      push();
    });
    await page.getByText('Draft the schedule', { exact: true }).waitFor();
    await page.locator('#assistant-question textarea').fill('Use a shorter meeting');
    await page.locator('#assistant-question .assistant-action').click();
    await called('planAction', 'plan', 'revise', 'Use a shorter meeting');
    await page.locator('#assistant-question').waitFor({ state: 'hidden' });

    await page.locator('#assistant-sessions').click();
    await page.locator('#assistant-session-search').fill('creatine');
    await called('sessions', 'creatine');
    const crossAgent = page.locator('#assistant-sessions-list').getByRole('button', { name: /Creatine dosing/ });
    await crossAgent.waitFor();
    assert.equal(await crossAgent.getAttribute('aria-current'), null, 'Current in the main app is separate from current in the panel');
    await crossAgent.click();
    await called('selectSession', 'creatine-thread', 'nora');
    await log.getByText('Notes from Nora', { exact: true }).waitFor();
    assert.equal(await page.locator('#assistant-name').textContent(), 'Nora');

    await page.evaluate(() => { window.fixture.profile.history = 'temporary'; });
    await page.locator('#assistant-sessions').click();
    await page.locator('#assistant-new').click();
    await called('newSession');
    await page.locator('#assistant-log').getByText('Earlier answer', { exact: true }).waitFor({ state: 'hidden' });
    assert.equal(await composer.inputValue(), '');
    assert.equal(await transcript.isVisible(), false);

    // Leave immediately after editing so the normal autosave debounce has not elapsed.
    await page.evaluate(() => {
      window.fixture.deferDraft = true;
      const draft = document.querySelector('#assistant-input');
      draft.value = 'Draft to keep when opening Axiko';
      draft.dispatchEvent(new Event('input', { bubbles: true }));
      document.querySelector('#assistant-app').click();
    });
    await page.waitForFunction(() => window.fixture.launches.length === 2);
    assert.deepEqual(await page.evaluate(() => window.fixture.launches.at(-1)), {
      thread: 'new-thread-1', saved: false, draft: 'Draft to keep when opening Axiko',
    });

    const attachments = page.locator('#assistant-attachments');
    const send = page.locator('#assistant-send');
    await file.click();
    await called('pickAttachment', 'file');
    await file.waitFor();
    await page.waitForFunction(() => document.querySelector('#assistant-file').disabled);
    assert.equal(await camera.isDisabled(), true);
    assert.equal(await send.isDisabled(), true);
    await page.evaluate(() => window.fixture.finishAttachment());
    await page.waitForFunction(() => !document.querySelector('#assistant-file').disabled);
    assert.equal(await attachments.isVisible(), false, 'cancelling the picker creates no pending attachment');
    assert.equal(await composer.inputValue(), 'Draft to keep when opening Axiko');

    const fileName = '<img src=x onerror=alert(1)> description for the assistant document.pdf';
    await file.click();
    await page.evaluate(name => window.fixture.finishAttachment({ id: 'picked', name, kind: 'file' }), fileName);
    await attachments.getByText(fileName, { exact: true }).waitFor();
    assert.equal(await attachments.locator('img').count(), 0);
    await camera.click();
    await called('pickAttachment', 'camera');
    await page.evaluate(() => window.fixture.finishAttachment({ id: 'taken', name: 'Camera photo with another long descriptive file name.jpg', kind: 'image' }));
    await attachments.getByText('Camera photo with another long descriptive file name.jpg', { exact: true }).waitFor();
    assert.equal(await composer.getAttribute('placeholder'), 'What to do with this?');

    for (const viewport of [{ width: 340, height: 174 }, { width: 448, height: 572 }, { width: 640, height: 510 }]) {
      await page.setViewportSize(viewport);
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth === innerWidth));
      const position = await mic.boundingBox();
      assert.ok(Math.abs(position.x + position.width / 2 - viewport.width / 2) < 2, 'mic centered in the viewport');
      const bounds = await composer.boundingBox();
      assert.ok(bounds && bounds.height >= 44 && bounds.y >= 0 && bounds.y + bounds.height <= viewport.height);
      await composer.click({ trial: true });
      const preview = await attachments.boundingBox();
      assert.ok(preview && preview.x >= 0 && preview.x + preview.width <= viewport.width);
    }

    await attachments.getByRole('button', { name: 'Remove attachment ' + fileName }).click();
    await called('removeAttachment', 'picked');
    await attachments.getByText(fileName, { exact: true }).waitFor({ state: 'hidden' });
    await composer.fill('What is in this photo?');
    await page.evaluate(() => { window.fixture.failSend = true; });
    await composer.press('Enter');
    await page.getByText('Send failed', { exact: true }).waitFor();
    assert.equal(await attachments.isVisible(), true);
    assert.equal(await composer.inputValue(), 'What is in this photo?');
    await page.evaluate(() => { window.fixture.failSend = false; });
    await composer.press('Enter');
    await called('send', 'What is in this photo?', 'new-thread-1', 'axiko');
    await attachments.waitFor({ state: 'hidden' });


    await page.setViewportSize({ width: 360, height: 405 });
    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.messages = [
        { role: 'assistant', index: 31, text: '**Repeated** reply' },
        { role: 'assistant', index: 32, text: '**Repeated** reply' },
      ];
      state.cards = [{ id: 'test-links', type: 'links', title: 'Research sources',
        links: [{ title: 'Reference', url: 'https://example.org/' }] }];
      push();
    });
    await log.getByText('Repeated', { exact: true }).first().waitFor();
    assert.equal(await log.locator('strong', { hasText: 'Repeated' }).count(), 2);
    await composer.fill('Unsent message');
    await called('setDraft', 'Unsent message', 'new-thread-1', 0, 'axiko');

    const cdp = await page.context().newCDPSession(page);
    try {
      await composer.fill('/');
      await page.getByRole('option', { name: /\/tools/ }).waitFor();
      await cdp.send('Input.imeSetComposition', { text: 'n', selectionStart: 1, selectionEnd: 1 });
      assert.equal(await composer.inputValue(), '/n');
      await page.getByRole('option', { name: /\/note/ }).waitFor({ timeout: 3000 });
      await page.getByRole('option', { name: /\/new/ }).waitFor({ timeout: 3000 });
      assert.equal(await page.getByRole('option').count(), 2);
      await cdp.send('Input.insertText', { text: 'n' });
      assert.equal(await composer.inputValue(), '/n');
    } finally {
      await cdp.detach();
    }
    await composer.fill('/to');
    await page.getByRole('option', { name: /\/tools/ }).waitFor();
    await composer.press('ArrowDown');
    await composer.press('Enter');
    assert.equal(await composer.inputValue(), '/tools ');
    await called('commands.suggest', 'tools', '');
    await page.getByRole('option', { name: 'chat_present' }).click();
    assert.equal(await composer.inputValue(), '/tools chat_present');
    await composer.press('Enter');
    await called('commands.tools', 'chat_present');
    await page.locator('#assistant-command-view summary').getByText('chat_present').waitFor();
    assert.equal(await composer.inputValue(), 'Unsent message');
    await page.locator('#assistant-drawer-close').click();

    const searchCount = await countCalls('commands.suggest');
    await composer.fill('/find Repeated');
    await composer.press('Enter');
    await called('search', 'Repeated');
    const search = page.locator('#assistant-history-search');
    await search.locator('.chat-search-count').getByText('1 / 2').waitFor();
    assert.equal(await log.locator('.chat-search-hit').getAttribute('data-index'), '31');
    await search.locator('.chat-search-field').press('Enter');
    assert.equal(await log.locator('.chat-search-hit').getAttribute('data-index'), '32');
    await search.locator('.chat-search-field').press('Escape');
    assert.equal(await search.isVisible(), false);
    assert.equal(await log.locator('.chat-search-hit').count(), 0);
    assert.equal(await countCalls('commands.suggest'), searchCount, 'free-form search has no argument suggestions');
    const searchButton = page.locator('#assistant-history-search-toggle');
    await searchButton.click();
    assert.equal(await search.locator('.chat-search-field').evaluate(node => document.activeElement === node), true);
    await searchButton.click();

    await composer.fill('/links');
    await composer.press('Enter');
    await called('cards.list', 'links');
    await page.locator('#assistant-command-view').getByText('Research sources').waitFor();
    await page.locator('#assistant-drawer-close').click();

    const sent = await countCalls('send');
    await composer.fill('/missing');
    await composer.press('Enter');
    await page.locator('#assistant-error').waitFor();
    assert.equal(await countCalls('send'), sent, 'unknown commands stay in the composer');
    assert.equal(await composer.inputValue(), '/missing');

    await composer.fill('/chats creatine');
    await page.getByRole('option', { name: /Creatine dosing/ }).last().click();
    await composer.press('Enter');
    await page.waitForFunction(() => window.fixture.state.thread === 'creatine-thread');
    await log.getByText('Notes from Nora', { exact: true }).waitFor();

    const work = page.locator('#assistant-work-panel');
    const workView = kind => page.locator('[data-work-view="' + kind + '"]');
    await work.locator('.chat-work-add').click();
    await workView('goal-edit').locator('[name=objective]').fill('Review the notes');
    await workView('goal-edit').locator('[name=criterion]').fill('List the open questions');
    await workView('goal-edit').locator('button[type=submit]').click();
    await called('work.goal', 'set', { objective: 'Review the notes', criterion: 'List the open questions' });
    await workView('goal').getByText('First checkpoint').waitFor();
    await page.locator('#assistant-drawer-close').click();
    await work.locator('[data-work-item=goal] .chat-work-quick').click();
    await called('work.goal', 'pause', {});
    await work.locator('[data-state=paused]').waitFor();
    await page.locator('#assistant-chat').click();
    await page.locator('#assistant-drawer').waitFor({state:'hidden'});
    await work.getByText('Review the notes').waitFor();
    await page.evaluate(() => {
      const { state, push } = window.fixture;
      state.plan = { title: 'Review plan', state: 'approved', steps: [
        { text: 'Check the source', status: 'done' }, { text: 'Write down questions', status: 'doing' },
      ] };
      state.workItems = [
        {key:'review', agent:'nora', title:'Review', state:'done'},
        {key:'find-source', parent:'review', agent:'nora', title:'Find the source', state:'error', canRetry:true, result:'Source missing'},
      ];
      push();
    });
    await work.getByText('Write down questions').click();
    await workView('plan').locator('[aria-current=step]').getByText('Write down questions').waitFor();
    await workView('plan').getByRole('button').click();
    await workView('tasks').getByText('Source missing').waitFor();
    await workView('tasks').locator('details button').click();
    await called('work.task.retry', 'find-source');
    await workView('tasks').locator('[data-state=run]').waitFor();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 360);
    await page.locator('#assistant-drawer-close').click();
    await page.locator('#assistant-chat').click();
    await composer.fill('/goal resume');
    await composer.press('Enter');
    await called('work.goal', 'resume', {});
    await work.locator('[data-state=active]').first().waitFor();

    light = true;
    await page.reload();
    await called('ready');
    assert.equal(await mic.evaluate(node => getComputedStyle(node).backgroundColor), 'rgb(35, 103, 167)');
    assert.notEqual(await mic.evaluate(node => getComputedStyle(node).backgroundColor), darkColor);
    assert.match(await mic.evaluate(node => getComputedStyle(node).fontFamily), /Georgia/iu);
    assert.equal(await panel.evaluate(node => getComputedStyle(node).backgroundColor), 'rgba(0, 0, 0, 0)');

    // Reopening a shared chat can race the first user message, a remote retry, or a stream.
    const userBubble = page.locator('#assistant-user-bubble');
    const replyBubble = page.locator('#assistant-reply-bubble');
    const updatePanel = async patch => {
      await page.evaluate(update => {
        Object.assign(window.fixture.state, update);
        window.fixture.push();
      }, patch);
      await page.waitForFunction(work => document.querySelector('#assistant-work').textContent === work, patch.work);
    };
    const history = Array.from({ length: 24 }, (_, i) => ({
      role: i % 2 ? 'assistant' : 'user', index: 40 + i, text: 'Previous message ' + i,
    }));
    await updatePanel({ id: 'reopened', previewFrom: 64, busy: true, messages: history, work: 'Opening' });
    assert.equal(await userBubble.isVisible(), false, 'A busy chat can still contain only previous turns');
    assert.equal(await replyBubble.isVisible(), false);
    await transcript.click();
    await log.getByText('Previous message 23', { exact: true }).waitFor();
    await transcript.click();
    const shifted = [...history.slice(1), { role: 'user', index: 64, text: 'New request' }];
    await updatePanel({ messages: shifted, work: 'New turn' });
    await userBubble.getByText('New request').waitFor();
    assert.equal(await replyBubble.isVisible(), false, 'The rolling transcript must not replay the preceding reply');
    await updatePanel({ reply: 'Current stream', work: 'Streaming' });
    await replyBubble.getByText('Current stream').waitFor();
    await updatePanel({ reply: '', work: 'Retrying' });
    assert.equal(await replyBubble.isVisible(), false, 'Clearing a live fragment must not reveal an old answer');
    await updatePanel({ id: 'again', previewFrom: 65, busy: false, reply: 'Stale fragment', work: 'Idle' });
    assert.equal(await replyBubble.isVisible(), false);
    assert.equal(await userBubble.isVisible(), false);
    await updatePanel({ id: 'wake', previewFrom: 64, busy: true, reply: 'Already streaming', work: 'Wake' });
    await userBubble.getByText('New request').waitFor();
    await replyBubble.getByText('Already streaming').waitFor();

    await page.setViewportSize({ width: 360, height: 720 });
    await page.goto('https://axiko.local/ui/settings/index.html?tab=assistant');
    const preview = page.getByRole('button', { name: 'Try the panel', exact: true });
    await preview.waitFor();
    assert.ok(await preview.isDisabled());
    await page.getByRole('button', { name: 'Choose an Android assistant' }).click();
    await called('settings');
    await page.evaluate(() => {
      window.fixture.profile.role = true;
      document.dispatchEvent(new Event('visibilitychange'));
    });
    await preview.click();
    await called('preview');
    await page.locator('#assistant-talk select').filter({ has: page.locator('option[value="voice"]') })
      .selectOption('voice');
    await called('pref.set', { activation: 'voice' });
    await page.locator('#assistant-talk select').filter({ has: page.locator('option[value="temporary"]') })
      .selectOption('temporary');
    await called('pref.set', { history: 'temporary' });
    const idle = page.getByRole('spinbutton', { name: 'End conversation after an idle pause (seconds)' });
    assert.equal(await idle.inputValue(), '180');
    await idle.fill('0');
    await idle.blur();
    await called('pref.set', { conversationIdleSeconds: 0 });
    await page.getByRole('slider', { name: 'Panel opacity', exact: true }).fill('73');
    await called('pref.set', { opacity: 73 });
    await page.getByLabel('Animate the waveform', { exact: true }).uncheck();
    await called('pref.set', { animation: false });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth === innerWidth));

    assert.deepEqual(errors, []);
    console.log('Assistant panel and settings browser regression passed');
  } finally {
    await browser.close();
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });

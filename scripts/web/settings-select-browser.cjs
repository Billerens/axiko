const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');

const factory = path.resolve(__dirname, '../../app/src/main/assets/factory');
const origin = 'https://axiko.local';
const sections = [
  ['assistant', '#assistant-talk select, #assistant-look select', 6],
  ['voice', '#voice select', 1],
  ['agents', '#retry-limit select', 1],
  ['look', '#lang select', 1],
];

async function openSettings(browser, width, singleNetwork = false) {
  const page = await browser.newPage({
    viewport: { width, height: 800 },
    hasTouch: width < 500,
    isMobile: width < 500,
  });
  page.setDefaultTimeout(7000);
  await page.route(origin + '/**', route => {
    const file = path.resolve(factory, '.' + new URL(route.request().url()).pathname);
    return file.startsWith(factory + path.sep) && fs.existsSync(file) && fs.statSync(file).isFile()
      ? route.fulfill({ path: file }) : route.fulfill({ status: 404 });
  });
  await page.addInitScript(({ platform, withExistingDevice, singleNetwork }) => {
    window.__lang = 'ru';
    window.axikoProbe = true;
    window.modelSettingsCalls = [];
    const device = { id: 'device', name: 'На устройстве', baseUrl: 'local:' };
    const response = {
      'sys.info': { version: '0.3.2', device: 'Test phone', android: '16' },
      'lang.status': { language: 'ru', setting: 'auto', languages: [{ code: 'ru', name: 'Русский' }] },
      'speech.status': { engine: 'system', ready: true },
      'tts.local.status': { ready: true, voice: 0, voices: 10, speed: 1 },
      'wake.status': { name: 'Axiko', on: false, lightReady: true, spottable: true },
      'assistant.pref.get': { role: true, agent: 'notes', history: 'save' },
      'agent.list': [
        { id: 'axiko', title: 'Axiko' },
        { id: 'notes', title: 'Помощник для заметок и исследований', role: 'notes' },
      ],
      'models.providers': [
        { id: 'cloud', name: 'OpenRouter — личные облачные модели', baseUrl: 'https://openrouter.ai/api/v1', hasKey: true },
        ...(singleNetwork ? [] : [{ id: 'local', name: 'Локальный сервер для тестов', baseUrl: 'http://localhost/v1' }]),
        ...(withExistingDevice ? [device] : []),
      ],
      'models.roles': {
        main: { provider: 'cloud', model: 'google/gemini-flash' },
        tts: { provider: 'cloud', model: 'google/gemini-flash-tts', voice: 'Kore' },
        ...(withExistingDevice ? { embed: { provider: 'device', model: 'custom-embedding', context: 256 } } : {}),
      },
      'models.list': [
        { id: 'local-chat', embedding: false },
        { id: 'embeddinggemma-2', embedding: true },
        ...(withExistingDevice ? [{ id: 'custom-embedding', embedding: true }] : []),
      ],
      'backup.status': { auto: { mode: 'off' } },
      'webcache.info': { files: 0 },
      'update.state': { status: 'current', installedVersion: '0.3.2' },
      'usage.summary': { days: [] },
      'local.status': [
        { id: 'local-chat', title: 'Local chat', installed: withExistingDevice },
        { id: 'embeddinggemma-2', title: 'EmbeddingGemma 2', embedding: true },
        ...(withExistingDevice ? [{ id: 'custom-embedding', title: 'Custom embedding', embedding: true, installed: true }] : []),
      ],
      'modules.list': [],
      'specialized.list': [
        { id: 'bergamot', kind: 'translate', title: 'Bergamot', local: 'bergamot', installed: false },
        { id: 'index-translate-2b', kind: 'translate-context', title: 'Index-Translate 2B', local: 'gguf', installed: false },
        { id: 'embeddinggemma-2', kind: 'embedding', title: 'EmbeddingGemma 2', local: 'litert-embed', installed: false },
        { id: 'tinyaudio-mf', kind: 'sound', title: 'TinyAudio-MF', local: 'tinyaudio', installed: false },
        { id: 'stable-audio-open-small', kind: 'sound', title: 'Stable Audio Open Small', providerReady: !singleNetwork,
          ...(!singleNetwork ? { provider: { id: 'local', model: 'audio-endpoint', protocol: 'soundbox' } } : {}) },
      ],
      'secret.names': [], 'mcp.servers': [], 'theme.list': [], 'bubble.looks': { looks: [] }, 'launcher.icons': [],
    };
    window.axiko = {
      platform,
      on: () => () => {},
      back() {},
      eval: async () => true,
      async native(name, ...args) {
        if (name === 'models.setRoles') {
          window.modelSettingsCalls.push([name, ...args]);
          response['models.roles'] = args[0];
          return true;
        }
        if (name === 'specialized.install' || name === 'specialized.config') {
          window.modelSettingsCalls.push([name, ...args]);
          const model = response['specialized.list'].find(entry => entry.id === args[0]);
          if (name === 'specialized.install') {
            model.installed = true;
            if (model.kind === 'embedding' && !response['models.providers'].includes(device)) {
              response['models.providers'] = response['models.providers'].concat(device);
            }
          } else {
            model.provider = args[1].id ? args[1] : undefined;
            model.providerReady = response['models.providers'].some(provider => provider.id === args[1].id);
          }
          return true;
        }
        if (name === 'pref.get') {
          return args[0] === 'chat.retryLimit' ? 'unlimited' : args[1] ?? null;
        }
        return response[name] ?? {};
      },
    };
  }, { platform: width < 500 ? 'android' : 'web', withExistingDevice: width < 1000, singleNetwork });
  await page.goto(origin + '/ui/settings/index.html?tab=assistant');
  return page;
}

async function measureFields(page, tab, selector, count) {
  await page.locator('#tabs [data-id="' + tab + '"]').click();
  await page.waitForFunction(({ selector, count }) => {
    const fields = Array.from(document.querySelectorAll(selector));
    return fields.length === count && fields.every(field => field.querySelector('.select-trigger selectedcontent .select-label'));
  }, { selector, count });
  return page.locator(selector).evaluateAll(fields => fields.map(field => {
    const row = field.parentElement;
    const rowBox = row.getBoundingClientRect();
    const rowStyle = getComputedStyle(row);
    const label = row.querySelector(':scope > .grow').getBoundingClientRect();
    const box = field.getBoundingClientRect();
    return {
      text: field.selectedOptions[0].textContent,
      rowWidth: row.clientWidth - parseFloat(rowStyle.paddingLeft) - parseFloat(rowStyle.paddingRight),
      left: box.left - rowBox.left - parseFloat(rowStyle.paddingLeft),
      width: box.width,
      labelRight: label.right,
      labelBottom: label.bottom,
      fieldLeft: box.left,
      fieldTop: box.top,
      textWidth: field.querySelector('selectedcontent .select-label').clientWidth,
    };
  }));
}

async function checkPopup(page, width, field, minWidth = 0) {
  await field.scrollIntoViewIfNeeded();
  if (width < 500) await field.tap();
  else await field.click();
  await field.evaluate(field => field.matches(':open') || Promise.reject(new Error('Picker did not open')));
  const sizes = await field.evaluate(field => {
    const option = field.options[0].getBoundingClientRect();
    return { field: field.getBoundingClientRect().width, option: option.width, left: option.left, right: option.right, viewport: innerWidth };
  });
  assert.ok(sizes.option >= Math.max(sizes.field, minWidth) - 14, JSON.stringify(sizes));
  assert.ok(sizes.left >= 0 && sizes.right <= sizes.viewport, JSON.stringify(sizes));
  await page.keyboard.press('Escape');
}

async function checkProviderVoiceSheet(page, width) {
  await page.getByRole('button', { name: /Голос провайдера/ }).click();
  const fields = page.locator('.sheet .field > select');
  await fields.nth(1).waitFor();
  const sizes = await fields.evaluateAll(inputs => inputs.map(field => ({
    width: field.getBoundingClientRect().width,
    available: field.parentElement.getBoundingClientRect().width,
    text: field.selectedOptions[0].textContent,
  })));
  assert.equal(sizes.length, 2);
  assert.match(sizes[0].text, /OpenRouter/);
  assert.match(sizes[1].text, /Kore/);
  assert.ok(sizes.every(value => Math.abs(value.width - value.available) <= 1), JSON.stringify(sizes));
  await checkPopup(page, width, fields.nth(1));
}

async function checkCompactPicker(page, width) {
  const minimum = await page.evaluate(() => 16 * parseFloat(getComputedStyle(document.documentElement).fontSize));
  for (const side of ['left', 'right']) {
    await page.evaluate(side => {
      const select = document.createElement('select');
      select.id = 'compact-picker-qa';
      select.className = 'input';
      Object.assign(select.style, {
        position: 'fixed', bottom: '8px', [side]: '8px', width: '112px', zIndex: 2000,
      });
      select.append(new Option('Повседневный режим для работы и заметок', 'normal'));
      select.append(new Option('Подробный режим для большой исследовательской задачи', 'extended'));
      document.body.append(select);
    }, side);
    const field = page.locator('#compact-picker-qa');
    await checkPopup(page, width, field, minimum);
    await field.evaluate(field => field.remove());
  }
}

async function checkSpecializedModels(page, withExistingDevice) {
  await page.locator('#tabs [data-id="models"]').click();
  const catalogue = page.locator('#specialized-catalog');
  const deviceMode = page.locator('#specialized-device-mode');
  const serverMode = page.locator('#specialized-server-mode');
  const category = kind => page.locator('#specialized-tabs').locator('[data-specialized-kind="' + kind + '"]');
  await catalogue.getByRole('heading', { name: 'Bergamot' }).waitFor();
  assert.equal(await catalogue.getByRole('button', { name: 'Провайдер' }).count(), 0);
  assert.equal(await category('image').count(), 0);
  assert.equal(await category('music').count(), 0);
  assert.ok(await category('translate-context').isVisible());
  assert.ok(await category('sound').isVisible());
  assert.ok(await serverMode.isVisible());
  assert.equal(await deviceMode.getAttribute('aria-pressed'), 'true');
  assert.equal(await page.locator('#specialized-server, #specialized-server-model').count(), 0);
  assert.deepEqual(await page.evaluate(() => window.modelSettingsCalls), []);

  await catalogue.getByRole('button', { name: 'Скачать' }).click();
  await catalogue.getByRole('button', { name: 'Удалить' }).waitFor();

  const local = page.locator('#local');
  await local.getByText(/Local chat/).waitFor();
  assert.equal(await local.getByText(/Custom embedding/).count(), withExistingDevice ? 1 : 0);
  assert.equal(await local.getByText(/EmbeddingGemma 2/).count(), 0);
  assert.equal(await local.getByText(/Local chat/).count(), 1);
  await category('embedding').click();
  await catalogue.getByRole('heading', { name: 'EmbeddingGemma 2' }).waitFor();
  assert.ok(await serverMode.isHidden());
  await catalogue.getByRole('button', { name: 'Скачать' }).click();
  await catalogue.getByRole('button', { name: 'Удалить' }).waitFor();
  assert.equal(await local.getByText(/EmbeddingGemma 2/).count(), 0);

  const sheet = page.locator('.sheet');
  const modelInput = sheet.locator('input.mono').first();
  await catalogue.getByRole('button', { name: 'Использовать для памяти' }).click();
  assert.equal(await sheet.locator('select').first().inputValue(), 'device');
  assert.equal(await modelInput.inputValue(), 'embeddinggemma-2');
  await modelInput.fill('');
  await sheet.getByRole('button', { name: 'Показать модели провайдера' }).click();
  await sheet.getByRole('button', { name: 'embeddinggemma-2' }).waitFor();
  assert.equal(await sheet.getByRole('button', { name: 'custom-embedding' }).count(), withExistingDevice ? 1 : 0);
  assert.equal(await sheet.getByRole('button', { name: 'local-chat' }).count(), 0);
  await sheet.getByRole('button', { name: 'embeddinggemma-2' }).click();
  await sheet.getByRole('button', { name: 'Сохранить' }).click();
  await sheet.waitFor({ state: 'hidden' });
  await catalogue.getByText('Используется для памяти', { exact: true }).waitFor();
  assert.equal(await catalogue.getByRole('button', { name: 'Использовать для памяти' }).count(), 0);

  await category('sound').click();
  const tinyAudio = catalogue.locator('article').filter({ has: page.getByRole('heading', { name: 'TinyAudio-MF' }) });
  const localSound = catalogue.getByRole('heading', { name: 'TinyAudio-MF' });
  const remoteSound = catalogue.locator('article').filter({ has: page.getByRole('heading', { name: 'Stable Audio Open Small' }) });
  await localSound.waitFor();
  assert.equal(await remoteSound.count(), 0);
  assert.equal(await tinyAudio.getByRole('button', { name: 'Проверить готовность' }).count(), 0);
  await tinyAudio.getByRole('button', { name: 'Скачать' }).click();
  await tinyAudio.getByRole('button', { name: 'Удалить' }).waitFor();

  await category('translate-context').click();
  const contextualTranslation = catalogue.locator('article').filter({ has: page.getByRole('heading', { name: 'Index-Translate 2B' }) });
  await serverMode.click();
  await contextualTranslation.getByRole('heading', { name: 'Index-Translate 2B' }).waitFor();
  assert.equal(await serverMode.getAttribute('aria-pressed'), 'true');
  assert.equal(await localSound.count(), 0);
  assert.equal(await catalogue.getByRole('heading', { name: 'EmbeddingGemma 2' }).count(), 0);
  assert.equal(await catalogue.getByRole('button', { name: 'Скачать' }).count(), 0);
  assert.equal(await catalogue.locator('select').count(), 0);
  await contextualTranslation.getByRole('button', { name: 'Подключить', exact: true }).click();
  const serverFields = sheet.locator('select');
  assert.equal(await serverFields.count(), 2);
  assert.equal(await serverFields.first().locator('option').count(), 2);
  assert.equal(await serverFields.last().inputValue(), 'openai');
  await serverFields.first().selectOption('cloud');
  await modelInput.fill('remote/translator');
  await sheet.getByRole('button', { name: 'Сохранить' }).click();
  await sheet.waitFor({ state: 'hidden' });
  await contextualTranslation.getByText('OpenRouter — личные облачные модели · remote/translator', { exact: true }).waitFor();

  await category('sound').click();
  await remoteSound.getByText('Локальный сервер для тестов · audio-endpoint', { exact: true }).waitFor();
  assert.ok(await deviceMode.isVisible());
  assert.equal(await serverMode.getAttribute('aria-pressed'), 'true');
  assert.equal(await contextualTranslation.count(), 0);
  assert.equal(await tinyAudio.getByRole('button', { name: 'Скачать' }).count(), 0);
  assert.equal(await catalogue.locator('select').count(), 0);
  await remoteSound.getByRole('button', { name: 'Изменить подключение' }).click();
  assert.equal(await serverFields.count(), 2);
  assert.equal(await serverFields.first().inputValue(), 'local');
  assert.equal(await serverFields.last().inputValue(), 'soundbox');
  assert.equal(await modelInput.inputValue(), 'audio-endpoint');
  await sheet.getByRole('button', { name: 'Сохранить' }).click();
  await sheet.waitFor({ state: 'hidden' });
  await remoteSound.getByText('Локальный сервер для тестов · audio-endpoint', { exact: true }).waitFor();

  await deviceMode.click();
  await tinyAudio.getByRole('button', { name: 'Удалить' }).waitFor();
  assert.equal(await remoteSound.count(), 0);
  assert.deepEqual(await page.evaluate(() => window.modelSettingsCalls), [
    ['specialized.install', 'bergamot', {}],
    ['specialized.install', 'embeddinggemma-2', {}],
    ['models.setRoles', {
      main: { provider: 'cloud', model: 'google/gemini-flash' },
      tts: { provider: 'cloud', model: 'google/gemini-flash-tts', voice: 'Kore' },
      embed: { provider: 'device', model: 'embeddinggemma-2', ...(withExistingDevice ? { context: 256 } : {}) },
    }],
    ['specialized.install', 'tinyaudio-mf', {}],
    ['specialized.config', 'index-translate-2b', { id: 'cloud', model: 'remote/translator', protocol: 'openai' }],
    ['specialized.config', 'stable-audio-open-small', { id: 'local', model: 'audio-endpoint', protocol: 'soundbox' }],
  ]);
}

async function checkSingleServer(browser) {
  const page = await openSettings(browser, 411, true);
  try {
    await page.locator('#tabs [data-id="models"]').click();
    await page.locator('#specialized-tabs [data-specialized-kind="sound"]').click();
    await page.locator('#specialized-server-mode').click();
    const catalogue = page.locator('#specialized-catalog');
    const sound = catalogue.locator('article').filter({ has: page.getByRole('heading', { name: 'Stable Audio Open Small' }) });
    await sound.getByRole('button', { name: 'Подключить', exact: true }).click();
    const sheet = page.locator('.sheet');
    await sheet.getByText('OpenRouter — личные облачные модели', { exact: true }).waitFor();
    const protocol = sheet.locator('select');
    assert.equal(await protocol.count(), 1);
    assert.equal(await protocol.inputValue(), 'axiko');
    await protocol.selectOption('soundbox');
    await sheet.locator('input.mono').first().fill('single/sound');
    await sheet.getByRole('button', { name: 'Сохранить' }).click();
    await sheet.waitFor({ state: 'hidden' });
    assert.deepEqual(await page.evaluate(() => window.modelSettingsCalls), [
      ['specialized.config', 'stable-audio-open-small', { id: 'cloud', model: 'single/sound', protocol: 'soundbox' }],
    ]);
  } finally {
    await page.close();
  }
}

async function main() {
  const browser = await chromium.launch({ executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE || undefined });
  try {
    for (const width of [320, 360, 411, 1280]) {
      const page = await openSettings(browser, width);
      const fields = [];
      for (const [tab, selector, count] of sections) {
        fields.push(...await measureFields(page, tab, selector, count));
      }

      for (const field of fields) {
        const details = JSON.stringify({ viewport: width, ...field });
        assert.ok(field.textWidth >= 100, 'Selected label has too little room: ' + details);
        if (width < 500) {
          assert.ok(field.fieldTop >= field.labelBottom, 'Control must sit below its label: ' + details);
          assert.ok(Math.abs(field.width - field.rowWidth) <= 2 && Math.abs(field.left) <= 2, 'Control must use the full row: ' + details);
        } else {
          assert.ok(field.fieldLeft >= field.labelRight, 'Desktop label and control should sit side by side: ' + details);
          assert.ok(field.width >= field.rowWidth * 0.42, 'Desktop control has too little room: ' + details);
        }
      }
      if (width >= 500) {
        const left = fields[0].left;
        assert.ok(fields.every(field => Math.abs(field.left - left) <= 2), 'Desktop controls should align in a common column');
      }
      await page.locator('#tabs [data-id="voice"]').click();
      const voice = page.locator('#voice select');
      if (width >= 500) {
        const fits = await voice.locator('selectedcontent .select-label').evaluate(label => label.scrollWidth <= label.clientWidth + 1);
        assert.ok(fits, 'The standard long voice setting should fit in the closed desktop field');
      }
      await checkPopup(page, width, voice);
      await checkCompactPicker(page, width);
      await checkProviderVoiceSheet(page, width);
      if (width === 320 || width === 1280) {
        await page.locator('.sheet-back').click({ position: { x: 2, y: 2 } });
        await page.locator('.sheet').waitFor({ state: 'hidden' });
        await checkSpecializedModels(page, width < 1000);
      }
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true);
      console.log(JSON.stringify({ viewport: width, settingsFields: fields.length, minimumControlWidth: Math.round(Math.min(...fields.map(field => field.width))) }));
      await page.close();
    }
    await checkSingleServer(browser);
  } finally {
    await browser.close();
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });

// Routines: things the app does by itself — on a schedule, or when something happens on the
// phone. The owner describes one in plain words; it is kept as
//
//   { id, title, when, mode, do, script, agent, enabled, last: { at, ok, text, agent } }
//
//   mode: 'agent'  — the agent gets `do` and works it out (the default);
//         'script' — `script` runs in the engine, no model at all;
//         'hybrid' — `script` runs and calls the agent with think(question) only when it needs to.
//   script: the body of a function of (event, routine, axiko, say, think):
//         event   what set it off: { kind: 'schedule' | 'notification' | 'event' | 'manual', name, data, at }
//                 (data: the notification { app, package, title, text } or the event's own fields)
//         say(text)        a notification to the owner under the routine's title
//         think(question)  hybrid only: the routine's agent gets `do`, the event and the question; returns its answer
//         return a text to send it to the owner as a notification; nothing — stay silent.
//
//   when: { kind: 'daily', at: '08:00', days: [1, 2, 3, 4, 5] }   days: 1 = Monday … 7 = Sunday; none = every day
//         { kind: 'every', minutes: 60 }
//         { kind: 'notification', app: 'bank', contains: 'списание' }   a notification whose app or text has these words
//         { kind: 'event', name: 'power' | 'headset' | 'network' | 'screen', state: 'on' }
//         { kind: 'event', name: 'bluetooth', state: 'connected' | 'disconnected', device: 'часть имени' }
//         { kind: 'event', name: 'battery', state: 'low' }  or  { kind: 'event', name: 'battery', level: 20 }   the level fell to 20 or below
//         { kind: 'event', name: 'place', place: 'home', state: 'enter' | 'leave' }   a place of axiko.places
//         { kind: 'event', name: 'calendar', contains: 'слова из названия' }   an event of the phone's calendar begins
//         { kind: 'event', name: 'nfc', tag: 'desk' }   a tag with that name (axiko://tag/desk) was brought to the phone
//         { kind: 'event', name: 'sms', from: 'часть номера', contains: 'слова из текста' }   an SMS came
//         { kind: 'event', name: 'call', state: 'ringing' | 'offhook' | 'idle', number: 'часть номера' }   a call rings, is answered, ends
//   do:   what to do, as one would ask the agent in the chat
//
// When an agent routine fires, the agent gets `do` together with what set it off (the notification,
// the time), works in a conversation of its own, and its answer goes to the owner as a notification.
// write(id) asks the routine's agent to write `script` from `do`; it saves it with routine_set.
var axiko = require('lib/axiko');
var ai = require('lib/ai');

var PATH = 'data/routines.json';
var QUIET_MS = 30000;
var lastFired = {};
var listening = {};
var EVENTS = ['power', 'headset', 'network', 'screen', 'bluetooth', 'battery', 'place', 'calendar', 'nfc', 'sms', 'call'];
var CALLS = { ringing: 'входящий звонок', offhook: 'разговор', idle: 'звонок завершён' };
var MODES = ['agent', 'script', 'hybrid'];
var batteryLevel;
var batteryLow = false;
// Code being written by an agent right now, and what the last writing came to: { id: { at, ok, text } }.
var writing = {};
var wrote = {};

// Multiple events can finish together. Keep the read and the matching update under one
// lock, and release it before running a script, waiting for a model or notifying the UI.
var listLock = new java.util.concurrent.locks.ReentrantLock();
function withList(change) {
  var changed = false;
  listLock.lock();
  try {
    var list = axiko.files.readJson(PATH, []);
    if (change && change(list) !== false) {
      axiko.files.writeJson(PATH, list);
      changed = true;
    }
    return list;
  } finally {
    listLock.unlock();
    if (changed) emit('routines', null);
  }
}
function load() { return withList(null); }

/** The routines, with `writing` and `wrote` for code an agent is writing or has written. */
exports.list = function () {
  return load().map(function (routine) {
    if (writing[routine.id]) routine.writing = true;
    if (wrote[routine.id]) routine.wrote = wrote[routine.id];
    return routine;
  });
};

function placeTitle(id) {
  try {
    var found = axiko.places.list().filter(function (place) { return place.id === id; })[0];
    return found && found.title ? found.title : id;
  } catch (error) { return id; }
}

function describeEvent(when) {
  if (when.name === 'bluetooth') {
    return 'Bluetooth' + (when.device ? ' «' + when.device + '»' : '') + (when.state === 'connected' ? ': подключено' : when.state === 'disconnected' ? ': отключено' : '');
  }
  if (when.name === 'battery') return when.state === 'low' ? 'батарея разряжена' : 'заряд упал до ' + when.level + '% и ниже';
  if (when.name === 'place') return 'место «' + placeTitle(when.place) + '»' + (when.state === 'enter' ? ': приход' : when.state === 'leave' ? ': уход' : '');
  if (when.name === 'calendar') return 'начало события календаря' + (when.contains ? ' со словами «' + when.contains + '»' : '');
  if (when.name === 'nfc') return 'метка NFC' + (when.tag ? ' «' + when.tag + '»' : '');
  if (when.name === 'sms') return 'SMS' + (when.from ? ' от «' + when.from + '»' : '') + (when.contains ? ' со словами «' + when.contains + '»' : '');
  if (when.name === 'call') return (CALLS[when.state] || 'звонок') + (when.number ? ' с номером «' + when.number + '»' : '');
  return 'событие ' + when.name + (when.state ? ': ' + when.state : '');
}

function describe(when) {
  if (!when) return '';
  if (when.kind === 'daily') return 'каждый день в ' + when.at + (when.days && when.days.length && when.days.length < 7 ? ' (дни: ' + when.days.join(', ') + ')' : '');
  if (when.kind === 'every') return 'каждые ' + when.minutes + ' мин';
  if (when.kind === 'notification') return 'уведомление' + (when.app ? ' от «' + when.app + '»' : '') + (when.contains ? ' со словами «' + when.contains + '»' : '');
  if (when.kind === 'event') return describeEvent(when);
  return JSON.stringify(when);
}
exports.describe = describe;

function intro(routine, cause) {
  return 'Это рутина «' + routine.title + '»: вы выполняете её сами, владелец сейчас не в чате и ответить на вопросы не может.\n' +
    'Что её запустило: ' + (cause || 'расписание') + '.\n\nЧто сделать: ' + routine.do + '\n\n';
}

/** The routine's code as a function of (event, routine, axiko, say, think); throws on a syntax error. */
function compile(script) {
  return new Function('event', 'routine', 'axiko', 'say', 'think', String(script || ''));
}

/** Runs the routine's script; returns { text, agent } — agent: whether think() was called. */
function runScript(routine, cause, event) {
  if (!String(routine.script || '').trim()) throw new Error('У рутины ещё нет кода');
  var used = false;
  function say(text) {
    axiko.notify({ title: routine.title, text: String(text), open: 'ui/routines/index.html' });
  }
  function think(question) {
    if (routine.mode !== 'hybrid') throw new Error('think() есть только у рутины «алгоритм + агент»');
    used = true;
    var task = intro(routine, cause) + 'Алгоритм рутины спрашивает: ' + String(question || '') + '\n\n' +
      'Ответ вернётся алгоритму, а не владельцу: ответьте ровно на вопрос, без вступлений.';
    return String(ai.run(routine.agent || 'axiko', task) || '').trim();
  }
  var copy = JSON.parse(JSON.stringify({ id: routine.id, title: routine.title, when: routine.when, do: routine.do }));
  var result = compile(routine.script)(event, copy, axiko, say, think);
  return { text: result === undefined || result === null ? '' : String(result).trim(), agent: used };
}

/**
 * Runs the routine now; cause says in words what set it off, event is the same as data
 * ({ kind, name, data }; by hand when absent). Returns the answer that went to the owner.
 */
function run(id, cause, event, current) {
  var routine = load().filter(function (item) { return item.id === id; })[0];
  if (current && !current(routine)) return '';
  if (!routine) throw new Error('Нет рутины ' + id);
  var mode = MODES.indexOf(routine.mode) >= 0 ? routine.mode : 'agent';
  var happened = event || { kind: 'manual' };
  happened.at = happened.at || Date.now();
  var outcome = { at: Date.now(), ok: true, text: '', agent: mode === 'agent' };
  try {
    if (mode === 'agent') {
      var task = intro(routine, cause) +
        'Ваш ответ уйдёт владельцу уведомлением: напишите его коротко и по делу. Если сообщать нечего — ответьте одним словом «ничего».';
      outcome.text = String(ai.run(routine.agent || 'axiko', task) || '').trim();
    } else {
      var made = runScript(routine, cause, happened);
      outcome.text = made.text;
      outcome.agent = made.agent;
    }
  } catch (error) {
    outcome.ok = false;
    outcome.text = String(error && error.message ? error.message : error).replace(/^app\.axiko\.agent\.LlmError:\s*/, '');
  }
  var obsolete = false;
  withList(function (list) {
    var saved = list.filter(function (item) { return item.id === id; })[0];
    obsolete = current && !current(saved);
    if (obsolete || !saved || (saved.last && saved.last.at > outcome.at)) return false;
    saved.last = { at: outcome.at, ok: outcome.ok, text: outcome.text.slice(0, 600), agent: outcome.agent };
  });
  if (obsolete) return '';
  if (!outcome.ok) axiko.notify({ title: 'Рутина «' + routine.title + '» не выполнена', text: outcome.text, open: 'ui/routines/index.html' });
  else if (outcome.text && !/^ничего[.!]?$/i.test(outcome.text)) axiko.notify({ title: routine.title, text: outcome.text, open: 'ui/routines/index.html' });
  return outcome.text;
}
exports.run = run;

function fire(routine, cause, event) {
  var now = Date.now();
  if (now - (lastFired[routine.id] || 0) < QUIET_MS) return;
  lastFired[routine.id] = now;
  function current(item) {
    return !!item && item.enabled && item.agent === routine.agent && item.mode === routine.mode &&
      item.do === routine.do && item.script === routine.script && JSON.stringify(item.when) === JSON.stringify(routine.when);
  }
  host.spawnRoutine(new java.lang.Runnable({ run: function () {
    try { run(routine.id, cause, event, current); } catch (error) { console.error('routine ' + routine.id + ': ' + error); }
  } }), new java.util.concurrent.Callable({ call: function () {
    return current(load().filter(function (item) { return item.id === routine.id; })[0]);
  } }));
}

function has(text, words) {
  return !words || String(text || '').toLowerCase().indexOf(String(words).toLowerCase()) >= 0;
}

/** Whether the event is the one the routine waits for; `news` says what a battery event newly brought. */
function wanted(name, when, data, news) {
  if (name === 'bluetooth') {
    if (when.state && (data.connected ? 'connected' : 'disconnected') !== when.state) return false;
    return has((data.name || '') + ' ' + (data.address || ''), when.device);
  }
  if (name === 'battery') {
    if (when.state === 'low') return news.low;
    return Number(when.level) > 0 && news.crossed;
  }
  if (name === 'place') {
    return data.id === when.place && (!when.state || (data.inside ? 'enter' : 'leave') === when.state);
  }
  if (name === 'calendar') return has(data.title, when.contains);
  if (name === 'nfc') return !when.tag || String(data.tag || '').toLowerCase() === String(when.tag).toLowerCase();
  if (name === 'sms') return has(data.from, when.from) && has(data.text, when.contains);
  if (name === 'call') return (!when.state || data.state === when.state) && has(data.number, when.number);
  // One word for every other event's state: the screen names its own, the rest are on or off.
  var flag = data.charging !== undefined ? data.charging : data.plugged !== undefined ? data.plugged : data.online;
  var state = data.state !== undefined ? data.state : flag === undefined ? '' : flag ? 'on' : 'off';
  return !when.state || String(state) === String(when.state);
}

function today() {
  var day = new Date().getDay();
  return day === 0 ? 7 : day;
}

/** Arms what the routines need: timers for the scheduled ones, listeners for the rest. */
function arm() {
  var list = load();
  // Not called `wanted`: the event listeners below are closures of this function and need wanted().
  var timed = {};
  list.forEach(function (routine) {
    var when = routine.when || {};
    var key = 'routine:' + routine.id;
    if (!routine.enabled || (when.kind !== 'daily' && when.kind !== 'every')) return;
    timed[key] = true;
    job(key, when.kind === 'daily' ? { at: when.at } : { every: Math.max(5, Number(when.minutes) || 60) }, function () {
      var now = load().filter(function (item) { return item.id === routine.id; })[0];
      if (!now || !now.enabled) return;
      if (now.when.kind === 'daily' && now.when.days && now.when.days.length && now.when.days.indexOf(today()) < 0) return;
      fire(now, 'расписание, ' + describe(now.when), { kind: 'schedule' });
    });
  });
  Object.keys(native('job.list')).forEach(function (key) {
    if (key.indexOf('routine:') === 0 && !timed[key]) unjob(key);
  });

  if (!listening.notification) {
    listening.notification = true;
    on('notification', function (notice) {
      // The app's own notifications set nothing off: a routine must not answer itself.
      if (String(notice.package || '').indexOf(String(context.getPackageName())) === 0) return;
      load().forEach(function (routine) {
        var when = routine.when || {};
        if (!routine.enabled || when.kind !== 'notification') return;
        var from = (notice.app || '') + ' ' + (notice.package || '');
        var said = (notice.title || '') + ' ' + (notice.text || '');
        if (has(from, when.app) && has(said, when.contains)) {
          fire(routine, 'уведомление от «' + (notice.app || notice.package || '') + '»: ' + said.trim().slice(0, 800), { kind: 'notification', data: notice });
        }
      });
    }, 'routines');
  }
  EVENTS.forEach(function (name) {
    if (listening[name]) return;
    listening[name] = true;
    on(name, function (data) {
      // A battery event repeats the level and the flag: a routine wants the moment they are reached.
      var news = {};
      if (name === 'battery') {
        news.low = Boolean(data.low) && !batteryLow;
        news.before = batteryLevel === undefined ? (data.charging ? data.level : data.level + 1) : batteryLevel;
        batteryLow = Boolean(data.low);
        batteryLevel = data.level;
      }
      load().forEach(function (routine) {
        var when = routine.when || {};
        if (!routine.enabled || when.kind !== 'event' || when.name !== name) return;
        if (name === 'battery') news.crossed = news.before > Number(when.level) && data.level <= Number(when.level);
        if (!wanted(name, when, data, news)) return;
        fire(routine, 'событие ' + name + ': ' + JSON.stringify(data), { kind: 'event', name: name, data: data });
      });
    }, 'routines');
  });
}

exports.start = arm;

/** Adds a routine or changes one (by id). Returns it. */
exports.set = function (routine) {
  if (!routine || !routine.title || !routine.do || !routine.when || !routine.when.kind) throw new Error('У рутины должны быть title, when и do');
  var when = routine.when;
  if (when.kind === 'daily' && !/^\d{1,2}:\d{2}$/.test(String(when.at || ''))) throw new Error('Время — в виде 08:30');
  if (when.kind === 'every' && !(Number(when.minutes) >= 5)) throw new Error('Не чаще, чем раз в 5 минут');
  if (when.kind === 'daily' && when.days && !(Array.isArray(when.days) && when.days.every(function (day) { return day >= 1 && day <= 7; }))) {
    throw new Error('days — числа от 1 (понедельник) до 7');
  }
  if (['daily', 'every', 'notification', 'event'].indexOf(when.kind) < 0) throw new Error('when.kind: daily, every, notification или event');
  if (when.kind === 'event' && EVENTS.indexOf(when.name) < 0) throw new Error('when.name: ' + EVENTS.join(', '));
  if (when.kind === 'event' && when.name === 'battery' && when.state !== 'low' && !(Number(when.level) >= 1 && Number(when.level) <= 99)) {
    throw new Error('Для батареи: state "low" или level от 1 до 99');
  }
  if (when.kind === 'event' && when.name === 'place' && !when.place) throw new Error('Для места нужен place — id места');
  if (routine.mode !== undefined && MODES.indexOf(routine.mode) < 0) throw new Error('mode: agent, script или hybrid');
  if (routine.script) {
    try { compile(routine.script); } catch (error) { throw new Error('Ошибка в коде: ' + (error && error.message ? error.message : error)); }
  }
  var saved = null;
  withList(function (list) {
    if (routine.id) list.forEach(function (item) { if (item.id === routine.id) saved = item; });
    if (!saved) {
      saved = { id: routine.id || 'r' + Date.now().toString(36), enabled: true };
      list.push(saved);
    }
    saved.title = routine.title;
    saved.when = when;
    saved.do = routine.do;
    saved.agent = routine.agent || saved.agent || 'axiko';
    saved.mode = routine.mode || saved.mode || 'agent';
    if (routine.script !== undefined) saved.script = String(routine.script || '');
    if (routine.enabled !== undefined) saved.enabled = Boolean(routine.enabled);
  });
  arm();
  return saved;
};

function writeTask(routine) {
  var hybrid = routine.mode === 'hybrid';
  return 'Напишите код для рутины «' + routine.title + '» (id ' + routine.id + '). Срабатывает: ' + describe(routine.when) + '.\n' +
    'Режим: ' + (hybrid ? 'алгоритм + агент' : 'алгоритм, без модели') + '.\nЧто она должна делать: ' + routine.do + '\n\n' +
    'Код — тело функции (event, routine, axiko, say, think); он выполняется в движке так же, как js_eval: есть require(...), native(...), ' +
    'Packages и всё из справки agent/api.md. event: { kind: "schedule" | "notification" | "event" | "manual", name, data, at }; ' +
    'у уведомления data = { app, package, title, text }, у события — его поля из справки. ' +
    'say(text) — уведомление владельцу; return "текст" — тоже уведомление; ничего не вернуть — промолчать.\n' +
    (hybrid
      ? 'think(вопрос) спрашивает агента рутины и возвращает его ответ строкой. Зовите его только там, где без понимания не обойтись ' +
        '(разобрать свободный текст, решить неочевидное); всё, что решается правилом, делайте кодом.\n'
      : 'Модели здесь нет: всё решается кодом.\n') +
    (routine.script ? 'Сейчас код такой:\n' + routine.script + '\n' : '') +
    '\nПроверьте код через js_eval на выдуманном event, но то, что нельзя отменить (отправить, удалить, позвонить), на проверке не выполняйте. ' +
    'Сохраните код инструментом routine_set: { id: "' + routine.id + '", script: "…" }. Ответьте одной фразой: что код делает.';
}

/**
 * Asks the main agent to write the routine's code from its `do`, in the background. Returns false
 * when it is already being written; list() shows `writing`, then `wrote` with the agent's answer.
 */
exports.write = function (id) {
  var routine = load().filter(function (item) { return item.id === id; })[0];
  if (!routine) throw new Error('Нет рутины ' + id);
  if (writing[id]) return false;
  writing[id] = true;
  delete wrote[id];
  emit('routines', null);
  spawn(function () {
    var result = { at: Date.now(), ok: true, text: '' };
    try {
      result.text = String(ai.run('axiko', writeTask(routine)) || '').trim();
      var now = load().filter(function (item) { return item.id === id; })[0];
      if (!now || !String(now.script || '').trim()) {
        result.ok = false;
        result.text = result.text || 'Код не сохранён';
      }
    } catch (error) {
      result.ok = false;
      result.text = String(error && error.message ? error.message : error);
    }
    delete writing[id];
    wrote[id] = result;
    emit('routines', null);
  });
  return true;
};

exports.enable = function (id, on) {
  withList(function (list) {
    list.forEach(function (item) { if (item.id === id) item.enabled = Boolean(on); });
  });
  arm();
};

exports.remove = function (id) {
  withList(function (list) {
    for (var i = list.length - 1; i >= 0; i--) {
      if (list[i].id === id) list.splice(i, 1);
    }
  });
  arm();
};

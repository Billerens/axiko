// Creates, changes or removes a routine (lib/routines.js): something an agent does by itself.
var routines = require('lib/routines');

exports.name = 'routine_set';
exports.description = 'Завести, изменить или убрать рутину — то, что агент делает сам: по расписанию или когда что-то происходит на телефоне. ' +
  'Владелец говорит словами («каждое утро в 8 — сводка дня», «когда приходит уведомление от банка — запиши трату»), вы переводите это в when и do. ' +
  'В do пишите задание так, как дали бы его агенту в чате, со всем нужным: что сделать, откуда взять, что считать результатом. ' +
  'mode: "agent" — при срабатывании агент получает do и решает сам (для того, что требует понимания); ' +
  '"script" — выполняется script, без модели (для заранее известного: записать, переключить, отправить, посчитать); ' +
  '"hybrid" — script, который зовёт агента через think(вопрос) только там, где без понимания не обойтись. ' +
  'Что решается правилом, делайте script или hybrid: это мгновенно и бесплатно. ' +
  'script — тело функции (event, routine, axiko, say, think): event = { kind: "schedule"|"notification"|"event"|"manual", name, data, at }, ' +
  'у уведомления data = { app, package, title, text }; say(text) — уведомление владельцу; return "текст" — тоже уведомление, ничего не вернуть — промолчать. ' +
  'Проверьте код через js_eval перед сохранением, не выполняя необратимого. ' +
  'Без id заводится новая; с id меняется существующая (routine_list покажет их).';
exports.parameters = {
  type: 'object',
  properties: {
    id: { type: 'string', description: 'Какую рутину изменить; не указывайте для новой' },
    title: { type: 'string', description: 'Короткое название' },
    when: {
      type: 'object',
      description: 'Когда: {kind:"daily", at:"08:00", days:[1..7]} — в это время (days: 1 — понедельник, без days — каждый день); ' +
        '{kind:"every", minutes:60}; {kind:"notification", app:"слова из названия приложения", contains:"слова из текста"}; ' +
        '{kind:"event", name:"power|headset|network|screen", state:"on|off|unlocked"}; ' +
        '{kind:"event", name:"bluetooth", state:"connected|disconnected", device:"часть имени устройства"}; ' +
        '{kind:"event", name:"battery", state:"low"} или {kind:"event", name:"battery", level:20} — заряд упал до 20% и ниже; ' +
        '{kind:"event", name:"place", place:"id места", state:"enter|leave"} — приход или уход (места: axiko.places); ' +
        '{kind:"event", name:"calendar", contains:"слова из названия"} — началось событие календаря; ' +
        '{kind:"event", name:"nfc", tag:"имя метки"} — поднесена метка NFC; ' +
        '{kind:"event", name:"sms", from:"часть номера", contains:"слова из текста"} — пришло SMS; ' +
        '{kind:"event", name:"call", state:"ringing|offhook|idle", number:"часть номера"} — звонок: звонит, ответили, завершён',
      properties: {
        kind: { type: 'string', enum: ['daily', 'every', 'notification', 'event'] },
        at: { type: 'string' }, days: { type: 'array', items: { type: 'integer' } }, minutes: { type: 'integer' },
        app: { type: 'string' }, contains: { type: 'string' }, name: { type: 'string' }, state: { type: 'string' },
        device: { type: 'string' }, level: { type: 'integer' }, place: { type: 'string' }, tag: { type: 'string' },
        from: { type: 'string' }, number: { type: 'string' }
      },
      required: ['kind']
    },
    do: { type: 'string', description: 'Что сделать, когда сработает: задание агенту или, для script и hybrid, описание того, что делает код' },
    mode: { type: 'string', enum: ['agent', 'script', 'hybrid'], description: 'Кто выполняет: агент, код или код с агентом; по умолчанию agent' },
    script: { type: 'string', description: 'Код для mode script и hybrid' },
    agent: { type: 'string', description: 'Кто выполняет; по умолчанию основной агент' },
    enabled: { type: 'boolean', description: 'false — выключить, не удаляя' },
    remove: { type: 'boolean', description: 'true — удалить рутину с этим id' }
  }
};

exports.run = function (args) {
  if (args.remove) {
    if (!args.id) throw new Error('Чтобы удалить, нужен id');
    routines.remove(args.id);
    return 'Рутина удалена.';
  }
  if (args.id && !args.title && !args.when && !args.do && !args.mode && args.script === undefined && args.enabled !== undefined) {
    routines.enable(args.id, args.enabled);
    return args.enabled ? 'Рутина включена.' : 'Рутина выключена.';
  }
  if (args.id) {
    var was = routines.list().filter(function (item) { return item.id === args.id; })[0];
    if (!was) throw new Error('Нет рутины ' + args.id);
    args.title = args.title || was.title;
    args.when = args.when || was.when;
    args.do = args.do || was.do;
  }
  var saved = routines.set(args);
  return 'Рутина «' + saved.title + '» (' + saved.id + '): ' + routines.describe(saved.when) + '. ' + (saved.enabled ? 'Включена.' : 'Выключена.');
};

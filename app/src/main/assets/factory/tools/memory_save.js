// Lets an agent put a fact into the long-term memory (lib/memory.js), or correct one already there.
exports.name = 'memory_save';
exports.description = 'Запомнить надолго факт о владельце, его делах или договорённостях. Пишите полной фразой, понятной без контекста разговора. ' +
  'Если факт уточняет или опровергает запомненный раньше («переехал», «больше не»), передайте replaces — номер прежней записи, ' +
  'и она заменится, а не останется рядом. Если похожая запись уже есть, новая не сохраняется: вам покажут похожие — ' +
  'замените одну из них через replaces или повторите с separate: true, если это действительно другой факт. ' +
  'У временного (отпуск, поездка, «до конца месяца») укажите until — после этой даты запись не находится.';
exports.parameters = {
  type: 'object',
  properties: {
    text: { type: 'string', description: 'Что запомнить' },
    tags: { type: 'string', description: 'Слова для поиска через запятую' },
    replaces: { type: 'integer', description: 'Номер записи, которую эта заменяет' },
    until: { type: 'string', description: 'До какой даты запись верна: ГГГГ-ММ-ДД' },
    separate: { type: 'boolean', description: 'true — сохранить, даже если есть похожие' }
  },
  required: ['text']
};

exports.run = function (args) {
  var memory = require('lib/memory');
  if (args.replaces) {
    var was = memory.get(args.replaces);
    if (!was) throw new Error('Нет записи ' + args.replaces);
    memory.save(args.text, args.tags || was.tags || '', '', { replaces: args.replaces, until: args.until });
    return 'Запись ' + args.replaces + ' заменена. Было: ' + was.text;
  }
  if (!args.separate) {
    var near = memory.similar(args.text, 3);
    var same = near.filter(memory.duplicate)[0];
    if (same) return 'Уже запомнено, запись ' + same.id + ': ' + same.text;
    if (near.length) {
      return 'Не сохранено: есть похожие записи.\n' + near.map(function (item) { return '[' + item.id + '] ' + item.text; }).join('\n') +
        '\nЕсли новое их уточняет — повторите с replaces; если это другой факт — с separate: true.';
    }
  }
  return 'Запомнено, номер ' + memory.save(args.text, args.tags || '', '', { until: args.until });
};

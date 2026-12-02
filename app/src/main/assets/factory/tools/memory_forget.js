// Lets an agent remove notes from the long-term memory (lib/memory.js).
exports.name = 'memory_forget';
exports.description = 'Стереть из долгой памяти записи по номерам (их показывает memory_search): неверное, устаревшее, повторы, ' +
  'то, что владелец попросил забыть. Чтобы исправить запись, лучше memory_save с replaces.';
exports.parameters = {
  type: 'object',
  properties: {
    ids: { type: 'array', items: { type: 'integer' }, description: 'Номера записей' },
    expired: { type: 'boolean', description: 'true — стереть все записи с истёкшим сроком' }
  }
};

exports.run = function (args) {
  var memory = require('lib/memory');
  var gone = [];
  (args.ids || []).forEach(function (id) {
    var note = memory.get(id);
    if (!note) return;
    memory.remove(id);
    gone.push('[' + id + '] ' + note.text);
  });
  var expired = args.expired ? memory.removeExpired() : 0;
  if (!gone.length && !expired) return 'Стирать нечего.';
  return (gone.length ? 'Стёрто:\n' + gone.join('\n') : '') + (expired ? (gone.length ? '\n' : '') + 'Истёкших записей стёрто: ' + expired : '');
};

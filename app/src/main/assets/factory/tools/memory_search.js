// Lets an agent look into the long-term memory (lib/memory.js).
exports.name = 'memory_search';
exports.description = 'Найти в долгой памяти то, что запоминалось раньше: о владельце, его делах, прошлых договорённостях. Ищите, прежде чем переспрашивать. ' +
  'Без query — все записи по порядку, новые первыми (offset — для следующей порции), вместе с истёкшими.';
exports.parameters = {
  type: 'object',
  properties: {
    query: { type: 'string', description: 'О чём вспомнить; пусто — все записи' },
    limit: { type: 'integer', description: 'Сколько записей, по умолчанию 8 (без query — 50)' },
    offset: { type: 'integer', description: 'Без query: сколько записей пропустить' }
  }
};

exports.run = function (args) {
  var memory = require('lib/memory');
  var listing = !String(args.query || '').trim();
  var found = listing ? memory.recent(Math.min(200, args.limit || 50), args.offset || 0) : memory.search(args.query, args.limit || 8);
  if (!found.length) return listing ? 'Записей больше нет.' : 'В памяти об этом ничего нет.';
  var at = Date.now();
  return found.map(function (row) {
    var day = new Date(row.time).toISOString().slice(0, 10);
    var until = row.until ? (row.until <= at ? ' истекла ' : ' до ') + new Date(Number(row.until)).toISOString().slice(0, 10) : '';
    return '[' + row.id + '] ' + day + until + (row.tags ? ' (' + row.tags + ')' : '') + ': ' + row.text;
  }).join('\n');
};

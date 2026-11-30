// Long-term memory shared by all agents: var memory = require('lib/memory');
// agent/memory.md holds the few things every conversation needs; everything else goes here
// and is found by search when it matters. Search is by words; when the owner assigns a model
// to the role "embed" in Settings, it is also by meaning.
var axiko = require('lib/axiko');

var db = axiko.db('memory');
db.exec('create virtual table if not exists notes using fts4(text, tags, agent, time, tokenize=unicode61)');
db.exec('create table if not exists vectors_by_model (model text, id integer, vector text, primary key (model, id))');

function embeddingProfile() {
  try {
    return native('models.embed.profile');
  } catch (error) {
    return null;
  }
}

function embed(texts, purpose, profile) {
  try {
    return native('models.embed', texts, purpose, profile.key);
  } catch (error) {
    return null;   // no model for meaning: words alone
  }
}

function indexNotes(notes, profile) {
  if (!notes.length) return;
  var vectors = embed(notes.map(function (note) { return String(note.text).slice(0, 8000); }), 'document', profile);
  if (!vectors) return;
  notes.forEach(function (note, i) {
    if (vectors[i]) db.exec('insert or replace into vectors_by_model (model, id, vector) select ?, ?, ? ' +
      'where exists (select 1 from notes where rowid = ? and text = ?)',
      [profile.key, note.id, JSON.stringify(vectors[i]), note.id, note.text]);
  });
}

/** Remembers a fact; tags are free words that help to find it ("здоровье, врач"). Returns its id. */
exports.save = function (text, tags, agent) {
  text = String(text);
  db.exec('insert into notes (text, tags, agent, time) values (?, ?, ?, ?)', [text, tags || '', agent || '', Date.now()]);
  var id = db.lastId();
  var profile = embeddingProfile();
  if (profile && profile.key) indexNotes([{id: id, text: text}], profile);
  return id;
};

function words(query) {
  return String(query).toLowerCase().split(/[^a-zа-яё0-9]+/).filter(function (word) { return word.length > 1; });
}

function byWords(query, limit) {
  // Russian endings vary: match by the beginning of each word.
  var match = words(query).map(function (word) { return (word.length > 5 ? word.slice(0, word.length - 2) : word) + '*'; }).join(' OR ');
  if (!match) return [];
  return db.query('select rowid as id, text, tags, agent, time from notes where notes match ? order by time desc limit ' + Number(limit), [match]);
}

function cosine(a, b) {
  var dot = 0, na = 0, nb = 0;
  for (var i = 0; i < a.length; i++) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
  return dot / (Math.sqrt(na) * Math.sqrt(nb) || 1);
}

function byMeaning(query, limit) {
  var profile = embeddingProfile();
  if (!profile || !profile.key || !String(query).trim()) return [];
  var stored = db.query('select id, vector from vectors_by_model where model = ?', [profile.key]);
  if (!profile.local && !stored.length) return [];
  var vectors = embed([String(query).slice(0, 8000)], 'query', profile);
  if (!vectors || !vectors[0]) return [];
  // Unlabelled vectors from older releases may belong to a different embedding space.
  // Reindex historical notes in small batches only when using an on-device model.
  if (profile.local) {
    var missing = db.query('select rowid as id, text from notes ' +
      'where length(trim(text)) > 0 and not exists (select 1 from vectors_by_model as v where v.model = ? and v.id = notes.rowid) ' +
      'order by time desc limit 8', [profile.key]);
    if (missing.length) {
      indexNotes(missing, profile);
      stored = db.query('select id, vector from vectors_by_model where model = ?', [profile.key]);
    }
  }
  var scored = stored.map(function (row) {
    var vector = JSON.parse(row.vector);
    return { id: row.id, score: vector.length === vectors[0].length ? cosine(vectors[0], vector) : 0 };
  })
    .sort(function (a, b) { return b.score - a.score; }).slice(0, limit)
    .filter(function (item) { return item.score > 0.3; });
  if (!scored.length) return [];
  var rows = db.query('select rowid as id, text, tags, agent, time from notes where rowid in (' +
    scored.map(function (item) { return Number(item.id); }).join(',') + ')');
  return scored.map(function (item) { return rows.filter(function (row) { return row.id === item.id; })[0]; })
    .filter(function (row) { return row; });
}

/** What was remembered about this: [{ id, text, tags, agent, time }], the most relevant first. */
exports.search = function (query, limit) {
  limit = limit || 8;
  var found = byMeaning(query, limit);
  var seen = {};
  found.forEach(function (row) { seen[row.id] = true; });
  byWords(query, limit).forEach(function (row) { if (!seen[row.id]) found.push(row); });
  return found.slice(0, limit);
};

exports.recent = function (limit) {
  return db.query('select rowid as id, text, tags, agent, time from notes order by time desc limit ' + Number(limit || 20));
};

exports.remove = function (id) {
  db.exec('delete from notes where rowid = ?', [id]);
  db.exec('delete from vectors_by_model where id = ?', [id]);
  if (db.query("select name from sqlite_master where type = 'table' and name = 'vectors'").length) {
    db.exec('delete from vectors where id = ?', [id]);
  }
};

/* Helpers of the studio that do not depend on its layout: line differences, hints from the
   library's description, code the phone runs to list and search the workspace, a module template. */
(function () {
  'use strict';

  // ---- differences between two texts, line by line ------------------------------------------------

  /** Lines of a and b as a list of [' ' | '-' | '+', text]: the shortest edit by longest common subsequence. */
  function diff(a, b) {
    // Line ends do not count: the editor keeps \n, a file on the phone may have \r\n.
    var A = String(a).split(/\r?\n/), B = String(b).split(/\r?\n/);
    var start = 0;
    while (start < A.length && start < B.length && A[start] === B[start]) start++;
    var endA = A.length, endB = B.length;
    while (endA > start && endB > start && A[endA - 1] === B[endB - 1]) { endA--; endB--; }
    var out = [];
    for (var i = 0; i < start; i++) out.push([' ', A[i]]);
    var x = A.slice(start, endA), y = B.slice(start, endB), n = x.length, m = y.length;
    if (n * m > 4000000) {
      x.forEach(function (line) { out.push(['-', line]); });
      y.forEach(function (line) { out.push(['+', line]); });
    } else {
      var width = m + 1, table = new Uint32Array((n + 1) * width);
      for (var r = n - 1; r >= 0; r--) {
        for (var c = m - 1; c >= 0; c--) {
          table[r * width + c] = x[r] === y[c] ? table[(r + 1) * width + c + 1] + 1 : Math.max(table[(r + 1) * width + c], table[r * width + c + 1]);
        }
      }
      var p = 0, q = 0;
      while (p < n && q < m) {
        if (x[p] === y[q]) { out.push([' ', x[p]]); p++; q++; }
        else if (table[(p + 1) * width + q] >= table[p * width + q + 1]) { out.push(['-', x[p]]); p++; }
        else { out.push(['+', y[q]]); q++; }
      }
      for (; p < n; p++) out.push(['-', x[p]]);
      for (; q < m; q++) out.push(['+', y[q]]);
    }
    for (var k = endA; k < A.length; k++) out.push([' ', A[k]]);
    return out;
  }

  function said(text) {
    return window.ui ? window.ui.t.apply(null, arguments) : text;
  }
  function el(tag, className, text) {
    var node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  /** The difference as rows with both line numbers; long unchanged stretches fold to a note. */
  function diffView(before, after, context) {
    context = context === undefined ? 3 : context;
    var lines = diff(before, after);
    var box = el('div', 'st-diff');
    box.setAttribute('data-raw', '');
    var changed = lines.map(function (line) { return line[0] !== ' '; });
    var near = new Array(lines.length).fill(false);
    changed.forEach(function (on, index) {
      if (!on) return;
      for (var i = Math.max(0, index - context); i <= Math.min(lines.length - 1, index + context); i++) near[i] = true;
    });
    var old = 0, now = 0, skipped = 0, adds = 0, removes = 0;
    function flushSkipped() {
      if (!skipped) return;
      var note = el('div', 'st-diff-skip', said('{} строк без изменений', skipped));
      note.removeAttribute('data-raw');
      box.append(note);
      skipped = 0;
    }
    lines.forEach(function (line, index) {
      var sign = line[0];
      if (sign !== '+') old++;
      if (sign !== '-') now++;
      if (sign === '+') adds++;
      if (sign === '-') removes++;
      if (!near[index]) { skipped++; return; }
      flushSkipped();
      var row = el('div', 'st-diff-row' + (sign === '+' ? ' add' : sign === '-' ? ' del' : ''));
      row.append(el('span', 'st-diff-no', sign === '+' ? '' : String(old)), el('span', 'st-diff-no', sign === '-' ? '' : String(now)),
        el('span', 'st-diff-sign', sign === ' ' ? '' : sign), el('span', 'st-diff-text', line[1]));
      box.append(row);
    });
    flushSkipped();
    if (!adds && !removes) {
      box.replaceChildren(el('div', 'st-diff-skip', said('Тексты совпадают')));
    }
    box.dataset.adds = String(adds);
    box.dataset.removes = String(removes);
    return box;
  }

  // ---- hints from agent/api.md ------------------------------------------------------------------------

  var ROOTS = /\b((?:axiko|ui|ai|art|usage|GameArt)(?:\.[A-Za-z_$][\w$]*)+)(\([^)]*\))?/g;

  /** Completion for the names the library's description mentions: axiko.*, ui.*, native operations, lib files. */
  function hints(text) {
    var names = new Map(), natives = new Map(), libs = new Set();
    function plain(line) {
      return line.replace(/^\s*[-|]\s*/, '').replace(/`/g, '').replace(/\s*\|\s*$/, '').replace(/\s*\|\s*/g, ' — ').trim();
    }
    function add(map, name, args, line) {
      if (!map.has(name)) map.set(name, { label: name, detail: args || '', info: plain(line) });
      var parts = name.split('.');
      for (var i = 2; i < parts.length; i++) {
        var group = parts.slice(0, i).join('.');
        if (map === names && !names.has(group)) names.set(group, { label: group, detail: '', info: '', type: 'namespace' });
      }
    }
    String(text || '').split('\n').forEach(function (line) {
      var match;
      ROOTS.lastIndex = 0;
      while ((match = ROOTS.exec(line))) {
        add(names, match[1], match[2], line);
        // "axiko.files.read/write/exists(path)": the siblings after the slashes.
        var rest = line.slice(ROOTS.lastIndex - (match[2] || '').length), base = match[1].split('.').slice(0, -1).join('.');
        var sibling, siblings = /^\/([A-Za-z_$][\w$]*)/;
        while ((sibling = siblings.exec(rest))) {
          add(names, base + '.' + sibling[1], '', line);
          rest = rest.slice(sibling[0].length);
        }
      }
      var row = /^\|\s*([^|]+)\|/.exec(line);
      if (row) {
        var cell = row[1], op, ops = /`([a-z][\w]*(?:\.[\w]+)+)(\([^)`]*\))?`/g;
        while ((op = ops.exec(cell))) add(natives, op[1], op[2], line);
      }
      var lib, libsRe = /lib\/([a-z][\w-]*)/g;
      while ((lib = libsRe.exec(line))) libs.add('lib/' + lib[1].replace(/\.js$/, ''));
    });
    var named = Array.from(names.values()).map(function (item) {
      return { label: item.label, detail: item.detail, info: item.info || undefined, type: item.type || (item.detail ? 'function' : 'property') };
    });
    var nativeList = Array.from(natives.values()).map(function (item) {
      return { label: item.label, detail: item.detail, info: item.info || undefined, type: 'constant' };
    });
    var libList = Array.from(libs).sort().map(function (name) { return { label: name, type: 'text' }; });
    return function (context, extension) {
      if (!/^(js|mjs|cjs|html|htm)$/.test(extension || '')) return null;
      var inNative = context.matchBefore(/native\(\s*['"][\w.]*$/);
      if (inNative) {
        var quote = Math.max(inNative.text.lastIndexOf('\''), inNative.text.lastIndexOf('"'));
        return { from: inNative.from + quote + 1, options: nativeList, validFor: /^[\w.]*$/ };
      }
      var inRequire = context.matchBefore(/require\(\s*['"][\w/.-]*$/);
      if (inRequire) {
        var at = Math.max(inRequire.text.lastIndexOf('\''), inRequire.text.lastIndexOf('"'));
        return { from: inRequire.from + at + 1, options: libList, validFor: /^[\w/.-]*$/ };
      }
      var word = context.matchBefore(/[A-Za-z_$][\w$]*(?:\.[\w$]*)*$/);
      if (!word || (!context.explicit && (word.text.length < 2 || !/^(axiko|ui|ai|art|usage|GameArt)\b/.test(word.text) && word.text.indexOf('.') < 0))) return null;
      if (!/^(axiko|ui|ai|art|usage|GameArt)/.test(word.text) && !context.explicit) return null;
      return { from: word.from, options: named, validFor: /^[\w$.]*$/ };
    };
  }

  // ---- code the phone runs (Rhino; written here, sent as text) ----------------------------------------

  /* eslint-disable */
  function rhinoWalk(root, skip, limit) {
    var files = require('lib/axiko').files, out = [];
    function walk(dir, depth) {
      var names = files.list(dir);
      for (var i = 0; i < names.length && out.length < limit; i++) {
        var name = String(names[i]);
        if (name.charAt(name.length - 1) === '/') {
          if (depth < 12 && !(dir === '' && skip.indexOf(name) >= 0)) walk(dir + name, depth + 1);
        } else out.push(dir + name);
      }
    }
    walk(root, 0);
    return out;
  }
  function rhinoSearch(query, options, walk) {
    var text = /\.(js|mjs|cjs|json|html|htm|css|md|txt|svg|xml|kt|py|sh|webmanifest|yml|yaml)$/i;
    var found = [], touched = 0, limit = options.limit || 500;
    var pattern = options.regex ? new RegExp(query, options.caseSensitive ? '' : 'i') : null;
    var needle = options.caseSensitive ? query : query.toLowerCase();
    var paths = walk(options.root || '', ['data/', '.history/', 'node_modules/'], 20000);
    for (var f = 0; f < paths.length && found.length < limit; f++) {
      var path = paths[f];
      if (!text.test(path)) continue;
      var body;
      try {
        if (new java.io.File(String(host.path(path))).length() > 1048576) continue;
        body = String(host.readText(path));
      } catch (e) { continue; }
      var lines = body.split(/\r?\n/), any = false;
      for (var i = 0; i < lines.length && found.length < limit; i++) {
        var line = lines[i], column;
        if (pattern) { var match = pattern.exec(line); column = match ? match.index : -1; }
        else column = (options.caseSensitive ? line : line.toLowerCase()).indexOf(needle);
        if (column < 0) continue;
        any = true;
        found.push({ path: path, line: i + 1, column: column + 1, text: line.length > 600 ? line.slice(Math.max(0, column - 200), column + 400) : line });
      }
      if (any) touched++;
    }
    return { hits: found, files: touched, scanned: paths.length, more: found.length >= limit };
  }
  /* eslint-enable */

  function listCode(root) {
    return '(' + rhinoWalk.toString() + ')(' + JSON.stringify(root || '') + ', ["data/", ".history/", "node_modules/"], 20000)';
  }
  function searchCode(query, options) {
    return '(' + rhinoSearch.toString() + ')(' + JSON.stringify(query) + ', ' + JSON.stringify(options || {}) + ', ' + rhinoWalk.toString() + ')';
  }

  // ---- a new module ------------------------------------------------------------------------------------

  /** The files of a small module with a screen and an engine side, ready to open. */
  function moduleFiles(id, title) {
    var base = 'modules/' + id + '/';
    var files = {};
    files[base + 'module.json'] = JSON.stringify({ id: id, title: title, description: '', icon: 'box', entry: 'ui/index.html', autostart: false }, null, 2) + '\n';
    files[base + 'ui/index.html'] = [
      '<!doctype html>',
      '<html lang="ru">',
      '<meta charset="utf-8">',
      '<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">',
      '<title>' + title.replace(/[<&]/g, '') + '</title>',
      '<link rel="stylesheet" href="/ui/kit/kit.css">',
      '<body>',
      '<main class="page">',
      '  <header class="topbar">',
      '    <button class="icon-btn" onclick="axiko.back()" aria-label="Назад" data-icon="back"></button>',
      '    <h1>' + title.replace(/[<&]/g, '') + '</h1>',
      '  </header>',
      '  <section class="section">',
      '    <div class="card" id="hello"></div>',
      '  </section>',
      '</main>',
      '<script src="/ui/kit/kit.js"></script>',
      '<script>',
      '  (async function () {',
      '    const text = await axiko.call(\'' + base + 'main.js\', \'hello\', {});',
      '    document.getElementById(\'hello\').textContent = text;',
      '  })().catch(error => ui.toast(error.message));',
      '</script>',
      '</body>',
      '</html>',
      ''
    ].join('\n');
    files[base + 'main.js'] = [
      '// The engine side of the module: functions the screen calls with axiko.call.',
      'var axiko = require(\'lib/axiko\');',
      '',
      'exports.hello = function () {',
      '  return \'Модуль работает: \' + android.os.Build.MODEL;',
      '};',
      ''
    ].join('\n');
    return files;
  }

  /** A page's address as a workspace path: { path, draft }. */
  function pathOf(address) {
    try {
      var url = new URL(address, location.href);
      if (url.origin !== location.origin) return null;
      var path = decodeURIComponent(url.pathname).replace(/^\/+/, ''), draft = null;
      var drafted = /^~([^/]+)\/(.*)$/.exec(path);
      if (drafted) { draft = drafted[1]; path = drafted[2]; }
      return path ? { path: path, draft: draft } : null;
    } catch (_) { return null; }
  }

  window.AxikoStudio = { diff: diff, diffView: diffView, hints: hints, listCode: listCode, searchCode: searchCode, moduleFiles: moduleFiles, pathOf: pathOf };
})();

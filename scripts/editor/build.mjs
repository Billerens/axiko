// Builds the studio's CodeMirror bundle.
//   npm install (in a scratch folder) the packages pinned in scripts/editor/package.json, then:
//   node scripts/editor/build.mjs <that folder>/node_modules
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const modules = path.resolve(process.argv[2] || 'node_modules');
const require = createRequire(path.join(modules, 'noop.js'));
const esbuild = require('esbuild');
const here = path.dirname(fileURLToPath(import.meta.url));
const out = path.resolve(here, '../../app/src/main/assets/factory/ui/desk/vendor/codemirror.js');

await esbuild.build({
  entryPoints: [path.join(here, 'codemirror-entry.js')],
  bundle: true,
  minify: true,
  format: 'iife',
  target: 'es2020',
  nodePaths: [modules],
  legalComments: 'none',
  banner: { js: '/* CodeMirror 6 and Lezer, MIT licence: see LICENSE-codemirror.txt next to this file. */' },
  outfile: out
});
console.log('written', out);

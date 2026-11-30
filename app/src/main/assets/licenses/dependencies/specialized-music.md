# Local music inference libraries

Axiko bundles the browser distributions below for offline TensorFlow.js inference in
an isolated WebView. Axiko's inference entry point and MIDI writer are in
`specialized/music/generate.js`. Model checkpoints are optional downloads in Settings.

| Bundled asset | npm release and file | SHA-256 |
| --- | --- | --- |
| `specialized/music/music_vae.js` | `@magenta/music@1.23.1`, `es6/music_vae.js` | `eb954854bebc70c0245552a2fe90c23a847a5a7b5bdd6ff38d97291598a8470b` |
| `specialized/music/music_rnn.js` | `@magenta/music@1.23.1`, `es6/music_rnn.js` | `ffbea64fb7f73b634e2b588de95238f3ac54a9aa7ab18fe7e3fe084320a4389f` |
| `specialized/music/tf.min.js` | `@tensorflow/tfjs@2.7.0`, `dist/tf.min.js` | `f04b77578a276dbcdcd8921c48a61a6090a3ada9de54d8cd848691a608f287d3` |

The package distributions are copied as published. Their source is available from
[Magenta.js](https://github.com/magenta/magenta-js) and [TensorFlow.js](https://github.com/tensorflow/tfjs/tree/tfjs-v2.7.0).
Both projects use Apache License 2.0. See [Magenta.js license](Magenta-JS.txt) and
[TensorFlow.js license](TensorFlow-JS.txt). Additional dependency notices are retained
in the distributions when supplied by upstream.

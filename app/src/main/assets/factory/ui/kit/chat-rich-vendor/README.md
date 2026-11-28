# Browser dependencies

Chat renders messages and diagrams on the device. The editable preview lazily imports the
same local browser distributions used by the Notes package.

- Markdown-it 15.0.3 is bundled from its readable ESM distribution with esbuild 0.28.2
  and minification disabled. [Markdown-it source](https://github.com/markdown-it/markdown-it)
- Mermaid 12.4.0 uses the official readable split browser distribution. This copy
  omits the optional ELK layout loader to fit the store's per-file limit. Mermaid's
  default layouts, including Dagre, stay available. The date helpers come from the
  readable ESM sources of Day.js 1.11.21. [Mermaid source](https://github.com/mermaid-js/mermaid)

`dependencies.json` lists the exact versions embedded in the distribution.
`THIRD-PARTY-LICENSES.txt` and `Mermaid-NOTICES.txt` contain the accompanying notices.

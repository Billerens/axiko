# Web hub contracts

English · [Русский](web-hub.ru.md)

The hub is the owner's browser workspace for modules, games, chat and Studio. The phone
serves it over the LAN, normally at `http://axiko.local:8765`, after access is enabled and
the browser is let in. Host name and port are configurable.

## Getting in

A browser that is not in gets the sign-in page for every address. The page is part of the
APK (`assets/lan/signin.html`), not of the workspace: an edit of the workspace cannot lock
the owner out or change what an outsider sees. It takes the interface's language and the
active theme's colours. There are two ways in:

- **The key.** The form posts it to `/__axiko/signin`. A key in the address (`/?k=...`)
  still works for scripts and is dropped from the address by a redirect.
- **The phone.** `POST /__axiko/pair` returns `{id, code, ttl}`. The browser shows the
  four-digit `code`, and the phone asks the owner to let in the browser with that code: a
  dialog while the app is on screen, otherwise a notification whose "let in" button needs
  an unlocked phone. `GET /__axiko/pair?id=...` answers `waiting`, `allowed` (with the
  session cookie, once), `refused` or `gone`; `POST /__axiko/pair?id=...` withdraws the
  ask. An ask waits two minutes, three may wait at once, one per address, and a refusal
  holds that address off for five minutes. The owner can turn this way off.

Each browser gets a session of its own: a random token in an `HttpOnly` cookie, of which the
phone keeps only the hash. `lan.sessions()` lists `{id, label, address, how, created, seen}`
and `lan.revoke(id?)` ends one session or all of them; `desk.status` names the caller's own
`session`. `POST /__axiko/signout` ends the caller's session. A session not seen for
`forget` days (30, 90, 365, or 0 for never; 90 by default) is dropped, and changing the key
ends every session. A browser that holds the cookie from before sessions gets one on its
next visit.

A wrong key costs the address that offered it a wait that doubles with every five misses, up
to 30 seconds, and its next tries queue behind that wait. The `/mcp` door takes the key as a
bearer token under the same rule.

## HTTPS

The same port answers HTTPS: the first byte of a connection tells the server which of the two the
browser speaks (`core/LanTls.kt`). `lan.setup({https})` takes `off`, `on` (beside plain HTTP, the
default) or `only` (a plain request is answered with a redirect to the same address over HTTPS).

The phone is its own authority. Its root certificate is made once; its key lives in Android's
keystore and cannot be read out. The root signs certificates of servers only, for sites only, and
is limited to home addresses (`10/8`, `172.16/12`, `192.168/16`, `127/8`) and to names under
`.local` and `localhost`, so a computer that trusts it trusts nothing of the internet through it.
The owner adds it to a computer once: `GET /__axiko/root.crt` hands it to anyone, over plain
HTTP as well, and the settings show its SHA-256 and SHA-1 fingerprints to compare with the phone's
own screen. `lan.root.renew()` replaces the root; every computer then needs the new one.

The server's certificate is made in memory (`core/Certs.kt`) for `<name>.local`, `localhost` and
the phone's home addresses, lasts 90 days at most and is made anew when a browser comes by an
address it does not name. It carries no way to check for revocation, so `curl` on Windows needs
`--ssl-no-revoke`; browsers do not ask for one.

A session opened over HTTPS has its cookie under another name (`__Host-axiko`, marked `Secure`)
and is not let in over plain HTTP; a session opened over HTTP stays in when its browser moves to
HTTPS. `lan.status()` gives `https`, the `secure` addresses and `root: {name, sha256, sha1,
until}`; with `only`, `addresses` are the HTTPS ones. A page opened by HTTPS from a trusted
certificate is a secure context: the browser gives it the microphone, the clipboard and
notifications.

What the hub does with them:

- **Notifications.** A notification that is new on the phone, or says something new, reaches the
  browsers as the `notice` event `{key, package, app, title, text}`; ongoing ones are not sent.
  The phone's panel has a switch, kept in the browser, to show them as the computer's own while
  the hub is out of sight. The apps hidden in the panel's feed are left out, one tag per
  notification keeps one copy across tabs, and a click opens the panel.
- **Clipboard.** The panel's "from the phone's clipboard" writes straight into the computer's,
  and "from the computer's clipboard" reads it and puts it into the phone's.
- **Voice.** The chat's microphone records on the computer until a pause after the speech, a
  second tap or 45 seconds, and `POST /__axiko/listen` (`audio/L16; rate=16000`, one channel, up
  to a minute) answers `{text}` from the phone's own recognizer. A plain-HTTP page that is not on
  `localhost` still uses the phone's microphone. Pages of modules may post there too; their
  frame allows the microphone.

## Editable files and recovery

The single factory source lives in `app/src/main/assets/factory/ui/desk/`:

```text
index.html       hub.css          hub.js
transport.js     client.js
editor-model.js  editor.js        editor.css
studio.js        manifest.webmanifest
icon.svg         icon-192.png     icon-512.png
```

The manifest and icons are the only files served before sign-in, always from the factory
copy, so a browser can install the hub as an app; they carry nothing of the owner's.

`Workspace.installFactory` places it under device `files/axiko/ui/desk/`. Fresh working and
factory copies are identical. Updates replace untouched files and preserve local changes.
The LAN server normally serves working files, with a factory fallback for missing files.

`/?factory=1` uses the factory hub, client and common `ui/kit` / `ui/vendor` dependencies;
`/?factory=0` returns to working files. Safe mode also uses factory content. Recovery does
not overwrite personal files: it opens a usable interface for repairing them.

## Navigation and visibility

The overview exposes modules, games, tasks and Studio. Navigation reads `ui/nav.json` while
keeping system sections and modules accessible independently of a customized Home screen.
The chat can remain beside the current activity; a narrow layout switches between them.
Ctrl/Cmd+K opens quick navigation. Routes support browser back/forward. Besides sections and
modules the menu lists settings sections (`ui/settings/index.html?tab=id`), module restarts
(`stop` and `start` of the module's `main.js`, then its open screens reload), themes
(`theme.list`, `theme.set`) and routines (`lib/routines` `run` in the background); themes and
routines are read when the menu opens, at most every 30 s.

Screens open in workspace tabs. Each tab keeps its own frame, so switching back keeps the
page's state; at most six frames stay loaded, older tabs reload when shown again. The shown
tab's frame has the id `page`. The same page with another query (a settings section) reuses
its tab. Tabs are kept in this browser and a middle click closes one. The tabs sit in the
header in place of the screen's title, are reordered by dragging, and "+" opens the menu.
When they do not fit, the tabs behind show only their icons, then the strip scrolls.

The bell in the chat header turns on browser notifications when the agent finishes, waits for
an answer or stops with an error; they appear only while the hub is out of focus and need a
secure context. Files dropped on the chat are attached to the request. Embedded tools put a
text into the chat with `axikoDesk.ask(text, send)`, delivered as the `chat.draft` event.

Agent navigation changes the user's screen only when Follow is enabled. A game's
`axiko.stage` request affects the browser hub, not the phone. Browser visibility follows the
browser tab and active hub panel: switching to Studio or mobile chat hides a game, while
turning off the phone's screen does not itself hide that browser game.

Editor assets load on first use. Modules, navigation, tasks and device information render as
their independent requests finish. Preserve unchanged DOM nodes and focus rather than
recreating the whole view. Motion must respect reduced-motion and hidden-page state.

## The phone's panel

`ui/phone/` is the phone as seen from a computer; the hub adds it to its sections by itself, the
phone's own menu does not list it. Cards show the battery, network, sound, storage, sensors and
the device, and carry the actions: volumes and "do not disturb", the flashlight, ringing to be
found, a text or a link sent to the phone, the clipboard both ways. Beside them is the feed of the
phone's notifications: what is in the shade now and what was seen lately, by app, with the
notification's own buttons, a reply, dismissal and "open on the phone".

More cards bring the rest of the phone to the computer. "Now playing" shows the track, its cover
and position with play, pause, next, previous, seeking and the media volume. "Calls" shows the
call going on (answered or declined from here once the phone allows it) and the call log;
"Messages" lists SMS threads, opens one as a conversation and sends a reply or a new text from the
phone's number. "Phone files" walks the phone's shared storage: a file goes down to the computer
or opens in the browser, files dropped on the card or picked go up into the folder it shows, in
parts (`POST /__axiko/phone-file?path=&offset=&last=1`, 8 MB each; `GET` with `path` sends a
file down), and folders are made, renamed and deleted. "Camera" shows the phone's camera live,
front or back, takes a snapshot to the computer, goes full screen, or opens as its own screen
(`ui/phone/camera.html`). Files and the camera are cards of the hub only. Each card that needs a
permission asks for it on the phone.

The page asks `phone.watch` every 8 seconds while it is in sight and takes `phone`,
`phone.sensors` and `notices` events in between; hidden, it asks nothing, and the phone lets its
sensors go (see `phone` in [native contracts](native-contracts.md)). The order of the cards, the
hidden ones, the chosen sensors, the ringing time, whether ongoing notifications are shown and the
apps left out of the feed are one setting on the phone (`phone.panel`), the same for every browser.

The hub's header carries a status bar of the same state: the charge, the network, silence and
"do not disturb", the number of notifications in the shade (counted as the feed counts them) and a
locked or dark screen. A click opens the panel. The hub asks `phone.watch` every 15 seconds while
it is in sight and between the asks takes the `phone` and `notices` events. Which marks are shown
is chosen in the panel's settings and kept in `phone.panel` as `bar`, the list of hidden ones.

## The phone's screen

`ui/screen/` shows the phone's screen and acts on it; like the panel, it is a section of the hub
only. The picture is an `<img>` reading `/__axiko/screen` (see `screen.cast` in
[native contracts](native-contracts.md)). With the screen service on, the picture needs no asking
and comes a few times a second; "Smooth picture" asks the owner on the phone for the system's
capture, and that question can be answered through the slow picture. Without the service the
capture is the only source, and the section shows the screen without acting on it.

A click is a tap, a held button a long press, a drag is played back as it was traced, the wheel
scrolls, the right button is "back"; the keyboard types into the field in focus on the phone.
The page stops reading the stream when it is out of sight. While a browser sees the screen, a
notification on the phone says so; its "stop" shuts the screen until a browser asks again.
Android asks about the capture every time it starts, shows protected windows (banking apps,
passwords) as black, and may end the capture when the phone is locked.

## Linux: terminal and desktop

`ui/terminal/` gives the phone's Linux environment terminals in tabs (xterm.js). A terminal is a
`bash -l` on a pseudo-terminal made inside Linux by `script`; Android's `stty` sets its size from
outside, so full-screen programs follow the window. Terminals live on the phone: they keep running
when the page closes, every browser sees the same ones, and a page that comes back reads what was
printed meanwhile (the last 512 KB). The page reads by waiting (`linux.term.read` answers as soon
as there is output), so it works over the hub's ordinary transport and inside the phone's app too,
where Settings → Linux environment opens it. Ctrl+Shift+C and Ctrl+Shift+V copy and paste; the font
size and the cursor are this browser's settings.

`ui/desktop/` shows a desktop of that Linux: XFCE on TigerVNC's virtual screen, drawn by noVNC. The
first visit offers to install it with apt (about 1 GB on the phone). The VNC server listens only on
a Unix socket in the app's storage, and the X server asks for a cookie, so other apps on the phone
cannot reach either; the hub carries the browser's WebSocket `/__axiko/desktop` to that socket,
and only for a page of the hub itself (the `Origin` must match the `Host`). The desktop follows
the window's size or is scaled down, by the page's settings; the computer's clipboard goes in by
a button, and what is copied on the desktop comes into the computer's clipboard on a secure page.
The desktop keeps running when the page closes; the power button turns it off.

On x86_64 devices Android refuses some calls that glibc still makes there (`dup2`, `pipe`,
`stat`…); the x86_64 PRoot that Axiko ships substitutes them (see
`app/src/main/assets/licenses/proot/`).

## Transport and embedded pages

One `AxikoTransport` serves the hub and its frames. Nested widgets find `axikoDesk` through
parent windows, share the event stream and navigate in the main area. Do not create a
separate EventSource per widget.

The transport exposes `rpc`, `native`, `call`, `eval`, `subscribe`, `onStatus`, `status`,
`login` and `close`. Preserve error codes, HTTP status and file-conflict revisions. A timeout
must not automatically replay a write: the original operation may already have completed.

After EventSource reconnects, `desk.reconnected` refreshes navigation, modules and tasks.
Chat reconciles with authoritative history while preserving input. If an answer is still
streaming, final reconciliation waits for idle. This is not a general cursor/replay event protocol.
An HTTP 401 keeps unsaved work and offers sign-in instead of a reload loop.

Pages continue using `window.axiko`. Browser-local `ui.open`, `ui.back`, `ui.chat`, `ui.stage`
and `draft.open` stay in the browser. Preview resources and RPC retain their draft context;
a live page beside a draft must retain its own live context.

Readiness comes from `DOMContentLoaded` or `ui.ready`, not completion of optional images.
Accept readiness only from the expected main frame/document. Clear loading warnings after
readiness or navigation; Retry reloads that screen. Hash navigation needs no new load event.

## Studio and file revisions

Files have independent tabs and buffers. A late read for file A cannot overwrite file B.
Saving captures the submitted text and revision; edits typed during the request remain dirty.
Unsaved buffers are retained in this browser, and conflicting remote changes require comparison.

The editor accepts UTF-8 text up to 2 MiB and only edits workspace code, not `data/`. A live
write takes a snapshot and uses a temporary file plus rename. Preview preserves draft context;
previewing the hub itself opens a separate tab rather than recursively framing the hub.
Log polling runs only while the log section is visible.

The studio's tools, all in `editor.js` and `studio.js`:

- Preview beside the code: the screen of the open file in a frame of phone, tablet or full
  width, reloaded after each save. Its console (`client.js` forwards `console.*` and uncaught
  errors to `axikoDesk.pageLog`) lists entries with a link to the file and line.
- Search in all files (Ctrl+Shift+F, case and regular-expression switches) runs on the phone
  through `op: 'eval'` and skips `data/`, `.history/`, `node_modules/` and files over 1 MB;
  Ctrl+P goes to a file, Ctrl+G to a line.
- File history compares the editor's text with the saved version, each snapshot state
  (`snap.versions`, `snap.file`) and the factory copy (`files.factory`), and restores one into
  the editor without saving.
- Ask the agent: "Explain" sends the selection or file to the chat; "Change" asks
  `lib/ai` (role `studio.code`) for a new fragment and shows it as a diff before applying.
- Hints complete `axiko.*`, `ui.*`, native operations and `lib/` names from `agent/api.md`.
  JavaScript, JSON and CSS are checked for syntax errors; saving one asks first.
- The engine console runs code in Rhino and shows the result as JSON.
- "New module" writes `module.json`, `ui/index.html` and `main.js` from a template.

Layout choices (preview, its width, the panel) are kept in this browser.

Operations use `POST /__axiko/rpc`:

| Operation | Contract |
|---|---|
| `desk.read` | `path`, optional `draft` → `path`, `text`, `revision`, `size`, `exists`; missing files return `code=not_found` |
| `desk.write` | `path`, `text`, `expectedRevision`, optional `draft`; use `expectedRevision=null` to create; mismatch returns `code=conflict` and current revision |
| `desk.status` | Assistant/host/device/app information, protocol, factory mode and capabilities; never the connection key |

Explicit `draft:null` means the live workspace. If omitted, the server may infer context from
`where`/Referer. Successful writes emit `workspace.changed` with `path`, `revision` and `draft`.

## Verification

```powershell
node --test scripts/web/editor-model.test.js scripts/web/transport.test.js scripts/web/chat-reconnect.test.js
node scripts/web/editor-browser.cjs
node scripts/web/hub-loading-browser.cjs
node scripts/web/hub-runtime-browser.cjs
.\gradlew.bat testDebugUnitTest assembleDebug
```

Browser scripts require Playwright; an external installation can use `PLAYWRIGHT_MODULE`
and `PLAYWRIGHT_CHROMIUM_EXECUTABLE`. Verify wide/narrow layouts, nested navigation, one
shared event stream, reconnects, unsaved text, revision conflicts and factory fallback.
`DeskFilesTest` covers file boundaries, UTF-8, atomic writes and drafts.

`live-visibility.cjs` is for a separate QA installation because it injects visibility events.
Configure `AXIKO_HUB_SESSION` (a local JSON file) or `AXIKO_HUB_URL` / `AXIKO_HUB_CODE`, with
`AXIKO_PLAYWRIGHT_MODULE` / `AXIKO_CHROMIUM_EXECUTABLE` when needed. Never publish session keys.
Native `ui_open`, `ui_eval` and `ui_screenshot` target the phone; they do not verify desktop layout.

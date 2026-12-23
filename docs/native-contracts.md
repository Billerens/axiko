# Native shell contracts

English · [Русский](native-contracts.ru.md)

These are the shared contracts between the Kotlin shell and editable modules. Use
`axiko.native(method, ...args)` in a page, or `native(method, ...args)` in the script engine.
Check `native('shell.features')` before depending on an optional feature. An absent feature
must have an explicit fallback or an explanation to the owner; do not infer support from the
app's name or version. The implemented feature list is in
[Native.kt](../app/src/main/java/app/axiko/core/Native.kt).

See [module conventions](modules.md), [game development](game-development.md),
[store contracts](marketplace/implementation.md) and [backup](backup.md). The detailed reference
shipped to the agent is [agent/api.md](../app/src/main/assets/factory/agent/api.md).

## Notifications

| Feature | Contract |
|---|---|
| `notice.full` | `notification` events and `notices.active` / `notices.recent` contain `app`, `package`, `title`, `text`, `time`, `key`, `canReply`, `messages: [{sender,text,time}]`, `conversationTitle`, `isGroup`, `shortcutId`, `channel`, `category`, `user`, `id`, `tag`, `ongoing`, `group`. |
| `notice.removed` | `notification.removed` carries `{key,package,time,reason}`. Reasons: `click`, `cancel`, `app`, `other`. `time` is removal time. |
| `notice.open` | `notices.open(key)` returns whether the retained `contentIntent` could be launched. The library equivalent is `axiko.notifications.open(key)`. |
| `notify.actions` | `axiko.notify(options)` returns a string ID; reuse `options.id` to replace the notification. `notify.cancel(id)` removes it. |

Every update of the same notification key is another event; the module decides how to deduplicate
it. Missing `title` and `text` are empty strings; optional conversation/channel/shortcut/category,
tag and group fields may be `null`. An empty `messages` array means no MessagingStyle;
`sender: null` denotes the owner's message when the platform can identify it. `user` is the Android
profile ID. Axiko's own notifications and group summaries are not forwarded. The shell retains
intents for the last 300 notifications; `notices.open` returns `false` if the intent is absent or
revoked.

Removal reasons distinguish a tap (`click`), dismissal by the owner including clearing a group
(`cancel`), removal by its app (`app`) and other causes, including Axiko dismissal or timeout.

Notification options:

- `actions: [{title,call,fn,args,reply}]`: up to three actions. Both `call` and `fn` are required.
  The shell invokes `require(call)[fn](args, replyText)` without opening Axiko. `args` is JSON;
  the second argument contains the inline answer when `reply: true`.
- `ongoing`, `when` in milliseconds, `chronometer`, `countdown`, `progress: {max,value}`, `open`.
- `channel`: `quiet`, `normal` or `alarm`. `silent: true` selects the quiet channel unless a
  channel is specified. Alarm bypass of Do Not Disturb depends on Android policy access and
  the owner's channel settings; it is not guaranteed by the field alone.

An ordinary notification is removed before its action runs; an ongoing one remains. The shell
refreshes an inline-replied notification if its handler did not do so. Android may still allow
the owner to dismiss an ongoing notification. The simple `axiko.notify('text')` form remains valid.

## Secrets and authenticated requests

The feature is `secrets.sealed`. Use secrets without displaying them.

- Provider keys are encrypted under `provider.<id>`, not stored in plain `models.providers`.
  Provider records expose `hasKey`; legacy consumers may see the mask `••••••••`. Setting a
  new `key` replaces it; an empty string or the mask keeps it; `dropKey: true` removes it.
  `models.resolve` exposes `hasKey`, not the value.
- Shell-owned names (`provider.*`, `mcp.*`, `api.*`, `oauth.*`, `hf.token`, `backup.password`) are rejected
  by script `secret.get`, `secret.set`, `secret.remove` and omitted from `secret.names`.
  `secret.has(name)` tests presence. `secret.ask` obtains a value through a native owner dialog.
- Module requests can refer to `{{secret:name}}` in the URL, headers or body of
  `axiko.http.request`. The shell's `http.secret` path substitutes the value, requires HTTPS
  and redacts secrets from the response. Direct access to module-owned secrets is still
  supported for compatibility; prefer references in new code.
- Agent tool results, MCP tool results and error text are redacted. Existing saved chats and
  tasks are cleaned on the corresponding migration. Redaction covers complete values,
  JSON/URL representations and sufficiently long prefixes; do not treat it as an invitation
  to return sensitive material.
- The key of a connection (`mcp.<id>`, `api.<id>`) is bound to the origin it was entered for.
  The shell sends it only to that scheme, host and port; after the address of a connection
  changes, the owner enters the key again. See "Connections".
- Rhino does not expose the direct `Vault`, `Models`, `java.security.KeyStore`,
  `java.security.KeyStoreSpi` or `android.security.*` entry points. This is defense in depth,
  not a sandbox: reflection and the broader legacy runtime remain powerful. The store's
  `secrets.access` rule also reviews attempts to bypass these boundaries.

The LAN access code remains a normal setting. Review of a package and redaction do not prove
that intentionally malicious code cannot disclose data; see the [review rules](marketplace/review-rules.md).


## Connections

Settings → Connections lists the MCP servers and web APIs that agents and modules use.
Each connection has `name`, `about` (what it is for, in the owner's words) and `note` (a memo
of up to 4000 characters that agents keep with the `connection_note` tool or
`connections.note(id, text)`). An MCP server also keeps `told`, the `instructions` it returned
from `initialize`; it is shown when `about` is empty. Every agent's prompt lists the
connections with these texts.

`connections.key(name, url, basic?)` opens the system dialog for the key of `mcp.<id>` or
`api.<id>`; its title names the host of `url`, and the key is bound to that origin.
`connections.forgetKey(name)` removes it. The page never holds the value. `mcp.setServers`
takes no keys.

`connections.list()` returns every connection of both kinds with `type` and `key`, without
asking the servers. `connections.add(item)` adds one connection and leaves the others:
`{type: 'api'|'mcp', id?, name?, about?, url?, auth?, spec?, docs?}`. With `spec` (an address or
the text of an OpenAPI description) the fields not given come from the description. A taken
`id` is refused, so an agent adds connections at the owner's request but cannot change or
remove them. No key comes with it: `connections.askKey(id)` opens the system dialog for the
connection's key, with the address and key kind of that connection.

An API connection is `{id, name, about, url, auth: {kind, name?}, spec, docs, note}`, where
`kind` is `none`, `bearer` (`Authorization: Bearer`), `header` (`name` is the header), `query`
(`name` is the parameter) or `basic` (the key is `login:password`). `api.list()` adds `type`,
`key` (`set`, `none` or `moved`) and the number of `operations`; `api.set(list)` saves the list
and removes the keys and descriptions of connections no longer in it.

`api.spec.import(id, source)` reads an OpenAPI 3.x or Swagger 2.0 description in JSON or YAML,
from its address or its text, keeps it in `state/openapi/<id>.json` and returns
`{title, about, url, auth, operations}`. A kept API records an address it was read from in
`spec`; its address, key and other fields are not changed.
`api.operations(id, query?)` lists `{id, method, path, summary}`, and `api.operation(id, op)`
describes one operation with its references put in place.

`api.call(id, request)` sends one request:
`{operation?, params?, method?, path?, query?, headers?, json?, body?, form?, save?}`. With
`operation` the method and path come from the description and `params` go to the path, the
query or the headers as it says. Without it `{name}` in `path` is filled from `params`. The
path stays under the connection's address. The shell adds the key, sends it only over HTTPS
(or to a local address), and removes it from the answer:
`{status, ok, contentType, headers, text?, json?, size, saved?}`; `save` writes the body to a
workspace file. Agents use the same through `api_call` and `api_operations`, offered while at
least one API is connected; agents reached over the LAN are not offered them.

## Scheduling, lifecycle and device state

| Feature | Contract |
|---|---|
| `off` | `off(name,key)` removes an event subscription; `off(name,fn)` also removes matching function subscriptions. |
| `job.once` | `job(key,{once: epochMilliseconds},fn)` schedules one execution. A past deadline runs immediately; an execution missed while the phone was off runs after boot. |
| `vibrate.pattern` | `axiko.vibrate([pause,duration,pause,...])` plays a non-repeating pattern. A number still means one vibration in milliseconds. |
| `app.visible` | Pages and the engine receive `{on}` when Axiko becomes visible/hidden. WebViews and their timers are paused while the app is unseen. |
| `dnd` | `dnd.get` returns `{filter: 'all'\|'priority'\|'alarms'\|'none',access}`; `dnd.set(filter)` returns `true` or fails; `dnd.request` opens the access settings. |
| `notice.actions` | Notifications carry `actions: [{title,reply}]`, the notification's own buttons in their order. `notices.act(key,index)` presses one without a text field and returns whether its intent was sent; `notices.icon(package)` returns the app's icon as a PNG data URL or `null`. |
| `screen.cast` | The phone's screen for a browser of the hub. `screen.cast.status` returns `{source: 'projection'\|'shots'\|null, projection: 'on'\|'asking'\|'off', control, shut, viewers, fps, screen: {width,height,on,locked}, frame: {width,height}?, settings: {size,quality,fps,hold,awake}}`; pages receive the same as the `screen.cast` event. `screen.cast.ask` asks the owner on the phone for the system's screen capture, `screen.cast.stop` ends it, `screen.cast.open` asks to see the screen again after the owner stopped it on the phone, `screen.cast.setup(values)` changes the settings. The same feature adds `screen.stroke([[x,y,ms],…])`, `screen.input(text)`, `screen.key(name)` (`enter`, `backspace`, `delete`, `left`, `right`, `start`, `end`) and `screen.wake`. |
| `phone` | `phone.status` returns `{time,battery,network,storage,memory,sound,screen,device,torch,ringing,notices}`. `phone.volume(stream,value)` takes `media`, `ring`, `notification`, `alarm` or `call` and returns `sound`; `phone.torch(on)` returns `{has,on}`; `phone.ring(on,seconds?)` rings on the alarm stream at full volume until stopped, by the phone's notification or by the time (60 s, at most 600); `phone.send(text)` posts a text or a link (`http`, `https`, `tel`, `mailto`, `geo`) as a notification with "open" and "copy" and returns `{link}`; `phone.clip.set(text)` and `phone.clip.get` → `{text}`. |
| `phone.files` | The phone's shared storage, paths relative to its root (`""` is the root). `phone.files.list(path,hidden?)` returns `{allowed,path,entries: [{name,path,dir,size,time,type}]}`, folders first; without the "all files" access it is `{allowed: false}` and `sense.open('files')` opens that setting. `phone.files.mkdir(path)` and `phone.files.rename(path,name)` return the entry, `phone.files.remove(path)` deletes a file or an empty folder. A path never leaves the storage. |
| `phone.messages` | `phone.sms.threads(limit?)` returns `{allowed,threads: [{thread,address,name,text,time,out,unread}]}`, newest first; `phone.sms.thread(thread,limit?)` → `[{id,text,time,out,failed,pending}]`, oldest first; `phone.sms.send(address,text)` sends from the phone. `phone.calls.recent(limit?)` returns `{allowed,calls: [{number,name,type,time,duration}]}` (`type`: `in`, `out`, `missed`, `rejected`, `blocked`, `voicemail`); `phone.calls.now` → `{state: 'idle'\|'ringing'\|'talking',number,name,canAnswer}`, also in `phone.status` as `call` and, while the phone is watched, sent at once as the `phone.call` event; `phone.calls.answer` and `phone.calls.end` need `ANSWER_PHONE_CALLS`. `allowed: false` means the permission is not granted yet (`axiko.permission`). |
| `phone.media` | `phone.media.now` → `{session,access,playing,title,artist,album,app,package,duration,position,speed,at,canSeek,canNext,canPrevious,art}`: with the notification access the playing app's session (times in ms, `position` as of `at`, `art` a small JPEG data URL); without it `{session: false,playing}`. `phone.media.act(action)` (`toggle`, `play`, `pause`, `next`, `previous`, `stop`) presses a button, by the session or as a media key, and returns `now`; `phone.media.seek(ms)`. |
| `phone.camera` | `phone.camera.status` → `{allowed,on,facing,cameras,error}`. The picture is not an RPC: `GET /__axiko/camera?facing=back\|front` of the hub's server answers with JPEG frames for as long as the browser reads; the camera opens with the first viewer and closes 3 s after the last one. |

`phone.watch({seconds,sensors})` is how a page looks at the phone: it returns the status with
`sensors: [{id,name,locked?}]` (what the phone has; `locked` needs a permission) and
`values: {id: [numbers]}`, and for `seconds` (5–120, 20 by default) pages receive `phone` (the
status, on a change and every 10 s), `phone.sensors` (the readings, once a second) and `notices`
(the shade changed). A page asks again while it is in sight; when nobody asks, receivers and sensor
listeners are released. Sensor ids: `light`, `pressure`, `proximity`, `temperature`, `humidity`,
`hinge`, `steps`, `compass` (degrees from north), `accelerometer`, `gyroscope`, `magnet`. Reading
the clipboard needs an unlocked phone and either Axiko on its screen or the right to draw over
other apps: Android shows the clipboard only to the app in front, so an unseen activity takes the
focus for an instant.

The frames of `screen.cast` are not an RPC: the hub's server answers `GET /__axiko/screen` with
`multipart/x-mixed-replace`, one JPEG after another, for as long as the browser reads. The picture
comes from the system's screen capture when the owner allowed it (`source: 'projection'`), and
otherwise from the screen service's own pictures, a few a second (`'shots'`); with neither, the
answer ends at once. Frames are made only while somebody reads; an allowed capture is kept for
`hold` minutes without a reader. `screen.stroke` takes real pixels of `screen.width × height` and
times from the start of the touch: a point that stays is a tap or a long press, and a trace is
played back in pieces of time, so a pause before a drag and the speed of a fling survive.

The one-shot callback is removed before invocation, so it can schedule its successor. A fired
deadline is remembered: registering the same key and deadline again does not execute it twice.
It is absent from `job.list`; `unjob` clears its remembered state too.

Visibility follows activity start/stop. A system dialog over Axiko is not a background transition;
a screen going dark is. Modules must stop visual work when hidden. In the web hub, page visibility
also follows the browser and containing panes; use the common page transport rather than another
independent event stream.

Setting the current DND filter is a no-op success. The shell first tries the notification listener,
then policy access; unknown filter values fail. Do not repeatedly request permissions or keep
re-registering sensors and jobs to work around missing access.

## Speech

- `speech.stream`: `speech.stream.start({maxMinutes})` and `speech.stream.stop`. Streaming needs
  a local recognizer and is mutually exclusive with ordinary listening and live conversation.
  The default maximum is 10 minutes; the accepted range is 0.1–180. Wake-word listening pauses
  during the stream and resumes afterwards.
- Each completed phrase produces `speech.phrase: {text,startMs,endMs,time}`. The first two times
  are offsets from the stream start. `time` is the phrase start in epoch milliseconds. Page and
  engine listeners receive completed phrases. `speech.stream: {active,error?}` announces state
  changes. `speech.status` includes `stream`.
- `speech.partial` adds provisional text on pages. Call `speech.listen(maxSeconds, {id})` for
  one utterance or `speech.stream.start({id,maxMinutes,previewText:true})` for long dictation.
  Give each recording a distinct `id` of at most 128 characters. The event has
  `{id,mode,text,segment?}`, where `mode` is `listen` or `stream`. Replace the preview
  for that recording with the new text. An empty string clears it. For long recordings, the sequence number `segment`
  matches a completed `speech.phrase` event from the same session. Save the final return
  value from `speech.listen` or append completed phrases from the stream.
- Passing `id` to `speech.stream.start` adds it to `speech.phrase` and `speech.stream`
  events. Call `speech.stream.stop({id})` to stop that recording. Page listeners should stay
  subscribed until `speech.stream: {id,active:false,drained:true}`, after the last completed
  phrase. The last phrase can arrive while the microphone is stopping.
- `transcribe.segments`: `speech.transcribe(path,{segments:true})` returns
  `[{startMs,endMs,text}]`, with offsets from the file start and empty phrases omitted. Without
  this option the result is text.
- `speech.render`: `speech.render(text,path,mode?)` writes audio and returns its actual path.
  Modes are `cloud` and `local`; omitting one follows voice settings and available providers.
  The actual extension may differ from the requested path. Local output is WAV; raw cloud PCM
  is wrapped as WAV, while encoded output retains its format. Cloud rendering uses the `tts`
  role and its usage accounting. Empty text or no usable voice produces an error.

## Automatic routines

When a schedule or event triggers a routine, Axiko retries the individual model request
that failed. Earlier tool calls and script statements are retained. The same policy covers
the routine's agent, hybrid `think()` and synchronous `lib/ai` requests. An empty answer
with no tool calls counts as a failed model request. A script can still finish silently.

Automatic runs default to five retries after 2, 6, 18, 54 and 60 seconds. Explicit retry
settings override the defaults, including zero to disable retries. Each unattended request
allows up to ten retries and five minutes of total delay. A longer provider `Retry-After`
ends the attempt if it exceeds the remaining allowance. Authentication errors, exhausted
quota and explicit content refusals are reported immediately. The next trigger stays armed.

## Specialized models

The `models.specialized` shell feature adds translation, contextual translation, text embeddings
and sound effects to **Settings → Models → Specialized models**. Choose a task category,
then use **On device** to download a model or **Run on a server** to connect it from its card.
Server connections accept self-hosted and managed APIs using a provider profile with a base URL
and credentials. Assign a remote embedding model under **Which model for which role →
Semantic memory search**.

| Method | Contract |
| --- | --- |
| `specialized.list()` | Catalog with model IDs, capabilities, limits and readiness. |
| `specialized.probe(id)` | Compatibility method for the retired Local Dream integration. Returns `{ready: false}`. |
| `specialized.remove(id)` | Removes downloaded model files. Accepts the IDs of retired downloads (`sd-turbo-q4`, `bonsai-image-4b`, `musicvae` and `improv-rnn`). |
| `specialized.run(id, options)` | Starts a job and returns `{jobId,id,kind,state}`. `execution` defaults to `local`. Choose `provider` for a configured server, or explicitly choose `auto` to use a ready local model with the configured server as an alternative. |
| `specialized.status(jobId)` | Returns state, execution route, `queuedMs` and, after execution starts, `elapsedMs`. Results include `text`, `matches`, or `file` with `mime`. Failed jobs contain `error`. Images, audio and MIDI can be shown in chat file cards. |
| `specialized.cancel(jobId)` | Requests cancellation and returns the job state. |

Translation options include `text`, `from`, `to`, optional `context` and `glossary`
(an object mapping source terms to translations). Sound effects take `prompt` and, as the
model supports them, `seconds`, `seed` and `style`. For embeddings, send `texts` or a single `text`,
optionally with `purpose: 'query' | 'document'`. Vectors are returned in a JSON file. With
`query`, the result contains `matches: [{index, score}]` ranked by cosine similarity, with
zero-based indexes into the input. Score ranges depend on the model.

`models.embed(texts, purpose?, expectedProfileKey?)` uses the model assigned to the embedding
role. Its default purpose is `document`. `models.embed.profile()` returns `{key, local}`.
Store vectors by key and pass the key to `models.embed` when indexing or searching to detect
a model switch. The factory memory library indexes older notes in small batches on the device.

The Axiko provider protocol uses `POST {baseUrl}/specialized/run` with JSON containing `kind`,
the configured `model` and the input fields. The service returns `{text}` for translation
and an audio response or `{audioBase64,mime}` for sound effects. Settings also offers an
OpenAI-compatible chat adapter for translation and a Soundbox adapter for audio. The shell uses
the saved provider credentials. The chat tools `specialized_models`, `specialized_run` and
`specialized_job` keep their job handles scoped to the conversation.

## UI, mascot and visual extensions

The UI kit styles native `details > summary` controls. Set `data-details-style="custom"`
on a disclosure with its own styling. Its native toggle and keyboard behavior stay available.

| Feature | Contract |
|---|---|
| `button.face` | `ui/button/index.html` draws the chat button appearance. `button.face(on)` returns `{bar}` and `button.edge` broadcasts `{bar}`. Native controls retain press/long-press handling and recovery access; safe mode uses the shell fallback. |
| `launcher.icon`, `launcher.icons` | `launcher.icon` reads the active ID, `launcher.icon.set(id)` switches it, and `launcher.icons` enumerates `{id,on,image}`. Use that list instead of assuming a fixed number of launcher aliases. |
| `bubble.looks` | `bubble.looks` returns `{now,looks:[{id,title,on,image}]}`. `bubble.look.set(id)` selects; `bubble.refresh` reloads definitions from `ui/bubble/`. |
| `ui.scale` | `ui.scale` returns `{value,min,max,step,wide}`; `ui.scale.set(percent)` updates the corresponding narrow/wide preference. The shell coordinates page viewport and native control scale. |
| `ui.probe` | `ui.openWait(path,waitMs?,width?)`, `ui.eval(code,waitMs?,owner?)`, `ui.shot(selector?,owner?)` use a separate probe by default. The owner screen is selected explicitly with `owner: true`. Probe pages expose `window.axikoProbe === true`. |
| `theme.decor` | `theme.decor(css)` writes `themes/_decor.css`; an empty string removes the decoration. It layers after the selected theme without changing that selection; safe mode omits it. |
| `widget.image` | A module widget may return `{title,text,open,image}`. A missing image degrades to text; supported Android image formats are reduced to widget size. |
| `widget.faces`, `widget.zones`, `widget.live` | `widget()` may return `{page}`: the page is drawn on a hidden screen and its snapshot becomes the widget's face; elements with `data-call`, `data-args` or `data-open` become tap zones (Android 12+). `{page, live: seconds}` keeps the page open and renews the frame, at most once a second and for four widgets at once, only while the home screen can be seen. `widget.live(mode?)` reads or sets `off`, `on` or `always`. |
| `widget.pin`, `widget.notes` | `widget.sources` lists what a widget can show. `widget.pin(source)` asks the launcher to place one. `widget.note(name, {title,text,image,open} \| null)` keeps a note for a widget without a module, addressed as `note:name`. |
| `artifacts`, `artifacts.live` | `artifacts.list`, `.get`, `.save`, `.remove`, `.open`, `.share` and `.preview` manage `artifacts/<id>/`. The shell watches these folders: pages receive `artifact.changed` with `{id, files}` and `artifacts`; an open artifact page reloads unless it defines `window.onArtifactChange`. |
| `share.in` | Text and files shared from other apps go to the chat or to a module that declares `accepts` in `module.json` and exports `receive(items)`. |
| `outside.calls` | `outside.status`, `outside.set(on)` and `outside.rekey` control calls from other apps: the broadcasts `app.axiko.CALL` and `app.axiko.ASK` and `axiko://call/...` links run only when the owner enabled them and the key matches. `axiko://open/...` and `axiko://ask?text=...` links need no key. |
| `emit.scripts` | `emit(name, data)` reaches engine scripts subscribed with `on(name, fn, key)` as well as open pages. |
| `location`, `places`, `calendar`, `nfc`, `ble`, `triggers.battery`, `triggers.bluetooth` | The wrappers `axiko.location`, `axiko.places`, `axiko.calendar`, `axiko.nfc` and `axiko.ble`, and the events `place`, `calendar`, `nfc`, `ble`, `bluetooth` and `battery`. Each needs its Android permission, requested through `axiko.permission`. |
| `home.cards` | `module.json.home` points to a card HTML page; `homeHeight` defaults to 120. `modules.list` exposes the resolved path and height. |

Agent `ui_open`, `ui_eval`, `ui_console`, `ui_screenshot` and `ui_check` use the probe;
`ui_show` explicitly presents a page to the owner. Probe checks do not establish desktop-browser
behavior. Home-card pages use the same bridge and events as other pages; handled taps and
interactive controls must not be turned into unintended module navigation.

The `mascot` event notifies pages about edits under `ui/mascot/` or `ui/button/`.
`mascot.changed` can request it explicitly. Native overlays are outside the page's CSS stacking
context: page dialogs and tours must keep controls out of their hit areas. More in [brand.md](brand.md).

## Chat surfaces

The main chat and on-screen assistant use the same command registry. The
[module contract](modules.md#chat-commands-and-modules-without-a-launcher) describes
command declarations and modules without a launcher.

| Feature | Main chat bridge |
| --- | --- |
| `chat.commands` | `chat.commands.list(agent, thread)`, `chat.commands.suggest(agent, thread, name, query)` and `chat.commands.resolve(agent, thread, name, argument)` provide command metadata and resolve declarative actions. `chat.commands.registry()` lists command provenance and availability for Settings. |
| `chat.search` | `chat.search(agent, thread, query)` returns the total and matching transcript positions with excerpts. |
| `chat.cards` | `chat.cards.list(agent, thread, kind?)` and `chat.cards.action(agent, thread, method, arguments)` work with notes, links, files and polls from that conversation. Cards arrive on the `agent` event with `type: "card"`. |
| `chat.work` | `chat.work.state(agent, thread)` reports the pinned goal and current plan. `chat.work.goal(agent, thread, action, options)` accepts `set`, `edit`, `pause`, `resume` and `clear`. Set and edit take `{objective, criterion}`. |

The on-screen bridge exposes the corresponding `assistant.commands.*`,
`assistant.search` and `assistant.cards.*` operations in its active conversation.
`chat.commands.usage(agent, thread)` reports model calls since tracking began.
Token counts, cache use and cost appear when the provider reports them.

`chat.work.summarize(agent, thread, focus?)` returns a recap without rewriting the
transcript. `chat.work.compact(agent, thread)` keeps the original messages available
for reading and search while replacing their model context with a summary. A failed
compaction preserves the preceding context. `chat.work.tasks(agent, thread)` returns
the task tree for the conversation. `chat.work.task.retry(agent, thread, key)` retries
an eligible subtask: it goes on from the kept conversation of the failed run, or with
the original assignment when none is kept. The on-screen assistant provides
the corresponding `assistant.work.*` operations within its active conversation.

### Handed-out work

A piece of work an agent hands out (`subtasks`, `agent_run`) runs in a conversation of
its own. It uses the model of the conversation that handed it out; an agent the owner
gave a model of its own keeps that model, and a piece handed out with `lighter: true`
uses the `helper` role when the owner assigned one. The task row of a piece carries
`model`, `call` (the tool call that started it) and `session`.

In a chat that lasts, the conversation of a piece is kept in `state/subsessions/<key>.json`
under the key of its task, for as long as the task journal remembers the task.
`agent.subsession(agent, thread, key)` returns it for reading — `{key, title, agent,
agentTitle, state, step, model, live, rows}`, where `rows` has the shape of
`agent.history` — or `null` when it is not kept. While the piece works, its events are
broadcast as `subsession` with the same payload as the chat's `agent` events plus `key`.
`chat.work.state` includes `sessions: {total, running}`.

The report a piece returns to the agent that handed it out ends with the key of its
subsession. A failed piece also says what it had done. Passing the key as `continue`
in a new assignment goes on with the kept conversation: an unfinished step is dropped,
and a conversation that outgrew the model's window is folded first.

`agent.live(agent, thread)` returns `{busy, step, tool, local, since, asking, used?,
window?}`: what the work in hand is doing now and how full the model's window is. The
chat reads it whenever it draws the history, so a page loaded in the middle of the work
shows the status line and the context meter at once.

## App updates

With `app.update`, `update.state` returns the current status of the public Axiko release check.
`update.check` starts a manual check and returns the current snapshot. Pages can refresh on
the `update.changed` event, which carries a new snapshot. Opening the Android app triggers
the automatic check when at least 24 hours have passed since the last successful check.
Network failures are retried on reconnection and with increasing delays while online.

Both methods are available to pages, scripts and the paired web hub.

The snapshot contains `installedVersion`, `status`, `canInstall` and `downloaded`. Status values
are `idle`, `checking`, `current`, `available`, `unavailable`, `downloading` and `error`. It can
also include `checkedAt` in epoch milliseconds, a diagnostic `code` and release fields
`version`, `notes`, `url` and `bytes`. Treat release notes as display text.

With `app.update.controls`, `update.history(version)` returns the available stable releases
since the installed version, newest first, as `[{version, notes, url}]`. If the releases
list is offline, the cached latest notes remain available. History never selects the APK.
During a transfer, read `update.state` for `receivedBytes`, `bytesPerSecond`, `automatic`
and `paused`. The snapshot also includes `lastSuccessAt`, `retryAt`, `remindAt` (when set),
`skipped`, `agentBusy` and `autoDownload`. The `stage` field identifies downloading, verifying,
preview, waiting, permission, review, staging or confirmation. A verified APK adds
`affected: [{path, title, unreadable?}]` for changed factory files with local edits,
or `previewError` when the comparison failed.

The following actions require the top-level Settings page in the foreground Android app.
A `true` result means the request was accepted.

| Action | Behavior |
|---|---|
| `update.autoDownload(enabled)` | Opt into prefetching over validated Wi-Fi. Off by default. |
| `update.download(version)` | Download or resume a partial APK and show the compatibility report. |
| `update.cancel(version)` | Pause a download or cancel an installation waiting for agent work. |
| `update.remind(version, mode)` | Use `tomorrow`, `skip` or `clear` for that release. Manual checks remain available. |
| `update.install(version)` | Wait for active agent work, verify the APK again and request installation. |

The shell checks SHA-256, package ID, version, architecture and the pinned signing certificate.
The owner reviews potential conflicts before the system installer asks for confirmation.
Local edits, module data and saves follow the normal in-place upgrade rules.
Package updates for modules and mods use the store contracts below.

## Important screens and system files

The shell registers as important the system screens (home, navigation, chat, Settings,
assistant, tasks, routines, history, artifacts, Store), the interface kit, the English
interface translation, what the agent reads about the app (`agent/system.md`,
`agent/handbook.md`, `agent/api.md`), the library in `lib/` and the factory tools in `tools/`.
After a factory file changes, a preserved working copy can produce a suspicion in Settings.
A file is also checked the first time an existing installation meets it as important, so a
modified copy kept by earlier versions is found. A suspicion marks a possible loss of
functionality. The agent's memory is not a system file. The menu `ui/nav.json` is merged
instead: items new to the factory menu join the owner's menu once, next to their factory
neighbours, and an item the owner then removes stays removed.

With `screen.suspicions`, `suspicions.state` returns the open entries and a notification
generation. `suspicions.compare(path)` returns the difference from the working file to the
factory file and the current revision. These two calls are available in the paired web hub.
On the phone, the owner confirms dismissal for the current factory version or restoration of the
factory screen in a native dialog. The agent can prepare a merge proposal for one screen.
Axiko keeps the factory version each working copy last matched. When it has that base, the
owner's changes and the factory's are merged line by line and both kept; only a stretch both
changed differently goes to the model, and the owner's choice wins there. Without the base the
model brings over every factory change it cannot attribute to the owner. The
owner sees the proposed diff before applying it. Restore and apply verify the revision and save
a snapshot for rollback. The shell's recovery menu can open the factory review when a customized
Settings page omits the section.

## Store and backup

The shell advertises separate features for repository installation (`store.v1`), adopting an
existing module (`store.adopt`), paged catalogs (`store.pages`), host-defined package kinds
(`store.kinds`), mods (`store.mods`), agent adaptation (`store.carry`) and sharing modifications
(`store.share`). Do not infer that an older client has all of them from `store.v1` alone.

Catalogs, plans, conflict resolution, owner decisions and scoped agent tools are specified in
[marketplace/implementation.md](marketplace/implementation.md),
[catalog-pages.md](marketplace/catalog-pages.md) and [mods.md](marketplace/mods.md).
An owner-removed factory source must not be silently restored. Backup operations and encrypted
restore are covered by [backup.md](backup.md); passwords are collected by the shell, not passed
as script arguments.

## Usage data, permissions and language

`lib/usage.js` provides `access()`, `events(since,until)`, `daily(since,until,events?)` and
`sessions(since,until,events?)`. Events contain `{package,app,type,time}`; daily results contain
`{package,app,ms,opens}`; sessions contain `{from,to,packages}`. Passing preloaded events avoids a
second platform query. Without access, event reading fails with an explanation. Duration before
the requested interval is clipped; a desktop/notification-shade gap is not charged to the last app.

Manifest declarations do not grant access. Notification, screen, usage, DND and Health Connect
features require the appropriate owner-granted system access. The Health Connect rationale
entry is a protected Android activity alias, not an ordinary permission shortcut.

Module dictionaries use `i18n-<language>.json`. English UI support is required for reusable
modules; Russian and other languages are supplementary. English-source modules may supply
`i18n-ru.json`; missing dictionaries must not prevent use. See [modules.md](modules.md) for release
conventions and [the runtime API](../app/src/main/assets/factory/agent/api.md) for individual calls.

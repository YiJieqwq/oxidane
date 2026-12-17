# Thread Timeline format 1

The offline entry points are `ThreadTimeline.create(parent, threadId, settings)` and
`open(directory)`. The caller supplies a trusted, app-owned root. The application
does not open this format on startup. The normal application constructor supplies no Timeline writer. Live chat history and
backup continue to use the existing files.

For read-only navigation, `ThreadTurnSnapshot.open(directory, expectedThread, readAt)`
validates the manifest and database identities and opens an existing store read-only.
Omitting `readAt` pins the latest committed event sequence. Reuse that sequence with
the same thread after reopening. Both page directions return turns in chronological
order and exclude the cursor sequence. `windowAt(turnId, limit)` includes the anchor.
The shared reader only loads turn headers for these queries. The debug card projection
reads details on the same connection. Capture recovery remains an explicit writer
operation. The normal release chat and Timeline still use their existing history.

An internal `HubViewModel(app, timeline, stream)` constructor accepts a
`PlainChatTimeline` with an explicit private test root. New unversioned text sends
using Responses HTTP can record the local turn, generation and input, connection
attempt, and the exact text references handed to the transport. A dispatch is
recorded after writing its HTTP body. Unmatched legacy or edited context is never
imported. Attachments, custom system prompts, and retries are outside this slice. The chat tool path
covers Ask User and the dedicated offline output fixture described below. Provider response and message-item IDs come from the parsed
stream. A stream cut short can retain the observed partial text with a client
outcome. The isolated recorder checkpoints identified, normalized text once per second while it changes.
Only the new suffix is staged, in chunks of up to 32 KiB. An authoritative stream correction replaces the
staged prefix for that item in one transaction. Confirmed lifecycle facts commit immediately. Reading
a thread never resumes the transport or executes tools.

When the host offers Ask User on an isolated Responses HTTP send, the recorder links the
provider call ID, the opening of the local question form, and its submitted answer in one
generation. A completed tool-calling response ends its transport attempt. The turn can
remain open for another request. Only the bounded, redacted structured receipt is available
to the recorded Timeline view. Raw arguments, wire outputs and headers are never copied
into these tool events. On a follow-up the recorder compares each actual output ID and
answer digest in memory after the HTTP body is written. It commits the matched result
references and their delivery events together. That dispatch has partial input coverage:
`observedResults` identifies its receipts, and the reader returns an unknown full input
count. A successful local write does not establish provider acknowledgement.

In a debug build with that recorder injected, entering the chat's Timeline page
reads the selected thread's SQLite file. A fresh visit or a new send first reconciles any positively
identified dead capture owner in that thread. A PID and process-lifetime nonce distinguish recorder
recreation from process death. An inconclusive PID probe or a legacy turn without a capture owner
stays untouched. One transaction publishes the last committed partial text and locally observed
interruptions for unfinished entities, then removes the staging rows. Recovery records only the time
of discovery. Provider-confirmed endings remain authoritative. Already-pinned pages remain read-only. The first page pins the
committed sequence. Earlier pages use the same sequence and an exclusive turn
cursor. The page search covers the turns loaded so far and can reveal a collapsed
reply. Reopening the page takes a fresh snapshot. A missing thread directory or
an empty journal shows an empty timeline. An unreadable or mismatched directory
shows a read error. Normal launches and the release UI still use the conversation
history view.

| Location inside a thread | Contents |
| --- | --- |
| `manifest.json` | Format, immutable thread ID, initial settings revision. Opening checks these against the database. |
| `settings/<sha256>.json` | Immutable assistant, provider and model references. A settings change takes effect at its recorded sequence. |
| `timeline.db` | Event journal, ordered input references, content-addressed text chunks and a separate provider payload table. |
| `assets/<sha256>` | App-owned bytes explicitly supplied for this thread. An asset event links them to an input. |

### Force-stop check for the isolated Android QA variant

The QA builder can opt into the release-derived, minified variant with
`-PhydrionTimelineQa=true :app:assembleTimelineQa` and use the approved signing identity for this separate QA package.
Its default package is `io.hydrion.hub.timeline.dev.timelineqa`, with its own data
and the launcher **Hydrion Timeline QA**. Its manifest omits Internet permission.
Responses come from an in-memory fixture. No provider setup, external files, real accounts
or chat imports are needed.

1. Send `complete`. Open Timeline from the chat header and expand the turn. Check for a completed
   reply with `Completed fixture text.`
2. Start a new chat. Send exactly `hold`. After `Saved partial text.` appears, wait at least
   three seconds. Leave the generation running. In Android app settings, force-stop **Hydrion
   Timeline QA** without clearing its storage.
3. Relaunch that same package. Open the held conversation and its Timeline. Check for
   **Local observation · Interrupted** and the saved text. The end time and elapsed duration
   are unknown. Reopen the page again. The turn count and status should remain stable.
4. Send `complete` explicitly in that thread. Check for one new completed turn after the
   interrupted one. The first conversation should still contain just its original completed turn.

For the tool fixture, enable **Ask User** in the existing local tools panel and send
`ask` in a fresh chat. Submit a synthetic label in the question card, then open the
turn in Timeline. It shows one execution, the redacted answer and its follow-up write.
Cancelling a new question should leave no confirmed result or delivery.

### Streaming tool: on-device force-stop check

Use the launcher **Hydrion Timeline QA / Hydrion 时间轴测试** (package
`io.hydrion.hub.timeline.dev.timelineqa`). Both prompts below run the fixed
`sample_progress` fixture locally from the chat composer. Keep the built-in Timeline
fixture model selected. No account, tool toggle or network connection is needed.

1. **Success control.** In a new QA chat send exactly `sample-output`. Open **Timeline** from
   the chat header, tap the turn to expand it, and scroll to `sample_progress`. Expect five lines,
   ending in `stdout · Sample ready`, one completed tool step, the final result
   `{"status":"ready"}`, and **Result written to follow-up request / 结果已写入后续请求**.
   The offline wire test additionally counts exactly one final tool output and zero streamed
   lines in the follow-up. Keep this chat for comparison.
2. **Hold at the visible checkpoint.** Start a different new QA chat and send exactly
   `sample-output-hold`. Expand its turn in Timeline. Scroll down until you see **both**
   `stdout · Sample ready` and **Latest output awaiting save / 最新输出待保存**.
   The operation stays here indefinitely with **No delivery recorded / 未记录投递**.
   There is no timing window. At this point SQLite contains only the first four rows:

   | Order | Channel | Displayed content |
   | --- | --- | --- |
   | 1 | stdout | Reading sample |
   | 2 | stderr | Checking sample |
   | 3 | stderr | Output redacted / 输出已脱敏 |
   | 4 | stdout | Output truncated / 输出已截断 |

3. **Force-stop the QA process.** Leave the generation running. Go to the Android launcher,
   long-press the **QA** app icon, choose **App info → Force stop / 应用信息 → 强行停止**
   and confirm. Keep the app's storage intact. The chat Stop button exercises cancellation
   and swiping away the task does not establish process death.
4. **Cold read.** Relaunch the same QA app, open the held chat from the sidebar if necessary,
   and expand the same turn in Timeline. Expect exactly the four rows above in order.
   `Sample ready` and the pending-save label are gone. The turn shows **Local observation ·
   Interrupted / 本地观测 · 已中断** and unknown elapsed time (`Elapsed —` / `用时 —`).
   The tool shows **Interrupted · result unknown / 已中断 · 结果未知**, **Saved partial output /
   已保存的部分输出**, and **No delivery recorded / 未记录投递**. No final result or exact
   end time is available. The timestamp in the turn heading is its start.
5. Return to chat and revisit that Timeline without sending or retrying. The same single
   turn, tool step and four rows should remain. No generating indicator or new result should
   appear. The success-control chat should still show its five rows and completed result.

The fixture assembles lines in a bounded 128-character buffer per channel and commits two
safe rows at a time. It publishes only known sample text or a redaction/truncation marker.
This allowlist is specific to the fixture. Output stays in its Timeline view and thread database.
Only success flushes the last row and sends the final result to the in-memory peer.
The offline checks cover both the actual QA Activity
going into the background and a cold reopen of a committed SQLite snapshot with a different
process identity. The Android App info force-stop above is the separate device check.

## Recording and reading

- One SQLite transaction commits a batch. The local event ID and sequence are distinct.
  Turn numbers are absolute within the thread. Numbered children count from one
  under their parent. A generation identifies a reply version, a request identifies
  a logical send, and an attempt identifies a transport attempt. A dispatch freezes
  the settings and ordered input slices used on that send. One attempt can bind
  several provider responses. A reconnect can bind the same response again.
- Each input (including a steer) establishes a display boundary inside its generation.
  Chat pairs stream item beginnings with endings by response and item identity.
  Reliable source event IDs are scoped to the response. Equivalent redeliveries
  reuse the original sequence. Item begin/end and tool proposal events keep their
  canonical response parent for replay. New provider events also record the local
  response binding that first supplied them. Replays never change this binding,
  and older events without it remain unknown. Conflicting identities or missing parents reject the
  whole batch. The producer can retry after recording a missing parent. An item
  ending can arrive ahead of its beginning. Startup appends nothing.
- A recovery observation can record an interruption with an unknown end time. Wall
  observation time, recorded end time and monotonic clock run are distinct.
  A later provider terminal supersedes a local inference in the current view.
- Tool proposals, executions, confirmed or unknown results, and delivery are separate.
  A producer may flush decoded, display-safe output in batches up to 64 KiB per chunk.
  stdout and stderr share an absolute chunk sequence per execution. Readers page the
  committed chunks. Unflushed tails may be lost. A chunk cannot be used as a request
  input. Only a confirmed result can be delivered; the exact model slice can differ
  from the complete local output. Each distinct dispatch that actually included the
  result in the same generation can have one delivery. Replaying that delivery
  returns its original sequence. Replay has no executor, transport or effect callbacks.
- Submitted, accepted and applied steers retain the original turn and generation.
  Application needs a matching dispatched input or explicit provider evidence tied
  to a response. An unapplied steer cannot enter a later generation's dispatch.
- Compaction production and application are independent facts. The cursor points to
  an event. Opaque reuse requires matching provider, model and explicit compatibility
  context. Compatibility context is a caller-established reference to the compatible
  prefix/session; an absent value gives no permission to reuse. Generic projections
  never read the provider blob. Adapters must supply display-safe output and
  non-secret identifiers. This store has no raw frame, auth header or credential API.
- Capture `watermark()` once for a read. Turn pages seek by opening sequence, chat
  and event pages by event sequence, and dispatch inputs by ordinal. An open reader
  sees committed records. The SQL indexes are rebuildable from immutable data.
  The default page size is a query parameter and does not bound model input.

## Portable copy and render acceptance

The offline copy fixture closes all writers and readers first, copies one thread
directory, then opens and checks it at the same watermark. A production backup of
an active thread would require a consistent SQLite snapshot and pinned versions
of all referenced files. The fixture does not export an active database, global
settings, workspace trees, account data or credentials.

The pure rail geometry takes that turn's measured interval and its card's current
rendered height. Only comparable monotonic times are used. A gap is unassigned.
Missing times, incompatible clocks and overlapping phases have explicit results.
Each card colors its portion of one continuous vertical rail using that card's
current height during expansion and collapse. A neutral connector crosses the
inter-card spacing without assigning the gap a duration. Short white horizontal
markers are drawn across the rail. One solid opening marker
precedes the first turn. Each turn owns one closing marker, including the last.
A completed turn's closing marker is solid; an incomplete turn's is dashed.
Markers have no duration.

The private debug activity `SyntheticTimelinePreviewActivity` creates three synthetic
turns in a temporary cache directory and opens a read-only connection at one committed
sequence. Both card states show the absolute turn number, local start date and time
with the UTC offset at that instant, original input and turn summary. Elapsed time
uses comparable monotonic turn endpoints and displays hundredths of a second,
adding minutes and hours as needed after rounding.
The count covers recorded reasoning, tool and reply steps, plus other recorded stream items.
In a response with named tool proposals the argument stream adds no extra step. Versions,
reconnects and later user inputs remain searchable. The chat reply version switcher
appears on multi-generation turns. Opening a turn shows the selected generation's
steps in observation order, with sequence as the tie-breaker. A later input also
appears on another generation when a recorded dispatch in the same turn explicitly
references it. Search can reveal any recorded version. Paging retains the local
selection, and browsing leaves the recorded selection intact. The summary and rail
continue to describe the whole turn. Format 1 does not record a token receipt, so the
preview shows an em dash. Paging, search and card expansion share the same snapshot.

In the synthetic preview a cable icon and teal band identify each connection attempt.
An immutable fixture trace records dial start and transport ready on the same monotonic
clock, keyed by attempt ID. Format 1 has no transport-ready fact. Missing or incomparable
endpoints display as unrecorded. An observed zero shows `0.0s` without a colored duration bar.
The row bar shows the attempt's observed interval relative to the turn. On the vertical
rail concurrent connections share their union, and time shared with a different phase
is neutral. The sample reconnect takes two seconds, one concurrent with tool execution.
Attempts keep their generation and do not add to the existing step count.

The activity accepts no external thread or path. The regular conversation
screen continues to use its existing history. To view the rendering offline,
set `HYDRION_TIMELINE_PREVIEW_DIR` to an existing directory and run
`:app:testDebugUnitTest --tests '*StoredTimelinePreviewTest'`. The test saves the
three native frames in `hydrion-timeline-sqlite-preview.png`. They show the same
middle turn folded, expanded on its first version and expanded on its second version.
[Open the native Android test frames](previews/hydrion-timeline-sqlite-preview.png).

The preview independently follows the persistent three-row header and the step list
of DSH Go's [session turn card](https://github.com/ccch1mneyyy/dsh-go/blob/a02c179e6372327b3a12709da259f54237b11d1b/app/lib/ui/session/session_detail_page.dart#L893)
and [trajectory rows](https://github.com/ccch1mneyyy/dsh-go/blob/a02c179e6372327b3a12709da259f54237b11d1b/app/lib/ui/chat/trajectory_sheet.dart#L487).

Run the Timeline unit tests with `:app:testDebugUnitTest --tests 'io.hydrion.hub.timeline.*'`.
Set `HYDRION_TIMELINE_SCALE=true` to include the 25,000-turn / 50,000-message
native SQLite fixture. Also set `HYDRION_TIMELINE_PYTHON=python3` to count host
SQLite VM instructions for the old and current frozen-page queries, before and
after the fixture grows. The test prints both counts and the host SQLite version.

## Searching the synthetic preview

The debug search reads display facts from the same immutable field-notes fixture that seeds the cards. Paging and version selection still use the original card targets. The search reader has no SQLite or transport handle. Its caller supplies trusted default and permitted threads before it reads or counts anything. The preview permits only the field-notes thread. A requested thread must be a full hyphenated UUID or `all`; neither grants access.

| Query | Result |
| --- | --- |
| `250` or `keyword:"survey marker 250"` | The earlier reply mentioning marker 250. |
| `is:event id:250` | The recorded tool proposal. Public event numbers are unique in this fixture thread. |
| `turn:2 is:generation id:2` | The second version of turn 2. Generation and attempt numbers belong to their parents. |
| `turn:1..2 gen:1..2 attempt:1` | Facts from the first attempt of either version in turns 1 and 2. |
| `date:2025-11-29..2025-11-30` | Observations on either calendar day in the display time zone, including the entire last day. |
| `(type:fc OR type:fco) -state:failed sort:time-desc` | Visit matching tool steps in descending observed time. A proposal and its result can share one visual target. |
| `in:text (depth OR "survey marker")` | Search the displayed body for either term. |
| `(depth in:text) OR (depth in:tool_name)` | Visit the thinking step and the `read_sample_depths` proposal. The raw tool result also mentions depth and yields no match. |

Spaces and `AND` join conditions, `OR` joins alternatives, parentheses group them, and a leading minus excludes one term. Exclusion binds first, then conjunction, then alternatives. All conditions in a conjunction apply to one fact before matching visual targets are deduplicated. One top-level `sort:time-asc` or `sort:time-desc` changes navigation order only. Unknown times sort last in either direction. Dates in `before:` and `after:` compare calendar days exclusively in the display time zone. ISO timestamps with offsets compare instants.

`turn:12..20` includes both 12 and 20. The same closed range works for `generation:` (alias `gen:`) and `attempt:` within their existing parents. Both endpoints must be positive 64-bit integers in ascending or equal order. A single number retains its exact meaning. `id:` still accepts only an exact public ordinal.

`date:start..end` requires both endpoints and compares the recorded observation time. A `YYYY-MM-DD` endpoint includes that whole local day, including daylight-saving transitions. An ISO timestamp must have `Z` or a UTC offset and includes that precise instant. The bounds can mix these forms. For example, `date:2025-11-02T01:30:00-04:00..2025-11-02T01:30:00-05:00` includes the hour between two readings of the same New York clock time. A positive range skips facts missing its field. Reversed bounds, overflow and invalid dates produce a query error before any source is read.

One `in:` at the root or inside parentheses scopes all bare words, quoted phrases and `keyword:` terms at that level, including across `OR` and inside unqualified subgroups. `red OR blue in:text` means `in:text (red OR blue)`. Parenthesize branches to use different fields. Conditions such as `is:event` and `id:250` still test the same fact. Each alternative in a scoped expression must require a keyword bound by that scope. A shared keyword joined by `AND` also satisfies this rule. A missing or empty field cannot match even a negated keyword. An isolated, repeated or negated `in:`, unsupported field names and comma-separated field lists yield a query error.

`in:text` reads user input, steers, replies and reasoning text actually displayed in the preview. `in:tool_name` reads the name recorded on the tool proposal. A begin event has no later body and a result on the same visual row does not inherit the proposal's name. Both scopes read only their explicitly projected field. Queries without `in:` retain the existing label and content matching.

Suggestions display full names. Choosing one replaces the token at the cursor. Manually entered aliases remain intact. An incomplete or invalid expression displays a hint and yields zero matches. `code:` matches recorded HTTP status, `exit:` matches a recorded process exit code, and `error:` matches a recorded API or internal error source or identifier. Their positive cases use synthetic diagnostic records in the matcher tests. The field-notes cards expose no raw provider bytes or tool output.

`has:` and `no:` test field presence on the individual fact, across all object types. `has:exit` includes a recorded exit code of zero. `no:exit` selects any fact with no recorded exit code, including a turn or a user input. `has:code` includes successful and unsuccessful HTTP statuses. `has:error` requires a recorded API or internal error, even if its identifier is missing. For example, `type:fco no:exit` finds a tool result without an exit code, and `has:code no:error` finds an HTTP status with no separate error record.

### Offline tool calls

The debug-only `OfflineTimelineQueryTool` accepts a completed Responses `function_call` named `timeline_query` and returns a `function_call_output` with the same `call_id`. Its `output` string contains a JSON object. The tool definition is available to the offline caller only.

| Arguments | Successful output |
| --- | --- |
| `{"op":"search","query":"is:event (id:250 OR id:270)","limit":1}` | `ok`, `total`, `hits` and an optional `next_cursor`. Each hit has a thread UUID, stable fact ID, object layer, content type, recorded UTC time and a summary of at most 160 Unicode code points. Unknown type or time is null. |
| `{"op":"get","thread_id":"<thread UUID>","id":"<returned fact ID>"}` | `ok` and `item`, including the observed fields, parent-scoped ordinal and up to 2,048 code points of public content. `content_truncated` indicates a shortened detail. |

Search and get default to the calling thread. The host supplies current permissions separately on each call. A specific UUID must be in the readable fixture directory and the grant set. Requesting `thread:all` also requires permission for a global search. Missing and inaccessible threads return the same `unavailable` error without counts or details. Tool search returns individual facts before the UI coalesces its navigation targets. In field notes, proposal 250 and result 270 navigate to one card but have independently retrievable IDs.

Pass `next_cursor` back as `cursor` with the same query. The default page size is 10 and the maximum is 20. The original size applies when subsequent calls omit it. A cursor is local to one tool instance, fixture snapshot, query, page size and effective permission scope. The instance retains up to 64 opaque continuations in memory. Invalid or expired continuations return `invalid_cursor` and read no content.

Errors have `ok:false` and a machine-readable `error.code`. An incomplete or malformed query returns `invalid_query`, a reason and a zero-based UTF-16 offset in the original query. A valid query with no matches returns `ok:true`, zero and an empty hit list. The integration fixture passes the envelopes through the native Responses event reader in memory. It uses no model, transport, database or device.

## Source comparisons

Kelivo v1.3.8 keeps stdout and stderr distinct in its run registry and updates the
detail view while the run is active. Its local database snapshot prepares and
publishes an archive with a separate asset policy. This format independently
records output chunks per execution and includes only explicitly imported assets
of the copied thread. [Run registry](https://github.com/Chevey339/kelivo/blob/885be3b2e414f5d3a89c3d462d9d6143d99ee2ab/lib/core/services/workspace/tool_run_registry.dart#L73)
and [local snapshots](https://github.com/Chevey339/kelivo/blob/885be3b2e414f5d3a89c3d462d9d6143d99ee2ab/lib/core/services/backup/local_snapshot_service.dart#L199).

Codex CLI distinguishes queued recording from a completed flush, reads durable
records on restart, and filters persistence by record type. Here the observable
boundary is a committed SQLite transaction. Restart reads its facts without
dispatching tools or inferring a completion time. [Recorder and recovery](https://github.com/openai/codex/blob/3d86e43b075adeba2193ec5c22ac92f55afd82e6/codex-rs/rollout/src/recorder.rs#L1139)
and [record policy](https://github.com/openai/codex/blob/3d86e43b075adeba2193ec5c22ac92f55afd82e6/codex-rs/rollout/src/policy.rs#L23).

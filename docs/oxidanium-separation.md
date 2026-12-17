# Oxidanium and Hydroxide

Oxidanium owns the rules for running a conversation. Hydroxide presents the resulting state and sends user commands. Android supplies concrete transports, credential access, SQLite transactions and file access. Each internal version below has a checkpoint that can be reviewed independently. The starting point is the signed v74 build at `675d5fc`.

| Internal version | Work | Acceptance |
| --- | --- | --- |
| v75 · Ordinary chat | Share the draft-to-message conversion, history selection and lifetime of a single streamed reply. Route ordinary Android chat through the same code. | Start with a draft in a JVM test and stream a synthetic reply, then exercise the Android send and stop entry points. A stop observed while still sending can prevent transport startup. A late callback cannot change a stopped or replaced revision. An interrupted read and an explicit model failure retain distinct outcomes. |
| v76 · Session and transport | Put multi-turn session commands behind one core interface. Cover model and protocol selection for retry, tool follow-ups, selection of reply versions and switching threads. Inject the existing transport and persistence adapters. | Run two interleaved threads through a headless client and ordinary Android chat. Compare selected versions, request inputs and terminal events. Changing a historical route must fail before loading credentials. Each distinct tool result write remains attributable to its own request. |
| v77 · Storage and front end | Give the front end typed thread, Timeline and transfer operations. Keep SQL, files and attachment handling behind the Android adapters. Exercise the same chat and Timeline API from a second, minimal headless client. | Compare frozen pages, request history, independent branches and tombstones across clients. Force a failed import, reopen the database, and verify atomic visibility and zero replays. Check the existing installation and thread export on the QA device. |

The final checkpoint includes a dependency audit of the existing product. UI code should have no direct access to SQLite handles or private storage files. Shared conversation rules should compile and run without Android or Compose. Record outstanding feature paths at the checkpoint before declaring the split complete. The headless client is an acceptance fixture. A shipping front end for another platform needs its own adapters and device testing.

## First checkpoint

From the repository root, run `:oxidanium:jvmTest` with the Gradle wrapper. For the ordinary Release path run `:app:testReleaseUnitTest` with the following filters.

```text
--tests "*ConversationSessionTest" --tests "*StreamCancellationRaceTest" --tests "*StreamRegenerationTest"
--tests "*ChatProtocolRoutingTest" --tests "*NormalThreadChatTest" --tests "*ThreadDispatchTerminalTest"
--tests "*NormalRequestWatermarkTest" --tests "*NormalThreadToolDeliveryTest" --tests "*ThreadPackageTest"
--tests "*ComposerPanelJourneyTest.attachmentAndControlPanelHaveSeparateTouchTargets*"
```

`NormalThreadChatTest` sends the same partial reply through ordinary Responses HTTP chat twice in separate fixtures. A `response.failed` event must yield `FAILED`, and EOF before a terminal event must yield `INTERRUPTED`. Both cases must retain the partial text and one terminal record through two cold reads and a thread package round trip, with one request per fixture.

Use synthetic data and the existing [Inspector handoff](oxidanium-tool-checkpoint.md#inspector-handoff). On the ordinary signed build, verify that an upgrade retains the existing thread, branch and attachment draft. Start a local sample, stop it while text is arriving, then retry. Reopen twice and check that the saved rows, request counts and tool results stay stable. Check the attachment and Control Panel buttons against both inner edges and the space between them on the device.

## v76 · Shared chat session

In `:oxidanium`, `ChatSession` owns the open thread, per-thread drafts and active generations. It selects history up to the active reply, switches reply versions and publishes updates to the owning thread and revision, including when a different thread is on screen. `MessageVersions` preserves the order and source IDs of a thread's revisions. Branching creates independent IDs for the copied messages and sources. `SavedWorkspace` is the value passed across the persistence boundary.

For a fresh remote send, the Android adapter resolves the selected provider and catalog model and records the protocol and external model ID. For a historical retry, `ChatRoute` checks those recorded fields against the candidate before the adapter looks up credentials or sends a request. `toolReplyRounds` tracks each submitted result by call and slot within its generation. A saved answer stays unconfirmed until a follow-up containing that result yields an observed response.

Android's `ConversationSession` supplies the exchange for each turn. `ChatGenerationRepository` and `AskUserGeneration.kt` build the wire requests, read the provider streams and present questions through the existing inbox. Android retains credential access, attachment resolution, SQLite writes and the Timeline receipt for each request. The headless fixture supplies synthetic exchanges and can drive the same session commands without an Android activity.

### Reproduce the v76 fixtures

Run the two commands from the repository root. On Windows, use `gradlew.bat` with each task and its filters on one line.

```sh
./gradlew :oxidanium:jvmTest \
  --tests "*ConcurrentChatSessionTest" \
  --tests "*ChatRouteTest" \
  --tests "*ToolReplyRoundsTest"

./gradlew :app:testReleaseUnitTest \
  --tests "*ChatSessionFlowTest.interleavedTurns" --tests "*ChatOwnerTest" --tests "*OwnerEndStorageTest" \
  --tests "*ChatProtocolRoutingTest" --tests "*MultiOwnerStoreTest" \
  --tests "*FastDraftSendTest" --tests "*DurableSendTest" --tests "*DraftAdmissionFailureTest" \
  --tests "*ThreadEditorIndexTest" --tests "*ThreadStorePublicationTest" --tests "*StaleThreadImportTest"
```

For the first save after a thread import, also run `:app:testReleaseUnitTest` with `--tests "*ColdThreadDraftTest"` and `--tests "*ThreadReplacementOrderTest"`. The cold fixtures start from the catalog exactly as the import transaction committed it, before the importing window saves again.

- Compare the headless `ConcurrentChatSessionTest` with the ordinary Release Compose entry point in `ChatSessionFlowTest.interleavedTurns`. Thread A submits the answer `Blue` and waits for the follow-up response. Thread B produces three revisions of one reply. Selection is held while a generation is active. Once the reply ends, selecting B's first revision and changing the current model still sends its retry to B's recorded route. Returning to the first revision keeps it selected when A finishes in the background.
- Clear the ViewModelStore while ordinary HTTP has already written its request and displayed partial text. The owning revision retains its text and a single local interruption. A simultaneous stream in another ViewModel can finish normally. Compare an explicit Stop, then reopen twice in the same process and check that the receipts and request count stay fixed.
- In two ordinary chat windows sharing a database, pause B after its tool result has been written and allow A to checkpoint. B retains its request, result receipt and final outcome. In a separate run, delete A through B’s sidebar before releasing A’s final text. Two reopens must still show B and leave A absent. The storage tests also repeat delayed callbacks after explicitly importing a new instance with the same thread ID.
- For three existing threads, send B and pause before its final frame. Complete C and then A from different windows. Release B and check its saved text, written request and single completion after reopening. Also start B from a window that still shows the earlier history order.
- Import T from Settings in a window whose sidebar still shows T after another window deleted it. Use the same thread and message IDs with different file bytes. Check the sidebar, T’s attachment, both threads’ drafts and their exported ZIPs after reopening. Deliver a late callback from the original T and verify that it cannot write to its replacement.
- Hold that window’s first save after import. Finish a new turn in T from a second window, save a draft, and export T. Release the first window and export a different thread. Check that T still has the new text, draft, source IDs and one completed request. With a cold import, a window editing only a draft must also preserve a peer’s most recent thread order.
- Run the ordinary Release checks `*ThreadDraftConflictTest`, `*PeerBackupDraftTest`, and `*ChatDraftWriteTest`. With two editors on T, keep one draft on disk and the conflicting text in its window, then autosave and export S. From Settings, merge a chat ZIP in the second window while the first has a pending draft. Verify the first window can copy the unsaved text, then reopen and check the committed draft and the imported thread.
- Send a multiline draft with an image while another window saves a competing edit in the same thread. The original input and preview stay in the composer, SQLite gains no turn, and the transport opens zero connections. Save and export a second thread. With uncontested input, double-tap Send, then keep typing or switch threads while the writer is paused. At the first connection the submitted pair must already exist in SQLite, and reopening must preserve the later draft. The failure fixture also rejects a revision inside the SQLite transaction and retries after removing the injected failure.
- In two windows of one thread, move the context start in one window and send from the stale composer in the other. Check refusal before admission, again after admission before opening HTTP, and while HTTP is obtaining its output stream. If a request was armed, keep that fact and check the scope again before handing bytes to the stream. A request already written keeps its original input. Reopening the window uses the new context. Also change a draft away and back in the peer, abandon a rejected first draft with New Chat, export another thread through the document picker, and try the pending Stop control while the local writer is paused.
- The Android fixture captures the five synthetic Responses HTTP requests and reads both threads' SQLite records. A's second request alone contains the tool result for slot 0. B's three requests each belong to a distinct reply revision. Check the request bodies, written slot lists and final selection as well as the displayed reply.
- `ChatRouteTest` covers valid, incomplete and changed historical routes. `ChatProtocolRoutingTest` exercises the Android adapter's protocol dispatch and credential checks, including selected and alternative replies restored from an archive. `ToolReplyRoundsTest` covers successive exchanges, result membership, display offsets, cancellation and the request limit.

These checks use synthetic providers and tool answers. Live provider compatibility, device process death and the signed upgrade remain separate device checks. The headless tests run on the Kotlin/JVM target. Other platform adapters need their own integration coverage.

## v77 · First read-only checkpoint

`ChatHistoryReader` in the public Oxidanium artifact lists persisted conversations, reads the current chat (including alternatives), and opens a recorded-turn reader for a particular thread. Its catalog order, selected revision IDs and per-thread event watermark are captured when opened. Later pages reuse the existing indexed turn reader and exclusive cursors. Request evidence distinguishes a local write, a locally enqueued WebSocket frame, an unconfirmed request, a local request, and a legacy write whose sequence is unknown. No network receipt is inferred.

Opening a reader captures selected slot IDs for the requested thread; it does not copy message bodies or load other conversations. An explicit current-chat read still loads that one conversation in full. Close a recorded reader when done. Android Timeline and the public reader share the branch ordinal index. A branch copy has its own source and turn IDs. Its `turn.event` is null until a local TURN is recorded. The current format stores no parent-thread or upstream-source mapping. A reread at an old watermark reports a retired source's original event as deleted immediately. The separate deletion event is returned once its sequence is within the watermark.

The headless consumer in `:tools:history-reader` compiles separately against the main Oxidanium JVM artifact. The Release acceptance test hosts it with the Android read adapter over the same synthetic SQLite store that ordinary chat wrote. It supplies no transport to the reader. Reproduce with `:app:testReleaseUnitTest --tests "*RecordedHistoryClientTest" --tests "*NormalRequestWatermarkTest" --tests "*ChatSessionFlowTest"`. The consumer is a test dependency of the app. No desktop storage driver or on-disk fixture format is introduced.

# Oxidanium tool lifecycle checkpoint

| Order | Checkpoint | Acceptance |
| --- | --- | --- |
| 1 | Extract the rules to common Kotlin. | A generation claims each call once. Only confirmed results with matching call identity and content can be credited to a write. Interrupted work has an unknown outcome. |
| 2 | Exercise normal chat with a synthetic HTTP peer. | Repeated proposals and duplicate form submissions open/execute once. Every distinct follow-up has its own request ID and exact set of previously submitted outputs. A failed write differs from a successful write with no response. |
| 3 | Reopen and test thread transfer. | Two cold reads preserve committed output and result status without running anything. A deleted revision can retain numeric references. Its tool answer stays deleted after transfer. |
| 4 | Freeze the development commit, reproduce the focused tests and check hosted Debug CI. | Use that SHA for the independent Windows and Android checks below. |

Ordinary chat creates a request before writing. On a confirmed local write the Android host appends a single `REQUEST_WRITTEN` child event. Its sequence is the first Timeline position that shows the write. The payload is empty for plain requests and lists only revision-local slots for confirmed tool results in that write. Call IDs and wire answers used for matching stay in memory. Provider acknowledgement remains a separate observation.

A locally accepted WebSocket frame has a separate `REQUEST_ENQUEUED` child. Its parent identifies the request and its optional slots refer to confirmed results in the exact frame for this reply version. A failed enqueue or a missing receipt after interruption leaves the request unconfirmed. The regular WebSocket model still uses one connection per generation and the app offers its interactive question tool on HTTP. Format 1 readers predating this event reject archives containing it.

For Responses HTTP and WebSocket, each observed terminal frame adds one format 1 `ENTITY_END` with `origin=PROVIDER` and the local request ID as its parent. A completed request can still lead to another tool round. Only the separate generation end closes the reply. An explicit `response.incomplete` uses the existing provider `INTERRUPTED` encoding and carries a recognized reason code in `subject`. The reader exposes it as `INCOMPLETE`. An early disconnect leaves the provider result unknown. Local cancellation, failed receipt commits and recovery never synthesize provider evidence.

Existing packages keep their original events. For older requests with a `TOOL_RESULTS_WRITTEN` child, its sequence supplies the write position. Older requests that only recorded the final written flag display an unknown write position. Packages containing `REQUEST_WRITTEN` need a reader that supports it. No SQLite schema migration is required.

## Inspector handoff

1. On Windows at the fixed commit, run `:oxidanium:jvmTest`, the ordinary `:app:testReleaseUnitTest --tests "*NormalRequestWatermarkTest" --tests "*NormalThreadToolDeliveryTest" --tests "*ThreadDispatchTerminalTest" --tests "*ThreadTimelineTest" --tests "*ThreadPackageTest" --tests "*NormalThreadChatTest" --tests "*ComposerPanelJourneyTest.attachmentAndControlPanelHaveSeparateTouchTargets*"`, and `:app:testDebugUnitTest --tests "*RecordedOutputJourneyTest"`. The ordinary fake HTTP peer checks actual serialized bodies, including the same first answer in each of two writes.
2. Use the project's existing signing procedure for the ordinary internal arm64 Release/R8. Verify its application ID, signing certificate and upgrade version before updating the spare Redmi over the previously signed app. Keep existing chats, branches and drafts. If the certificate or package differs, stop before installing.
3. For a physical process death, use the **separate**, Internet-free Timeline QA variant and its approved signature. Follow the [streaming tool force-stop procedure](timeline-foundation.md#streaming-tool-on-device-force-stop-check) with `sample-output` and `sample-output-hold`. The success control retains five rows and a single final result. The interrupted run retains four committed rows, an unknown outcome, no end time and no delivery. Reopen twice and confirm no new turn or execution appears. A force-stop in this dedicated fixture tests the Android lifecycle; distinct HTTP write membership is verified separately above.
4. Return the fixed SHA, variant, version code, certificate match, device, cold-read observations and exceptions. Keep production accounts and existing user content out of the fixture.

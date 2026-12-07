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

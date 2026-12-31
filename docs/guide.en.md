# Oxidane guide

[Back to the README](../README.md) · [简体中文](guide.md) · [Early builds (Chinese)](early-builds.md)

On Android 8.0 or later, try **Hydrion** without an API key. Send `Show me a Kotlin example` to see a reply stream in, copy the code, then tap **Regenerate reply**. Hydrion uses scripted examples in Chinese. Its on-device search demo also uses sample results. To get live answers, [connect a model](#connect-a-model).

[Chats and timeline](#chats-and-timeline) · [Stickers](#stickers) · [Image generation](#image-generation) · [Charts](#charts) · [Backup and migration](#backup-and-migration)

[Containers and workspaces](#containers-and-workspaces) · [Build and test](#build-and-test) · [Source map](#source-map) · [License and credits](#license-and-credits)

## Connect a model

### Use the DeepSeek preset

1. Open the sidebar in the upper left and go to **Settings → Chat models → DeepSeek**. If the preset is missing, clear the search field and tap **Add DeepSeek**.
2. Enter your API key. Enable the provider and the models you want, then tap **Save**.
3. Back in chat, expand the composer and tap the model name. Tap the name at the bottom of the panel to open the list, then choose a model under DeepSeek.

The preset uses `OpenAI Responses` at `https://api.deepseek.com`. Oxidane configures DeepSeek V4.1 Flash (`deepseek-flash`) for text and image input and DeepSeek V4 Pro (`deepseek-v4-pro`) for text. Both presets use a 1,000,000-token context window. Check which models and limits your account supports. To adjust the window, open **Edit model → Basic → Context window (tokens)**.

**API keys and custom header values stay in memory only.** If Android ends the app process, enter them again before your next online request. The selected provider receives the conversation history, images and other content included in each request.

### Add another provider

In **Settings → Chat models**, tap **+**. Enter a provider name, API protocol, base URL and API key. Under **Manage models**, add the model ID your account can use and give it a display name. Tap the check mark to confirm the model, then **Save** on the provider screen. The **Configure** and **Models** tabs share one draft.

| API protocol | Request | Endpoint |
| --- | --- | --- |
| `OpenAI Chat Completions` | HTTPS POST with a server-sent event stream | Compatible service at `/chat/completions` |
| `OpenAI Responses` | HTTPS POST with a server-sent event stream | Compatible service at `/responses` |
| `OpenAI Responses WebSocket` | One `response.create` per turn | Only `wss://api.openai.com/v1/responses` |

For OpenAI, use `https://api.openai.com/v1` as the base URL. Keep credentials, query strings and fragments out of HTTPS URLs. To use Chat Completions with DeepSeek, create a separate provider with the same DeepSeek URL and enter its API key separately.

In **Edit model**, use **Basic** for the model ID sent in requests, display name, icon, input and output types, and capabilities. Set reasoning levels and policies under **Reasoning**. **Advanced** covers JSON options, headers, per-request budgets and built-in tools. Images require a vision model with image input enabled in Oxidane. You can configure embedding models, but the app cannot run embedding requests yet.

Under **Settings → Default models**, enable **Remember a model per conversation** to use the conversation’s choice first, then the assistant’s default, then the global default. When the switch is off, changing models updates the current assistant’s default. Turn it back on to restore saved conversation choices.

Oxidane stores selections and parameters by provider ID and model ID together. When upgrading older settings, it resolves duplicate names once using the previous picker order.

### History, retries and usage

All three protocols use the active history saved on your device. For text-only WebSocket chats with an official OpenAI API key, Oxidane can reuse the last completed response ID and send only new input with `store: false`. This requires the same live connection, app window, conversation, configuration and previously sent history. After you switch conversations, background the app or lose the connection, your next send uses the active local history again.

If you stop a reply or disconnect, the text received so far stays in the chat. A retry uses the original provider, model and protocol. If that setup is unavailable, restore it or choose another model and send a new message.

Usage shows the provider’s total when available. Otherwise, Oxidane adds input and output tokens only when both counts are available. It lists cached and reasoning tokens separately when reported. The conversation profile shows input usage for the current request. A leading **≈** means a local estimate. Missing counts remain unknown after a model switch.

## Chats and timeline

Tap the composer to expand its tools. Dismissing the keyboard keeps your draft and attachments. Search titles in the sidebar, where you can also switch, pin, rename or delete chats. To search the messages in the open chat, choose **Find in conversation** from the upper-right menu.

- **Context** · Tap the title or avatar to open the conversation profile. Hold the title to inspect context usage. Choose **Start context here** from a message menu to set the starting point for future requests.
- **Appearance** · Under **Settings → Appearance**, choose **Solid** or **Glass**. Adjust user and assistant bubbles, borders and text separately for light and dark mode. The preview uses the same renderer as chat. Changes save automatically.

### Edit and branch

To explore a different direction, switch to the reply version you want to keep. Open **Reply actions → Branch from here**. The new conversation includes the history through that reply. Later messages stay in their respective conversations.

Choose **Edit message** under your own message to revise it in the composer. You can save the edit, **Save and resend**, or **Send in a new branch**. Assistant replies open in a separate editor. **Regenerate reply** keeps previous versions so you can switch between them.

<details>
<summary>Branch example · Two routes for one trip</summary>
<p align="center">
  <img src="showcase/03-branches.webp" width="480" alt="Two branches from the same conversation explore a coastal train ride and a sunset at the lighthouse.">
</p>
</details>

### Search the timeline

Swipe left in chat or choose **Timeline** from the upper-right menu. Tap a turn to expand its recorded steps. Hold and drag the rail on the left to navigate by time. The bottom bar shows the total number of turns in the conversation. During a search it also shows your position among the matches.

| Query | What it finds |
| --- | --- |
| `12` or `keyword:12` | Text containing 12 |
| `is:turn id:12` | Turn 12 |
| `is:item from:user type:text sunset` | Your text messages mentioning sunset |
| `is:event type:input` | User input events |
| `(sunset OR twilight) -beach` | Records containing sunset or twilight, excluding beach |

Tap the search field, then **Filters** to insert a condition. Spaces and `AND` require both conditions. Use `OR` for alternatives, parentheses to group conditions and a leading `-` to exclude a match. Timeline searches only the current conversation. Invalid syntax or a request for `thread:all` shows an error.

<details>
<summary>Timeline example · Find turn 12</summary>
<p align="center">
  <img src="showcase/02-timeline.webp" width="480" alt="Turn 12 in a conversation about when to leave for sunset at the lighthouse.">
</p>
</details>

### Edit a reply in the timeline

1. In an unarchived chat, wait for the reply to finish. Open **Timeline**, choose **Edit context** from the upper-right menu and select a completed text reply from the assistant.
2. Long-press the original text, select a passage and tap **Use selected text**, or tap **Use entire reply**. Replies with tool calls can only be replaced in full. The calls and results stay together in the original version.
3. Enter your replacement and tap **Preview new version** to review the whole reply. **Keep editing** retains your replacement. **Choose another passage** clears it.
4. Tap **Save as new version** to select the new local version in chat. To switch back to the previous selection, tap **Undo this edit** before leaving the panel. Both versions remain available in chat.

Previewing, saving and undoing an edit never send a message, contact a model or run tools. Your next message may include the selected version as context.

## Stickers

1. Expand the composer and open **Stickers** in the emoji panel. Choose **Add images** for local files. For **Import from Telegram**, choose a provider in **Sticker settings** first. Lookups send the pack name to that service. Previews and downloads use its file IDs.
2. Tap a sticker to add it to **Staging** for this chat. Tap again to remove it. For a batch, tap **Multi-select**, then hold and drag. Start on a staged sticker to remove others already staged, or on an unstaged one to add others. Drag back to undo. Outside multi-select, hold to preview and keep holding for captions, favorites and the option to save the original.
3. In **Staging**, tap **Multi-select**, select stickers and tap **Enable** to preview the sheets. **Auto** places up to 16 stickers per page, so 32 make two 4×4 sheets. You can choose grids from 1×1 through 5×5. Each code starts with a pack number and ends with the sticker’s original position in that pack. Gaps are expected.
4. To keep a copy, tap **Export atlas** before registration. Review the sheets and tap **Register**. You can register all pages together. Tap a registered sticker to insert it in your draft. You can still remove individual stickers before sending.

**Your next message to an online model shares this chat’s registered sheets, code table and captions.** Choose a model that accepts text and images. Later requests can resend those sheets as part of the history, even when you only type text. Switching providers may share them with the new service. Staging, previewing and exporting alone send nothing to a model.

Editing a caption affects every chat where that sticker is registered. Each chat shares the new caption on its next send. Earlier captions may remain in the active history. To stop sharing a sheet, exit multi-select in **Staging**, tap the sheet icon in the upper-right corner of any sticker on that page, then tap **Unregister**. The local sheet and past messages remain. You cannot retract data already sent.

The atlas ZIP contains a PNG for each sheet and an `atlas.json` file with the codes, pack names, emoji and captions for each page. The sheets use still previews. The ZIP omits the original sticker files. TGS stickers display a static cover in the app. Save individual originals from the library or use a [sticker library backup](#backup-and-migration) to move the whole collection.

<details>
<summary>Sticker example · A seal with a camera</summary>
<p align="center">
  <img src="showcase/04-stickers-campaign.webp" width="480" alt="A seal in a yellow hat holding a camera, an example of a sticker you can register for a chat.">
</p>
</details>

## Image generation

1. Open **Settings → Image generation models** and add a provider. For online generation, use `OpenAI Images` with the base URL `https://api.openai.com/v1`. Enter your API key, add a model ID supported by the app and your account, such as `gpt-image-1.5`, and save.
2. In an empty chat, open the upper-right menu and choose **Create an image**. Tap the model name in the composer to select the model, image count and size. Send a text prompt.

Online generation uses only the [official OpenAI image generation endpoint](https://developers.openai.com/api/reference/resources/images/methods/generate/). The app accepts nonblank text prompts of 1 to 32,000 characters and up to four images per request, subject to the model budget. Image editing and reference images are unavailable.

Use the default template unless you need custom JSON. Preview the request body and keep the literal `{{prompt}}` placeholder and the selected model ID. Online requests support `model`, `prompt`, `n`, `size` and `quality`.

**Image mode and the image tool in local chat share the same image provider.** With an online image provider selected, your image prompt goes to that service even when Hydrion handles the text reply. For sample images, select **On-device image models**. A custom simulator can use the `local` protocol with a blank base URL.

Oxidane saves returned PNGs in private app storage. History previews, copying, export and vision input all use that file. Stopping a request closes the client connection. The service may still finish work it has received. A manual retry uses the original image model.

## Charts

Ask the assistant to return a fenced code block labeled `chart`. This example plots two scatter series with independent X and Y coordinates.

````text
```chart
{
  "style": "scatter",
  "title": "Herb garden",
  "x_axis": {"title": "Hours"},
  "y_axis": {"title": "Height"},
  "series": [
    {"name": "Mint", "points": [{"x": 1, "y": 4}, {"x": 3, "y": 7}, {"x": 10, "y": 5}]},
    {"name": "Shiso", "points": [{"x": 2, "y": 3}, {"x": 9, "y": 6}]}
  ]
}
```
````

Line (`line`) and bar (`bar`) charts also accept numeric points. Alternatively, put shared categories or numbers in `x_axis.data` and give each series a `values` array of the same length. Set a series color with `color` in `#RRGGBB` format.

Each chart allows up to eight series of 256 points each. A reply can render up to eight charts with 1,024 points in total. When the reply finishes, choose **View table** or **Export CSV**. Incomplete, invalid or oversized charts remain available as source text.

## Backup and migration

**All of these ZIP archives are unencrypted.** Store them somewhere you trust. Choose the format based on what you need to keep.

| Goal | What to do |
| --- | --- |
| Keep one conversation with its timeline | In a saved chat, choose **Export current thread** from the upper-right menu. The archive includes events and attachments. In **Settings → Local chat backup**, choose **Import thread**. An existing thread with the same ID stays untouched. |
| Move several conversations | In **Settings → Local chat backup**, choose **Chat ZIP** to export, preview or import chats, drafts, readable attachments and generated images. Import adds new chats only. A matching ID, conflicting draft or active reply stops the import. |
| Keep app settings | **Application backup** also includes assistants, their prompts, model identities, defaults, per-chat model choices and message appearance. For the current SQLite store, you can only export and preview this backup. |
| Move your sticker library | Go to **Settings → Local chat backup**. On the **Data backup** page, tap **Sticker library backup → Export sticker library** and choose where to save the ZIP. It preserves pack names and IDs, originals (including animations), covers, assigned codes, favorites and captions. |

Chat ZIP and application backups allow up to 32 MiB per media file and 256 MiB of media in total. Both leave out the full timeline, credentials and workspaces. Reconfigure custom endpoints, request templates and advanced request options separately.

### Restore your sticker library

A sticker library backup holds up to 4,096 stickers and 256 MiB of originals and covers combined. Atlas ZIPs and exports of original files cannot restore the library.

1. On the destination device, open **Sticker library backup**, tap **Preview sticker backup** and choose the ZIP you exported. Check the counts for packs, stickers, favorites and stickers with captions. The preview lists up to three packs. Use **Pack ID** to tell packs with the same name apart.
2. Tap **Confirm and add stickers** to add only new stickers. Canceling the preview imports nothing. If any sticker or code conflicts with a local record, the entire import stops and your library stays unchanged.
3. Select the restored stickers and register the sheets in each chat where you want to use them. The backup excludes per-chat staging lists, sheet registrations and service settings.

When upgrading from the older numbering scheme, historical previews remain visible. Recreate the sheets using pack positions and register them again. Remove old stickers from drafts and select the registered copies again, even if their codes match.

## Containers and workspaces

Go to **Settings → Containers and environments → Register container**, then choose **New environment**. You can register one container. Each environment created in the app gets a private workspace. Select **Use in this chat** to associate it with a conversation or **Detach from this chat** to remove the association. The working directory must be `/workspace` or a directory beneath it.

**Check runtime** checks the PRoot launcher and loader, device architecture, trusted image installation record, root filesystem and working directory. Registering an image fingerprint does not install the image. A successful launcher check leaves guest execution untested.

The developer APIs plan commands, preserve each argument separately and mount only the registered workspace. Commands do not inherit host environment variables. Cancellation and exit-code lookup require a handle to a direct child of the same process instance. Execution still requires a compatible loader, trusted root filesystem and process implementation. **PRoot runs with the app’s permissions and cannot safely isolate untrusted code.**

## Build and test

Use JDK 17. Install the Android SDK packages `platforms;android-37.2`, `build-tools;37.0.0`, `platform-tools` (includes `adb`) and `ndk;28.2.13676358`. Linux file project tests use `cc` to compile the same C source for the host JVM. The project uses Gradle Wrapper 9.8.1, Android Gradle Plugin 9.4.1, Kotlin 2.5.0 and Compose Compiler 2.5.0. The minimum Android version is 8.0 (API 26).

From the repository root, run the same tests and builds as CI.

```sh
./gradlew :oxidanium:jvmTest :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

In Windows PowerShell, replace `./gradlew` with `.\gradlew.bat`. The debug build and signed internal builds share the package name `io.hydrion.hub.timeline.dev`. Use a test device or emulator without Oxidane installed. Updating an existing installation requires a matching signature and a version code at least as high as the installed one. If the builds conflict, use a separate emulator. Uninstalling removes local data.

Connect a device or start an emulator. The first command installs the debug app. The second runs the device tests.

```sh
adb install app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:connectedDebugAndroidTest
```

The [Android Debug APK workflow](../.github/workflows/android-debug.yml) runs on branch pushes, pull requests and manual dispatch. It uses Ubuntu 24.04, JDK 17 and read-only repository permissions. It runs shared JVM tests and debug unit tests, then builds the app and instrumentation APKs. It does not run device tests or upload APKs.

## Source map

The Android entry point is [MainActivity.kt](../app/src/main/java/io/hydrion/hub/MainActivity.kt). The source namespace remains `io.hydrion.hub`.

| Location | Responsibilities |
| --- | --- |
| [ui](../app/src/main/java/io/hydrion/hub/ui) | Conversation pages, keyboard handling and window insets. See `chrome`, `sidebar`, `profile` and `theme` for the header, sidebar, profile and theming. |
| [ui/composer](../app/src/main/java/io/hydrion/hub/ui/composer) and [ui/messages](../app/src/main/java/io/hydrion/hub/ui/messages) | Input, attachments, tools, send and stop controls. Messages use stable IDs and render Markdown, recorded reasoning and tool steps, and image results. |
| [ui/stickers](../app/src/main/java/io/hydrion/hub/ui/stickers) and [stickers](../app/src/main/java/io/hydrion/hub/stickers) | Emoji panel, drag selection, local sticker storage, sheets and sticker references in messages. |
| [model](../app/src/main/java/io/hydrion/hub/model) | `ConversationSession` manages chat state. `ChatGenerationRepository` routes requests to the local demo or an online transport. `ThreadChatStore` persists conversations in SQLite. |
| [timeline](../app/src/main/java/io/hydrion/hub/timeline) | Timeline events, snapshot reads, query syntax and turn cards. |
| [provider](../app/src/main/java/io/hydrion/hub/provider) | Model catalog, provider settings, input and output capabilities, protocols and request templates. |
| [runtime](../app/src/main/java/io/hydrion/hub/runtime) and [localtools](../app/src/main/java/io/hydrion/hub/localtools) | PRoot environments, workspaces and on-device tools. |
| [Oxidanium](../oxidanium/src/commonMain) | Shared Kotlin logic for concurrent conversations, reply versions, retry checks, event headers, snapshot pagination, streaming and interruption recovery. It also coordinates tool-call ownership and verifies writes. |

Run the shared tests separately with `./gradlew :oxidanium:jvmTest`. For module boundaries and verification steps, see the [Oxidanium separation plan](oxidanium-separation.md) and [tool lifecycle checks](oxidanium-tool-checkpoint.md).

Before adding or replacing a component, check its official documentation, upstream implementation, version compatibility and license terms for Apache-2.0 distribution. Prefer official Jetpack Compose Material 3 components and follow Material 3 Expressive. If a capability is missing, evaluate established libraries before implementing it. Check rendering, layout, gestures and accessibility in the actual screen. Use AGPL projects only as references for interaction and appearance.

## License and credits

Oxidane uses the [Apache License 2.0](../LICENSE). The model editor and message appearance screens draw on [Kelivo](https://github.com/Chevey339/kelivo) for their organization. Oxidane implements them in Kotlin and Jetpack Compose. The DeepSeek whale icon comes from [Lobe Icons](https://github.com/lobehub/lobe-icons). Its [MIT license](../app/src/main/assets/lobe-icons-LICENSE.txt) ships with the app.

See [app assets](../app/src/main/assets) for licenses covering other icons, emoji data, CommonMark, Vico and additional components. See [rich text assets](../app/src/main/assets/rich) for MathJax and Mermaid sources, licenses and third-party notices.

<p align="center">
  <img src="docs/showcase/01-conversation.webp" width="760" alt="Oxidane — An open-source multi-agent harness built for a multi-model world. A concept chat shows the draft “@GitHub So, what is Oxidane?”">
</p>

<h1 align="center">Oxidane</h1>

<p align="center">
  <a href="#quick-start">Quick start</a> &nbsp;·&nbsp;
  <a href="docs/guide.en.md">Guide</a> &nbsp;·&nbsp;
  <a href="README.zh-CN.md">简体中文</a>
</p>

Oxidane is an open-source AI chat app for Android. Switch models mid-conversation, or branch from a reply to get a second opinion without changing the original chat.

<sub>The cover uses an example model and connection status. GitHub mentions and agent delegation aren’t available yet.</sub>

## Quick start

**Install a debug build.** Set up JDK 17 and the [Android SDK](docs/guide.en.md#build-and-test). Connect an Android 8.0+ emulator or test device without Oxidane installed and run this command from the repository root.

```sh
./gradlew :app:installDebug
```

**Try it without a key.** Send `Show me a Kotlin example` to Hydrion. It streams a simulated reply on your device. Swipe left to open the timeline and tap the first turn to see its steps.

**Bring your own model.** In **Settings → Chat models**, [configure a provider](docs/guide.en.md#connect-a-model). Tap the model name in the composer to switch. API keys stay in memory until the app process ends.

> The selected provider receives the context for each request. Switching providers can also share [registered sticker sheets, codes and captions](docs/guide.en.md#stickers) with the new service.

## Explore a conversation

- **[Timeline](docs/guide.en.md#search-the-timeline)** — Search for `12` to find it in the text, or `is:turn id:12` to jump to turn 12.
- **[Replies and branches](docs/guide.en.md#edit-and-branch)** — Pick a version of an answer, open its menu and choose **Branch from here**.
- **[Stickers](docs/guide.en.md#stickers)** — Choose which stickers a vision model can use in this chat. Preview the sheet before you register it.

[Images](docs/guide.en.md#image-generation) · [Charts and CSV](docs/guide.en.md#charts) · [Backups](docs/guide.en.md#backup-and-migration)

---

Built with Kotlin and Jetpack Compose.

[Source](docs/guide.en.md#source-map) · [Build](docs/guide.en.md#build-and-test) · [Apache 2.0](LICENSE) · [Credits](docs/guide.en.md#license-and-credits)

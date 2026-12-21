<p align="center">
  <img src="docs/showcase/01-conversation.webp" width="760" alt="Oxidane 为多模型协作而设计。概念界面的输入框中写着「@GitHub So, what is Oxidane?」。">
</p>

<h1 align="center">Oxidane</h1>

<p align="center">
  <a href="#快速开始">快速开始</a> &nbsp;·&nbsp;
  <a href="docs/guide.md">使用指南</a> &nbsp;·&nbsp;
  <a href="README.md">English</a>
</p>

Oxidane 是一款开源的 Android 多模型聊天应用。你可以在同一段对话中切换模型，也可以从任意一条回复创建分支，换个模型接着问，保留原来的对话。

<sub>封面中的模型和连接状态为示例。当前版本暂不支持通过 @ 调用 GitHub 或向其他智能体分派任务。</sub>

## 快速开始

**安装调试版。** 准备 JDK 17 和 [Android SDK](docs/guide.md#构建与测试)。连接未安装 Oxidane 的测试机或模拟器（Android 8.0 及以上），在仓库根目录运行以下命令。

```sh
./gradlew :app:installDebug
```

**无需密钥，先聊一轮。** 新建会话，使用内置的 Hydrion 发送「写一段 Kotlin 代码」。你会看到本机模拟的流式回复。向左滑到时间轴，点开第一轮，查看这次回复的步骤。

**接入在线模型。** 打开「设置 → 聊天模型」，[配置供应商](docs/guide.md#连接在线模型)，再点输入框里的模型名切换。API Key 只在当前应用进程中保留。

> 发送消息时，所选服务会收到本次请求的上下文。更换供应商后，新服务也可能收到[已登记的贴纸图册、编号表和注释](docs/guide.md#贴纸与图册)。

## 接着聊

- **[时间轴](docs/guide.md#搜索时间轴)**　搜 `12` 查找正文中的数字，搜 `is:turn id:12` 直接定位第 12 轮。
- **[回复与分支](docs/guide.md#编辑与分支)**　选中想保留的回复版本，打开它的菜单，点「创建分支」。
- **[贴纸图册](docs/guide.md#贴纸与图册)**　为当前会话挑选贴纸，预览并登记图册后，就能与支持图片输入的模型共用。

[生成图片](docs/guide.md#生成图片) · [图表与 CSV](docs/guide.md#消息图表) · [备份与迁移](docs/guide.md#备份与迁移)

---

使用 Kotlin 和 Jetpack Compose 开发。

[源码](docs/guide.md#开发与源码) · [构建](docs/guide.md#构建与测试) · [Apache 2.0](LICENSE) · [致谢](docs/guide.md#许可与致谢)

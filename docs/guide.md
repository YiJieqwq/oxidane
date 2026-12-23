# 使用与开发指南

[返回首页](../README.zh-CN.md) · [English](guide.en.md) · [早期版本记录](early-builds.md)

Oxidane 支持 Android 8.0 及以上。第一次打开时，可以直接用本机 Hydrion 发送「写一段 Kotlin 代码」，试试流式回复、代码块和重新生成。内置模型按示例生成内容，本机搜索也只返回模拟记录。要向在线模型提问，请先配置供应商。

[连接在线模型](#连接在线模型) · [对话与时间轴](#对话与时间轴) · [贴纸与图册](#贴纸与图册) · [生成图片](#生成图片) · [消息图表](#消息图表)

[备份与迁移](#备份与迁移) · [容器与工作区](#容器与工作区) · [构建与测试](#构建与测试) · [开发与源码](#开发与源码) · [许可与致谢](#许可与致谢)

## 连接在线模型

### 使用 DeepSeek 预设

1. 从左上角打开侧栏，进入「设置 → 聊天模型 → DeepSeek」。如果没有看到它，清空搜索后点「添加 DeepSeek」。
2. 填入 API Key，确认供应商和需要的模型已启用，点「保存」。
3. 回到聊天，展开输入框，点模型名称。再点面板底部的模型名打开列表，选择 DeepSeek 下的模型。

预设使用 `OpenAI Responses`，服务地址为 `https://api.deepseek.com`。应用为 DeepSeek V4.1 Flash（`deepseek-flash`）开启了文字和图片输入，为 DeepSeek V4 Pro（`deepseek-v4-pro`）开启了文字输入。两者预设的上下文窗口均为 1,000,000 tokens，可在「编辑模型 → 基础 → 上下文窗口（tokens）」修改。请根据账号可调用的模型和服务限制调整。

**API Key 和自定义请求头的值只在当前应用进程中保留。** 进程退出后，再次使用在线服务需要重新填写。在线请求会将有效对话内容及本次使用的图片等数据发给所选服务。

### 连接其他服务

在「设置 → 聊天模型」点右上角加号，填写供应商名称、API 协议、Base URL 和 API Key。点「管理模型」添加账号可用的模型 ID 和显示名。在模型编辑页点勾确认后，回到供应商页点「保存」。「配置」和「模型」两页共用这份草稿。

| API 协议 | 传输方式 | 地址要求 |
| --- | --- | --- |
| `OpenAI Chat Completions` | HTTPS POST 至 `/chat/completions`，以 SSE 接收 | 支持该协议的 HTTPS 服务 |
| `OpenAI Responses` | HTTPS POST 至 `/responses`，以 SSE 接收 | 支持该协议的 HTTPS 服务 |
| `OpenAI Responses WebSocket` | 每轮发送一次 `response.create` | 仅限 OpenAI 官方 `wss://api.openai.com/v1/responses` |

OpenAI 的 Base URL 可填 `https://api.openai.com/v1`。HTTPS 地址中不要放凭据、查询参数或片段。若要通过 Chat Completions 使用 DeepSeek，可另建供应商，填入同一个 DeepSeek 地址，在新供应商下单独填写密钥。

「编辑模型」中的「基础」用于设置请求 ID、显示名、图标、输入输出类型和能力。「推理」管理档位和策略。「高级」管理 JSON 选项、请求头、单次请求预算和内置工具。图片输入需要模型支持视觉，并在应用中勾选相应能力。Embedding 模型目前仅供配置。

在「设置 → 默认模型」开启「每个会话单独使用模型」时，优先使用会话指定的模型，其次是助手的默认模型，最后是全局默认值。关闭后，聊天里选模型会更新当前助手的默认值。重新开启即可恢复各会话原来的选择。

模型选择和参数按供应商 ID 与模型 ID 一起保存。旧配置升级时，同名模型按旧选择器顺序匹配一次。

### 历史、重试和用量

三种协议都以本机保存的有效历史为基础。使用 OpenAI 官方 API Key 进行 WebSocket 纯文字聊天时，如果窗口、会话、配置及已发送的历史前缀一致，应用可在原连接上用上一条已完成回复的 ID 续接，只发新增输入，并设置 `store: false`。切换会话、进入后台或断线后，下次主动发送会重新使用本机有效历史。

停止或断线会保留已收到的内容。手动重试沿用原供应商、模型和协议。原配置不可用时，先恢复配置，或选择其他模型另发一条消息。

用量记录优先采用服务报告的总数。只有输入、输出计数都齐全时，才用两者之和补全总数。缓存和推理计数按服务返回值单列。资料页的上下文占用看当前请求的输入量，有本机估算时以「≈」标记，无法确认时显示未知。换模型后不会拿旧模型的用量填补缺项。

## 对话与时间轴

点输入框展开工具栏。收起键盘后，草稿中的文字和附件会保留。侧栏可以搜索标题、切换、置顶、重命名或删除会话。要查当前聊天的正文，打开右上角菜单，选「查找聊天内容」。

- **上下文**　点聊天标题或头像进入会话资料页，长按标题可查看上下文。在消息菜单选「从此处开始上下文」，可为后续请求设定起点。
- **外观**　在「设置 → 外观」选择纯色或玻璃，分别调整浅色、深色下用户和助手的气泡、边框和文字。预览与会话使用同一套渲染，改动会自动保存。

### 编辑与分支

想从某条回答接着聊另一个方案，先切到要保留的回复版本，在该条消息的菜单里点「创建分支」。新分支保留到这条回复为止的对话，之后的消息分别留在各自的会话中。

要换个问法，点自己消息下的「编辑消息」，在底部输入框修改，可仅保存、保存并重发或在新分支中发送。助手回复使用独立编辑面板。「重新生成回复」会保留原回复，可在多个版本之间切换。

<details>
<summary>查看分支示例 · 同一趟旅行，两条路线</summary>
<p align="center">
  <img src="showcase/03-branches.webp" width="480" alt="从同一条回复创建两个分支，一条讨论沿海小火车，另一条讨论去灯塔看日落。">
</p>
</details>

### 搜索时间轴

在聊天页向左滑，或从右上角菜单进入「时间轴」。点轮次卡片展开已记录的步骤，按住左侧轴线可以按时间定位。底栏显示整段会话的轮次数，搜索时另显示当前命中位置与命中总数。

| 输入 | 用途 |
| --- | --- |
| `12` 或 `keyword:12` | 搜索包含 12 的正文 |
| `is:turn id:12` | 定位第 12 轮 |
| `is:item from:user type:text 日落` | 查找自己提到「日落」的文字 |
| `is:event type:input` | 查找用户输入事件 |
| `(日落 OR 晚霞) -海边` | 查找含任一关键词且不含「海边」的记录 |

焦点进入搜索框后，点「筛选」可插入条件。空格或 `AND` 表示同时满足，`OR` 表示任选，括号可分组，前缀 `-` 用于排除。这里仅搜索当前会话。语法错误或指定 `thread:all` 时，界面会提示原因。

<details>
<summary>查看时间轴示例 · 找回第 12 轮</summary>
<p align="center">
  <img src="showcase/02-timeline.webp" width="480" alt="时间轴定位到第 12 轮，问题是「几点出发，能赶上灯塔的日落？」。">
</p>
</details>

## 贴纸与图册

1. 展开聊天输入框，打开表情面板的「贴纸」页。可添加本地图片，或在「贴纸设置」选好服务后从 Telegram 导入。查询包名、预览和下载会向所选服务发送包名或相应文件 ID。
2. 点一张贴纸加入本会话的「暂存区」，再点一次移出。需要批量操作时先点「多选」，按住滑选。起手那张的暂存状态决定本次加入或移出，途中只选同状态的贴纸。普通长按可以预览，继续按住可编辑注释、收藏或保存原件。
3. 在「暂存区」点「多选」，选好后点「启用」进入图册预览。自动排版每页最多 16 张，32 张会排成两页 4×4。也可手动选 1×1 至 5×5。区码对应贴纸包，位码沿用包内编号，允许跳号。
4. 如需留存图册，请在登记前点「导出图册」。核对内容后点「登记」，多页时可一次登记全部页。点已登记的贴纸即可放进草稿，发送前仍可逐张移除。

**登记后，下次向在线模型发送消息时会一并分享图册、编号表和注释。** 请选用支持文字和图片输入的模型。图册按会话登记。后续请求即使只输入文字，也可能随历史重发图册。切换供应商后，新服务也可能收到这些内容。只暂存、预览或导出图册不会向模型发送内容。

更新一张贴纸的注释后，所有登记了它的会话都会在下次发送时分享新注释，原注释可能仍在有效历史中。要停止分享一页图册，先在「暂存区」退出多选，点这页任一贴纸右上角的图册图标，再点「取消登记」。本地图册和历史消息保留，已经发出的内容无法撤回。

导出的 ZIP 包含每页图册的 PNG 和一份 `atlas.json`，按页记录编号、包名、表情符号和注释。图册使用静态预览图。需要原文件时请从贴纸库另存，TGS 在应用中只显示静态封面。

<details>
<summary>查看贴纸示例 · 带相机的小海豹</summary>
<p align="center">
  <img src="showcase/04-stickers-campaign.webp" width="480" alt="一只戴黄帽的小海豹举着相机，展示可在会话中与模型共用的贴纸。">
</p>
</details>

## 生成图片

1. 在「设置 → 图像生成模型」添加供应商。在线生成使用 `OpenAI Images`，Base URL 填 `https://api.openai.com/v1`。填写 API Key，添加账号可用且应用支持的模型 ID，例如 `gpt-image-1.5`，保存配置。
2. 在空白会话的右上角菜单选「生成图片」。点输入框里的模型名称打开配置，选择模型、张数和尺寸，再发送文字提示。

在线入口只连接 [OpenAI 官方图像生成接口](https://developers.openai.com/api/reference/resources/images/methods/generate/)，支持文生图。应用接受 1 至 32,000 个字符的非空白提示词，每次最多 4 张，还受模型预算限制。图像编辑和参考图生成尚未接入。

建议保留默认模板。自定义 JSON 可先预览请求体，须原样使用 `{{prompt}}` 和所选模型 ID。在线请求支持 `model`、`prompt`、`n`、`size` 和 `quality`。

生成图片模式和本机聊天中启用的生图操作共用图像供应商。即使文字回复使用本机模型，选择在线生图服务后，图片提示词仍会发给该服务。返回的 PNG 保存在应用私有目录，历史预览、复制、导出和聊天视觉输入使用同一份文件。中止会关闭客户端连接，服务端可能继续处理已送达的请求。手动重试沿用原图像模型。

只想看示例图，可选「本机图片模型」。自建本地模拟供应商可使用 `local` 协议并留空服务地址。

## 消息图表

请助手返回标记为 `chart` 的代码块。下面的示例会绘制两组散点，每个点使用自己的 X、Y 坐标。

````text
```chart
{
  "style": "scatter",
  "title": "花园观测",
  "x_axis": {"title": "小时"},
  "y_axis": {"title": "高度"},
  "series": [
    {"name": "薄荷", "points": [{"x": 1, "y": 4}, {"x": 3, "y": 7}, {"x": 10, "y": 5}]},
    {"name": "紫苏", "points": [{"x": 2, "y": 3}, {"x": 9, "y": 6}]}
  ]
}
```
````

折线图 `line` 和柱状图 `bar` 也可用数值坐标点，或在 `x_axis.data` 提供共享类目或数值，再给每个系列配置等长的 `values` 数组。系列可用 `color` 指定 `#RRGGBB` 颜色。

单图最多 8 个系列，每个系列最多 256 个点。单条回复最多渲染 8 张图、共 1,024 个点。回复完成后可切换「查看表格」或导出 CSV。未闭合、格式无效或超限的图表保留源码，方便复制修改。

## 备份与迁移

**以下 ZIP 均未加密。** 请将文件保存在可信位置。导入前先确认需要保留的是会话事件、聊天内容还是应用配置。

| 用途 | 操作和范围 |
| --- | --- |
| 保留某段会话的时间轴 | 在已保存的聊天右上角选「导出当前会话」，包含时间轴事件和附件。在「设置 → 数据备份 → 导入会话」添加，同 ID 会话不会被覆盖。 |
| 迁移多段聊天 | 在「设置 → 数据备份」选择「聊天 ZIP」，可导出、预览和确认导入会话、草稿、可读取的附件及生成图片。仅添加新会话，有 ID 或草稿冲突时会停止导入。 |
| 留存应用配置 | 「应用备份」还包含助手、人格、模型标识、默认选择和消息外观。当前 SQLite 版本仅支持导出和预览应用备份。 |

聊天 ZIP 和应用备份的单个媒体文件上限为 32 MiB，媒体合计上限为 256 MiB。两者均不含完整时间轴、凭据或工作区。自定义服务地址、请求模板和高级请求参数需要另行配置。

上述备份无法完整恢复贴纸库、收藏和本地图册登记，图册 ZIP 也不含贴纸原件。从早期图册升级到包内位码规则时，历史消息中的预览保留，旧图册需要重新配置。即使新旧编号相同，也要从草稿移除旧贴纸，再点选已登记的贴纸。

## 容器与工作区

在「设置 → 容器与环境」点「登记容器」，再点「新建环境」。当前最多登记一个容器。通过界面新建的环境各有一个应用私有工作区。点「在当前会话使用」保存环境关联，也可解除绑定。工作目录须为 `/workspace` 或其子目录。

「检查运行条件」会核对 PRoot 启动器、加载器、设备架构、受信任镜像的安装记录、根文件系统和工作目录。登记摘要不会安装镜像。即使启动器响应，仍不能据此认定容器内程序已运行。

开发端已有命令规划和进程生命周期接口。规划时逐项保存参数，只挂载登记的工作区，不继承宿主环境变量。取消与读取退出码只接受对应实例持有的直接子进程句柄。完整执行还依赖匹配设备的加载器、受信任的 rootfs 和进程实现。PRoot 使用宿主应用的权限，不能为不受信任的代码提供安全隔离。

## 构建与测试

使用 JDK 17，安装 Android SDK 的 `platforms;android-37.2`、`build-tools;37.0.0`、`platform-tools`（含 `adb`）和 `ndk;28.2.13676358`。Linux 上的文件项目单元测试通过 `cc` 编译同一份 C 源码。仓库使用 Gradle Wrapper 9.8.1、Android Gradle Plugin 9.4.1 和 Kotlin / Compose Compiler 2.5.0。最低系统为 Android 8.0（API 26）。

在仓库根目录运行与 CI 相同的测试和构建任务。

```sh
./gradlew :oxidanium:jvmTest :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

Windows PowerShell 请将 `./gradlew` 换成 `.\gradlew.bat`。调试版与签名内测版共用包名 `io.hydrion.hub.timeline.dev`。首次安装请用没有该应用的测试设备或模拟器。覆盖安装要求签名匹配且版本号不降级。若发生冲突，请换用独立模拟器，卸载原应用会丢失本地数据。

连接测试设备后，安装调试版、运行设备测试可分别执行以下命令。

```sh
adb install app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:connectedDebugAndroidTest
```

[Android Debug APK 工作流](../.github/workflows/android-debug.yml) 在分支推送、拉取请求或手动触发时运行，使用 Ubuntu 24.04、JDK 17 和只读仓库权限。它运行共享模块 JVM 测试和应用调试单元测试，构建应用与仪器测试 APK。当前工作流没有设备测试或上传 APK 的步骤。

## 开发与源码

Android 入口为 [MainActivity.kt](../app/src/main/java/io/hydrion/hub/MainActivity.kt)。项目沿用 `io.hydrion.hub` 源码命名空间。

| 位置 | 职责 |
| --- | --- |
| [ui](../app/src/main/java/io/hydrion/hub/ui) | 组装会话页面、输入法和窗口边距。顶栏、侧栏、资料页和主题分别在 `chrome`、`sidebar`、`profile` 和 `theme`。 |
| [ui/composer](../app/src/main/java/io/hydrion/hub/ui/composer) 和 [ui/messages](../app/src/main/java/io/hydrion/hub/ui/messages) | 输入、附件、工具、发送与停止，按稳定 ID 展示消息、Markdown、思考与工具记录、图片结果。 |
| [ui/stickers](../app/src/main/java/io/hydrion/hub/ui/stickers) 和 [stickers](../app/src/main/java/io/hydrion/hub/stickers) | 表情面板和滑选，本地贴纸、图册及消息中的贴纸引用。 |
| [model](../app/src/main/java/io/hydrion/hub/model) | `ConversationSession` 管理会话状态，`ChatGenerationRepository` 选择本机模拟或在线传输，`ThreadChatStore` 读写 SQLite 会话。 |
| [timeline](../app/src/main/java/io/hydrion/hub/timeline) | 时间轴事件、快照读取、查询语法和轮次卡片。 |
| [provider](../app/src/main/java/io/hydrion/hub/provider) | 模型目录、供应商设置、输入输出能力、协议和请求模板。 |
| [runtime](../app/src/main/java/io/hydrion/hub/runtime) 和 [localtools](../app/src/main/java/io/hydrion/hub/localtools) | PRoot 环境与工作区、应用本地工具。 |
| [Oxidanium](../oxidanium/src/commonMain) | 跨平台 Kotlin 逻辑，负责并发会话调度、回复版本选择、重试检查、事件头和快照分页、流式生成与中断恢复、工具调用认领及写入结果核对。 |

共享模块可单独运行 `./gradlew :oxidanium:jvmTest`。模块边界与验收步骤见 [Oxidanium 拆分计划](oxidanium-separation.md) 和 [工具生命周期核查](oxidanium-tool-checkpoint.md)。

新增或替换组件前，先查官方文档与上游源码，确认现有依赖版本支持所用 API，许可允许随 Apache-2.0 项目分发。界面优先采用 Jetpack Compose 官方 Material 3 组件，遵循 Material 3 Expressive。缺少能力时再评估成熟方案，只自行补足缺失的行为。替换已有组件时，在实际页面核对渲染、布局、手势和无障碍体验。AGPL 项目仅供交互和外观参考。

## 许可与致谢

Oxidane 使用 [Apache License 2.0](../LICENSE)。模型编辑与消息样式的页面组织参考 [Kelivo](https://github.com/Chevey339/kelivo)，由本项目使用 Kotlin 和 Jetpack Compose 实现。DeepSeek 蓝鲸图标来自 [Lobe Icons](https://github.com/lobehub/lobe-icons)，随应用附带 [MIT 许可](../app/src/main/assets/lobe-icons-LICENSE.txt)。

其他图标、表情数据、CommonMark、Vico 等组件的许可见 [应用资源目录](../app/src/main/assets)。MathJax 与 Mermaid 的来源、许可和第三方声明见 [富文本资源目录](../app/src/main/assets/rich)。

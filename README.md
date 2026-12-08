# 小悉 · Aide —— Android 语音管家

> **说一句「小悉小悉，打开高德搜一下紫金港」，手机自己点。**
> 本地唤醒 + 离线识别（sherpa-onnx / SenseVoice）+ 大模型决策（DeepSeek）+ 无障碍服务执行。

[![Android](https://github.com/Jake-Ranch/voice-agent/actions/workflows/android.yml/badge.svg)](https://github.com/Jake-Ranch/voice-agent/actions/workflows/android.yml)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84)
![Kotlin](https://img.shields.io/badge/Kotlin-2.2-7F52FF)
![arm64](https://img.shields.io/badge/ABI-arm64--v8a-lightgrey)

<p align="center">
  <img src="docs/feature-diagram.png" width="760" alt="小悉 · 功能示意图：中心 App 图标，内圈听/看/想/做/说，外圈遥控/记忆/系统">
</p>

一个极简的 Android 语音管家：常驻前台服务听唤醒词，听到之后录音 → **本地离线识别** → 把「指令 + 当前屏幕内容」交给大模型 → 大模型每轮只回一个 **JSON 动作** → 无障碍服务照着执行（点按 / 输入 / 滑动 / 返回 / 开应用）→ TTS 朗读结果，循环到任务完成。

整个 App 只有十几个 Kotlin 文件，没有依赖任何 Agent 框架——**模型负责想，无障碍服务负责做**。它就是一个手写的 ReAct 循环：`看屏幕（Observe）→ 让大模型回一个动作（Reason）→ 无障碍执行（Act）→ 看结果再决定下一步`。

**任务完成不是模型说了算**：模型回 `done` 之后，会先用视觉模型看当前截图（没有视觉密钥则用文本模型读屏幕树）核对目标状态；没看到证据就打回循环继续做，连续两次核对不过就如实说"没确认完成"，绝不凭感觉报成功。

---

## 能做什么

| 你说 | 它做 |
|---|---|
| 「小悉，35 分钟后叫我」 | 直接 `set_alarm`，不打开时钟 App |
| 「打开微信，给张三发消息说明天开会」 | `open_app` → `tap` → `type` → `enter` |
| 「记一下周三下午三点开会」 | 换算成完整时间写入日历 |
| 「记住我不吃香菜」 | 存进长期记忆，之后每轮自动带上 |
| 「帮我打车去西湖」 | 开打车 App、填起终点，**到支付前停下**交还给你 |
| 「拍一张」 | 静默拍照 → **系统相册 `Pictures/小悉`** + 小悉时间轴（可语音回顾） |
| 「学我做」 | 亮出「示教」小把手 → 双指长按开始录、再长按结束 → 说个名字，以后说名字就回放 |

时间轴在顶栏有一个 🕘 小图标（设置齿轮旁边），点一下直接打开；设置里有「自动记录时间轴」开关，可随时关掉截屏/拍照入轴。

一次唤醒可以连续执行多步；屏幕没变化时会换策略，同一坐标不点第三次。

---

## 一次指令是怎么走的

<p align="center">
  <img src="docs/pipeline-diagram.png" width="1000" alt="一次指令是怎么走的：唤醒 → 识别 → 决策 → 执行 → 播报，循环回唤醒">
</p>

上排是主链路，底部箭头是「播报完回到待命」的循环；屏幕内容（文本树 / 截图）、技能与记忆都在「决策」这一步汇入。

关键设计：

- **识别在本地**：SenseVoice int8 模型打进 assets，不联网也能听写，省延迟也省隐私。
- **模型只输出动作，不输出代码**：一轮一个 JSON，动作集合固定（`tap_xy`、`type`、`swipe`…），出错可回滚。
- **两种看屏幕的方式**：文本树便宜快；截图给多模态模型更准，但更慢更贵，按需切换。
- **技能提示注入**：`Skills.kt` 按关键词给大脑补一段领域提示（导航、外卖、微信…），提高长任务成功率。

### 任务完成确认（防“假成功”）

模型每轮只做一个动作，但“做完了”不能由它自己说了算：

1. 模型回 `{"action":"done"}` 时，`Verify.kt` 先让它**看屏幕**：有视觉密钥就截图交给视觉模型，只认像素上的证据（弹窗没处理、输入框还有字、购物车没有该商品 → 都算没完成）；没有视觉密钥就退回文本模型读屏幕树。
2. 核验没通过 → 把“验收意见 + 下一步”写回历史，**继续 ReAct 循环**，而不是退出。
3. 连续两次核验不过 → 如实播报“没能确认真的完成”，不再假装成功。

购物加购是重点修复的场景：点“加入购物车”后如果弹出**选规格浮层**，会先按主人给的型号/颜色选规格、点确定、必要时再点一次加购；然后抓“已加入购物车”类提示，抓不到就**打开购物车核对**，核对不到就明说没加成功——不会因为页面里有“购物车”三个字就报成功。

### 示教（学我做）

对小悉说「学我做」「模仿我的操作」「跟我做一遍」「记录我的操作」这类话，它会亮出一个屏幕边上的「示教」小把手，并说“你双指长按屏幕我就开始记录”。

- **双指长按小把手**（≥650ms）开始录制；再双指长按一次结束。开始/结束这两下不会被录进动作里。
- 长按之前不会录任何东西——可以先退出 App、进到要示教的页面再长按。
- 录的是**语义动作**：打开 App、点文字/坐标、输入、滑动、长按；回放就是把这串动作重做一遍。
- 结束后自动开麦问“这个动作叫什么名字”，说一句就存下来（嘈杂环境也可以打字命名）。
- 以后说这个名字（模糊匹配，如“打开设置动作”“开一下设置”），小悉就按录的序列回放。
- 顶栏 🎓 图标（时间轴 🕘 旁边）可以查看/回放/删除所有示教动作。

> 系统限制：普通 App 拿不到全屏原始触摸（除非开“触摸探索”，会把单击变成悬停）。所以双指长按做在**边缘小把手**上而不是屏幕任意位置；其余屏幕照常使用。轻点小把手也能开始/停止（备用）。

### 一键配置（自动点击 + 坐标记录）

`SetupWizard.kt` 把麦克风/通知/相机/日历/通讯录/无障碍/输入法/悬浮窗/电池白名单收进一个弹窗：

- 运行期授权弹窗由无障碍**自动点“允许”**（只在本应用自己的权限弹窗上动手）；
- 输入法、悬浮窗、电池白名单自动进设置页点开关；
- 只有「无障碍服务」本身必须主人手动开一次（系统安全限制）；
- 每一步自动点击的**顺序、像素坐标、屏幕比例、结果**都记到 `files/setup_steps.jsonl`，可回放、可排查。

---

## 模块

| 文件 | 职责 |
|---|---|
| `AgentService.kt` | 前台服务：录音循环、唤醒词、指令队列、任务状态机、与大脑/无障碍编排 |
| `LocalAsr.kt` | 离线识别：sherpa-onnx + SenseVoice int8，首次启动把模型从 assets 解压到私有目录 |
| `Brain.kt` | 文本大脑：指令 + 屏幕文本树 → 一个 JSON 动作（DeepSeek，可换任意 OpenAI 兼容服务） |
| `Vision.kt` | 视觉大脑：截图 + 上下文 → 一个 JSON 动作（多模态模型，可选） |
| `Verify.kt` | 完成核验：截图/屏幕树 → 目标状态是否真的出现（决定能不能结束任务） |
| `TeachStore.kt` / `TeachRecorder.kt` / `TeachPlayer.kt` | 示教：存动作序列、录无障碍语义动作、按序列回放 |
| `TeachOverlay.kt` / `TeachActivity.kt` | 示教小把手（双指长按开始/结束）与动作列表页 |
| `SetupWizard.kt` | 一键配置：授权弹窗/输入法/悬浮窗/电池自动点，坐标与顺序落盘 |
| `HandsService.kt` | 无障碍服务：dump 屏幕文本树、按坐标/文字点击、输入、滑动、返回、主页、截图 |
| `AgentImeService.kt` | 隐藏输入法：给自绘搜索框（如高德）注入文字 |
| `Skills.kt` | 内置技能指引：按关键词匹配给大脑加提示 |
| `MemoryStore.kt` | 长期记忆：主人偏好与事实，每轮随指令带上 |
| `Speaker.kt` | 系统 TTS 朗读回复 |
| `WebServer.kt` | 局域网网页控制台（默认 8765 端口）：看对话、发指令、看日志 |
| `MainActivity.kt` | 单页设置：API Key、endpoint、模型名、唤醒词、日志 |

---

## 编译

### 推荐：用 CI 出包

推送到 `main`（或在 Actions 页手动 `Run workflow`）会自动构建 **arm64-v8a debug APK**，在 Actions 运行的 Artifacts 里下载 `voice-agent-debug-apk`。

CI 会自动下载下面两个大文件，本地不需要准备。

### 本地构建

`app/libs/` 和 `app/src/main/assets/asr/` 已在 `.gitignore` 里，需要自己拉：

```bash
mkdir -p app/libs app/src/main/assets/asr

# 1) sherpa-onnx AAR
curl -L -o app/libs/sherpa-onnx.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-1.13.8.aar

# 2) SenseVoice int8 模型（中英日韩粤）
curl -L -o /tmp/sensevoice.tar.bz2 \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2
tar xjf /tmp/sensevoice.tar.bz2 -C /tmp
cp /tmp/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17/model.int8.onnx \
   /tmp/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17/tokens.txt \
   app/src/main/assets/asr/

gradle :app:assembleDebug
```

环境：JDK 17+、Android SDK 36、Gradle 8.11.1、AGP 8.7.3、Kotlin 2.2.20。
默认只打 `arm64-v8a`，换 ABI 用 `-Pabi=armeabi-v7a`。

---

## 首次使用

1. 安装后打开 App，授予**麦克风**与**通知**权限。
2. 设置里填 **DeepSeek API Key**（`brain_endpoint` 可换成任何 OpenAI 兼容服务）。
3. 唤醒词默认「小悉」，可改（支持多个，逗号分隔）。
4. 系统设置 → **无障碍** → 打开「小悉操作」——这是它动手的前提。
5. 可选：系统设置 → 输入法 → 启用「小悉输入法」，用于给自绘搜索框注入文字。
6. 可选：局域网控制台。服务默认监听 `8765`，电脑浏览器打开 `http://手机IP:8765`，可以看对话、发指令、看日志。

> 模拟器调试：`gradle :app:assembleDebug -PexportService=true` 才会把常驻服务 export 出去（手机上保持 `false`）。

---

## 权限与边界

| 权限 | 为什么需要 |
|---|---|
| 录音 / 前台服务（麦克风） | 听唤醒词、录音识别 |
| 无障碍服务 | 看屏幕内容、点按、输入、滑动 |
| 输入法 | 往自绘输入框（地图搜索等）塞文字 |
| 日历 / 通讯录 / 闹钟 | 「记个日程」「打电话给谁」「X 分钟后叫我」 |
| 通知 | 前台服务常驻提示 |

**安全红线**（已写进系统提示词）：

- 遇到**付款、输入密码、指纹、人脸、短信验证码**，一律不代操作，停下交还主人。
- 不重复同一个无效点击，不在「找不到应用」后死循环重试。
- 语音识别有同音错字，执行前先按上下文纠正；纠正不了就问，不硬猜。

数据流向：录音与识别**全在本地**；只有「指令文本 + 屏幕内容」会发到你自己配置的 endpoint（默认 DeepSeek）。

---

## 已知限制

- 唤醒是「识别结果里包含唤醒词」，没有单独的 KWS 模型——安静环境下够用，嘈杂环境会漏。
- 屏幕理解有两条路：文本树（快、省）与截图视觉（准、贵）。文本树对自绘控件、游戏、短视频基本无能为力。
- 只支持 `arm64-v8a`（模型与 AAR 都是 arm64 产物）。
- 无障碍在部分厂商 ROM 上会被限流或杀后台，需要在系统里给自启动/后台白名单。
- 版本 0.6.0，仍是**个人自用级**工程：没有埋点、没有崩溃上报、UI 只有一页设置。

---

## 目录结构

```
app/src/main/java/io/github/jakeranch/voiceagent/
├── AgentService.kt       常驻服务：唤醒 → 识别 → 决策 → 执行
├── LocalAsr.kt           sherpa-onnx + SenseVoice 离线识别
├── Brain.kt              文本大脑（JSON 动作）
├── Vision.kt             视觉大脑（截图 + 多模态）
├── HandsService.kt       无障碍执行层
├── AgentImeService.kt    隐藏输入法
├── Skills.kt             技能提示注入
├── MemoryStore.kt        长期记忆
├── Speaker.kt            系统 TTS
├── WebServer.kt          局域网控制台
└── MainActivity.kt       设置与日志
```

---

## 致谢

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 与 SenseVoice：离线识别
- [DeepSeek](https://api.deepseek.com)：决策大脑（JSON 输出）
- `WebServer` 与 `Skills` 的思路移植自我另一个项目 [nanoMuse](https://github.com/nano-muse/nanoMuse) 的 server / skills 设计

## License

本仓库暂未附开源协议。如需引用、二次分发或商用，请先开 issue 联系作者。

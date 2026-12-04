# ETA_FORK — 本 fork 的定制说明

> 本文件由 Agent 基于仓库**实际状态**勘察生成（非凭记忆），用于上下文丢失、换设备或长期维护时快速定位每处定制。
>
> 生成时快照：分支 `local/voice-tile`，领先上游 21 个提交、44 个差异文件、落后 0 个。

---

## 一、快速索引（怎么找定制）

| 方式 | 命令 |
|---|---|
| 列出所有定制提交 | `git log --oneline upstream/main..HEAD` |
| 列出所有差异文件 | `git diff --stat upstream/main...HEAD` |
| 搜索代码内标记 | `grep -rn "\[Eta-Fork\]" app/` |
| 查看某功能改了什么 | `git show <sha>` |

**所有定制代码均带 `[Eta-Fork]` 注释标记**，这是最可靠的定位锚点。

---

## 二、功能清单

### 1. 控制中心快捷开关 + 共存构建

- 提交：`e22805b7`
- 新增文件：
  - `agent/voice/EtaVoiceAssistTileService.kt`（TileService，权限 `BIND_QUICK_SETTINGS_TILE`）
  - `agent/voice/EtaVoiceAssistBridgeActivity.kt`（透明桥，独立 taskAffinity）
  - `res/drawable/ic_eta_voice_tile.xml`
  - `res/values*/strings_eta_voice_tile.xml`（3 个）
- 修改：
  - `AndroidManifest.xml`：Tile service + 桥 Activity
  - `app/build.gradle.kts`：`applicationIdSuffix = ".feiman"`（debug/release 各一处）
  - 6 处包名硬编码改为 `BuildConfig.APPLICATION_ID`：`ModuleConfig`、`EntrySurfaceGuard`、`ipc/AgentRuntimeWire`、`CanvasRoutingPolicy`、`AccessibilityProtectionProtocol`、`hook/system/AccessibilityServiceEnforcer`
- 抛弃：删 5 个新增文件 + manifest 两个组件 + build.gradle 两行 + 6 处硬编码还原

### 2. 自编译 Release 工作流

- 提交：`d42b1aec`、`f89592ea`
- 文件：`.github/workflows/local-release.yml`（新增）
- 特性：push 到 `local/voice-tile` 或手动触发；构建时下载 `sherpa-onnx.aar` 到 `app/libs`；`run-name` 显示提交说明；产物上传 artifact 保留 14 天
- 抛弃：删该文件（不影响 APK 功能，只影响自建包能力）

### 3. 浮层高度与面板透明度

- 提交：`49b641e4`
- 新增：`agent/voice/ui/EtaVoiceForkTuning.kt`（`BASE_HEIGHT_DP = 220f`、`SHEET_ALPHA = 0.3f`）
- 修改：`agent/voice/ui/EtaVoicePanel.kt`（2 处引用）
- 抛弃：删 `EtaVoiceForkTuning.kt` + 还原 `EtaVoicePanel` 两行

### 4. 关闭浮窗后任务继续在后台执行（来自 mikudream）

**用户可见行为**：语音入口发起一个耗时任务后，关闭浮窗 / 退回桌面 / 切到别的应用 / 重开入口，
**任务不会被中止**，继续在 Runtime 后台跑完，进度与结果保留；只有浮窗里显式点「停止」才取消。

**机制**（`AssistantRunBackgroundPolicy`）：浮窗只是任务的前台窗口，不是宿主。
`RunOwnership` 有 `RETAINED`（浮窗持有，可展示进度、可取消）与 `HANDED_TO_RUNTIME`（已转交，浮窗不再跟踪、不能再取消）两种归属；
浮窗退出时若存在进行中的任务，`ownershipOnSurfaceExit()` 返回 `HANDED_TO_RUNTIME`，
配合 Runtime 侧 `AgentRuntimeService.onUnbind` 的"客户端断开仍继续执行"能力。

- 提交：`804286bd`（原作者 mikudream 保留）
- 新增：`agent/voice/AssistantRunBackgroundPolicy.kt` + 2 个测试
- 修改：`EtaAssistantOverlayService.kt`（`cancelCurrentRun()` 拆为 `handOverRunToRuntime()` / `releaseRunToRuntime()`）、`EtaVoiceInteractionSession.kt`（`dismissForUser()`）、`docs/VOICE.md`
- 抛弃：`git revert 804286bd`

### 5. 浮窗关闭或锁屏时仍自动播报

**用户可见行为**：任务结果返回时，即使浮窗已关闭、手机已锁屏或屏幕熄灭，**仍会朗读结果**（需设置里开启自动朗读且 TTS 可用）。
原上游行为要求"浮窗可见 + 屏幕点亮"才播报。

**机制**：播报条件去掉了 `handedToRuntime`、`windowView.isShown`、屏幕点亮三项限制；
新增 `stopAfterSpeakScheduled` + `awaitSpeakThenStop()`，把 `stopSelf()` 推迟到播放状态回到空闲，
避免停服杀掉 TTS 宿主；播放期间由 `AssistantSpeechForeground` 提升为 `mediaPlayback` 前台服务。

- 提交：`847c0e4b`
- 修改：`EtaAssistantOverlayService.kt`
- 抛弃：`git revert 847c0e4b`

### 6. 手动开关的语音唤醒（核心功能）

- 提交：`6d41e2b6`（主体：MIC 音频源、熄屏点亮、锁屏持续显示等迭代）
- 补充提交：`14759748`（录音声明非隐私敏感，见 6.1，可单独丢弃）
- 补充提交：`0286d718`（唤醒命中时播放"来了"确认音，见 6.2，仅语音唤醒路径、可单独丢弃）
- 补充提交：`e768878f`（解锁后直接起浮层、不经桥，见 6.3，可单独丢弃）
- 新增目录 `agent/wake/`（10 个文件）：
  `WakeWordService`、`WakeWordAudio`、`WakeWordActivity`、`WakeWordSettings`、`WakeWordKeywords`、`WakeWordController`、`WakeWordControlReceiver`、`WakeWordAutoStart`、`KwsEngine`、`KwsModelManager`
- 修改：
  - `AndroidManifest.xml`：`WakeWordService`（microphone FGS，`:voice` 进程）、`WakeWordControlReceiver`、`WakeWordActivity`
  - `build.gradle.kts`：`implementation(files("libs/sherpa-onnx.aar"))`
  - `proguard-rules.pro`：`-keep class com.k2fsa.sherpa.onnx.**`
  - `MainActivity.kt`：`WakeWordAutoStart.ensureRunning(this)`（1 行）
  - `SettingsScreen.kt`：语音唤醒入口（1 个 ArrowPreference）
  - `EtaAssistantOverlayService.kt`：关闭时发 `VOICE_OVERLAY_CLOSED` 广播
  - `EtaVoiceAssistBridgeActivity.kt`：保持可见到浮层关闭
  - `res/raw/wake_ack.mp3` + `WakeWordService.kt`：确认音资源与 SoundPool 播放（`0286d718`）
- 关键参数（改这里即可调）：
  - 唤醒词与阈值：`WakeWordKeywords.kt`（`PRESETS`、`THRESHOLD = 0.30f`、`MAX_KEYWORDS = 4`）
  - 音频源：`WakeWordAudio.kt` 第 34~35 行（当前 `AudioSource.MIC`）
  - 能量门控：`WakeWordAudio.ENERGY_GATE`
  - 模型下载地址：`KwsModelManager.URL`
- 抛弃：删 `agent/wake/` 10 个文件 + strings_eta_wake×3 + ic_wake_word.xml + `res/raw/wake_ack.mp3` + 上列修改；
  提交层面 `git revert e768878f 14759748 6d41e2b6`（6.1、6.2、6.3 是独立提交，可单独 revert）

#### 6.1 唤醒录音声明非隐私敏感（与高德小德共存的关键）

**用户可见行为**：高德地图在前台、小德语音助手可用时，唤醒「瓦力」不再让两边互相打断——
小德和瓦力都能响应。缺此声明时两者必定互相 `silenced`，只有先启动的那个能用。

**机制**：系统把「隐私敏感录音」当互斥资源，任一方启动就给他方敏感录音置 `silenced`。
`:voice` 前台服务里的 `AudioRecord` 默认被判为敏感；改用 `AudioRecord.Builder().setPrivacySensitive(false)`
声明非敏感后，我们不再进入敏感集合，小德的录音就不会被我们掐掉。

- 代码：`agent/wake/WakeWordAudio.kt` 的 `open()`；`minSdk = 34`，无需 `Build.VERSION` 判断
- 副作用：声明与「确实采集用户语音」不符，仅限自用；麦克风绿点指示器仍会出现，不受影响
- 保留原因：实测只有它能让高德前台时小德与瓦力同时唤醒

#### 6.2 唤醒确认音"来了"（仅语音唤醒）

**用户可见行为**：语音唤醒命中「瓦力」后，除了弹出浮层，还会播放一段约 1 秒的"来了"确认音，
让用户听到反馈、知道可以开始说话。**快捷开关与长按电源键入口不发声**。

**机制**：确认音只在 `WakeWordService.onWakeWord()` 里经 `SoundPool` 播放。
`WakeWordService` 是语音唤醒独有的 `:voice` 进程服务，快捷开关（`EtaVoiceAssistTileService`）
与长按电源键（`EtaVoiceAssistActivity` → Session）都不经过它，因此天然隔离。
音频在 `onCreate` 预加载、`OnLoadCompleteListener` 置位后才播，避免首次唤醒无声；
音量跟随媒体流（`STREAM_MUSIC`），加载失败静默跳过不影响唤醒主流程。

- 提交：`0286d718`
- 资源：`res/raw/wake_ack.mp3`（MPEG-2 Layer III / 16kHz / 32kbps / 单声道 / 4.1KB）
- 时长约 1.04 秒（28 帧主体 + 1 帧尾部静音），由更大音频按帧裁出，源文件保留在 `Download/ETAlinshi/`
- 抛弃：`git revert 0286d718`（连资源一并删除）

#### 6.3 解锁后直接起浮层、不经桥（解决视频 App 退小窗）

**用户可见行为**：解锁状态下语音唤醒「瓦力」时，前台正在播放的视频 App（影视仓等）
**不再被挤成小窗**，浮层直接叠在它上面；说话、录音、连续对话都正常。

**问题背景**：语音唤醒原本要起透明桥 Activity（`EtaVoiceAssistBridgeActivity`）来换取
"应用有可见前台 Activity"，否则 ColorOS 拒绝 microphone 前台服务。但桥用
`LAUNCH_SINGLE_TASK` + 独立 `taskAffinity` 新建任务栈，把前台视频 App 顶成
`visible=false`，视频 App 自带的"退后台自动画中画"逻辑随即触发 → 退小窗，浮层也被压住。

**解法**：`WakeWordService.onWakeWord()` 按锁屏状态分流——
- **锁屏**：仍走桥（浮层需桥的 `showWhenLocked` 撑在锁屏之上，见第六节）
- **解锁**：直接 `EtaAssistantOverlayService.show(..., continuousDialogue = true)`，**不启动任何 Activity**

解锁路径能录音的原因：`WakeWordService` 本身就是 `microphone` 类型前台服务、持续在跑，
浮层再申请 microphone FGS 时系统按 `uidState = FGS` / `code = UID_VISIBLE` 放行。
实测日志（影视仓前台、无桥）：
`Background started FGS: Allowed [uidState: FGS; code:UID_VISIBLE]` + `AudioRecord start status 0`，
且全程无 `PipTransition`、无桥 Activity。**不依赖 root**（root 仅用于抓日志/实验）。

**为什么只有语音唤醒能这么做**：
- 快捷开关：`startActivityAndCollapse` 靠启动 Activity 才收起控制中心面板，去桥则面板不收回
- 锁屏：见第六节，浮层需桥撑住
- 长按电源键：走系统 VoiceInteractionSession，本就不经此路径

- 提交：`e768878f`
- 修改：仅 `WakeWordService.kt`（`onWakeWord` 分流，+ `KeyguardManager` import）
- 抛弃：`git revert e768878f`（恢复"唤醒一律走桥"）

### 7. 单次唤醒内连续对话 + 浮层不息屏

**用户可见行为**：一次唤醒后，说完一句得到回答，浮层会**自动重新开麦**等你继续说，无需手动点麦克风；
连续 3 轮无人说话则停止续听。**会话不跨唤醒保持**——浮层关闭后下次唤醒仍是全新对话（`conversationKey` 每次随机）。
浮层存在期间屏幕不会自动熄灭。

**机制**：`maybeContinueDialogue()` 在任务成功后等待播报结束（`playback.state` 回到空闲）再 `startSpeech()`；
`continuousEmptyRounds` 计连续空轮，`MAX_CONTINUOUS_EMPTY_ROUNDS = 3`；`dismissAndStop()` 里清零并关闭续听。
开关通过 `EXTRA_CONTINUOUS_DIALOGUE` 传入，仅桥（语音唤醒 + 快捷开关）传 `true`，长按电源键不传。
窗口增加 `FLAG_KEEP_SCREEN_ON`。

**续听界面与首轮一致**（补充提交 `5acb9d5`）：有历史消息后续听开麦，底部仍切回首轮的
语音胶囊 + 键盘按钮 + 停止按钮，而不是带发送按钮的输入框；上一轮回答保留在上方不被清空。
改动只在 `AssistantComposer.voiceMode`（`state.messages.isEmpty() || continuousDialogue`），
由 `continuousDialogue` 开关控制，长按电源键入口与单测不受影响。

- 提交：`af6320f3`
- 补充提交：`5acb9d5`（续听复用首轮语音输入界面，可单独丢弃）
- 修改：
  - `EtaAssistantOverlayService.kt`：`continuousDialogue`、`maybeContinueDialogue()`、`FLAG_KEEP_SCREEN_ON`、`EXTRA_CONTINUOUS_DIALOGUE`
  - `EtaVoiceAssistBridgeActivity.kt`：调用 `show(..., continuousDialogue = true)`
  - `WakeWordService.kt`：回退路径同样传 true
  - `EtaAssistantComposer.kt`、`EtaVoicePanel.kt`：`continuousDialogue` 透传 + `voiceMode` 判定（`5acb9d5`）
- 抛弃：`git revert 5acb9d5 af6320f3`

### 8. 已回退的尝试（历史记录，当前无效果）

| 提交 | 内容 | 当前状态 |
|---|---|---|
| 原 `11a903cf` | 唤醒录音改为间歇模式（每 20s 释放 300ms） | 已证实无效，历史重写中移除 |
| 原 `25f17537` / `621751ae` | 非隐私敏感声明 + 其回退（两笔抵消） | 已重做为 6.1 的独立提交 |

**另有 specialUse 前台类型改造曾被尝试并回退**：当前 `WakeWordService` 仍是 `foregroundServiceType="microphone"` + `FOREGROUND_SERVICE_TYPE_MICROPHONE`。

---

## 三、共享文件（多个功能都改过）

抛弃单个功能时要**只移除对应标记**，不要整文件还原：

| 文件 | 被哪些功能修改 |
|---|---|
| `AndroidManifest.xml` | 1（tile/桥）、6（wake 三个组件） |
| `app/build.gradle.kts` | 1（applicationIdSuffix）、6（AAR 依赖） |
| `EtaAssistantOverlayService.kt` | 4（后台继续）、5（后台播报）、6（关闭广播）、7（连续对话） |
| `EtaVoiceAssistBridgeActivity.kt` | 1（新增）、6（保持可见）、7（连续对话参数） |
| `SettingsScreen.kt` | 6（入口） |
| `MainActivity.kt` | 6（自动启动） |
| `EtaVoicePanel.kt` | 3（高度/透明度） |

---

## 四、签名与构建

- **仓库内不存放 keystore**。
- Release 签名通过 4 个 GitHub Secrets 提供：`ETA_RELEASE_KEYSTORE_BASE64`、`ETA_RELEASE_STORE_PASSWORD`、`ETA_RELEASE_KEY_ALIAS`、`ETA_RELEASE_KEY_PASSWORD`。
- 工作流 `local-release.yml` 在构建前把 base64 还原成 `$RUNNER_TEMP/eta-release.jks`。
- 产物包名 `io.github.mangi.eta.feiman`，可与官方版共存。
- **不在 git 中的二进制**：`app/libs/sherpa-onnx.aar`（CI 下载）、唤醒模型（应用内按需下载）。

---

## 五、同步上游

```bash
git fetch upstream main
git rebase upstream/main
# 冲突集中在第三节的共享文件，均为 1~2 行级别
git push --force-with-lease origin HEAD:local/voice-tile
```

`git fetch` 若因网络失败，清掉残留锁再重试：`rm -f .git/*.lock .git/shallow.lock`。

---

## 六、已知限制

| 现象 | 原因 | 是否可解 |
|---|---|---|
| 开启语音唤醒后小布 hotword 不弹窗 | ColorOS 检测到 `microphone` 类型 FGS 后抑制第三方/系统助手弹窗；高德用普通前台录音不受影响 | 未解决（specialUse 方案已试并回退） |
| 高德在前台时与小德互相打断 | 唤醒录音默认被判隐私敏感，两边互相 `silenced` | 已解决：`setPrivacySensitive(false)`，见 6.1 |
| 语音唤醒把前台视频 App（影视仓等）挤成小窗 | 桥 Activity 新建任务栈使视频 App `visible=false`，触发其自动画中画 | 已解决：解锁时直接起浮层不走桥，见 6.3 |
| 锁屏浮层靠桥 Activity 的 `showWhenLocked` 支撑 | 三方 overlay 的 `FLAG_SHOW_WHEN_LOCKED` 在 ColorOS 安全锁屏下不足 | 已用桥保持可见绕过 |
| 锁屏下返回手势可能被 Keyguard 消费 | 系统限制 | 部分机型不可用 |

---

## 七、逐笔抛弃清单（实测）

> 在本地 clone 对 HEAD `c38bd202` 逐笔执行 `git revert --no-commit <sha>` 实测所得，未改动远端。
> "能否单笔回退"指当前 HEAD 状态下是否零冲突。

### 7.1 全部定制提交

| # | 类型 | 内容 | 提交 | 规模 | 单笔 revert |
|---|---|---|---|---|---|
| 1 | 功能 | 控制中心快捷开关 + 共存构建 | `e22805b7` | 15 文件 +243/−12 | 冲突，见 7.3 ③ |
| 2 | 功能 | 浮层高度 220dp / 透明度 0.3 | `49b641e4` | 2 文件 +31/−2 | 干净 |
| 3 | 功能 | 关浮窗后任务转后台继续 | `804286bd` | 6 文件 +218/−12 | 冲突 1 处，见 7.3 ② |
| 4 | 功能 | 浮窗关闭或锁屏仍播报 | `847c0e4b` | 1 文件 +36/−3 | 冲突，须连 `af6320f3` |
| 5 | 功能 | 语音唤醒（主体） | `6d41e2b6` | 21 文件 +1437/−7 | 冲突，见 7.3 ③ |
| 6 | 功能 | 唤醒录音声明非隐私敏感 | `14759748` | 1 文件 +14/−8 | 干净 |
| 6b | 功能 | 唤醒确认音"来了"（仅语音唤醒） | `0286d718` | 2 文件 +资源 | 干净 |
| 6c | 功能 | 解锁起浮层不经桥（防视频退小窗） | `e768878f` | 1 文件 +14/−24 | 干净 |
| 7 | 功能 | 单次唤醒内连续对话 | `af6320f3` | 3 文件 +68/−5 | 干净（连 `5acb9d5`） |
| 8 | 功能 | 续听复用首轮语音输入界面 | `5acb9d5` | 4 文件 +17/−1 | 干净（连 `af6320f3`） |
| — | 工程 | CI 自编译构建工作流 | `d42b1aec` | 1 文件 +4/−1 | 干净 |
| — | 工程 | CI run-name 显示提交说明 | `f89592ea` | 1 文件 +26 | 干净 |
| — | 文档 | ETA_FORK 初版 | `f06b318e` | 1 文件 +163 | 冲突（被 `c38bd202` 改） |
| — | 文档 | 补充行为说明 | `c38bd202` | 1 文件 +49/−11 | 干净 |

### 7.2 零冲突组合（已实测）

| 抛弃目标 | 命令 | 实测差异 |
|---|---|---|
| 仅连续对话 | `git revert 5acb9d5 af6320f3` | +22 / −69 |
| 恢复"浮窗可见才播报" | `git revert 5acb9d5 af6320f3 847c0e4b` | 4 文件 +16 / −121 |
| 整条语音唤醒（含声明、连续对话、确认音、解锁不走桥） | `git revert e768878f 0286d718 5acb9d5 af6320f3 14759748 6d41e2b6` | 25 文件 +12 / −1572 |
| 仅浮层尺寸 | `git revert 49b641e4` | +2 / −31 |
| 仅非隐私敏感声明 | `git revert 14759748` | +8 / −14 |

### 7.3 三处耦合（单笔 revert 必冲突）

**① `847c0e4b` ↔ `af6320f3`（及补充提交 `5acb9d5`）**：播报推迟逻辑与连续对话插在同一
`if (shouldStopAfterResult) { … }` 块内，且续听必须等播报结束才开麦，语义上也绑死。
→ **撤播报必须连同连续对话一起撤**。

**② `804286bd` ↔ `6d41e2b6`**：两者都改 `dismissalJob` 收尾那 5 行。解冲突后的目标态：

```kotlin
delay(HANDOFF_EXIT_DURATION_MS)
removeWindow()
// [Eta-Fork] 通知语音唤醒服务：浮层已关闭，可以恢复监听
sendBroadcast(Intent("io.github.mangi.eta.action.VOICE_OVERLAY_CLOSED").setPackage(packageName))
stopSelf()
```

**③ `e22805b7` 不能单独撤**：它创建的 `EtaVoiceAssistBridgeActivity` 是 tile 与语音唤醒的
共用入口，`6d41e2b6` 又大改过该文件；删桥后语音唤醒编译不过 → 开关与唤醒在代码层是一个整体。

### 7.4 通用步骤

1. `git log --oneline upstream/main..HEAD` 找到该功能的提交
2. `git show <sha>` 确认改动范围
3. 单提交功能：`git revert <sha>`
4. 多提交功能：按提交**逆序**一次性给出，如 `git revert 5acb9d5 af6320f3 14759748 6d41e2b6`（新提交在前，逆序）
5. 遇冲突按 7.3 的目标态手工收敛后 `git revert --continue`
6. `grep -rn "\[Eta-Fork\]" app/ | grep <关键词>` 确认无残留
7. 触发一次构建验证编译通过

**全部定制清空**（实测后与 fork 起点 `33be031` 零差异）：

```bash
git revert e768878f c84bcd2b 0286d718 e7149c01 5acb9d5 cacda8cc c38bd202 f06b318e \
           af6320f3 14759748 6d41e2b6 f89592ea 847c0e4b 804286bd 49b641e4 d42b1aec e22805b7
```
实测：44 文件 +32 / −2408，结果与 fork 起点 `33be031` 完全一致。

**顺序必须严格"从新到旧"（逆序）**。`e768878f`、`0286d718`、`af6320f3` 都改过
`WakeWordService.onWakeWord()` 的同一段，顺序错乱会在该文件产生冲突；按上列逆序可零冲突。
新增提交后，把新 SHA 放到列表最前，再用 `git log --oneline upstream/main..HEAD` 核对全集。

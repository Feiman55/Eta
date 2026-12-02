# ETA_FORK — 本 fork 的定制说明

> 本文件由 Agent 基于仓库**实际状态**勘察生成（非凭记忆），用于上下文丢失、换设备或长期维护时快速定位每处定制。
>
> 生成时快照：分支 `local/voice-tile`，领先上游 11 个提交、40 个差异文件、落后 0 个。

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

### 4. 语音入口任务关闭浮窗后转后台（来自 mikudream）

- 提交：`804286bd`（原作者保留）
- 新增：`agent/voice/AssistantRunBackgroundPolicy.kt` + 2 个测试
- 修改：`EtaAssistantOverlayService.kt`、`EtaVoiceInteractionSession.kt`、`docs/VOICE.md`
- 抛弃：`git revert 804286bd`

### 5. 浮窗关闭或锁屏时仍自动播报

- 提交：`847c0e4b`
- 修改：`EtaAssistantOverlayService.kt`（`stopAfterSpeakScheduled` / `awaitSpeakThenStop`）
- 抛弃：`git revert 847c0e4b`

### 6. 手动开关的语音唤醒（核心功能）

- 提交：`6d41e2b6`（已含 MIC 音频源、熄屏点亮、锁屏持续显示等迭代）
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
- 关键参数（改这里即可调）：
  - 唤醒词与阈值：`WakeWordKeywords.kt`（`PRESETS`、`THRESHOLD = 0.30f`、`MAX_KEYWORDS = 4`）
  - 音频源：`WakeWordAudio.kt` 第 34~35 行（当前 `AudioSource.MIC`）
  - 能量门控：`WakeWordAudio.ENERGY_GATE`
  - 模型下载地址：`KwsModelManager.URL`
- 抛弃：删 `agent/wake/` 10 个文件 + strings_eta_wake×3 + ic_wake_word.xml + 上列 6 处修改

### 7. 单次唤醒内连续对话 + 浮层不息屏

- 提交：`47b38cd3`
- 修改：
  - `EtaAssistantOverlayService.kt`：`continuousDialogue`、`maybeContinueDialogue()`、`FLAG_KEEP_SCREEN_ON`、`EXTRA_CONTINUOUS_DIALOGUE`
  - `EtaVoiceAssistBridgeActivity.kt`：调用 `show(..., continuousDialogue = true)`
  - `WakeWordService.kt`：回退路径同样传 true
- 抛弃：`git revert 47b38cd3`

### 8. 已回退的尝试（历史记录，当前无效果）

| 提交 | 内容 | 当前状态 |
|---|---|---|
| `11a903cf` | 唤醒录音改为间歇模式 | 已被 `25f17537` 移除 |
| `25f17537` | 录音声明为非隐私敏感 | 已被 `621751ae` 回退 |
| `621751ae` | 回退隐私敏感声明 | —— |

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
| 高德在前台时瓦力唤不醒 | 麦克风仲裁前台优先，我们的后台 FGS 被 silenced | 系统规则，不可解 |
| 锁屏浮层靠桥 Activity 的 `showWhenLocked` 支撑 | 三方 overlay 的 `FLAG_SHOW_WHEN_LOCKED` 在 ColorOS 安全锁屏下不足 | 已用桥保持可见绕过 |
| 锁屏下返回手势可能被 Keyguard 消费 | 系统限制 | 部分机型不可用 |

---

## 七、抛弃某功能的通用步骤

1. `git log --oneline upstream/main..HEAD` 找到该功能的提交
2. `git show <sha>` 确认改动范围
3. 单提交功能：`git revert <sha>`
4. 多提交功能（如语音唤醒）：按提交逆序逐个 revert，或参照第二节"抛弃"清单手工删除
5. 删除后 `grep -rn "\[Eta-Fork\]" app/ | grep <相关关键词>` 确认无残留
6. 触发一次构建验证编译通过

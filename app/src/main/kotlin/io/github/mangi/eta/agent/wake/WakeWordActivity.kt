package io.github.mangi.eta.agent.wake

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentToolProfile
import io.github.mangi.eta.core.CrashLogStore
import java.util.concurrent.Executors

/**
 * [Eta-Fork] 语音唤醒设置页。
 *
 * 包含四块：
 * 1) 模型管理：下载 / 删除，未安装时开关不可用；
 * 2) 总开关：启用/停用监听；
 * 3) 唤醒词：中文输入 + 自动转拼音 token + 全能/纯聊档位，列表展示中文与拼音，可删、可微调、可重置。
 *
 * 全部读写都在主进程，避免与 :voice 进程内的服务跨进程写 SharedPreferences。
 */
class WakeWordActivity : Activity() {

    private lateinit var toggle: Switch
    private lateinit var status: TextView
    private lateinit var modelStatus: TextView
    private lateinit var downloadButton: Button
    private lateinit var deleteButton: Button
    private lateinit var keywordsList: LinearLayout
    private lateinit var keywordInput: EditText
    private lateinit var manualPinyinInput: EditText
    private lateinit var manualPinyinToggle: Button
    private lateinit var allModeButton: Button
    private lateinit var pureChatModeButton: Button
    private lateinit var diagnosticsText: TextView
    private lateinit var crashLogText: TextView

    private var selectedProfile: AgentToolProfile = AgentToolProfile.ALL

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var prefs: SharedPreferences? = null

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        // [Eta-Fork] 用确定存在的系统主题，避免引用不存在的 DayNight_NoActionBar 变体
        setTheme(android.R.style.Theme_DeviceDefault_NoActionBar)
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_title)
            textSize = 22f
        })

        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_description)
            textSize = 14f
            setPadding(0, dp(10), 0, dp(18))
        })

        // ---- 模型区 ----
        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_model_section)
            textSize = 16f
        })

        modelStatus = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(modelStatus)

        val modelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        downloadButton = Button(this).apply {
            text = getString(R.string.wake_word_model_download)
            setOnClickListener { startDownload() }
        }
        deleteButton = Button(this).apply {
            text = getString(R.string.wake_word_model_delete)
            setOnClickListener { deleteModel() }
        }
        modelRow.addView(downloadButton)
        modelRow.addView(deleteButton)
        root.addView(modelRow)

        // ---- 开关 ----
        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_toggle_section)
            textSize = 16f
            setPadding(0, dp(20), 0, 0)
        })
        toggle = Switch(this).apply {
            text = getString(R.string.wake_word_toggle)
            setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
        root.addView(toggle)

        status = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(16))
            gravity = Gravity.START
        }
        root.addView(status)

        // ---- 唤醒词列表 ----
        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_keywords_section)
            textSize = 16f
            setPadding(0, dp(20), 0, 0)
        })
        keywordsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(keywordsList)

        // ---- 新增区：中文 + 模式 ----
        keywordInput = EditText(this).apply {
            hint = getString(R.string.wake_word_add_hint)
            textSize = 14f
            setSingleLine(true)
        }
        root.addView(keywordInput)

        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        allModeButton = Button(this).apply {
            setOnClickListener {
                selectedProfile = AgentToolProfile.ALL
                updateModeButtons()
            }
        }
        pureChatModeButton = Button(this).apply {
            setOnClickListener {
                selectedProfile = AgentToolProfile.PURE_CHAT
                updateModeButtons()
            }
        }
        modeRow.addView(allModeButton)
        modeRow.addView(pureChatModeButton)
        root.addView(modeRow)

        manualPinyinToggle = Button(this).apply {
            text = getString(R.string.wake_word_manual_pinyin)
            setOnClickListener {
                manualPinyinInput.visibility =
                    if (manualPinyinInput.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        root.addView(manualPinyinToggle)
        manualPinyinInput = EditText(this).apply {
            hint = getString(R.string.wake_word_manual_pinyin_hint)
            textSize = 13f
            visibility = View.GONE
        }
        root.addView(manualPinyinInput)

        val kwRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        kwRow.addView(Button(this).apply {
            text = getString(R.string.wake_word_add)
            setOnClickListener { addKeyword() }
        })
        kwRow.addView(Button(this).apply {
            text = getString(R.string.wake_word_keywords_reset)
            setOnClickListener { resetKeywords() }
        })
        root.addView(kwRow)

        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_keywords_note)
            textSize = 12f
            setPadding(0, dp(12), 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_note)
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        })

        // [Eta-Fork][临时诊断] 上次唤醒的三段档位链路，功能验证完成后移除
        root.addView(TextView(this).apply {
            text = "上次唤醒诊断（临时）"
            textSize = 14f
            setPadding(0, dp(18), 0, dp(4))
        })
        diagnosticsText = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(diagnosticsText)

        // [Eta-Fork] 调试日志入口：点按复制按需添加的 [TEST] 节点日志
        root.addView(TextView(this).apply {
            text = "诊断日志（点按复制）"
            textSize = 14f
            setPadding(0, dp(14), 0, dp(4))
        })
        crashLogText = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(4), 0, dp(8))
            setOnClickListener { copyCrashLog() }
        }
        root.addView(crashLogText)

        // [Eta-Fork] 清空按需诊断日志：内存缓冲与磁盘滚动文件一并删除
        root.addView(TextView(this).apply {
            text = "清空诊断日志（点按）"
            textSize = 14f
            setPadding(0, dp(10), 0, dp(4))
            setOnClickListener {
                CrashLogStore.clearDiagnosticLogs(this@WakeWordActivity)
                crashLogText.text = "（点按复制调试日志）"
                Toast.makeText(this@WakeWordActivity, "已清空诊断日志", Toast.LENGTH_SHORT).show()
            }
        })

        setContentView(ScrollView(this).apply { addView(root) })
        // [Eta-Fork] 一次性升级迁移，仅此一处与开监听入口执行，不影响后续用户自定义词
        WakeWordSettings.migrateLegacyIfNeeded(this)
        updateModeButtons()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        prefs = getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).also {
            it.registerOnSharedPreferenceChangeListener(prefsListener)
        }
        refresh()
    }

    override fun onPause() {
        prefs?.unregisterOnSharedPreferenceChangeListener(prefsListener)
        prefs = null
        super.onPause()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---- 模型 ----

    private fun startDownload() {
        downloadButton.isEnabled = false
        deleteButton.isEnabled = false
        modelStatus.text = getString(R.string.wake_word_model_downloading, 0)

        worker.execute {
            val result = KwsModelManager.install(this) { progress ->
                mainHandler.post {
                    val pct = progress?.let { (it * 100).toInt() } ?: -1
                    modelStatus.text = if (pct < 0) {
                        getString(R.string.wake_word_model_extracting)
                    } else {
                        getString(R.string.wake_word_model_downloading, pct)
                    }
                }
            }
            mainHandler.post {
                if (result.isSuccess) {
                    refresh()
                    // 若开关已开，下载完成后直接开始监听
                    if (WakeWordSettings.isEnabled(this)) {
                        WakeWordController.setEnabled(this, true)
                    }
                } else {
                    modelStatus.text = getString(
                        R.string.wake_word_model_failed,
                        result.exceptionOrNull()?.message.orEmpty(),
                    )
                    refreshButtons()
                }
            }
        }
    }

    private fun deleteModel() {
        WakeWordController.setEnabled(this, false)
        val ok = KwsModelManager.delete(this)
        if (!ok) {
            modelStatus.text = getString(R.string.wake_word_model_delete_failed)
        }
        refresh()
    }

    // ---- 开关 ----

    private fun onToggle(enabled: Boolean) {
        if (enabled) {
            if (!KwsModelManager.isInstalled(this)) {
                syncToggle()
                modelStatus.text = getString(R.string.wake_word_model_required)
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
                return
            }
        }
        WakeWordController.setEnabled(this, enabled)
        refresh()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                WakeWordController.setEnabled(this, true)
            }
            refresh()
        }
    }

    // ---- 唤醒词 ----

    private fun updateModeButtons() {
        val all = getString(R.string.wake_word_profile_all)
        val pure = getString(R.string.wake_word_profile_pure_chat)
        allModeButton.text = if (selectedProfile == AgentToolProfile.ALL) "✓ $all" else all
        pureChatModeButton.text = if (selectedProfile == AgentToolProfile.PURE_CHAT) "✓ $pure" else pure
    }

    private fun addKeyword() {
        if (!KwsModelManager.isInstalled(this)) {
            modelStatus.text = getString(R.string.wake_word_model_required)
            return
        }
        val text = keywordInput.text.toString().trim()
        if (text.isEmpty()) return
        val current = WakeWordSettings.keywords(this).toMutableList()
        if (current.size >= WakeWordKeywords.MAX_KEYWORDS) {
            modelStatus.text = getString(R.string.wake_word_limit_reached)
            return
        }
        val manual = manualPinyinInput.text.toString().trim()
        val tokens: String = if (manual.isNotEmpty()) {
            manual
        } else {
            val converted = WakeWordPinyin.convert(this, text)
            if (converted.unsupportedChars.isNotEmpty()) {
                modelStatus.text = getString(
                    R.string.wake_word_unsupported_chars,
                    converted.unsupportedChars.joinToString(""),
                )
                return
            }
            converted.tokens
        }
        val keyword = WakeWordKeywords.Keyword(
            text = text,
            tokens = tokens,
            profile = selectedProfile,
        )
        val vocab = WakeWordKeywords.loadVocabulary(KwsModelManager.dir(this))
        if (!WakeWordKeywords.isSupported(vocab, keyword)) {
            modelStatus.text = getString(R.string.wake_word_unsupported_tokens)
            return
        }
        current.add(keyword)
        applyKeywords(current)
        keywordInput.setText("")
        manualPinyinInput.setText("")
    }

    private fun removeKeyword(index: Int) {
        val current = WakeWordSettings.keywords(this).toMutableList()
        if (index !in current.indices) return
        current.removeAt(index)
        if (current.isEmpty()) {
            modelStatus.text = getString(R.string.wake_word_keywords_empty)
            return
        }
        applyKeywords(current)
    }

    private fun resetKeywords() {
        WakeWordSettings.resetKeywords(this)
        restartListeningIfEnabled()
        refresh()
    }

    private fun applyKeywords(keywords: List<WakeWordKeywords.Keyword>) {
        WakeWordSettings.setKeywords(this, keywords)
        restartListeningIfEnabled()
        refresh()
    }

    private fun restartListeningIfEnabled() {
        if (WakeWordSettings.isEnabled(this)) {
            WakeWordController.setEnabled(this, false)
            WakeWordController.setEnabled(this, true)
        }
    }

    // ---- 刷新 ----

    private fun refresh() {
        val installed = KwsModelManager.isInstalled(this)
        val enabled = WakeWordSettings.isEnabled(this)

        modelStatus.text = if (installed) {
            getString(
                R.string.wake_word_model_installed,
                (KwsModelManager.sizeBytes(this) / 1024 / 1024).toString(),
            )
        } else {
            getString(R.string.wake_word_model_not_installed)
        }

        refreshButtons()
        toggle.isEnabled = installed

        if (toggle.isChecked != enabled) {
            toggle.setOnCheckedChangeListener(null)
            toggle.isChecked = enabled
            toggle.setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }

        status.text = when {
            !installed -> getString(R.string.wake_word_status_no_model)
            enabled -> getString(R.string.wake_word_status_on)
            else -> getString(R.string.wake_word_status_off)
        }

        refreshKeywordsList()
        diagnosticsText.text = WakeWordDiagnostics.read(this).ifBlank { "（暂无唤醒记录）" }
        crashLogText.text = "（点按复制调试日志）"
    }

    private fun copyCrashLog() {
        val text = CrashLogStore.diagnosticBundleText(this)
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("Eta Debug Log", text))
        Toast.makeText(this, "已复制调试日志", Toast.LENGTH_SHORT).show()
    }

    private fun refreshKeywordsList() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        keywordsList.removeAllViews()
        val vocab = if (KwsModelManager.isInstalled(this)) {
            WakeWordKeywords.loadVocabulary(KwsModelManager.dir(this))
        } else emptySet()
        WakeWordSettings.keywords(this).forEachIndexed { index, keyword ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }
            val mode = if (keyword.profile == AgentToolProfile.PURE_CHAT) {
                getString(R.string.wake_word_profile_pure_chat)
            } else {
                getString(R.string.wake_word_profile_all)
            }
            val unsupportedMark = if (vocab.isNotEmpty() && !WakeWordKeywords.isSupported(vocab, keyword)) {
                "（词表不支持）"
            } else ""
            row.addView(TextView(this).apply {
                text = "$mode · ${keyword.text}  ←  ${keyword.tokens}$unsupportedMark"
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(Button(this).apply {
                text = getString(R.string.wake_word_delete)
                setOnClickListener { removeKeyword(index) }
            })
            keywordsList.addView(row)
        }
    }

    private fun refreshButtons() {
        val installed = KwsModelManager.isInstalled(this)
        downloadButton.isEnabled = !installed
        deleteButton.isEnabled = installed
    }

    private fun syncToggle() {
        val enabled = WakeWordSettings.isEnabled(this)
        if (toggle.isChecked != enabled) {
            toggle.setOnCheckedChangeListener(null)
            toggle.isChecked = enabled
            toggle.setOnCheckedChangeListener { _, checked -> onToggle(checked) }
        }
    }

    private companion object {
        const val REQ_AUDIO = 4201

        /** 与 WakeWordSettings 内部使用的文件名保持一致。 */
        const val PREFS_FILE = "eta_wake_word"
    }
}

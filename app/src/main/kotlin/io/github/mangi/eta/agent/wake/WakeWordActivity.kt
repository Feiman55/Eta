package io.github.mangi.eta.agent.wake

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import io.github.mangi.eta.R
import java.util.concurrent.Executors

/**
 * [Eta-Fork] 语音唤醒设置页。
 *
 * 包含三块：
 * 1) 模型管理：下载 / 删除，未安装时开关不可用；
 * 2) 总开关：启用/停用监听；
 * 3) 唤醒词：展示当前配置，可编辑（每行 `展示名|拼音token`）。
 *
 * 全部读写都在主进程，避免与 :voice 进程内的服务跨进程写 SharedPreferences。
 */
class WakeWordActivity : Activity() {

    private lateinit var toggle: Switch
    private lateinit var status: TextView
    private lateinit var modelStatus: TextView
    private lateinit var downloadButton: Button
    private lateinit var deleteButton: Button
    private lateinit var keywordsView: TextView
    private lateinit var keywordsInput: EditText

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

        // ---- 唤醒词 ----
        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_keywords_section)
            textSize = 16f
        })
        keywordsView = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(keywordsView)

        keywordsInput = EditText(this).apply {
            hint = getString(R.string.wake_word_keywords_hint)
            textSize = 13f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(keywordsInput)

        val kwRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        kwRow.addView(Button(this).apply {
            text = getString(R.string.wake_word_keywords_save)
            setOnClickListener { saveKeywords() }
        })
        kwRow.addView(Button(this).apply {
            text = getString(R.string.wake_word_keywords_reset)
            setOnClickListener {
                WakeWordSettings.resetKeywords(this@WakeWordActivity)
                refresh()
            }
        })
        root.addView(kwRow)

        root.addView(TextView(this).apply {
            text = getString(R.string.wake_word_note)
            textSize = 12f
            setPadding(0, dp(16), 0, 0)
        })

        setContentView(ScrollView(this).apply { addView(root) })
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

    private fun saveKeywords() {
        val dir = KwsModelManager.dir(this)
        if (!KwsModelManager.isInstalled(this)) {
            modelStatus.text = getString(R.string.wake_word_model_required)
            return
        }
        val vocab = WakeWordKeywords.loadVocabulary(dir)
        val parsed = keywordsInput.text.toString()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val idx = line.indexOf('|')
                if (idx <= 0 || idx >= line.length - 1) null
                else WakeWordKeywords.Keyword(
                    text = line.substring(0, idx).trim(),
                    tokens = line.substring(idx + 1).trim(),
                )
            }
            .toList()

        if (parsed.isEmpty()) {
            modelStatus.text = getString(R.string.wake_word_keywords_empty)
            return
        }

        val supported = parsed.filter { WakeWordKeywords.isSupported(vocab, it) }
        if (supported.isEmpty()) {
            modelStatus.text = getString(R.string.wake_word_keywords_unsupported)
            return
        }

        WakeWordSettings.setKeywords(this, supported.take(WakeWordKeywords.MAX_KEYWORDS))

        // 正在监听时重启服务以加载新唤醒词
        if (WakeWordSettings.isEnabled(this)) {
            WakeWordController.setEnabled(this, false)
            WakeWordController.setEnabled(this, true)
        }
        keywordsInput.setText("")
        refresh()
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

        val current = WakeWordSettings.keywords(this)
        keywordsView.text = current.joinToString("\n") { "${it.text}  ←  ${it.tokens}" }
        if (keywordsInput.text.isNullOrBlank()) {
            keywordsInput.hint = current.joinToString("\n") { "${it.text}|${it.tokens}" }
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

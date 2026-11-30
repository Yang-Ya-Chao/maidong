package com.local.ktv

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService

/** 网盘配置入口；扫描、检索和保存复用统一歌曲流程。 */
class OpenListBrowser(
    private val activity: Activity,
    private val executor: ExecutorService,
    private val remoteUrlProvider: () -> String = { "" },
    private val qrBitmapProvider: ((String, Int) -> Bitmap)? = null,
    private val onChanged: () -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val dialogs = mutableListOf<AlertDialog>()
    internal val mobileSession = OpenListMobileSession()

    fun close() {
        mobileSession.revoke()
        dialogs.toList().forEach { it.dismiss() }
        dialogs.clear()
        main.removeCallbacksAndMessages(null)
    }

    private fun present(dialog: AlertDialog) {
        dialogs.removeAll { !it.isShowing }
        dialogs.add(dialog)
        dialog.show()
        dialog.window?.decorView?.let(TvFocusStyler::installTree)
        listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)
            .mapNotNull { dialog.getButton(it) }.forEach(TvFocusStyler::installAction)
    }
    private val preferences get() = activity.getSharedPreferences("openlist", Activity.MODE_PRIVATE)

    fun config(): OpenListConfig = OpenListConfig(
        preferences.getString("server", "").orEmpty(),
        preferences.getString("token", "").orEmpty(),
        preferences.getString("root", "/").orEmpty(),
        preferences.getString("password", "").orEmpty(),
    )

    fun saveConfig(config: OpenListConfig) {
        preferences.edit()
            .putString("server", config.server)
            .putString("token", config.token)
            .putString("root", config.root)
            .putString("password", config.password)
            .apply()
    }

    fun show() = configure()

    private fun configure() {
        val saved = config()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 12)
        }
        val qrBase = remoteUrlProvider().takeIf { it.isNotBlank() }?.substringBefore("/mobile")
        if (qrBase != null && qrBitmapProvider != null) {
            layout.addView(Button(activity).apply {
                text = "手机扫码填写网盘配置"
                isFocusable = true
                setOnClickListener { showQrDialog("$qrBase/openlist") }
            }.also { TvFocusStyler.installAction(it) })
        }
        fun input(label: String, value: String, secret: Boolean = false): EditText {
            layout.addView(TextView(activity).apply { text = label })
            return EditText(activity).apply {
                setSingleLine(true)
                inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    else InputType.TYPE_CLASS_TEXT
                setText(value)
                layout.addView(this)
            }
        }
        val server = input("服务地址（如 http://192.168.1.10:5244）", saved.server)
        val token = input("访问令牌（访客访问可留空）", saved.token, true)
        val root = input("歌曲目录（如 /KTV）", saved.root)
        val password = input("目录密码（可留空）", saved.password, true)
        val dialog = AlertDialog.Builder(activity).setTitle("OpenList 连接设置")
            .setView(android.widget.ScrollView(activity).apply { addView(layout) }).setPositiveButton("连接并保存", null)
            .setNeutralButton("清除连接", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                preferences.edit().clear().apply()
                dialog.dismiss()
                onChanged()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val candidate = runCatching {
                    OpenListConfig(OpenListPaths.server(server.text.toString()), token.text.toString().trim(),
                        OpenListPaths.normalize(root.text.toString()), password.text.toString())
                }.getOrElse { toast(it.message ?: "连接设置无效"); return@setOnClickListener }
                val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                button.isEnabled = false
                button.text = "正在连接…"
                executor.execute {
                    val result = runCatching { OpenListClient(candidate).list(candidate.root, 1) }
                    main.post {
                        if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@post
                        button.isEnabled = true
                        button.text = "连接并保存"
                        result.onSuccess {
                            saveConfig(candidate)
                            dialog.dismiss()
                            onChanged()
                        }.onFailure { toast("连接失败，请检查地址、令牌、目录密码和服务状态") }
                    }
                }
            }
        }
        present(dialog)
        // 遥控器样式会关闭触摸焦点；输入框仍需支持点击编辑。
        listOf(server, token, root, password).forEach { it.isFocusableInTouchMode = true }
    }

    private fun showQrDialog(url: String) {
        val provider = qrBitmapProvider ?: return
        val pairing = mobileSession.open()
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
            addView(ImageView(activity).apply {
                setBackgroundColor(Color.WHITE)
                setImageBitmap(provider("$url#$pairing", dp(240)))
            }, LinearLayout.LayoutParams(dp(260), dp(260)))
            addView(TextView(activity).apply {
                text = "手机连接同一局域网扫码配置 OpenList\n二维码 5 分钟内有效，关闭窗口后失效"
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, 0)
            })
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("扫码配置 OpenList 网盘")
            .setView(box)
            .setPositiveButton("关闭", null)
            .create()
        dialog.setOnDismissListener { mobileSession.revoke(pairing) }
        present(dialog)
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}

internal class OpenListMobileSession(private val now: () -> Long = System::nanoTime) {
    private val random = SecureRandom()
    private var code: String? = null
    private var expiresAt = 0L
    private var saving = false

    @Synchronized
    fun open(): String {
        val next = ByteArray(16).apply(random::nextBytes).joinToString("") { "%02x".format(it) }
        code = next
        expiresAt = now() + 300_000_000_000L
        saving = false
        return next
    }

    @Synchronized
    fun allows(candidate: String): Boolean =
        now() - expiresAt < 0 && matches(candidate)

    @Synchronized
    fun startSave(candidate: String): Boolean {
        if (!allows(candidate) || saving) return false
        saving = true
        return true
    }

    @Synchronized
    fun finishSave(candidate: String, save: () -> Unit): Boolean {
        if (!allows(candidate) || !saving) return false
        save()
        revoke(candidate)
        return true
    }

    @Synchronized
    fun releaseSave(candidate: String) {
        if (matches(candidate)) saving = false
    }

    @Synchronized
    fun revoke(candidate: String? = null) {
        if (candidate == null || matches(candidate)) {
            code = null
            saving = false
        }
    }

    private fun matches(candidate: String): Boolean {
        val active = code ?: return false
        return candidate.length == active.length &&
            MessageDigest.isEqual(candidate.toByteArray(), active.toByteArray())
    }
}

internal fun OpenListConfig.withMobileSettings(
    server: String,
    root: String,
    token: String?,
    password: String?,
): OpenListConfig = OpenListConfig(
    server,
    token ?: if (server == this.server) this.token else "",
    root,
    password ?: if (server == this.server) this.password else "",
)

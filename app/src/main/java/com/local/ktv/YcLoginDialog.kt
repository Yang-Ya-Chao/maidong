package com.local.ktv

import android.app.Activity
import android.text.InputType
import java.util.concurrent.Executors

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

internal object YcLoginDialog {
    private val io = Executors.newSingleThreadExecutor()

    sealed interface Result {
        data class LoggedIn(val user: YcUserInfo, val credentialsSaved: Boolean) : Result
    }

    fun show(activity: Activity, account: String, remember: Boolean, onResult: (Result?) -> Unit) {
        form(activity, false, account, "", remember, onResult)
    }

    private fun form(
        activity: Activity,
        registration: Boolean,
        initialAccount: String,
        initialPassword: String,
        initialRemember: Boolean,
        onResult: (Result?) -> Unit,
    ) {
        val layout = AccountDialogLayout(activity)
        val account = layout.input("YC 账号", InputType.TYPE_CLASS_TEXT).apply { setText(initialAccount) }
        val password = layout.input("密码", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            .apply { setText(initialPassword) }
        val remember = layout.checkBox("加密保存密码，重启后自动登录", initialRemember)
        val nickname = if (registration) layout.input("昵称（选填）", InputType.TYPE_CLASS_TEXT) else null
        val status = layout.status(if (registration) "注册完成后将自动登录。" else "登录后即可使用 YC 曲库。")
        val submit = layout.button(if (registration) "注册" else "登录")
        val switch = layout.button(if (registration) "返回登录" else "注册账号")
        val cancel = layout.button("取消")
        val dialog = layout.dialog(if (registration) "注册 YC 账号" else "登录 YC")
        var handoff = false
        var busy = false
        var registeredAccount: String? = null

        dialog.setOnShowListener { layout.focusAccount(dialog, account) }
        dialog.setOnDismissListener {
            password.text.clear()
            if (!handoff) onResult(null)
        }
        cancel.setOnClickListener { dialog.dismiss() }
        switch.setOnClickListener {
            val name = account.text.toString().trim()
            val secret = password.text.toString()
            handoff = true
            dialog.dismiss()
            form(activity, !registration, name, if (registration) secret else "", remember.isChecked, onResult)
        }
        submit.setOnClickListener {
            if (busy) return@setOnClickListener
            val name = account.text.toString().trim()
            val secret = password.text.toString()
            if (name.isBlank() || secret.length < 6) {
                status.text = if (name.isBlank()) "请输入账号" else "密码至少 6 位"
                return@setOnClickListener
            }
            val needsRegistration = registration && registeredAccount != name
            val displayName = nickname?.text?.toString()?.trim().orEmpty()
            val rememberPassword = remember.isChecked
            busy = true
            dialog.setCancelable(false)
            listOf(account, password, remember, nickname, submit, switch, cancel).forEach { it?.isEnabled = false }
            status.text = if (needsRegistration) "正在注册…" else "正在登录…"
            io.execute {
                var registrationSucceeded = false
                val result = runCatching {
                    if (needsRegistration) {
                        YcAccount.register(activity, name, secret, displayName)
                        registrationSucceeded = true
                    }
                    val user = YcAccount.login(activity, name, secret).also { check(it.id > 0) { "YC 登录返回无效账号" } }
                    Result.LoggedIn(user, YcAccount.saveCredentials(activity, name, secret, rememberPassword))
                }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@runOnUiThread
                    if (registrationSucceeded) registeredAccount = name
                    result.onSuccess { login ->
                        handoff = true
                        dialog.dismiss()
                        onResult(login)
                    }.onFailure {
                        busy = false
                        dialog.setCancelable(true)
                        listOf(account, password, remember, nickname, submit, switch, cancel).forEach { it?.isEnabled = true }
                        val reason = it.message?.take(160) ?: "账号服务请求失败"
                        if (registeredAccount == name) {
                            account.isEnabled = false
                            submit.text = "重试登录"
                            status.text = "注册成功，自动登录失败：$reason"
                        } else {
                            status.text = reason
                        }
                    }
                }
            }
        }
        dialog.show()
    }
}

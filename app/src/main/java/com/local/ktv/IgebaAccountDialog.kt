package com.local.ktv

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

internal object IgebaAccountDialog {
    private val io = Executors.newSingleThreadExecutor()
    fun show(activity: Activity, changed: () -> Unit) {
        val current = IgebaAccount.session
        if (current != null) {
            AlertDialog.Builder(activity).setTitle("i歌霸账号")
                .setMessage("当前账号：${current.nickname}\n账号编号：${current.userId}\n会话已加密保存，重启后自动恢复。\n自动恢复登录：${if (IgebaAccount.automaticLoginEnabled) "已开启" else "未开启（可重新登录后勾选）"}")
                .setPositiveButton("关闭", null)
                .setNeutralButton("退出登录") { _, _ -> IgebaAccount.logout(); changed() }
                .setNegativeButton("切换账号") { _, _ -> form(activity, false, changed) }.show()
        } else form(activity, false, changed)
    }

    private fun form(activity: Activity, registration: Boolean, changed: () -> Unit) {
        val layout = AccountDialogLayout(activity)
        val account = layout.input(if (registration) "中国大陆手机号" else "手机号、邮箱或用户名",
            if (registration) InputType.TYPE_CLASS_PHONE else InputType.TYPE_CLASS_TEXT)
        val password = layout.input("密码", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val remember = layout.checkBox("加密保存密码，允许下载失败时自动恢复登录")
        val code = if (registration) layout.input("短信验证码", InputType.TYPE_CLASS_NUMBER) else null
        val status = layout.status("登录会话加密保存在本机。勾选后才保存密码；退出登录会删除会话和密码。")
        val send = if (registration) layout.button("获取验证码") else null
        val submit = layout.button(if (registration) "注册" else "登录")
        val switch = layout.button(if (registration) "返回登录" else "注册账号")
        val cancel = layout.button("取消")
        val dialog = layout.dialog(if (registration) "注册 i歌霸账号" else "登录 i歌霸")
        dialog.setOnShowListener {
            layout.focusAccount(dialog, account)
            cancel.setOnClickListener { dialog.dismiss() }
            var busy = false
            var registrationCompleted = false
            val main = Handler(Looper.getMainLooper())
            fun work(action: () -> String, success: () -> Unit = {}) {
                if (busy) return
                busy = true
                dialog.setCancelable(false)
                cancel.isEnabled = false
                submit.isEnabled = false
                switch.isEnabled = false
                send?.isEnabled = false
                status.text = "正在请求..."
                io.execute {
                    val result = runCatching(action)
                    main.post {
                        if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@post
                        busy = false
                        dialog.setCancelable(true)
                        cancel.isEnabled = true
                        submit.isEnabled = true
                        switch.isEnabled = true
                        send?.isEnabled = true
                        if (registrationCompleted) submit.text = "登录"
                        status.text = result.getOrElse {
                            val reason = it.message?.take(160) ?: "账号服务请求失败"
                            if (registrationCompleted) "注册成功，自动登录失败：$reason；可直接重试登录。" else reason
                        }
                        if (result.isSuccess) success()
                    }
                }
            }
            switch.setOnClickListener {
                dialog.dismiss()
                form(activity, !registration, changed)
            }
            send?.setOnClickListener {
                val phone = account.text.toString().trim()
                work({ IgebaAccount.sendCode(phone); "验证码已发送，请查收；120 秒后可重新获取。" })
            }
            submit.setOnClickListener {
                val name = account.text.toString().trim()
                val secret = password.text.toString()
                val allowRecovery = remember.isChecked
                val verification = code?.text?.toString().orEmpty()
                if (registration) {
                    work({
                        if (!registrationCompleted) {
                            IgebaAccount.register(name, secret, verification)
                            registrationCompleted = true
                        }
                        IgebaAccount.login(name, secret, allowRecovery)
                        "注册并登录成功"
                    }, {
                        password.text.clear()
                        code?.text?.clear()
                        dialog.dismiss()
                        changed()
                    })
                } else {
                    work({ IgebaAccount.login(name, secret, allowRecovery); "登录成功" }, {
                        password.text.clear()
                        dialog.dismiss()
                        changed()
                    })
                }
            }
            dialog.setOnDismissListener { password.text.clear(); code?.text?.clear() }
        }
        dialog.show()
    }
}

internal class AccountDialogLayout(private val activity: Activity) {
    private val pad = (20 * activity.resources.displayMetrics.density).toInt()
    private val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, pad / 2)
    }

    fun input(label: String, type: Int) = EditText(activity).apply {
        hint = label
        inputType = type
        isSingleLine = true
        isSaveEnabled = false
        setOnKeyListener { _, keyCode, event ->
            val confirm = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (!confirm) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) showKeyboard(this)
            true
        }
        body.addView(this)
    }

    fun checkBox(label: String, checked: Boolean = false) = CheckBox(activity).apply {
        text = label
        isChecked = checked
        body.addView(this)
    }

    fun status(message: String) = TextView(activity).apply {
        text = message
        body.addView(this)
    }

    fun button(label: String) = Button(activity).apply {
        text = label
        body.addView(this)
    }

    fun dialog(title: String) = AlertDialog.Builder(activity)
        .setTitle(title)
        .setView(ScrollView(activity).apply { addView(body) })
        .create()

    fun focusAccount(dialog: AlertDialog, account: EditText) {
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        account.requestFocus()
        if (account.hasWindowFocus()) {
            showKeyboard(account)
        } else {
            account.viewTreeObserver.addOnWindowFocusChangeListener(
                object : ViewTreeObserver.OnWindowFocusChangeListener {
                    override fun onWindowFocusChanged(hasFocus: Boolean) {
                        if (!hasFocus) return
                        account.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                        showKeyboard(account)
                    }
                }
            )
        }
    }

    private fun showKeyboard(editor: EditText) {
        editor.post {
            if (!editor.hasFocus() || !editor.hasWindowFocus()) return@post
            val inputMethod = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            inputMethod?.showSoftInput(editor, 0)
        }
    }
}

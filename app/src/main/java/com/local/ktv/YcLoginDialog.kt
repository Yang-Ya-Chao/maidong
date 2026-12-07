package com.local.ktv

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * YC 账号对话框（登录 / 注册 双模式 + 自绘遥控键盘）。
 *
 * 窗口结构与 i歌霸账号对话框（IgebaAccountDialog）保持一致：
 * 标准 AlertDialog + 标题 + 表单区（账号/密码/记住密码/状态）+ 底部按钮，
 * 输入框同样用 EditText，视觉与焦点行为完全对齐。
 *
 * 与 i歌霸的唯一差别：额外挂了一块自绘遥控键盘。
 * 因为 TV 盒子基本没装可用 IME，EditText 聚焦后弹不出软键盘，
 * 就算装了，输入法窗口也会抢走遥控按键。故 EditText 关闭系统输入法
 * （showSoftInputOnFocus = false），文字一律由自绘键盘写入。
 */
object YcLoginDialog {

    /** 对话框结果 */
    sealed interface Result {
        /** 登录成功 */
        data class LoggedIn(val user: YcUserInfo) : Result
        /** 注册成功（需再登录） */
        data class Registered(val message: String) : Result
    }

    private val io = Executors.newSingleThreadExecutor()

    /**
     * 显示对话框。
     * @param initialAccount 已保存的账号（回显）
     * @param initialPassword 已保存的密码（记住密码时回显）
     * @param remembered 是否勾选「记住密码」
     */
    fun show(
        activity: Activity,
        initialAccount: String,
        initialPassword: String,
        remembered: Boolean,
        onResult: (Result?) -> Unit,
    ) {
        form(activity, false, initialAccount, initialPassword, remembered, null, onResult)
    }

    private fun form(
        activity: Activity,
        registration: Boolean,
        initialAccount: String,
        initialPassword: String,
        remembered: Boolean,
        statusMessage: String?,
        onResult: (Result?) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val pad = dp(20)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        fun input(hintText: String, type: Int) = EditText(activity).apply {
            hint = hintText
            inputType = type
            isSingleLine = true
            isSaveEnabled = false
            // 不用系统输入法：TV 盒子无 IME，且输入法会抢遥控按键
            showSoftInputOnFocus = false
            body.addView(this)
        }

        val account = input("账号", InputType.TYPE_CLASS_TEXT)
        val password = input("密码", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val nickname = input("昵称（选填）", InputType.TYPE_CLASS_TEXT)
        account.setText(initialAccount)
        if (initialPassword.isNotEmpty()) password.setText(initialPassword)
        // 昵称只在注册模式出现
        nickname.visibility = if (registration) View.VISIBLE else View.GONE

        val remember = CheckBox(activity).apply {
            text = "记住密码"
            isChecked = remembered
            body.addView(this)
        }

        // 软键盘开关：默认收起（多数情况只需确认账号密码），需要时点开
        val keyboardToggle = Button(activity).apply {
            text = "软键盘"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            body.addView(this)
        }

        val status = TextView(activity).apply {
            body.addView(this)
        }

        val keyboard = YcKeyboard(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            visibility = View.GONE   // 默认隐藏
            body.addView(this)
        }

        // 底部按钮横排（与 i歌霸对话框同为普通 Button），横排可省三行高度，避免被键盘挤出屏幕
        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            body.addView(this)
        }
        val submit = Button(activity).apply {
            text = if (registration) "注册" else "登录"
        }
        val switch = Button(activity).apply {
            text = if (registration) "返回登录" else "注册账号"
        }
        val cancel = Button(activity).apply {
            text = "取消"
        }
        buttons.addView(submit)
        buttons.addView(switch)
        buttons.addView(cancel)

        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (registration) "注册 YC 账号" else "登录 YC 账号")
            .setView(ScrollView(activity).apply { addView(body) })
            .create()

        // ---------- 输入目标（键盘把字打进哪个框）----------
        val fields = listOf(account, password) + (if (registration) listOf(nickname) else emptyList())
        val labels = mapOf(account to "账号", password to "密码", nickname to "昵称")
        var target: EditText = account

        fun syncCaption() {
            val f = target
            keyboard.setTarget(labels[f].orEmpty(), f.text.toString(), f === password)
        }

        fun insert(ch: Char) {
            val t = target.text
            t.insert(t.length, ch.toString())
        }

        fun backspace() {
            val t = target.text
            if (t.isNotEmpty()) t.delete(t.length - 1, t.length)
        }

        fun clearAll() {
            target.text.clear()
        }

        fields.forEach { f ->
            f.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (target === f) syncCaption()
                }
            })
            f.setOnFocusChangeListener { _, has ->
                if (has) {
                    target = f
                    syncCaption()
                }
            }
        }

        keyboard.onChar = { insert(it) }
        keyboard.onBackspace = { backspace() }
        keyboard.onClear = { clearAll() }
        keyboard.onDone = { submit.performClick() }
        // 键盘顶到第一行再按「上」→ 回到「软键盘」开关；按到底一行再按「下」→ 到底部按钮
        keyboard.onExitUp = { keyboardToggle.requestFocus() }
        keyboard.onExitDown = { submit.requestFocus() }

        // ---------- 纵向焦点链：输入框 → 记住密码 → 软键盘开关 →（键盘）→ 底部按钮 ----------
        // 键盘可随时显隐，焦点链按当前可见性重建
        val chain = ArrayList<View>()
        fun rebuildChain() {
            chain.clear()
            chain.addAll(fields)
            chain.add(remember)
            chain.add(keyboardToggle)
            if (keyboard.visibility == View.VISIBLE) {
                keyboard.keyViews().firstOrNull()?.let { chain.add(it) }
            }
            chain.add(submit)
        }
        rebuildChain()

        fun focusChain(index: Int) {
            chain.getOrNull(index)?.requestFocus()
        }

        // ---------- 软键盘开关 ----------
        keyboardToggle.setOnClickListener {
            val show = keyboard.visibility != View.VISIBLE
            keyboard.visibility = if (show) View.VISIBLE else View.GONE
            keyboardToggle.text = if (show) "隐藏软键盘" else "软键盘"
            rebuildChain()
            // 收起时焦点可能还留在已隐藏的键上，先挪回开关
            if (show) keyboard.focusFirstKey() else keyboardToggle.requestFocus()
        }

        keyboardToggle.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val pos = chain.indexOf(keyboardToggle)
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    focusChain(pos + 1); true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    focusChain(pos - 1); true
                }
                else -> false
            }
        }

        fields.forEach { f ->
            val pos = chain.indexOf(f)
            f.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        focusChain(chain.indexOf(f) + 1)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        focusChain(chain.indexOf(f) - 1)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        // 确定键：键盘已展开则进自绘键盘（不进系统输入法）；收起时按链往下走一格
                        if (keyboard.visibility == View.VISIBLE) keyboard.focusFirstKey()
                        else focusChain(chain.indexOf(f) + 1)
                        true
                    }
                    KeyEvent.KEYCODE_BACK -> false   // 让对话框能正常关闭
                    // 其余按键一律吞掉：EditText 自身会把字符键当文字插入，
                    // 造成同一次输入落到多个框里；文字只允许自绘键盘写入。
                    else -> true
                }
            }
        }

        remember.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    focusChain(chain.indexOf(remember) + 1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    focusChain(chain.indexOf(remember) - 1)
                    true
                }
                else -> false
            }
        }

        // 底部按钮：左右在三个按钮间切换，上下回到键盘 / 离开对话框
        val buttonRow = listOf(submit, switch, cancel)
        buttonRow.forEachIndexed { idx, btn ->
            btn.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        buttonRow.getOrNull(idx - 1)?.requestFocus(); true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        buttonRow.getOrNull(idx + 1)?.requestFocus(); true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (keyboard.visibility == View.VISIBLE) keyboard.focusLastKey()
                        else keyboardToggle.requestFocus()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        switch.requestFocus(); true
                    }
                    else -> false
                }
            }
        }

        // ---------- 提交 ----------
        var busy = false
        fun setStatus(text: String) {
            status.text = text
        }

        submit.setOnClickListener {
            if (busy) return@setOnClickListener
            val acc = account.text.toString().trim()
            val pwd = password.text.toString()
            if (acc.isEmpty()) { setStatus("请输入账号"); return@setOnClickListener }
            if (pwd.length < 6) { setStatus("密码至少 6 位"); return@setOnClickListener }
            busy = true
            submit.isEnabled = false
            switch.isEnabled = false
            cancel.isEnabled = false
            setStatus(if (registration) "正在注册…" else "正在登录…")
            io.execute {
                val outcome = try {
                    if (registration) {
                        val msg = YcAccount.register(activity, acc, pwd, nickname.text.toString().trim())
                        Result.Registered(msg)
                    } else {
                        Result.LoggedIn(YcAccount.login(activity, acc, pwd))
                    }
                } catch (e: Exception) {
                    e
                }
                activity.runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    busy = false
                    submit.isEnabled = true
                    switch.isEnabled = true
                    cancel.isEnabled = true
                    when (outcome) {
                        is Result.LoggedIn -> {
                            YcAccount.saveCredentials(activity, acc, pwd, remember.isChecked)
                            onResult(outcome)
                            dialog.dismiss()
                        }
                        is Result.Registered -> {
                            // 注册成功：回到登录态，账号保留，直接输密码登录
                            dialog.dismiss()
                            form(
                                activity, false, acc, "",
                                remember.isChecked,
                                outcome.message + "，请登录",
                                onResult,
                            )
                        }
                        is Exception -> setStatus(outcome.message ?: "操作失败")
                        else -> setStatus("操作失败")
                    }
                }
            }
        }

        switch.setOnClickListener {
            dialog.dismiss()
            form(
                activity, !registration,
                account.text.toString().trim(),
                password.text.toString(),
                remember.isChecked,
                null,
                onResult,
            )
        }
        cancel.setOnClickListener {
            onResult(null)
            dialog.dismiss()
        }
        dialog.setOnDismissListener { password.text.clear() }

        // ---------- 初始状态 ----------
        setStatus(
            statusMessage ?: if (registration)
                "账号 3-20 位字母数字，密码至少 6 位"
            else
                "使用 YC 账号登录后即可点歌"
        )
        syncCaption()

        dialog.setOnShowListener {
            account.requestFocus()
        }
        dialog.show()
    }
}

/**
 * 自绘遥控键盘：数字 + 字母 + 功能键（⇧ 大小写 / 空格 / ⌫ 退格 / 清空 / 完成）。
 *
 * 焦点路由手写：Android 的 FocusFinder 只在焦点视图边界外找候选，
 * 同一行内的相邻键几何上互相挨着，键与键之间的方向跳转必须自己算。
 */
class YcKeyboard(context: Context) : LinearLayout(context) {

    /** 输入一个字符（字母/数字/空格） */
    var onChar: ((Char) -> Unit)? = null

    /** 退格 */
    var onBackspace: (() -> Unit)? = null

    /** 清空当前输入框 */
    var onClear: (() -> Unit)? = null

    /** 完成输入 */
    var onDone: (() -> Unit)? = null

    /** 在键盘第一行按「上」：跳出键盘回到输入框 */
    var onExitUp: (() -> Unit)? = null

    /** 在键盘最后一行按「下」：跳出键盘到底部按钮 */
    var onExitDown: (() -> Unit)? = null

    private class Key(
        val view: TextView,
        val start: Int,
        val end: Int,
        val base: Char,
        val isChar: Boolean
    )

    private companion object {
        const val COLS = 10
    }

    private val rows = ArrayList<List<Key>>()
    private val capLabel = TextView(context)
    private val capValue = TextView(context)
    private var shift = true
    private var masked = false

    init {
        orientation = VERTICAL

        val cap = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_yc_cap)
            setPadding(dp(14), 0, dp(14), 0)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(34))
        }
        capLabel.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.yc_muted2))
            letterSpacing = 0.1f
            includeFontPadding = false
            maxLines = 1
        }
        capValue.apply {
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        cap.addView(capLabel)
        cap.addView(capValue)
        addView(cap)

        val grid = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        addView(grid)

        buildRows(grid)
        refreshCap("")
    }

    /** 设置当前输入目标（标签 + 已输入内容 + 是否密文显示） */
    fun setTarget(label: String, text: String, masked: Boolean) {
        this.masked = masked
        capLabel.text = label
        refreshCap(text)
    }

    /** 键盘打开后把焦点落到第一个键上 */
    fun focusFirstKey() {
        rows.firstOrNull()?.firstOrNull()?.view?.requestFocus()
    }

    /** 焦点落到键盘最后一行（从底部按钮按「上」时用） */
    fun focusLastKey() {
        rows.lastOrNull()?.firstOrNull()?.view?.requestFocus()
    }

    /** 所有可聚焦的键视图（供外部串焦点链用） */
    fun keyViews(): List<View> = rows.flatMap { row -> row.map { it.view } }

    private fun buildRows(grid: LinearLayout) {
        rows.clear()
        val defs = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J"),
            listOf("K", "L", "M", "N", "O", "P", "Q", "R", "S", "T"),
            listOf("U", "V", "W", "X", "Y", "Z", "⇧", "空格", "⌫", "清空"),
            listOf("完 成")
        )
        val spans = listOf(
            List(10) { 1 },
            List(10) { 1 },
            List(10) { 1 },
            List(10) { 1 },
            List(1) { COLS }
        )

        defs.forEachIndexed { ri, def ->
            val rowLl = LinearLayout(context).apply {
                orientation = HORIZONTAL
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(36)).apply {
                    if (ri != defs.lastIndex) bottomMargin = dp(4)
                }
            }
            val keys = ArrayList<Key>()
            var col = 0
            def.forEachIndexed { ki, label ->
                val span = spans[ri][ki]
                val v = makeKey(label)
                rowLl.addView(
                    v,
                    LayoutParams(0, LayoutParams.MATCH_PARENT, span.toFloat()).apply {
                        if (col + span < COLS) marginEnd = dp(4)
                    }
                )
                val isChar = label.length == 1 && label[0].isLetterOrDigit()
                keys.add(Key(v, col, col + span, label.firstOrNull() ?: ' ', isChar))
                col += span
            }
            grid.addView(rowLl)
            rows.add(keys)
        }
    }

    private fun makeKey(label: String): TextView {
        val isChar = label.length == 1 && label[0].isLetterOrDigit()
        val focused = intArrayOf(android.R.attr.state_focused)
        val pressed = intArrayOf(android.R.attr.state_pressed)
        val normal = intArrayOf()
        val colors = ColorStateList(
            arrayOf(focused, pressed, normal),
            intArrayOf(
                ContextCompat.getColor(context, R.color.yc_accent),
                ContextCompat.getColor(context, R.color.yc_on_accent),
                ContextCompat.getColor(context, if (isChar) R.color.yc_text else R.color.yc_muted)
            )
        )
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_yc_key)
            setTextColor(colors)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isChar) 17f else 13f)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setOnClickListener { onKeyClicked(text.toString()) }
            // 方向键自己路由：键与键几何上互相挨着，系统的 FocusFinder 找不到它们
            // （它只在焦点视图边界之外找候选）；确定键统一在这里触发点击。
            // down/up 都吃掉，避免平台在 key-up 时再 performClick 一次（会连点两下）。
            setOnKeyListener { v, keyCode, event ->
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (event.action == KeyEvent.ACTION_DOWN) routeKey(keyCode, v)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER -> {
                        if (event.action == KeyEvent.ACTION_DOWN) v.performClick()
                        true
                    }
                    KeyEvent.KEYCODE_DEL -> {
                        if (event.action == KeyEvent.ACTION_DOWN) onBackspace?.invoke()
                        true
                    }
                    else -> {
                        // 实体/软键盘的字符键：直接送进当前输入框（模拟器与 PC 键盘可用）
                        val ch = event.unicodeChar
                        if (ch != 0 && ch.toInt().toChar().isLetterOrDigit() && event.action == KeyEvent.ACTION_DOWN) {
                            onChar?.invoke(ch.toInt().toChar())
                            true
                        } else false
                    }
                }
            }
        }
    }

    private fun onKeyClicked(text: String) {
        when {
            text.length == 1 && text[0].isLetterOrDigit() -> onChar?.invoke(text[0])
            text == "⇧" -> { shift = !shift; refreshLetters() }
            text == "空格" -> onChar?.invoke(' ')
            text == "⌫" -> onBackspace?.invoke()
            text == "清空" -> onClear?.invoke()
            text == "完 成" -> onDone?.invoke()
        }
    }

    private fun refreshLetters() {
        rows.forEach { row ->
            row.forEach { key ->
                if (key.isChar && key.base.isLetter()) {
                    key.view.text =
                        (if (shift) key.base.uppercaseChar() else key.base.lowercaseChar()).toString()
                }
            }
        }
    }

    private fun refreshCap(text: String) {
        if (text.isEmpty()) {
            capValue.text = "请输入"
            capValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            capValue.setTextColor(ContextCompat.getColor(context, R.color.yc_muted2))
        } else {
            capValue.text = if (masked) "●".repeat(text.length) else text
            capValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            capValue.setTextColor(ContextCompat.getColor(context, R.color.yc_text))
        }
    }

    /**
     * 键与键之间的方向跳转自己算：
     * 左右在同行内前后移动，上下按列（按当前键的横向中心）找相邻行的键。
     * 第一行按「上」/最后一行按「下」不在键盘内部解决，交给外部（跳出键盘）。
     */
    private fun routeKey(keyCode: Int, current: View): Boolean {
        val (r, idx) = locate(current) ?: return false
        val row = rows[r]
        val key = row[idx]
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> row.getOrNull(idx - 1)?.view?.requestFocus()
            KeyEvent.KEYCODE_DPAD_RIGHT -> row.getOrNull(idx + 1)?.view?.requestFocus()
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (r == 0) onExitUp?.invoke()
                else focusInRow(r - 1, key)?.view?.requestFocus()
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (r == rows.lastIndex) onExitDown?.invoke()
                else focusInRow(r + 1, key)?.view?.requestFocus()
            }
            else -> return false
        }
        return true
    }

    /** 目标行里找横向位置最接近当前键的键 */
    private fun focusInRow(rowIdx: Int, from: Key): Key? {
        val row = rows.getOrNull(rowIdx) ?: return null
        if (from.start == 0 && from.end >= COLS) return row.last()
        val fromCenter = (from.start + from.end) / 2.0
        return row.minByOrNull { kotlin.math.abs((it.start + it.end) / 2.0 - fromCenter) }
    }

    private fun locate(v: View): Pair<Int, Int>? {
        rows.forEachIndexed { ri, row ->
            row.forEachIndexed { ki, key ->
                if (key.view === v) return ri to ki
            }
        }
        return null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}

package com.local.ktv

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Switch

data class SettingsEntry(
    val icon: Int,
    val title: String,
    val subtitle: String = "",
    val actionText: String = "设置",
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    val action: () -> Unit,
)

class SettingsListAdapter(
    private val context: Context,
    private val entries: List<SettingsEntry>,
    private val topFocusId: Int = View.NO_ID,
) : BaseAdapter() {
    private val density = context.resources.displayMetrics.density
    private val actionIds = IntArray(entries.size) { View.generateViewId() }
    val firstActionId: Int
        get() = entries.indexOfFirst { it.enabled }.takeIf { it >= 0 }?.let { actionIds[it] } ?: View.NO_ID

    override fun getCount(): Int = entries.size
    override fun getItem(position: Int): Any = entries[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val entry = entries[position]
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            setBackgroundResource(R.drawable.ott_bg_item)
            isFocusable = false
            isClickable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS

            addView(ImageView(context).apply {
                setImageResource(entry.icon)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }, LinearLayout.LayoutParams(dp(28), dp(28)))

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(entry.title, 16, Color.WHITE), LinearLayout.LayoutParams(-1, 0, 1f))
                if (entry.subtitle.isNotEmpty()) {
                    addView(label(entry.subtitle, 14, Color.rgb(193, 193, 193)), LinearLayout.LayoutParams(-1, 0, 1f))
                }
            }, LinearLayout.LayoutParams(0, dp(72), 1f).apply { marginStart = dp(10) })

            if (entry.checked != null) {
                addView(Switch(context).apply {
                    id = actionIds[position]
                    nextFocusUpId = prevEnabledActionId(position)
                    nextFocusDownId = nextEnabledActionId(position)
                    isChecked = entry.checked
                    showText = false
                    setAccessibleFocus(
                        "focus:settings:${entry.title}",
                        "${entry.title}${entry.subtitle.takeIf(String::isNotEmpty)?.let { "，$it" }.orEmpty()}，${if (entry.checked) "已开启" else "已关闭"}",
                    )
                    isEnabled = entry.enabled
                    isFocusable = entry.enabled
                    isFocusableInTouchMode = false
                    alpha = if (entry.enabled) 1f else 0.45f
                    if (entry.enabled) {
                        setOnClickListener {
                            entry.action()
                            post { requestFocus() }
                        }
                    }
                    TvFocusStyler.installAction(this)
                }, LinearLayout.LayoutParams(dp(70), dp(42)))
            } else {
                addView(label(entry.actionText, 16, if (entry.enabled) Color.WHITE else Color.rgb(160, 160, 160)).apply {
                    id = actionIds[position]
                    nextFocusUpId = prevEnabledActionId(position)
                    nextFocusDownId = nextEnabledActionId(position)
                    setAccessibleFocus(
                        "focus:settings:${entry.title}",
                        "${entry.title}${entry.subtitle.takeIf(String::isNotEmpty)?.let { "，$it" }.orEmpty()}，${entry.actionText}",
                    )
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_btn_glass)
                    isEnabled = entry.enabled
                    isFocusable = entry.enabled
                    isFocusableInTouchMode = false
                    isClickable = entry.enabled
                    alpha = if (entry.enabled) 1f else 0.45f
                    if (entry.enabled) {
                        setOnClickListener { entry.action() }
                        TvFocusStyler.install(this)
                    }
                }, LinearLayout.LayoutParams(dp(130), dp(33)))
            }
        }
    }

    private fun prevEnabledActionId(position: Int): Int {
        for (i in position - 1 downTo 0) {
            if (entries[i].enabled) return actionIds[i]
        }
        return if (topFocusId != View.NO_ID) topFocusId else actionIds[position]
    }

    private fun nextEnabledActionId(position: Int): Int {
        for (i in position + 1 until entries.size) {
            if (entries[i].enabled) return actionIds[i]
        }
        return actionIds[position]
    }

    fun requestInitialFocus(list: ListView, onTargetReady: (View) -> Unit = {}) {
        val target = entries.indexOfFirst { it.enabled }.takeIf { it >= 0 } ?: return
        requestFocusAt(list, target, onTargetReady)
    }

    fun positionForMarker(marker: String): Int? {
        val prefix = "focus:settings:"
        if (!marker.startsWith(prefix)) return null
        val title = marker.removePrefix(prefix)
        return entries.indexOfFirst { it.title == title }.takeIf { it >= 0 }
    }

    fun requestFocusAt(list: ListView, position: Int, onTargetReady: (View) -> Unit = {}) {
        if (position !in entries.indices) return
        list.itemsCanFocus = true
        list.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        list.setSelection(position)
        list.post {
            val rowIndex = position - list.firstVisiblePosition
            val row = list.getChildAt(rowIndex) as? ViewGroup
            row?.getChildAt(row.childCount - 1)?.let {
                onTargetReady(it)
                if (it.requestFocus() || it.requestFocusFromTouch()) {
                    it.refreshDrawableState()
                    it.jumpDrawablesToCurrentState()
                    it.invalidate()
                }
            }
        }
    }

    private fun label(value: String, size: Int, color: Int) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

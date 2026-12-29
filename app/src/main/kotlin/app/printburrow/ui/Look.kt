package app.printburrow.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import app.printburrow.R

/*
 * The look: earth, leaves and paper. Nothing is a perfect rectangle: corners differ a little, as if cut by hand.
 * Everything is made of plain Android views, so it is the same, and light, on a phone from 2014.
 */

val Context.dense get() = resources.displayMetrics.density
fun Context.dp(v: Int) = (v * dense + 0.5f).toInt()
fun View.dp(v: Int) = context.dp(v)
@Suppress("DEPRECATION") fun Context.tint(id: Int) = resources.getColor(id)

enum class Shape(vararg val corners: Int) { CARD(26, 20, 28, 18), CARD2(19, 27, 20, 29), BUTTON(24, 28, 22, 27), CHIP(14, 17, 13, 18) }

fun Context.pebble(colour: Int, shape: Shape, line: Int = 0): GradientDrawable = GradientDrawable().apply {
    setColor(colour)
    cornerRadii = shape.corners.flatMap { listOf(it * dense, it * dense) }.toFloatArray()
    if (line != 0) setStroke(dp(2), line)
}

fun Context.pressable(back: Drawable, shape: Shape): Drawable =
    RippleDrawable(ColorStateList.valueOf(tint(R.color.ink) and 0xffffff or 0x22000000), back, pebble(-1, shape))

fun Context.text(s: CharSequence, size: Float = 16f, colour: Int = R.color.ink, bold: Boolean = false) = TextView(this).apply {
    text = s; textSize = size; setTextColor(tint(colour)); setLineSpacing(0f, 1.16f)
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun Context.heading(s: CharSequence, size: Float = 22f) = TextView(this).apply {
    text = s; textSize = size; setTextColor(tint(R.color.ink)); typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
    if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
}

fun Context.column(pad: Int = 0, block: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(pad), dp(pad), dp(pad), dp(pad)); block() }
fun Context.row(block: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; isBaselineAligned = false; block() }

/** Adds a view under or beside the last one, with [gap] before it. A [weight] makes it take the free width of a row. */
fun <V : View> LinearLayout.put(v: V, gap: Int = 0, weight: Float = 0f, wide: Boolean = orientation == LinearLayout.VERTICAL): V {
    val across = orientation == LinearLayout.HORIZONTAL
    addView(v, LinearLayout.LayoutParams(if (weight > 0) 0 else if (wide) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
        if (across) marginStart = dp(gap) else topMargin = dp(gap)
    })
    return v
}

fun Context.card(shape: Shape = Shape.CARD, colour: Int = R.color.card, block: LinearLayout.() -> Unit) = column(18) { background = pebble(tint(colour), shape); block() }

enum class Kind { MAIN, QUIET, WARM }

fun Context.button(label: String, kind: Kind = Kind.MAIN, tap: () -> Unit) = TextView(this).apply {
    text = label; textSize = 16.5f; gravity = Gravity.CENTER
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    minHeight = dp(52); setPadding(dp(22), dp(13), dp(22), dp(13))
    val back = when (kind) { Kind.MAIN -> R.color.leaf; Kind.QUIET -> R.color.sprout; Kind.WARM -> R.color.blush }
    setTextColor(tint(when (kind) { Kind.MAIN -> R.color.on_leaf; Kind.QUIET -> R.color.ink; Kind.WARM -> R.color.ink }))
    background = pressable(pebble(tint(back), Shape.BUTTON), Shape.BUTTON)
    act(tap)
}

/** Makes any view a button, also for people who use a screen reader or a keyboard. */
@SuppressLint("ClickableViewAccessibility")
fun View.act(tap: () -> Unit) {
    isClickable = true; isFocusable = true
    setOnClickListener { tap() }
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) { super.onInitializeAccessibilityNodeInfo(host, info); info.className = "android.widget.Button" }
    }
}

/** A line with a switch; the whole line can be tapped. */
fun Context.toggle(title: String, about: String?, on: Boolean, change: (Boolean) -> Unit) = row {
    minimumHeight = dp(56)
    put(column { put(text(title, 16.5f)); if (about != null) put(text(about, 14f, R.color.soft), 2) }, weight = 1f)
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    val s = Switch(context).apply {
        isChecked = on; contentDescription = title
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        if (Build.VERSION.SDK_INT >= 23) {
            thumbTintList = ColorStateList(states, intArrayOf(tint(R.color.leaf), tint(R.color.soft)))
            trackTintList = ColorStateList(states, intArrayOf(tint(R.color.leaf), tint(R.color.soft)))
        }
        setOnCheckedChangeListener { _: CompoundButton, v: Boolean -> change(v) }
    }
    put(s, 12)
    setOnClickListener { s.toggle() }
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

/** A few choices as pebbles side by side; they wrap onto more lines when needed. */
fun <T> Context.choice(options: List<Pair<T, String>>, chosen: T, pick: (T) -> Unit): View = Flow(this, dp(8)).apply {
    options.forEach { (value, label) ->
        val on = value == chosen
        addView(TextView(context).apply {
            text = label; textSize = 15f; minHeight = dp(48); gravity = Gravity.CENTER; setPadding(dp(17), dp(8), dp(17), dp(8))
            setTextColor(tint(if (on) R.color.on_leaf else R.color.ink))
            background = pressable(pebble(tint(if (on) R.color.leaf else R.color.sand), Shape.CHIP), Shape.CHIP)
            act { if (!isSelected) { for (i in 0 until childCount) paint(getChildAt(i) as TextView, getChildAt(i) === this); pick(value) } }
            isSelected = on
        })
    }
}

private fun paint(v: TextView, on: Boolean) {
    v.isSelected = on
    v.setTextColor(v.context.tint(if (on) R.color.on_leaf else R.color.ink))
    v.background = v.context.pressable(v.context.pebble(v.context.tint(if (on) R.color.leaf else R.color.sand), Shape.CHIP), Shape.CHIP)
}

/** Puts children in lines, like words. */
class Flow(context: Context, private val gap: Int) : ViewGroup(context) {
    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        var x = 0; var y = 0; var line = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + c.measuredWidth > width) { x = 0; y += line + gap; line = 0 }
            x += c.measuredWidth + gap; line = maxOf(line, c.measuredHeight)
        }
        setMeasuredDimension(width, y + line)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l
        val rtl = layoutDirection == View.LAYOUT_DIRECTION_RTL
        var x = 0; var y = 0; var line = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x > 0 && x + c.measuredWidth > width) { x = 0; y += line + gap; line = 0 }
            val at = if (rtl) width - x - c.measuredWidth else x
            c.layout(at, y, at + c.measuredWidth, y + c.measuredHeight)
            x += c.measuredWidth + gap; line = maxOf(line, c.measuredHeight)
        }
    }
}


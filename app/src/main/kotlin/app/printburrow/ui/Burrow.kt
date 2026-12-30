package app.printburrow.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import app.printburrow.Mood
import app.printburrow.R
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The picture at the top: a printer living in a hill, with a sprout that sways. Paper comes out while printing,
 * the sprout droops when something is wrong, and it is night when printing is off.
 */
class Burrow(context: Context) : View(context) {
    var mood = Mood.WAITING
        set(v) { if (field != v) { field = v; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; stir() } }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val path = Path()
    private val big = Path()
    private val scale = Matrix()
    private val box = RectF()
    private val back = context.tint(R.color.ground); private val far = context.tint(R.color.hill_far); private val near = context.tint(R.color.hill)
    private val leaf = context.tint(R.color.leaf); private val clay = context.tint(R.color.clay); private val sand = context.tint(R.color.sand)
    private val dark = 0xff3b3225.toInt(); private val body = 0xfff3dccb.toInt(); private val paper = 0xfffffdf6.toInt(); private val glow = 0xfff2c879.toInt()
    private var droop = 0f
    private var shown = false

    /** Still when the person has switched animations off, or to save the battery. */
    private fun still(): Boolean {
        val off = if (Build.VERSION.SDK_INT >= 26) !ValueAnimator.areAnimatorsEnabled() else Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        return off || (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
    }
    private var frozen = true

    // Time in the picture. It runs slower and slower and stops when nothing has happened for a while: drawing it all day
    // would keep an old phone warm for nothing.
    private var time = 0.0
    private var pace = 0f
    private var drawnAt = 0L
    private var stirredAt = 0L
    /** Something happened: move for a while. */
    fun stir() { stirredAt = SystemClock.uptimeMillis(); invalidate() }
    private fun moment(): Float {
        val now = SystemClock.uptimeMillis()
        val passed = (now - drawnAt).coerceIn(0, 100) / 1000f
        drawnAt = now
        val awake = mood == Mood.BUSY || now - stirredAt < AWAKE_MS
        pace = if (awake) min(1f, pace + passed / 0.8f) else max(0f, pace - passed / 4f)
        time = (time + passed * pace) % 3600
        return time.toFloat()
    }

    override fun onWindowVisibilityChanged(v: Int) { super.onWindowVisibilityChanged(v); shown = v == VISIBLE; if (shown) { frozen = still(); stir() } }

    override fun onMeasure(w: Int, h: Int) { val width = MeasureSpec.getSize(w); setMeasuredDimension(width, min(dp(236), (width * 0.6f).toInt())) }

    override fun onDraw(c: Canvas) {
        val t = if (frozen) 0f else moment()
        val w = width.toFloat(); val h = height.toFloat()
        val u = h / 100f // Everything below is drawn on a field 100 high.
        val mid = w / 2 / u
        fun wave(speed: Float, phase: Float = 0f) = sin(t * speed + phase)
        scale.setScale(u, u)
        // Shapes are enlarged before drawing, not by the canvas: older Android would draw them small and blow them up.
        fun shape(p: Paint = fill) { path.transform(scale, big); c.drawPath(big, p) }
        fun circle(x: Float, y: Float, r: Float) = c.drawCircle(x * u, y * u, r * u, fill)
        fun bar(l: Float, t: Float, r: Float, b: Float, round: Float) { box.set(l * u, t * u, r * u, b * u); c.drawRoundRect(box, round * u, round * u, fill) }

        // Sun or moon
        fill.color = if (mood == Mood.ASLEEP) sand else glow; fill.alpha = if (mood == Mood.ASLEEP) 255 else 150
        circle(mid + 47, 21 + wave(0.35f) * 1.2f, 9.5f)
        if (mood == Mood.ASLEEP) { fill.color = back; circle(mid + 51, 18 + wave(0.35f) * 1.2f, 8.5f) }
        fill.alpha = 255

        // Hills, breathing slowly
        fun hill(top: Float, centre: Float, reach: Float, colour: Int) {
            path.reset(); path.moveTo(centre - reach, 104f)
            path.cubicTo(centre - reach * 0.72f, top + 26, centre - reach * 0.42f, top, centre, top)
            path.cubicTo(centre + reach * 0.46f, top, centre + reach * 0.74f, top + 30, centre + reach, 104f)
            path.close(); fill.color = colour; shape()
        }
        // On a tablet there is room for more of them.
        var aside = 150f; var n = 0
        while (aside - 80 < mid) { hill(66f - n % 2 * 7 + wave(0.4f, aside), mid - aside, 84f, far); hill(61f + n % 2 * 8 + wave(0.45f, -aside), mid + aside + 6, 88f, far); aside += 92; n++ }
        hill(50 + wave(0.5f), mid - 58, 82f, far)
        hill(56 + wave(0.42f, 1f), mid + 62, 78f, far)
        hill(27 + wave(0.6f, 2f) * 0.8f, mid, 82f, near)

        // Sprout
        droop += ((if (mood == Mood.TROUBLE || mood == Mood.ASLEEP) 1f else 0f) - droop) * if (frozen) 1f else 0.06f
        val lean = wave(1.1f) * 1.6f + droop * 5
        val rootY = 29f; val tipX = mid + lean; val tipY = 14.5f + droop * 4
        line.color = leaf; line.strokeWidth = 1.7f * u
        path.reset(); path.moveTo(mid, rootY); path.quadTo(mid - 0.5f, 21f, tipX, tipY); shape(line)
        fill.color = leaf
        for (side in intArrayOf(-1, 1)) {
            c.save(); c.translate(tipX * u, (tipY + 1) * u)
            c.rotate(side * (wave(1.4f, side.toFloat()) * 5 + droop * 42))
            path.reset(); path.moveTo(0f, 0f); path.cubicTo(side * 4f, -8f, side * 11f, -9f, side * 15f, -7f); path.cubicTo(side * 13f, -1f, side * 7f, 3f, 0f, 0f); shape()
            c.restore()
        }

        // The burrow
        path.reset(); path.moveTo(mid - 31, 92f); path.cubicTo(mid - 34, 60f, mid - 21, 43f, mid, 43f); path.cubicTo(mid + 22, 43f, mid + 33, 60f, mid + 31, 92f); path.close()
        fill.color = dark; shape()
        if (mood != Mood.ASLEEP) { fill.color = glow; fill.alpha = 38; circle(mid, 66f, 21 + wave(0.9f)); fill.alpha = 255 }

        // The printer. The sheet going in at the back:
        fill.color = paper
        val pull = if (mood == Mood.BUSY && !frozen) (t * 0.55f) % 1f else 0f
        bar(mid - 11, 51f + pull * 9, mid + 11, 70f, 1.5f)
        // the sheet coming out:
        val out = when (mood) { Mood.BUSY -> if (frozen) 0.7f else pull; Mood.READY -> 0.55f; else -> 0f }
        fill.color = body
        path.reset(); path.addRoundRect(RectF(mid - 20, 63f, mid + 20, 83f), floatArrayOf(7f, 6f, 6f, 7f, 4f, 4f, 5f, 4f), Path.Direction.CW); shape()
        fill.color = dark; bar(mid - 14, 74.5f, mid + 14, 77f, 1.2f)
        if (out > 0) {
            fill.color = paper; bar(mid - 11.5f, 75.5f, mid + 11.5f, 76f + out * 18, 1.2f)
            line.color = near; line.strokeWidth = 1.1f * u
            for (i in 0..2) { val y = 80f + i * 4; if (y < 74 + out * 18) c.drawLine((mid - 7.5f) * u, y * u, (mid + if (i == 2) 1f else 7.5f) * u, y * u, line) }
        }
        // Lamp
        fill.color = when (mood) { Mood.TROUBLE -> clay; Mood.READY, Mood.BUSY -> 0xff6f9a5e.toInt(); else -> 0xffb9a98c.toInt() }
        circle(mid + 15, 68.5f, 1.7f + if (mood == Mood.TROUBLE) wave((PI * 1.2).toFloat()) * 0.35f else 0f)

        // Ground in front
        path.reset(); path.moveTo(-5f, 104f); path.lineTo(-5f, 94f); path.quadTo(mid * 0.6f, 89 + wave(0.5f) * 0.6f, mid, 93f); path.quadTo(mid * 1.5f, 97f, mid * 2 + 5, 92f); path.lineTo(mid * 2 + 5, 104f); path.close()
        fill.color = near; shape()
        // The field ends in a soft line, not a straight one.
        path.reset(); path.moveTo(-5f, 106f); path.lineTo(-5f, 95.5f); path.cubicTo(mid * 0.5f, 99f, mid * 0.8f, 100.5f, mid * 1.1f, 98.5f); path.cubicTo(mid * 1.5f, 96f, mid * 1.8f, 97f, mid * 2 + 5, 99.5f); path.lineTo(mid * 2 + 5, 106f); path.close()
        fill.color = back; shape()
        if (shown && !frozen && pace > 0f) postInvalidateDelayed(if (mood == Mood.BUSY) 33 else 50)
    }

    private companion object { const val AWAKE_MS = 20_000L }
}

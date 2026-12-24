package io.github.kabellosan.p3dj

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** What the two birds on the wire are up to. */
enum class Birds {
    /** Nothing is on. */ ASLEEP,
    /** The hosts are on. */ CHATTING,
    /** The radio plays a song, and they'd rather it didn't. */ SULKING,
    /** Your Spotify is on. */ DANCING,
    /** One of DR's shows is on. */ LISTENING,
}

enum class Sky(val top: Int, val low: Int, val far: Int, val near: Int, val dark: Boolean) {
    DAWN(0xFFF4917F.toInt(), 0xFFFFE3A8.toInt(), 0xFFE58F7F.toInt(), 0xFF7A5A78.toInt(), false),
    DAY(0xFF62BBD3.toInt(), 0xFFFFF0CB.toInt(), 0xFF93CBBB.toInt(), 0xFF3F8C82.toInt(), false),
    DUSK(0xFF34427F.toInt(), 0xFFFFA583.toInt(), 0xFF8E628C.toInt(), 0xFF3B4870.toInt(), true),
    NIGHT(0xFF0D1838.toInt(), 0xFF3D5F8E.toInt(), 0xFF2B4A77.toInt(), 0xFF1B3A56.toInt(), true),
    /** Your Spotify is on: northern lights. */
    AURORA(0xFF0B2F45.toInt(), 0xFF5CC7A5.toInt(), 0xFF2F8A8A.toInt(), 0xFF1C5C66.toInt(), true);

    companion object {
        fun at(hour: Int) = when (hour) { in 5..8 -> DAWN; in 9..15 -> DAY; in 16..19 -> DUSK; else -> NIGHT }
    }
}

/**
 * The picture on top: a mushroom house with a radio mast, and the two hosts as birds on the wire.
 * Everything is placed from the bottom up, so it fits under a speech bubble of any height.
 * Moves only while it can be seen, and not at all when the phone has animations switched off.
 */
class Scene(context: Context) : View(context) {
    /** How much room the birds, the house and the hill need below the speech bubble. */
    companion object { const val ROOM = 186 }

    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()
    private val box = RectF()
    private val seen = Rect()

    private var birds = Birds.ASLEEP
    private var sky = Sky.NIGHT
    private var bigSun = false
    val dark get() = sky.dark
    private var now4 = colours(sky)
    private var from4 = now4
    private var changedAt = 0L
    private var hopAt = 0L
    private val born = SystemClock.uptimeMillis()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    private fun colours(s: Sky) = intArrayOf(s.top, s.low, s.far, s.near)

    fun show(birds: Birds, sky: Sky, bigSun: Boolean) {
        if (birds == this.birds && sky == this.sky && bigSun == this.bigSun) return
        val t = SystemClock.uptimeMillis()
        if (birds != this.birds) hopAt = t
        if (sky != this.sky) { from4 = now4.copyOf(); changedAt = t }
        this.birds = birds; this.sky = sky; this.bigSun = bigSun
        invalidate()
    }

    fun hop() { hopAt = SystemClock.uptimeMillis(); invalidate() }

    private val again = Runnable { invalidate() }
    override fun onDetachedFromWindow() { removeCallbacks(again); super.onDetachedFromWindow() }
    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        removeCallbacks(again)
        if (v == VISIBLE) invalidate()
    }

    private fun Float.dp() = this * d
    private fun Int.dp() = this * d

    override fun onDraw(c: Canvas) {
        val ms = SystemClock.uptimeMillis()
        val moving = ValueAnimator.areAnimatorsEnabled()
        val t = if (moving) (ms - born) / 1000f else 2.2f
        val p = if (moving) ((ms - changedAt) / 900f).coerceIn(0f, 1f) else 1f
        val to = colours(sky)
        now4 = IntArray(4) { Look.mix(from4[it], to[it], p) }
        val w = width.toFloat(); val h = height.toFloat()

        fill.shader = LinearGradient(0f, 0f, 0f, h, now4[0], now4[1], Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, fill)
        fill.shader = null
        if (sky == Sky.AURORA) aurora(c, w, h, t, p)
        if (sky == Sky.NIGHT || sky == Sky.AURORA || sky == Sky.DUSK) stars(c, w, h, t, if (sky == Sky.DUSK) 0.35f * p else p)
        when {
            bigSun && sky == Sky.DAWN -> sun(c, w * 0.6f, h - 82.dp(), 74.dp(), t, face = true)
            sky.dark -> moon(c, w * 0.87f, h - 158.dp(), 17.dp())
            else -> sun(c, w * 0.88f, h - 152.dp(), 17.dp(), t, face = false)
        }
        if (!sky.dark) { cloud(c, wrap(w * 0.15f + t * 3.dp(), w), h - 170.dp(), 1f); cloud(c, wrap(w * 0.7f + t * 2.dp(), w), h - 122.dp(), 0.7f) }
        hill(c, w, h, 88f, 62f, 0.9f, now4[2])
        hill(c, w, h, 46f, 84f, 0.35f, now4[3])
        trees(c, w, h)
        val december = Calendar.getInstance().get(Calendar.MONTH) == Calendar.DECEMBER

        // The wire goes from the mast on the house to a pole on the right.
        val hx = max(w * 0.17f, 58.dp()); val px = w - max(w * 0.07f, 22.dp())
        val wireL = h - 128.dp(); val wireR = h - 112.dp(); val sag = 16.dp()
        fun wireY(x: Float): Float { val u = (x - hx) / (px - hx); return wireL + (wireR - wireL) * u + 4 * sag * u * (1 - u) }
        pole(c, px, wireR, h)
        house(c, hx, h - 40.dp(), wireL, t, december)
        line.color = Look.INK; line.strokeWidth = 2.2f.dp()
        path.rewind(); path.moveTo(hx, wireL); path.quadTo((hx + px) / 2, (wireL + wireR) / 2 + 2 * sag, px, wireR); c.drawPath(path, line)
        if (december) lights(c, hx, px, t, ::wireY)

        val sinceHop = if (moving) (ms - hopAt) / 1000f else 9f
        fun hop(delay: Float): Float { val u = (sinceHop - delay) / 0.42f; return if (u in 0f..1f) 4 * u * (1 - u) * 20.dp() else 0f }
        val ax = hx + (px - hx) * 0.45f; val bx = ax + max(74.dp(), (px - hx) * 0.27f).coerceAtMost(px - 34.dp() - ax)
        bird(c, ax, wireY(ax), 1f, 0xFFF0604D.toInt(), 0xFFFFD9BF.toInt(), 0xFFC4433A.toInt(), t, 0f, right = true, hop(0f), december)
        bird(c, bx, wireY(bx), 0.86f, 0xFF3F9FB8.toInt(), 0xFFD8F1EC.toInt(), 0xFF2C7891.toInt(), t, 1.7f, right = false, hop(0.14f), december)

        when (birds) {
            Birds.ASLEEP -> snores(c, bx + 26.dp(), wireY(bx) - 56.dp(), t)
            Birds.DANCING -> notes(c, hx + 26.dp(), h - 118.dp(), t, Look.CREAM, up = true)
            Birds.SULKING -> notes(c, hx + 22.dp(), h - 140.dp(), t, Look.INK, up = false)
            else -> {}
        }
        ground(c, w, h, december)
        if (december) snow(c, w, h, t)

        if (moving) {
            removeCallbacks(again)
            // Off the screen it only looks now and then if it's back.
            postDelayed(again, if (getLocalVisibleRect(seen)) 33 else 400)
        }
    }

    private fun wrap(x: Float, w: Float) = (x % (w + 120.dp())) - 60.dp()

    private fun aurora(c: Canvas, w: Float, h: Float, t: Float, a: Float) {
        for (i in 0..2) {
            val y = h * (0.2f + i * 0.17f); val amp = 16.dp()
            path.rewind(); path.moveTo(0f, y)
            for (k in 0..12) path.lineTo(w * k / 12, y + amp * sin(k * 0.75f + t * 0.35f + i * 1.9f))
            for (k in 12 downTo 0) path.lineTo(w * k / 12, y + 46.dp() + amp * sin(k * 0.6f + t * 0.28f + i * 2.3f))
            path.close()
            fill.color = Look.fade(if (i == 1) 0xFFF6D37A.toInt() else Look.MINT, (if (i == 1) 0.13f else 0.2f) * a)
            c.drawPath(path, fill)
        }
    }

    private fun stars(c: Canvas, w: Float, h: Float, t: Float, a: Float) {
        for (i in 0 until 34) {
            val x = w * ((i * 0.6180f + 0.07f) % 1f); val y = (h - 95.dp()) * ((i * 0.3819f + 0.03f) % 1f)
            fill.color = Look.fade(Look.CREAM, a * (0.45f + 0.4f * sin(t * (0.6f + i % 5 * 0.23f) + i)))
            val r = (if (i % 6 == 0) 2.6f else 1.3f).dp()
            if (i % 6 == 0) sparkle(c, x, y, r * 1.9f) else c.drawCircle(x, y, r, fill)
        }
    }

    private fun sparkle(c: Canvas, x: Float, y: Float, r: Float) {
        path.rewind(); path.moveTo(x, y - r)
        path.quadTo(x, y, x + r, y); path.quadTo(x, y, x, y + r); path.quadTo(x, y, x - r, y); path.quadTo(x, y, x, y - r)
        c.drawPath(path, fill)
    }

    private fun sun(c: Canvas, x: Float, y: Float, r: Float, t: Float, face: Boolean) {
        line.color = Look.fade(Look.CREAM, 0.65f); line.strokeWidth = r * 0.07f + 1.dp()
        for (i in 0 until 18) {
            val a = (i / 18f * 2 * PI + t * 0.05).toFloat(); val r1 = r * 1.16f; val r2 = r * (if (i % 2 == 0) 1.42f else 1.29f)
            c.drawLine(x + r1 * cos(a), y + r1 * sin(a), x + r2 * cos(a), y + r2 * sin(a), line)
        }
        fill.color = Look.BUTTER; c.drawCircle(x, y, r, fill)
        if (!face) return
        // Still waking up: heavy eyes and rosy cheeks, looking over the wire.
        fill.color = 0xFFFF9E6B.toInt()
        c.drawCircle(x - r * 0.6f, y - r * 0.12f, r * 0.12f, fill); c.drawCircle(x + r * 0.6f, y - r * 0.12f, r * 0.12f, fill)
    }

    private fun moon(c: Canvas, x: Float, y: Float, r: Float) {
        fill.color = Look.fade(Look.CREAM, 0.12f); c.drawCircle(x, y, r * 1.7f, fill)
        path.rewind()
        box.set(x - r, y - r, x + r, y + r); path.arcTo(box, 60f, 240f, true)
        path.quadTo(x - r * 0.35f, y, x + r * 0.5f, y + r * 0.87f); path.close()
        fill.color = 0xFFFFE7AE.toInt(); c.drawPath(path, fill)
    }

    private fun cloud(c: Canvas, x: Float, y: Float, s: Float) {
        fill.color = Look.fade(0xFFFFFFFF.toInt(), 0.6f)
        path.rewind(); val u = s * d
        path.moveTo(x - 34 * u, y)
        path.cubicTo(x - 40 * u, y - 16 * u, x - 20 * u, y - 20 * u, x - 15 * u, y - 13 * u)
        path.cubicTo(x - 10 * u, y - 30 * u, x + 14 * u, y - 28 * u, x + 15 * u, y - 13 * u)
        path.cubicTo(x + 28 * u, y - 20 * u, x + 40 * u, y - 8 * u, x + 34 * u, y)
        path.close(); c.drawPath(path, fill)
    }

    private fun hill(c: Canvas, w: Float, h: Float, left: Float, right: Float, bend: Float, color: Int) {
        path.rewind(); path.moveTo(0f, h); path.lineTo(0f, h - left.dp())
        path.cubicTo(w * 0.3f, h - (left + 36 * bend).dp(), w * 0.55f, h - (right - 44 * bend).dp(), w, h - right.dp())
        path.lineTo(w, h); path.close()
        fill.color = color; c.drawPath(path, fill)
    }

    private fun trees(c: Canvas, w: Float, h: Float) {
        for ((x, s) in listOf(0.44f to 0.8f, 0.5f to 1.05f, 0.955f to 1.2f, 0.36f to 0.6f)) {
            val y = h - 44.dp(); val r = 13.dp() * s; val cx = w * x
            line.color = Look.mix(now4[3], Look.INK, 0.45f); line.strokeWidth = 2.5f.dp()
            c.drawLine(cx, y, cx, y - r * 1.6f, line)
            fill.color = Look.mix(now4[3], Look.GROUND, 0.45f); box.set(cx - r, y - r * 3.6f, cx + r, y - r * 0.8f); c.drawOval(box, fill)
            fill.color = Look.mix(now4[3], Look.CREAM, 0.12f); box.set(cx - r * 0.1f, y - r * 3.2f, cx + r * 0.7f, y - r * 1.7f); c.drawOval(box, fill)
        }
    }

    private fun pole(c: Canvas, x: Float, top: Float, h: Float) {
        line.color = 0xFF5B3B3C.toInt(); line.strokeWidth = 6.dp()
        c.drawLine(x, h, x, top - 8.dp(), line)
        line.strokeWidth = 4.dp(); c.drawLine(x - 12.dp(), top, x + 12.dp(), top, line)
    }

    private fun house(c: Canvas, x: Float, base: Float, mast: Float, t: Float, december: Boolean) {
        val awake = birds != Birds.ASLEEP
        val capY = base - 40.dp()
        // Radio waves off the mast while the radio is what you hear.
        if (birds == Birds.CHATTING || birds == Birds.SULKING) for (i in 0..2) {
            val u = (t * 0.55f + i / 3f) % 1f
            line.color = Look.fade(Look.CREAM, 0.75f * (1 - u)); line.strokeWidth = 2.5f.dp()
            val r = (8 + 32 * u).dp(); box.set(x - r, mast - 6.dp() - r, x + r, mast - 6.dp() + r)
            c.drawArc(box, -45f, 90f, false, line); c.drawArc(box, 135f, 90f, false, line)
        }
        line.color = Look.INK; line.strokeWidth = 3.dp(); c.drawLine(x, capY - 30.dp(), x, mast - 4.dp(), line)
        fill.color = if (awake) Look.BUTTER else Look.SOFT; c.drawCircle(x, mast - 7.dp(), 5.dp(), fill)
        // Stem
        path.rewind(); path.moveTo(x - 21.dp(), capY - 4.dp()); path.cubicTo(x - 18.dp(), base - 20.dp(), x - 26.dp(), base - 4.dp(), x - 28.dp(), base + 8.dp())
        path.lineTo(x + 28.dp(), base + 8.dp()); path.cubicTo(x + 26.dp(), base - 4.dp(), x + 18.dp(), base - 20.dp(), x + 21.dp(), capY - 4.dp()); path.close()
        fill.color = 0xFFFCE6C4.toInt(); c.drawPath(path, fill)
        c.save(); c.clipPath(path); fill.color = Look.fade(0xFFB9785C.toInt(), 0.35f); c.drawRect(x + 9.dp(), capY - 9.dp(), x + 40.dp(), base + 9.dp(), fill)
        fill.color = Look.fade(0xFFB9785C.toInt(), 0.45f); c.drawRect(x - 40.dp(), capY - 9.dp(), x + 40.dp(), capY + 5.dp(), fill); c.restore()
        // Door and window
        fill.color = 0xFF3A6E6B.toInt(); c.drawRoundRect(x - 16.dp(), base - 20.dp(), x - 1.dp(), base + 14.dp(), 7.5f.dp(), 7.5f.dp(), fill)
        fill.color = Look.BUTTER; c.drawCircle(x - 4.5f.dp(), base - 3.dp(), 1.5f.dp(), fill)
        fill.color = if (awake) 0xFFFFDF86.toInt() else 0xFF3B4468.toInt(); c.drawCircle(x + 10.dp(), base - 13.dp(), 6.5f.dp(), fill)
        line.color = 0xFF7A4A3C.toInt(); line.strokeWidth = 1.6f.dp(); c.drawCircle(x + 10.dp(), base - 13.dp(), 6.5f.dp(), line)
        c.drawLine(x + 3.5f.dp(), base - 13.dp(), x + 16.5f.dp(), base - 13.dp(), line); c.drawLine(x + 10.dp(), base - 19.5f.dp(), x + 10.dp(), base - 6.5f.dp(), line)
        // Cap
        path.rewind(); path.moveTo(x - 46.dp(), capY); path.cubicTo(x - 44.dp(), capY - 34.dp(), x - 20.dp(), capY - 46.dp(), x, capY - 46.dp())
        path.cubicTo(x + 20.dp(), capY - 46.dp(), x + 44.dp(), capY - 34.dp(), x + 46.dp(), capY); path.quadTo(x, capY + 13.dp(), x - 46.dp(), capY); path.close()
        fill.color = 0xFFE9503F.toInt(); c.drawPath(path, fill)
        c.save(); c.clipPath(path)
        fill.color = Look.fade(0xFF8E2436.toInt(), 0.45f); c.drawCircle(x + 50.dp(), capY + 2.dp(), 36.dp(), fill)
        fill.color = Look.CREAM
        for ((sx, sy, r) in listOf(Triple(-24f, -15f, 7f), Triple(-4f, -30f, 8f), Triple(6f, -8f, 5f), Triple(25f, -22f, 6f), Triple(-42f, -2f, 5f))) c.drawCircle(x + sx.dp(), capY + sy.dp(), r.dp(), fill)
        if (december) { fill.color = 0xFFFFFFFF.toInt(); box.set(x - 32.dp(), capY - 56.dp(), x + 26.dp(), capY - 35.dp()); c.drawOval(box, fill) }
        c.restore()
    }

    private fun lights(c: Canvas, l: Float, r: Float, t: Float, y: (Float) -> Float) {
        val colors = intArrayOf(Look.BUTTER, Look.CORAL, Look.MINT)
        for (i in 1..9) {
            val x = l + (r - l) * i / 10f; val on = 0.7f + 0.3f * sin(t * 2f + i * 1.3f)
            fill.color = Look.fade(colors[i % 3], 0.25f * on); c.drawCircle(x, y(x) + 7.dp(), 8.dp(), fill)
            fill.color = Look.mix(Look.INK, colors[i % 3], on); box.set(x - 3.dp(), y(x) + 1.dp(), x + 3.dp(), y(x) + 10.dp()); c.drawOval(box, fill)
        }
    }

    /** Stands with its feet at (x, y). Drawn looking right, and mirrored to look left. */
    private fun bird(c: Canvas, x: Float, y: Float, s: Float, body: Int, belly: Int, wing: Int, t: Float, phase: Float, right: Boolean, hop: Float, hat: Boolean) {
        val u = s * d
        c.save()
        c.translate(x, y - hop); if (!right) c.scale(-1f, 1f); c.scale(u, u)
        line.color = 0xFFE09A2B.toInt(); line.strokeWidth = 2.6f
        c.drawLine(-5f, -10f, -5f, 0f, line); c.drawLine(6f, -10f, 6f, 0f, line)
        c.drawLine(-9f, 0.5f, -2f, 0.5f, line); c.drawLine(2f, 0.5f, 10f, 0.5f, line)
        var tilt = 0f; var squash = 1f
        when (birds) {
            Birds.ASLEEP -> squash = 1f + 0.025f * sin(t * 1.6f + phase)
            Birds.CHATTING -> tilt = 3.5f * sin(t * 2.1f + phase)
            Birds.SULKING -> { tilt = 5f; squash = 0.97f }
            Birds.DANCING -> { tilt = 9f * sin(t * 4.2f + phase * 0.4f); squash = 1f + 0.05f * abs(sin(t * 4.2f + phase * 0.4f)) }
            Birds.LISTENING -> tilt = -4f + 2f * sin(t * 0.8f + phase)
        }
        c.rotate(tilt, 0f, -6f); c.scale(2 - squash, squash, 0f, -6f)
        // Tail, body, belly, wing
        path.rewind(); path.moveTo(-18f, -20f); path.lineTo(-43f, -14f); path.lineTo(-38f, -21f); path.lineTo(-42f, -26f); path.lineTo(-18f, -34f); path.close()
        fill.color = wing; c.drawPath(path, fill)
        path.rewind(); path.moveTo(0f, -58f); path.cubicTo(17f, -58f, 26f, -46f, 26f, -30f); path.cubicTo(26f, -14f, 15f, -5f, 0f, -5f)
        path.cubicTo(-17f, -5f, -27f, -16f, -26f, -31f); path.cubicTo(-25f, -47f, -16f, -58f, 0f, -58f); path.close()
        fill.color = body; c.drawPath(path, fill)
        c.save(); c.clipPath(path); fill.color = belly; box.set(-3f, -31f, 33f, 1f); c.drawOval(box, fill); c.restore()
        val flap = if (birds == Birds.DANCING) 24f * abs(sin(t * 4.2f + phase)) else if (birds == Birds.CHATTING) 7f * max(0f, sin(t * 3f + phase * 2)) else 0f
        c.save(); c.rotate(flap, -14f, -30f)
        path.rewind(); path.moveTo(-17f, -33f); path.cubicTo(-4f, -36f, 5f, -28f, 4f, -16f); path.cubicTo(-9f, -11f, -21f, -18f, -17f, -33f); path.close()
        fill.color = wing; c.drawPath(path, fill); c.restore()
        fill.color = Look.fade(0xFFFF8A7A.toInt(), 0.55f); c.drawCircle(8f, -33f, 4f, fill)

        // Beak: they take turns talking
        val talk = if (birds == Birds.CHATTING) { val turn = sin(t * 0.9f) > 0; if (turn == right) 10f * abs(sin(t * 9f)) else 0f } else 0f
        fill.color = 0xFFE09A2B.toInt(); c.save(); c.rotate(talk, 22f, -38f)
        path.rewind(); path.moveTo(21f, -39f); path.lineTo(35f, -37f); path.lineTo(21f, -33f); path.close(); c.drawPath(path, fill); c.restore()
        fill.color = Look.BUTTER; c.save(); c.rotate(-talk, 22f, -38f)
        path.rewind(); path.moveTo(20f, -44f); path.lineTo(37f, -37f); path.lineTo(21f, -37f); path.close(); c.drawPath(path, fill); c.restore()

        // Eyes
        line.color = Look.INK; line.strokeWidth = 2.2f
        val blink = (t + phase * 2) % 4.7f < 0.13f
        when {
            birds == Birds.ASLEEP || blink -> { box.set(8f, -46f, 18f, -38f); c.drawArc(box, 20f, 140f, false, line) }
            birds == Birds.DANCING -> { box.set(8f, -44f, 18f, -35f); c.drawArc(box, 200f, 140f, false, line) }
            else -> {
                fill.color = 0xFFFFFFFF.toInt(); c.drawCircle(13f, -42f, 6f, fill)
                fill.color = Look.INK; c.drawCircle(if (birds == Birds.SULKING) 12f else 14.4f, if (birds == Birds.SULKING) -40.5f else -42f, 3.3f, fill)
                fill.color = 0xFFFFFFFF.toInt(); c.drawCircle(15.4f, -43.4f, 1.1f, fill)
                if (birds == Birds.SULKING) {       // a heavy, unimpressed eyelid
                    fill.color = body; c.drawRect(6f, -49f, 20f, -43f, fill)
                    c.drawLine(7f, -44f, 20f, -42f, line)
                }
            }
        }
        if (hat) nisse(c) else {
            line.color = wing; line.strokeWidth = 3f
            c.drawLine(-1f, -57f, -5f, -65f, line); c.drawLine(2f, -57f, 2f, -67f, line)
        }
        if (birds == Birds.DANCING || birds == Birds.LISTENING) {
            line.color = 0xFF1B3A5C.toInt(); line.strokeWidth = 4f
            path.rewind(); path.moveTo(-2f, -42f); path.cubicTo(-6f, -64f, 12f, -66f, 15f, -52f); c.drawPath(path, line)
            fill.color = 0xFF1B3A5C.toInt(); box.set(-9f, -48f, 4f, -33f); c.drawOval(box, fill)
            fill.color = Look.MINT; box.set(-6f, -44.5f, 1f, -36.5f); c.drawOval(box, fill)
        }
        c.restore()
    }

    /** A red elf's hat, worn in December. */
    private fun nisse(c: Canvas) {
        path.rewind(); path.moveTo(-15f, -52f); path.cubicTo(-12f, -68f, -14f, -76f, -28f, -76f); path.cubicTo(-8f, -86f, 12f, -72f, 15f, -54f); path.close()
        fill.color = 0xFFD42F3A.toInt(); c.drawPath(path, fill)
        fill.color = 0xFFFFFFFF.toInt(); c.drawCircle(-28f, -75f, 4.5f, fill)
        c.save(); c.rotate(-4f, 0f, -53f); c.drawRoundRect(-18f, -57f, 18f, -49.5f, 4f, 4f, fill); c.restore()
    }

    private fun snores(c: Canvas, x: Float, y: Float, t: Float) {
        for (i in 0..2) {
            val u = (t * 0.28f + i / 3f) % 1f; val s = (4 + 5 * u).dp(); val a = sin(u * PI.toFloat())
            val cx = x + (6 + 24 * u).dp() * 0.6f; val cy = y - 34.dp() * u
            line.color = Look.fade(if (sky.dark) Look.CREAM else Look.INK, a * 0.85f); line.strokeWidth = 2.dp()
            path.rewind(); path.moveTo(cx - s / 2, cy - s / 2); path.lineTo(cx + s / 2, cy - s / 2); path.lineTo(cx - s / 2, cy + s / 2); path.lineTo(cx + s / 2, cy + s / 2)
            c.drawPath(path, line)
        }
    }

    private fun notes(c: Canvas, x: Float, y: Float, t: Float, color: Int, up: Boolean) {
        for (i in 0..3) {
            val u = (t * (if (up) 0.3f else 0.2f) + i / 4f) % 1f; val a = sin(u * PI.toFloat())
            val nx = x + (if (up) 84 * u else 34 * u).dp() + 7.dp() * sin(u * 9 + i); val ny = if (up) y - 62.dp() * u else y + 78.dp() * u * u
            c.save(); c.translate(nx, ny); c.rotate(if (up) 12 * sin(t * 2 + i) else 50 * u)
            fill.color = Look.fade(if (up && i % 2 == 0) Look.BUTTER else color, a * (if (up) 0.95f else 0.5f))
            line.color = fill.color; line.strokeWidth = 2.2f.dp()
            box.set(-5.dp(), -3.5f.dp(), 4.dp(), 3.5f.dp()); c.drawOval(box, fill); c.drawLine(3.dp(), 0f, 3.dp(), -16.dp(), line)
            path.rewind(); path.moveTo(3.dp(), -16.dp()); path.quadTo(5.dp(), -11.dp(), 10.dp(), -9.dp()); c.drawPath(path, line)
            c.restore()
        }
    }

    /** The hilltop. It runs straight into the rest of the page, which is the inside of the hill. */
    private fun ground(c: Canvas, w: Float, h: Float, december: Boolean) {
        fun top(x: Float) = h - 16.dp() - 14.dp() * sin((x / w * PI).toFloat() * 0.9f + 0.35f)
        path.rewind(); path.moveTo(0f, h + 1)
        for (k in 0..24) path.lineTo(w * k / 24, top(w * k / 24))
        path.lineTo(w, h + 1); path.close()
        if (december) { c.save(); c.translate(0f, -5.dp()); fill.color = 0xFFF4FAFA.toInt(); c.drawPath(path, fill); c.restore() }
        fill.color = Look.GROUND; c.drawPath(path, fill)
        if (december) return
        line.color = Look.GROUND; line.strokeWidth = 2.4f.dp()
        for (i in 0 until 20) {
            val x = w * (i + 0.5f) / 20 + (i * 37 % 11).dp(); val y = top(x) + 2.dp(); val s = (6 + i * 7 % 5).dp()
            c.drawLine(x, y, x - 3.dp(), y - s, line); c.drawLine(x, y, x + 2.dp(), y - s * 1.2f, line); c.drawLine(x, y, x + 6.dp(), y - s * 0.8f, line)
        }
        for ((i, x) in floatArrayOf(0.36f, 0.41f, 0.72f, 0.9f).withIndex()) {
            val fx = w * x; val fy = top(fx) - 11.dp()
            c.drawLine(fx, top(fx) + 2.dp(), fx, fy, line)
            fill.color = if (i % 2 == 0) Look.CREAM else Look.CORAL
            for (k in 0..4) { val a = k / 5f * 2 * PI.toFloat(); c.drawCircle(fx + 3.2f.dp() * cos(a), fy + 3.2f.dp() * sin(a), 2.4f.dp(), fill) }
            fill.color = Look.BUTTER; c.drawCircle(fx, fy, 2.dp(), fill)
        }
    }

    private fun snow(c: Canvas, w: Float, h: Float, t: Float) {
        for (i in 0 until 38) {
            val speed = (15 + i % 5 * 5).dp(); val y = (h * ((i * 0.618f) % 1f) + t * speed) % h
            val x = w * ((i * 0.3819f) % 1f) + 9.dp() * sin(t * 0.7f + i)
            fill.color = Look.fade(0xFFFFFFFF.toInt(), 0.85f); c.drawCircle(x, y, (1.2f + i % 3 * 0.7f).dp(), fill)
        }
    }
}

/** The bottom of the page, deep inside the hill: a fox asleep next to things people have lost. */
class Den(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val path = Path()
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), (150 * d).toInt())

    override fun onDraw(c: Canvas) {
        c.save(); c.scale(d, d)
        val w = width / d; val h = height / d; val x = w / 2
        // Roots from above
        line.color = 0xFF3A3550.toInt(); line.strokeWidth = 3f
        for ((rx, len) in listOf(0.08f to 44f, 0.2f to 26f, 0.8f to 30f, 0.93f to 52f)) {
            path.rewind(); path.moveTo(w * rx, 0f); path.cubicTo(w * rx + 8, len * 0.4f, w * rx - 9, len * 0.7f, w * rx + 3, len); c.drawPath(path, line)
        }
        // The hollow
        path.rewind(); path.moveTo(x - 118, h); path.cubicTo(x - 122, h - 118, x + 122, h - 118, x + 118, h); path.close()
        fill.color = 0xFF332B4A.toInt(); c.drawPath(path, fill)
        path.rewind(); path.moveTo(x - 98, h); path.cubicTo(x - 100, h - 94, x + 100, h - 94, x + 98, h); path.close()
        fill.color = 0xFF463A5C.toInt(); c.drawPath(path, fill)
        // Fox, curled up
        val o = 0xFFF08A4B.toInt(); val cream = Look.CREAM
        path.rewind(); path.moveTo(x - 58, h - 8); path.cubicTo(x - 66, h - 58, x + 34, h - 70, x + 52, h - 26); path.cubicTo(x + 56, h - 14, x + 46, h - 8, x + 40, h - 8); path.close()
        fill.color = o; c.drawPath(path, fill)
        path.rewind(); path.moveTo(x + 50, h - 30); path.cubicTo(x + 68, h - 4, x + 10, h + 2, x - 18, h - 9); path.cubicTo(x + 4, h - 24, x + 32, h - 12, x + 40, h - 28); path.close()
        fill.color = 0xFFD9713A.toInt(); c.drawPath(path, fill)
        path.rewind(); path.moveTo(x - 18, h - 9); path.cubicTo(x - 12, h - 18, x - 2, h - 18, x + 4, h - 15); path.lineTo(x + 2, h - 5); path.quadTo(x - 10, h - 5, x - 18, h - 9); path.close()
        fill.color = cream; c.drawPath(path, fill)
        // Head
        for (e in listOf(-56f to -46f, -32f to -30f)) { path.rewind(); path.moveTo(x + e.first - 7, h - 34); path.lineTo(x + e.second - 5, h - 52); path.lineTo(x + e.second + 7, h - 32); path.close(); fill.color = 0xFFD9713A.toInt(); c.drawPath(path, fill) }
        path.rewind(); path.moveTo(x - 68, h - 24); path.cubicTo(x - 66, h - 44, x - 24, h - 44, x - 20, h - 24); path.cubicTo(x - 24, h - 12, x - 36, h - 6, x - 44, h - 5); path.cubicTo(x - 52, h - 6, x - 64, h - 12, x - 68, h - 24); path.close()
        fill.color = o; c.drawPath(path, fill)
        path.rewind(); path.moveTo(x - 68, h - 24); path.quadTo(x - 54, h - 24, x - 44, h - 12); path.quadTo(x - 34, h - 24, x - 20, h - 24); path.cubicTo(x - 24, h - 12, x - 36, h - 6, x - 44, h - 5); path.cubicTo(x - 52, h - 6, x - 64, h - 12, x - 68, h - 24); path.close()
        fill.color = cream; c.drawPath(path, fill)
        fill.color = Look.INK; c.drawCircle(x - 44, h - 7, 3f, fill)
        line.color = Look.INK; line.strokeWidth = 1.8f
        c.drawArc(x - 61, h - 30, x - 52, h - 23, 20f, 140f, false, line); c.drawArc(x - 36, h - 30, x - 27, h - 23, 20f, 140f, false, line)
        // A lost cassette and two mushrooms
        c.save(); c.rotate(-14f, x + 78, h - 16)
        fill.color = Look.CORAL; c.drawRoundRect(x + 60, h - 28, x + 96, h - 5, 4f, 4f, fill)
        fill.color = cream; c.drawRoundRect(x + 65, h - 24, x + 91, h - 12, 3f, 3f, fill)
        fill.color = Look.INK; c.drawCircle(x + 72, h - 18, 3f, fill); c.drawCircle(x + 84, h - 18, 3f, fill); c.restore()
        for ((mx, s) in listOf(-86f to 1f, -99f to 0.7f)) {
            fill.color = cream; c.drawRoundRect(x + mx - 3 * s, h - 16 * s, x + mx + 3 * s, h, 3f, 3f, fill)
            fill.color = Look.MINT; c.drawArc(x + mx - 10 * s, h - 24 * s, x + mx + 10 * s, h - 6 * s, 180f, 180f, true, fill)
        }
        c.restore()
    }
}

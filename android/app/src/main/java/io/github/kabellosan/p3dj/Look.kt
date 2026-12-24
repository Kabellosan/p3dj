package io.github.kabellosan.p3dj

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import kotlin.math.roundToInt

/** The app's colours, lettering and shapes. The picture on top is in Scene.kt. */
object Look {
    const val GROUND = 0xFF12343B.toInt()
    const val DEEP = 0xFF1A1B33.toInt()       // further down in the hill
    const val CARD = 0xFF1C464D.toInt()
    const val STONE = 0xFF2A5B62.toInt()      // ordinary buttons
    const val WELL = 0xFF0D272D.toInt()       // text boxes
    const val CREAM = 0xFFFFF3DC.toInt()
    const val SOFT = 0xFFB9D0CB.toInt()       // small print
    const val INK = 0xFF1B1B33.toInt()
    const val BUTTER = 0xFFFFCB52.toInt()     // the thing to press
    const val CORAL = 0xFFFF7A64.toInt()      // the radio
    const val MINT = 0xFF8FE0B0.toInt()       // your Spotify
    const val CORAL_INK = 0xFFB4301F.toInt()  // the same two, readable on cream
    const val MINT_INK = 0xFF11683F.toInt()

    private var title: Typeface? = null
    private var body: Typeface? = null
    fun title(c: Context): Typeface = title ?: c.resources.getFont(R.font.caprasimo).also { title = it }
    fun body(c: Context): Typeface = body ?: c.resources.getFont(R.font.nunito).also { body = it }

    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int): Int { val x = a ushr s and 255; return (x + ((b ushr s and 255) - x) * t).roundToInt().coerceIn(0, 255) shl s }
        return ch(24) or ch(16) or ch(8) or ch(0)
    }

    fun fade(color: Int, alpha: Float) = (color and 0xFFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).roundToInt() shl 24)

    fun round(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

    /** A button is a pebble with an edge you can press down. Leaves its padding alone. */
    fun pebble(b: Button, fill: Int, text: Int) {
        val d = b.resources.displayMetrics.density
        b.background = Pebble(fill, d)
        b.setTextColor(text)
        b.compoundDrawableTintList = ColorStateList.valueOf(text)
    }

    class Pebble(private val fill: Int, private val d: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val box = RectF()
        private var down = false
        private var focused = false
        override fun isStateful() = true
        override fun onStateChange(state: IntArray): Boolean {
            val p = android.R.attr.state_pressed in state
            val f = android.R.attr.state_focused in state
            if (p == down && f == focused) return false
            down = p; focused = f
            invalidateSelf()
            return true
        }
        override fun draw(canvas: Canvas) {
            val edge = EDGE * d
            val r = minOf(24 * d, (bounds.height() - edge) / 2)
            box.set(bounds)
            paint.color = mix(fill, INK, 0.38f)
            box.top += edge
            canvas.drawRoundRect(box, r, r, paint)
            box.set(bounds)
            val sink = if (down) edge * 0.75f else 0f
            box.top += sink; box.bottom -= edge - sink
            paint.color = if (down) mix(fill, INK, 0.08f) else fill
            canvas.drawRoundRect(box, r, r, paint)
            if (focused) {
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 3 * d; paint.color = CREAM
                box.inset(1.5f * d, 1.5f * d)
                canvas.drawRoundRect(box, r, r, paint)
                paint.style = Paint.Style.FILL
            }
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
        companion object { const val EDGE = 5f }
    }

    /** What the birds say: a cream speech bubble with its tail pointing down at them. */
    class Bubble(private val d: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CREAM }
        private val path = Path()
        private val tail = Path()
        override fun onBoundsChange(b: Rect) {
            val bottom = b.bottom - TAIL * d
            val x = b.left + b.width() * 0.63f
            path.reset()
            path.addRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), bottom, 26 * d, 26 * d, Path.Direction.CW)
            tail.reset()
            tail.moveTo(x - 14 * d, bottom - 2 * d)
            tail.quadTo(x - 6 * d, bottom + 10 * d, x - 12 * d, bottom + TAIL * d)
            tail.quadTo(x + 10 * d, bottom + 12 * d, x + 14 * d, bottom - 2 * d)
            tail.close()
        }
        override fun draw(canvas: Canvas) { canvas.drawPath(path, paint); canvas.drawPath(tail, paint) }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
        companion object { const val TAIL = 18f }
    }
}

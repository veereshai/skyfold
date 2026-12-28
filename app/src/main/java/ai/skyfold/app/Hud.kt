package ai.skyfold.app

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import ai.skyfold.core.Bounds
import kotlinx.coroutines.delay

/**
 * Everything SkyFold draws over other apps: a dot that moves to each tap, a box around what it's tapping, a circle
 * with an arrow for "where is…", and a card with the answer. Touches go straight through it.
 */
class Hud(private val service: AccessibilityService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val dp = service.resources.displayMetrics.density
    private val marks = Marks(service, dp)
    private val question = TextView(service).apply { textSize = 12f; setTextColor(0xFFB0B3B8.toInt()) }
    private val answer = TextView(service).apply { textSize = 16f; setTextColor(Color.WHITE) }
    private val card = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        val pad = (14 * dp).toInt()
        setPadding(pad, pad * 3 / 4, pad, pad * 3 / 4)
        background = GradientDrawable().apply { cornerRadius = 16 * dp; setColor(0xE6202124.toInt()) }
        addView(question)
        addView(answer)
        visibility = View.GONE
    }
    private val root = FrameLayout(service).apply {
        addView(marks, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(card, FrameLayout.LayoutParams((420 * dp).toInt(), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = (96 * dp).toInt() // below the bar that shows what SkyFold hears
        })
    }
    /** Told where the circle is, or null once it's gone, so other things can move out of its way. */
    var onCircle: (Bounds?) -> Unit = {}
    private val hideCard = Runnable { card.visibility = View.GONE }

    fun show() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        wm.addView(root, params)
    }

    fun close() {
        root.removeCallbacks(hideCard)
        runCatching { wm.removeView(root) }
    }

    /** Shows an answer, or the part of it that's been written so far. Safe to call from any thread. */
    fun card(asked: String, text: String, forMs: Long = 12_000) {
        root.post {
            root.removeCallbacks(hideCard)
            question.text = asked
            answer.text = text
            // Keep the card away from the thing that's circled.
            (card.layoutParams as FrameLayout.LayoutParams).let { p ->
                val low = marks.circleIsHigh()
                p.gravity = Gravity.CENTER_HORIZONTAL or if (low) Gravity.BOTTOM else Gravity.TOP
                p.bottomMargin = if (low) (72 * dp).toInt() else 0
                card.layoutParams = p
            }
            card.visibility = View.VISIBLE
            root.postDelayed(hideCard, forMs)
        }
    }

    /** Moves the dot to where the tap will land, and boxes the thing being tapped. */
    fun tapping(x: Float, y: Float, target: Bounds?) = marks.tapping(x, y, target)

    fun circle(target: Bounds) {
        marks.circle(target)
        onCircle(target)
    }

    fun clearCircle() {
        marks.circle(null)
        onCircle(null)
    }

    fun clear() {
        marks.clear()
        onCircle(null)
        root.removeCallbacks(hideCard)
        card.visibility = View.GONE
    }

    /** Other things of ours to leave out of screenshots. The model once tapped our own mic button. */
    var alsoHide: () -> List<View> = { emptyList() }

    /** Takes everything of ours off the screen for a screenshot, so the model never sees it. */
    suspend fun <T> hiddenWhile(block: suspend () -> T): T {
        val other = alsoHide()
        val drawn = card.visibility == View.VISIBLE || !marks.isEmpty
        if (!drawn && other.isEmpty()) return block()
        if (drawn) root.visibility = View.INVISIBLE
        other.forEach { it.alpha = 0f } // still there for a tap that means "stop"
        try {
            delay(60) // a few frames, so the screen has really been redrawn without them
            return block()
        } finally {
            root.visibility = View.VISIBLE
            other.forEach { it.alpha = 1f }
        }
    }
}

@SuppressLint("ViewConstructor")
private class Marks(context: Context, private val dp: Float) : View(context) {
    private var dotX = -1f
    private var dotY = -1f
    private var box: RectF? = null
    private var circle: RectF? = null
    private var sweep = 1f
    private val origin = IntArray(2)

    private fun stroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = width * dp
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }
    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val boxPaint = stroke(0xFF34C759.toInt(), 3f)
    private val circlePaint = stroke(0xFFFF2D6F.toInt(), 4f)
    private val arrowPaint = stroke(0xFFFFD60A.toInt(), 5f)
    private val halo = fill(0x551A73E8)
    private val dot = fill(0xFF1A73E8.toInt())
    private val rim = stroke(Color.WHITE, 2f)
    private val tag = fill(0xFFFF2D6F.toInt())
    private val tagText = fill(Color.WHITE).apply { textSize = 14 * dp; isFakeBoldText = true; textAlign = Paint.Align.CENTER }

    private val hideTap = Runnable { dotX = -1f; box = null; invalidate() }

    val isEmpty: Boolean get() = dotX < 0 && box == null && circle == null

    fun tapping(x: Float, y: Float, target: Bounds?) {
        removeCallbacks(hideTap)
        val fromX = if (dotX < 0) x else dotX
        val fromY = if (dotX < 0) y else dotY
        box = target?.let { RectF(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 140
            addUpdateListener {
                val t = it.animatedValue as Float
                dotX = fromX + (x - fromX) * t
                dotY = fromY + (y - fromY) * t
                invalidate()
            }
        }.start()
        postDelayed(hideTap, 900)
    }

    fun circle(target: Bounds?) {
        if (target == null) { circle = null; invalidate(); return }
        val isNew = circle == null
        circle = RectF(
            (target.left - 14 * dp).coerceAtLeast(5 * dp), target.top - 8 * dp,
            (target.right + 14 * dp).coerceAtMost(width - 5 * dp), target.bottom + 8 * dp,
        )
        if (!isNew) { invalidate(); return } // it only moved
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 350
            addUpdateListener { sweep = it.animatedValue as Float; invalidate() }
        }.start()
    }

    fun circleIsHigh(): Boolean = circle.let { it != null && it.centerY() < height * 0.55f }

    fun clear() {
        removeCallbacks(hideTap)
        dotX = -1f
        box = null
        circle = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        // Targets are in screen pixels. This window normally starts at 0,0, but don't count on it.
        getLocationOnScreen(origin)
        canvas.save()
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        box?.let { canvas.drawRoundRect(it, 10 * dp, 10 * dp, boxPaint) }
        circle?.let { drawCircle(canvas, it) }
        if (dotX >= 0) {
            canvas.drawCircle(dotX, dotY, 16 * dp, halo)
            canvas.drawCircle(dotX, dotY, 8 * dp, dot)
            canvas.drawCircle(dotX, dotY, 8 * dp, rim)
        }
        canvas.restore()
    }

    private fun drawCircle(canvas: Canvas, r: RectF) {
        canvas.drawArc(r, -100f, 360f * sweep, false, circlePaint)
        if (sweep < 1f) return
        // The arrow comes from the side with more room. The tag is at its tail, so they only cover one place.
        val fromAbove = r.top > 110 * dp
        // On a whole row, stay clear of the names on the left and the switches on the right.
        val x = if (r.width() > 300 * dp) r.left + r.width() * 0.72f else r.centerX()
        val tip = if (fromAbove) r.top - 4 * dp else r.bottom + 4 * dp
        val back = if (fromAbove) -1 else 1
        canvas.drawLine(x, tip + back * 32 * dp, x, tip, arrowPaint)
        canvas.drawLine(x - 10 * dp, tip + back * 12 * dp, x, tip, arrowPaint)
        canvas.drawLine(x + 10 * dp, tip + back * 12 * dp, x, tip, arrowPaint)
        val tagY = tip + back * 47 * dp
        canvas.drawRoundRect(x - 28 * dp, tagY - 13 * dp, x + 28 * dp, tagY + 13 * dp, 8 * dp, 8 * dp, tag)
        canvas.drawText("Here", x, tagY + 5 * dp, tagText)
    }
}

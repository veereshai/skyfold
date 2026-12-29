package ai.skyfold.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import ai.skyfold.core.Bounds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The bar at the top that shows what SkyFold hears and does. It's only on the screen while SkyFold is in use.
 * Tap: mute, or stop the command that's running. Hold: end.
 */
class Pill(private val service: AccessibilityService, private val agent: Agent) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val dp = service.resources.displayMetrics.density
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val dot = View(service).apply {
        val size = (12 * dp).toInt()
        layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = (10 * dp).toInt() }
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    }
    private val title = line(15f, Color.WHITE)
    private val hint = line(11f, 0xFFB0B3B8.toInt())
    private val root = LinearLayout(service).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding((16 * dp).toInt(), (8 * dp).toInt(), (18 * dp).toInt(), (8 * dp).toInt())
        background = GradientDrawable().apply { cornerRadius = 24 * dp; setColor(0xF2202124.toInt()) }
        addView(dot)
        addView(LinearLayout(service).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(hint) })
        val gestures = GestureDetector(service, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { agent.tapped(); return true }
            override fun onLongPress(e: MotionEvent) = agent.stop()
        })
        setOnTouchListener { _, e -> gestures.onTouchEvent(e) }
    }
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = (8 * dp).toInt()
    }

    /** The bar while it's on the screen, to leave it out of screenshots. */
    var view: View? = null
        private set

    private fun line(size: Float, color: Int) = TextView(service).apply {
        textSize = size
        setTextColor(color)
        maxWidth = (300 * dp).toInt()
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        // The last words stay until the bar is gone, so it doesn't shrink to an empty one first.
        scope.launch { agent.status.collect { if (it.isNotEmpty() || agent.mode.value != Mode.OFF) title.text = it } }
        scope.launch {
            agent.mode.collectLatest { mode ->
                if (mode == Mode.OFF && agent.status.value.isEmpty()) { hide(); return@collectLatest }
                // While someone speaks, the newest words matter most. Results can need more than one line.
                title.maxLines = if (mode == Mode.LISTENING) 1 else 3
                title.ellipsize = if (mode == Mode.LISTENING) TextUtils.TruncateAt.START else TextUtils.TruncateAt.END
                hint.text = when (mode) {
                    Mode.LISTENING -> "speak · tap to mute · hold to end"
                    Mode.MUTED -> "tap to talk · hold to end"
                    Mode.WORKING -> "tap to stop · hold to end"
                    Mode.OFF -> ""
                }
                hint.visibility = if (mode == Mode.OFF) View.GONE else View.VISIBLE
                (dot.background as GradientDrawable).setColor(
                    when (mode) {
                        Mode.LISTENING -> 0xFF1A73E8.toInt()
                        Mode.WORKING -> 0xFF34C759.toInt()
                        Mode.MUTED, Mode.OFF -> 0xFF8E8E93.toInt()
                    },
                )
                if (mode == Mode.OFF) {
                    delay(3000) // time to read how it ended
                    hide()
                } else show()
            }
        }
    }

    private fun show() {
        if (view != null) return
        wm.addView(root, params)
        view = root
    }

    private fun hide() {
        if (view == null) return
        view = null
        runCatching { wm.removeView(root) }
    }

    /** Moves to the bottom while something near the top is circled, and back when it's null. */
    fun avoid(target: Bounds?) {
        val low = target != null && target.top < 150 * dp
        val gravity = (if (low) Gravity.BOTTOM else Gravity.TOP) or Gravity.CENTER_HORIZONTAL
        if (params.gravity == gravity) return
        params.gravity = gravity
        view?.let { wm.updateViewLayout(it, params) }
    }

    suspend fun letThrough(x: Float, y: Float, touch: suspend () -> Boolean): Boolean = wm.letThrough(view, params, x, y, touch)

    fun close() {
        scope.cancel()
        hide()
    }
}

/** Runs [touch] at a place so that it reaches the app underneath, even where [view] is. */
suspend fun WindowManager.letThrough(
    view: View?, params: WindowManager.LayoutParams, x: Float, y: Float, touch: suspend () -> Boolean,
): Boolean {
    if (view == null) return touch()
    val at = IntArray(2).also(view::getLocationOnScreen)
    if (x < at[0] - 8 || y < at[1] - 8 || x > at[0] + view.width + 8 || y > at[1] + view.height + 8) return touch()
    val through = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    fun update() { if (view.isAttachedToWindow) updateViewLayout(view, params) }
    params.flags = params.flags or through
    update()
    try {
        delay(80) // until the window manager has taken note
        return touch()
    } finally {
        params.flags = params.flags and through.inv()
        update()
    }
}

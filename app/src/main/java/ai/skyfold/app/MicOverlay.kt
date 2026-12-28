package ai.skyfold.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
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
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Floating mic button drawn as an accessibility overlay (no extra permission needed).
 * Tap: listen for a command. Tap while running: stop. Drag: move it.
 */
class MicOverlay(private val service: AccessibilityService, private val agent: Agent) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var root: View? = null
    private var status: TextView? = null
    private var homeY: Int? = null

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        x = 24
        y = 600
    }

    fun show() {
        val dp = service.resources.displayMetrics.density
        val status = TextView(service).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            maxWidth = (220 * dp).toInt()
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply { cornerRadius = 12 * dp; setColor(0xCC202124.toInt()) }
            visibility = View.GONE
        }
        val mic = TextView(service).apply {
            text = "🎙"
            textSize = 24f
            gravity = Gravity.CENTER
            val size = (56 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1A73E8.toInt()) }
            contentDescription = "SkyFold microphone"
        }
        val layout = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(status)
            addView(mic)
        }
        attachDragAndTap(mic)
        wm.addView(layout, params)
        root = layout
        this.status = status

        scope.launch {
            agent.status.collect { s ->
                status.text = s
                status.visibility = if (s == "Ready" || homeY != null) View.GONE else View.VISIBLE
                (mic.background as GradientDrawable).setColor(
                    if (agent.busy) 0xFFD93025.toInt() else 0xFF1A73E8.toInt(),
                )
            }
        }
    }

    /** Moves out of the way of something that's circled, and back when it's null. The answer is on the card meanwhile. */
    fun avoid(target: Bounds?) {
        val view = root ?: return
        val dp = service.resources.displayMetrics.density
        if (target == null) {
            params.y = homeY ?: return
            homeY = null
        } else {
            if (homeY == null) homeY = params.y
            status?.visibility = View.GONE
            val size = 56 * dp
            val clear = 78 * dp // room for the arrow and the "Here" tag
            if (params.y + size < target.top - clear || params.y > target.bottom + clear) return
            val screen = service.resources.displayMetrics.heightPixels
            val below = target.bottom + clear
            params.y = (if (below + size < screen * 0.9f) below else target.top - clear - size).toInt().coerceAtLeast(0)
        }
        wm.updateViewLayout(view, params)
    }

    /** Runs [touch] so that it reaches the app underneath, even where this button is. */
    suspend fun letThrough(x: Float, y: Float, touch: suspend () -> Boolean): Boolean {
        val view = root ?: return touch()
        val at = IntArray(2).also(view::getLocationOnScreen)
        if (x < at[0] - 8 || y < at[1] - 8 || x > at[0] + view.width + 8 || y > at[1] + view.height + 8) return touch()
        val through = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        params.flags = params.flags or through
        wm.updateViewLayout(view, params)
        try {
            delay(80) // until the window manager has taken note
            return touch()
        } finally {
            params.flags = params.flags and through.inv()
            root?.let { wm.updateViewLayout(it, params) }
        }
    }

    /** The button and its bubble, to leave them out of screenshots. */
    val view: View? get() = root

    private fun attachDragAndTap(v: View) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        params.x = startX - dx.toInt() // gravity END: x grows leftwards
                        params.y = startY + dy.toInt()
                        root?.let { wm.updateViewLayout(it, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) agent.listenAndRun()
                    true
                }
                else -> false
            }
        }
    }

    fun hide() {
        scope.cancel()
        root?.let { runCatching { wm.removeView(it) } }
        root = null
    }
}

package ai.skyfold.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import ai.skyfold.core.Bounds
import ai.skyfold.core.InstalledApp
import ai.skyfold.core.ScreenNode
import ai.skyfold.core.ScrollDirection
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/** A screenshot ready for the model, plus the real screen size it maps back to. */
class Screenshot(val jpeg: ByteArray, val screenWidth: Int, val screenHeight: Int)

/** Everything SkyFold does to the phone goes through here, via the accessibility service. */
class PhoneControl(private val service: AccessibilityService) {

    @Volatile var lastEventAt: Long = 0L
    private var appCache: List<InstalledApp>? = null

    // ---- Reading the screen ----

    /** Flattens the active window's accessibility tree. Cheap: no pixels involved. */
    fun nodes(): List<ScreenNode> = snapshot().map { it.first }

    private fun snapshot(): List<Pair<ScreenNode, AccessibilityNodeInfo>> {
        val out = ArrayList<Pair<ScreenNode, AccessibilityNodeInfo>>(256)
        // Skip our own mic bubble: it repeats the command, so "tap settings" would match itself.
        val roots = service.windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .mapNotNull { it.root }.ifEmpty { listOfNotNull(service.rootInActiveWindow) }
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 60 || out.size > 2000) return
            if (n.isVisibleToUser) {
                n.getBoundsInScreen(rect)
                out += ScreenNode(
                    text = n.text?.toString(),
                    description = n.contentDescription?.toString(),
                    viewId = n.viewIdResourceName,
                    className = n.className?.toString(),
                    bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom),
                    clickable = n.isClickable,
                    editable = n.isEditable,
                    scrollable = n.isScrollable,
                ) to n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        roots.forEach { walk(it, 0) }
        return out
    }

    /** Label of the smallest labelled node under a pixel, for the safety check. */
    fun labelAt(x: Float, y: Float): String? =
        nodes().filter { it.bounds.contains(x, y) && it.label.isNotBlank() }
            .minByOrNull { it.bounds.area }?.label

    /** True when the launcher is in front, where payment app names are only icons. */
    fun onHomeScreen(): Boolean {
        val home = service.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName ?: return false
        return service.rootInActiveWindow?.packageName?.toString() == home
    }

    fun screenSize(): Pair<Int, Int> {
        val r = Rect()
        service.rootInActiveWindow?.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) return r.width() to r.height()
        val dm = service.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * Screenshot scaled to [maxSide] on its long edge. Sico-GUI uses 0-1000 coordinates,
     * so a smaller image costs far fewer vision tokens and still maps back exactly.
     */
    suspend fun screenshot(maxSide: Int = 896, quality: Int = 80): Screenshot =
        try {
            screenshotOnce(maxSide, quality)
        } catch (e: ScreenshotException) {
            // Android limits how often a service may take screenshots; wait and try once more.
            if (e.code != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) throw e
            delay(400)
            screenshotOnce(maxSide, quality)
        }

    class ScreenshotException(val code: Int) : IllegalStateException(
        "screenshot failed (" + when (code) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "this app blocks screenshots"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "too soon after the last one"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "no accessibility access"
            else -> "code $code"
        } + ")",
    )

    private suspend fun screenshotOnce(maxSide: Int, quality: Int): Screenshot =
        suspendCancellableCoroutine { cont ->
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                service.mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        if (hw == null) {
                            result.hardwareBuffer.close()
                            cont.resumeWith(Result.failure(IllegalStateException("screenshot buffer was empty")))
                            return
                        }
                        val w = hw.width
                        val h = hw.height
                        val scale = minOf(1f, maxSide.toFloat() / maxOf(w, h))
                        val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                        hw.recycle()
                        result.hardwareBuffer.close()
                        val small = if (scale < 1f) {
                            Bitmap.createScaledBitmap(soft, (w * scale).toInt(), (h * scale).toInt(), true)
                                .also { soft.recycle() }
                        } else soft
                        val bytes = ByteArrayOutputStream().use { os ->
                            small.compress(Bitmap.CompressFormat.JPEG, quality, os)
                            os.toByteArray()
                        }
                        small.recycle()
                        cont.resume(Screenshot(bytes, w, h))
                    }

                    override fun onFailure(errorCode: Int) {
                        cont.resumeWith(Result.failure(ScreenshotException(errorCode)))
                    }
                },
            )
        }

    /** Waits until the screen stops changing (or [maxMs] passes). Faster than a fixed sleep. */
    suspend fun waitForIdle(quietMs: Long = 250, maxMs: Long = 2500) {
        val start = SystemClock.uptimeMillis()
        delay(80)
        while (SystemClock.uptimeMillis() - start < maxMs) {
            if (SystemClock.uptimeMillis() - lastEventAt >= quietMs) return
            delay(50)
        }
    }

    // ---- Acting ----

    suspend fun tap(x: Float, y: Float) = gesture(stroke(x, y, x, y, 0, 40))

    suspend fun doubleTap(x: Float, y: Float) =
        gesture(stroke(x, y, x, y, 0, 40), stroke(x, y, x, y, 140, 40))

    suspend fun longPress(x: Float, y: Float) = gesture(stroke(x, y, x, y, 0, 800))

    suspend fun drag(x1: Float, y1: Float, x2: Float, y2: Float) = gesture(stroke(x1, y1, x2, y2, 0, 500))

    /** Same mapping as Microsoft's harness: content moves opposite to the finger. */
    suspend fun scroll(direction: ScrollDirection) {
        val (w, h) = screenSize()
        val cx = w / 2f
        val cy = h / 2f
        val unit = w / 10f
        val (dx, dy) = when (direction) {
            ScrollDirection.DOWN -> 0f to -4f
            ScrollDirection.UP -> 0f to 4f
            ScrollDirection.LEFT -> -2f to 0f
            ScrollDirection.RIGHT -> 2f to 0f
        }
        gesture(stroke(cx, cy, cx + dx * unit, cy + dy * unit, 0, 350))
    }

    fun back() = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    fun home() = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    /** Types into the focused field, or the top-most text field if nothing has focus. */
    fun inputText(text: String): Boolean {
        val field = focusedField() ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun focusedFieldLabel(): String? = focusedField()?.let {
        listOfNotNull(it.hintText?.toString(), it.contentDescription?.toString(), it.viewIdResourceName)
            .joinToString(" ").ifBlank { null }
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: snapshot().filter { it.second.isEditable }.minByOrNull { it.first.bounds.top }?.second

    fun pressEnter(): Boolean =
        focusedField()?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) ?: false

    fun installedApps(): List<InstalledApp> {
        appCache?.let { return it }
        val pm = service.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .map { InstalledApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.packageName }
        appCache = apps
        return apps
    }

    fun launch(packageName: String): Boolean {
        val intent = service.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        service.startActivity(intent)
        return true
    }

    /** Opens Google Maps on a route, starting turn-by-turn if [start]. Falls back to any maps app. */
    fun navigate(destination: String, start: Boolean): Boolean {
        val q = Uri.encode(destination)
        val route = if (start) "google.navigation:q=$q" else "https://www.google.com/maps/dir/?api=1&destination=$q"
        val intents = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse(route)).setPackage("com.google.android.apps.maps"),
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q")),
        )
        return intents.any { intent ->
            try {
                service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (e: ActivityNotFoundException) {
                false
            }
        }
    }

    fun invalidateAppCache() { appCache = null }

    private fun stroke(x1: Float, y1: Float, x2: Float, y2: Float, start: Long, duration: Long) =
        GestureDescription.StrokeDescription(
            Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, start, duration,
        )

    private suspend fun gesture(vararg strokes: GestureDescription.StrokeDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val g = GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
            val ok = service.dispatchGesture(
                g,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(d: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                    override fun onCancelled(d: GestureDescription?) { if (cont.isActive) cont.resume(false) }
                },
                null,
            )
            if (!ok && cont.isActive) cont.resume(false)
        }
}

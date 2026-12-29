package ai.skyfold.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import ai.skyfold.core.Bounds
import ai.skyfold.core.InstalledApp
import ai.skyfold.core.ScreenNode
import ai.skyfold.core.ScrollDirection
import ai.skyfold.core.Settling
import ai.skyfold.core.Swipe
import ai.skyfold.core.sameTarget
import ai.skyfold.core.tapLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * A screenshot ready for the model, plus the real screen size it maps back to.
 * [page] and [nodes] say what was on the screen, to notice if it changes while the model thinks.
 */
class Screenshot(
    val jpeg: ByteArray,
    val screenWidth: Int,
    val screenHeight: Int,
    val page: String?,
    val nodes: List<ScreenNode>,
)

/** Everything SkyFold does to the phone goes through here, via the accessibility service. */
class PhoneControl(private val service: AccessibilityService) {

    @Volatile private var lastEventAt = 0L
    @Volatile private var lastPageAt = 0L
    @Volatile private var actedAt = 0L

    /** Called for every change on the screen, with the time it happened. */
    fun onScreenEvent(at: Long, newPage: Boolean) {
        lastEventAt = at
        if (newPage) lastPageAt = at
    }

    /** Whether anything on the screen has changed since the last action. */
    fun reacted(): Boolean = lastEventAt > actedAt

    /** Whether we did something so recently that a page may still be filling in. */
    fun justActed(): Boolean = SystemClock.uptimeMillis() - actedAt < 4000

    private fun acting() { actedAt = SystemClock.uptimeMillis() }
    private var appCache: List<InstalledApp>? = null

    // ---- Reading the screen ----

    /** Flattens the active window's accessibility tree. Cheap: no pixels involved. */
    fun nodes(): List<ScreenNode> = snapshot().map { it.first }

    private fun snapshot(): List<Pair<ScreenNode, AccessibilityNodeInfo>> {
        val out = ArrayList<Pair<ScreenNode, AccessibilityNodeInfo>>(256)
        // Skip our own bubble and app: they repeat the command, so "tap settings" would match itself. The status bar
        // only counts while it's pulled down, or "photos" would match a notification icon.
        val inPanel = service.rootInActiveWindow?.packageName?.toString() == SYSTEM_UI
        val roots = service.windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .mapNotNull { it.root }.ifEmpty { listOfNotNull(service.rootInActiveWindow) }
            .filter { it.packageName?.toString().let { p -> p != service.packageName && (p != SYSTEM_UI || inPanel) } }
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
                    // The quick panel's tiles say they're switches, but not that they can be checked.
                    checkable = n.isCheckable || switchClass.containsMatchIn(n.className ?: ""),
                ) to n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        roots.forEach { walk(it, 0) }
        return out
    }

    /** What the phone knows about but doesn't count as visible, for finding out why something can't be read. */
    fun hidden(): List<String> {
        if (Build.VERSION.SDK_INT >= 33) service.clearCache()
        val out = ArrayList<String>()
        val rect = Rect()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 60 || out.size > 200) return
            n.getBoundsInScreen(rect)
            val name = "${rect.left},${rect.top},${rect.right},${rect.bottom} ${n.className?.toString()?.substringAfterLast('.')} ${n.viewIdResourceName?.substringAfter('/')}"
            if (!n.isVisibleToUser) out += "invisible $name '${(n.text ?: n.contentDescription)?.toString()?.take(40).orEmpty()}'"
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) } ?: run { out += "no child $i in $name" }
        }
        service.rootInActiveWindow?.let { walk(it, 0) }
        return out
    }

    /** What a tap on a pixel would press, for the safety check. */
    fun labelAt(x: Float, y: Float): String? = nodes().tapLabel(x, y)

    /** Identifies the page in front. Every new page or dialog gets its own window id. */
    private fun page(): String? = service.rootInActiveWindow?.let { "${it.packageName}/${it.windowId}" }

    /** Whether the page, or the thing at [at] on it, is different from when [shot] was taken. */
    fun changedSince(shot: Screenshot, at: Pair<Float, Float>? = null): Boolean =
        page() != shot.page || (at != null && !sameTarget(shot.nodes, nodes(), at.first, at.second))

    private val browsers: Set<String> by lazy {
        val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
        service.packageManager.queryIntentActivities(web, PackageManager.MATCH_ALL).map { it.activityInfo.packageName }.toSet()
    }

    fun inBrowser(): Boolean = frontApp() in browsers

    fun frontApp(): String? = service.rootInActiveWindow?.packageName?.toString()

    /** What is on the screen, in words. The model easily mistakes one list for another once the title scrolls away. */
    fun whereAmI(): String {
        if (onHomeScreen()) return "You are on the home screen."
        val app = frontApp()?.let { pkg ->
            installedApps().firstOrNull { it.packageName == pkg }?.label
        }?.let { "You are in the $it app, which is already open" } ?: "You are in an app"
        val title = service.windows.firstOrNull { it.isActive }?.title?.toString()?.trim().orEmpty()
        return if (title.isEmpty() || title.length > 60 || app.contains(title)) "$app." else "$app, on the page \"$title\"."
    }

    /** Waits for SkyFold's own screen to get out of the way. Returns false if it's still in front. */
    suspend fun waitForOwnScreenToLeave(maxMs: Long = 3000): Boolean {
        acting() // whatever is behind it now has to appear and settle
        val end = SystemClock.uptimeMillis() + maxMs
        while (service.rootInActiveWindow?.packageName?.toString().let { it == null || it == service.packageName }) {
            if (SystemClock.uptimeMillis() >= end) return false
            delay(50)
        }
        waitForIdle()
        return true
    }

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

    private suspend fun screenshotOnce(maxSide: Int, quality: Int): Screenshot {
        // Read these before the picture: if the page changes in between, it counts as changed.
        val page = page()
        val nodes = nodes()
        return suspendCancellableCoroutine { cont ->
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
                        val small = shrink(soft, (w * scale).toInt(), (h * scale).toInt())
                        val bytes = ByteArrayOutputStream().use { os ->
                            small.compress(Bitmap.CompressFormat.JPEG, quality, os)
                            os.toByteArray()
                        }
                        small.recycle()
                        cont.resume(Screenshot(bytes, w, h, page, nodes))
                    }

                    override fun onFailure(errorCode: Int) {
                        cont.resumeWith(Result.failure(ScreenshotException(errorCode)))
                    }
                },
            )
        }
    }

    /** Halves the picture until it's close. Shrinking it a lot in one go skips pixels and ruins small text. */
    private fun shrink(from: Bitmap, width: Int, height: Int): Bitmap {
        var b = from
        while (b.width > width) {
            val halve = b.width >= width * 2
            val next = Bitmap.createScaledBitmap(b, if (halve) b.width / 2 else width, if (halve) b.height / 2 else height, true)
            b.recycle()
            b = next
        }
        return b
    }

    /** Waits until the screen has reacted to the last action and stopped changing, or [maxMs] passes. */
    suspend fun waitForIdle(maxMs: Long = 3000) {
        val start = SystemClock.uptimeMillis()
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now - start >= maxMs || Settling.isDone(now, actedAt, lastEventAt, lastPageAt)) return
            delay(40)
        }
    }

    // ---- Acting ----

    /** Makes sure a touch at a place lands on the app and not on something of ours. */
    var letThrough: suspend (Float, Float, suspend () -> Boolean) -> Boolean = { _, _, touch -> touch() }

    suspend fun tap(x: Float, y: Float) = gesture(x, y, stroke(x, y, x, y, 0, 40))

    suspend fun doubleTap(x: Float, y: Float) =
        gesture(x, y, stroke(x, y, x, y, 0, 40), stroke(x, y, x, y, 140, 40))

    suspend fun longPress(x: Float, y: Float) = gesture(x, y, stroke(x, y, x, y, 0, 800))

    suspend fun drag(x1: Float, y1: Float, x2: Float, y2: Float) = gesture(x1, y1, stroke(x1, y1, x2, y2, 0, 500))

    /** Same mapping as Microsoft's harness: content moves opposite to the finger. */
    suspend fun scroll(direction: ScrollDirection, leftmost: Boolean = false) {
        val (w, h) = screenSize()
        val keyboard = Rect()
        service.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.getBoundsInScreen(keyboard)
        // A floating keyboard, or just its toolbar, leaves enough of the screen free.
        val bottom = if (keyboard.width() > w * 0.9 && keyboard.top in h / 4 until h) keyboard.top else h
        val swipe = Swipe.forScroll(direction, Bounds(0, 0, w, bottom), nodes().filter { it.scrollable }.map { it.bounds }, leftmost)
        gesture(swipe.x1, swipe.y1, stroke(swipe.x1, swipe.y1, swipe.x2, swipe.y2, 0, 350))
    }

    /** Flicks sideways to the next or previous photo or page. */
    suspend fun flick(next: Boolean) {
        val (w, h) = screenSize()
        val (from, to) = if (next) 0.8f to 0.2f else 0.2f to 0.8f
        gesture(w * from, h * 0.45f, stroke(w * from, h * 0.45f, w * to, h * 0.45f, 0, 180))
    }

    /**
     * Why the model shouldn't run right now, or null if it can. A long run of model steps once heated the Fold to
     * 52 °C on the outside, and Android closed apps to free memory.
     */
    fun needsRest(): String? {
        val heat = service.getSystemService(PowerManager::class.java).currentThermalStatus
        val memory = ActivityManager.MemoryInfo().also { service.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        Log.i("SkyFold", "heat status $heat, ${memory.availMem shr 20} MB free${if (memory.lowMemory) ", low" else ""}")
        return when {
            heat >= PowerManager.THERMAL_STATUS_SEVERE -> "Your phone is too hot. Let it cool down for a few minutes."
            memory.lowMemory -> "Your phone is almost out of memory, so I stopped."
            else -> null
        }
    }

    fun isLocked(): Boolean = service.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /** Closes the notifications if something pulled them down. */
    fun closePanel() {
        if (frontApp() == SYSTEM_UI && Build.VERSION.SDK_INT >= 31) {
            acting()
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        }
    }

    fun back(): Boolean { acting(); return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }

    fun home(): Boolean { acting(); return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }

    /** Types into the focused field, or the top-most text field if nothing has focus. */
    fun inputText(text: String): Boolean {
        val field = focusedField() ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        acting()
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun focusedFieldLabel(): String? = focusedField()?.let {
        listOfNotNull(it.hintText?.toString(), it.contentDescription?.toString(), it.viewIdResourceName)
            .joinToString(" ").ifBlank { null }
    }

    private fun focusedField(): AccessibilityNodeInfo? =
        service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
            ?: snapshot().filter { it.second.isEditable }.minByOrNull { it.first.bounds.top }?.second

    fun pressEnter(): Boolean {
        val field = focusedField() ?: return false
        acting()
        return field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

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
        // Settings reopens on whatever page was left open. Go to its main list, where "tap Display" makes sense.
        // Other apps keep their place, because clearing them could lose something.
        if (packageName == "com.android.settings") intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        acting()
        service.startActivity(intent)
        return true
    }

    /** Opens Google Maps on a route, starting turn-by-turn if [start]. Falls back to any maps app. */
    fun navigate(destination: String, start: Boolean): Boolean {
        val q = Uri.encode(destination)
        val route = if (start) "google.navigation:q=$q" else "https://www.google.com/maps/dir/?api=1&destination=$q"
        return start(
            Intent(Intent.ACTION_VIEW, Uri.parse(route)).setPackage(MAPS),
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q")),
        )
    }

    fun inMaps(): Boolean = frontApp() == MAPS

    /** Shows places in Google Maps, or any maps app. */
    fun searchMaps(query: String): Boolean {
        val q = Uri.encode(query)
        return start(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=$q")).setPackage(MAPS),
            Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q")),
        )
    }

    /** Opens a page of the Settings app, from its top. */
    fun openSettings(action: String): Boolean = start(Intent(action).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK))

    /** Opens X with a post written but not sent. */
    fun draftOnX(text: String): Boolean =
        start(Intent(Intent.ACTION_VIEW, Uri.parse("https://x.com/intent/post?text=" + Uri.encode(text))).setPackage("com.twitter.android"))

    /** Starts the first of [intents] that some app can handle. */
    private fun start(vararg intents: Intent): Boolean {
        acting()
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

    private companion object {
        const val MAPS = "com.google.android.apps.maps"
        const val SYSTEM_UI = "com.android.systemui"
        val switchClass = Regex("(Switch|SwitchCompat|ToggleButton|CheckBox|RadioButton)$")
    }

    private suspend fun gesture(x: Float, y: Float, vararg strokes: GestureDescription.StrokeDescription): Boolean =
        letThrough(x, y) { dispatch(strokes) }

    private suspend fun dispatch(strokes: Array<out GestureDescription.StrokeDescription>): Boolean =
        suspendCancellableCoroutine { cont ->
            acting()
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

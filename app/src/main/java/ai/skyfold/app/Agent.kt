package ai.skyfold.app

import android.os.SystemClock
import android.util.Log
import ai.skyfold.core.Action
import ai.skyfold.core.ActionParseException
import ai.skyfold.core.ActionParser
import ai.skyfold.core.AppMatcher
import ai.skyfold.core.AppTips
import ai.skyfold.core.CommandRouter
import ai.skyfold.core.NodeMatcher
import ai.skyfold.core.Progress
import ai.skyfold.core.Prompts
import ai.skyfold.core.Route
import ai.skyfold.core.SafetyPolicy
import ai.skyfold.core.ScreenNode
import ai.skyfold.core.ScrollDirection
import ai.skyfold.core.SettingsMap
import ai.skyfold.core.TapAim
import ai.skyfold.core.Verdict
import ai.skyfold.core.allText
import ai.skyfold.core.at
import ai.skyfold.core.sameTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Runs one spoken command. Fast path first (accessibility tree only, no model);
 * the Sico-GUI model only runs when the fast path can't handle the command.
 */
class Agent(
    private val phone: PhoneControl,
    private val llama: LlamaClient,
    private val speech: SpeechInput,
    private val speaker: Speaker,
    private val settings: Settings,
    private val hud: Hud,
    private val facts: DeviceFacts,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private val _status = MutableStateFlow("Ready")
    val status: StateFlow<String> = _status
    val busy: Boolean get() = job?.isActive == true

    /** Recent events, newest last, shown on the setup screen so errors can be traced. */
    private val log = ArrayDeque<String>()
    fun recentLog(): List<String> = synchronized(log) { log.toList() }
    private fun note(line: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        Log.i(TAG, line)
        synchronized(log) {
            log.addLast("$t  $line")
            while (log.size > 40) log.removeFirst()
        }
    }

    /** Tap the mic: listen for one command, then run it. */
    fun listenAndRun() {
        if (busy) { stop(); return }
        job = scope.launch {
            _status.value = "Listening…"
            note("mic tapped, listening")
            val heard = speech.listen { _status.value = "“$it…”" }?.trim()
            // Very short results are usually background noise picked up after an accidental tap.
            if (heard.isNullOrBlank() || heard.length < 3) {
                note("heard nothing usable: '${heard.orEmpty()}'")
                _status.value = "Didn't catch that"
                return@launch
            }
            note("heard: '$heard'")
            execute(heard)
        }
    }

    /** Runs a command typed on SkyFold's own screen, once that screen is out of the way. */
    fun run(command: String) {
        note("typed: '$command'")
        job?.cancel()
        job = scope.launch {
            if (!phone.waitForOwnScreenToLeave()) {
                note("not run: SkyFold's own screen is still in front")
                _status.value = "Leave this screen first, then try again"
                return@launch
            }
            execute(command)
        }
    }

    /** Cancels whatever is running before its next action. */
    fun stop() {
        job?.cancel()
        speech.cancel()
        speaker.stop()
        clearDrawings()
        _status.value = "Stopped"
    }

    fun close() = scope.cancel()

    private fun clearDrawings() {
        following?.cancel()
        hud.clear()
    }

    /** Checks the model's eyesight up front, which also caches the system prompt for the first command. */
    fun warmUp() {
        scope.launch {
            try {
                if (llama.health()) modelSeesTheScreen()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note("warm-up failed: ${e.message}")
            }
        }
    }

    private val eyeTestLock = Mutex()
    private var eyesOk = false

    /** Runs [EyeTest] once per server run. The model may not act until it has passed. */
    private suspend fun modelSeesTheScreen(): Boolean = eyeTestLock.withLock {
        if (!eyesOk) eyesOk = EyeTest.passes(llama, SLOT_AGENT, settings.thinking, ::note)
        eyesOk
    }

    private suspend fun execute(command: String) {
        val t0 = System.currentTimeMillis()
        clearDrawings()
        _status.value = "“$command”"
        try {
            val route = CommandRouter.route(command)
            note("route: $route")
            runRoute(route, command)?.let { remember(command, it) }
            val ms = System.currentTimeMillis() - t0
            note("finished in $ms ms")
            if (_status.value.startsWith("“")) _status.value = "Done in $ms ms"
        } catch (e: CancellationException) {
            note("cancelled")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "command failed: '$command'", e)
            if (e is java.io.IOException) eyesOk = false // the server may come back with other settings
            val reason = explain(e)
            note("ERROR on '$command': $reason (${e::class.simpleName}: ${e.message})")
            _status.value = reason
            speaker.say(reason)
        }
    }

    // ---- Follow-ups ----

    private class Done(val at: Long, val line: String)
    private val recent = ArrayDeque<Done>()

    /** Keeps the last few finished commands, so "now find parking there" has something to refer to. */
    private fun remember(command: String, outcome: String) {
        recent.addLast(Done(SystemClock.elapsedRealtime(), "Already finished the earlier request \"$command\": $outcome"))
        while (recent.size > 3) recent.removeFirst()
    }

    private fun recentContext(): List<String> {
        val cutoff = SystemClock.elapsedRealtime() - FOLLOW_UP_WINDOW_MS
        return recent.filter { it.at >= cutoff }.map { it.line }
    }

    // ---- Fast path ----

    /** Runs a command. Returns a short description of what was done, or null if it wasn't finished. */
    private suspend fun runRoute(route: Route, command: String): String? = when (route) {
        Route.Stop -> { stop(); null }
        Route.Back -> if (phone.back()) "Went back." else null
        Route.Home -> if (phone.home()) "Went to the home screen." else null
        is Route.Scroll -> { phone.scroll(route.direction); "Scrolled ${route.direction.name.lowercase()}." }
        is Route.OpenApp -> openApp(route, command)
        is Route.Navigate -> navigate(route, command)
        is Route.Tap -> tap(route.target, command)
        is Route.Type -> type(route.text, command)
        is Route.Search -> search(route.query, command)
        is Route.MapsSearch ->
            if (phone.searchMaps(route.query)) { _status.value = "Maps: ${route.query}"; "Searched Maps for \"${route.query}\"." } else runModel(command)
        is Route.Fact -> answer(command, withContext(Dispatchers.IO) { facts.answer(route.kind) })
        is Route.PickItem -> pickItem(route.number, command)
        is Route.Show -> show(route.target, command)
        is Route.Locate -> locate(route.target, route.open, command)
        Route.Next -> turnPage(next = true)
        Route.Previous -> turnPage(next = false)
        is Route.PostOnX -> postOnX(route.text, command)
        is Route.Model -> runModel(route.task)
    }

    private suspend fun openApp(r: Route.OpenApp, command: String): String? {
        val app = AppMatcher.best(r.appName, phone.installedApps())
        if (app == null && r.rest == null) return show(r.appName, command) // "open the menu"
        if (app == null || !phone.launch(app.packageName)) return runModel(command)
        _status.value = "Opened ${app.label}"
        val opened = "Opened ${app.label}, as asked."
        val rest = r.rest ?: return opened
        phone.waitForIdle(maxMs = 3000)
        val next = CommandRouter.route(rest)
        note("then: $next")
        return if (next is Route.Model) runModel(next.task, listOf(opened)) else runRoute(next, rest)
    }

    private suspend fun navigate(r: Route.Navigate, command: String): String? {
        // "Navigate to Settings" means the app, not a town called Settings.
        AppMatcher.exact(r.destination, phone.installedApps())?.let { app ->
            if (phone.launch(app.packageName)) { _status.value = "Opened ${app.label}"; return "Opened ${app.label}." }
        }
        if (!phone.navigate(r.destination, r.start)) return runModel(command)
        _status.value = if (r.start) "Navigating to ${r.destination}" else "Directions to ${r.destination}"
        return "Showed the route to ${r.destination} in Maps."
    }

    private suspend fun tap(target: String, command: String): String? {
        val nodes = phone.nodes()
        val node = NodeMatcher.find(target, nodes) ?: return runModel(command)
        return tapNode(node, nodes)
    }

    /** Taps a node after the safety check, and makes sure it did something. */
    private suspend fun tapNode(node: ScreenNode, nodes: List<ScreenNode>): String? {
        if (!allowed(SafetyPolicy.checkTap(node.label, nodes.allText(), phone.onHomeScreen()))) return null
        val x = node.bounds.centerX.toFloat()
        val y = node.bounds.centerY.toFloat()
        val name = node.label.take(60)
        // The safety question can take a while, and the screen may have moved on.
        if (!sameTarget(nodes, phone.nodes(), x, y)) return failed("The screen changed, so I didn't tap $name.")
        hud.tapping(x, y, NodeMatcher.row(node, nodes))
        phone.tap(x, y)
        phone.waitForIdle()
        if (!phone.reacted()) return failed("I tapped $name, but nothing seems to have changed.")
        return "Tapped \"$name\"."
    }

    private suspend fun pickItem(number: Int, command: String): String? {
        val nodes = phone.nodes()
        val (w, h) = phone.screenSize()
        val entry = NodeMatcher.item(number, nodes, w, h) ?: return runModel(command)
        return tapNode(NodeMatcher.title(entry, nodes), nodes)
    }

    private suspend fun show(target: String, command: String): String? {
        val nodes = phone.nodes()
        val node = NodeMatcher.findClearly(target, nodes) ?: return runModel(command)
        return tapNode(node, nodes)
    }

    private suspend fun turnPage(next: Boolean): String {
        val nodes = phone.nodes()
        val button = nodes.firstOrNull { it.clickable && it.label.trim().equals(if (next) "next" else "previous", ignoreCase = true) }
        if (button != null) tapNode(button, nodes) else phone.flick(next)
        return if (next) "Went to the next one." else "Went to the previous one."
    }

    /** "Where is NFC?" goes there and circles it. "Show me the screen timeout setting" goes into it. */
    private suspend fun locate(target: String, open: Boolean, command: String): String? {
        if (!open) {
            val nodes = phone.nodes()
            NodeMatcher.findClearly(target, nodes)?.let { return circle(it, nodes, null, command) }
        }
        val place = SettingsMap.find(target) ?: return if (open) show(target, command) else runModel(command)
        if (!phone.openSettings(place.action)) return runModel(command)
        phone.waitForIdle()
        val inMainList = place.action == android.provider.Settings.ACTION_SETTINGS
        val node = findRow(place.labels, inMainList) ?: return runModel(command)
        val nodes = phone.nodes()
        return if (open && place.page) tapNode(node, nodes) else circle(node, nodes, place.section, command)
    }

    /** Scrolls down until a row with one of these names is on the screen. */
    private suspend fun findRow(names: List<String>, inMainList: Boolean): ScreenNode? {
        repeat(8) {
            val nodes = phone.nodes()
            for (name in names) NodeMatcher.find(name, nodes, atLeast = 0.9)?.let { return it }
            phone.scroll(ScrollDirection.DOWN, leftmost = inMainList)
            phone.waitForIdle(maxMs = 1500)
            if (Progress.sameScreen(nodes, phone.nodes())) return null // the end of the list
        }
        return null
    }

    private var following: Job? = null

    /** Circles something and says where it is. The circle follows it when the page scrolls. */
    private fun circle(node: ScreenNode, nodes: List<ScreenNode>, section: String?, command: String): String {
        val name = node.label.lineSequence().first().take(60)
        hud.circle(NodeMatcher.row(node, nodes))
        following?.cancel()
        following = scope.launch {
            repeat(24) {
                delay(500)
                val now = phone.nodes()
                val moved = now.filter { it.label == node.label }.minByOrNull { abs(it.bounds.top - node.bounds.top) }
                if (moved == null) { hud.clearCircle(); return@launch }
                hud.circle(NodeMatcher.row(moved, now))
            }
            hud.clearCircle()
        }
        val where = if (section == null || section == "Settings") name else "$section › $name"
        answer(command, "$where (circled)", spoken = if (section == null) "It's here." else "$name is in $section.")
        return "Circled \"$name\"" + if (section == null) "." else " in $section."
    }

    /** Shows an answer on a card and says it. */
    private fun answer(asked: String, text: String, spoken: String = text): String {
        note("answer: $text")
        _status.value = text
        hud.card(asked, text)
        speaker.say(spoken)
        return "Answered: $text"
    }

    /** Writes the post, reads it back, and only posts it after a spoken yes. */
    private suspend fun postOnX(text: String, command: String): String? {
        if (!phone.draftOnX(text)) return runModel(command)
        phone.waitForIdle(maxMs = 5000)
        fun ready(nodes: List<ScreenNode>): ScreenNode? =
            if (nodes.none { it.editable && it.text?.contains(text) == true }) null
            else nodes.firstOrNull { it.label.trim().equals("post", ignoreCase = true) }
        ready(phone.nodes()) ?: return failed("I couldn't write the post in X, so nothing was posted.")
        hud.card("Post on X?", text, forMs = 30_000)
        if (!allowed(Verdict.Confirm("About to post on X: $text. Say yes to post it."))) return null
        // Look again: the draft may have been edited while we asked.
        val nodes = phone.nodes()
        val button = ready(nodes) ?: return failed("The draft changed, so I didn't post it.")
        val x = button.bounds.centerX.toFloat()
        val y = button.bounds.centerY.toFloat()
        hud.tapping(x, y, NodeMatcher.row(button, nodes))
        phone.tap(x, y)
        phone.waitForIdle()
        if (ready(phone.nodes()) != null) return failed("X didn't take the post. The draft is still open.")
        return "Posted on X: \"$text\"."
    }

    /** Tells the user why a command wasn't finished. */
    private fun failed(reason: String): String? {
        note(reason)
        _status.value = reason
        speaker.say(reason)
        return null
    }

    private suspend fun type(text: String, command: String): String? {
        if (!allowed(SafetyPolicy.checkType(phone.focusedFieldLabel(), phone.nodes().allText()))) return null
        return if (phone.inputText(text)) "Typed \"$text\"." else runModel(command)
    }

    private suspend fun search(query: String, command: String): String? {
        val box = NodeMatcher.searchBox(phone.nodes()) ?: return runModel(command)
        phone.tap(box.bounds.centerX.toFloat(), box.bounds.centerY.toFloat())
        phone.waitForIdle(maxMs = 1000)
        if (!allowed(SafetyPolicy.checkType(phone.focusedFieldLabel(), phone.nodes().allText()))) return null
        if (!phone.inputText(query)) return runModel(command)
        return if (pressEnter()) "Searched for \"$query\"." else null
    }

    private suspend fun pressEnter(): Boolean =
        allowed(SafetyPolicy.checkEnter(phone.focusedFieldLabel(), phone.nodes().allText())) && phone.pressEnter()

    // ---- Model path ----

    /** [done] is what the fast path already did for this same command. */
    private suspend fun runModel(task: String, done: List<String> = emptyList()): String? {
        if (!eyesOk) _status.value = "Checking the model…"
        if (!modelSeesTheScreen()) {
            _status.value = "The model isn't reading the screen correctly, so I won't let it tap. Run scripts/tune.sh on your computer."
            speaker.say("The model isn't reading the screen correctly, so I won't let it tap anything.")
            return null
        }
        val history = (recentContext() + done).toMutableList()
        var parseFailures = 0
        var changes = 0
        var stuck = 0
        var last: Pair<Action, Screenshot>? = null
        val tried = HashMap<String, Int>()
        for (step in 1..settings.maxSteps) {
            _status.value = "Thinking (step $step)…"
            val shot = hud.hiddenWhile { phone.screenshot(maxSide = settings.screenshotSize) }
            val nothing = last?.let { (did, before) ->
                when {
                    did is Action.Scroll && Progress.listStayed(before.nodes, shot.nodes) ->
                        "The list didn't move, so this is its end. Open a row you can see, or use search."
                    !phone.reacted() && before.page == shot.page && Progress.sameScreen(before.nodes, shot.nodes) ->
                        "Nothing on the screen changed."
                    else -> null
                }
            }
            if (nothing != null) {
                note("step $step: the last action changed nothing")
                if (++stuck >= 3) return failed("I'm stuck on this screen, so I stopped.")
                history[history.lastIndex] += " $nothing"
            } else stuck = 0
            last = null
            for (tip in AppTips.forTask(phone.frontApp(), task)) if (tip !in history) history += tip
            val prompt = Prompts.user(task, history + phone.whereAmI())
            val reply = llama.chat(Prompts.SYSTEM, prompt, shot.jpeg, SLOT_AGENT, settings.thinking) { soFar ->
                ActionParser.partialAnswer(soFar)?.let { hud.card(task, it) }
            }
            note("step $step: ${reply.timing()}")
            val parsed = try {
                ActionParser.parse(reply.text)
            } catch (e: ActionParseException) {
                note("step $step: unusable output (${e.message}): ${reply.text.takeLast(200)}")
                if (++parseFailures >= 2) throw e
                continue
            }
            note("step $step: ${parsed.action} | ${parsed.summary}")
            val action = parsed.action
            // Opening and closing the same thing over and over looks like progress from step to step, but isn't.
            if (action !is Action.Scroll && action !is Action.Wait && action !is Action.Answer && action !is Action.Status) {
                val times = Progress.key(action, shot.nodes, shot.screenWidth, shot.screenHeight)
                    ?.let { tried.merge(it, 1, Int::plus) } ?: 0
                if (times >= 3) {
                    note("step $step: the same action on the same screen again ($times times), not doing it")
                    if (times >= 4) return failed("I'm going in circles, so I stopped.")
                    history += "You already tried this twice on this screen and it didn't help: ${parsed.summary} Do something else."
                    continue
                }
            }
            when (action) {
                is Action.Answer -> {
                    return answer(task, action.text)
                }
                is Action.Status -> {
                    val msg = if (action.complete) "Done." else "I couldn't do that."
                    _status.value = msg
                    speaker.say(msg)
                    return if (action.complete) parsed.summary.ifBlank { "Done." } else null
                }
                else -> when (perform(action, shot, parsed.summary)) {
                    Outcome.DONE -> changes = 0
                    Outcome.STOP -> return null
                    Outcome.SCREEN_CHANGED -> {
                        note("step $step: the screen changed while the model was thinking, looking again")
                        if (++changes >= 3) return failed("The screen keeps changing, so I stopped.")
                        phone.waitForIdle()
                        continue
                    }
                }
            }
            history += parsed.summary.ifBlank { describe(action) }
            if (action !is Action.Wait) last = action to shot
            phone.waitForIdle()
        }
        _status.value = "Stopped after ${settings.maxSteps} steps"
        speaker.say("I stopped after ${settings.maxSteps} steps.")
        return null
    }

    private enum class Outcome { DONE, SCREEN_CHANGED, STOP }

    /**
     * Runs one model action through the safety policy, but only if the screen still shows what the model saw.
     * That is checked again after the safety question, which can take a while.
     */
    private suspend fun perform(action: Action, shot: Screenshot, summary: String): Outcome {
        val w = shot.screenWidth
        val h = shot.screenHeight
        val screenText = { phone.nodes().allText() }
        when (action) {
            is Action.Click, is Action.DoubleTap, is Action.LongPress -> {
                val p = when (action) {
                    is Action.Click -> action.at
                    is Action.DoubleTap -> action.at
                    is Action.LongPress -> action.at
                    else -> error("unreachable")
                }
                val aim = p.toPixels(w, h)
                val at = TapAim.correct(summary, aim.first, aim.second, shot.nodes, w, h)?.let { named ->
                    note("aimed at \"${shot.nodes.at(aim.first, aim.second)?.label?.take(40)}\", moved to \"${named.label.take(40)}\"")
                    named.bounds.centerX.toFloat() to named.bounds.centerY.toFloat()
                } ?: aim
                val (x, y) = at
                if (phone.changedSince(shot, at)) return Outcome.SCREEN_CHANGED
                if (!allowed(SafetyPolicy.checkTap(phone.labelAt(x, y), screenText(), phone.onHomeScreen()))) return Outcome.STOP
                if (phone.changedSince(shot, at)) return Outcome.SCREEN_CHANGED
                hud.tapping(x, y, shot.nodes.at(x, y)?.let { NodeMatcher.row(it, shot.nodes) })
                when (action) {
                    is Action.Click -> phone.tap(x, y)
                    is Action.DoubleTap -> phone.doubleTap(x, y)
                    else -> phone.longPress(x, y)
                }
            }
            is Action.Drag -> {
                val from = action.from.toPixels(w, h)
                val (x1, y1) = from
                val (x2, y2) = action.to.toPixels(w, h)
                if (phone.changedSince(shot, from)) return Outcome.SCREEN_CHANGED
                phone.drag(x1, y1, x2, y2)
            }
            is Action.InputText -> {
                if (phone.changedSince(shot)) return Outcome.SCREEN_CHANGED
                if (!allowed(SafetyPolicy.checkType(phone.focusedFieldLabel(), screenText()))) return Outcome.STOP
                if (phone.changedSince(shot)) return Outcome.SCREEN_CHANGED
                phone.inputText(action.text)
            }
            is Action.Scroll -> phone.scroll(action.direction)
            Action.NavigateBack -> if (phone.changedSince(shot)) return Outcome.SCREEN_CHANGED else phone.back()
            Action.NavigateHome -> phone.home()
            Action.KeyboardEnter -> {
                if (phone.changedSince(shot)) return Outcome.SCREEN_CHANGED
                if (!pressEnter()) return Outcome.STOP
            }
            Action.Wait -> delay(1000)
            is Action.Answer, is Action.Status -> Unit
        }
        return Outcome.DONE
    }

    /** Applies a safety verdict. Confirm means: say the question, listen for a spoken yes. */
    private suspend fun allowed(v: Verdict): Boolean = when (v) {
        Verdict.Allow -> true
        is Verdict.Block -> { _status.value = v.reason; speaker.say(v.reason); false }
        is Verdict.Confirm -> {
            _status.value = v.question
            speaker.sayAndWait(v.question)
            val yes = SafetyPolicy.isYes(speech.listen())
            if (!yes) { _status.value = "Cancelled"; speaker.say("Okay, cancelled.") }
            yes
        }
    }

    /** Turns an exception into a short spoken reason instead of a generic error. */
    private fun explain(e: Exception): String = when {
        e is java.net.ConnectException -> "I can't reach the model. Is the server running on the phone?"
        e is java.net.SocketTimeoutException -> "The model took too long to answer."
        e is ActionParseException -> "The model's answer didn't contain an action I could use."
        e.message?.startsWith("screenshot") == true -> "I couldn't take a screenshot of this app."
        e.message?.startsWith("model server returned") == true -> "The model server returned an error."
        else -> "Something went wrong: ${e::class.simpleName}."
    }

    private fun describe(a: Action): String = when (a) {
        is Action.Click -> "Tapped at ${a.at.x.toInt()},${a.at.y.toInt()}."
        is Action.InputText -> "Typed \"${a.text}\"."
        is Action.Scroll -> "Scrolled ${a.direction.name.lowercase()}."
        else -> "Did ${a::class.simpleName}."
    }

    companion object {
        private const val TAG = "SkyFold"
        /** Agent steps always use this llama-server slot so its prompt cache stays warm. */
        const val SLOT_AGENT = 0
        /** How long a finished command stays in the model's context for follow-ups. */
        private const val FOLLOW_UP_WINDOW_MS = 3 * 60_000L
    }
}

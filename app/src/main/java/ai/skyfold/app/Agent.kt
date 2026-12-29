package ai.skyfold.app

import android.os.SystemClock
import android.util.Log
import ai.skyfold.core.Action
import ai.skyfold.core.ActionParseException
import ai.skyfold.core.ActionParser
import ai.skyfold.core.AppMatcher
import ai.skyfold.core.AppTips
import ai.skyfold.core.Bounds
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
import ai.skyfold.core.buttonText
import ai.skyfold.core.isSwitch
import ai.skyfold.core.isTextField
import ai.skyfold.core.isUnreadable
import ai.skyfold.core.sameTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** What SkyFold is doing: nothing, waiting for a command, waiting with the mic off, or carrying one out. */
enum class Mode { OFF, LISTENING, MUTED, WORKING }

/**
 * Listens for spoken commands and runs them, from [toggle] until it's been quiet for a while. Fast path first (accessibility tree only, no model);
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
    private val _mode = MutableStateFlow(Mode.OFF)
    val mode: StateFlow<Mode> = _mode
    private val _status = MutableStateFlow("")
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

    /** Replaces whatever is running. */
    private fun start(block: suspend CoroutineScope.() -> Unit) {
        job?.cancel()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (job === coroutineContext[Job]) { _mode.value = Mode.OFF; speech.release() }
            }
        }
        job = next
        next.start()
    }

    /** The side button, the quick panel or the app icon: starts listening, or stops if SkyFold is in use. */
    fun toggle() {
        if (busy) { stop(); return }
        if (phone.isLocked()) return // nobody should be able to talk a locked phone into anything
        note("started, listening")
        start {
            try { converse() } finally { note("stopped listening") }
        }
    }

    private val muted = MutableStateFlow(false)
    /** The part of the conversation that a tap on the bar ends: listening, or the command that's running. */
    private var turn: Job? = null

    /** A tap on the bar: mutes or unmutes the mic, or stops the command that's running. */
    fun tapped() {
        when (_mode.value) {
            Mode.LISTENING -> { muted.value = true; turn?.cancel() }
            Mode.MUTED -> muted.value = false
            Mode.WORKING -> turn?.let {
                it.cancel()
                speaker.stop()
                clearDrawings()
                _status.value = "Stopped"
            } ?: stop()
            Mode.OFF -> Unit
        }
    }

    /** Runs [block] so that a tap can end it without ending the conversation. */
    private suspend fun takeTurn(block: suspend () -> Unit) = coroutineScope {
        val mine = launch(start = CoroutineStart.LAZY) { block() }
        turn = mine
        mine.join()
        turn = null
    }

    /** Takes one command after another, until it has been quiet for a while. */
    private suspend fun converse() {
        muted.value = false
        var quietSince = SystemClock.elapsedRealtime()
        var failures = 0
        var worked = false // whether it could listen at all since the last command
        var showing = 0L // when the last result came up, to leave it readable
        var begun: String? = null // a sentence that stopped in the middle
        var ignored = 0
        while (true) {
            if (muted.value) {
                _status.value = "Muted"
                _mode.value = Mode.MUTED
                withTimeoutOrNull(MUTED_MS) { muted.first { !it } } ?: break
                quietSince = SystemClock.elapsedRealtime()
                showing = 0
                begun = null
            }
            val began = SystemClock.elapsedRealtime()
            if (began - showing > READ_MS) _status.value = "Listening"
            _mode.value = Mode.LISTENING
            var heard: String? = null
            var problem: String? = null
            takeTurn {
                try {
                    heard = speech.listen(quietSince + QUIET_MS - began) { _status.value = listOfNotNull(begun, it).joinToString(" ") }
                    problem = speech.problem
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem = "Speech recognition isn't working right now (${e::class.simpleName})."
                }
            }
            if (muted.value) continue
            val now = SystemClock.elapsedRealtime()
            val said = heard?.trim().orEmpty()
            if (said.length < 2 || CommandRouter.isFiller(said)) {
                val reason = problem
                if (reason == null) { failures = 0; worked = true } else {
                    note("not listening: $reason")
                    if (++failures >= 3 || !worked && now - quietSince > QUIET_MS - 1000) { failed(reason); break }
                    delay(300)
                }
                if (now - quietSince > QUIET_MS - 1000) { _status.value = begun?.let { "Didn't catch the rest of “$it”" }.orEmpty(); break }
                continue
            }
            failures = 0
            worked = false
            if (CommandRouter.isOverheard(said)) {
                note("ignored ${said.split(' ').size} words that don't sound like a command")
                _status.value = "That was too long for me"
                if (++ignored >= 2) break // probably the TV
                showing = now
                quietSince = now
                begun = null
                continue
            }
            ignored = 0
            val whole = begun?.let { CommandRouter.continued(it, said) } ?: said
            note("heard: '$whole'")
            if (CommandRouter.isUnfinished(whole)) {
                begun = whole
                _status.value = "$whole … go on"
                showing = now + QUIET_MS // until the rest comes
                quietSince = now
                continue
            }
            begun = null
            _mode.value = Mode.WORKING
            takeTurn { execute(whole); speaker.awaitQuiet() }
            showing = SystemClock.elapsedRealtime()
            quietSince = showing
        }
    }

    /** Runs a command typed on SkyFold's own screen, once that screen is out of the way. */
    fun run(command: String) {
        note("typed: '$command'")
        if (command.isBlank()) { _status.value = "Type a command first"; return }
        start {
            _status.value = command
            _mode.value = Mode.WORKING
            if (!phone.waitForOwnScreenToLeave()) {
                note("not run: SkyFold's own screen is still in front")
                _status.value = "Leave this screen first, then try again"
                return@start
            }
            when (command.trim().lowercase()) {
                "debug screen" -> logScreen()
                "debug hear" -> hearRecordings()
                else ->
                    if (command.trim().startsWith("debug ", ignoreCase = true)) _status.value = "There's no such debug command"
                    else execute(command)
            }
        }
    }

    /** For testing speech with the microphone off: takes commands from hear1.wav, hear2.wav, … in the app's files folder. */
    private suspend fun hearRecordings() {
        val n = speech.hearRecordings()
        note("listening to $n recordings, not to the microphone")
        if (n == 0) { _status.value = "There are no recordings to listen to"; return }
        try { converse() } finally { note("stopped listening") }
    }

    /** For fixing wrong taps: writes what the app can read on the screen to the phone's own log. */
    private fun logScreen() {
        val (w, h) = phone.screenSize()
        Log.i(TAG, "screen ${w}x$h ${phone.frontApp()}")
        for (n in phone.nodes()) {
            val flags = listOfNotNull("click".takeIf { n.clickable }, "scroll".takeIf { n.scrollable }, "edit".takeIf { n.editable }, "check".takeIf { n.checkable })
            if (n.label.isBlank() && flags.isEmpty()) continue
            Log.i(TAG, "node ${n.bounds.run { "$left,$top,$right,$bottom" }} $flags ${n.className?.substringAfterLast('.')} ${n.viewId?.substringAfter('/')} '${n.label.take(40)}'")
        }
        for (line in phone.hidden()) Log.i(TAG, line)
        _status.value = "Wrote the screen to the log"
    }

    /** Cancels whatever is running before its next action. */
    fun stop() {
        job?.cancel()
        speaker.stop()
        clearDrawings()
        _status.value = ""
        _mode.value = Mode.OFF
    }

    fun close() = scope.cancel()

    private fun clearDrawings() {
        following?.cancel()
        watching?.cancel()
        hud.clear()
    }

    private val eyeTestLock = Mutex()
    private var eyesOk = false

    /** Runs [EyeTest] once per server run. The model may not act until it has passed. */
    private suspend fun modelSeesTheScreen(): Boolean = eyeTestLock.withLock {
        if (!eyesOk) eyesOk = EyeTest.passes(llama, SLOT_AGENT, settings.thinking, ::note)
        eyesOk
    }

    /** Whether the model may be used. Says why if not. */
    private suspend fun modelIsReady(): Boolean {
        phone.needsRest()?.let { failed(it); return false }
        if (!eyesOk) _status.value = "Checking the model…"
        if (modelSeesTheScreen()) return true
        _status.value = "The model isn't reading the screen correctly, so I won't let it tap. Run scripts/tune.sh on your computer."
        speaker.say("The model isn't reading the screen correctly, so I won't let it tap anything.")
        return false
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
            note("ERROR on '$command' after ${System.currentTimeMillis() - t0} ms: $reason (${e::class.simpleName}: ${e.message})")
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
        is Route.Search ->
            if (phone.inMaps()) runRoute(Route.MapsSearch(route.query), command) else search(route.query, command)
        is Route.MapsSearch ->
            if (phone.searchMaps(route.query)) { _status.value = "Maps: ${route.query}"; "Searched Maps for \"${route.query}\"." } else runModel(command)
        is Route.Fact -> answer(command, withContext(Dispatchers.IO) { facts.answer(route.kind) })
        is Route.PickItem -> pickItem(route.number, command)
        is Route.Show -> show(route.target, command)
        is Route.Locate -> locate(route.target, route.open, command)
        Route.Next -> turnPage(next = true)
        Route.Previous -> turnPage(next = false)
        is Route.PostOnX -> postOnX(route.text, command)
        is Route.Ask -> ask(route.question)
        is Route.AskScreen -> askScreen(route.question, command)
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
        val next = CommandRouter.routeIn(app.label, rest)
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
        val node = NodeMatcher.find(target, nodes) ?: return runModel(command, maxSteps = A_FEW, oneTap = true, target = target)
        return tapNode(node, nodes, command)
    }

    private var watching: Job? = null

    /**
     * Call this before a tap that ends a command. An advert can open a website a few seconds later. If nobody asked
     * for one, this goes back and says so.
     */
    private fun watchForWebsite(command: String) {
        watching?.cancel()
        if (SafetyPolicy.mayOpenWebsites(command) || phone.inBrowser()) return
        watching = scope.launch {
            repeat(20) {
                delay(200)
                if (phone.inBrowser()) { leaveWebsite(); return@launch }
            }
        }
    }

    private suspend fun leaveWebsite(): String? {
        for (i in 1..2) {
            if (!phone.inBrowser()) break
            phone.back()
            delay(800)
        }
        return failed(if (phone.inBrowser()) "That opened a website, so I stopped." else "That opened a website, so I went back.")
    }

    /** Taps a node after the safety check, and makes sure it did something. */
    private suspend fun tapNode(node: ScreenNode, nodes: List<ScreenNode>, command: String): String? {
        if (!allowed(SafetyPolicy.checkTap(node.label, nodes.allText(), phone.onHomeScreen()))) return null
        val x = node.bounds.centerX.toFloat()
        val y = node.bounds.centerY.toFloat()
        val name = node.label.take(60)
        val (w, h) = phone.screenSize()
        if (x < 0 || y < 0 || x >= w || y >= h) return failed("$name isn't on the screen yet. Try again in a moment.")
        if (!allowed(SafetyPolicy.checkWebsite(command, nodes.buttonText(x, y)))) return null
        // The safety question can take a while, and the screen may have moved on.
        if (!sameTarget(nodes, phone.nodes(), x, y)) return failed("The screen changed, so I didn't tap $name.")
        hud.tapping(x, y, NodeMatcher.row(node, nodes))
        watchForWebsite(command)
        phone.tap(x, y)
        phone.waitForIdle()
        if (!phone.reacted()) return failed("I tapped $name, but nothing seems to have changed.")
        return "Tapped \"$name\"."
    }

    private suspend fun pickItem(number: Int, command: String): String? {
        val (w, h) = phone.screenSize()
        val title = lookFor { now -> NodeMatcher.item(number, now, w, h)?.let { NodeMatcher.title(it, now) } }
            ?: return runModel(command, maxSteps = A_FEW, oneTap = true)
        val nodes = phone.nodes()
        if (isSwitch(title, nodes)) return failed("That's a switch, so I left it alone.")
        return tapNode(title, nodes, command)
    }

    private fun isSwitch(node: ScreenNode, nodes: List<ScreenNode>): Boolean =
        nodes.isSwitch(node.bounds.centerX.toFloat(), node.bounds.centerY.toFloat())

    /**
     * Looks for something on the screen. A page that was only just opened gets a moment to fill in and to stop
     * sliding: until then, things are cut off at the edge of the screen.
     */
    private suspend fun lookFor(tries: Int = 12, find: (List<ScreenNode>) -> ScreenNode?): ScreenNode? {
        var last: ScreenNode? = null
        for (i in 1..tries) {
            val node = find(phone.nodes())
            if (!phone.justActed() || (node != null && node.bounds == last?.bounds)) return node
            last = node
            delay(if (node != null) 80 else 150)
        }
        return last
    }

    private suspend fun show(target: String, command: String): String? {
        val node = lookFor { NodeMatcher.findClearly(target, it) }
        if (node != null) {
            val nodes = phone.nodes()
            // Showing something isn't changing it.
            return if (isSwitch(node, nodes)) circle(node, nodes, null, command) else tapNode(node, nodes, command)
        }
        // "The photos" of a restaurant are in this app. Without this, the model once went looking in the Gallery.
        if (CommandRouter.isPart(target)) return runModel(command, maxSteps = 3, stay = !phone.onHomeScreen())
        AppMatcher.exact(target, phone.installedApps())?.let { app ->
            if (phone.launch(app.packageName)) { _status.value = "Opened ${app.label}"; return "Opened ${app.label}." }
        }
        return runModel(command, maxSteps = A_FEW)
    }

    private suspend fun turnPage(next: Boolean): String? {
        val nodes = phone.nodes()
        val button = nodes.firstOrNull { it.clickable && it.label.trim().equals(if (next) "next" else "previous", ignoreCase = true) }
        if (button == null && next) {
            val (w, h) = phone.screenSize()
            NodeMatcher.firstPhoto(nodes, w, h)?.let { return if (tapNode(it, nodes, "next") != null) "Opened the first photo." else null }
        }
        if (button != null) tapNode(button, nodes, "next") else phone.flick(next)
        return if (next) "Went to the next one." else "Went to the previous one."
    }

    /** "Where is NFC?" goes there and circles it. "Show me the screen timeout setting" goes into it. */
    private suspend fun locate(target: String, open: Boolean, command: String): String? {
        if (!open) {
            val nodes = phone.nodes()
            NodeMatcher.findClearly(target, nodes)?.let { return circle(it, nodes, null, command) }
        }
        val place = SettingsMap.find(target) ?: return if (open) show(target, command) else point(target, null, command)
        if (!phone.openSettings(place.action)) return runModel(command)
        phone.waitForIdle()
        val inMainList = place.action == android.provider.Settings.ACTION_SETTINGS
        val node = findRow(place.labels, inMainList, scroll = !place.unreadable) ?: return point(place.labels.first(), place.section, command)
        val nodes = phone.nodes()
        return if (open && place.page && !isSwitch(node, nodes)) tapNode(node, nodes, command) else circle(node, nodes, place.section, command)
    }

    /** Scrolls down, then back up, until a row with one of these names is on the screen. */
    private suspend fun findRow(names: List<String>, inMainList: Boolean, scroll: Boolean): ScreenNode? {
        fun look(nodes: List<ScreenNode>) = names.firstNotNullOfOrNull { NodeMatcher.find(it, nodes, atLeast = 0.87) }
        // Scrolling before the page has filled in would go straight past the row.
        lookFor(if (scroll) 12 else 4, ::look)?.let { return it }
        if (scroll) for (direction in listOf(ScrollDirection.DOWN, ScrollDirection.UP)) {
            for (i in 1..8) {
                val before = phone.nodes()
                phone.scroll(direction, leftmost = inMainList)
                phone.waitForIdle(maxMs = 1500)
                look(phone.nodes())?.let { return it }
                if (Progress.sameScreen(before, phone.nodes())) break // the end of the list
            }
        }
        note("no row called ${names.joinToString(" or ")} here")
        return null
    }

    /**
     * Has the model say where something is, for things the phone doesn't describe to apps. Whatever it picks is
     * circled and never tapped, so a wrong guess can't change anything.
     */
    private suspend fun point(target: String, section: String?, command: String): String? {
        if (!modelIsReady()) return null
        val history = mutableListOf<String>()
        for (step in 1..A_FEW) {
            _status.value = "Looking for $target…"
            val shot = hud.hiddenWhile { phone.screenshot(maxSide = settings.screenshotSize) }
            val prompt = Prompts.user("Tap \"$target\" on this screen.", history + phone.whereAmI())
            val reply = llama.chat(Prompts.SYSTEM, prompt, shot.jpeg, SLOT_AGENT, settings.thinking)
            val parsed = ActionParser.parse(reply.text)
            note("pointing: ${parsed.action} | ${parsed.summary} | ${reply.timing()}")
            val action = parsed.action
            if (action is Action.Scroll) {
                phone.scroll(action.direction)
                phone.waitForIdle()
                history += parsed.summary
                continue
            }
            if (action !is Action.Click) break
            if (phone.changedSince(shot)) continue
            val (x, y) = action.at.toPixels(shot.screenWidth, shot.screenHeight)
            val spot = NodeMatcher.spot(target, x, y, shot.nodes, shot.screenWidth, shot.screenHeight) ?: break
            return circle(target, spot, shot.nodes, section, command)
        }
        // On a Settings page it's more use to say so than to go looking elsewhere.
        return if (section != null) failed("I can't find $target on this page.") else runModel(command)
    }

    /** Answers a question about what's on the screen, from its picture and the words the phone can read on it. */
    private suspend fun askScreen(question: String, command: String): String? {
        if (!modelIsReady()) return null
        _status.value = "Thinking…"
        val words = phone.nodes().filter { !it.editable }.map { it.label }.filter { it.length > 1 }.distinct().joinToString("\n").take(2500)
        // With little to read, it's probably a photo, such as a menu, and its small print needs more pixels.
        val size = if (words.length < 300) maxOf(settings.screenshotSize, PHOTO_SIZE) else settings.screenshotSize
        val shot = hud.hiddenWhile { phone.screenshot(maxSide = size) }
        val prompt = "Text on the screen:\n$words\n\nQuestion: $question"
        val reply = llama.chat(SCREEN_PROMPT, prompt, shot.jpeg, SLOT_ASK, thinking = false, maxTokens = 160, grammar = null) { soFar ->
            val text = soFar.substringAfterLast("</think>").trim()
            if (text.isNotEmpty() && !NOT_HERE.startsWith(text.take(NOT_HERE.length))) hud.card(question, text)
        }
        val text = reply.text.substringAfterLast("</think>").trim()
        note("asked about the screen (${words.length} characters, $size px): ${reply.timing()}")
        if (text.isEmpty() || NOT_HERE in text) return runModel(command)
        return answer(question, text)
    }

    /** Answers a general question from what the model knows. The words appear as it writes them. */
    private suspend fun ask(question: String): String? {
        if (!modelIsReady()) return null
        _status.value = "Thinking…"
        val reply = llama.chat(ASK_PROMPT, question, null, SLOT_ASK, thinking = false, maxTokens = 200, grammar = null) { soFar ->
            soFar.substringAfterLast("</think>").trim().takeIf { it.isNotEmpty() }?.let { hud.card(question, it) }
        }
        note("asked: ${reply.timing()}")
        val text = reply.text.substringAfterLast("</think>").trim()
        return if (text.isEmpty()) failed("I don't have an answer to that.") else answer(question, text)
    }

    private var following: Job? = null

    private fun circle(node: ScreenNode, nodes: List<ScreenNode>, section: String?, command: String): String =
        circle(node.label.lineSequence().first().take(60), NodeMatcher.line(node, nodes), section, command) { now ->
            now.filter { it.label == node.label }.minByOrNull { abs(it.bounds.top - node.bounds.top) }?.let { NodeMatcher.line(it, now) }
        }

    /** Circles a place without any words of its own. It moves along with the nearest words. */
    private fun circle(name: String, spot: Bounds, nodes: List<ScreenNode>, section: String?, command: String): String {
        val words = nodes.filter { it.label.isNotBlank() && !it.scrollable }.minByOrNull { abs(it.bounds.centerY - spot.centerY) }
        return circle(name, spot, section, command) { now ->
            if (words == null) spot
            else now.filter { it.label == words.label }.minByOrNull { abs(it.bounds.top - words.bounds.top) }?.bounds?.let {
                val dx = it.left - words.bounds.left
                val dy = it.top - words.bounds.top
                Bounds(spot.left + dx, spot.top + dy, spot.right + dx, spot.bottom + dy)
            }
        }
    }

    /** Circles something and says where it is. [find] finds it again after the page has scrolled, or null if it's gone. */
    private fun circle(name: String, spot: Bounds, section: String?, command: String, find: (List<ScreenNode>) -> Bounds?): String {
        hud.circle(spot)
        following?.cancel()
        following = scope.launch {
            repeat(24) {
                delay(500)
                hud.circle(find(phone.nodes()) ?: run { hud.clearCircle(); return@launch })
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

    /**
     * [done] is what the fast path already did for this same command. With [oneTap], the first tap ends it. With
     * [stay], it ends when the model leaves the app that's open. [target] is what "tap …" named, and the only thing
     * the model may tap then.
     */
    private suspend fun runModel(
        task: String, done: List<String> = emptyList(), maxSteps: Int = settings.maxSteps,
        oneTap: Boolean = false, stay: Boolean = false, target: String? = null,
    ): String? {
        if (!modelIsReady()) return null
        val app = phone.frontApp()
        val history = (recentContext() + done).toMutableList()
        var parseFailures = 0
        var changes = 0
        var stuck = 0
        var last: Pair<Action, Screenshot>? = null
        val tried = HashMap<String, Int>()
        var typed = false // whether the last thing it did was to type
        var webIsFine = phone.inBrowser() || SafetyPolicy.mayOpenWebsites(task)
        for (step in 1..maxSteps) {
            if (!webIsFine && phone.inBrowser()) {
                if (!allowed(Verdict.Confirm("This opened a website. Say yes to go on there."))) return leaveWebsite()
                webIsFine = true
            }
            if (stay && phone.frontApp() != app) {
                phone.closePanel()
                return failed("That isn't in the app that was open, so I stopped.")
            }
            if (step > 1) phone.needsRest()?.let { return failed(it) }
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
            if (stay && action == Action.NavigateHome) return failed("I can't see that here.")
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
                    // It sometimes calls a search done with the words typed but Enter not pressed.
                    if (action.complete && typed && SafetyPolicy.isSearch(task, phone.focusedFieldLabel()) && pressEnter()) {
                        note("step $step: pressed Enter to start the search")
                        phone.waitForIdle()
                    }
                    val msg = if (action.complete) "Done." else "I couldn't do that."
                    _status.value = msg
                    speaker.say(msg)
                    return if (action.complete) parsed.summary.ifBlank { "Done." } else null
                }
                else -> when (perform(action, shot, parsed.summary, task, target, oneTap)) {
                    Outcome.DONE -> changes = 0
                    Outcome.SWITCH -> {
                        note("step $step: not touched: that may be a switch, and the command doesn't ask to change anything")
                        history += "That may be a switch or a slider, and the task doesn't ask to change it. Read what it says, but don't touch it."
                        continue
                    }
                    Outcome.PANEL -> {
                        note("step $step: not dragged: that would pull down the notifications")
                        history += "That pulls down the notifications, which the task doesn't need. Look inside the app instead."
                        continue
                    }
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
            if (action !is Action.Wait) { last = action to shot; typed = action is Action.InputText }
            phone.waitForIdle()
            // "Tap Display" is one tap. Letting the model go on from there is how it once ended up on an order page.
            if (oneTap && action is Action.Click) {
                _status.value = "Tapped it"
                return "Tapped it: ${parsed.summary}"
            }
        }
        if (!webIsFine && phone.inBrowser()) return leaveWebsite()
        return failed("I stopped after $maxSteps steps.")
    }

    private enum class Outcome { DONE, SCREEN_CHANGED, SWITCH, PANEL, STOP }

    /**
     * Runs one model action through the safety policy, but only if the screen still shows what the model saw.
     * That is checked again after the safety question, which can take a while.
     */
    private suspend fun perform(action: Action, shot: Screenshot, summary: String, task: String, target: String?, lastTap: Boolean): Outcome {
        val switches = SafetyPolicy.mayFlipSwitches(task)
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
                if (!switches && (shot.nodes.isSwitch(x, y) || shot.nodes.isUnreadable(x, y, w, h) && SafetyPolicy.couldBeSwitch(phone.frontApp(), summary))) {
                    return Outcome.SWITCH
                }
                if (target != null && !NodeMatcher.couldBe(target, x, y, shot.nodes, w, h)) {
                    note("not tapped: \"${shot.nodes.buttonText(x, y).take(60)}\" isn't $target")
                    failed("I can't see $target here.")
                    return Outcome.STOP
                }
                if (phone.changedSince(shot, at)) return Outcome.SCREEN_CHANGED
                if (!allowed(SafetyPolicy.checkTap(phone.labelAt(x, y), screenText(), phone.onHomeScreen(), phone.nodes().isTextField(x, y)))) return Outcome.STOP
                if (!allowed(SafetyPolicy.checkWebsite(task, phone.nodes().buttonText(x, y)))) return Outcome.STOP
                if (phone.changedSince(shot, at)) return Outcome.SCREEN_CHANGED
                hud.tapping(x, y, shot.nodes.at(x, y)?.let { NodeMatcher.row(it, shot.nodes) })
                if (lastTap) watchForWebsite(task)
                when (action) {
                    is Action.Click -> phone.tap(x, y)
                    is Action.DoubleTap -> phone.doubleTap(x, y)
                    else -> phone.longPress(x, y)
                }
            }
            is Action.Drag -> {
                if (!switches && SafetyPolicy.isSettings(phone.frontApp())) return Outcome.SWITCH
                val from = action.from.toPixels(w, h)
                val (x1, y1) = from
                val (x2, y2) = action.to.toPixels(w, h)
                if (SafetyPolicy.opensPanel(task, y1, y2, h)) return Outcome.PANEL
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
        is Verdict.Block -> { note("refused: ${v.reason}"); _status.value = v.reason; speaker.say(v.reason); false }
        is Verdict.Confirm -> {
            _status.value = v.question
            speaker.sayAndWait(v.question)
            val yes = SafetyPolicy.isYes(speech.listen(YES_MS))
            note("asked: ${v.question} ${if (yes) "Yes" else "No yes"}")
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
        private const val SLOT_ASK = 1
        private const val ASK_PROMPT = "You are a helpful assistant on a phone. Answer in one to three short sentences, in plain text. " +
            "If the answer needs live information or you aren't sure, say so."
        private const val NOT_HERE = "NOT_HERE"
        private const val SCREEN_PROMPT = "You answer questions about what a phone is showing. You get the text on the screen and a picture of it. " +
            "Answer in one or two short sentences, in plain text. When asked to recommend or choose, name one item exactly as it is written there and say why. " +
            "Never make up an item. If the screen doesn't show what the question needs, reply only $NOT_HERE."
        private const val PHOTO_SIZE = 1536
        /** How long it keeps listening when nobody says anything. */
        private const val QUIET_MS = 20_000L
        /** How long to wait for a spoken yes. */
        private const val YES_MS = 10_000L
        private const val MUTED_MS = 2 * 60_000L
        /** How long a result stays on the bar before it says "Listening" again. */
        private const val READ_MS = 4_000L
        /** How far the model may go when it only has to find something a shortcut couldn't. */
        private const val A_FEW = 5
        /** How long a finished command stays in the model's context for follow-ups. */
        private const val FOLLOW_UP_WINDOW_MS = 3 * 60_000L
    }
}

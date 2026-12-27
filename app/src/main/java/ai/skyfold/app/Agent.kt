package ai.skyfold.app

import android.util.Log
import ai.skyfold.core.Action
import ai.skyfold.core.ActionParseException
import ai.skyfold.core.ActionParser
import ai.skyfold.core.AppMatcher
import ai.skyfold.core.CommandRouter
import ai.skyfold.core.NodeMatcher
import ai.skyfold.core.Prompts
import ai.skyfold.core.Route
import ai.skyfold.core.SafetyPolicy
import ai.skyfold.core.Verdict
import ai.skyfold.core.allText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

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
            val heard = speech.listen()?.trim()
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

    /** Run a typed or spoken command. */
    fun run(command: String) {
        note("typed: '$command'")
        job?.cancel()
        job = scope.launch { execute(command) }
    }

    /** Cancels whatever is running before its next action. */
    fun stop() {
        job?.cancel()
        speech.cancel()
        speaker.stop()
        _status.value = "Stopped"
    }

    fun close() = scope.cancel()

    /** Loads the system prompt into the model's cache so the first command is fast. */
    fun warmUp() {
        scope.launch {
            runCatching {
                if (llama.health()) {
                    llama.chat(Prompts.SYSTEM, Prompts.user("warm up", emptyList()), null, SLOT_AGENT, false, maxTokens = 1)
                    Log.i(TAG, "prompt cache warmed")
                }
            }
        }
    }

    private suspend fun execute(command: String) {
        val t0 = System.currentTimeMillis()
        _status.value = "“$command”"
        try {
            val route = CommandRouter.route(command)
            note("route: $route")
            when (val r = route) {
                Route.Stop -> stop()
                Route.Back -> phone.back()
                Route.Home -> phone.home()
                is Route.Scroll -> phone.scroll(r.direction)
                is Route.OpenApp -> openApp(r, command)
                is Route.Tap -> tap(r.target, command)
                is Route.Type -> type(r.text, command)
                is Route.Search -> search(r.query, command)
                is Route.Model -> runModel(r.task)
            }
            val ms = System.currentTimeMillis() - t0
            note("finished in $ms ms")
            if (_status.value.startsWith("“")) _status.value = "Done in $ms ms"
        } catch (e: CancellationException) {
            note("cancelled")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "command failed: '$command'", e)
            val reason = explain(e)
            note("ERROR on '$command': $reason (${e::class.simpleName}: ${e.message})")
            _status.value = reason
            speaker.say(reason)
        }
    }

    // ---- Fast path ----

    private suspend fun openApp(r: Route.OpenApp, command: String) {
        val app = AppMatcher.best(r.appName, phone.installedApps())
        if (app == null || !phone.launch(app.packageName)) { runModel(command); return }
        _status.value = "Opened ${app.label}"
        val followUp = r.followUp ?: return
        phone.waitForIdle(maxMs = 3000)
        runModel(followUp)
    }

    private suspend fun tap(target: String, command: String) {
        val nodes = phone.nodes()
        val node = NodeMatcher.find(target, nodes) ?: run { runModel(command); return }
        if (!allowed(SafetyPolicy.checkTap(node.label, nodes.allText()))) return
        phone.tap(node.bounds.centerX.toFloat(), node.bounds.centerY.toFloat())
    }

    private suspend fun type(text: String, command: String) {
        if (!allowed(SafetyPolicy.checkType(phone.focusedFieldLabel(), phone.nodes().allText()))) return
        if (!phone.inputText(text)) runModel(command)
    }

    private suspend fun search(query: String, command: String) {
        val nodes = phone.nodes()
        val box = NodeMatcher.firstEditable(nodes) ?: NodeMatcher.find("search", nodes)
        if (box == null) { runModel(command); return }
        phone.tap(box.bounds.centerX.toFloat(), box.bounds.centerY.toFloat())
        phone.waitForIdle(maxMs = 1000)
        if (!phone.inputText(query)) { runModel(command); return }
        phone.pressEnter()
    }

    // ---- Model path ----

    private suspend fun runModel(task: String) {
        val history = mutableListOf<String>()
        var parseFailures = 0
        for (step in 1..settings.maxSteps) {
            _status.value = "Thinking (step $step)…"
            val shot = phone.screenshot()
            val prompt = Prompts.user(task, history)
            // Thinking is trained in, but it can run past the token budget and lose the tool call.
            // If that happens, ask again for this step with thinking off.
            val reply = llama.chat(Prompts.SYSTEM, prompt, shot.jpeg, SLOT_AGENT, settings.thinking && parseFailures == 0)
            note("step $step: ${reply.ms} ms, prompt=${reply.promptTokens} cached=${reply.cachedTokens} finish=${reply.finishReason}")
            val parsed = try {
                ActionParser.parse(reply.text)
            } catch (e: ActionParseException) {
                note("step $step: unusable output (${e.message}): ${reply.text.takeLast(200)}")
                if (++parseFailures >= 2) throw e
                continue
            }
            note("step $step: ${parsed.action}")
            val action = parsed.action
            when (action) {
                is Action.Answer -> { _status.value = action.text; speaker.say(action.text); return }
                is Action.Status -> {
                    val msg = if (action.complete) "Done." else "I couldn't do that."
                    _status.value = msg
                    speaker.say(msg)
                    return
                }
                else -> if (!perform(action, shot)) return
            }
            history += parsed.summary.ifBlank { describe(action) }
            phone.waitForIdle()
        }
        _status.value = "Stopped after ${settings.maxSteps} steps"
        speaker.say("I stopped after ${settings.maxSteps} steps.")
    }

    /** Runs one model action through the safety policy. Returns false to end the task. */
    private suspend fun perform(action: Action, shot: Screenshot): Boolean {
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
                val (x, y) = p.toPixels(w, h)
                if (!allowed(SafetyPolicy.checkTap(phone.labelAt(x, y), screenText()))) return false
                when (action) {
                    is Action.Click -> phone.tap(x, y)
                    is Action.DoubleTap -> phone.doubleTap(x, y)
                    else -> phone.longPress(x, y)
                }
            }
            is Action.Drag -> {
                val (x1, y1) = action.from.toPixels(w, h)
                val (x2, y2) = action.to.toPixels(w, h)
                phone.drag(x1, y1, x2, y2)
            }
            is Action.InputText -> {
                if (!allowed(SafetyPolicy.checkType(phone.focusedFieldLabel(), screenText()))) return false
                phone.inputText(action.text)
            }
            is Action.Scroll -> phone.scroll(action.direction)
            Action.NavigateBack -> phone.back()
            Action.NavigateHome -> phone.home()
            Action.KeyboardEnter -> phone.pressEnter()
            Action.Wait -> phone.waitForIdle(maxMs = 1500)
            is Action.Answer, is Action.Status -> Unit
        }
        return true
    }

    /** Applies a safety verdict. Confirm means: say the question, listen for a spoken yes. */
    private suspend fun allowed(v: Verdict): Boolean = when (v) {
        Verdict.Allow -> true
        is Verdict.Block -> { _status.value = v.reason; speaker.say(v.reason); false }
        is Verdict.Confirm -> {
            _status.value = v.question
            speaker.sayAndWait(v.question)
            val answer = speech.listen()?.lowercase().orEmpty()
            val yes = Regex("\\b(yes|yeah|yep|go ahead|do it|confirm|sure)\\b").containsMatchIn(answer)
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
    }
}

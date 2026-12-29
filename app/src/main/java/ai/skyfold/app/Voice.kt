package ai.skyfold.app

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

/** Speech to text. Swap in Fluid Speech Pro (LiteRT) here later; see docs/SPEECH.md. */
interface SpeechInput {
    /**
     * Listens for one command; null if nothing was heard. Gives up after [waitMs] unless someone is speaking by then.
     * [onWords] gets the words so far. Call on the main thread.
     */
    suspend fun listen(waitMs: Long, onWords: (String) -> Unit = {}): String?
    /** Lets go of the recogniser once the conversation is over. */
    fun release()
    /** Why the last [listen] couldn't hear anything at all, or null if it was only quiet. */
    val problem: String?
    /** Until [release], hears the test recordings on the phone, one per [listen], and not the microphone. Returns how many there are. */
    fun hearRecordings(): Int
}

/**
 * Uses Android's on-device recogniser (Samsung/Google, no network) as the first version.
 * The original build used Fluid Speech Pro for ~0.1 s per command.
 *
 * SkyFold records the sound itself: when the recogniser opens the microphone, it beeps every time it stops listening.
 */
class AndroidSpeechInput(private val context: Context) : SpeechInput {
    /** Kept for a whole conversation: making a new one while Android closes the last one fails now and then (error 11). */
    private var recognizer: SpeechRecognizer? = null
    private val main = Handler(Looper.getMainLooper())
    override var problem: String? = null
        private set
    private var recordings: ArrayDeque<File>? = null
    private var listening: Sound? = null

    override fun hearRecordings(): Int {
        val files = context.getExternalFilesDir(null)?.listFiles { f -> f.name.startsWith("hear") && f.extension == "wav" }.orEmpty()
        recordings = ArrayDeque(files.sortedBy { it.name })
        return files.size
    }

    /** What to listen to, or null to let the recogniser use the microphone itself. */
    private fun sound(): Sound? {
        val files = recordings
        if (files != null) return FileSound(files.removeFirstOrNull())
        if (Build.VERSION.SDK_INT < 33) return null
        return try {
            MicSound()
        } catch (e: Exception) {
            Log.w("SkyFold", "can't record: ${e.message}")
            null
        }
    }

    private fun create(): SpeechRecognizer =
        if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }

    override suspend fun listen(waitMs: Long, onWords: (String) -> Unit): String? {
        val quietUntil = SystemClock.uptimeMillis() + waitMs
        val sound = sound().also { listening = it } ?: return listenOnce(null, quietUntil, onWords)
        try {
            // A noise ends the recogniser's turn. The sound stays open, so words that come right after it aren't lost.
            while (true) {
                val words = listenOnce(sound, quietUntil, onWords)
                if (words != null || problem != null || SystemClock.uptimeMillis() > quietUntil - 500) return words
                delay(20)
            }
        } finally {
            sound.close()
        }
    }

    /** One turn of the recogniser: a command, a noise, or silence until [quietUntil]. */
    private suspend fun listenOnce(sound: Sound?, quietUntil: Long, onWords: (String) -> Unit): String? = suspendCancellableCoroutine { cont ->
        val r = recognizer ?: create().also { recognizer = it }
        val feed = sound?.let { SoundFeed(it) }
        var patience = quietUntil
        var ending = false
        var words: String? = null
        var done = false
        fun clean() {
            done = true
            main.removeCallbacksAndMessages(r)
            feed?.stop()
        }
        fun later(at: Long, block: () -> Unit) = main.postAtTime({ if (!done) block() }, r, at)
        fun finish(text: String?) {
            if (done) return
            clean()
            if (text == null && problem == null && recordings == null && feed?.silent == true) {
                problem = "No sound is coming from the microphone. Another app may be using it, or it's turned off."
            }
            if (cont.isActive) cont.resume(text)
        }
        fun giveUp(text: String?) {
            problem = null
            r.cancel()
            finish(text)
        }
        /** Someone finished speaking. When SkyFold passes on the sound, the recogniser would wait for more until it stops. */
        fun ended() {
            if (feed == null || done || ending) return
            ending = true
            feed.stop()
            r.stopListening()
            later(SystemClock.uptimeMillis() + RESULT_MS) { giveUp(words) } // it usually sends the result before this
        }
        fun checkQuiet(): Unit = when {
            words != null -> Unit
            SystemClock.uptimeMillis() >= patience -> giveUp(null)
            else -> { later(patience) { checkQuiet() }; Unit }
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) = result(results)
            override fun onSegmentResults(segmentResults: Bundle) = result(segmentResults)
            override fun onEndOfSegmentedSession() = finish(words)
            private fun result(results: Bundle) {
                problem = null
                finish(results.words() ?: words)
            }
            override fun onError(error: Int) {
                if (done) return
                if (ending) { giveUp(words); return } // it reports closing the sound as an error, also after a noise
                problem = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> null
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "SkyFold isn't allowed to use the microphone."
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
                        "Offline speech for your language isn't on this phone yet."
                    else -> "Speech recognition isn't working right now (error $error)."
                }
                if (problem != null && recognizer === r) { // start afresh next time
                    r.destroy()
                    recognizer = null
                }
                finish(null)
            }
            override fun onReadyForSpeech(params: Bundle?) { feed?.received() }
            override fun onBeginningOfSpeech() {
                patience = maxOf(quietUntil, SystemClock.uptimeMillis() + WORDS_MS) // it may only be a noise
            }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() = ended()
            override fun onPartialResults(partialResults: Bundle?) {
                if (done) return
                val now = partialResults?.words() ?: return
                // Talk that goes on and on isn't a command.
                if (words == null) later(SystemClock.uptimeMillis() + COMMAND_MS) { giveUp(null) }
                words = now
                onWords(now)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        later(quietUntil) { checkQuiet() }
        later(quietUntil + COMMAND_MS) { giveUp(null) } // whatever happens, the microphone goes off
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            if (feed != null) {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, feed.output)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, Sound.RATE)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            }
        }
        feed?.start()
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            clean() // never leave the microphone on
            throw e
        }
        cont.invokeOnCancellation { clean(); r.cancel() }
    }

    private fun Bundle.words(): String? =
        getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }

    private companion object {
        /** How long after a sound the first words may take. */
        const val WORDS_MS = 4_000L
        /** The longest a command may take to say. */
        const val COMMAND_MS = 30_000L
        /** How long to wait for the final words once someone stops speaking. */
        const val RESULT_MS = 700L
    }

    override fun release() {
        recognizer?.destroy()
        recognizer = null
        listening?.close()
        listening = null
        recordings = null
    }
}

/** On-device text to speech for short spoken replies. */
class Speaker(context: Context) {
    @Volatile private var ready = false
    private val waiting = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(context) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) tts.language = Locale.getDefault()
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = over(id)
            override fun onStop(id: String, interrupted: Boolean) = over(id)
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = over(id)
        })
    }

    private fun over(id: String) {
        if (current == id) current = null
        waiting.remove(id)?.invoke()
    }

    /** What's being said now. */
    @Volatile private var current: String? = null

    private fun speak(id: String, text: String) {
        current = id
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) over(id)
    }

    fun say(text: String) {
        if (ready) speak("s" + System.nanoTime(), text)
    }

    /** Waits until nothing is being said, so the mic doesn't hear it. */
    suspend fun awaitQuiet() {
        withTimeoutOrNull(60_000) { while (current != null) delay(50) }
    }

    /** Speaks and returns once speech has finished, so the mic doesn't hear it. */
    suspend fun sayAndWait(text: String) {
        if (!ready) return
        val id = "w" + System.nanoTime()
        suspendCancellableCoroutine<Unit> { cont ->
            waiting[id] = { if (cont.isActive) cont.resume(Unit) }
            speak(id, text)
            cont.invokeOnCancellation { waiting.remove(id); tts.stop() }
        }
    }

    fun stop() {
        current = null
        tts.stop()
    }

    fun shutdown() = tts.shutdown()
}

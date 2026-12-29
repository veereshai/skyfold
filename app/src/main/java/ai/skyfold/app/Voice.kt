package ai.skyfold.app

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    private var listening: SoundFeed? = null

    override fun hearRecordings(): Int {
        val files = context.getExternalFilesDir(null)?.listFiles { f -> f.name.startsWith("hear") && f.extension == "wav" }.orEmpty()
        recordings = ArrayDeque(files.sortedBy { it.name })
        return files.size
    }

    /** What to listen to, or null to let the recogniser use the microphone itself. */
    private fun feed(): SoundFeed? {
        val files = recordings
        if (files != null) return SoundFeed(FileSound(files.removeFirstOrNull()))
        if (Build.VERSION.SDK_INT < 33) return null
        return try {
            SoundFeed(MicSound())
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

    override suspend fun listen(waitMs: Long, onWords: (String) -> Unit): String? = suspendCancellableCoroutine { cont ->
        val r = recognizer ?: create().also { recognizer = it }
        val feed = feed().also { listening = it }
        lateinit var giveUp: Runnable
        fun finish(text: String?) {
            main.removeCallbacks(giveUp)
            feed?.stop()
            if (text == null && problem == null && recordings == null && feed?.silent == true) {
                problem = "No sound is coming from the microphone. Another app may be using it, or it's turned off."
            }
            if (cont.isActive) cont.resume(text)
        }
        giveUp = Runnable {
            problem = null
            r.cancel()
            finish(null)
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                problem = null
                finish(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onError(error: Int) {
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
            override fun onBeginningOfSpeech() = main.removeCallbacks(giveUp)
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() && cont.isActive }?.let(onWords)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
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
            feed?.stop() // never leave the microphone on
            throw e
        }
        main.postDelayed(giveUp, waitMs)
        cont.invokeOnCancellation { main.removeCallbacks(giveUp); feed?.stop(); r.cancel() }
    }

    override fun release() {
        recognizer?.destroy()
        recognizer = null
        listening?.stop()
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

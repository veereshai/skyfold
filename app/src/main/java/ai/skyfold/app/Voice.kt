package ai.skyfold.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume

/** Speech to text. Swap in Fluid Speech Pro (LiteRT) here later; see docs/SPEECH.md. */
interface SpeechInput {
    /** Listens for one command; null if nothing was heard. [onWords] gets the words so far. Call on the main thread. */
    suspend fun listen(onWords: (String) -> Unit = {}): String?
    fun cancel()
}

/**
 * Uses Android's on-device recogniser (Samsung/Google, no network) as the first version.
 * The original build used Fluid Speech Pro for ~0.1 s per command.
 */
class AndroidSpeechInput(private val context: Context) : SpeechInput {
    private var recognizer: SpeechRecognizer? = null

    override suspend fun listen(onWords: (String) -> Unit): String? = suspendCancellableCoroutine { cont ->
        val r = if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        recognizer = r
        fun finish(text: String?) {
            r.destroy()
            if (recognizer === r) recognizer = null
            if (cont.isActive) cont.resume(text)
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                finish(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }
            override fun onError(error: Int) = finish(null)
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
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
        }
        r.startListening(intent)
        cont.invokeOnCancellation { r.cancel(); r.destroy() }
    }

    override fun cancel() {
        recognizer?.cancel()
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
            override fun onDone(id: String) { waiting.remove(id)?.invoke() }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { waiting.remove(id)?.invoke() }
        })
    }

    fun say(text: String) {
        if (ready) tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "say")
    }

    /** Speaks and returns once speech has finished, so the mic doesn't hear it. */
    suspend fun sayAndWait(text: String) {
        if (!ready) return
        val id = "w" + System.nanoTime()
        suspendCancellableCoroutine<Unit> { cont ->
            waiting[id] = { if (cont.isActive) cont.resume(Unit) }
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            cont.invokeOnCancellation { waiting.remove(id); tts.stop() }
        }
    }

    fun stop() = tts.stop()
    fun shutdown() = tts.shutdown()
}

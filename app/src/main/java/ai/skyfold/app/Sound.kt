package ai.skyfold.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants.POLLERR
import android.system.OsConstants.POLLHUP
import android.system.OsConstants.POLLOUT
import android.system.StructPollfd
import android.util.Log
import java.io.Closeable
import java.io.File
import kotlin.concurrent.thread

/** Something to listen to, in one go or in several: 16-bit mono sound at [RATE]. */
interface Sound : Closeable {
    /** Fills [piece], waiting until that much sound has come in. False if there's no more. */
    fun read(piece: ByteArray): Boolean

    companion object {
        const val RATE = 16_000
        const val PIECE_MS = 40L
        const val PIECE_BYTES = (RATE * 2 * PIECE_MS / 1000).toInt()
    }
}

/** The microphone. It's on from the moment this is made until [close]. */
@SuppressLint("MissingPermission") // checked before SkyFold starts listening
class MicSound : Sound {
    private val record = AudioRecord(
        MediaRecorder.AudioSource.VOICE_RECOGNITION, Sound.RATE,
        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Sound.RATE * 2 * 2, // two seconds
    )

    init {
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "the microphone didn't open" }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "the microphone didn't start" }
        } catch (e: IllegalStateException) {
            record.release()
            throw e
        }
    }

    private var open = true

    @Synchronized override fun read(piece: ByteArray): Boolean {
        var at = 0
        while (at < piece.size) {
            if (!open) return false
            val n = record.read(piece, at, piece.size - at)
            if (n <= 0) return false
            at += n
        }
        return true
    }

    @Synchronized override fun close() {
        if (!open) return
        open = false
        runCatching { record.stop() }
        record.release()
    }
}

/** A recording played at normal speed, then silence, to test spoken commands with the microphone off. */
class FileSound(wav: File?) : Sound {
    private val bytes = wav?.readBytes() ?: ByteArray(0)
    private var at = bytes.startOfSound()

    override fun read(piece: ByteArray): Boolean {
        Thread.sleep(Sound.PIECE_MS)
        val n = minOf(piece.size, bytes.size - at)
        bytes.copyInto(piece, 0, at, at + n)
        piece.fill(0, n, piece.size)
        at += n
        return true
    }

    override fun close() {}

    private fun ByteArray.startOfSound(): Int {
        val mark = "data".toByteArray()
        val found = (12..minOf(size - 8, 4096)).firstOrNull { i -> mark.indices.all { this[i + it] == mark[it] } }
        return if (found == null) size else found + 8
    }
}

/** Passes [sound] to the speech recogniser through a pipe, until [stop]. It leaves [sound] open for the next one. */
class SoundFeed(private val sound: Sound) {
    private val pipe = ParcelFileDescriptor.createPipe()
    /** The end the recogniser reads from. */
    val output: ParcelFileDescriptor = pipe[0]
    @Volatile private var on = true
    /** Whether there has only been perfect silence, which a working microphone never gives. */
    @Volatile var silent = true
        private set

    fun start() {
        thread(name = "skyfold-sound", isDaemon = true) {
            val piece = ByteArray(Sound.PIECE_BYTES)
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                    while (on && sound.read(piece)) {
                        if (silent && piece.any { it.toInt() != 0 }) silent = false
                        if (!hasRoom()) break
                        out.write(piece)
                    }
                }
            } catch (e: Exception) {
                if (on) Log.w("SkyFold", "passing on sound failed", e) // it also fails when the recogniser stops first
            }
        }
    }

    /** Waits for the recogniser to catch up, so that writing never hangs. False once it has stopped reading. */
    private fun hasRoom(): Boolean {
        val end = StructPollfd().apply { fd = pipe[1].fileDescriptor; events = POLLOUT.toShort() }
        while (on) if (Os.poll(arrayOf(end), 100) > 0) return end.revents.toInt() and (POLLERR or POLLHUP) == 0
        return false
    }

    /** The recogniser has its own copy of [output] now. Before that, closing it would break the request on its way there. */
    fun received() {
        runCatching { output.close() }
    }

    fun stop() {
        on = false
    }
}

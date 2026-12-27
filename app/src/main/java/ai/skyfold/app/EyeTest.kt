package ai.skyfold.app

import ai.skyfold.core.Action
import ai.skyfold.core.ActionParser
import ai.skyfold.core.Prompts
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.ByteArrayOutputStream

/**
 * Checks that the model really sees the screen before it may touch the phone.
 *
 * Some NPU settings make the model write garbage. The grammar turns even garbage into a valid
 * tap, just in a random place, so format alone proves nothing. This draws a small fake screen
 * and asks for two taps with known answers. scripts/tune.sh finds settings that pass.
 */
object EyeTest {
    private const val W = 540
    private const val H = 860
    private val buttons = mapOf(
        "Coffee" to RectF(20f, 120f, 180f, 175f),
        "Gas" to RectF(190f, 120f, 350f, 175f),
        "Parking" to RectF(360f, 120f, 520f, 175f),
        "Saved places" to RectF(20f, 300f, 520f, 410f),
        "Directions" to RectF(280f, 630f, 520f, 695f),
    )

    suspend fun passes(llama: LlamaClient, slot: Int, thinking: Boolean, note: (String) -> Unit): Boolean {
        val jpeg = draw()
        for (name in listOf("Directions", "Gas")) {
            val reply = llama.chat(Prompts.SYSTEM, Prompts.user("Tap \"$name\"", emptyList()), jpeg, slot, thinking)
            val action = ActionParser.parse(reply.text).action
            val hit = action is Action.Click &&
                action.at.toPixels(W, H).let { (x, y) -> buttons.getValue(name).contains(x, y) }
            note("eye test \"$name\": ${if (hit) "ok" else "MISSED with $action"} | ${reply.timing()}")
            if (!hit) return false
        }
        return true
    }

    private fun draw(): ByteArray {
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap).apply { drawColor(Color.rgb(244, 244, 244)) }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 24f; textAlign = Paint.Align.CENTER }
        for ((name, r) in buttons) {
            canvas.drawRoundRect(r, 14f, 14f, fill)
            canvas.drawText(name, r.centerX(), r.centerY() + 8f, ink)
        }
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }
}

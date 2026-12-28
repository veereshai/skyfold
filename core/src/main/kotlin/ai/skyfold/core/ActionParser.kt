package ai.skyfold.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ActionParseException(message: String) : Exception(message)

/** Parses Sico-GUI output: `<think>…</think><summary>…</summary><tool_call>{json}</tool_call>`. */
object ActionParser {
    private val summaryRe = Regex("<summary>(.*?)</summary>", RegexOption.DOT_MATCHES_ALL)
    private val toolCallRe = Regex("<tool_call>(.*?)</tool_call>", RegexOption.DOT_MATCHES_ALL)
    private val json = Json { isLenient = true }

    fun parse(modelOutput: String): ModelStep {
        // Without a reasoning parser the thinking precedes </think> in the same field.
        val text = modelOutput.substringAfterLast("</think>")
        val summary = summaryRe.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        val call = toolCallRe.find(text)?.groupValues?.get(1)?.trim()
            ?: throw ActionParseException("no <tool_call> in model output")
        val obj = try {
            json.parseToJsonElement(call).jsonObject
        } catch (e: Exception) {
            throw ActionParseException("tool_call is not a JSON object: $call")
        }
        return ModelStep(summary, toAction(obj))
    }

    private val answerSoFar = Regex("\"action_type\"\\s*:\\s*\"answer\"\\s*,\\s*\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)")

    /** The start of an answer that's still being written, or null if the model isn't answering (yet). */
    fun partialAnswer(outputSoFar: String): String? {
        val raw = answerSoFar.find(outputSoFar.substringAfterLast("</think>"))?.groupValues?.get(1) ?: return null
        val whole = raw.replace(Regex("\\\\u[0-9a-fA-F]{0,3}$"), "") // half of a \\uXXXX
        return runCatching { json.parseToJsonElement("\"$whole\"").jsonPrimitive.content }.getOrNull()?.ifBlank { null }
    }

    fun toAction(obj: JsonObject): Action {
        fun str(key: String): String =
            obj[key]?.jsonPrimitive?.content ?: throw ActionParseException("missing '$key'")
        fun point(key: String): NormPoint {
            val arr: JsonArray = obj[key]?.jsonArray ?: throw ActionParseException("missing '$key'")
            if (arr.size != 2) throw ActionParseException("'$key' must have 2 numbers")
            return NormPoint(arr[0].jsonPrimitive.double, arr[1].jsonPrimitive.double)
        }
        return when (val type = str("action_type")) {
            "click" -> Action.Click(point("coordinate"))
            "double_tap" -> Action.DoubleTap(point("coordinate"))
            "long_press" -> Action.LongPress(point("coordinate"))
            "drag" -> Action.Drag(point("start_coordinate"), point("end_coordinate"))
            "input_text" -> Action.InputText(str("text"))
            "answer" -> Action.Answer(str("text"))
            "navigate_home" -> Action.NavigateHome
            "navigate_back" -> Action.NavigateBack
            "scroll" -> Action.Scroll(
                when (obj["direction"]?.jsonPrimitive?.content ?: "down") {
                    "up" -> ScrollDirection.UP
                    "left" -> ScrollDirection.LEFT
                    "right" -> ScrollDirection.RIGHT
                    else -> ScrollDirection.DOWN
                },
            )
            "status" -> Action.Status(str("goal_status") == "complete")
            "wait" -> Action.Wait
            "keyboard_enter" -> Action.KeyboardEnter
            else -> throw ActionParseException("unknown action_type '$type'")
        }
    }
}

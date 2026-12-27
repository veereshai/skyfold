package ai.skyfold.core

/**
 * A llama.cpp grammar (GBNF) for Sico-GUI's output format. The server only lets the model pick
 * tokens that fit it, so every step ends in exactly one action [ActionParser] can read, and
 * a step can't ramble: summaries and thoughts have a hard length limit.
 *
 * It guarantees the format, not the judgement. scripts/tune.sh checks that the model really
 * sees the screen with the current server settings.
 */
object ModelGrammar {
    // scripts/skyfold_model.py reads this block too, so the scripts test what the app sends.
    private val RULES: String = """
step ::= "<summary>" [^<\n]{0,120} "</summary>\n<tool_call>" action "</tool_call>"
action ::= "{" ws "\"action_type\":" ws kind ws "}"
kind ::= tap | drag | typed | scroll | status | plain
tap ::= ("\"click\"" | "\"double_tap\"" | "\"long_press\"") sep "\"coordinate\":" ws point
drag ::= "\"drag\"" sep "\"start_coordinate\":" ws point sep "\"end_coordinate\":" ws point
typed ::= ("\"input_text\"" | "\"answer\"") sep "\"text\":" ws string
scroll ::= "\"scroll\"" sep "\"direction\":" ws ("\"up\"" | "\"down\"" | "\"left\"" | "\"right\"")
status ::= "\"status\"" sep "\"goal_status\":" ws ("\"complete\"" | "\"infeasible\"")
plain ::= "\"navigate_home\"" | "\"navigate_back\"" | "\"wait\"" | "\"keyboard_enter\""
point ::= "[" num sep num "]"
num ::= "1000" | [0-9] [0-9]? [0-9]?
string ::= "\"" char{1,400} "\""
char ::= [^"\\\x00-\x1f] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4})
sep ::= "," ws
ws ::= " "?
""".trim()

    /** Thinking off: the chat template already closed the think block, so go straight to the step. */
    private val DIRECT = "root ::= step\n$RULES"

    /** Thinking on: up to 600 characters of thought (about 150 tokens), then the step. */
    private val THINKING = "root ::= [^<]{0,600} \"</think>\\n\" step\n$RULES"

    fun forStep(thinking: Boolean): String = if (thinking) THINKING else DIRECT
}

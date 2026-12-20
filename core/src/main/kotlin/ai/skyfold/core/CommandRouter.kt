package ai.skyfold.core

/**
 * The fast path. Most spoken commands are simple enough to handle from the accessibility
 * tree alone, so the vision model only runs for [Route.Model].
 */
sealed interface Route {
    data object Stop : Route
    data object Back : Route
    data object Home : Route
    data class Scroll(val direction: ScrollDirection) : Route
    /** Launch an app; if [followUp] is set, hand the whole command to the model afterwards. */
    data class OpenApp(val appName: String, val followUp: String?) : Route
    data class Tap(val target: String) : Route
    data class Type(val text: String) : Route
    data class Search(val query: String) : Route
    data class Model(val task: String) : Route
}

object CommandRouter {
    private val stopWords = setOf("stop", "cancel", "abort", "never mind", "nevermind", "halt")
    private val openRe = Regex("^(?:please )?(?:open|launch|start|run|go to)\\s+(.+?)(?:\\s+(?:and|then|and then)\\s+(.+))?$")
    private val tapRe = Regex("^(?:please )?(?:tap|click|press|hit|select|choose)\\s+(?:on\\s+)?(?:the\\s+)?(.+)$")
    private val typeRe = Regex("^(?:please )?(?:type|write|enter)\\s+(.+)$")
    private val searchRe = Regex("^(?:please )?search(?: for)?\\s+(.+)$")
    private val scrollRe = Regex("^(?:please )?(?:scroll|swipe)(?:\\s+(up|down|left|right))?$")

    fun route(utterance: String): Route {
        val orig = utterance.trim()
        val raw = orig.trimEnd('.', '!', '?')
        val c = Text.normalize(raw)
        if (c.isEmpty()) return Route.Model(raw)
        if (c in stopWords || stopWords.any { c.startsWith("$it ") && c.split(' ').size <= 3 }) return Route.Stop
        when (c) {
            "back", "go back", "previous", "go back please" -> return Route.Back
            "home", "go home", "home screen", "go to home screen", "go to the home screen" -> return Route.Home
        }
        scrollRe.matchEntire(c)?.let { m ->
            val dir = when (m.groupValues[1]) {
                "up" -> ScrollDirection.UP
                "left" -> ScrollDirection.LEFT
                "right" -> ScrollDirection.RIGHT
                else -> ScrollDirection.DOWN
            }
            return Route.Scroll(dir)
        }
        // Match the original text (lowercased) so typed text keeps its punctuation.
        val lower = orig.lowercase()
        openRe.matchEntire(c)?.let { m ->
            val follow = m.groupValues[2].ifBlank { null }
            return Route.OpenApp(m.groupValues[1], follow?.let { raw })
        }
        searchRe.matchEntire(lower)?.let { return Route.Search(orig.substring(orig.length - it.groupValues[1].length).trimEnd('.', '?')) }
        typeRe.matchEntire(lower)?.let { return Route.Type(orig.substring(orig.length - it.groupValues[1].length)) }
        tapRe.matchEntire(c)?.let { return Route.Tap(it.groupValues[1]) }
        return Route.Model(raw)
    }
}

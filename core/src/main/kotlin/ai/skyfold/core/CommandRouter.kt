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
    /** Launch an app; [rest] is what to do once it's open ("open Maps and navigate to Reston"). */
    data class OpenApp(val appName: String, val rest: String?) : Route
    /** Hand a destination to Google Maps. [start] begins turn-by-turn; otherwise show the route. */
    data class Navigate(val destination: String, val start: Boolean) : Route
    data class Tap(val target: String) : Route
    data class Type(val text: String) : Route
    data class Search(val query: String) : Route
    data class Model(val task: String) : Route
}

object CommandRouter {
    private val stopWords = setOf("stop", "cancel", "abort", "never mind", "nevermind", "halt")

    // Matched against the original words, so names and typed text keep their case and punctuation.
    private fun re(pattern: String) = Regex("^(?:please )?$pattern$", RegexOption.IGNORE_CASE)
    private val openRe = re("(?:open|launch|start|run|go to)\\s+(.+?)(?:,?\\s+(?:and then|and|then)\\s+(.+))?")
    private val navigateRe = re("(?:navigate|drive|take me|route me|start navigation|start navigating)(?: me)?\\s+to\\s+(.+)")
    private val directionsRe = re("(?:(?:get|give me|show me|find)\\s+)?(?:directions|the way|a route)\\s+to\\s+(.+)")
    private val tapRe = re("(?:tap|click|press|hit|select|choose)\\s+(?:on\\s+)?(?:the\\s+)?(.+)")
    private val typeRe = re("(?:type|write|enter)\\s+(.+)")
    private val searchRe = re("search(?:\\s+for)?\\s+(.+)")
    private val scrollRe = Regex("^(?:please )?(?:scroll|swipe)(?:\\s+(up|down|left|right))?$")

    private val inMaps = Regex("\\s+(?:in|on|using|with)\\s+(?:google\\s+)?maps$", RegexOption.IGNORE_CASE)
    /** "… and find a coffee shop" is a second request, not part of the place name. */
    private val secondRequest = Regex(
        "\\b(?:then|and\\s+(?:then|find|search|open|tap|show|send|text|call|play|tell|start|look))\\b",
        RegexOption.IGNORE_CASE,
    )

    fun route(utterance: String): Route {
        val orig = utterance.trim()
        val raw = orig.trimEnd('.', '!', '?')
        val c = Text.normalize(raw)
        if (c.isEmpty()) return Route.Model(raw)
        if (c in stopWords || stopWords.any { c.startsWith("$it ") && c.split(' ').size <= 3 }) return Route.Stop
        when (c) {
            "back", "go back", "navigate back", "previous", "go back please" -> return Route.Back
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
        navigateRe.matchEntire(raw)?.let { return navigate(it.groupValues[1], start = true, raw) }
        directionsRe.matchEntire(raw)?.let { return navigate(it.groupValues[1], start = false, raw) }
        openRe.matchEntire(raw)?.let { m ->
            return Route.OpenApp(Text.normalize(m.groupValues[1]), m.groupValues[2].ifBlank { null })
        }
        searchRe.matchEntire(raw)?.let { return Route.Search(it.groupValues[1]) }
        typeRe.matchEntire(orig)?.let { return Route.Type(it.groupValues[1]) }
        tapRe.matchEntire(raw)?.let { return Route.Tap(Text.normalize(it.groupValues[1])) }
        return Route.Model(raw)
    }

    private fun navigate(place: String, start: Boolean, whole: String): Route =
        if (secondRequest.containsMatchIn(place)) Route.Model(whole)
        else Route.Navigate(place.replace(inMaps, "").trim(), start)
}

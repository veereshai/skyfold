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
    /** Search for places in Google Maps, wherever we are now. */
    data class MapsSearch(val query: String) : Route
    /** Something the phone can tell us directly, without looking at any screen. */
    data class Fact(val kind: FactKind) : Route
    /** The nth thing in the list on the screen, counting from 1. */
    data class PickItem(val number: Int) : Route
    /** "Show me the menu": open the thing on this screen that has this name. */
    data class Show(val target: String) : Route
    /** "Where is NFC?": find it and circle it. With [open], go into it instead. */
    data class Locate(val target: String, val open: Boolean) : Route
    data object Next : Route
    data object Previous : Route
    /** Write a post on X. It always asks before posting. */
    data class PostOnX(val text: String) : Route
    /** A general question the model can answer from what it knows, without the screen. */
    data class Ask(val question: String) : Route
    /** A question about what's on the screen now, like "which dish do you recommend?" */
    data class AskScreen(val question: String) : Route
    data class Model(val task: String) : Route
}

enum class FactKind { ANDROID_VERSION, BATTERY, STORAGE, TIME, DATE }

object CommandRouter {
    private val stopWords = setOf("stop", "cancel", "abort", "never mind", "nevermind", "halt", "bye", "goodbye", "that s all", "stop listening")

    // Matched against the original words, so names and typed text keep their case and punctuation.
    private fun re(pattern: String) = Regex("^(?:please )?$pattern$", RegexOption.IGNORE_CASE)
    private val openRe = re("(?:open|launch|start|run|go to)\\s+(.+?)(?:,?\\s+(?:and then|and|then)\\s+(.+))?")
    private val navigateRe = re("(?:navigate|drive|take me|route me|start navigation|start navigating)(?: me)?\\s+to\\s+(.+)")
    private val directionsRe = re("(?:(?:get|give me|show me|find)\\s+)?(?:directions|the way|a route)\\s+to\\s+(.+)")
    private val tapRe = re("(?:tap|click|press|hit|select|choose)\\s+(?:on\\s+)?(?:the\\s+)?(.+)")
    private val typeRe = re("(?:type|write|enter)\\s+(.+)")
    private val searchRe = re("search(?:\\s+for)?\\s+(.+)")
    private val mapsSearchRes = listOf(
        re("(?:search|check|look on|look in)\\s+(?:google\\s+)?maps\\s+for\\s+(.+)"),
        re("(?:search(?:\\s+for)?|find|look for|look up|show me)\\s+(.+?)\\s+(?:in|on|using|with)\\s+(?:google\\s+)?maps"),
    )
    /** "Show me restaurants nearby", "find the nearest gas station" and "coffee near me" are places to look up in Maps. */
    private val placeRes = listOf(
        re("(?:$LOOK_FOR\\s+)(.+\\s+(?:$CLOSE_BY))"),
        re("(?:$LOOK_FOR\\s+)((?:nearest|closest)\\s+(?!.*\\s(?:on|using|with)\\s).+)"),
        re("(?!(?:call|text|order|book|reserve|open|launch|send|message|buy|get|play|turn|share|post|tap|type|write|go|navigate|drive|take|what|which|who|how)\\b)((?:\\S+\\s+){1,3}(?:$CLOSE_BY))"),
    )
    /** Things that can be nearby without being a place on the map. */
    private val notPlaces = Regex("\\b(?:devices?|phones?|bluetooth|wi-?fi|networks?|people|friends?|contacts?|photos?|pictures?|share|sharing|speakers?|headphones|printers?|airdrop)\\b", RegexOption.IGNORE_CASE)
    /** "Search YouTube for cats": a name of one or two words, then what to look for there. */
    private val appSearchRe = re("search\\s+(?!for\\b)(\\S+(?:\\s\\S+)?)\\s+for\\s+(.+)")
    private val pickRe = Regex(
        "^(?:please )?(?:open|tap|click|select|choose|pick|show(?: me)?|go to|play)\\s+(?:on\\s+)?(?:the\\s+)?" +
            "(first|1st|second|2nd|third|3rd|fourth|4th|fifth|5th|top)(?:\\s+(?:one|result|item|option|entry|link|video|photo|place|restaurant|row))?$",
    )
    private val ordinals = mapOf(
        "first" to 1, "1st" to 1, "top" to 1, "second" to 2, "2nd" to 2, "third" to 3, "3rd" to 3,
        "fourth" to 4, "4th" to 4, "fifth" to 5, "5th" to 5,
    )
    private val locateRe = re("(?:where(?:'s| is| are)|where (?:can|do) (?:i|you) (?:find|see|change|turn on|turn off|set)|point (?:me )?to|circle|highlight)\\s+(?:the\\s+|my\\s+)?(.+?)(?:\\s+(?:in|on)\\s+(?:settings|the settings|this screen|the screen|screen))?")
    private val showSettingRe = re("(?:show me|open|go to|find|take me to|bring up)\\s+(?:the\\s+|my\\s+)?(.+?)\\s+settings?(?:\\s+page)?")
    private val showRe = re("(?:show me|show|let me see|bring up|pull up)\\s+(?:the\\s+|its\\s+|their\\s+)?(.+)")
    private val postRe = re("(?:post|tweet)\\s+(?:(?:on|to)\\s+(?:x|twitter)\\s+)?(?:saying|that says)?[\\s:,]*(.+)")
    private val onX = Regex("^(?:please )?(?:tweet\\b|post\\s+(?:on|to)\\s+(?:x|twitter)\\b)", RegexOption.IGNORE_CASE)

    private const val LOOK_FOR = "(?:search(?:\\s+for)?|find(?:\\s+me)?|look\\s+for|look\\s+up|show(?:\\s+me)?|where(?:'s|\\s+is|\\s+are|\\s+can\\s+i\\s+find)|(?:is|are)\\s+there)(?:\\s+(?:the|a|an|any|some))?"
    private const val CLOSE_BY = "near\\s+me|nearby|near\\s+here|close\\s+by|close\\s+to\\s+me|around\\s+here|around\\s+me"
    private const val ASK = "(?:what|which|whats|how|tell me|show me|find|check|say|get|look up)\\b.*"
    private val facts = listOf(
        FactKind.ANDROID_VERSION to Regex("^$ASK\\b(?:android|one ui) version\\b(?: is this| do i have| am i on| is on this phone| of this phone| on this phone)?$|^(?:what|which) version of (?:android|one ui)(?: is this| do i have| am i on)?$"),
        FactKind.BATTERY to Regex("^$ASK\\bbattery (?:percentage|percent|level|status|charge)$|^how much battery(?: is left| do i have(?: left)?)?$|^whats? (?:is )?(?:my|the) battery(?: at)?$"),
        FactKind.STORAGE to Regex("^how much (?:free |available )?(?:storage|space)(?: space)?(?: is| do i have)?(?: free| left| available)?$|^(?:tell me|show me|find|check) how much (?:free )?(?:storage|space)(?: space)? (?:is|i have) (?:free|left|available)$"),
        FactKind.TIME to Regex("^(?:what time is it|whats the time|what is the time|tell me the time)(?: now)?$"),
        FactKind.DATE to Regex("^(?:whats|what is|tell me) (?:the date|todays date|the date today)$|^what day is (?:it|today)$"),
    )

    private val askRe = Regex("^(?:what|whats|who|whos|whose|when|why|how|which|define|explain|translate|convert)\\b.*")
    /** Words that point at this screen, this phone, this person or today, which the model can't know by itself. */
    private val hereRe = Regex(
        "\\b(this|these|that|those|here|it|its|they|them|there|screen|page|menu|list|dish|recommend|cheapest|cheaper|most expensive|first|last|next|" +
            "my|me|i|we|our|you|phone|battery|storage|app|apps|settings?|alarms?|calendar|messages?|emails?|notifications?|photos?|" +
            "near|nearby|nearest|closest|open|now|today|tonight|tomorrow|yesterday|current|currently|latest|weather|news|score|traffic|price|cost)\\b",
    )

    private val screenAskRe = Regex("^(?:what|whats|who|whos|which|how|is|are|does|recommend|suggest)\\b.*")
    private val onScreenRe = Regex("\\b(this|these|those|here|menu|dish|dishes|recommend|suggest|cheapest|cheaper|most expensive|on the (?:screen|page|list))\\b")
    private val elsewhereRe = Regex("\\b(my|phone|battery|storage|settings?|alarms?|calendar|messages?|emails?|notifications?|weather|apps?|today|tomorrow|now)\\b")

    private val partRe = Regex("^(?:menu|photos?|pictures?|images?|reviews?|comments?|details|overview|about|hours|opening hours|address|phone number|website|prices?|description)$")

    /** Whether "show me the …" means a part of what's open now, like a place's photos, and not some other app. */
    fun isPart(target: String): Boolean = partRe.matches(Text.normalize(target))

    private val scrollRe = Regex("^(?:please )?(?:scroll|swipe)(?:\\s+(up|down|left|right))?$")

    private val inMaps = Regex("\\s+(?:in|on|using|with)\\s+(?:google\\s+)?maps$", RegexOption.IGNORE_CASE)
    /** "… and find a coffee shop" is a second request, not part of the place name. */
    private val secondRequest = Regex(
        "\\b(?:then|and\\s+(?:then|find|search|open|tap|show|send|text|call|play|tell|start|look))\\b",
        RegexOption.IGNORE_CASE,
    )

    /** Longer than people make their commands, so more likely a conversation or the TV. Dictated text can be long. */
    fun isOverheard(said: String): Boolean =
        said.trim().split(Regex("\\s+")).size > 25 && route(said).let { it is Route.Model || it is Route.Ask || it is Route.AskScreen }

    /** What to do in [app] once it's open. Searching in Maps needs no model. */
    fun routeIn(app: String, rest: String): Route {
        val next = route(rest)
        return if (next is Route.Search && Text.normalize(app).let { it == "maps" || it == "google maps" }) Route.MapsSearch(next.query) else next
    }

    /** "Can you …" and "hey, could you please …" add nothing. */
    private val politeStart = Regex(
        "^(?:(?:hey|hi|ok|okay|um|uh|please)\\b[, ]+)*(?:(?:(?:can |could |would |will )?you(?: please)?|i(?:'d| would) like you to|i (?:want|need) you to)\\s+)?(?:please\\s+)?",
        RegexOption.IGNORE_CASE,
    )
    private val politeEnd = Regex("[, ]+(?:for me|please|for me,? please)\\s*[.!?]*$", RegexOption.IGNORE_CASE)

    private val fillers = setOf(
        "ok", "okay", "hey", "hi", "hello", "um", "uh", "hmm", "mm", "oh", "ah", "yeah", "yes", "no", "thanks", "thank you", "please", "so", "right", "well", "you", "the", "can you", "could you",
    )
    /** A word or two that people say without wanting anything. */
    fun isFiller(said: String): Boolean = Text.normalize(said) in fillers

    private val needMore = setOf(
        "open", "launch", "show", "show me", "find", "find me", "search", "search google maps", "look for", "look up", "navigate", "take me", "go",
        "call", "text", "message", "send a message", "email", "post", "tweet", "comment", "reply", "write", "type", "enter", "tap", "tap on", "click", "click on",
        "press", "select", "choose", "circle", "tell me", "set", "turn", "remind me", "order", "buy", "book", "add", "create", "make",
        "where is", "where s", "where are", "what is", "what s", "who is", "how", "what", "which", "where", "when", "why",
    )
    private val hangingRe = Regex(".*\\b(?:the|an|my|and|then|or|saying)$")
    private val hangingCommandRe = Regex("^(?!what|who|where|when|why|which|how|is |are |do |does )(?:.*\\b(?:to|a)|search\\b.*\\bfor)$")

    /** Whether [said] stops in the middle, like "can you post" or "navigate to the". */
    fun isUnfinished(said: String): Boolean {
        val c = Text.normalize(said.trim().replace(politeStart, ""))
        return c in needMore || hangingRe.matches(c) || hangingCommandRe.matches(c)
    }

    /** [said] as the rest of the sentence that started with [begun], unless it's a command of its own. */
    fun continued(begun: String, said: String): String {
        val own = route(said)
        return if (own is Route.Model || own is Route.Ask || own is Route.AskScreen) "${begun.trimEnd('.', '!', '?', ' ')} $said" else said
    }

    fun route(utterance: String): Route {
        val whole = utterance.trim()
        val said = whole.replace(politeStart, "")
        val first = routePlain(said)
        if (first is Route.Type || first is Route.PostOnX) return first // these are someone's own words
        val short = said.replace(politeEnd, "")
        val route = if (short != said && ' ' in short) routePlain(short) else first
        return if (route is Route.Model) Route.Model(whole.trimEnd('.', '!', '?')) else route
    }

    private fun routePlain(orig: String): Route {
        val raw = orig.trimEnd('.', '!', '?')
        val c = Text.normalize(raw)
        if (c.isEmpty()) return Route.Model(raw)
        if (c in stopWords || stopWords.any { c.startsWith("$it ") && c.split(' ').size <= 3 }) return Route.Stop
        when (c) {
            "back", "go back", "navigate back", "previous", "go back please" -> return Route.Back
            "next", "next one", "next photo", "next picture", "next page", "next slide", "show me the next one" -> return Route.Next
            "previous one", "previous photo", "previous picture", "previous page", "last photo" -> return Route.Previous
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
        val plain = c.replace(" s ", "s ") // "what's" is normalised to "what s"
        facts.firstOrNull { it.second.matches(plain) }?.let { return Route.Fact(it.first) }
        pickRe.matchEntire(c)?.let { return Route.PickItem(ordinals.getValue(it.groupValues[1])) }
        for (r in mapsSearchRes) r.matchEntire(raw)?.let { return Route.MapsSearch(it.groupValues[1].trim()) }
        placeRes.firstNotNullOfOrNull { it.matchEntire(raw) }?.groupValues?.get(1)
            ?.takeIf { !secondRequest.containsMatchIn(it) && !notPlaces.containsMatchIn(it) }?.let { return Route.MapsSearch(it.trim()) }
        appSearchRe.matchEntire(raw)?.let { return Route.OpenApp(Text.normalize(it.groupValues[1]), "search for ${it.groupValues[2]}") }
        if (onX.containsMatchIn(orig)) postRe.matchEntire(orig)?.let { return Route.PostOnX(it.groupValues[1].trim()) }
        locateRe.matchEntire(raw)?.let { return Route.Locate(it.groupValues[1].trim(), open = false) }
        showSettingRe.matchEntire(raw)?.let { return Route.Locate(it.groupValues[1].trim(), open = true) }
        openRe.matchEntire(raw)?.let { m ->
            // People say "open the clock up".
            val app = Text.normalize(m.groupValues[1]).removeSuffix(" up")
            return Route.OpenApp(app, m.groupValues[2].ifBlank { null })
        }
        showRe.matchEntire(raw)?.takeIf { it.groupValues[1].split(' ').size <= 4 && !secondRequest.containsMatchIn(it.groupValues[1]) }
            ?.let { return Route.Show(it.groupValues[1].trim()) }
        searchRe.matchEntire(raw)?.let { return Route.Search(it.groupValues[1]) }
        typeRe.matchEntire(orig)?.let { return Route.Type(it.groupValues[1]) }
        tapRe.matchEntire(raw)?.let { return Route.Tap(Text.normalize(it.groupValues[1])) }
        if (screenAskRe.matches(plain) && onScreenRe.containsMatchIn(plain) && !elsewhereRe.containsMatchIn(plain)) return Route.AskScreen(orig)
        if (askRe.matches(plain) && !hereRe.containsMatchIn(plain)) return Route.Ask(orig)
        return Route.Model(raw)
    }

    private fun navigate(place: String, start: Boolean, whole: String): Route =
        if (secondRequest.containsMatchIn(place)) Route.Model(whole)
        else Route.Navigate(place.replace(inMaps, "").trim(), start)
}

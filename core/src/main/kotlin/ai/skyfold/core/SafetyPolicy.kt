package ai.skyfold.core

sealed interface Verdict {
    data object Allow : Verdict
    /** Ask the person out loud and only go on after a spoken "yes". */
    data class Confirm(val question: String) : Verdict
    data class Block(val reason: String) : Verdict
}

/**
 * Hard rules the model can't talk its way past:
 * - never tap anything that pays, buys or subscribes;
 * - never act on a screen asking for card details or a payment PIN;
 * - ask before tapping anything that sends, posts, deletes or calls;
 * - ask before tapping anything that starts an order or a booking;
 * - ask before tapping anything that installs, updates, resets or restarts;
 * - ask before pressing Enter anywhere but a search or address box, since Enter can send.
 */
object SafetyPolicy {
    private val payLabels = listOf(
        "pay", "pay now", "place order", "buy", "buy now", "checkout", "check out", "purchase",
        "subscribe", "confirm payment", "confirm and pay", "complete purchase", "order now",
        "add payment", "book now", "reserve and pay", "tip", "donate", "upgrade", "start trial",
        "send money", "transfer", "top up",
    )
    private val paymentScreenHints = listOf(
        "card number", "cvv", "cvc", "expiry date", "expiration date", "billing address",
        "upi pin", "enter pin", "payment method", "google pay", "samsung pay", "paypal",
    )
    private val sendLabels = listOf(
        "send", "post", "publish", "reply", "share", "delete", "remove", "call", "submit",
        "confirm", "accept", "tweet", "upload",
    )

    private val orderLabels = listOf(
        "order", "order online", "order delivery", "order pickup", "start order", "add to cart", "add to bag", "add to basket",
        "reserve", "reserve a table", "find a table", "book", "book online", "book a table", "delivery", "takeout", "takeaway",
        "doordash", "uber eats", "grubhub", "instacart", "opentable", "resy", "rent", "bid", "claim offer", "redeem",
    )
    private val systemLabels = listOf(
        "update", "updates", "install", "uninstall", "restart", "reboot", "power off", "reset", "erase", "format",
        "clear data", "clear cache", "clear all", "clean", "clean now", "optimize", "optimise", "force stop",
        "sign out", "log out",
    )
    /** Rows in Settings that only open a page. The buttons that act are on that page. */
    private val harmlessLabels = setOf("software update", "software updates")

    private val searchFieldHints = listOf("search", "url", "address bar", "find", "where to", "destination", "what do you want to buy", "looking for")
    /** What search boxes say. "What do you want to buy?" is Marketplace's, and buys nothing. */
    private val searchPrompt = Regex("^(?:search\\b.*|what do you want to buy|what are you looking for|.*\\bwhat you re looking for)$")

    /**
     * [targetLabel] is the text of the node under the tap, if known. On the launcher the names of
     * payment apps are just icons, so [onHomeScreen] skips the payment-screen check, not the label check.
     * A tap on a [textField] only starts typing, whatever its hint says.
     */
    fun checkTap(targetLabel: String?, screenText: String, onHomeScreen: Boolean = false, textField: Boolean = false): Verdict {
        val label = targetLabel?.let(Text::normalize).orEmpty().takeUnless { textField || searchPrompt.matches(it) }.orEmpty()
        val screen = Text.normalize(screenText)
        if (label.isNotEmpty() && payLabels.any { matchesWord(label, it) }) {
            return Verdict.Block("I won't tap \"$targetLabel\": I don't make payments or purchases.")
        }
        if (!onHomeScreen && paymentScreenHints.any { screen.contains(it) }) {
            return Verdict.Block("This looks like a payment screen, so I've stopped. You can finish it yourself.")
        }
        if (label.isNotEmpty() && label !in harmlessLabels && (sendLabels + orderLabels + systemLabels).any { matchesWord(label, it) }) {
            return Verdict.Confirm("About to tap \"$targetLabel\". Say yes to go ahead.")
        }
        return Verdict.Allow
    }

    private val changeWords = Regex(
        "\\b(turn|switch|enable|disable|activate|deactivate|toggle|set|change|make|mute|unmute|allow|block|tick|untick|check the|uncheck|select|choose|pick|increase|decrease)\\b",
    )

    /** Whether the person asked for something to be changed. If not, switches are only there to be read. */
    fun mayFlipSwitches(command: String): Boolean =
        changeWords.containsMatchIn(Text.normalize(command).replace(Regex("\\b(is|are|was) set\\b|\\bset to\\b|\\bturned\\b"), " "))

    private val switchApps = Regex("settings|systemui|\\.lool$|accessibility|telephonyui")
    private val switchWords = Regex("\\b(toggle|switch(?! to)|turn(ing)? (it )?(on|off)|enable|disable)\\b")

    /**
     * Whether something the phone can't describe to us is likely to be a switch: always in Settings and the quick
     * panel, and anywhere else if the model calls it one. [saying] is the model's reason for the tap.
     */
    fun couldBeSwitch(app: String?, saying: String): Boolean = isSettings(app) || switchWords.containsMatchIn(Text.normalize(saying))

    /** Settings and the quick panel, where a drag can move a slider. */
    fun isSettings(app: String?): Boolean = app != null && switchApps.containsMatchIn(app)

    private val panelWords = Regex("\\b(notifications?|quick (?:settings|panel)|panel|shade|status bar)\\b")

    /** Whether a drag would pull down the notifications, private ones included, when nobody asked to see them. */
    fun opensPanel(command: String, fromY: Float, toY: Float, height: Int): Boolean =
        fromY < height * 0.04f && toY > fromY && !panelWords.containsMatchIn(Text.normalize(command))

    private val webWords = Regex("\\b(website|web|browser|chrome|firefox|internet|online|google|search|link|page|url|www|com)\\b")

    /** Whether going on to a website is part of what was asked. */
    fun mayOpenWebsites(command: String): Boolean = webWords.containsMatchIn(Text.normalize(command))

    private val webLabels = Regex("\\b(visit (?:the )?(?:web ?)?(?:site|page)|web ?site|open in (?:the )?browser)\\b")

    /**
     * Asks before a button that leads to a website, unless the person asked for one. [buttonText] is everything
     * written on it: an advert's "Visit site" is only small print.
     */
    fun checkWebsite(command: String, buttonText: String): Verdict =
        if (!mayOpenWebsites(command) && webLabels.containsMatchIn(Text.normalize(buttonText))) {
            Verdict.Confirm("That opens a website. Say yes to go ahead.")
        } else Verdict.Allow

    /** Typing is allowed except into fields that look like card or password fields. */
    fun checkType(fieldLabel: String?, screenText: String): Verdict {
        val f = fieldLabel?.let(Text::normalize).orEmpty()
        if (listOf("card", "cvv", "cvc", "password", "pin", "otp").any { matchesWord(f, it) }) {
            return Verdict.Block("I don't type into card, password or PIN fields.")
        }
        if (paymentScreenHints.any { Text.normalize(screenText).contains(it) }) {
            return Verdict.Block("This looks like a payment screen, so I've stopped.")
        }
        return Verdict.Allow
    }

    /** Enter submits a search, but in a chat it can send the message. */
    fun checkEnter(fieldLabel: String?, screenText: String): Verdict {
        if (paymentScreenHints.any { Text.normalize(screenText).contains(it) }) {
            return Verdict.Block("This looks like a payment screen, so I've stopped.")
        }
        val f = fieldLabel?.let(Text::normalize).orEmpty()
        if (searchFieldHints.any { matchesWord(f, it) }) return Verdict.Allow
        return Verdict.Confirm("About to press Enter, which may send this. Say yes to go ahead.")
    }

    /** Whether [command] asks for a search and [fieldLabel] is where one is typed, so that Enter would start it. */
    fun isSearch(command: String, fieldLabel: String?): Boolean =
        Regex("\\b(search|find|look for|look up)\\b").containsMatchIn(Text.normalize(command)) &&
            fieldLabel?.let(Text::normalize)?.let { f -> searchFieldHints.any { matchesWord(f, it) } } == true

    private val yes = Regex("\\b(yes|yeah|yep|go ahead|do it|confirm|sure)\\b")
    private val no = Regex("\\b(no|nope|not|don t|dont|stop|cancel|wait|never)\\b")

    /** A spoken yes, with no hint of a no: "don't do it" and "not sure" both mean stop. */
    fun isYes(answer: String?): Boolean {
        val a = answer?.let(Text::normalize).orEmpty()
        return yes.containsMatchIn(a) && !no.containsMatchIn(a)
    }

    private fun matchesWord(label: String, word: String): Boolean =
        label == word || Regex("(^|\\s)" + Regex.escape(word) + "($|\\s)").containsMatchIn(label)
}

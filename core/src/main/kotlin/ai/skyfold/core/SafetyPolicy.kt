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
 * - ask before tapping anything that sends, posts, deletes or calls.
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

    /** [targetLabel] is the text of the node under the tap, if known. */
    fun checkTap(targetLabel: String?, screenText: String): Verdict {
        val label = targetLabel?.let(Text::normalize).orEmpty()
        val screen = Text.normalize(screenText)
        if (label.isNotEmpty() && payLabels.any { matchesWord(label, it) }) {
            return Verdict.Block("I won't tap \"$targetLabel\": I don't make payments or purchases.")
        }
        if (paymentScreenHints.any { screen.contains(it) }) {
            return Verdict.Block("This looks like a payment screen, so I've stopped. You can finish it yourself.")
        }
        if (label.isNotEmpty() && sendLabels.any { matchesWord(label, it) }) {
            return Verdict.Confirm("About to tap \"$targetLabel\". Say yes to go ahead.")
        }
        return Verdict.Allow
    }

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

    private fun matchesWord(label: String, word: String): Boolean =
        label == word || Regex("(^|\\s)" + Regex.escape(word) + "($|\\s)").containsMatchIn(label)
}

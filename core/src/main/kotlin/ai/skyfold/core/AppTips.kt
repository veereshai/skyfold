package ai.skyfold.core

/**
 * Where things are in apps the model tends to get lost in. A tip is only sent when the task mentions its topic,
 * so it costs nothing otherwise. Add a tip when a real run fails because something isn't where the model expects.
 */
object AppTips {
    private class Tip(val app: String, val topic: Regex, val text: String)

    private val tips = listOf(
        Tip("com.android.settings", Regex("\\b(storage|space|memory|ram)\\b"), "In Samsung's Settings, storage and memory are under Device care."),
        Tip(
            "com.android.settings", Regex("\\b(android|one ui|software) version\\b|\\bversion of android\\b"),
            "In Samsung's Settings, the Android version is under About phone, then Software information.",
        ),
    )

    fun forTask(app: String?, task: String): List<String> {
        val t = Text.normalize(task)
        return tips.filter { it.app == app && it.topic.containsMatchIn(t) }.map { it.text }
    }
}

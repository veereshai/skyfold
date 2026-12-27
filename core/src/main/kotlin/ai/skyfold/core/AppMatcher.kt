package ai.skyfold.core

data class InstalledApp(val label: String, val packageName: String)

/** Maps a spoken app name ("whatsapp", "google maps", "the camera") to an installed app. */
object AppMatcher {
    private val filler = setOf("the", "app", "application", "my")

    /** An app whose name is exactly what was said, give or take case and spacing. */
    fun exact(spoken: String, apps: List<InstalledApp>): InstalledApp? =
        apps.firstOrNull { Text.matchScore(Text.normalize(spoken), Text.normalize(it.label)) >= 0.97 }

    fun best(spoken: String, apps: List<InstalledApp>): InstalledApp? {
        val q = Text.tokens(spoken).filterNot { it in filler }.joinToString(" ")
        if (q.isEmpty()) return null
        val scored = apps.map { it to Text.matchScore(q, Text.normalize(it.label)) }
        val best = scored.maxByOrNull { it.second } ?: return null
        return if (best.second >= 0.7) best.first else null
    }
}

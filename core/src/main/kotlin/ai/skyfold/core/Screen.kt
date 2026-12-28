package ai.skyfold.core

/** Screen rectangle in pixels. */
data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val area: Int get() = maxOf(0, right - left) * maxOf(0, bottom - top)
    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom
}

/** A flattened accessibility node: what the fast path reads instead of a screenshot. */
data class ScreenNode(
    val text: String?,
    val description: String?,
    val viewId: String?,
    val className: String?,
    val bounds: Bounds,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
) {
    /** Text a person would read for this node. */
    val label: String get() = listOfNotNull(text, description).joinToString(" ").trim()
}

/** All on-screen text joined, used by the safety check. */
fun List<ScreenNode>.allText(): String = joinToString("\n") { it.label }.trim()

/** The smallest labelled node under a pixel: what a person would say is there. */
fun List<ScreenNode>.at(x: Float, y: Float): ScreenNode? =
    filter { it.bounds.contains(x, y) && it.label.isNotBlank() }.minByOrNull { it.bounds.area }

/**
 * What a tap here would press, for the safety check. A button is often an unlabelled box around its text, so a tap
 * on its edge isn't on any words. Then this is the first label inside the box.
 */
fun List<ScreenNode>.tapLabel(x: Float, y: Float): String? {
    val under = at(x, y)
    val button = filter { it.clickable && it.bounds.contains(x, y) }.minByOrNull { it.bounds.area } ?: return under?.label
    if (under != null && under.bounds.area <= button.bounds.area) return under.label
    val inside = filter {
        it.label.isNotBlank() && it.bounds.area < button.bounds.area &&
            button.bounds.contains(it.bounds.centerX.toFloat(), it.bounds.centerY.toFloat())
    }
    return (inside.minByOrNull { it.bounds.top } ?: under)?.label
}

/** Whether the same thing is still under a pixel. Digits may differ, because clocks and counters tick. */
fun sameTarget(before: List<ScreenNode>, now: List<ScreenNode>, x: Float, y: Float): Boolean {
    fun what(nodes: List<ScreenNode>) = nodes.at(x, y)?.label?.replace(Regex("\\d+"), "#")
    return what(before) == what(now)
}

/** Decides when the screen has finished reacting to the last thing we did. Times are in milliseconds. */
object Settling {
    /** Apps take a moment to react, so a quiet screen right after a tap usually means "not yet". */
    const val REACT_MS = 1000L
    private const val AT_LEAST_MS = 400L
    private const val QUIET_MS = 250L
    /** A new page is announced before its opening animation has finished. */
    private const val NEW_PAGE_MS = 500L

    fun isDone(now: Long, actedAt: Long, lastEventAt: Long, lastPageAt: Long): Boolean {
        val sinceAct = now - actedAt
        if (sinceAct < AT_LEAST_MS || (lastEventAt <= actedAt && sinceAct < REACT_MS)) return false
        return now - lastEventAt >= QUIET_MS && now - lastPageAt >= NEW_PAGE_MS
    }
}

/** Finds the on-screen node a spoken target ("search", "the second result") most likely means. */
object NodeMatcher {
    fun find(target: String, nodes: List<ScreenNode>): ScreenNode? {
        val q = Text.normalize(target)
        if (q.isEmpty()) return null
        val candidates = nodes.filter { it.label.isNotBlank() && it.bounds.area > 0 }
        val scored = candidates.mapNotNull { node ->
            val s = Text.matchScore(q, Text.normalize(node.label))
            if (s <= 0.0) null else node to s + if (node.clickable) 0.05 else 0.0
        }
        val best = scored.maxByOrNull { it.second } ?: return null
        return if (best.second >= 0.6) best.first else null
    }

    /** The search box, or the button that opens one. Never some other text field, like a chat box. */
    fun searchBox(nodes: List<ScreenNode>): ScreenNode? =
        nodes.filter { n ->
            n.editable && n.bounds.area > 0 &&
                Text.tokens("${n.label} ${n.viewId.orEmpty()}").any { it.startsWith("search") }
        }.minByOrNull { it.bounds.top } ?: find("search", nodes)
}

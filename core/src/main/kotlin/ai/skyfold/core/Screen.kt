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
    /** A switch, checkbox or radio button: tapping it changes something right away. */
    val checkable: Boolean = false,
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

/** Whether a tap here would flip a switch or tick a box. */
fun List<ScreenNode>.isSwitch(x: Float, y: Float): Boolean =
    filter { (it.clickable || it.checkable) && it.bounds.contains(x, y) }.minByOrNull { it.bounds.area }?.checkable == true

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
    fun find(target: String, nodes: List<ScreenNode>, atLeast: Double = 0.6): ScreenNode? {
        val q = Text.normalize(target)
        if (q.isEmpty()) return null
        val candidates = nodes.filter { it.label.isNotBlank() && it.bounds.area > 0 }
        val scored = candidates.mapNotNull { node ->
            val s = Text.matchScore(q, Text.normalize(node.label))
            // A settings row and the switch on it often share a name. The row is the safe one to mean.
            if (s <= 0.0) null else node to s + if (node.checkable) -0.03 else if (node.clickable) 0.05 else 0.0
        }
        val best = scored.maxByOrNull { it.second } ?: return null
        return if (best.second >= atLeast) best.first else null
    }

    /** Only a clear match. "photos" also finds "Photo 1 of 20". */
    fun findClearly(target: String, nodes: List<ScreenNode>): ScreenNode? =
        find(target, nodes, atLeast = 0.85)
            ?: target.takeIf { it.length > 3 && it.endsWith("s") }?.let { find(it.dropLast(1), nodes, atLeast = 0.85) }

    /**
     * The nth entry of the main list on the screen, counting from 1. An entry is a wide clickable box with words in
     * it, so chips, buttons and photos inside an entry don't count.
     */
    fun item(number: Int, nodes: List<ScreenNode>, width: Int, height: Int): ScreenNode? {
        val page = Bounds(0, 0, width, height)
        val list = nodes.filter { it.scrollable && it.bounds.area > page.area / 8 && it.bounds.bottom - it.bounds.top > height / 4 }
            .maxByOrNull { it.bounds.area }?.bounds ?: page
        // Without a list to go by, an entry only has to fill most of one half of a wide screen.
        val wide = (list.right - list.left) * if (list == page && width > height) 0.3 else 0.6
        fun ScreenNode.middle() = bounds.centerX.toFloat() to bounds.centerY.toFloat()
        val entries = nodes.filter { n ->
            val w = n.bounds.right - n.bounds.left
            val h = n.bounds.bottom - n.bounds.top
            n.clickable && !n.editable && w >= wide && h >= height * 0.03 && h <= height * 0.6 &&
                n.middle().let { (x, y) -> list.contains(x, y) } &&
                nodes.filter { it.middle().let { (x, y) -> n.bounds.contains(x, y) } }.let { inside ->
                    inside.any { it.label.isNotBlank() } && inside.none(::isSearch)
                }
        }
        val outer = entries.filter { e ->
            entries.none { o -> o !== e && o.bounds.area > e.bounds.area && e.middle().let { (x, y) -> o.bounds.contains(x, y) } }
        }
        return outer.distinctBy { it.bounds }.sortedBy { it.bounds.top }.getOrNull(number - 1)
    }

    private fun isSearch(n: ScreenNode) =
        n.editable || Text.tokens("${n.label.take(40)} ${n.viewId.orEmpty().substringAfter('/')}").any { it.startsWith("search") }

    /** The whole line something is on, from its name to its switch, for circling it. */
    fun line(node: ScreenNode, nodes: List<ScreenNode>): Bounds {
        val list = nodes.filter { it.scrollable && it.bounds.contains(node.bounds.centerX.toFloat(), node.bounds.centerY.toFloat()) }
            .minByOrNull { it.bounds.area }?.bounds
        val same = nodes.filter {
            it.label.isNotBlank() && it.bounds.centerY in node.bounds.top..node.bounds.bottom &&
                it.bounds.bottom - it.bounds.top <= 3 * (node.bounds.bottom - node.bounds.top) &&
                (list == null || list.contains(it.bounds.centerX.toFloat(), it.bounds.centerY.toFloat()))
        }
        // Without a list, things on the same line may have nothing to do with each other.
        val parts = if (list == null) listOf(node) else same + node
        return Bounds(parts.minOf { it.bounds.left }, parts.minOf { it.bounds.top }, parts.maxOf { it.bounds.right }, parts.maxOf { it.bounds.bottom })
    }

    /** The words that open an entry: its first text that isn't on some smaller button or photo inside it. */
    fun title(entry: ScreenNode, nodes: List<ScreenNode>): ScreenNode {
        fun ScreenNode.inside(b: Bounds) = b.contains(bounds.centerX.toFloat(), bounds.centerY.toFloat())
        val inner = nodes.filter { it.clickable && it.bounds.area < entry.bounds.area && it.inside(entry.bounds) }
        return nodes.filter { n -> n.label.isNotBlank() && !n.clickable && n.inside(entry.bounds) && inner.none { n.inside(it.bounds) } }
            .minByOrNull { it.bounds.top } ?: entry
    }

    /** The whole row or button a label belongs to: the smallest clickable box around it, if there is one. */
    fun row(node: ScreenNode, nodes: List<ScreenNode>): Bounds =
        nodes.filter { it.clickable && it.bounds.contains(node.bounds.centerX.toFloat(), node.bounds.centerY.toFloat()) && it.bounds.area >= node.bounds.area }
            .minByOrNull { it.bounds.area }?.bounds ?: node.bounds

    /** The search box, or the button that opens one. Never some other text field, like a chat box. */
    fun searchBox(nodes: List<ScreenNode>): ScreenNode? =
        nodes.filter { n ->
            n.editable && n.bounds.area > 0 &&
                Text.tokens("${n.label} ${n.viewId.orEmpty()}").any { it.startsWith("search") }
        }.minByOrNull { it.bounds.top } ?: find("search", nodes)
}

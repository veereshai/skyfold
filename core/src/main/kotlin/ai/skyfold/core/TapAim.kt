package ai.skyfold.core

import kotlin.math.max

/**
 * Makes the tap match the words. The model says what it's about to tap ("Open About phone"), but on a dense list its
 * coordinate can land on another row. On the Fold, every such miss had the right words and the wrong coordinate.
 * So if it names exactly one button on the screen, and the tap would land just beside it or on some other labelled
 * button, this returns a tap on the one it named.
 */
object TapAim {
    private const val NEAR = 0.08 // of the screen height, about one row in a list
    private const val MAX_BUTTON = 0.25 // of the screen area; anything bigger is a page, not a button

    /** Returns the node to tap instead, or null to leave the tap at [x], [y]. */
    fun correct(summary: String, x: Float, y: Float, nodes: List<ScreenNode>, width: Int, height: Int): ScreenNode? {
        val said = " ${Text.normalize(summary)} "
        val buttons = nodes.filter { it.clickable && it.bounds.area in 1..(MAX_BUTTON * width * height).toInt() }
        val named = nodes.mapNotNull { node ->
            val name = Text.normalize(node.label)
            if (name.length < 3 || " $name " !in said || node.editable) return@mapNotNull null
            // A single common word ("Search", "Alarm") only counts where the sentence is clearly about that button.
            if (' ' !in name && !Regex("^ $name is |\\. $name is |\\b(tap|click|press|select|choose|open)( on)?( the)? $name\\b").containsMatchIn(said)) {
                return@mapNotNull null
            }
            // A list row is usually a clickable box around plain text.
            val button = buttons.filter { it.bounds.contains(node.bounds.centerX.toFloat(), node.bounds.centerY.toFloat()) }
                .minByOrNull { it.bounds.area } ?: return@mapNotNull null
            Triple(name, node, button.bounds)
        }
        // What it's about to hit may be what it means, in other words: "the 6:30 alarm" for a row called "6:30 AM".
        val hit = buttons.filter { it.bounds.contains(x, y) }.minByOrNull { it.bounds.area }
        val hitLabels = if (hit == null) emptyList() else nodes.filter { n ->
            n.label.isNotBlank() && hit.bounds.contains(n.bounds.centerX.toFloat(), n.bounds.centerY.toFloat())
        }
        val saidWords = said.trim().split(' ').toSet()
        if (hitLabels.any { n -> Text.tokens(n.label).take(6).toSet().let { t -> t.isNotEmpty() && t.count { it in saidWords } * 2 >= t.size } }) return null
        // "About phone" also mentions "phone". Only the longer name counts.
        val names = named.map { it.first }.distinct().let { all -> all.filter { n -> all.none { it != n && " $n " in " $it " } } }
        if (names.size != 1) return null
        val (_, node, button) = named.filter { it.first == names[0] }.minBy { distance(it.third, x, y) }
        val off = distance(button, x, y)
        if (off == 0f) return null
        return node.takeIf { hitLabels.isNotEmpty() || off <= NEAR * height }
    }

    /** How far a point is outside a box, along the worse axis. 0 inside it. */
    private fun distance(b: Bounds, x: Float, y: Float): Float =
        max(max(b.left - x, x - b.right), max(b.top - y, y - b.bottom)).coerceAtLeast(0f)
}

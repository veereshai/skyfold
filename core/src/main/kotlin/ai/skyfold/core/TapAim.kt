package ai.skyfold.core

import kotlin.math.max

/**
 * Corrects near misses. The model says what it's about to tap ("Tap 'About phone'"), but on a dense list its
 * coordinate can land one row off. If it names exactly one thing on the screen, and that thing is right next to
 * where the tap would land, this returns a tap on the thing it named.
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
            if (name.length < 3 || " $name " !in said) return@mapNotNull null
            // A list row is usually a clickable box around plain text.
            val button = buttons.filter { it.bounds.contains(node.bounds.centerX.toFloat(), node.bounds.centerY.toFloat()) }
                .minByOrNull { it.bounds.area } ?: return@mapNotNull null
            Triple(name, node, button.bounds)
        }
        // "About phone" also mentions "phone". Only the longer name counts.
        val names = named.map { it.first }.distinct().let { all -> all.filter { n -> all.none { it != n && " $n " in " $it " } } }
        if (names.size != 1) return null
        val (_, node, button) = named.filter { it.first == names[0] }.minBy { distance(it.third, x, y) }
        return node.takeIf { distance(button, x, y).let { d -> d > 0 && d <= NEAR * height } }
    }

    /** How far a point is outside a box, along the worse axis. 0 inside it. */
    private fun distance(b: Bounds, x: Float, y: Float): Float =
        max(max(b.left - x, x - b.right), max(b.top - y, y - b.bottom)).coerceAtLeast(0f)
}

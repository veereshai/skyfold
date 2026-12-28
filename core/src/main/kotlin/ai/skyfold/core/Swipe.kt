package ai.skyfold.core

import kotlin.math.max
import kotlin.math.min

data class Swipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    companion object {
        /**
         * The finger movement that scrolls [direction]. Same length as Microsoft's harness (content moves opposite to
         * the finger), but kept inside the list being scrolled. [visible] is the screen without the keyboard: with it
         * open, a swipe from the middle of the screen can start on the search box and scroll nothing.
         */
        fun forScroll(direction: ScrollDirection, visible: Bounds, lists: List<Bounds>, leftmost: Boolean = false): Swipe {
            val area = lists.map { it.within(visible) }.filter { it.area >= visible.area / 8 }.let { big ->
                if (leftmost) big.minByOrNull { it.left } // the main list, where a wide screen shows two side by side
                else big.filter { it.contains(visible.centerX.toFloat(), visible.centerY.toFloat()) }.minByOrNull { it.area }
                    ?: big.maxByOrNull { it.area }
            } ?: visible
            val width = visible.right - visible.left
            val tall = min(width * 0.4f, (area.bottom - area.top) * 0.7f) / 2
            val wide = min(width * 0.2f, (area.right - area.left) * 0.7f) / 2
            val (dx, dy) = when (direction) {
                ScrollDirection.DOWN -> 0f to -tall
                ScrollDirection.UP -> 0f to tall
                ScrollDirection.LEFT -> -wide to 0f
                ScrollDirection.RIGHT -> wide to 0f
            }
            val cx = area.centerX.toFloat()
            val cy = area.centerY.toFloat()
            return Swipe(cx - dx, cy - dy, cx + dx, cy + dy)
        }

        private fun Bounds.within(o: Bounds) =
            Bounds(max(left, o.left), max(top, o.top), min(right, o.right), min(bottom, o.bottom))
    }
}

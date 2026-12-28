package ai.skyfold.core

/** Notices when the model isn't getting anywhere. Compares what's readable on the screen, not pixels. */
object Progress {
    /** Labels and places of everything readable, without the status bar, where the clock keeps changing. */
    private fun readable(nodes: List<ScreenNode>): List<Pair<String, Bounds>> =
        nodes.filter { it.label.isNotBlank() && it.viewId?.startsWith("com.android.systemui") != true }.map { it.label to it.bounds }

    /** False if there's too little to read to tell, as in a game or a map. */
    fun sameScreen(before: List<ScreenNode>, now: List<ScreenNode>): Boolean =
        readable(before).let { it.size >= 5 && it == readable(now) }

    /**
     * Whether a scroll left the list where it was, because it's at its end. Only looks inside the list, since a
     * stray menu can pop up over it.
     */
    fun listStayed(before: List<ScreenNode>, now: List<ScreenNode>): Boolean {
        val list = before.filter { it.scrollable }.maxByOrNull { it.bounds.area }?.bounds ?: return false
        fun inside(nodes: List<ScreenNode>) = readable(nodes).filter { (_, b) -> list.contains(b.centerX.toFloat(), b.centerY.toFloat()) }
        val rows = inside(before)
        return rows.size >= 3 && inside(now).containsAll(rows)
    }

    /** The same key means: the same action on a screen that reads the same. Null if there's too little to read. */
    fun key(action: Action, nodes: List<ScreenNode>, width: Int, height: Int): String? {
        val labels = readable(nodes).map { it.first }
        if (labels.size < 5) return null
        val at = when (action) {
            is Action.Click -> action.at
            is Action.DoubleTap -> action.at
            is Action.LongPress -> action.at
            else -> null
        }
        val what = at?.toPixels(width, height)?.let { (x, y) -> nodes.tapLabel(x, y) }?.let { "${action::class.simpleName} $it" }
        return "${what ?: action} on $labels"
    }
}

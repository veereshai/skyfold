package ai.skyfold.core

/** A point on Sico-GUI's normalised screen grid, where both axes run from 0 to 1000. */
data class NormPoint(val x: Double, val y: Double) {
    /** Converts to pixels on a screen of [width] x [height]. */
    fun toPixels(width: Int, height: Int): Pair<Float, Float> =
        Pair(
            (x.coerceIn(0.0, 1000.0) * width / 1000.0).toFloat(),
            (y.coerceIn(0.0, 1000.0) * height / 1000.0).toFloat(),
        )
}

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

/** One step in Sico-GUI's action space (see prompts in Microsoft's Sico-GUI harness). */
sealed interface Action {
    data class Click(val at: NormPoint) : Action
    data class DoubleTap(val at: NormPoint) : Action
    data class LongPress(val at: NormPoint) : Action
    data class Drag(val from: NormPoint, val to: NormPoint) : Action
    data class InputText(val text: String) : Action
    data class Answer(val text: String) : Action
    data class Scroll(val direction: ScrollDirection) : Action
    data class Status(val complete: Boolean) : Action
    data object NavigateHome : Action
    data object NavigateBack : Action
    data object Wait : Action
    data object KeyboardEnter : Action

    /** True when the task ends after this action. */
    val isTerminal: Boolean get() = this is Answer || this is Status
}

/** What the model returned for one step. */
data class ModelStep(val summary: String, val action: Action)

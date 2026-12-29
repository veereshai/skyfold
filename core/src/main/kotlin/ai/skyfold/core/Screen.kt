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
    /** Text a person would read for this node. Apps often give the same words as text and as description. */
    val label: String get() = listOfNotNull(text, description).map { it.trim() }.distinctBy { it.lowercase() }.joinToString(" ").trim()
}

/** All on-screen text joined, used by the safety check. */
fun List<ScreenNode>.allText(): String = joinToString("\n") { it.label }.trim()

/** The smallest labelled node under a pixel: what a person would say is there. */
fun List<ScreenNode>.at(x: Float, y: Float): ScreenNode? =
    filter { it.bounds.contains(x, y) && it.label.isNotBlank() }.minByOrNull { it.bounds.area }

/** Whether a tap here would only put the cursor in a text field, and not press a button inside or over it. */
fun List<ScreenNode>.isTextField(x: Float, y: Float): Boolean {
    val under = filter { it.bounds.contains(x, y) }
    val field = under.filter { it.editable }.minByOrNull { it.bounds.area } ?: return false
    return under.none { it.clickable && it.bounds.area < field.bounds.area }
}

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

/**
 * Everything written on the button a tap here would press. A card can hold other buttons, such as "Website" in a
 * restaurant's card; their words aren't part of it.
 */
fun List<ScreenNode>.buttonText(x: Float, y: Float): String {
    val button = filter { (it.clickable || it.checkable) && it.bounds.contains(x, y) }.minByOrNull { it.bounds.area }
        ?: return at(x, y)?.label.orEmpty()
    fun ScreenNode.inside(b: Bounds) = b.contains(bounds.centerX.toFloat(), bounds.centerY.toFloat())
    val others = filter { it.clickable && it.bounds.area < button.bounds.area && it.inside(button.bounds) }
    return filter { n ->
        n === button || (n.label.isNotBlank() && n.bounds.area < button.bounds.area && n.inside(button.bounds) && others.none { n.inside(it.bounds) })
    }.joinToString("\n") { it.label }.trim()
}

/** Whether a tap here would flip a switch or tick a box. */
fun List<ScreenNode>.isSwitch(x: Float, y: Float): Boolean {
    val hit = filter { (it.clickable || it.checkable) && it.bounds.contains(x, y) }.minByOrNull { it.bounds.area } ?: return false
    if (hit.checkable) return true
    // Some rows have a switch that can't be tapped by itself, because tapping anywhere on the row flips it.
    return any {
        it.checkable && !it.clickable && hit.bounds.contains(it.bounds.centerX.toFloat(), it.bounds.centerY.toFloat()) &&
            hit.bounds.bottom - hit.bounds.top <= 3 * (it.bounds.bottom - it.bounds.top)
    }
}

/** Anything bigger than this part of the screen is a page or a list, not a thing on it. */
private const val PAGE = 0.25

private fun List<ScreenNode>.things(width: Int, height: Int) =
    filter { (it.label.isNotBlank() || it.clickable || it.checkable) && it.bounds.area in 1..(PAGE * width * height).toInt() }

/** Whether the phone tells us nothing about what's here. Samsung's Settings leaves out some rows that have a switch. */
fun List<ScreenNode>.isUnreadable(x: Float, y: Float, width: Int, height: Int): Boolean =
    things(width, height).none { it.bounds.contains(x, y) }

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
        val buttons = nodes.filter { it.clickable }
        // A tab or a row is usually a clickable box around plain text. Not much bigger, though, or it's a card or a page.
        fun ScreenNode.isButton() = clickable || buttons.any {
            it.bounds.contains(bounds.centerX.toFloat(), bounds.centerY.toFloat()) && it.bounds.bottom - it.bounds.top <= 3 * (bounds.bottom - bounds.top)
        }
        val scored = candidates.mapNotNull { node ->
            val s = Text.matchScore(q, Text.normalize(node.label))
            // A settings row and the switch on it often share a name. The row is the safe one to mean.
            if (s <= 0.0) null else node to s + if (node.checkable) -0.03 else if (node.isButton()) 0.05 else 0.0
        }
        // With equal names, the higher one: tabs are above what they show.
        val best = scored.maxWithOrNull(compareBy({ it.second }, { -it.first.bounds.top })) ?: return null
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
        // A page that scrolls can have the real list inside it, under a heading that isn't a result.
        val lists = nodes.filter {
            it.scrollable && it.bounds.area > page.area / 8 && it.bounds.bottom - it.bounds.top > height / 4 &&
                it.className?.contains("Horizontal") != true
        }.map { it.bounds }.distinct().sortedBy { it.area }
        return lists.ifEmpty { listOf(page) }.firstNotNullOfOrNull { entries(it, nodes, page).ifEmpty { null } }?.getOrNull(number - 1)
    }

    private fun entries(list: Bounds, nodes: List<ScreenNode>, page: Bounds): List<ScreenNode> {
        val width = page.right
        val height = page.bottom
        // Without a list to go by, an entry only has to fill most of one half of a wide screen.
        val wide = (list.right - list.left) * if (list == page && width > height) 0.3 else 0.6
        fun ScreenNode.middle() = bounds.centerX.toFloat() to bounds.centerY.toFloat()
        val entries = nodes.filter { n ->
            val w = n.bounds.right - n.bounds.left
            val h = n.bounds.bottom - n.bounds.top
            n.clickable && !n.editable && w >= wide && h >= height * 0.03 && h <= height * 0.6 &&
                n.middle().let { (x, y) -> list.contains(x, y) } &&
                nodes.filter { it.middle().let { (x, y) -> n.bounds.contains(x, y) } }.let { inside ->
                    // The list itself can have its middle in here too, and Maps calls that one "search_list_layout".
                    inside.any { it.label.isNotBlank() } && inside.none { it.bounds.area <= n.bounds.area && !it.scrollable && isSearch(it) }
                }
        }
        val outer = entries.filter { e ->
            entries.none { o -> o !== e && o.bounds.area > e.bounds.area && e.middle().let { (x, y) -> o.bounds.contains(x, y) } }
        }
        return outer.distinctBy { it.bounds }.sortedBy { it.bounds.top }
    }

    private fun isSearch(n: ScreenNode) =
        n.editable || Text.normalize(n.label.take(40)).startsWith("search") || searchId.containsMatchIn(n.viewId.orEmpty().substringAfter('/'))

    private val searchId = Regex("search.*(box|bar|field|edit|input|plate|text|view|button)")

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
        return nodes.filter { n ->
            n.label.isNotBlank() && !n.clickable && n.inside(entry.bounds) && inner.none { n.inside(it.bounds) } && !adMark.containsMatchIn(n.label)
        }.minByOrNull { it.bounds.top } ?: entry
    }

    private val adMark = Regex("^(sponsored|promoted|ads?)\\b", RegexOption.IGNORE_CASE)

    /**
     * What to circle when the model points at [x], [y] for [target]. The whole line if the phone can read it, or the
     * space between its neighbours if it can't. Null if something else is there, so the model is wrong.
     */
    fun spot(target: String, x: Float, y: Float, nodes: List<ScreenNode>, width: Int, height: Int): Bounds? {
        val things = nodes.things(width, height)
        val under = things.filter { it.bounds.contains(x, y) }.minByOrNull { it.bounds.area }
            ?: return gap(x, y, nodes, width, height) ?: Bounds(
                (x - width * 0.08f).toInt(), (y - height * 0.025f).toInt(), (x + width * 0.08f).toInt(), (y + height * 0.025f).toInt(),
            )
        val line = line(under, nodes)
        val words = things.filter { line.contains(it.bounds.centerX.toFloat(), it.bounds.centerY.toFloat()) }.flatMap { Text.tokens(it.label) }
        // An icon without a name can be anything, so take the model's word for it.
        return line.takeIf { words.isEmpty() || Text.tokens(target).any { it in words } }
    }

    private val looks = Regex("\\b(icon|button|dots|gear|cog|arrow|cross|plus|minus|heart|star|bell|magnifying|hamburger|lines|pencil|trash|bin|thumbs?|corner)\\b")

    /**
     * Whether a tap at [x], [y] can be what "tap [target]" means. Asked for something that isn't there, the model
     * picks whatever looks closest, once an advert. Only "the gear icon" and the like may be called something else.
     */
    fun couldBe(target: String, x: Float, y: Float, nodes: List<ScreenNode>, width: Int, height: Int): Boolean =
        looks.containsMatchIn(Text.normalize(target)) || spot(target, x, y, nodes, width, height) != null

    /** The row-sized space around a point that has nothing readable in it. */
    private fun gap(x: Float, y: Float, nodes: List<ScreenNode>, width: Int, height: Int): Bounds? {
        val list = nodes.filter { it.scrollable && it.bounds.contains(x, y) }.minByOrNull { it.bounds.area }?.bounds ?: Bounds(0, 0, width, height)
        val near = nodes.things(width, height).map { it.bounds }.filter { list.contains(it.centerX.toFloat(), it.centerY.toFloat()) }
        val above = near.filter { it.bottom <= y }.maxOfOrNull { it.bottom } ?: return null
        val below = near.filter { it.top >= y }.minOfOrNull { it.top } ?: return null
        val tall = below - above
        if (tall < height * 0.03 || tall > height * 0.15) return null
        val margin = tall / 8 // the space between cards
        return Bounds(near.minOf { it.left }, above + margin, near.maxOf { it.right }, below - margin)
    }

    private val videoLength = Regex("\\b\\d+:\\d\\d\\b")

    /**
     * The first picture of a grid of thumbnails, or null if one is open already or there's no grid. "Next" on a grid
     * means this: there's no photo yet to go on from. Videos are left out, since opening one plays it.
     */
    fun firstPhoto(nodes: List<ScreenNode>, width: Int, height: Int): ScreenNode? {
        fun ScreenNode.has(word: String) = "${viewId.orEmpty().substringAfter('/')} ${className.orEmpty()}".contains(word, ignoreCase = true)
        if (nodes.any { it.scrollable && it.has("pager") && it.bounds.area > width * height / 2 }) return null
        fun ScreenNode.inside(b: Bounds) = b.contains(bounds.centerX.toFloat(), bounds.centerY.toFloat())
        val page = Bounds(0, 0, width, height)
        val boxes = nodes.filter { it.clickable && it.has("thumbnail") && it.inside(page) }
        if (boxes.size < 2) return null
        val photos = boxes.filter { box -> nodes.none { it.inside(box.bounds) && videoLength.containsMatchIn(it.label) } }
        val first = photos.minWithOrNull(compareBy({ it.bounds.top }, { it.bounds.left })) ?: return null
        return nodes.firstOrNull { it.label.isNotBlank() && it.bounds == first.bounds } ?: first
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

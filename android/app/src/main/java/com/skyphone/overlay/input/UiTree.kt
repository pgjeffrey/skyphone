package com.skyphone.overlay.input

internal data class UiCandidate(
    val text: String,
    val contentDesc: String,
    val viewId: String,
    val clickable: Boolean,
    val enabled: Boolean,
    val bounds: ScreenBounds,
    /** Null for anything that is not a switch, checkbox or radio button. */
    val checked: Boolean? = null,
)

internal fun scoreCandidate(candidate: UiCandidate, query: String): Int? {
    val q = query.trim().lowercase()
    if (q.isEmpty() || !candidate.enabled) return null
    val text = candidate.text.trim().lowercase()
    val desc = candidate.contentDesc.trim().lowercase()
    val rank = when {
        (text.isNotEmpty() && text == q) || (desc.isNotEmpty() && desc == q) -> 0
        (desc.isNotEmpty() && desc.trim('"', '“', '”').startsWith(q)) ||
            (text.isNotEmpty() && text.startsWith(q)) -> 1
        (text.isNotEmpty() && text.contains(q)) || (desc.isNotEmpty() && desc.contains(q)) -> 2
        candidate.viewId.isNotEmpty() && candidate.viewId.lowercase().contains(q) -> 3
        else -> return null
    }
    return rank + if (candidate.clickable) 0 else 100
}

internal fun selectCandidate(candidates: List<UiCandidate>, query: String): UiCandidate? =
    candidates
        .mapNotNull { c -> scoreCandidate(c, query)?.let { it to c } }
        .minByOrNull { it.first }
        ?.second

/**
 * Where to really tap, and what is there. [label] is empty when the system lists nothing at that point, and null
 * when it cannot tell. [checked] is the state of the switch there, if there is exactly one.
 */
data class Aim(val x: Float, val y: Float, val label: String?, val checked: Boolean? = null)

private fun UiCandidate.name() = text.ifBlank { contentDesc }.trim()

private fun ScreenBounds.gap(x: Float, y: Float) = maxOf(left - x, x - right, top - y, y - bottom, 0f)

/**
 * Corrects a point the model read off the video. It is often a few dozen pixels out, so:
 * a target whose name matches exactly one visible element is tapped there, and a point that is just beside a
 * control ([reach] pixels or less) moves onto it. A point already on a control stays where it is.
 */
internal fun aim(candidates: List<UiCandidate>, x: Float, y: Float, target: String, reach: Float): Aim {
    fun area(b: ScreenBounds) = (b.right - b.left).toLong() * (b.bottom - b.top)
    fun centre(c: UiCandidate) = (c.bounds.left + c.bounds.right) / 2f to (c.bounds.top + c.bounds.bottom) / 2f
    val visible = candidates.filter { it.enabled && it.bounds.right > it.bounds.left && it.bounds.bottom > it.bounds.top }

    // The smallest clickable element here, named by its own text or by the text inside it.
    fun describe(px: Float, py: Float): Aim {
        if (visible.isEmpty()) return Aim(px, py, null)
        val under = visible.filter { it.bounds.contains(px, py) }.sortedBy { area(it.bounds) }
        val hit = under.firstOrNull { it.clickable }
            ?: return Aim(px, py, under.firstOrNull { it.name().isNotEmpty() }?.name().orEmpty().take(60))
        val b = hit.bounds
        val inside = visible.filter {
            it !== hit && it.bounds.left >= b.left && it.bounds.top >= b.top &&
                it.bounds.right <= b.right && it.bounds.bottom <= b.bottom
        }
        val name = hit.name().ifEmpty {
            inside.map { it.name() }.filter { it.isNotEmpty() }.distinct().take(3).joinToString(" ")
        }.ifEmpty { if (hit.checked != null) "开关" else "没有名称的控件" }
        return Aim(px, py, name.take(60), hit.checked ?: inside.mapNotNull { it.checked }.singleOrNull())
    }

    val wanted = target.trim()
    val named = visible.filter { wanted.isNotEmpty() && it.name().equals(wanted, ignoreCase = true) }
    val best = when {
        named.isNotEmpty() && named.none { it.bounds.contains(x, y) } ->
            // A row and the text inside it often share a name. Two separate matches are ambiguous: leave the point alone.
            named.minByOrNull { area(it.bounds) }?.takeIf { inner ->
                val (cx, cy) = centre(inner)
                named.all { it.bounds.contains(cx, cy) }
            }
        visible.any { it.clickable && it.bounds.contains(x, y) } -> null
        else -> visible.filter { it.clickable }.minByOrNull { it.bounds.gap(x, y) }?.takeIf { it.bounds.gap(x, y) <= reach }
    }
    val (px, py) = best?.let(::centre) ?: (x to y)
    return describe(px, py)
}

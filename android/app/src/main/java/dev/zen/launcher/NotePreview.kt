package dev.zen.launcher

internal data class NotePreview(val title: String, val excerpt: String)

// The list displays at most two lines apiece. Only the editor and search need the original body.
private const val PREVIEW_LIMIT = 160

private fun String.boundedPreview(): String {
    if (length <= PREVIEW_LIMIT) return this
    var end = PREVIEW_LIMIT - 1
    if (this[end - 1].isHighSurrogate() && this[end].isLowSurrogate()) end--
    return substring(0, end) + "…"
}

internal fun notePreview(body: String): NotePreview {
    val lines = body.lineSequence().filter { it.isNotBlank() }.iterator()
    if (!lines.hasNext()) return NotePreview("", "")
    val title = lines.next().boundedPreview()
    if (!lines.hasNext()) return NotePreview(title, "")
    val excerpt = buildString {
        while (length <= PREVIEW_LIMIT && lines.hasNext()) {
            if (isNotEmpty()) append(' ')
            val line = lines.next()
            append(line, 0, minOf(line.length, PREVIEW_LIMIT + 1 - length))
        }
    }
    return NotePreview(title, excerpt.boundedPreview())
}

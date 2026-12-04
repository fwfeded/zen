package dev.zen.launcher

/** A negative bit test rules out a substring. Every candidate is checked against the real body. */
internal class NoteSearchFilters(val bytes: ByteArray, val built: Int) {
    companion object {
        const val BITS = 512
        const val STRIDE = BITS / 8 + 1

        fun build(notes: List<PlanNote>, old: List<PlanNote>, previous: NoteSearchFilters?): NoteSearchFilters {
            val output = ByteArray(notes.size * STRIDE)
            val byId by lazy { old.indices.associateBy { old[it].id } }
            var built = 0
            var chars = 0L
            for ((i, note) in notes.withIndex()) {
                chars += note.body.length
                require(note.body.length <= PlanningTools.MAX_NOTE_LENGTH && chars <= PlanningTools.MAX_NOTE_TOTAL)
                val at = i * STRIDE
                val other = if (previous == null) null else if (old.getOrNull(i)?.id == note.id) i else byId[note.id]
                if (previous != null && other != null && old[other].body == note.body) {
                    previous.bytes.copyInto(output, at, other * STRIDE, (other + 1) * STRIDE)
                } else {
                    val asciiVariant = marks(note.body) { bit ->
                        val slot = at + (bit ushr 3)
                        output[slot] = (output[slot].toInt() or (1 shl (bit and 7))).toByte()
                    }
                    output[at + STRIDE - 1] = if (asciiVariant) 1 else 0
                    built++
                }
            }
            return NoteSearchFilters(output, built)
        }

        // Character's one-code-point fold agrees with Kotlin's char case equivalence for BMP
        // text. Whole supplementary code points also cover platforms that fold surrogate pairs.
        // An isolated surrogate in a query bypasses the filter and uses the original predicate.
        inline fun marks(text: String, emit: (Int) -> Unit): Boolean {
            var last = -1
            var older = -1
            var position = 0
            var nonAsciiFoldsToAscii = false
            while (position < text.length) {
                val original = Character.codePointAt(text, position)
                val c = when (original) {
                    in 65..90 -> original + 32
                    in 0..127, in 0x3400..0x9fff, in 0xac00..0xd7a3, in 0x3040..0x30ff -> original
                    else -> Character.toLowerCase(Character.toUpperCase(original))
                }
                if (original > 127 && c in 0..127) nonAsciiFoldsToAscii = true
                emit(mix(c + 17))
                if (last >= 0) emit(mix(last * 1009 + c + 193))
                if (older >= 0) emit(mix((older * 1009 + last) * 1009 + c + 499))
                older = last
                last = c
                position += Character.charCount(original)
            }
            return nonAsciiFoldsToAscii
        }

        fun mix(value: Int): Int {
            val hash = (value xor (value ushr 16)) * -1640531527
            return (hash xor (hash ushr 16)) and (BITS - 1)
        }
    }
}

internal class NoteTextQuery(private val query: String) {
    private val ascii = query.all { it.code < 128 }
    private val wellFormed: Boolean
    private val exact: Boolean
    private val required: IntArray
    private val needle = query.toByteArray(Charsets.UTF_8)
    private val skip = IntArray(256) { needle.size }
    var candidates = 0
        private set
    var decodedStrings = 0
        private set

    init {
        require(query.isNotEmpty())
        var complete = true
        var invariant = true
        var position = 0
        while (position < query.length) {
            val c = Character.codePointAt(query, position)
            if (c in 0xd800..0xdfff) complete = false
            // These scripts have no upper/lowercase variants. All other scripts keep the
            // platform's own region comparison when an exact byte match is absent.
            if (c < 128) {
                if (c in 65..90 || c in 97..122) invariant = false
            } else if (c !in 0x3400..0x9fff && c !in 0x20000..0x2fa1f && c !in 0xac00..0xd7a3 &&
                c !in 0x3040..0x30ff) invariant = false
            position += Character.charCount(c)
        }
        wellFormed = complete
        exact = invariant
        val bits = BooleanArray(NoteSearchFilters.BITS)
        if (wellFormed) NoteSearchFilters.marks(query) { bits[it] = true }
        required = bits.indices.filter { bits[it] }.toIntArray()
        if (ascii) for (i in needle.indices) needle[i] = foldedByte(needle[i]).toByte()
        for (i in 0 until needle.lastIndex) skip[needle[i].toInt() and 255] = needle.lastIndex - i
    }

    fun accepts(filters: NoteSearchFilters?, index: Int): Boolean {
        if (filters == null) return true
        val base = index * NoteSearchFilters.STRIDE
        for (bit in required) {
            if ((filters.bytes[base + (bit ushr 3)].toInt() and (1 shl (bit and 7))) == 0) return false
        }
        return true
    }

    // Boyer–Moore–Horspool over the bounded bytes of one body. ASCII can fold in place;
    // a persisted flag identifies bodies with non-ASCII variants such as Kelvin or dotless i.
    fun matches(data: ByteArray, start: Int, length: Int, filters: NoteSearchFilters?, index: Int): Boolean {
        candidates++
        if (wellFormed) {
            var end = start + needle.size - 1
            val limit = start + length
            while (end < limit) {
                var j = needle.lastIndex
                while (j >= 0 && byte(data[end - needle.lastIndex + j]) == (needle[j].toInt() and 255)) j--
                if (j < 0) return true
                end += skip[byte(data[end])]
            }
            if (exact) return false
            if (ascii && filters != null && filters.bytes[(index + 1) * NoteSearchFilters.STRIDE - 1] == 0.toByte())
                return false
        }
        decodedStrings++
        return String(data, start, length, Charsets.UTF_8).contains(query, ignoreCase = true)
    }

    private fun foldedByte(value: Byte): Int {
        val b = value.toInt() and 255
        return if (b in 65..90) b + 32 else b
    }
    private fun byte(value: Byte) = if (ascii) foldedByte(value) else value.toInt() and 255
}

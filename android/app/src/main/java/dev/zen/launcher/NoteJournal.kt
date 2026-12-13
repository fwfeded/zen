package dev.zen.launcher

import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.util.zip.CRC32

/** Only this many bytes are committed. A failed write may have left a longer file on disk. */
@Serializable
internal data class NoteJournalRef(val id: String, val bytes: Int, val baseCount: Int, val records: Int) {
    fun validate(count: Int, baseBytes: Long) {
        require(baseCount in 1..PlanningTools.MAX_NOTES && records in 1..NoteJournal.MAX_RECORDS)
        require(count in 1..PlanningTools.MAX_NOTES && count - baseCount in -records..records)
        require(bytes in records * NoteJournal.HEADER..NoteJournal.limit(baseBytes))
    }
}

internal object NoteJournal {
    const val MAX_RECORDS = 128
    const val HEADER = 28
    private const val MAGIC = 0x5a4e4431 // ZND1
    fun limit(baseBytes: Long) = (baseBytes / 2).coerceIn(128L * 1024, 1024L * 1024).toInt()

    /** Return null for a bulk change, a reorder or a compaction. A single replacement or insertion
     * stores one ordinary ZNP2 row, so the body codec, link rules and search filters stay identical. */
    fun encode(
        old: List<PlanNote>, notes: List<PlanNote>, previous: NoteSearchFilters?,
        journal: NoteJournalRef?, baseBytes: Long
    ): EncodedNotes? {
        val sequence = journal?.records ?: 0
        val delta = notes.size - old.size
        if (sequence >= MAX_RECORDS || old.isEmpty() || notes.isEmpty() || delta !in -1..1) return null
        require(notes.size <= PlanningTools.MAX_NOTES)
        var index = 0
        val common = minOf(old.size, notes.size)
        while (index < common && old[index] == notes[index]) index++
        if (delta == 0 && (index == common || old[index].id != notes[index].id)) return null
        for (i in (if (delta < 0) index else index + 1) until notes.size) {
            if (notes[i] != old[i - delta]) return null
        }

        var rank = -1
        val filters = NoteSearchFilters.build(notes, old, previous)
        val payload = if (delta < 0) ByteArray(0) else {
            val note = notes[index]
            rank = 0
            for ((i, other) in notes.withIndex()) {
                require(i == index || other.id != note.id)
                if (other.updatedAt > note.updatedAt || (other.updatedAt == note.updatedAt && i < index)) rank++
            }
            IndexedNoteFile.encodeChange(note, filters, index)
        }
        val size = HEADER + payload.size
        if (size + (journal?.bytes ?: 0) > limit(baseBytes)) return null
        val row = ByteBuffer.allocate(size)
        row.putInt(MAGIC).putInt(size).putInt(0).putInt(sequence).putInt(delta).putInt(index).putInt(rank)
        row.put(payload)
        val checksum = CRC32().apply { update(row.array(), 12, size - 12) }
        row.putInt(8, checksum.value.toInt())
        return EncodedNotes(row.array(), filters)
    }

    /** Replay only ordinal changes. Reading a list must not decode bodies, including old edits. */
    fun replay(bytes: ByteBuffer, records: Int, apply: (Int, Int, Int, Int, ByteBuffer?) -> Unit) {
        val input = bytes.duplicate()
        val crc = CRC32()
        repeat(records) { sequence ->
            val start = input.position()
            require(input.remaining() >= HEADER && input.int == MAGIC)
            val size = input.int
            require(size in HEADER..(input.limit() - start))
            val end = start + size
            val expected = input.int
            val contents = input.duplicate()
            contents.limit(end)
            crc.reset()
            crc.update(contents)
            require(crc.value.toInt() == expected && input.int == sequence)
            val delta = input.int
            val index = input.int
            val rank = input.int
            require(delta in -1..1)
            val payload = if (delta < 0) {
                require(rank == -1 && size == HEADER)
                null
            } else {
                require(size - HEADER >= IndexedNoteFile.minimumBytes(1))
                val row = input.duplicate()
                row.limit(end)
                row.slice()
            }
            apply(sequence, delta, index, rank, payload)
            input.position(end)
        }
        require(!input.hasRemaining())
    }
}

/**
 * Physical rows stay in the pinned archive or one committed journal record. Two small tables
 * preserve list order (including undo) and most-recent-first order (including timestamp ties).
 * Only surviving changes create readers. All readers share one task/list index.
 */
internal class JournalDirectory(
    private val archive: IndexedNoteFile, journal: NoteJournalRef, data: ByteBuffer,
    count: Int, links: NoteLinks
) : NoteDirectory(count) {
    private val original = archive.count
    private val rows = IntArray(original + journal.records) { it }
    private val order = IntArray(rows.size)
    private val logical = IntArray(rows.size) { -1 }
    private val patches = arrayOfNulls<IndexedNoteFile>(journal.records)
    private val byId by lazy {
        buildMap {
            for ((i, patch) in patches.withIndex()) if (patch != null)
                require(put(patch.metadata(0).id, logical[original + i]) == null)
        }
    }

    init {
        require(original == journal.baseCount && data.remaining() == journal.bytes)
        for (i in 0 until original) order[i] = archive.newest(i)
        val entries = arrayOfNulls<ByteBuffer>(journal.records)
        var size = original
        NoteJournal.replay(data, journal.records) { seq, delta, index, rank, payload ->
            if (delta <= 0) {
                require(index in 0 until size)
                var pos = 0
                while (pos < size && order[pos] != rows[index]) pos++
                require(pos < size)
                order.copyInto(order, pos, pos + 1, size)
                if (delta < 0) rows.copyInto(rows, index, index + 1, size)
                size--
            }
            if (delta >= 0) {
                require(index in 0..size && rank in 0..size && size < PlanningTools.MAX_NOTES)
                if (delta > 0) rows.copyInto(rows, index + 1, index, size)
                order.copyInto(order, rank + 1, rank, size)
                rows[index] = original + seq
                order[rank] = original + seq
                entries[seq] = payload
                size++
            }
            require(size > 0)
        }
        require(size == count)
        for (i in 0 until size) {
            val physical = rows[i]
            logical[physical] = i
            if (physical >= original) {
                val j = physical - original
                patches[j] = IndexedNoteFile(requireNotNull(entries[j]), 1, links)
            }
        }
        for (i in 0 until size) order[i] = logical[order[i]].also { require(it >= 0) }
    }

    private inline fun <T> at(index: Int, action: (IndexedNoteFile, Int) -> T): T {
        require(index in 0 until count)
        val physical = rows[index]
        return if (physical < original) action(archive, physical)
            else action(requireNotNull(patches[physical - original]), 0)
    }

    override fun newest(position: Int) = order[position]
    override fun metadata(index: Int) = at(index) { file, i -> file.metadata(i) }
    override fun note(index: Int, reason: NoteAccess) = at(index) { file, i -> file.note(i, reason) }
    override fun lookup(id: String): Int? =
        byId[id] ?: archive.lookup(id)?.let { logical[it].takeIf { i -> i >= 0 } }
    override fun validateForSearch() { archive.validateForSearch() }
    override fun matches(query: NoteTextQuery, i: Int) = at(i) { file, row -> file.matches(query, row) }

    override val filters: NoteSearchFilters? by lazy {
        val stride = NoteSearchFilters.STRIDE
        val bytes = ByteArray(count * stride)
        for (i in 0 until count) at(i) { file, row ->
            val filter = file.filters ?: return@lazy null
            filter.bytes.copyInto(bytes, i * stride, row * stride, (row + 1) * stride)
        }
        NoteSearchFilters(bytes, 0)
    }
    override val bodyCount get() = archive.bodyCount + patches.sumOf { it?.bodyCount ?: 0 }
    override fun readStats(): PlanningNoteReads {
        var total = archive.readStats()
        for (file in patches) {
            val stats = file?.readStats() ?: continue
            total = total.copy(individual = total.individual + stats.individual, full = total.full + stats.full)
        }
        return total
    }
}

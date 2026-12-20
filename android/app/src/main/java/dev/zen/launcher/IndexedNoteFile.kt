package dev.zen.launcher

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32

/** Readers use stable positions in one immutable generation; app/backup lists retain their original order. */
internal interface PlanningNoteRows {
    val size: Int
    fun idAt(index: Int): String
    operator fun get(index: Int): PlanNote
}

internal fun planningNoteRows(
    source: List<PlanNote>, listId: String? = null, taskId: String? = null, query: String = ""
): PlanningNoteRows {
    if (source is IndexedStoredNotes) return source.rows(listId, taskId, query)
    val candidates = readPlanningNotes(source).filter { note ->
        (listId == null || note.listId == listId) && (taskId == null || note.taskId == taskId) &&
            (query.isEmpty() || note.body.contains(query, ignoreCase = true))
    }
    val rows = if (taskId == null) candidates.sortedByDescending { it.updatedAt } else candidates
    return object : PlanningNoteRows {
        override val size get() = rows.size
        override fun idAt(index: Int) = rows[index].id
        override fun get(index: Int) = rows[index]
    }
}

internal fun readPlanningNote(source: List<PlanNote>, id: String): PlanNote? =
    if (source is IndexedStoredNotes) source.findById(id) else readPlanningNotes(source).find { it.id == id }

internal fun planningNoteCounts(source: List<PlanNote>): Map<String?, Int> =
    if (source is IndexedStoredNotes) source.counts() else readPlanningNotes(source).groupingBy { it.listId }.eachCount()

internal fun planningNoteReadCount(source: List<PlanNote>): Int = when (source) {
    is IndexedStoredNotes -> source.bodyReadCount()
    is StoredNotes -> source.loaded()?.size ?: 0
    else -> 0
}

internal data class PlanningNoteReads(val individual: Int = 0, val search: Int = 0, val full: Int = 0)
internal fun planningNoteReads(source: List<PlanNote>) =
    (source as? IndexedStoredNotes)?.readStats() ?: PlanningNoteReads(full = planningNoteReadCount(source))

internal data class PlanningSearchReads(val queries: Int = 0, val candidates: Int = 0,
    val decodedStrings: Int = 0, val cachedQueries: Int = 0)
internal fun planningSearchReads(source: List<PlanNote>) =
    (source as? IndexedStoredNotes)?.searchStats() ?: PlanningSearchReads()

internal class IndexedStoredNotes(
    size: Int,
    private val open: (retry: Boolean) -> NoteDirectory
) : StoredNotes(size) {
    private var current: NoteDirectory? = null
    private var failed = false

    private fun <T> access(work: (NoteDirectory) -> T): T {
        val archive = synchronized(this) {
            current ?: try {
                PerformanceTrace.measure("notes.index") {
                    open(failed)
                }.also { current = it }
            } catch (e: Exception) {
                failed = true
                throw NoteReadException(e)
            }
        }
        return try { work(archive) } catch (e: Exception) {
            synchronized(this) { if (current === archive) { current = null; failed = true } }
            throw NoteReadException(e)
        }
    }

    @Synchronized fun bodyReadCount() = current?.bodyCount ?: 0
    @Synchronized fun readStats() = current?.readStats() ?: PlanningNoteReads()
    @Synchronized fun searchStats() = current?.searchStats() ?: PlanningSearchReads()
    fun prepareSearch() = access { it.validateForSearch() }
    fun savedFilters() = access { it.filters }
    override fun get(index: Int): PlanNote {
        if (index !in indices) throw IndexOutOfBoundsException(index.toString())
        return access { it.note(index) }
    }
    override fun readAllEntries() = access { archive -> List(size) { archive.note(it, NoteAccess.FULL) } }
    fun findById(id: String): PlanNote? = access { book -> book.lookup(id)?.let { book.note(it) } }
    fun counts() = access { book -> indices.groupingBy { book.metadata(it).listId }.eachCount() }

    fun rows(listId: String?, taskId: String?, query: String): PlanningNoteRows {
        val filtered = access { book -> when {
            query.isNotEmpty() -> PerformanceTrace.measure("notes.search") { book.search(listId, taskId, query) }
            listId != null || taskId != null -> book.matchingRows(listId, taskId) { true }
            else -> null
        } }
        return object : PlanningNoteRows {
            override val size get() = filtered?.size ?: this@IndexedStoredNotes.size
            private fun position(book: NoteDirectory, index: Int) = filtered?.get(index) ?: book.newest(index)
            override fun idAt(index: Int) = access { it.metadata(position(it, index)).id }
            override fun get(index: Int) = access { it.note(position(it, index)) }
        }
    }
}

internal class NoteLinks(base: AppState) {
    val tasks = base.todos.associateBy { it.id }
    val lists = base.planLists.mapTo(mutableSetOf()) { it.id }
}

internal enum class NoteAccess { INDIVIDUAL, FULL }
internal data class EncodedNotes(val data: ByteArray, val filters: NoteSearchFilters)

/** Full archives and their journal views use the same stable ordering and query cache. */
internal abstract class NoteDirectory(val count: Int) {
    abstract val filters: NoteSearchFilters?
    abstract val bodyCount: Int
    abstract fun readStats(): PlanningNoteReads
    abstract fun newest(position: Int): Int
    abstract fun lookup(id: String): Int?
    abstract fun metadata(index: Int): IndexedNoteFile.Metadata
    abstract fun note(index: Int, reason: NoteAccess = NoteAccess.INDIVIDUAL): PlanNote
    abstract fun validateForSearch()
    abstract fun matches(query: NoteTextQuery, i: Int): Boolean

    private data class SearchKey(val listId: String?, val taskId: String?, val text: String)
    // Only the visible directory needs a query cache, never each journal payload.
    private val recentQueries by lazy {
        object : LinkedHashMap<SearchKey, IntArray>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SearchKey, IntArray>?) = size > 8
        }
    }
    private var searches = PlanningSearchReads()
    fun searchStats() = synchronized(recentQueries) { searches }

    fun search(listId: String?, taskId: String?, text: String): IntArray {
        val key = SearchKey(listId, taskId, text)
        synchronized(recentQueries) { recentQueries[key]?.let {
            searches = searches.copy(cachedQueries = searches.cachedQueries + 1)
            return it
        } }
        val query = NoteTextQuery(text)
        validateForSearch()
        val matches = matchingRows(listId, taskId) { matches(query, it) }
        synchronized(recentQueries) {
            recentQueries[key] = matches
            searches = searches.copy(queries = searches.queries + 1, candidates = searches.candidates + query.candidates,
                decodedStrings = searches.decodedStrings + query.decodedStrings)
        }
        return matches
    }

    fun matchingRows(listId: String?, taskId: String?, matches: (Int) -> Boolean): IntArray {
        val rows = IntArray(count)
        var used = 0
        for (position in 0 until count) {
            val i = if (taskId == null) newest(position) else position
            if (listId != null || taskId != null) {
                val meta = metadata(i)
                if ((listId != null && meta.listId != listId) || (taskId != null && meta.taskId != taskId)) continue
            }
            if (matches(i)) rows[used++] = i
        }
        return rows.copyOf(used)
    }
}

/**
 * Fixed header, original-order byte offsets, newest-first row numbers and linear-probed ID slots.
 * Each row has independently checksummed metadata and UTF-8 body. The directory can be used
 * without parsing any body or allocating an object for each note. Breaking timestamp ties by
 * original position preserves the stable sort used by older versions.
 */
internal class IndexedNoteFile(
    private val file: ByteBuffer,
    count: Int,
    private val links: NoteLinks
) : NoteDirectory(count) {
    internal data class Metadata(val id: String, val listId: String?, val taskId: String?, val updatedAt: Long,
        val bodyStart: Int, val bodyLength: Int, val bodyCrc: Int)
    private val slots: Int
    private val tables: ByteBuffer
    override val filters: NoteSearchFilters?
    private val recordStart: Int
    private val recordsCrc: Int?
    private val searchData = lazy { PerformanceTrace.measure("notes.search.bytes") { ByteBuffer.wrap(checkedSearchBytes()) } }
    private val metadata: Array<Metadata?>
    private val bodies: Array<PlanNote?>
    private var individualReads = 0
    private var fullReads = 0
    @Volatile override var bodyCount = 0
        private set

    init {
        require(file.capacity() >= HEADER && file.getInt(4) == count)
        val version = file.getInt(0)
        require(version == MAGIC_V1 || version == MAGIC)
        slots = file.getInt(8)
        require(slots == slotCount(count))
        val positionsBytes = (2 * count + 1 + slots) * 4
        val tableBytes = if (version == MAGIC) positionsBytes + 4 + count * NoteSearchFilters.STRIDE else positionsBytes
        require(tableBytes == file.getInt(12) && tableBytes <= file.capacity() - HEADER)
        val bytes = file.bytes(HEADER, tableBytes)
        require(crc(bytes) == file.getInt(16))
        tables = ByteBuffer.wrap(bytes)
        recordStart = HEADER + tableBytes
        if (version == MAGIC) {
            recordsCrc = tables.getInt(positionsBytes)
            filters = NoteSearchFilters(bytes.copyOfRange(positionsBytes + 4, tableBytes), built = 0)
        } else {
            recordsCrc = null
            filters = null
        }
        require(tables.getInt(0) == HEADER + tableBytes && tables.getInt(count * 4) == file.capacity())
        metadata = arrayOfNulls(count)
        bodies = arrayOfNulls(count)
    }

    @Synchronized override fun readStats() = PlanningNoteReads(individual = individualReads, full = fullReads)

    private fun checkedSearchBytes(): ByteArray {
        val data = file.bytes(recordStart, file.capacity() - recordStart)
        if (recordsCrc != null) {
            require(crc(data) == recordsCrc)
        } else {
            // Earlier binary generations only had row CRCs. Validate their original bytes once.
            val raw = ByteBuffer.wrap(data)
            val checksum = CRC32()
            for (i in 0 until count) {
                val start = tables.getInt(i * 4) - recordStart
                val end = tables.getInt((i + 1) * 4) - recordStart
                require(start >= 0 && end <= data.size && end - start >= ROW_HEADER)
                val headerSize = raw.getInt(start)
                require(headerSize in 0..minOf(4096, end - start - ROW_HEADER))
                checksum.reset()
                checksum.update(data, start + ROW_HEADER, headerSize)
                require(checksum.value.toInt() == raw.getInt(start + 4))
                val body = start + ROW_HEADER + headerSize
                checksum.reset()
                checksum.update(data, body, end - body)
                require(checksum.value.toInt() == raw.getInt(start + 8))
            }
        }
        return data
    }

    override fun validateForSearch() { searchData.value }

    override fun matches(query: NoteTextQuery, i: Int): Boolean {
        if (!query.accepts(filters, i)) return false
        val raw = searchData.value
        val data = raw.array()
        val start = tables.getInt(i * 4) - recordStart
        val end = tables.getInt((i + 1) * 4) - recordStart
        require(start >= 0 && end <= data.size && end - start >= ROW_HEADER)
        val headerSize = raw.getInt(start)
        require(headerSize in 0..minOf(4096, end - start - ROW_HEADER))
        val body = start + ROW_HEADER + headerSize
        return query.matches(data, body, end - body, filters, i)
    }

    override fun newest(position: Int): Int {
        require(position in 0 until count)
        return tables.getInt((count + 1 + position) * 4).also { require(it in 0 until count) }
    }

    override fun lookup(id: String): Int? {
        var bucket = id.hashCode() and (slots - 1)
        repeat(slots) {
            val stored = tables.getInt((2 * count + 1 + bucket) * 4)
            if (stored == 0) return null
            val row = stored - 1
            if (metadata(row).id == id) return row
            bucket = (bucket + 1) and (slots - 1)
        }
        throw IllegalStateException("Invalid note ID index")
    }

    @Synchronized override fun metadata(index: Int): Metadata {
        require(index in 0 until count)
        metadata[index]?.let { return it }
        val begin = tables.getInt(index * 4)
        val end = tables.getInt((index + 1) * 4)
        require(begin >= HEADER + tables.capacity() && end <= file.capacity() && end - begin >= ROW_HEADER)
        val metaLength = file.getInt(begin)
        require(metaLength in 0..minOf(4096, end - begin - ROW_HEADER))
        val bytes = file.bytes(begin + ROW_HEADER, metaLength)
        require(crc(bytes) == file.getInt(begin + 4))
        val input = ByteBuffer.wrap(bytes)
        val id = requireNotNull(input.text())
        val originalList = input.text()
        val task = input.text()?.let { links.tasks[it] }
        val updatedAt = input.long
        require(!input.hasRemaining())
        val list = if (task != null) task.listId else originalList?.takeIf { it in links.lists }
        val start = begin + ROW_HEADER + metaLength
        require(end - start <= 4 * PlanningTools.MAX_NOTE_LENGTH)
        return Metadata(id, list, task?.id, updatedAt, start, end - start, file.getInt(begin + 8))
            .also { metadata[index] = it }
    }

    @Synchronized override fun note(index: Int, reason: NoteAccess): PlanNote {
        bodies[index]?.let { return it }
        fun decode(): PlanNote {
            val m = metadata(index)
            val bytes = file.bytes(m.bodyStart, m.bodyLength)
            require(crc(bytes) == m.bodyCrc)
            return PlanNote(m.id, String(bytes, Charsets.UTF_8), m.listId, m.taskId, m.updatedAt).also {
                bodies[index] = it
                bodyCount++
                when (reason) {
                    NoteAccess.INDIVIDUAL -> individualReads++
                    NoteAccess.FULL -> fullReads++
                }
            }
        }
        return if (reason == NoteAccess.INDIVIDUAL && individualReads < 16)
            PerformanceTrace.measure("notes.row") { decode() } else decode()
    }

    companion object {
        private const val MAGIC_V1 = 0x5a4e5031 // ZNP1
        private const val MAGIC = 0x5a4e5032 // ZNP2, with search filters and aggregate record CRC
        private const val HEADER = 20
        private const val ROW_HEADER = 12
        private fun slotCount(count: Int): Int {
            require(count in 1..PlanningTools.MAX_NOTES)
            return Integer.highestOneBit(count * 2 - 1) shl 1
        }

        fun minimumBytes(count: Int) = HEADER + (2L * count + 1 + slotCount(count)) * 4 + count * (ROW_HEADER + 20L)

        private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()
        private fun ByteBuffer.bytes(start: Int, size: Int): ByteArray {
            require(start >= 0 && size >= 0 && start <= capacity() - size)
            val reader = duplicate()
            reader.position(start)
            return ByteArray(size).also { reader.get(it) }
        }
        private fun ByteBuffer.text(): String? {
            val length = int
            if (length == -1) return null
            require(length in 0..remaining())
            val text = String(array(), arrayOffset() + position(), length, Charsets.UTF_8)
            position(position() + length)
            return text
        }
        private fun DataOutputStream.text(text: String?) {
            if (text == null) writeInt(-1) else {
                val bytes = text.toByteArray(Charsets.UTF_8)
                writeInt(bytes.size)
                write(bytes)
            }
        }

        fun encode(notes: List<PlanNote>, oldNotes: List<PlanNote>, oldFilters: NoteSearchFilters?): EncodedNotes {
            require(notes.size in 1..PlanningTools.MAX_NOTES)
            val searchFilters = PerformanceTrace.measure("notes.filter.build") {
                NoteSearchFilters.build(notes, oldNotes, oldFilters)
            }
            return encodeWithFilters(notes, searchFilters)
        }

        fun encodeChange(note: PlanNote, filters: NoteSearchFilters, index: Int): ByteArray {
            val stride = NoteSearchFilters.STRIDE
            val filter = NoteSearchFilters(filters.bytes.copyOfRange(index * stride, (index + 1) * stride), 0)
            return encodeWithFilters(listOf(note), filter).data
        }

        private fun encodeWithFilters(notes: List<PlanNote>, searchFilters: NoteSearchFilters): EncodedNotes {
            val count = notes.size
            val slots = slotCount(count)
            val offsets = IntArray(count + 1)
            val buckets = IntArray(slots)
            val tableLength = (2 * count + 1 + slots) * 4 + 4 + searchFilters.bytes.size
            val start = HEADER + tableLength
            val records = ByteArrayOutputStream()
            DataOutputStream(records).use { rows ->
                for ((index, note) in notes.withIndex()) {
                    require(note.id.length in 1..128 && validReference(note.listId) && validReference(note.taskId))
                    offsets[index] = start + records.size()
                    val meta = ByteArrayOutputStream().also { bytes ->
                        DataOutputStream(bytes).use {
                            it.text(note.id)
                            it.text(note.listId)
                            it.text(note.taskId)
                            it.writeLong(note.updatedAt)
                        }
                    }.toByteArray()
                    val body = note.body.toByteArray(Charsets.UTF_8)
                    rows.writeInt(meta.size)
                    rows.writeInt(crc(meta))
                    rows.writeInt(crc(body))
                    rows.write(meta)
                    rows.write(body)
                    var bucket = note.id.hashCode() and (slots - 1)
                    while (buckets[bucket] != 0) bucket = (bucket + 1) and (slots - 1)
                    buckets[bucket] = index + 1
                }
            }
            offsets[count] = start + records.size()
            val directory = ByteBuffer.allocate(tableLength)
            for (offset in offsets) directory.putInt(offset)
            for (i in notes.indices.sortedByDescending { notes[it].updatedAt }) directory.putInt(i)
            for (slot in buckets) directory.putInt(slot)
            val payload = records.toByteArray()
            directory.putInt(crc(payload))
            directory.put(searchFilters.bytes)
            val table = directory.array()
            val data = ByteArrayOutputStream(offsets[count]).also { result ->
                DataOutputStream(result).use { out ->
                    out.writeInt(MAGIC)
                    out.writeInt(count)
                    out.writeInt(slots)
                    out.writeInt(table.size)
                    out.writeInt(crc(table))
                    out.write(table)
                    out.write(payload)
                }
            }.toByteArray()
            return EncodedNotes(data, searchFilters)
        }
        private fun validReference(id: String?) = id == null || id.length in 1..128
    }
}

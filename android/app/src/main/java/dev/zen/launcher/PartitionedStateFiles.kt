package dev.zen.launcher

import android.system.Os
import android.system.OsConstants
import android.util.JsonReader
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.io.StringReader
import java.nio.channels.FileChannel
import java.util.RandomAccess
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
internal data class StateHead(
    val storageVersion: Int,
    val core: String,
    val notes: String?,
    val noteCount: Int,
    val noteBytes: Long,
    val usage: UsageCursor,
    val goalUsedMs: Map<String, Long>,
    val noteFormat: Int = 0,
    val journal: NoteJournalRef? = null
)

internal data class StoredState(
    val state: AppState,
    val head: StateHead? = null,
    val core: AppState? = null,
    val legacy: Boolean = false,
    val noteFilters: NoteSearchFilters? = null
)

internal abstract class StoredNotes(final override val size: Int) : AbstractList<PlanNote>(), RandomAccess {
    private val content = lazy { PerformanceTrace.measure("notes.load") { readAllEntries() } }
    protected abstract fun readAllEntries(): List<PlanNote>
    fun loaded() = if (content.isInitialized()) content.value else null
    fun read() = content.value
    override fun get(index: Int): PlanNote = read()[index]

    // StateFlow compares the old and new AppState upon publication. A damaged old revision
    // cannot be structurally equal to a readable replacement, even when their sizes match.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is List<*> || size != other.size) return false
        return try { read() == other } catch (_: NoteReadException) { false }
    }

    override fun hashCode(): Int = super.hashCode()
}

private class JsonStoredNotes(size: Int, private val load: () -> List<PlanNote>) : StoredNotes(size) {
    override fun readAllEntries() = load()
}

internal class NoteReadException(cause: Exception) : IOException("Cannot read the saved notes", cause)

internal fun loadedPlanningNotes(notes: List<PlanNote>): List<PlanNote>? =
    if (notes is StoredNotes) notes.loaded() else notes

internal fun readPlanningNotes(notes: List<PlanNote>): List<PlanNote> =
    if (notes is StoredNotes) notes.read() else notes

internal fun syncStateDirectory(directory: File) {
    check(directory.isDirectory)
    val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
    try { Os.fsync(fd) } finally { Os.close(fd) }
}

/** The head is the only publication point. Its immutable inputs reach disk before it can name them. */
internal class PartitionedStateFiles(directory: File) {
    private val root = directory.canonicalFile
    private val headFile = File(root, "zen-state.json")
    private val backup = File(root, "zen-state.json.bak")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    internal class Coordination { var revision = 0L }
    val lock = synchronized(locks) { locks.getOrPut(root.path) { Coordination() } }

    fun open(normalize: (AppState) -> AppState): StoredState {
        if (!headFile.exists() && !backup.exists()) {
            cleanup(null)
            return StoredState(normalize(AppState()))
        }

        // Android's legacy AtomicFile prefers its .bak. Our format never creates a .bak,
        // so a valid, published new-format head also supersedes a leftover legacy backup.
        val fromBackup = backup.exists()
        if (fromBackup && headFile.isFile) {
            val fromHead = runCatching {
                val text = headFile.readText()
                if (isPartitioned(text)) readHead(text, normalize) else null
            }.getOrNull()
            if (fromHead != null) {
                syncStateDirectory(root)
                backup.delete()
                cleanup(fromHead.head)
                return fromHead
            }
        }
        val text = (if (fromBackup) backup else headFile).readText()
        val saved = if (isPartitioned(text)) readHead(text, normalize)
            else StoredState(normalize(json.decodeFromString<AppState>(text)), legacy = true)
        if (fromBackup) {
            // Check both operations. Keep the backup bytes until their contents have been verified.
            Os.rename(backup.path, headFile.path)
            syncStateDirectory(root)
        }
        if (!saved.legacy) cleanup(saved.head)
        return saved
    }

    private fun isPartitioned(text: String): Boolean = JsonReader(StringReader(text)).use { reader ->
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "storageVersion", "core", "noteCount", "goalUsedMs" -> return@use true
                "schemaVersion" -> return@use false
                else -> reader.skipValue()
            }
        }
        false
    }

    private fun readHead(text: String, normalize: (AppState) -> AppState): StoredState {
        val head = json.decodeFromString<StateHead>(text)
        require(head.storageVersion == 1 && head.noteCount in 0..PlanningTools.MAX_NOTES && head.noteFormat in 0..2)
        require((head.noteCount == 0) == (head.notes == null))
        require((head.noteFormat == 2) == (head.journal != null))
        val journal = head.journal
        if (journal != null) {
            require(journal.id != head.notes)
            journal.validate(head.noteCount, head.noteBytes)
        }
        // Legacy JSON can use six bytes for one escaped UTF-16 unit in both bodies and IDs.
        require(if (head.notes == null) head.noteBytes == 0L else head.noteBytes in 1L..MAX_NOTE_BYTES)
        val baseCount = journal?.baseCount ?: head.noteCount
        if (head.notes != null && head.noteFormat != 0) require(head.noteBytes >= IndexedNoteFile.minimumBytes(baseCount))
        val core = json.decodeFromString<AppState>(part("core", head.core).readText())
        require(core.notes.isEmpty() && core.usage == UsageCursor() && core.goals.all { it.usedMs == 0L })
        val ids = core.goals.map { it.id }.toSet()
        require(ids.size == core.goals.size && head.goalUsedMs.all { (id, ms) -> id in ids && ms >= 0 })
        val base = normalize(core)
        val notes = head.notes?.let { id ->
            // Mapping pins this revision's inode without reading its pages. An old AppState held
            // by an export or editor can still read these exact bytes after a later commit unlinks it.
            val source = notePart(id, head.noteFormat)
            fun mapRevision() = FileInputStream(source).use { input ->
                require(input.channel.size() == head.noteBytes)
                input.channel.map(FileChannel.MapMode.READ_ONLY, 0, head.noteBytes)
            }
            val original = mapRevision()
            if (head.noteFormat != 0) {
                fun mapChanges(ref: NoteJournalRef) = FileInputStream(notePart(ref.id, 2)).use { input ->
                    // Pin only committed bytes, never a tail left by an interrupted append.
                    require(input.channel.size() >= ref.bytes)
                    input.channel.map(FileChannel.MapMode.READ_ONLY, 0, ref.bytes.toLong())
                }
                val changes = journal?.let(::mapChanges)
                return@let IndexedStoredNotes(head.noteCount) { retry ->
                    val links = NoteLinks(base)
                    val archive = IndexedNoteFile(if (retry) mapRevision() else original, baseCount, links)
                    if (journal == null) archive else JournalDirectory(archive, journal,
                        if (retry) mapChanges(journal) else requireNotNull(changes), head.noteCount, links)
                }
            }
            var retry = false
            JsonStoredNotes(head.noteCount) {
                try {
                    // A repair can atomically put corrected bytes back under the same generation.
                    val data = if (retry && source.isFile) mapRevision() else original
                    val bytes = PerformanceTrace.measure("notes.bytes") {
                        ByteArray(data.capacity()).also { data.duplicate().get(it) }
                    }
                    val text = PerformanceTrace.measure("notes.utf8") { String(bytes, Charsets.UTF_8) }
                    val rows = PerformanceTrace.measure("notes.json") { json.decodeFromString<List<PlanNote>>(text) }
                    check(rows.size == head.noteCount)
                    PerformanceTrace.measure("notes.links") { PlanningTools.migrate(base.copy(notes = rows)).notes }
                } catch (e: Exception) {
                    retry = true
                    throw NoteReadException(e)
                }
            }
        }.orEmpty()
        val state = base.copy(notes = notes, usage = head.usage,
            goals = base.goals.map { it.copy(usedMs = head.goalUsedMs[it.id] ?: 0L) })
        return StoredState(state, head, core)
    }

    fun commit(previous: StoredState, next: AppState): StoredState {
        val old = previous.head
        val core = next.copy(notes = emptyList(), usage = UsageCursor(),
            goals = next.goals.map { if (it.usedMs == 0L) it else it.copy(usedMs = 0) })
        val amounts = mutableMapOf<String, Long>()
        val ids = mutableSetOf<String>()
        for (goal in next.goals) {
            require(ids.add(goal.id) && goal.usedMs >= 0)
            if (goal.usedMs != 0L) amounts[goal.id] = goal.usedMs
        }
        val staged = mutableListOf<File>()
        var published = false
        try {
            val coreId = if (old != null && core == previous.core) old.core else {
                val id = newId()
                val file = part("core", id)
                staged += file
                replace(file, json.encodeToString(core).toByteArray(Charsets.UTF_8))
                id
            }
            var noteId = old?.notes
            var noteBytes = old?.noteBytes ?: 0L
            var noteFormat = old?.noteFormat ?: 0
            var journal = old?.journal
            var filters = previous.noteFilters
            val notes = next.notes
            // An ordinary edit must read the previous version before retiring it. A failed lazy
            // read may never turn a damaged library into an empty or partially replaced one.
            if (old == null || (notes !== previous.state.notes && readPlanningNotes(previous.state.notes) != notes)) {
                if (notes.isEmpty()) {
                    journal = null
                    noteId = null
                    noteBytes = 0L
                    noteFormat = 0
                    filters = null
                } else {
                    val oldRows = if (old == null) emptyList() else readPlanningNotes(previous.state.notes)
                    val oldFilters = filters ?: (previous.state.notes as? IndexedStoredNotes)?.savedFilters()
                    val delta = if (noteFormat == 0) null else PerformanceTrace.measure("notes.delta") {
                        NoteJournal.encode(oldRows, notes, oldFilters, old?.journal, noteBytes)
                    }
                    if (delta == null) {
                        journal = null
                        noteId = newId()
                        noteFormat = 1
                        val file = notePart(noteId, noteFormat)
                        staged += file
                        val encoded = PerformanceTrace.measure("notes.encode") { IndexedNoteFile.encode(notes, oldRows, oldFilters) }
                        noteBytes = replace(file, encoded.data)
                        filters = encoded.filters
                    } else {
                        noteFormat = 2
                        val prior = old?.journal
                        val id = prior?.id ?: newId()
                        val file = notePart(id, noteFormat)
                        if (prior == null) {
                            staged += file
                            replace(file, delta.data)
                        } else {
                            append(file, prior.bytes.toLong(), delta.data)
                        }
                        journal = NoteJournalRef(id, (prior?.bytes ?: 0) + delta.data.size,
                            prior?.baseCount ?: oldRows.size, (prior?.records ?: 0) + 1)
                        filters = delta.filters
                    }
                }
            }
            if (staged.isNotEmpty()) syncStateDirectory(root)
            val head = StateHead(1, coreId, noteId, notes.size, noteBytes, next.usage, amounts, noteFormat, journal)
            replace(headFile, json.encodeToString(head).toByteArray(Charsets.UTF_8))
            published = true
            lock.revision++
            // Keep both generations if the rename happened but the directory sync failed. Reopening
            // resolves which head is visible, and syncs it before reclaiming any old generation.
            syncStateDirectory(root)
            if (old == null) {
                if (backup.isFile) backup.delete()
                cleanup(head)
            } else {
                if (old.core != coreId) part("core", old.core).delete()
                if (old.notes != noteId) old.notes?.let { notePart(it, old.noteFormat).delete() }
                if (old.journal?.id != journal?.id) old.journal?.let { notePart(it.id, 2).delete() }
            }
            return StoredState(next, head, core, noteFilters = filters)
        } finally {
            if (!published) staged.forEach { it.delete() }
        }
    }

    private fun append(file: File, committed: Long, bytes: ByteArray) {
        check(file.isFile)
        RandomAccessFile(file, "rw").use { output ->
            check(output.length() >= committed)
            // Readers of any earlier revision have at most this prefix mapped. Its bytes
            // are immutable. Only an unpublished tail may be discarded on retry.
            if (output.length() > committed) output.setLength(committed)
            output.seek(committed)
            output.write(bytes)
            output.fd.sync()
        }
    }

    private fun replace(target: File, bytes: ByteArray): Long {
        val pending = File(target.path + ".new")
        try {
            FileOutputStream(pending).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            // AtomicFile.finishWrite only logs some sync/rename failures. A failed commit must
            // propagate to callers before an edit is published to StateFlow or acknowledged.
            Os.rename(pending.path, target.path)
            return bytes.size.toLong()
        } finally {
            if (pending.isFile) pending.delete()
        }
    }

    private fun cleanup(head: StateHead?) {
        val keep = setOf(head?.core?.let { part("core", it).name },
            head?.notes?.let { notePart(it, head.noteFormat).name }, head?.journal?.let { notePart(it.id, 2).name })
        val obsolete = root.listFiles { file ->
            file.isFile && (file.name == "zen-state.json.new" || (generationFile.matches(file.name) && file.name !in keep))
        }.orEmpty()
        if (obsolete.isNotEmpty()) {
            syncStateDirectory(root)
            obsolete.forEach { it.delete() }
        }
    }

    fun preserveUnreadableHead() {
        val source = if (backup.isFile) backup else headFile
        if (!source.isFile) return
        val copy = File(root, "zen-state-damaged-${source.lastModified()}-${source.length()}.json")
        if (!copy.exists()) runCatching { source.copyTo(copy) }
    }

    /** A validated import may replace unreadable data only after its available original files are safe. */
    fun archiveDamagedState() {
        val entries = root.listFiles { file ->
            file.isFile && (file == headFile || file == backup ||
                (generationFile.matches(file.name) && !file.name.endsWith(".new")))
        } ?: throw IOException("Cannot list the saved data")
        check(entries.isNotEmpty())
        val archive = File(root, "zen-state-damaged-${newId()}.zip")
        val pending = File(archive.path + ".new")
        try {
            FileOutputStream(pending).use { out ->
                ZipOutputStream(out).use { zip ->
                    for (entry in entries) {
                        zip.putNextEntry(ZipEntry(entry.name))
                        entry.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                    zip.finish()
                    zip.flush()
                    out.fd.sync()
                }
            }
            Os.rename(pending.path, archive.path)
            syncStateDirectory(root)
        } finally {
            if (pending.isFile) pending.delete()
        }
    }

    private fun notePart(id: String, format: Int) = part("notes", id, if (format == 0) "json" else "bin")

    private fun part(type: String, id: String, extension: String = "json"): File {
        if (!generation.matches(id)) throw IOException("Invalid state generation")
        return File(root, "zen-$type-$id.$extension")
    }

    private fun newId() = UUID.randomUUID().toString()

    private companion object {
        const val MAX_NOTE_BYTES = PlanningTools.MAX_NOTE_TOTAL * 6L + PlanningTools.MAX_NOTES * (3 * 128 * 6L + 512)
        val generation = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        val generationFile = Regex("zen-(?:core-${generation.pattern}\\.json|notes-${generation.pattern}\\.(?:json|bin))(?:\\.new)?")
        val locks = mutableMapOf<String, Coordination>()
    }
}

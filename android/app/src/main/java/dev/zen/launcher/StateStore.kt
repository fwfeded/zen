package dev.zen.launcher

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.time.ZoneId
import java.util.concurrent.FutureTask
import kotlinx.coroutines.*

class StateStore internal constructor(context: Context, directory: File) {
    constructor(context: Context) : this(context, context.filesDir)

    private val themeRoot = ThemeCards.initialize(context)
    private val files = PartitionedStateFiles(directory)
    val error = MutableStateFlow("")
    private var storageMessage: String? = null
    private var unreadable = false
    private var revision = -1L
    private var saved = PerformanceTrace.measure("state.load") {
        synchronized(files.lock) { load() ?: StoredState(PlanningTools.migrate(AppState())) }
    }
    private val mutable = MutableStateFlow(saved.state)
    val state = mutable.asStateFlow()
    internal val noteFiltersBuilt get() = synchronized(files.lock) { saved.noteFilters?.built ?: 0 }
    init { ThemeCards.sync(mutable.value.themeCards) }

    private fun normalize(loaded: AppState): AppState {
        require(loaded.schemaVersion == 1)
        require(loaded.timer.remainingMs >= 0 && loaded.timer.durationMs > 0)
        require(loaded.daily.values.all { it >= 0 })
        val cards = loaded.themeCards.filter { ThemeCards.available(it) }.distinctBy { it.id }.take(20)
        return PlanningTools.migrate(loaded.copy(themeCards = cards,
            settings = loaded.settings.copy(theme = ThemeCardFormat.migratedTheme(loaded.settings.theme, cards))))
    }

    private fun load(): StoredState? {
        val current = try {
            files.open(::normalize)
        } catch (_: Exception) {
            unreadable = true
            files.preserveUnreadableHead()
            report(tr(R.string.ui_55439cd615d9, "本地记录无法读取，已保留副本并恢复安全默认值。"))
            return null
        }
        unreadable = false
        revision = files.lock.revision
        if (!current.legacy) {
            clearStorageError()
            return current
        }
        return try {
            commit(current, current.state)
        } catch (_: Exception) {
            // The parsed legacy state remains usable. Retry migration on the next update, including a no-op.
            reportSaveFailure()
            current
        }
    }

    private fun commit(current: StoredState, next: AppState): StoredState {
        val result = PerformanceTrace.measure("state.write") { files.commit(current, next) }
        revision = files.lock.revision
        clearStorageError()
        return result
    }

    private fun report(message: String) {
        storageMessage = message
        error.value = message
    }

    private fun reportSaveFailure() {
        report(tr(R.string.ui_3ba1789e6ed9, "记录未能保存，请检查存储空间后重试。"))
    }

    private fun clearStorageError() {
        if (error.value == storageMessage) error.value = ""
        storageMessage = null
    }

    private fun publish(current: StoredState) {
        saved = current
        ThemeCards.sync(current.state.themeCards)
        mutable.value = current.state
    }

    @Synchronized fun update(transform: (AppState) -> AppState): Boolean = synchronized(files.lock) {
        if (!refresh()) return@synchronized false
        try {
            val next = transform(saved.state)
            if (!saved.legacy && saved.state == next) true else persist(next)
        } catch (_: NoteReadException) {
            report(tr(R.string.ui_7d6e6dbffa8d, "操作未完成，请重试。已有记录保留。"))
            false
        }
    }

    /** Explicit erasure can replace a damaged head that ordinary updates must leave available for recovery. */
    @Synchronized fun clear(): Boolean = synchronized(files.lock) {
        refresh()
        persist(AppState(), replaceAll = true)
    }

    @Synchronized internal fun restoreBackup(next: AppState, beforeReplace: (AppState) -> Unit): Boolean =
        synchronized(files.lock) {
            val readable = refresh()
            if (readable) check(!BackupFormat.activeWork(saved.state)) { "active-work" }
            val previous = if (!readable) null else try {
                saved.state.copy(notes = readPlanningNotes(saved.state.notes))
            } catch (_: NoteReadException) { null }
            if (previous != null) {
                beforeReplace(previous)
            } else {
                // Keep an existing, usable rollback archive. A placeholder state would overwrite
                // it with invented empty records. Preserve all available original bytes instead.
                try { files.archiveDamagedState() } catch (_: Exception) {
                    reportSaveFailure()
                    return@synchronized false
                }
            }
            // An imported backup is a self-contained snapshot. It must not depend on any
            // previous archive or retain obsolete journal records, even for a one-row diff.
            persist(next, replaceAll = true)
        }

    private fun refresh(): Boolean {
        if (!unreadable && revision == files.lock.revision) return true
        val current = load() ?: return false
        publish(current)
        return true
    }

    private fun persist(next: AppState, replaceAll: Boolean = false): Boolean {
        return try {
            val current = if (replaceAll) StoredState(next) else saved
            publish(commit(current, next))
            unreadable = false
            true
        } catch (_: Exception) {
            reportSaveFailure()
            false
        }
    }
}
class ZenApp : Application() {
    private lateinit var startupStore:FutureTask<StateStore>
    val gateway by lazy { LauncherGateway(this) }
    internal val backups by lazy { BackupController(this) }
    override fun onConfigurationChanged(newConfig:android.content.res.Configuration){
        super.onConfigurationChanged(newConfig)
        UiLanguage.refresh(this)
        perform({platform.createChannels()})
    }
    private val operations=CoroutineScope(SupervisorJob()+Dispatchers.IO.limitedParallelism(1))
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    fun perform(work:()->Unit,after:()->Unit={}){
        operations.launch{
            try{work();main.post{after()}}
            catch(_:Exception){store.error.value=tr(R.string.ui_7d6e6dbffa8d, "操作未完成，请重试。已有记录保留。")}
        }
    }
    lateinit var store: StateStore
    lateinit var platform: Platform
    override fun attachBaseContext(base:Context) {
        super.attachBaseContext(base)
        UiLanguage.initialize(this)
        // Read the persisted home state while Android initializes its startup providers.
        startupStore=FutureTask{StateStore(this)}
        Thread(startupStore,"Zen-state-load").start()
    }
    override fun onCreate() {
        super.onCreate()
        store = PerformanceTrace.measure("state.awaitStartup"){startupStore.get()}
        perform({ThemeCards.cleanUnused()})
        platform = Platform(this, store)
        PerformanceTrace.measure("startup.channels"){platform.createChannels()}
        if(store.state.value.timer.status in setOf("running","complete"))platform.settleTimer("application-start")
        if(store.state.value.usage.boot != -1){
            val boot = bootId(this)
            store.update { s -> if (s.usage.boot != -1 && s.usage.boot != boot) s.copy(
                goals = s.goals.map { it.copy(active = false) }, usage = UsageCursor(),
                monitorMessage = tr(R.string.ui_5314850768d6, "设备重启，应用目标监测已暂停。可在进行中的目标中恢复。")) else s }
        }
    }
}
fun Context.zen() = applicationContext as ZenApp
fun bootId(context: Context): Int = AndroidSettings.Global.getInt(context.contentResolver, AndroidSettings.Global.BOOT_COUNT, 0)
fun currentZone(): String = ZoneId.systemDefault().id
fun StateStore.preview(context: Context): AppState = FocusLedger.advance(state.value, SystemClock.elapsedRealtime(), System.currentTimeMillis(), bootId(context), currentZone())

package dev.zen.launcher

import android.content.Context
import java.io.InputStream
import java.io.OutputStream
import java.io.File
import android.util.AtomicFile
import android.system.Os
import java.util.UUID

internal data class RestoreResult(val language: String, val previousStateSaved: Boolean)

internal class LocalBackups(private val context:Context,private val store:StateStore,private val platform:Platform){
    private val root=File(context.cacheDir,"backups").apply{mkdirs()}
    private val previousFile=AtomicFile(File(context.filesDir,"backup-previous.zenbackup"))
    val hasPrevious get()=previousFile.baseFile.exists()||File(previousFile.baseFile.path+".bak").exists()
    private fun manifest(state:AppState)=BackupFormat.snapshot(state,UiLanguage.selected(context),System.currentTimeMillis(),BuildConfig.VERSION_NAME)
    @Synchronized fun export(output:OutputStream){BackupFormat.write(output,manifest(store.preview(context)),ThemeCards::writeArchive)}
    @Synchronized fun prepare(input:InputStream):PreparedBackup {
        val dir=File(root,"backup-${UUID.randomUUID()}").apply{check(mkdir())}
        try{
            return BackupFormat.read(input,dir).also{prepared->
                prepared.themes.values.forEach{file->val images=file.inputStream().use{ThemeCardFormat.read(it).second};ThemeCards.validateImages(images)}
            }
        }catch(e:Exception){dir.deleteRecursively();throw e}
    }
    @Synchronized fun restore(backup:PreparedBackup):RestoreResult {
        check(!BackupFormat.activeWork(store.state.value)){"active-work"}
        val staged=mutableListOf<InstalledTheme>()
        var committed=false
        var previousStateSaved=false
        try{
            backup.manifest.state.themeCards.forEach{entry->staged+=backup.themes.getValue(entry.id).inputStream().use{ThemeCards.stage(it,forRestore=true)}}
            val safe=BackupFormat.snapshot(backup.manifest.state,backup.manifest.language,backup.manifest.createdAt,backup.manifest.appVersion).state
            val next=BackupFormat.remapThemes(safe,staged)
            committed=platform.restoreSnapshot(next){current->
                var stream:java.io.FileOutputStream?=null
                try{
                    val output=previousFile.startWrite()
                    stream=output
                    // finishWrite must own the file descriptor through its fsync.
                    val target=object:java.io.FilterOutputStream(output){override fun close(){flush()}}
                    BackupFormat.write(target,manifest(current),ThemeCards::writeArchive)
                    val newFile=Os.fstat(output.fd)
                    output.fd.sync()
                    previousFile.finishWrite(output)
                    stream=null
                    val published=Os.stat(previousFile.baseFile.path)
                    check(newFile.st_dev==published.st_dev && newFile.st_ino==published.st_ino){"rollback-write"}
                    syncStateDirectory(context.filesDir)
                    previousStateSaved=true
                }catch(e:Exception){previousFile.failWrite(stream);throw e}
            }
            check(committed){"write"}
            runCatching{ThemeCards.cleanUnused()}
            return RestoreResult(backup.manifest.language,previousStateSaved)
        }finally{if(!committed)staged.forEach{ThemeCards.discard(it.id)}}
    }
    @Synchronized fun previous():PreparedBackup=previousFile.openRead().use{prepare(it)}
    @Synchronized fun dispose(backup:PreparedBackup){
        val dir=backup.directory
        require(dir.canonicalFile.parentFile==root.canonicalFile&&Regex("backup-[a-f0-9-]{36}").matches(dir.name))
        dir.deleteRecursively()
    }
    @Synchronized fun clear(){previousFile.delete();cleanTemporary()}
    @Synchronized fun cleanTemporary(){root.listFiles()?.filter{Regex("backup-[a-f0-9-]{36}").matches(it.name)}?.forEach{it.deleteRecursively()}}
}

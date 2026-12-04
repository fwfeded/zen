package dev.zen.launcher

import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class BackupUiState(
    val busy:Boolean=false,val message:Int=0,val preview:PreparedBackup?=null,
    val hasPrevious:Boolean=false,val languageToApply:String?=null
)
/** Application-owned so the document picker or an Activity recreation cannot lose a restore preview. */
internal class BackupController(private val app:ZenApp){
    private val repository=LocalBackups(app,app.store,app.platform)
    private val mutable=MutableStateFlow(BackupUiState(hasPrevious=repository.hasPrevious))
    val state=mutable.asStateFlow()
    init{app.perform({repository.cleanTemporary()})}
    @Synchronized private fun begin():Boolean {
        if(mutable.value.busy)return false
        mutable.value=mutable.value.copy(busy=true,message=0)
        return true
    }
    fun export(uri:Uri){
        if(!begin())return
        app.perform({
            val result=runCatching{
                // Build locally first; an invalid source card must not leave a partly exported file.
                val temp=File.createTempFile("zen-export-",".zip",app.cacheDir)
                try{
                    temp.outputStream().use{repository.export(it)}
                    requireNotNull(app.contentResolver.openOutputStream(uri,"wt")).use{out->temp.inputStream().use{it.copyTo(out)}}
                }finally{temp.delete()}
            }
            mutable.value=mutable.value.copy(busy=false,message=if(result.isSuccess)R.string.backup_saved else R.string.backup_export_failed)
        })
    }
    fun prepare(uri:Uri?=null){
        if(!begin())return
        app.perform({
            val previous=mutable.value.preview
            val result=runCatching{
                if(uri==null)repository.previous()
                else requireNotNull(app.contentResolver.openInputStream(uri)).use{repository.prepare(it)}
            }
            previous?.let{runCatching{repository.dispose(it)}}
            mutable.value=mutable.value.copy(busy=false,preview=result.getOrNull(),message=if(result.isSuccess)0 else R.string.backup_invalid,hasPrevious=repository.hasPrevious)
        })
    }
    fun cancel(){
        if(!begin())return
        app.perform({
            mutable.value.preview?.let{runCatching{repository.dispose(it)}}
            mutable.value=mutable.value.copy(busy=false,preview=null,message=0)
        })
    }
    fun restore(after:()->Unit={}){
        if(mutable.value.preview==null||!begin())return
        app.perform({
            val preview=mutable.value.preview!!
            val result=runCatching{repository.restore(preview)}
            val restored=result.getOrNull()
            if(restored!=null)runCatching{repository.dispose(preview)}
            mutable.value=mutable.value.copy(busy=false,preview=if(restored!=null)null else preview,
                hasPrevious=repository.hasPrevious,languageToApply=restored?.language,
                message=when {
                    restored?.previousStateSaved==true -> R.string.backup_restored
                    restored!=null -> R.string.backup_restored_damaged
                    result.exceptionOrNull()?.message=="active-work" -> R.string.backup_active
                    else -> R.string.backup_failed
                })
        },after)
    }
    fun languageApplied(){mutable.value=mutable.value.copy(languageToApply=null)}
    fun pickerFailed(){mutable.value=mutable.value.copy(message=R.string.backup_failed)}
    fun clear(){repository.clear();mutable.value=BackupUiState()}
}

package dev.zen.launcher

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable internal fun BackupPanel(a:MainActivity){
    val controller=a.zen().backups
    val ui by controller.state.collectAsState()
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){uri->uri?.let{controller.export(it)}}
    val import=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->uri?.let{controller.prepare(it)}}
    val preview=ui.preview
    PanelColumn(tr(R.string.backup_title,"备份与恢复"),a){
        if(preview==null){
            Button(onClick={runCatching{export.launch("zen-backup-${java.time.LocalDate.now()}.zip")}.onFailure{controller.pickerFailed()}},
                enabled=!ui.busy,modifier=Modifier.fillMaxWidth().testTag("backup-export")){Text(tr(R.string.backup_export,"导出备份"))}
            OutlinedButton(onClick={runCatching{import.launch(arrayOf("*/*"))}.onFailure{controller.pickerFailed()}},
                enabled=!ui.busy,modifier=Modifier.fillMaxWidth().testTag("backup-import")){Text(tr(R.string.backup_import,"恢复备份"))}
            if(ui.hasPrevious)TextButton(onClick={controller.prepare()},enabled=!ui.busy,modifier=Modifier.testTag("backup-undo")){Text(tr(R.string.backup_undo,"恢复上一个可用快照"))}
            HelpButton(tr(R.string.backup_title,"备份与恢复"),tr(R.string.plan_backup_help,"包含设置、任务、列表、笔记、专注统计、应用目标、文案修改及已导入的主题卡。"),compact=false)
        }else{
            val data=preview.manifest
            Text(tr(R.string.backup_preview,"恢复预览"),fontSize=18.sp,modifier=Modifier.testTag("backup-preview"))
            val date=remember(data.createdAt){runCatching{DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm",UiLanguage.locale()).format(Instant.ofEpochMilli(data.createdAt).atZone(ZoneId.systemDefault()))}.getOrDefault("—")}
            Text(tr(R.string.backup_date,"备份时间 %1\$s",date),fontSize=13.sp,color=MaterialTheme.colorScheme.secondary)
            Text(tr(R.string.plan_backup_counts,"%1\$d 项任务 · %2\$d 个列表 · %3\$d 篇笔记\n%4\$d 天专注记录 · %5\$d 条文案 · %6\$d 张主题卡",data.state.todos.size,data.state.planLists.size,data.state.notes.size,data.state.daily.size,data.state.quoteEdits.size,data.state.themeCards.size),fontSize=14.sp,lineHeight=26.sp)
            Text(tr(R.string.backup_replace,"将替换本机设置和记录，并为可读取的原数据保存快照。恢复后，计时、应用监测和待办悬浮提醒保持关闭。"),fontSize=13.sp)
            Row(horizontalArrangement=Arrangement.spacedBy(12.dp)){
                TextButton(onClick={controller.cancel()},enabled=!ui.busy,modifier=Modifier.weight(1f).testTag("backup-cancel")){Text(tr(R.string.ui_2cd0f3be8738,"取消"))}
                Button(onClick={a.restoreBackup()},enabled=!ui.busy,modifier=Modifier.weight(1f).testTag("backup-confirm")){Text(tr(R.string.backup_confirm,"确认恢复"))}
            }
        }
        if(ui.busy)LinearProgressIndicator(Modifier.fillMaxWidth().testTag("backup-progress"))
        if(ui.message!=0)Text(tr(ui.message,""),fontSize=13.sp,modifier=Modifier.testTag("backup-result"))
    }
}

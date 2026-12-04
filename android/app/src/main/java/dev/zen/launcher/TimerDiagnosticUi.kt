package dev.zen.launcher

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.media.AudioManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable internal fun TimerDiagnosticPanel(a:MainActivity){
    var revision by remember{mutableIntStateOf(0)}
    var details by rememberSaveable{mutableStateOf(false)}
    var testing by remember{mutableStateOf(false)}
    var tested by rememberSaveable{mutableStateOf(false)}
    val raw by produceState<String?>(null,a,a.permissionsVersion,revision){
        value=withContext(Dispatchers.IO){runCatching{TimerDiagnostics.report(a)}.getOrNull()}
    }
    val report=remember(raw){raw?.let{JSONObject(it)}}
    PanelColumn(tr(R.string.timer_diagnostics,"提醒诊断"),a){
        Column(Modifier.fillMaxWidth().testTag("diagnostic-status")){
            if(report==null) {
                TextButton(onClick={revision++}){Text(tr(R.string.diag_refresh,"刷新状态"))}
            }else{
                val enabled=report.optBoolean("notificationsAllowed")&&report.optBoolean("timerChannelEnabled")
                DiagnosticRow(tr(R.string.diag_notifications,"到点通知"),
                    if(enabled)tr(R.string.diag_allowed,"已允许")else tr(R.string.diag_disabled,"未开启")){
                    if(!report.optBoolean("notificationsAllowed"))a.requestNotification()else a.timerNotificationSettings()
                }
                val sound=when{
                    report.optInt("ringerMode")==AudioManager.RINGER_MODE_SILENT->tr(R.string.diag_silent,"静音模式 · 不响铃")
                    report.optInt("ringerMode")==AudioManager.RINGER_MODE_VIBRATE->tr(R.string.diag_vibrate_mode,"振动模式 · 不响铃")
                    report.optInt("notificationVolume")==0->tr(R.string.diag_zero_volume,"通知音量为零")
                    !report.optBoolean("soundConfigured")||report.optInt("importance")<NotificationManager.IMPORTANCE_DEFAULT->tr(R.string.diag_sound_disabled,"通知渠道未启用声音")
                    else->tr(R.string.diag_sound_configured,"渠道已配置声音")
                }
                DiagnosticRow(tr(R.string.diag_sound,"声音"),sound){a.external(Intent(android.provider.Settings.ACTION_SOUND_SETTINGS))}
                val vibrate=when{
                    report.optJSONObject("currentEnvironment")?.optBoolean("vibratorPresent")!=true->tr(R.string.diag_no_motor,"设备未报告振动器")
                    !report.optBoolean("vibrationConfigured")||report.optInt("importance")<NotificationManager.IMPORTANCE_DEFAULT->tr(R.string.diag_vibration_disabled,"通知渠道未启用振动")
                    else->tr(R.string.diag_vibration_configured,"渠道已允许振动")
                }
                DiagnosticRow(tr(R.string.diag_vibration,"振动"),vibrate){a.timerNotificationSettings()}
                DiagnosticRow(tr(R.string.ui_9727ec6c6503,"准点提醒"),
                    if(report.optBoolean("exactAllowed"))tr(R.string.diag_allowed,"已允许")else tr(R.string.diag_may_delay,"可能延迟")){
                    if(!report.optBoolean("exactAllowed"))a.exactPermission()
                }
                if(report.optInt("interruptionFilter")!=NotificationManager.INTERRUPTION_FILTER_ALL)
                    DiagnosticRow(tr(R.string.diag_dnd,"勿扰模式"),tr(R.string.diag_dnd_active,"可能抑制声音和振动")){a.external(Intent(android.provider.Settings.ACTION_SOUND_SETTINGS))}
                if(report.optBoolean("batteryRestricted"))
                    DiagnosticRow(tr(R.string.diag_background,"后台运行"),tr(R.string.diag_restricted,"系统限制中")){
                        a.external(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,android.net.Uri.parse("package:${a.packageName}")))
                    }
                Button(onClick={
                    testing=true
                    a.perform({a.zen().platform.testTimerAlert()},{testing=false;tested=true;revision++})
                },enabled=enabled&&!testing,modifier=Modifier.fillMaxWidth().padding(top=12.dp).testTag("diagnostic-test")){
                    Text(tr(R.string.timer_test_button,"测试提醒"))
                }
                if(tested)Text(tr(R.string.diag_test_requested,"测试请求已发送，请确认实际声音和振动。"),fontSize=12.sp,color=MaterialTheme.colorScheme.secondary)
            }
        }
        HelpButton(tr(R.string.timer_diagnostics,"提醒诊断"),tr(R.string.diag_help,"这里显示系统可读取的设置，不代表扬声器或振动器已实际响应。部分手机还有独立的应用级铃声、振动开关，请在禅的系统通知设置中确认。静音或振动模式下不会响铃。"),compact=false)
        TextButton(onClick={a.timerNotificationSettings()}){Text(tr(R.string.timer_alert_settings,"系统通知设置"))}
        TextButton(onClick={details=!details},modifier=Modifier.testTag("diagnostic-details")){
            Text(if(details)tr(R.string.diag_hide_details,"收起技术详情")else tr(R.string.diag_details,"技术详情"))
        }
        if(details&&raw!=null){
            TextButton(onClick={a.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Zen timer diagnostics",raw))}){
                Text(tr(R.string.timer_copy_diagnostics,"复制诊断信息"))
            }
            Text(raw.orEmpty(),fontSize=11.sp,modifier=Modifier.testTag("diagnostic-raw"))
        }
    }
}

@Composable private fun DiagnosticRow(title:String,status:String,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().clickable(onClick=onClick).heightIn(min=54.dp).padding(vertical=10.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
        Text(title,Modifier.weight(1f),fontSize=14.sp)
        Text(status,Modifier.weight(1.6f),fontSize=13.sp,color=MaterialTheme.colorScheme.secondary)
    }
}

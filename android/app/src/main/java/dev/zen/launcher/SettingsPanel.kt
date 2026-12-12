package dev.zen.launcher

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable private fun SettingsSection(title:String) {
    val colors=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(top=14.dp,bottom=5.dp),verticalAlignment=Alignment.CenterVertically){
        Text(title,Modifier.semantics{heading()},fontSize=13.sp,fontWeight=FontWeight.Medium,color=colors.primary)
        HorizontalDivider(Modifier.padding(start=12.dp).weight(1f),color=colors.outlineVariant)
    }
}

@Composable private fun SettingsLink(label:String,value:String="",spokenValue:String=value,onClick:()->Unit) {
    val colors=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(role=Role.Button,onClick=onClick)
        .heightIn(min=52.dp).padding(vertical=7.dp),verticalAlignment=Alignment.CenterVertically){
        Row(Modifier.weight(1f),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
            Text(label,if(value.isEmpty())Modifier else Modifier.weight(1.12f,fill=false),
                fontSize=15.sp,lineHeight=21.sp)
            if(value.isNotEmpty()) {
                Text(value,Modifier.weight(1f,fill=false).padding(start=4.dp)
                    .then(if(spokenValue==value)Modifier else Modifier.clearAndSetSemantics{contentDescription=spokenValue}),
                    color=colors.secondary,fontSize=13.sp,lineHeight=18.sp,textAlign=TextAlign.End,
                    maxLines=2,overflow=TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(6.dp))
        LineIcon("next",colors.secondary.copy(alpha=.7f))
    }
}

@Composable internal fun SettingsPanel(a:MainActivity,s:AppState) {
    val config=s.settings
    LazyPanel(tr(R.string.ui_df3d58c7d84b,"设置"),a,spacing=0.dp){
        item("home"){
            Column {
                SettingsLink(tr(R.string.ui_b5d4ccb3e850,"桌面与退出")){a.showHomeRecovery()}
                SettingsLink(tr(R.string.ui_02f0668b446f,"首页应用")){a.panel="favorites"}
            }
        }
        item("focus"){
            Column {
                SettingsSection(tr(R.string.settings_group_focus,"专注与提醒"))
                val work=durationSecondsText(config.focusDurationSeconds)
                val rest=durationSecondsText(config.restDurationSeconds)
                SettingsLink(tr(R.string.ui_9a86da03a656,"专注计时"),"$work / $rest",
                    tr(R.string.ui_b0689bd31d09,"%1\$s 专注 / %2\$s 休息",work,rest)){a.panel="timer"}
                SettingsLink(tr(R.string.ui_305471d2e26d,"专注统计")){a.panel="calendar"}
                SettingsLink(tr(R.string.ui_1832287c33c0,"应用提醒")){a.panel="reminder-settings"}
                SettingsLink(tr(R.string.ui_8ff968dd2fd6,"重点通知")){a.panel="notifications"}
            }
        }
        item("appearance"){
            Column {
                SettingsSection(tr(R.string.settings_group_appearance,"外观"))
                SettingsLink(tr(R.string.ui_788db1cfec2a,"主题"),themes[config.theme].orEmpty()){a.panel="themes"}
                SettingsLink(tr(R.string.ui_4d947325473f,"天气"),s.weather.city?.let(::cityDisplayName).orEmpty()){a.panel="weather"}
                SettingsLink(tr(R.string.ui_b0d7729ed342,"文案设置")){a.panel="preferences"}
                val language=remember(a){UiLanguage.selectionLabel(a)}
                SettingsLink(tr(R.string.ui_127527c89c51,"语言 / Language"),language){a.panel="language"}
            }
        }
        item("system"){
            Column {
                SettingsSection(tr(R.string.settings_group_system,"系统与数据"))
                ToggleRow(tr(R.string.energy_saving,"省电模式"),config.energySaving,
                    help=tr(R.string.energy_saving_detail,"暂停背景动画，自动定位间隔改为 15 分钟。计时与提醒照常；也会跟随系统省电模式。")){
                    enabled->a.editState{it.copy(settings=it.settings.copy(energySaving=enabled))}
                }
                SettingsLink(tr(R.string.ui_27c47c1d0630,"权限与数据")){a.panel="permissions"}
                SettingsLink(tr(R.string.backup_title,"备份与恢复")){a.panel="backup"}
                val updates by a.appUpdates.state.collectAsState()
                val version=updates.release?.let{tr(R.string.ui_0711e635bd8d,"新版本 %1\$s",it.versionName)}?:BuildConfig.VERSION_NAME
                SettingsLink(tr(R.string.ui_42e40f432b6d,"版本更新"),version){a.panel="updates"}
            }
        }
    }
}

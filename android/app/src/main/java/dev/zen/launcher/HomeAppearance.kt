@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package dev.zen.launcher

import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

internal fun homeWeatherCaption(weather:Weather,now:Long):String {
    val city=weather.city ?: return tr(R.string.ui_0e48706073f3,"开启所在地天气")
    val name=if(city.hasDisplayName())city.name else tr(R.string.home_weather_local,"当地")
    if(!WeatherRules.usable(weather,now))return tr(R.string.ui_efda4ae708c1,"%1\$s · 天气待更新",name)
    val condition=weatherNames.getValue(WeatherRules.category(weather.code,weather.wind))
    val caption=tr(R.string.home_weather_current,"%1\$s %2\$s %3\$d°",name,condition,requireNotNull(weather.temp).toInt())
    if(!WeatherRules.stale(weather,now))return caption
    val zone=ZoneId.systemDefault()
    val observed=Instant.ofEpochMilli(weather.dataAt).atZone(zone)
    val sameDay=observed.toLocalDate()==Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val stamp=observed.format(DateTimeFormatter.ofPattern(if(sameDay)"HH:mm" else "M/d HH:mm",UiLanguage.locale()))
    return tr(R.string.home_weather_updated,"%1\$s · %2\$s 更新",caption,stamp)
}

/** On imported paintings, keep the soft reading light local to the actual text. */
internal fun Modifier.homeReadingVeil(paper:Color?):Modifier {
    if(paper==null)return this
    return drawWithCache {
        val radius=(size.width/2+8.dp.toPx()).coerceAtLeast(1f)
        val verticalRadius=(size.height/2+6.dp.toPx()).coerceAtLeast(1f)
        val midpoint=Offset(size.width/2,size.height/2)
        val brush=Brush.radialGradient(0f to paper.copy(alpha=.90f),.66f to paper.copy(alpha=.78f),
            1f to paper.copy(alpha=0f),center=midpoint,radius=radius*1.32f)
        onDrawBehind {
            scale(1f,verticalRadius/radius,pivot=center){drawCircle(brush,radius*1.32f,center)}
        }
    }
}

/** Measured as two groups so extra lines consume the gap before pushing controls offscreen.
 * The same dock height is reserved in both states. On short screens the parent can scroll. */
@Composable internal fun HomeBands(height:Dp, margin:Dp, readingCard:Boolean,
                                  clock:@Composable ()->Unit, focus:@Composable ()->Unit) {
    Layout(content={
        Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center){clock()}
        Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center){focus()}
    },modifier=Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=margin)) { items,c ->
        val clockGroup=items[0].measure(c.copy(minHeight=0))
        val focusGroup=items[1].measure(c.copy(minHeight=0))
        val gap=12.dp.roundToPx()
        val h=maxOf(height.roundToPx(),clockGroup.height+focusGroup.height+gap)
        val y1=(h*.25f-clockGroup.height/2f).toInt().coerceIn(0,h-clockGroup.height-gap-focusGroup.height)
        val y2=(h*(if(readingCard).73f else .84f)-focusGroup.height/2f).toInt()
            .coerceIn(y1+clockGroup.height+gap,h-focusGroup.height)
        layout(c.maxWidth,h) {
            clockGroup.placeRelative(0,y1)
            focusGroup.placeRelative(0,y2)
        }
    }
}

@Composable internal fun HomeTimeWeather(date:ZonedDateTime,weather:String,p:Palette,
                                        readingPaper:Color?,available:Dp,openWeather:()->Unit) {
    val locale=UiLanguage.locale()
    val clockFormat=remember(locale){DateTimeFormatter.ofPattern("HH:mm",locale)}
    val dateFormat=remember(locale){
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale,"MMMEd"),locale)
    }
    val metadata=date.format(dateFormat)+"  ·  "+weather
    val horizontal=Alignment.CenterHorizontally
    val clockSize=minOf((available.value*.222f).coerceIn(46f,70f),
        with(LocalDensity.current){(available*.27f).toSp().value}).sp
    Column(Modifier.fillMaxWidth(),horizontalAlignment=horizontal) {
        Column(Modifier.widthIn(max=available).homeReadingVeil(readingPaper),horizontalAlignment=horizontal) {
            Text(date.format(clockFormat),Modifier.testTag("home-clock"),color=p.ink,
                style=MaterialTheme.typography.displayLarge.copy(fontSize=clockSize,lineHeight=clockSize*1.1f,
                    fontWeight=FontWeight.ExtraLight,letterSpacing=clockSize*-.062f,fontFeatureSettings="tnum"),
                maxLines=1,softWrap=false)
            Box(Modifier.testTag("home-weather").clickable(role=Role.Button,
                onClickLabel=tr(R.string.ui_4d947325473f,"天气"),onClick=openWeather).heightIn(min=48.dp)
                .padding(top=3.dp)){
                Text(metadata,color=p.muted,fontSize=14.sp,lineHeight=21.sp,letterSpacing=0.sp,
                    fontWeight=FontWeight.Medium,textAlign=TextAlign.Center)
            }
        }
    }
}

@Composable internal fun HomeFocusControls(t:Timer,focusSeconds:Int,theme:String,dark:Boolean,p:Palette,
                                          busy:Boolean,onToggle:()->Unit,openTimer:()->Unit,endTimer:()->Unit) {
    val label=when(t.status){
        "running"->tr(R.string.ui_971f2f448772,"暂停计时")
        "paused"->tr(R.string.ui_c39c7232d41f,"继续计时")
        "complete"->if(t.mode=="focus")tr(R.string.ui_7d4beb773506,"开始休息") else tr(R.string.ui_033df8fb6e36,"开始专注")
        else->tr(R.string.ui_033df8fb6e36,"开始专注")
    }
    val remaining=if(t.status=="idle")focusSeconds.toLong() else (t.remainingMs+999)/1000
    val duration=countdownText(remaining)
    val adjust=tr(R.string.ui_657d4c376afd,"调整时长")
    val actionStyle=MaterialTheme.typography.labelLarge.copy(fontSize=15.sp,lineHeight=21.sp,letterSpacing=0.sp,fontWeight=FontWeight.SemiBold)
    val timeStyle=MaterialTheme.typography.bodyLarge.copy(fontSize=19.sp,lineHeight=24.sp,letterSpacing=0.sp,fontFeatureSettings="tnum")
    val action:@Composable ()->Unit={
        Row(Modifier.testTag("focus-glyph").combinedClickable(enabled=!busy,role=Role.Button,onClick=onToggle,
            onLongClick=openTimer,onLongClickLabel=tr(R.string.ui_364c615ec875,"设置时长"))
            .semantics {contentDescription=label}.heightIn(min=48.dp)
            .padding(horizontal=5.dp),horizontalArrangement=Arrangement.spacedBy(3.dp),verticalAlignment=Alignment.CenterVertically) {
            HomeTimerMotif(theme,dark,p.ink,Modifier.size(width=23.dp,height=29.dp))
            Text(label,style=actionStyle,color=p.ink,textAlign=TextAlign.Center)
        }
    }
    val timeButton:@Composable ()->Unit={
        Row(Modifier.testTag("focus-duration").clickable(role=Role.Button,onClick=openTimer)
            .semantics {contentDescription=adjust;stateDescription=duration}.heightIn(min=48.dp).padding(horizontal=8.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(2.dp)){
            Text(duration,style=timeStyle,color=p.ink,maxLines=1,softWrap=false)
            Canvas(Modifier.size(13.dp)){
                val middle=Offset(size.width*.64f,size.height*.5f)
                drawLine(p.ink,Offset(size.width*.38f,size.height*.24f),middle,1.35.dp.toPx())
                drawLine(p.ink,middle,Offset(size.width*.38f,size.height*.76f),1.35.dp.toPx())
            }
        }
    }
    val progress=if(t.status=="idle"||t.durationMs<=0)0f else (1f-t.remainingMs.toFloat()/t.durationMs).coerceIn(0f,1f)
    // Use the buttons' measured size to choose a row or a stack in the same layout pass.
    Layout(modifier=Modifier.fillMaxWidth().testTag("home-focus-controls"),content={
        action()
        timeButton()
        Canvas(Modifier.size(1.dp,16.dp)){drawRect(p.ink.copy(alpha=.28f))}
        HomeProgressLine(progress,p.muted,true)
        HomeProgressLine(progress,p.muted,false)
    }){measurables,constraints->
        val loose=constraints.copy(minWidth=0,minHeight=0)
        val start=measurables[0].measure(loose)
        val duration=measurables[1].measure(loose)
        val divider=measurables[2].measure(loose)
        val rowWidth=start.width+divider.width+duration.width
        val width=constraints.maxWidth
        if(rowWidth>width){
            layout(width,start.height+duration.height){
                start.placeRelative((width-start.width)/2,0)
                duration.placeRelative((width-duration.width)/2,start.height)
            }
        }else{
            val lineWidth=minOf((width-rowWidth)/2,16.dp.roundToPx())
            val lineConstraints=loose.copy(minWidth=lineWidth,maxWidth=lineWidth)
            val left=measurables[3].measure(lineConstraints)
            val right=measurables[4].measure(lineConstraints)
            val height=maxOf(start.height,duration.height,divider.height,left.height,right.height)
            layout(width,height){
                var x=(width-rowWidth-left.width-right.width)/2
                for(item in listOf(left,start,divider,duration,right)){
                    item.placeRelative(x,(height-item.height)/2)
                    x+=item.width
                }
            }
        }
    }
    if(t.status!="idle"){
        val status=when(t.status){
            "running"->if(t.mode=="focus")tr(R.string.ui_1dca27a69ae1,"专注中") else tr(R.string.home_on_break,"休息中")
            "paused"->tr(R.string.ui_eb0c326b60ae,"已暂停")
            else->if(t.mode=="focus")tr(R.string.ui_66ee968257ec,"专注完成") else tr(R.string.ui_91dcd1703b98,"休息结束")
        }
        Row(horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
            Text(status,color=p.muted,fontSize=13.sp)
            TextButton(onClick=endTimer){Text(tr(R.string.ui_c7b24e7997e9,"结束"),fontSize=13.sp,color=p.ink)}
        }
    }
}

@Composable private fun HomeProgressLine(progress:Float,color:Color,pointsLeft:Boolean) {
    Canvas(Modifier.height(1.dp)){
        val start=if(pointsLeft)size.width else 0f
        val end=size.width-start
        drawLine(color.copy(alpha=.38f),Offset(start,center.y),Offset(end,center.y),size.height)
        if(progress>0f)drawLine(color,Offset(start,center.y),Offset(start+(end-start)*progress,center.y),size.height)
    }
}

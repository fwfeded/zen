package dev.zen.launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import java.time.*
import kotlin.math.roundToInt

/** Keep the detail row and its highlight inside the period currently on screen. */
internal fun statisticsSelectionForPeriod(anchor:LocalDate,selected:LocalDate,today:LocalDate,monthly:Boolean):LocalDate {
    val days=DailyTools.periodDays(anchor,monthly)
    return when {
        selected in days -> selected
        today in days -> today
        else -> days.first()
    }
}

private val weekdayNames=listOf(
    R.string.ui_51a75f4634df to "一",R.string.ui_084b42f6e95e to "二",R.string.ui_a4c3313deb18 to "三",
    R.string.ui_754a9d5828d5 to "四",R.string.ui_c9b87f516a38 to "五",R.string.ui_de07b5383874 to "六",R.string.ui_85217f7aff77 to "日"
)
private fun weekdayLabel(day:DayOfWeek):String{
    val (resource,fallback)=weekdayNames[day.ordinal]
    return tr(resource,fallback)
}

private enum class StatsView(val tag:String,val label:Int,val fallback:String) {
    Week("stats-week",R.string.stats_week_chart,"周柱图"),
    Month("stats-bars",R.string.stats_month_chart,"月柱图"),
    Calendar("stats-calendar",R.string.ui_a00f295cfbb0,"日历")
}

private fun LocalDate.shortDate()="$monthValue.$dayOfMonth"
private fun dayDescription(day:LocalDate,today:LocalDate,ms:Long):String {
    val label=if(day>today)tr(R.string.ui_16cbfc8b379d,"未到") else durationText(ms)
    return if(day==today)tr(R.string.plan_today,"今天")+" · $day · $label" else "$day · $label"
}

@Composable fun FocusStatistics(a:MainActivity,s:AppState,now:Long) {
    val today=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
    var view by rememberSaveable { mutableStateOf(StatsView.Week) }
    // No explicit selection means "today", including when midnight passes while the sheet stays open.
    var chosen by rememberSaveable { mutableStateOf<Long?>(null) }
    val selected=chosen?.let(LocalDate::ofEpochDay)?.takeIf{it<=today}?:today
    val monthly=view!=StatsView.Week
    val start=if(monthly)selected.withDayOfMonth(1) else selected.minusDays(selected.dayOfWeek.value-1L)
    val days=remember(start,monthly){DailyTools.periodDays(start,monthly)}
    val entries=remember(days,today,s.daily){days.map{if(it>today)0L else s.daily[it.toString()]?:0L}}
    val next=days.last().plusDays(1)
    val colors=MaterialTheme.colorScheme
    fun select(day:LocalDate){if(day<=today)chosen=day.takeUnless{it==today}?.toEpochDay()}
    fun move(target:LocalDate){select(statisticsSelectionForPeriod(target,selected,today,monthly))}
    fun dateLabel(day:LocalDate)=if(day.year==today.year&&days.first().year==days.last().year)
        day.shortDate() else day.year.toString()+"."+day.shortDate()

    // The same frame accommodates a six-row calendar. Only the middle viewport scrolls.
    Column(Modifier.fillMaxWidth().height(556.dp)) {
        PanelHeader(tr(R.string.ui_305471d2e26d,"专注统计"),a,
            help=tr(R.string.ui_69d0df4976e3,"仅统计实际专注时长。暂停、休息与应用目标用时不计入。"))
        StatisticsTabs(view){view=it}
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            DateArrow(false,if(monthly)tr(R.string.ui_692c48b73e2d,"上月") else tr(R.string.ui_0cf8b14f4651,"上周")){
                move(start.minusDays(1))
            }
            val period=if(monthly)tr(R.string.ui_815eb0065b43,"%1\$s 年 %2\$s 月",start.year,start.monthValue)
                else dateLabel(start)+" — "+dateLabel(days.last())
            Text(period,Modifier.weight(1f).testTag("stats-period"),color=colors.secondary,
                textAlign=TextAlign.Center,fontSize=14.sp,lineHeight=19.sp)
            DateArrow(true,if(monthly)tr(R.string.ui_4d5a52448a39,"下月") else tr(R.string.ui_7f5fab4d966e,"下周"),next<=today){
                move(next)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)){
            val textHeight=with(LocalDensity.current){16.sp.toDp()}
            val totalHeight=with(LocalDensity.current){43.sp.toDp()}+14.dp
            val plotHeight=(maxHeight-totalHeight-textHeight*1.5f-32.dp).coerceIn(76.dp,228.dp)
            val useDayList=maxWidth<182.dp*LocalDensity.current.fontScale
            val scroll=key(view,start){rememberScrollState()}
            Column(Modifier.fillMaxWidth().verticalScroll(scroll),horizontalAlignment=Alignment.CenterHorizontally){
                PeriodTotal(entries.sum())
                if(view==StatsView.Calendar) {
                    FocusMonth(days,entries,today,selected,s.settings.theme,useDayList,::select)
                } else {
                    FocusBars(days,entries,today,selected,s.settings.theme,plotHeight,::select)
                }
                if(s.recoveryNote.isNotEmpty())Text(s.recoveryNote,fontSize=12.sp,color=colors.secondary)
            }
        }
        HorizontalDivider(color=colors.outlineVariant)
        SelectedDay(days,selected,today,entries[days.indexOf(selected)],view==StatsView.Month,::select)
    }
}

@Composable private fun StatisticsTabs(current:StatsView,onSelect:(StatsView)->Unit) {
    val c=MaterialTheme.colorScheme
    val pill=RoundedCornerShape(50)
    Row(Modifier.fillMaxWidth().padding(vertical=4.dp).background(c.surfaceVariant,pill)
        .padding(3.dp).selectableGroup(),verticalAlignment=Alignment.CenterVertically){
        StatsView.entries.forEach { view->
            val selected=current==view
            Box(Modifier.weight(1f).background(if(selected)c.surface else Color.Transparent,pill)
                .selectable(selected,interactionSource=null,indication=null,role=Role.Tab,onClick={onSelect(view)})
                .heightIn(min=44.dp).padding(horizontal=3.dp,vertical=5.dp).testTag(view.tag),
                contentAlignment=Alignment.Center){
                Text(tr(view.label,view.fallback),fontSize=14.sp,lineHeight=18.sp,textAlign=TextAlign.Center,
                    color=if(selected)c.onSurface else c.secondary,fontWeight=if(selected)FontWeight.Medium else FontWeight.Normal)
            }
        }
    }
}

@Composable private fun DateArrow(forward:Boolean,label:String,enabled:Boolean=true,onClick:()->Unit) {
    val c=MaterialTheme.colorScheme.secondary
    IconButton(onClick=onClick,enabled=enabled,modifier=Modifier.semantics{contentDescription=label}){
        LineIcon(if(forward)"next" else "back",if(enabled)c else c.copy(alpha=.32f))
    }
}

@Composable private fun SelectedDay(days:List<LocalDate>,day:LocalDate,today:LocalDate,ms:Long,
                                    fineControl:Boolean,onSelect:(LocalDate)->Unit) {
    val c=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min=52.dp),verticalAlignment=Alignment.CenterVertically) {
        if(fineControl)DateArrow(false,tr(R.string.ui_8b0f9494ec48,"前一天"),day>days.first()){onSelect(day.minusDays(1))}
        // Month and year are already in the heading. At large type, reserve space for the duration.
        val date=if(fineControl && LocalDensity.current.fontScale>1.1f)day.dayOfMonth.toString() else day.shortDate()
        Text(date,Modifier.clearAndSetSemantics{contentDescription=day.toString()},color=c.onSurface,fontSize=14.sp)
        if(fineControl)DateArrow(true,tr(R.string.ui_af19ac0d4d33,"后一天"),day<days.last()&&day<today){onSelect(day.plusDays(1))}
        if(day!=today)TextButton(onClick={onSelect(today)},modifier=Modifier.testTag("stats-today"),
            contentPadding=PaddingValues(horizontal=4.dp)){
            Text(tr(R.string.plan_today,"今天"),fontSize=13.sp)
        }
        Text(DailyTools.compact(ms),
            Modifier.weight(1f).testTag("selected-day-total"),fontSize=15.sp,textAlign=TextAlign.End,
            fontWeight=FontWeight.Medium,color=c.onSurface)
    }
}

@Composable private fun PeriodTotal(total:Long) {
    val c=MaterialTheme.colorScheme
    val formatted=remember(total,c.secondary){
        val duration=DailyTools.compact(total)
        val unit=SpanStyle(fontSize=17.sp,color=c.secondary)
        buildAnnotatedString {
            append(duration)
            val hours=duration.indexOf('h')
            if(hours>=0)addStyle(unit,hours,hours+1)
            if(duration.endsWith("min"))addStyle(unit,duration.length-3,duration.length)
        }
    }
    Text(formatted,Modifier.testTag("period-total").padding(bottom=14.dp),fontSize=34.sp,
        lineHeight=43.sp,fontWeight=FontWeight.Light,textAlign=TextAlign.Center)
}

@Composable private fun FocusBars(days:List<LocalDate>,entries:List<Long>,today:LocalDate,selected:LocalDate,
                                  theme:String,plotHeight:Dp,onSelect:(LocalDate)->Unit) {
    val c=MaterialTheme.colorScheme
    val monthly=days.size>7
    val top=chartCeilingMinutes(entries.maxOrNull()?:0L)
    val index=days.indexOf(selected)
    val lastIndex=days.indexOfLast{it<=today}.coerceAtLeast(0)
    val selectedColor=c.primary
    val radius=when(ThemeCards.base(theme)){"paper"->2.dp;"forest"->5.dp;"dusk"->6.dp;else->9.dp}
    val textHeight=with(LocalDensity.current){16.sp.toDp()}
    val choose by rememberUpdatedState(onSelect)
    val label=dayDescription(selected,today,entries[index])
    val monthlyInput=if(monthly)Modifier
        .pointerInput(days){detectTapGestures{choose(days[chartIndexAt(it.x,size.width.toFloat(),days.size)])}}
        .pointerInput(days){
            fun selectAt(x:Float)=choose(days[chartIndexAt(x,size.width.toFloat(),days.size)])
            detectHorizontalDragGestures(onDragStart={selectAt(it.x)}){change,_->selectAt(change.position.x)}
        }
        .semantics{
            contentDescription=label
            if(lastIndex>0){
                progressBarRangeInfo=ProgressBarRangeInfo((index+1).toFloat(),1f..(lastIndex+1).toFloat(),lastIndex-1)
                setProgress{value->
                    val target=value.coerceIn(1f,(lastIndex+1).toFloat()).roundToInt()-1
                    if(target!=index)choose(days[target])
                    target!=index
                }
            }
        } else Modifier
    Row(Modifier.fillMaxWidth().testTag("focus-chart").padding(top=4.dp)){
        Box(Modifier.width(with(LocalDensity.current){36.sp.toDp()}).height(plotHeight+textHeight*1.5f+8.dp)) {
            repeat(4){i->
                Text((top/3*(3-i)).toString(),Modifier.offset(y=plotHeight*i/3).testTag("stats-axis-$i"),
                    fontSize=11.sp,lineHeight=16.sp,color=c.secondary)
            }
            Text("min",Modifier.offset(y=plotHeight+textHeight/2+8.dp),fontSize=11.sp,lineHeight=16.sp,color=c.secondary)
        }
        Box(Modifier.weight(1f).padding(top=textHeight/2)){
            Canvas(Modifier.fillMaxWidth().height(plotHeight).testTag("stats-plot").then(monthlyInput)){
                val dash=PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(),5.dp.toPx()))
                for(i in 0..3){
                    val y=size.height*i/3
                    drawLine(c.outlineVariant.copy(alpha=.42f),Offset(0f,y),Offset(size.width,y),
                        strokeWidth=1f,pathEffect=if(i==3)null else dash)
                }
                val cell=size.width/days.size
                val width=if(monthly)cell*.63f else minOf(cell*.44f,18.dp.toPx())
                val roundness=minOf(width/2,radius.toPx())
                val maxMs=top*60_000f
                entries.forEachIndexed { i,ms->
                    val center=(i+.5f)*cell
                    val active=i==index
                    if(active)drawRoundRect(selectedColor.copy(alpha=.07f),
                        Offset(center-cell*.45f,0f),Size(cell*.9f,size.height),CornerRadius(roundness))
                    if(ms>0) {
                        val h=(size.height*ms/maxMs).coerceIn(2.dp.toPx(),size.height)
                        val y=size.height-h
                        val fill=Brush.verticalGradient(listOf(selectedColor.copy(alpha=if(active).98f else .61f),
                            selectedColor.copy(alpha=if(active).65f else .30f)),startY=y,endY=size.height)
                        drawRoundRect(fill,Offset(center-width/2,y),Size(width,h),
                            CornerRadius(minOf(roundness,h/2)))
                    }else{
                        drawCircle(if(active)selectedColor else c.secondary.copy(alpha=if(days[i]>today).22f else .48f),
                            minOf(width/2,if(active)2.5.dp.toPx() else 1.65.dp.toPx()),Offset(center,size.height-2.dp.toPx()))
                    }
                }
            }
            if(monthly){
                Row(Modifier.fillMaxWidth().padding(top=plotHeight+8.dp),horizontalArrangement=Arrangement.SpaceBetween) {
                    listOf(1,days.size/4+1,days.size/2+1,days.size*3/4+1,days.size).forEach {
                        Text(it.toString(),fontSize=11.sp,lineHeight=16.sp,color=c.secondary)
                    }
                }
            }else{
                Row(Modifier.fillMaxWidth().selectableGroup()) {
                    days.forEachIndexed{i,day->
                        val active=day==selected
                        val description=dayDescription(day,today,entries[i])
                        Box(Modifier.weight(1f).selectable(active,enabled=day<=today,onClick={onSelect(day)})
                            .semantics{contentDescription=description}.padding(top=plotHeight+8.dp),
                            contentAlignment=Alignment.Center) {
                            Text(weekdayLabel(day.dayOfWeek),fontSize=11.sp,lineHeight=16.sp,
                                fontWeight=if(active)FontWeight.Medium else FontWeight.Normal,
                                color=when{active->c.primary;day>today->c.secondary.copy(alpha=.58f);else->c.secondary})
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun FocusMonth(days:List<LocalDate>,entries:List<Long>,today:LocalDate,selected:LocalDate,
                                   theme:String,list:Boolean,onSelect:(LocalDate)->Unit){
    val c=MaterialTheme.colorScheme
    val shape=RoundedCornerShape(if(ThemeCards.base(theme)=="paper")5.dp else 14.dp)
    // The entire month fits in a handful of styles. Resolve them once for this
    // composition rather than resolving Material defaults in all 28–31 cells.
    val text=LocalTextStyle.current
    val normal=remember(text,c.onSurface){text.copy(textAlign=TextAlign.Center,fontSize=13.sp,
        lineHeight=18.sp,fontWeight=FontWeight.Normal,color=c.onSurface)}
    val chosen=remember(normal){normal.copy(fontWeight=FontWeight.Medium)}
    val future=remember(normal,c.secondary){normal.copy(color=c.secondary.copy(alpha=.58f))}
    val weekday=remember(text,c.secondary){text.copy(textAlign=TextAlign.Center,fontSize=11.sp,
        lineHeight=16.sp,color=c.secondary)}
    val density=LocalDensity.current
    // A grid cell contains only an ASCII day number. Use shared paints for those fixed
    // glyphs. Keep full Compose text layout for translated headings and the large-type list.
    val digits=remember(density,c.onSurface,c.secondary){
        fun paint(color:Color,medium:Boolean=false)=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{
            textAlign=android.graphics.Paint.Align.CENTER
            textSize=with(density){13.sp.toPx()}
            typeface=android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT,if(medium)500 else 400,false)
            this.color=color.toArgb()
        }
        arrayOf(paint(c.onSurface),paint(c.onSurface,true),paint(c.secondary.copy(alpha=.58f)))
    }
    Box(Modifier.fillMaxWidth()){
        @Composable fun Day(index:Int,modifier:Modifier){
            val day=days[index]
            val ms=entries[index]
            val active=day==selected
            val outline=when{
                active->Modifier.border(1.5.dp,c.primary,shape)
                day==today->Modifier.border(1.dp,c.primary.copy(alpha=.5f),shape)
                else->Modifier
            }
            val reveal=if(active){
                val requester=remember{BringIntoViewRequester()}
                LaunchedEffect(day,list){requester.bringIntoView()}
                Modifier.bringIntoViewRequester(requester)
            }else Modifier
            val label=if(list)day.shortDate()+" · "+if(day>today)tr(R.string.ui_16cbfc8b379d,"未到")else DailyTools.compact(ms)
                else day.dayOfMonth.toString()
            val tint=if(ms>0)Modifier.background(c.primary.copy(alpha=calendarDayTint(ms)),shape)else Modifier
            val cell=modifier.then(reveal).heightIn(min=44.dp).padding(2.dp).then(tint).then(outline)
                .selectable(active,enabled=day<=today,onClick={onSelect(day)}).testTag("day-$day")
                .semantics{
                    contentDescription=dayDescription(day,today,ms)
                    if(!list)this.text=AnnotatedString(label)
                }.padding(vertical=5.dp)
            if(list)BasicText(label,cell.wrapContentHeight(),style=when{active->chosen;day>today->future;else->normal})
            else {
                val paint=digits[when{active->1;day>today->2;else->0}]
                Canvas(cell.height(with(density){18.sp.toDp()})){
                    drawContext.canvas.nativeCanvas.drawText(label,center.x,center.y-(paint.ascent()+paint.descent())/2f,paint)
                }
            }
        }
        Column(Modifier.selectableGroup()){
            if(list)days.indices.forEach{Day(it,Modifier.fillMaxWidth())}
            else{
                Row(Modifier.padding(bottom=4.dp)){
                    DayOfWeek.values().forEach{
                        BasicText(weekdayLabel(it),Modifier.weight(1f),style=weekday)
                    }
                }
                val offset=days.first().dayOfWeek.value-1
                repeat((offset+days.size+6)/7){r->
                    Row{
                        repeat(7){col->
                            val index=r*7+col-offset
                            if(index in days.indices)Day(index,Modifier.weight(1f))
                            else Spacer(Modifier.weight(1f).height(44.dp))
                        }
                    }
                }
            }
        }
    }
}

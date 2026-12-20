package dev.zen.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

private val washes=listOf(Color(0xff599492),Color(0xffc18b4d),Color(0xff7f9966),Color(0xff9386af),Color(0xffc57d72))
private val sketches=listOf(
    "M2 27Q12 16 24 20T47 18T58 21M4 31H23M29 31H55M14 35H37M22 26Q31 21 40 26M30 24L32 16L35 19",
    "M7 8Q22 4 30 11Q39 4 53 8V31Q41 27 30 33Q18 27 7 31ZM30 11V33M35 16Q40 12 47 13M12 16L23 18M14 21L24 23M43 5V18L46 15L49 17V5",
    "M3 30Q12 21 20 18T31 12Q43 16 55 30M1 34Q23 26 40 32M42 24L48 9L54 24ZM48 11V29M8 24L12 12L16 20M12 17V26",
    "M14 30H42M17 25L21 16L38 3L42 7L26 23L17 25L24 18M32 10L37 15M7 33Q12 29 24 34M37 23H52M45 17H53",
    "M13 18H43Q43 32 28 32T13 18ZM44 20Q56 18 52 24T41 27M9 34H50M23 4Q20 8 23 11T23 16M32 2Q28 5 32 9T32 14"
).map { lazy { PathParser().parsePathString(it).toPath() } }

internal data class PaperStyle(val fill:Color,val edge:Color,val ink:Color,val detail:Color,val motif:Int)
internal class PaperSet(surface:Color,private val foreground:Color,accent:Color,lists:List<PlanList>){
    private val dark=surface.luminance()<.4f
    private val paper=if(dark)lerp(surface,Color.White,.03f) else lerp(surface,Color(0xfffffdf7),.62f)
    private fun card(color:Color,index:Int)=PaperStyle(
        lerp(paper,color,if(dark).21f else .14f),
        lerp(paper,color,if(dark).38f else .32f),
        lerp(foreground,color,if(dark).25f else .16f),
        lerp(foreground,color,if(dark).35f else .36f),index)
    val plain=card(accent,0)
    val byId=lists.mapIndexed { i,list ->
        val index=i%washes.size
        list.id to (list.name to card(lerp(washes[index],accent,.12f),index))
    }.toMap()
    fun style(id:String?)=byId[id]?.second?:plain
}
@Composable internal fun rememberPapers(lists:List<PlanList>):PaperSet{
    val colors=MaterialTheme.colorScheme
    return remember(lists,colors.surface,colors.onSurface,colors.primary){
        PaperSet(colors.surface,colors.onSurface,colors.primary,lists)
    }
}

/** One cached paint pass per visible row. No extra image loads or full-screen blur. */
internal fun Modifier.notePaper(style:PaperStyle,illustrated:Boolean=false)=drawWithCache{
    val radius=CornerRadius(16.dp.toPx())
    val border=1f
    val ink=style.detail
    val sketch=if(illustrated)sketches[style.motif].value else null
    val scale=42.dp.toPx()/60
    val bg=Brush.linearGradient(listOf(style.fill,lerp(style.fill,Color.White,if(style.fill.luminance()<.4f).025f else .37f)))
    onDrawBehind{
        drawRoundRect(bg,cornerRadius=radius)
        drawRoundRect(style.edge,Offset(border/2,border/2),Size((size.width-border).coerceAtLeast(0f),(size.height-border).coerceAtLeast(0f)),
            radius,style=Stroke(border))
        if(sketch!=null){
            translate(size.width-56.dp.toPx(),10.dp.toPx()){
                    scale(scale,scale,Offset.Zero){
                        drawPath(sketch,ink.copy(alpha=.85f),style=Stroke(1.6f,cap=StrokeCap.Round,join=StrokeJoin.Round))
                        if(style.motif==0)drawCircle(Color(0xffdaa363),5f,Offset(40f,10f))
                    }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun PlanWeek(date:String,onDate:(String)->Unit){
    val density=LocalDensity.current
    if(WindowInsets.isImeVisible||LocalWindowInfo.current.containerSize.height<560*density.density||density.fontScale>1.4f)return
    val locale=UiLanguage.locale()
    val days=remember(date,locale){
        val d=LocalDate.parse(date)
        val start=d.minusDays(3).coerceIn(LocalDate.of(1,1,1),LocalDate.of(9999,12,25))
        val fmt=DateTimeFormatter.ofPattern("MMM d, EEEE",locale)
        List(7){i->
            val current=start.plusDays(i.toLong())
            Triple(current,current.dayOfWeek.getDisplayName(TextStyle.NARROW,locale),current.format(fmt))
        }
    }
    val c=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(bottom=8.dp).background(c.surfaceContainerLow,RoundedCornerShape(16.dp))
        .padding(3.dp).testTag("planning-week")){
        for((day,label,full) in days){
            val picked=day.toString()==date
            val ink=if(picked)c.onPrimary else c.onSurface
            Column(Modifier.weight(1f).background(if(picked)c.primary else Color.Transparent,RoundedCornerShape(12.dp))
                .clickable(role=Role.Button){onDate(day.toString())}
                .semantics(mergeDescendants=true){contentDescription=full;selected=picked}
                .heightIn(min=48.dp).padding(vertical=3.dp),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.Center){
                Text(label,color=ink,fontSize=12.sp,lineHeight=17.sp,maxLines=1)
                Text(day.dayOfMonth.toString(),color=ink,fontSize=14.sp,lineHeight=20.sp,maxLines=1)
            }
        }
    }
}

/** The heading is presentation only. Preserve a single editor, the exact body and IME offsets. */
internal class PaperTitle(private val serif:androidx.compose.ui.text.font.FontFamily):VisualTransformation {
    override fun filter(text:AnnotatedString):TransformedText{
        val end=text.text.take(49).indexOf('\n')
        if(end !in 1..48)return TransformedText(text,OffsetMapping.Identity)
        return TransformedText(buildAnnotatedString{
            append(text)
            addStyle(SpanStyle(fontFamily=serif,fontSize=21.sp),0,end)
        },OffsetMapping.Identity)
    }
}

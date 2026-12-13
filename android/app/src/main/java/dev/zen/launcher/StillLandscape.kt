package dev.zen.launcher

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Static 480 × 900 background recorded once on SceneArt's worker.
 * Keep the clock band and lower reading band clear even on a narrow centre crop.
 * The SVG supplies the weather layer, and SceneMotion owns all animated marks.
 */
internal class StillLandscape(private val canvas:Canvas,private val theme:String,private val dark:Boolean){
    private val rng=Random(719)
    private val brush=Paint(Paint.ANTI_ALIAS_FLAG).apply{strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND}
    private val shades=when(theme){
        "forest"->if(dark)"142921 354D44 0B211C 1B352D" else "ECF4ED F9F8E9 426856 D1E3D6"
        "dawn"->if(dark)"302633 655052 2A1F2A 3A2F35" else "F9E6D3 FFF6DF A66A49 F1D7BC"
        "dusk"->if(dark)"221F37 584C67 1B192F 302844" else "EEEAF6 FCF1E8 766586 DCD4E9"
        "paper"->if(dark)"272824 3E4039 131913 292D27" else "F7F5EC FDF9EE 74745D F1EBDC"
        "night"->if(dark)"0F1D34 354F67 071932 162F4A" else "E6EEF9 F5F6F5 3E6084 C4D6E9"
        else->if(dark)"16293A 415C68 081F30 183542" else "EDF4F5 FBFAF1 527F8B C6DCDF"
    }.split(' ').map{Color.parseColor("#$it")}
    private val sky=shades[0]
    private val fog=shades[1]
    private val mountain=shades[2]
    private val lake=shades[3]
    private val light=if(dark)0xffffe5b7.toInt() else if(theme=="dawn")0xffffa15f.toInt() else 0xfff2bf7b.toInt()
    private fun fade(c:Int,a:Int)=(c and 0xffffff) or (a shl 24)
    private fun set(c:Int,stroke:Float=0f,shader:Shader?=null){
        brush.color=c;brush.shader=shader
        brush.style=if(stroke>0f)Paint.Style.STROKE else Paint.Style.FILL
        brush.strokeWidth=stroke
    }
    private fun line(x:Float,y:Float,dx:Float,dy:Float,c:Int,w:Float=1f){
        set(c,w);canvas.drawLine(x,y,x+dx,y+dy,brush)
    }
    private fun gradient(top:Float,bottom:Float,vararg colors:Int)=
        LinearGradient(0f,top,0f,bottom,colors,null,Shader.TileMode.CLAMP)
    private fun sun(x:Float,y:Float,r:Float){
        set(Color.WHITE,shader=RadialGradient(x,y,r*3.6f,fade(light,94),fade(light,0),Shader.TileMode.CLAMP))
        canvas.drawCircle(x,y,r*3.6f,brush)
        set(fade(light,if(dark)234 else 208))
        if(dark&&(theme=="night"||theme=="forest")){
            val moon=Path().apply{addCircle(x,y,r,Path.Direction.CW)}
            val shadow=Path().apply{addCircle(x-r*.36f,y-r*.22f,r*.94f,Path.Direction.CW)}
            moon.op(shadow,Path.Op.DIFFERENCE)
            canvas.drawPath(moon,brush)
        }else canvas.drawCircle(x,y,r,brush)
    }
    private fun hills(){
        val shapes=listOf(
            intArrayOf(99,75,61,87,101,47,85,79,118,85,90,55,67),
            intArrayOf(106,116,76,65,50,63,36,39,52,43,69,55,88),
            intArrayOf(79,49,57,32,20,28,13,38,60,76,40,65,70),
            intArrayOf(61,55,24,18,8,0,6,18,25,39,30,60,68),
            intArrayOf(41,22,8,1,0,-3,0,5,8,15,11,20,33)
        )
        val height=when(theme){"dawn"->.63f;"forest"->.75f;"dusk"->1.1f;"night"->.5f;"paper"->.37f;else->.96f}
        shapes.forEachIndexed{j,shape->
            val path=Path()
            val baseline=458f+j*4
            for(x in 0..480 step 2){
                val i=(x/40).coerceAtMost(11)
                val t=((1-cos((x-i*40)*Math.PI/40))/2).toFloat()
                val dy=when(theme){
                    "dawn"->(1+cos(x*.015f+j*1.7f))*20f+50f-j*13
                    else->shape[i]+(shape[i+1]-shape[i])*t+
                        sin(x*.167f+j)*2+cos(x*.29f)+rng.nextFloat()*2
                }
                val y=baseline-height*dy
                if(x==0)path.moveTo(0f,y)else path.lineTo(x.toFloat(),y)
            }
            path.lineTo(480f,480f);path.lineTo(0f,480f);path.close()
            val opacity=if(theme=="paper")28+j*9 else 45+j*40
            set(Color.WHITE,shader=gradient(baseline-height*(96f-j*14),480f,fade(mountain,opacity),fade(fog,212)))
            canvas.drawPath(path,brush)
        }
    }
    private fun pine(x:Float,y:Float,h:Float,alpha:Int){
        val ink=fade(mountain,alpha)
        line(x,y,0f,-h,ink,h*.025f)
        val tree=Path()
        for(i in 0..5){
            val t=h*(.12f+i*.126f)
            val w=t*.26f
            tree.moveTo(x,y-h+t*.67f)
            tree.quadTo(x+w*.35f,y-h+t,x+w,y-h+t*1.14f)
            tree.quadTo(x,y-h+t,x-w,y-h+t*1.16f)
            tree.close()
        }
        set(ink);canvas.drawPath(tree,brush)
    }
    private fun bamboo(){
        val ink=fade(mountain,156)
        for(i in 0..2){
            val x=55f+i*33
            val y=391f+i*30
            line(x-55,496f,55f,y-496f,ink,2f)
            for(j in 0..4){
                val u=x-j*6f
                val v=y+j*10f
                val dx=if(j%2==0)23f else -25f
                val path=Path().apply{
                    moveTo(u,v);quadTo(u+dx*.35f,v-17,u+dx,v-19)
                    quadTo(u+dx*.7f,v-7,u,v)
                }
                set(ink);canvas.drawPath(path,brush)
            }
        }
        set(fade(mountain,70),4f)
        canvas.drawArc(297f,367f,399f,469f,292f,326f,false,brush)
    }
    private fun boat(x:Float,y:Float){
        canvas.save();canvas.translate(x,y)
        val ink=if(dark)0xff091923.toInt() else 0xff39585b.toInt()
        set(ink)
        canvas.drawPath(Path().apply{
            moveTo(-24f,0f);quadTo(0f,3f,24f,-1f);lineTo(17f,4f);lineTo(-17f,4f);close()
            moveTo(-12f,0f);quadTo(-8f,-12f,4f,-6f);lineTo(9f,0f);close()
        },brush)
        line(-4f,-6f,0f,5f,if(dark)light else fog,2.2f)
        line(11f,0f,2f,-9f,ink,1.7f);line(13f,-9f,10f,12f,ink)
        set(ink);canvas.drawCircle(13f,-10f,1.6f,brush)
        repeat(3){j->line(-27f+j*8,7f+j*4,54f-j*16,0f,fade(mountain,112-j*24))}
        canvas.restore()
    }
    fun record(weather:String){
        val clear=weather in listOf("clear","wind","unknown")
        val sx=when(theme){"dawn"->132f;"night"->171f;else->327f}
        set(Color.WHITE,shader=gradient(0f,480f,sky,fog))
        canvas.drawRect(0f,0f,480f,480f,brush)
        if(dark&&clear)repeat(if(theme=="night")72 else 30){
            set(fade(light,rng.nextInt(45,144)))
            canvas.drawCircle(rng.nextFloat()*480,rng.nextFloat()*355,.5f+rng.nextFloat()*.9f,brush)
        }
        if(clear&&theme!="paper")sun(sx,if(theme=="dawn")382f else 351f,if(dark)26f else 23f)
        hills()
        set(Color.WHITE,shader=gradient(480f,900f,fog,lake,sky))
        canvas.drawRect(0f,480f,480f,900f,brush)
        if(theme=="paper")bamboo()
        if(theme=="forest"){
            repeat(40){i->
                val edge=rng.nextFloat()*146
                pine(if(i%2==0)edge else 480-edge,476f+rng.nextFloat()*9,
                    (153-edge)*(.42f+rng.nextFloat()*.65f),rng.nextInt(70,173))
            }
        }
        if(theme=="night"){
            line(299f,482f,178f,0f,mountain,2f)
            for(i in 0..11)line(310f+i*12,482f,0f,10f,mountain,2f)
            line(339f,482f,0f,-44f,mountain,7f)
            line(339f,436f,0f,-6f,light,6f)
            line(333f,432f,6f,-6f,mountain,3f);line(339f,426f,6f,6f,mountain,3f)
        }
        if(theme!="paper"){
            repeat(68){
                val y=484f+rng.nextFloat()*350
                line(rng.nextFloat()*480,y,6+rng.nextFloat()*36,0f,fade(if(it%3==0)mountain else fog,35))
            }
            if(clear)repeat(20){
                val w=rng.nextFloat()*(14+it*2)
                line(sx-w/2+rng.nextFloat()*8-4,483f+it*3,w,0f,fade(light,132-it*6),1.25f)
            }
        }
        if(theme=="water"||theme=="night")boat(if(theme=="water")240f else 198f,505f)
        if(!dark&&clear&&theme!="paper") {
            val x=if(theme=="dawn"||theme=="night")328f else 120f
            repeat(3){
                val left=x+it*18
                val y=351f-it*7
                set(fade(mountain,174),1.2f)
                canvas.drawPath(Path().apply{
                    moveTo(left,y);quadTo(left+5,y-1,left+9,y+3);quadTo(left+12,y-3,left+18,y-3)
                },brush)
            }
        }
        if(weather=="fog"||weather=="overcast")canvas.drawColor(fade(fog,if(weather=="fog")82 else 43))
    }
}

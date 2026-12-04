package dev.zen.launcher

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
import java.util.UUID

/** System-managed alerts preserve channel, ringer, DND and OEM app notification choices.
 * Never use a direct Vibrator/MediaPlayer to bypass those choices. */
object TimerRepeater {
    data class Request(val id:Int,val token:String,val notification:Notification,val seconds:Int)
    @Volatile internal var request:Request?=null
        private set
    internal var service:TimerRepeatService?=null // main thread only
    private val main=Handler(Looper.getMainLooper())
    fun seconds(value:Int)=if(value in listOf(3,5,10))value else 0
    @Synchronized fun start(context:Context,id:Int,notification:Notification,seconds:Int):Boolean {
        val duration=seconds(seconds)
        if(duration==0)return false
        val previous=request
        val next=Request(id,UUID.randomUUID().toString(),notification,duration)
        request=next
        return try {
            context.startForegroundService(Intent(context,TimerRepeatService::class.java).putExtra("token",next.token))
            true
        }catch(e:Exception){
            request=previous
            TimerDiagnostics.record(context,"repeat-unavailable",e.javaClass.simpleName)
            false
        }
    }
    @Synchronized fun stop(id:Int?=null,token:String?=null,remove:Boolean=false){
        val current=request?:return
        if(id!=null&&id!=current.id||token!=null&&token!=current.token)return
        request=null
        main.post{service?.finish(current.token,remove)}
    }
    @Synchronized internal fun clear(token:String){if(request?.token==token)request=null}
}

/** Lives only for the selected 3–10 seconds. No sticky restart and no permanent monitor. */
class TimerRepeatService:Service(){
    private val handler=Handler(Looper.getMainLooper())
    private var active:TimerRepeater.Request?=null
    private var lock:PowerManager.WakeLock?=null
    private val manager get()=getSystemService(NotificationManager::class.java)
    override fun onBind(intent:Intent?)=null
    override fun onCreate(){super.onCreate();TimerRepeater.service=this}
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val next=TimerRepeater.request
        if(next==null||next.token!=intent?.getStringExtra("token")){
            if(active==null)stopSelfResult(startId)
            return START_NOT_STICKY
        }
        active?.let{quiet(it)}
        handler.removeCallbacksAndMessages(null)
        releaseLock()
        active=next
        val stop=PendingIntent.getBroadcast(this,next.token.hashCode(),
            Intent(this,ReminderReceiver::class.java).setAction("stop-timer-alert").setData(android.net.Uri.parse("zen:alert/${next.token}"))
                .putExtra("id",next.token),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder=Notification.Builder.recoverBuilder(this,next.notification.clone())
            .setOnlyAlertOnce(false).setTimeoutAfter(next.seconds*1000L+1000)
            .addAction(Notification.Action.Builder(null,tr(R.string.timer_repeat_stop,"停止提醒"),stop).build())
            .setDeleteIntent(stop)
        if(Build.VERSION.SDK_INT>=31)builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        val notice=builder.build().apply{this.flags=this.flags or Notification.FLAG_INSISTENT}
        try {
            startForeground(next.id,notice,if(Build.VERSION.SDK_INT>=34)ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0)
            lock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"zen:timer-repeat").apply{acquire(next.seconds*1000L+1000)}
            TimerDiagnostics.record(this,"repeat-started","seconds=${next.seconds}",generation=next.token)
            handler.postDelayed({finish(next.token)},next.seconds*1000L)
        }catch(e:Exception){
            TimerDiagnostics.record(this,"repeat-failed",e.javaClass.simpleName)
            // A single ordinary notification is always the fallback.
            manager.notify(next.id,next.notification)
            finish(next.token)
        }
        return START_NOT_STICKY
    }
    private fun quiet(item:TimerRepeater.Request){
        // Update the same visible notification. ONLY_ALERT_ONCE stops existing system alerting.
        // Never recreate a dismissed notification, which could alert again on some systems.
        if(manager.activeNotifications.any{it.id==item.id}){
            val n=Notification.Builder.recoverBuilder(this,item.notification.clone()).setOnlyAlertOnce(true)
                .setTimeoutAfter(0).setActions().setDeleteIntent(null).build()
            n.flags=n.flags and Notification.FLAG_INSISTENT.inv() and Notification.FLAG_FOREGROUND_SERVICE.inv()
            manager.notify(item.id,n)
        }
    }
    internal fun finish(token:String,remove:Boolean=false){
        val current=active?:return
        if(current.token!=token)return
        if(!remove)quiet(current)
        active=null;TimerRepeater.clear(token)
        handler.removeCallbacksAndMessages(null);releaseLock()
        stopForeground(if(remove)STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        if(remove)manager.cancel(current.id)
        stopSelf()
        TimerDiagnostics.record(this,"repeat-stopped",generation=token)
    }
    private fun releaseLock(){lock?.let{if(it.isHeld)it.release()};lock=null}
    override fun onTimeout(startId:Int){active?.let{finish(it.token)}?:stopSelf()}
    override fun onDestroy(){
        active?.let{quiet(it);TimerRepeater.clear(it.token)}
        active=null;handler.removeCallbacksAndMessages(null);releaseLock()
        if(TimerRepeater.service===this)TimerRepeater.service=null
        super.onDestroy()
    }
}

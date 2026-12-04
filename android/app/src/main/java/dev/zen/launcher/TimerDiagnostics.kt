package dev.zen.launcher

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** Bounded, local delivery metadata only: never task text, location or other apps. */
object TimerDiagnostics {
    @Synchronized fun record(context:Context,event:String,detail:String="",source:String?=null,
        generation:String?=null,lateByMs:Long?=null,captureEnvironment:Boolean=false) {
        runCatching {
            val prefs=context.getSharedPreferences("timer-diagnostics",Context.MODE_PRIVATE)
            val old=JSONArray(prefs.getString("events","[]"))
            val next=JSONArray()
            for(i in (old.length()-39).coerceAtLeast(0) until old.length())next.put(old.get(i))
            val entry=JSONObject().put("time",System.currentTimeMillis()).put("elapsed",SystemClock.elapsedRealtime())
                .put("event",event).put("detail",detail.take(250)).put("boot",bootId(context))
            source?.let{entry.put("source",it)}
            generation?.let{entry.put("generation",it)}
            lateByMs?.let{entry.put("lateByMs",it.coerceAtLeast(0))}
            if(captureEnvironment)entry.put("environment",environment(context))
            next.put(entry)
            prefs.edit().putString("events",next.toString()).apply()
            android.util.Log.i("ZenTimer", "$event $detail")
        }
    }
    /** Configuration at the time of delivery, not proof of speaker/motor execution. */
    private fun environment(context:Context)=JSONObject().apply {
        runCatching {
            val audio=context.getSystemService(AudioManager::class.java)
            val manager=context.getSystemService(NotificationManager::class.java)
            val power=context.getSystemService(android.os.PowerManager::class.java)
            val channel=manager.getNotificationChannel(context.zen().platform.timerChannelId())
            put("ringerMode",audio.ringerMode)
            put("notificationVolume",audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION))
            put("interruptionFilter",manager.currentInterruptionFilter)
            put("notificationsAllowed",context.zen().platform.hasNotifications())
            put("notificationsPaused",manager.areNotificationsPaused())
            put("channelImportance",channel?.importance)
            put("channelSoundConfigured",channel?.sound!=null)
            put("channelVibrationConfigured",channel?.shouldVibrate())
            put("channelVibrationPattern",JSONArray(channel?.vibrationPattern?.toList().orEmpty()))
            put("channelAudioUsage",channel?.audioAttributes?.usage)
            put("channelBypassesDnd",channel?.canBypassDnd())
            put("vibratorPresent",context.getSystemService(android.os.Vibrator::class.java).hasVibrator())
            put("screenInteractive",power.isInteractive)
            put("deviceIdle",power.isDeviceIdleMode)
            put("powerSave",power.isPowerSaveMode)
            put("keyguardLocked",context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked)
        }.onFailure{put("readError",it.javaClass.simpleName)}
    }
    fun report(context:Context):String {
        val p=context.zen().platform
        val manager=context.getSystemService(NotificationManager::class.java)
        val audio=context.getSystemService(AudioManager::class.java)
        val channel=manager.getNotificationChannel(p.timerChannelId())
        val timer=context.zen().store.state.value.timer
        return JSONObject().apply {
            put("diagnosticSchema",2)
            put("appLevelSoundVibration","not_exposed_by_standard_android_api")
            put("recordedAt",System.currentTimeMillis());put("boot",bootId(context))
            put("version",BuildConfig.VERSION_NAME)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("sdk",Build.VERSION.SDK_INT)
            put("notificationsAllowed",p.hasNotifications());put("timerChannelEnabled",p.hasTimerNotifications())
            put("exactAllowed",p.hasExact());put("channel",p.timerChannelId())
            put("importance",channel?.importance);put("soundConfigured",channel?.sound!=null)
            put("vibrationConfigured",channel?.shouldVibrate())
            put("defaultNotificationTonePresent",android.media.RingtoneManager.getActualDefaultRingtoneUri(context,android.media.RingtoneManager.TYPE_NOTIFICATION)!=null)
            put("ringerMode",audio.ringerMode);put("notificationVolume",audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION))
            put("alarmVolume",audio.getStreamVolume(AudioManager.STREAM_ALARM))
            put("interruptionFilter",manager.currentInterruptionFilter)
            put("timerStatus",timer.status);put("completionPosted",timer.completionNotified)
            put("repeatSeconds",TimerRepeater.seconds(context.zen().store.state.value.settings.timerRepeatSeconds))
            put("remainingMs",when(timer.status){
                "running"->(timer.deadlineMs-SystemClock.elapsedRealtime()).coerceAtLeast(0)
                "paused"->timer.remainingMs
                else->0L
            })
            put("currentEnvironment",environment(context))
            put("batteryRestricted",context.getSystemService(android.app.ActivityManager::class.java).isBackgroundRestricted)
            put("batteryOptimizationExempt",context.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName))
            put("activeTimerNotifications",JSONArray(manager.activeNotifications.filter{it.id in listOf(102,103)}.map{it.id}))
            put("events",JSONArray(context.getSharedPreferences("timer-diagnostics",Context.MODE_PRIVATE).getString("events","[]")))
            put("performanceSinceProcessStart",JSONObject().apply{
                PerformanceTrace.snapshot().forEach{(name,values)->
                    val sorted=values.sorted()
                    if(sorted.isNotEmpty())put(name,JSONObject().apply{
                        put("samples",sorted.size);put("lastMs",values.last()/1_000_000.0)
                        put("p50Ms",sorted[sorted.size/2]/1_000_000.0)
                        put("p95Ms",sorted[((sorted.size-1)*.95).toInt()]/1_000_000.0)
                        put("maxMs",sorted.last()/1_000_000.0)
                    })
                }
            })
        }.toString(2)
    }
}

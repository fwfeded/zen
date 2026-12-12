package dev.zen.launcher

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.os.Build
import android.os.Process
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings as AndroidSettings

internal enum class GoalNotificationAccess {
    ENABLED, APP_BLOCKED, CHANNEL_BLOCKED, GROUP_BLOCKED;

    companion object {
        fun from(appEnabled: Boolean, channelEnabled: Boolean, groupBlocked: Boolean) = when {
            !appEnabled -> APP_BLOCKED
            groupBlocked -> GROUP_BLOCKED
            !channelEnabled -> CHANNEL_BLOCKED
            else -> ENABLED
        }
    }
}

class Platform(private val context: Context, private val store: StateStore) {
    companion object {
        const val TIMER_CHANNEL = TimerChannelPolicy.CURRENT
        const val GOAL_CHANNEL = "goal"
    }
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val monitorIntent = Intent(context,UsageMonitorService::class.java)
    fun hasUsage(): Boolean = context.getSystemService(AppOpsManager::class.java)
        .unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
    fun hasNotifications(): Boolean = notifications.areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    private fun groupBlocked(channel: NotificationChannel?) =
        channel?.group?.let { notifications.getNotificationChannelGroup(it)?.isBlocked } == true
    internal fun goalNotificationAccess(): GoalNotificationAccess {
        val channel = notifications.getNotificationChannel(GOAL_CHANNEL)
        return GoalNotificationAccess.from(hasNotifications(),
            channel != null && channel.importance != NotificationManager.IMPORTANCE_NONE, groupBlocked(channel))
    }
    internal fun goalChannelVibrates() = notifications.getNotificationChannel(GOAL_CHANNEL)?.shouldVibrate() == true
    fun hasExact() = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()
    fun timerChannelId(): String = timerChannelId(notifications::getNotificationChannel)
    private fun timerChannelId(channel:(String)->NotificationChannel?):String {
        fun snapshot(id:String)=channel(id)?.let {
            TimerChannelSnapshot(it.importance,it.sound?.toString(),it.shouldVibrate(),it.vibrationPattern?.toList(),
                it.hasUserSetImportance(),Build.VERSION.SDK_INT>=30,Build.VERSION.SDK_INT>=30&&it.hasUserSetSound())
        }
        // A migrated channel is authoritative thereafter, including any later user changes.
        if(channel(TIMER_CHANNEL)!=null)return TIMER_CHANNEL
        return TimerChannelPolicy.select(snapshot(TimerChannelPolicy.LEGACY),snapshot(TimerChannelPolicy.SILENT))
    }
    fun hasTimerNotifications() = enabledTimerChannelId() != null
    private fun enabledTimerChannelId(): String? {
        val id = timerChannelId()
        val channel = notifications.getNotificationChannel(id) ?: return null
        return id.takeIf { timerEnabled(hasNotifications(), channel) }
    }
    private fun timerEnabled(allowed:Boolean,channel:NotificationChannel?) =
        allowed && channel!=null && channel.importance!=NotificationManager.IMPORTANCE_NONE && !groupBlocked(channel)
    internal fun timerAccessSnapshot():TimerAccess {
        val allowed=hasNotifications()
        val channel=notifications.getNotificationChannel(timerChannelId())
        val enabled=timerEnabled(allowed,channel)
        val audible=channel!=null&&channel.importance>=NotificationManager.IMPORTANCE_DEFAULT
        val audio=context.getSystemService(android.media.AudioManager::class.java)
        val status=TimerAlertStatus(enabled,audible&&channel?.sound!=null,
            audible&&channel?.shouldVibrate()==true,
            notifications.currentInterruptionFilter!=NotificationManager.INTERRUPTION_FILTER_ALL,
            audio.ringerMode!=android.media.AudioManager.RINGER_MODE_NORMAL||audio.getStreamVolume(android.media.AudioManager.STREAM_NOTIFICATION)==0)
        return TimerAccess(allowed,enabled,hasExact(),status)
    }
    fun createChannels() {
        val existing=notifications.notificationChannels.associateBy{it.id}
        val channels=mutableListOf(
            NotificationChannel("monitor",tr(R.string.ui_5cb8c40e95fc,"应用目标监测"),NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null,null);setShowBadge(false)
            },
            NotificationChannel(GOAL_CHANNEL,tr(R.string.ui_916762880a4b,"目标提醒"),NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null,null);enableVibration(store.state.value.settings.vibration);setShowBadge(false)
                lockscreenVisibility=Notification.VISIBILITY_PRIVATE
            })
        // Preserve user-customized channels; upgrade only our old silent defaults.
        if(timerChannelId(existing::get)==TIMER_CHANNEL)channels+=NotificationChannel(TIMER_CHANNEL,tr(R.string.ui_7313ff343cec, "专注计时到点"),NotificationManager.IMPORTANCE_HIGH).apply {
            description=tr(R.string.ui_3c9f155f5d3b, "专注与休息结束时提示；声音和振动可在系统中调整")
            setSound(AndroidSettings.System.DEFAULT_NOTIFICATION_URI,android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            enableVibration(true);vibrationPattern=TimerChannelPolicy.pattern.toLongArray()
            setShowBadge(false);lockscreenVisibility=Notification.VISIBILITY_PRIVATE
        }
        notifications.createNotificationChannels(channels)
    }
    fun activityIntent(goal: String? = null): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (goal != null) intent.setIdentifier(goal).putExtra("goal",goal)
        return PendingIntent.getActivity(context, goal?.hashCode() ?: 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
    fun action(action: String, id: String = "", threshold: Long? = null): PendingIntent {
        val intent = Intent(context,ReminderReceiver::class.java).setAction(action).putExtra("id",id)
        if (id.isNotEmpty()) intent.setIdentifier(id)
        if (threshold != null) intent.setIdentifier("$id/$threshold").putExtra("threshold",threshold)
        return PendingIntent.getBroadcast(context,(action+id).hashCode(),intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
    private fun base(channel: String, title: String, body: String) = Notification.Builder(context,channel)
        .setSmallIcon(R.drawable.ic_notification).setColor(Color.rgb(71,100,107)).setContentTitle(title).setContentText(body)
        .setStyle(Notification.BigTextStyle().bigText(body)).setContentIntent(activityIntent()).setVisibility(Notification.VISIBILITY_PRIVATE)
        .setPublicVersion(Notification.Builder(context,channel).setSmallIcon(R.drawable.ic_notification).setContentTitle(tr(R.string.ui_a23bde5d7e57, "禅 · 计时提醒")).build())
    fun monitorNotification(): Notification = base("monitor",tr(R.string.ui_0ed41fd1bdec, "应用目标提醒正在运行"),tr(R.string.ui_ee7d6344433f, "只累计目标应用在前台且解锁的时间"))
        .setOngoing(true).addAction(Notification.Action.Builder(null,tr(R.string.ui_96b368343779, "暂停监测"),action("stop-monitor")).build()).build()
    private fun goalTag(g: Goal) = "goal/${g.id}/${g.thresholdMs}"
    private fun postGoalNotification(g: Goal): Boolean {
        return try {
            notifications.notify(goalTag(g),g.id.hashCode(),base(GOAL_CHANNEL,tr(R.string.ui_0e96f32ff995, "已达到应用提醒时长"),tr(R.string.ui_6956f944c683, "%1\$s · 已使用 %2\$s", g.text, durationText(g.usedMs)))
                .setContentIntent(activityIntent(g.id)).setOnlyAlertOnce(true).setAutoCancel(true)
                .addAction(Notification.Action.Builder(null,tr(R.string.ui_76134ed6ac5a, "查看目标"),activityIntent(g.id)).build())
                .addAction(Notification.Action.Builder(null,tr(R.string.ui_326a19bcba2e, "延后提醒"),action("snooze",g.id,g.thresholdMs)).build())
                .addAction(Notification.Action.Builder(null,tr(R.string.ui_c479370b881f, "结束目标"),action("end-goal",g.id)).build()).build())
            true
        } catch (_: RuntimeException) { false }
    }
    internal fun deliverDueGoalReminders() {
        fun due(g: Goal) = g.active && !g.notified && g.usedMs >= g.thresholdMs
        if (store.state.value.goals.none(::due)) return
        // Check, post, and acknowledge under the same store lock as ending or snoozing.
        store.update { state ->
            val posted = try {
                if (goalNotificationAccess()!=GoalNotificationAccess.ENABLED) return@update state
                // An accepted post can outlive a process that stopped before acknowledging it.
                notifications.activeNotifications.filter { it.notification.channelId==GOAL_CHANNEL }
                    .mapTo(mutableSetOf()) { it.tag to it.id }
            } catch (_: RuntimeException) { return@update state }
            state.copy(goals=state.goals.map { g ->
                if (due(g) && ((goalTag(g) to g.id.hashCode()) in posted || postGoalNotification(g))) g.copy(notified=true) else g
            })
        }
    }
    private fun cancelGoal(g: Goal) {
        notifications.cancel(goalTag(g),g.id.hashCode())
        // Old builds posted without a tag.
        if (notifications.activeNotifications.any { it.tag==null && it.id==g.id.hashCode() && it.notification.channelId==GOAL_CHANNEL })
            notifications.cancel(g.id.hashCode())
    }
    /** Uses the real completion channel without starting a timer or changing focus records. */
    fun testTimerAlert() {
        val channel = enabledTimerChannelId()
        if (channel == null) {
            TimerDiagnostics.record(context,"test-blocked","notifications disabled")
            return
        }
        TimerRepeater.stop(id=103,remove=true)
        notifications.cancel(103)
        postTimerAlert(103,base(channel,tr(R.string.timer_test_title,"计时提醒测试"),
            tr(R.string.timer_test_body,"这与计时结束使用相同的声音和振动设置。"))
            .setCategory(Notification.CATEGORY_REMINDER).setAutoCancel(true).setTimeoutAfter(8000).build())
        TimerDiagnostics.record(context,"test-request",channel,source="test-button",captureEnvironment=true)
    }
    private fun postTimerAlert(id:Int,notification:Notification){
        if(!TimerRepeater.start(context,id,notification,store.state.value.settings.timerRepeatSeconds))
            notifications.notify(id,notification)
    }
    @Synchronized fun settleTimer(source:String="direct") {
        store.update { FocusLedger.advance(it,SystemClock.elapsedRealtime(),System.currentTimeMillis(),bootId(context),currentZone()) }
        val t = store.state.value.timer
        if (t.status != "complete" || t.completionNotified || t.completionAcknowledged) return
        val channel = enabledTimerChannelId()
        if (channel == null) {
            TimerDiagnostics.record(context,"completion-blocked","notifications disabled",source,t.generation,
                SystemClock.elapsedRealtime()-t.deadlineMs,captureEnvironment=true)
            return
        }
        val focus = t.mode == "focus"
        val title = if (focus) tr(R.string.ui_66ee968257ec, "专注完成") else tr(R.string.ui_91dcd1703b98, "休息结束")
        val body = if (focus) tr(R.string.ui_a6043c8cc374, "这一段已记入专注统计，准备好后开始休息。")
            else tr(R.string.ui_cb4e5e1a7912, "准备好后，再开始专注。")
        postTimerAlert(102,base(channel,title,body)
            .setCategory(Notification.CATEGORY_REMINDER).setOnlyAlertOnce(true).setAutoCancel(true).build())
        val lateBy = SystemClock.elapsedRealtime() - t.deadlineMs
        // Record delivery before the diagnostic snapshot calls device services. A slow read
        // must not leave an already posted reminder eligible for replay on the next startup.
        store.update {
            if (it.timer.generation == t.generation) it.copy(timer=it.timer.copy(completionNotified=true)) else it
        }
        TimerDiagnostics.record(context,"completion-posted",channel,source,t.generation,lateBy,captureEnvironment=true)
    }
    @Synchronized fun acknowledgeTimer(generation:String) {
        val timer=store.state.value.timer
        if(timer.generation!=generation||timer.status!="complete")return
        if(store.update { it.copy(timer=it.timer.copy(completionAcknowledged=true)) }){
            TimerRepeater.stop(id=102,remove=true)
            notifications.cancel(102)
            TimerDiagnostics.record(context,"completion-acknowledged",generation=generation)
        }
    }
    @Synchronized fun startAfterCompletion(generation:String) {
        val timer=store.state.value.timer
        if(timer.generation==generation&&timer.status=="complete")toggleTimer()
    }
    @Synchronized fun toggleTimer() {
        if (store.update { FocusLedger.toggle(it,SystemClock.elapsedRealtime(),System.currentTimeMillis(),bootId(context),currentZone()) }) scheduleTimer()
    }
    @Synchronized fun startTodoFocus(id:String,durations:Pair<Int,Int>?=null):Boolean {
        var started=false
        val saved=store.update {
            val next=FocusFlow.start(it,id,SystemClock.elapsedRealtime(),System.currentTimeMillis(),bootId(context),currentZone(),durations)
            started=next.todos.any{task->task.id==id&&!task.done}&&next.timer.status=="running"&&next.timer.mode=="focus"&&next.timer.todoId==id
            next
        }
        if(saved)scheduleTimer()
        return saved&&started
    }
    @Synchronized fun endTimer() {
        if (store.update { FocusLedger.end(it,SystemClock.elapsedRealtime(),System.currentTimeMillis(),bootId(context),currentZone()) }) scheduleTimer()
    }
    fun clearHistory() { store.update { FocusLedger.clear(it,SystemClock.elapsedRealtime(),System.currentTimeMillis(),bootId(context),currentZone()) } }
    @Synchronized fun scheduleTimer() {
        // One stable PendingIntent carries the latest generation; stale broadcasts are checked in the receiver.
        val old = PendingIntent.getBroadcast(context,102,Intent(context,ReminderReceiver::class.java).setAction("timer"),PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (old != null) alarms.cancel(old)
        val t=store.state.value.timer
        if(t.status!="complete") { TimerRepeater.stop(id=102,remove=true); notifications.cancel(102) }
        if(t.status!="running") return
        val pending=PendingIntent.getBroadcast(context,102,Intent(context,ReminderReceiver::class.java).setAction("timer").putExtra("id",t.generation),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            TimerDiagnostics.record(context,"schedule", "exact=${hasExact()}, remainingMs=${t.deadlineMs-SystemClock.elapsedRealtime()}",generation=t.generation)
            if(hasExact()) alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,t.deadlineMs,pending)
            else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,t.deadlineMs,pending)
        } catch (_: SecurityException) {
            TimerDiagnostics.record(context,"schedule-fallback","exact alarm denied")
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,t.deadlineMs,pending)
        }
    }
    @Synchronized fun stopMonitoring(message: String = tr(R.string.ui_bed5f46226f8, "监测已暂停。目标和累计用时已保留。"),
                                    expectedCursor: UsageCursor? = null) {
        var stop=false
        store.update { s ->
            if (expectedCursor!=null && (s.usage!=expectedCursor || s.goals.none { it.active })) return@update s
            stop=true
            s.copy(goals=s.goals.map { it.copy(active=false) },monitorMessage=message,usage=UsageCursor())
        }
        if (stop) { context.stopService(monitorIntent); notifications.cancel(101) }
    }
    internal fun newUsageCursor(): UsageCursor {
        val now=System.currentTimeMillis()
        val screenOn=context.getSystemService(PowerManager::class.java).isInteractive
        val locked=context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        return UsageCursor(wallMs=now, boot=bootId(context), offsetMs=now-SystemClock.elapsedRealtime(),
            unlocked=screenOn && !locked, screenOn=screenOn, keyguardLocked=locked,
            historyFromMs=now, recoverForegroundAtStart=screenOn && !locked)
    }
    @Synchronized fun startGoal(goal: Goal): Boolean {
        if (!hasUsage() || !hasNotifications()) return false
        if (!store.update { UsageAccounting.startGoal(it,goal,newUsageCursor()) }) return false
        if (startMonitoring()) return true
        endGoal(goal.id)
        return false
    }
    @Synchronized fun resumeGoal(id: String): Boolean {
        if (!hasUsage() || !hasNotifications() || store.state.value.goals.none { it.id==id }) return false
        if (!store.update { s ->
            if (s.goals.any { it.id==id && !it.active }) UsageAccounting.resumeGoal(s,id,newUsageCursor()) else s
        }) return false
        return startMonitoring()
    }
    @Synchronized fun startMonitoring(): Boolean {
        if(!hasUsage() || !hasNotifications() || store.state.value.goals.none { it.active }) return false
        if(!store.update { s -> if(s.usage.wallMs==0L) s.copy(usage=newUsageCursor(),monitorMessage="") else s.copy(monitorMessage="") }) return false
        return try { context.startForegroundService(monitorIntent); true }
        catch (_: Exception) { stopMonitoring(tr(R.string.ui_4b5df9d54f95, "系统暂时不允许启动监测，请保持禅在前台后重试。")); false }
    }
    @Synchronized fun endGoal(id: String) {
        val previous=store.state.value.goals.find { it.id==id }
        if (!store.update { UsageAccounting.endGoal(it,id) }) return
        if (previous!=null) cancelGoal(previous)
        if(store.state.value.goals.none { it.active }) { context.stopService(monitorIntent); notifications.cancel(101) }
    }
    @Synchronized fun snooze(id: String, expectedThreshold: Long? = null) {
        var previous: Goal?=null
        val saved=store.update { s -> s.copy(goals=s.goals.map { g ->
            if (g.id==id && g.active && (expectedThreshold==null || expectedThreshold==g.thresholdMs)) {
                previous=g
                g.copy(thresholdMs=g.usedMs+s.settings.snoozeDurationSeconds*1_000L,notified=false)
            } else g
        }) }
        if (saved) previous?.let(::cancelGoal)
    }
    /** Commit only after the rollback archive is safely written. No running work is displaced. */
    @Synchronized internal fun restoreSnapshot(next:AppState,beforeReplace:(AppState)->Unit):Boolean=synchronized(store){
        val restored=store.restoreBackup(next){current->
            beforeReplace(FocusLedger.advance(current,SystemClock.elapsedRealtime(),System.currentTimeMillis(),bootId(context),currentZone()))
        }
        if(!restored)return@synchronized false
        // The new idle generation makes any already-delivered alarm harmless.
        runCatching{scheduleTimer()}
        runCatching{TimerRepeater.stop(remove=true);notifications.cancelAll()}
        runCatching{context.stopService(monitorIntent)}
        runCatching{context.stopService(Intent(context,TodoOverlayService::class.java))}
        true
    }
    fun clearAll() {
        stopMonitoring()
        endTimer()
        TimerRepeater.stop(remove=true)
        notifications.cancelAll()
        if(store.clear()){
            ThemeCards.cleanUnused()
            context.zen().backups.clear()
            context.filesDir.listFiles()?.filter { it.name.startsWith("zen-state-damaged-") }?.forEach { it.delete() }
        }
    }
}

class ReminderReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        val app=context.zen(); val id=intent.getStringExtra("id") ?: ""
        if(intent.action=="timer")TimerDiagnostics.record(context,"alarm-received","generationMatches=${app.store.state.value.timer.generation==id}",
            source="alarm-receiver",generation=id,lateByMs=SystemClock.elapsedRealtime()-app.store.state.value.timer.deadlineMs)
        when(intent.action) {
            "timer" -> if(app.store.state.value.timer.generation==id && app.store.state.value.timer.status=="running") app.platform.settleTimer("alarm-receiver")
            "snooze" -> {
                val threshold=if (intent.hasExtra("threshold")) intent.getLongExtra("threshold",0)
                    else app.store.state.value.goals.find { it.id==id && it.notified }?.thresholdMs
                if (threshold!=null) app.platform.snooze(id,threshold)
            }
            "end-goal" -> app.platform.endGoal(id)
            "stop-timer-alert" -> TimerRepeater.stop(token=id)
            "stop-monitor" -> app.platform.stopMonitoring()
        }
    }
}
class RecoveryReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        val app=context.zen()
        app.platform.settleTimer("recovery:${intent.action}")
        app.platform.scheduleTimer()
        if(intent.action==Intent.ACTION_TIME_CHANGED) app.platform.stopMonitoring(tr(R.string.ui_d062b2861a40, "系统时间已调整，目标监测已暂停。请重新进入进行中的目标恢复。"))
    }
}

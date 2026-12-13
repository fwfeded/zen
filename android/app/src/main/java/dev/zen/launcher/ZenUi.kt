@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
package dev.zen.launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import java.time.*

val ZenSerif=FontFamily(Font(R.font.zen_serif))

/** A published state is immutable. Comparing two publications must not read their note archives. */
private class HomeSnapshot(val state:AppState) {
    override fun equals(other:Any?)=other is HomeSnapshot && state===other.state
    override fun hashCode()=System.identityHashCode(state)
}

@Composable private fun rememberHomeSnapshot(source:StateFlow<AppState>):State<HomeSnapshot> {
    val observed=remember(source){mutableStateOf(HomeSnapshot(source.value))}
    LaunchedEffect(source){
        // StateFlow also compares consecutive AppStates inside its collector.
        withContext(Dispatchers.Default){source.collect{observed.value=HomeSnapshot(it)}}
    }
    return observed
}

@Composable fun ZenRoot(a:MainActivity) {
    val backups=a.zen().backups
    val backupLanguage by remember(backups){backups.state.map{it.languageToApply}.distinctUntilChanged()}.collectAsState(null)
    LaunchedEffect(backupLanguage){backupLanguage?.let{tag->UiLanguage.choose(a,tag);backups.languageApplied()}}
    val observed=rememberHomeSnapshot(a.zen().store.state)
    val publication=observed.value
    val stored=publication.state
    val storeError by a.zen().store.error.collectAsState()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var active by remember { mutableStateOf(false) }
    var sceneInteraction by remember { mutableStateOf<SceneInteraction?>(null) }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle,observed) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        active=true
        try {
            coroutineScope {
                launch { while(true){a.weatherLocation.refresh();a.weather.fetch();delay(30_000)} }
                // Starting/pausing immediately restarts the ticker, even during its minute sleep.
                snapshotFlow{observed.value.state.timer.status=="running"}.collectLatest { running->
                    var lastSettlement=0L
                    while(true){
                        now=System.currentTimeMillis()
                        val elapsed=android.os.SystemClock.elapsedRealtime()
                        if(running&&elapsed-lastSettlement>=15_000){
                            lastSettlement=elapsed;a.perform({a.zen().platform.settleTimer("foreground-tick")})
                        }
                        delay(EnergyPolicy.tickDelay(running,now))
                    }
                }
            }
        }
        finally { active=false;a.perform({a.zen().platform.settleTimer("activity-leave")}) }
    } }
    val boot=remember(a) { bootId(a) }
    val s=remember(publication,now) {FocusLedger.advance(stored,android.os.SystemClock.elapsedRealtime(),now,boot,currentZone())}
    val quiet=FocusFlow.quiet(s)
    val showingCompletion=active&&stored.timer.status=="complete"&&!stored.timer.completionAcknowledged
    var expandedHome by rememberSaveable(s.timer.session){mutableStateOf(false)}
    LaunchedEffect(s.timer.status,stored.timer.generation) {
        if(s.timer.status=="complete"&&stored.timer.status=="running")a.perform({a.zen().platform.settleTimer("foreground-deadline")})
    }
    val dark=isNight(s,now);val p=palette(s.settings.theme,dark)
    val colors=remember(dark,p){if(dark)darkColorScheme(primary=p.accent,onPrimary=p.sky,surface=p.paper,onSurface=p.ink,background=p.sky,onBackground=p.ink,secondary=p.muted)
        else lightColorScheme(primary=p.accent,onPrimary=p.paper,surface=p.paper,onSurface=p.ink,background=p.sky,onBackground=p.ink,secondary=p.muted)}
    LaunchedEffect(dark,p.paper) {
        // Keep icon appearance and the three-button scrim on the same app theme.
        val status=if(dark)SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            else SystemBarStyle.light(android.graphics.Color.TRANSPARENT,android.graphics.Color.TRANSPARENT)
        val navigation=if(dark)SystemBarStyle.dark(p.paper.toArgb())
            else SystemBarStyle.light(p.paper.toArgb(),p.paper.toArgb())
        a.enableEdgeToEdge(statusBarStyle=status,navigationBarStyle=navigation)
    }
    val themed=remember(colors,p){colors.copy(primaryContainer=lerp(p.paper,p.accent,.16f),onPrimaryContainer=p.ink,
        secondaryContainer=lerp(p.paper,p.accent,.12f),onSecondaryContainer=p.ink,
        tertiary=p.accent,onTertiary=p.paper,tertiaryContainer=lerp(p.paper,p.accent,.12f),onTertiaryContainer=p.ink,
        surfaceVariant=lerp(p.paper,p.accent,.08f),onSurfaceVariant=p.muted,
        outline=p.muted.copy(alpha=.5f),outlineVariant=p.muted.copy(alpha=.2f),surfaceTint=p.accent,
        surfaceContainerLowest=p.paper,surfaceContainerLow=lerp(p.paper,p.accent,.03f),
        surfaceContainer=lerp(p.paper,p.accent,.05f),surfaceContainerHigh=lerp(p.paper,p.accent,.08f),surfaceContainerHighest=lerp(p.paper,p.accent,.12f))}
    MaterialTheme(colorScheme=themed) {
        // The completion dialog has its own window. Only that window should expose actions until dismissal.
        val windowSemantics=if(showingCompletion)Modifier.clearAndSetSemantics {} else Modifier
        Box(Modifier.fillMaxSize().then(windowSemantics).pointerInput(s.settings.motion,s.settings.energySaving,a.panel,quiet) {
            if(s.settings.motion && !s.settings.energySaving && a.panel.isEmpty()&&!quiet)awaitPointerEventScope {
                var start:Offset?=null
                var moved=false
                var startedAt=0L
                while(true){
                    val event=awaitPointerEvent(PointerEventPass.Final)
                    event.changes.forEach{change->
                        if(change.pressed&&!change.previousPressed){start=change.position;moved=event.changes.size>1;startedAt=System.nanoTime()}
                        val origin=start
                        if(origin!=null&&(change.position-origin).getDistance()>viewConfiguration.touchSlop)moved=true
                        if(!change.pressed&&change.previousPressed){
                            if(event.changes.size==1&&!moved&&System.nanoTime()-startedAt<500_000_000L&&size.width>0&&size.height>0)
                                sceneInteraction=SceneInteraction(change.position.x/size.width,change.position.y/size.height)
                            start=null
                        }
                    }
                }
            }
        }) {
            ZenHomeBackHandler(a)
            val covered=remember(a.panel){mutableStateOf(Rect.Zero)}
            // In portrait a full-width opaque sheet hides the middle of the desktop. Keep both
            // system bars and the rounded corners. Narrow or transparent sheets take the full path.
            val visible=if(a.panel.isNotEmpty()&&p.paper.alpha==1f)Modifier.drawWithContent {
                val area=covered.value
                val top=area.top+PanelTopRadius.toPx()+1f
                if(area.left<=0f&&area.right>=size.width&&area.bottom>top+1f){
                    clipRect(bottom=top){this@drawWithContent.drawContent()}
                    if(area.bottom<size.height)clipRect(top=area.bottom-1f){this@drawWithContent.drawContent()}
                }else drawContent()
            }else Modifier
            Box(Modifier.fillMaxSize().then(visible)){
                Landscape(stored,now,active,if(quiet)null else sceneInteraction,visible=!quiet && a.panel.isEmpty())
                Box(if(a.panel.isEmpty())Modifier else Modifier.clearAndSetSemantics {}) {
                    if(quiet&&!expandedHome)QuietFocusHome(a,s,p,dark){expandedHome=true}
                    else Home(a,s,now,dark,homePalette(s.settings.theme,dark,p),quiet){expandedHome=false}
                }
            }
            PlanningNoteSessionProvider(stored.notes,a){
                if(a.panel.isNotEmpty()) ZenPanel(a,s.settings.motion,p.paper,
                    Modifier.onGloballyPositioned { covered.value=it.boundsInRoot() }){
                    val panelTime=when(a.panel){
                        "weather","copy-source","quote-library"->now
                        else->now/60_000*60_000
                    }
                    Panels(a,stored,panelTime)
                }
            }
            val error=a.message.ifEmpty{storeError}
            if(error.isNotEmpty())Snackbar(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp),action={TextButton(onClick={a.message="";a.zen().store.error.value=""}){Text(tr(R.string.ui_de32e20193ad, "知道了"))}}){Text(error)}
        }
        if(showingCompletion) {
            val completedGeneration=stored.timer.generation
            AlertDialog(onDismissRequest={a.perform({a.zen().platform.acknowledgeTimer(completedGeneration)})},
                title={Text(if(stored.timer.mode=="focus")tr(R.string.ui_66ee968257ec, "专注完成")else tr(R.string.ui_91dcd1703b98, "休息结束"),fontFamily=ZenSerif)},
                text={Column{
                    Text(if(stored.timer.mode=="focus")tr(R.string.ui_df7640204fd4, "这一段已记入专注统计。歇一会儿吧。")else tr(R.string.ui_6bb239dcfc95, "准备好了，再开始专注。"))
                    if(stored.timer.mode=="focus"&&stored.timer.todoId!=null&&FocusFlow.rememberedTask(stored)?.id==stored.timer.todoId)
                        TextButton(onClick={a.perform({a.zen().platform.acknowledgeTimer(completedGeneration)},{a.panel="focus-note"})}){Text(tr(R.string.ui_dceac6bbdc4f, "记录下一步（可选）"))}
                }},
                confirmButton={TextButton(onClick={a.withTimerReadiness{a.perform({a.zen().platform.startAfterCompletion(completedGeneration)})}}){Text(if(stored.timer.mode=="focus")tr(R.string.ui_7d4beb773506, "开始休息")else tr(R.string.ui_033df8fb6e36, "开始专注"))}},
                dismissButton={TextButton(onClick={a.perform({a.zen().platform.acknowledgeTimer(completedGeneration)})}){Text(tr(R.string.ui_56f252b08c5a, "关闭提醒"))}})
        }
    }
}

/** Only the new page exists: no duplicate controls, stale routes or delayed click handlers. */
@Composable internal fun PanelArrival(route:String,motion:Boolean,content:@Composable ()->Unit) {
    key(route) {
        val arrival=remember { if(motion)Animatable(.86f) else null }
        val modifier=if(motion&&arrival!=null){
            LaunchedEffect(arrival){arrival.animateTo(1f,tween(160))}
            Modifier.graphicsLayer {
                alpha=arrival.value
                translationY=(1f-arrival.value)/.14f*6.dp.toPx()
            }
        }else Modifier
        Box(modifier) { content() }
    }
}
@Composable private fun HomePanelButton(kind:String,label:String,p:Palette,theme:String,open:()->Unit){
    PanelNavigationButton(kind,label,theme=theme,tint=p.muted,activeTint=p.ink,onClick=open)
}

/** Navigating can dispose a control on the next frame. Show focus/press in place instead of
 * starting an animation under the incoming screen. Keep the button's 48 dp target and role. */
@Composable internal fun PanelNavigationButton(
    kind:String,label:String,modifier:Modifier=Modifier,enabled:Boolean=true,theme:String="water",
    tint:Color=MaterialTheme.colorScheme.secondary,activeTint:Color=MaterialTheme.colorScheme.onSurface,
    onClick:()->Unit
){
    val input=remember { MutableInteractionSource() }
    val pressed by input.collectIsPressedAsState()
    val focused by input.collectIsFocusedAsState()
    val ink=when {
        !enabled -> tint.copy(alpha=.38f)
        pressed||focused -> activeTint
        else -> tint
    }
    Box(modifier.size(48.dp).clickable(enabled=enabled,interactionSource=input,indication=null,
        role=Role.Button,onClick=onClick).semantics{contentDescription=label},contentAlignment=Alignment.Center){
        LineIcon(kind,ink,theme)
    }
}

@Composable internal fun PanelCloseButton(onClose:()->Unit){
    val input=remember { MutableInteractionSource() }
    val pressed by input.collectIsPressedAsState()
    val focused by input.collectIsFocusedAsState()
    CompositionLocalProvider(LocalRippleConfiguration provides null){
        TextButton(onClick=onClose,interactionSource=input) {
            Text(tr(R.string.ui_3fd47edce45b,"关闭"),
                color=if(pressed||focused)MaterialTheme.colorScheme.onSurface else Color.Unspecified)
        }
    }
}

@Composable private fun Home(a:MainActivity,s:AppState,now:Long,dark:Boolean,p:Palette,canCollapse:Boolean=false,onCollapse:()->Unit={}) {
    val date=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault());val t=s.timer
    val weather=WeatherRules.sceneCategory(s.weather,now)
    val key=quoteScope(s.settings.theme,if(dark)"night" else "day",weather,s.settings.category)
    val rows=rememberLibraryRows(a,s,s.settings.theme,if(dark)"night"else"day",weather,s.settings.category,date.monthValue)
    val pool=rows.map{it.text}
    val copy=pool.getOrNull(ThemeQuotes.index(s.copyIndices[key]?:0,pool.size)).orEmpty()
    val painted=s.settings.theme in paintedThemes
    val readingPaper=if(painted)p.paper else null
    val caption=remember(s.weather,weather,WeatherRules.usable(s.weather,now),date.toLocalDate(),date.zone,UiLanguage.locale()){
        homeWeatherCaption(s.weather,now)
    }
    var timerBusy by remember { mutableStateOf(false) }
    fun toggle(){if(timerBusy)return;val start={timerBusy=true;a.perform({runCatching{a.zen().platform.toggleTimer()}.onFailure{a.zen().store.error.value=tr(R.string.ui_6b614b4ff406, "计时操作未完成，请重试。")}},{timerBusy=false})};if(t.status=="running")start()else a.withTimerReadiness(start)}
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),horizontalAlignment=Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max=480.dp).fillMaxWidth().heightIn(min=52.dp).padding(start=24.dp,end=12.dp),
            verticalAlignment=Alignment.CenterVertically) {
            if(canCollapse)TextButton(onClick=onCollapse,modifier=Modifier.weight(1f).testTag("collapse-home"),
                contentPadding=PaddingValues(horizontal=2.dp)){Text(tr(R.string.ui_77b797e7b179,"收起桌面"),fontSize=12.sp,color=p.muted)}
            else Text(tr(R.string.ui_c83f7e6e0056,"禅"),fontFamily=ZenSerif,fontSize=24.sp,color=p.ink,modifier=Modifier.weight(1f))
            HomePanelButton("todo",tr(R.string.plan_hub,"计划与笔记"),p,s.settings.theme){a.panel="todo"}
            HomePanelButton("stats",tr(R.string.ui_305471d2e26d,"专注统计"),p,s.settings.theme){a.panel="calendar"}
            HomePanelButton("search",tr(R.string.ui_4c2f7d4f1ced,"查找应用"),p,s.settings.theme){a.panel="search"}
            HomePanelButton("more",tr(R.string.ui_df3d58c7d84b,"设置"),p,s.settings.theme){a.panel="settings"}
        }
        BoxWithConstraints(Modifier.widthIn(max=480.dp).fillMaxWidth().weight(1f)) {
            val skyHeight=maxHeight*(4f/9f)
            val focusHeight=maxHeight-skyHeight
            val margin=maxWidth*.07f
            val contentWidth=maxWidth-margin*2f
            // Each region can outgrow its share for large type or long imported text.
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=margin)) {
                Box(Modifier.fillMaxWidth().heightIn(min=skyHeight),contentAlignment=Alignment.Center) {
                    HomeTimeWeather(date,caption,ThemeCards.base(s.settings.theme)=="dawn",p,readingPaper,contentWidth){a.panel="weather"}
                }
                Box(Modifier.fillMaxWidth().heightIn(min=focusHeight),contentAlignment=if(painted)Alignment.TopCenter else Alignment.Center) {
                    Column(Modifier.fillMaxWidth().padding(vertical=8.dp).homeReadingVeil(readingPaper),
                        horizontalAlignment=Alignment.CenterHorizontally) {
                        if(t.taskTitle.isNotBlank()&&t.status!="idle"){
                            Text(t.taskTitle,Modifier.padding(vertical=8.dp).testTag("focus-task"),fontFamily=ZenSerif,
                                fontSize=17.sp,lineHeight=27.sp,textAlign=TextAlign.Center,color=p.ink)
                        }else Box(Modifier.widthIn(max=300.dp).fillMaxWidth().heightIn(min=48.dp)
                            .combinedClickable(onClickLabel=tr(R.string.ui_933eeb893dc0,"换一句"),onLongClickLabel=tr(R.string.ui_dc495413b964,"查看文案出处"),
                                onLongClick={a.panel="copy-source"},onClick={a.editState{it.copy(copyIndices=it.copyIndices+(key to ThemeQuotes.next(it.copyIndices[key]?:0,pool.size)))}})
                            .padding(vertical=6.dp),contentAlignment=Alignment.Center){
                            Text(copy,Modifier.testTag("home-quote"),fontFamily=ZenSerif,fontSize=16.sp,lineHeight=28.sp,
                                letterSpacing=.5.sp,textAlign=TextAlign.Center,color=p.ink)
                        }
                        Spacer(Modifier.height(4.dp))
                        HomeFocusControls(t,s.settings.focusDurationSeconds,s.settings.theme,dark,p,timerBusy,
                            onToggle={toggle()},openTimer={a.panel="timer"},endTimer={a.perform({a.zen().platform.endTimer()})})
                    }
                }
            }
        }
        HomeAppDock(a,s,p)
        if(!s.settings.collapseHomeApps&&!painted)Spacer(Modifier.height(44.dp))
    }
}

/** Fixed in the safe area; opening the apps never changes the space used by home content. */
@Composable private fun HomeAppDock(a:MainActivity,s:AppState,p:Palette) {
    // Interaction feedback is independent of background motion. Compose still respects
    // the system duration scale, including the accessibility option to remove animations.
    val expansion by animateFloatAsState(if(a.homeAppsExpanded)1f else 0f,
        animationSpec=tween(280),label="dock-turn")
    Column(Modifier.widthIn(max=480.dp).fillMaxWidth().padding(horizontal=28.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().heightIn(min=homeAppsSlotHeight(s.settings,LocalDensity.current.fontScale).dp).testTag("home-apps-slot"),contentAlignment=Alignment.Center) {
            if(!s.settings.collapseHomeApps||a.homeAppsExpanded)PanelArrival("home-apps",s.settings.collapseHomeApps) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
                    if(s.settings.favorites.isEmpty())TextButton(onClick={a.panel="favorites"}){Text(tr(R.string.ui_a95011c4231d,"＋ 添加首页应用"),fontSize=13.sp,color=p.muted)}
                    else s.settings.favorites.forEach{pkg->val entry=a.apps.find{it.pkg==pkg}
                        Column(Modifier.weight(1f).heightIn(min=72.dp).combinedClickable(onClick={if(entry!=null)a.openApp(entry)else{a.message=tr(R.string.ui_f9869b0403ce,"此应用已不可用，可从管理中移除。");a.panel="favorites"}},onLongClick={a.panel="favorites"}).padding(vertical=8.dp),horizontalAlignment=Alignment.CenterHorizontally){
                            if(entry!=null)AppIcon(entry,Modifier.size(homeIconSize(s.settings).dp).testTag("home-app-icon"))else Text("○",fontSize=homeIconSize(s.settings).sp,color=p.muted)
                            Spacer(Modifier.height(10.dp));Text(entry?.name?:tr(R.string.ui_8cc1f144517d,"已不可用"),fontSize=11.sp,lineHeight=16.sp,textAlign=TextAlign.Center,color=p.ink,maxLines=2,overflow=TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        if(s.settings.collapseHomeApps)IconButton(onClick={a.homeAppsExpanded=!a.homeAppsExpanded},modifier=Modifier.size(48.dp).testTag("home-apps-toggle").semantics{
            contentDescription=if(a.homeAppsExpanded)tr(R.string.ui_6d92d91777ed,"收起应用")else tr(R.string.dock_expand,"展开应用")
            stateDescription=if(a.homeAppsExpanded)tr(R.string.ui_df647b73b990,"已展开")else tr(R.string.ui_ee60469308d3,"已折叠")
        }){
            Canvas(Modifier.size(22.dp).graphicsLayer{rotationZ=expansion*45f}.testTag("home-apps-dots")){
                val step=(3f+expansion*1.4f).dp.toPx()
                for(x in listOf(-1,1))for(y in listOf(-1,1))drawCircle(p.muted,1.3.dp.toPx(),center+Offset(x*step,y*step),style=Stroke(1.dp.toPx()))
            }
        }
    }
}
internal fun homeIconSize(settings:Settings)=settings.homeIconDp.coerceIn(28,44)
internal fun homeAppsSlotHeight(settings:Settings,fontScale:Float=1f)=homeIconSize(settings)+26+32*fontScale.coerceAtLeast(1f)
/** One semantic family; softness follows the scene without changing recognition. */
@Composable fun LineIcon(kind:String,color:Color,theme:String="water") { Canvas(Modifier.size(22.dp)) {
    val unit=size.width/24f;val stroke=1.35.dp.toPx()
    fun line(x:Float,y:Float,x2:Float,y2:Float)=drawLine(color,Offset(x*unit,y*unit),Offset(x2*unit,y2*unit),stroke,StrokeCap.Round)
    val radius=when(ThemeCards.base(theme)){"paper"->1.5f;"forest"->2.5f;"dawn"->5f;"dusk"->3f;else->4f}*unit
    fun path(data:String,alpha:Float=1f){
        val shape=PathParser().parsePathString(data).toPath()
        scale(unit,unit,pivot=Offset.Zero){drawPath(shape,color.copy(alpha=color.alpha*alpha),style=Stroke(width=1.3f,cap=StrokeCap.Round,join=StrokeJoin.Round))}
    }
    when(kind){
        "search"->{drawCircle(color,6.2f*unit,Offset(10.3f*unit,10.3f*unit),style=Stroke(stroke));line(15f,15f,20f,20f)}
        "floating-task"->{
            path("M6 8V6Q6 3.5 8.5 3.5H15.5Q18 3.5 18 6V8M6 16V18Q6 20.5 8.5 20.5H15.5Q18 20.5 18 18V16",.65f)
            path("M6 8H18Q21 8 21 11V13Q21 16 18 16H6Q3 16 3 13V11Q3 8 6 8ZM6.5 12L8 13.5L10.5 10.5M13 12H17")
        }
        "trash"->path("M4 6h16M9 6V4Q9 3 10 3H14Q15 3 15 4V6M6 6l1 13q.1 2 2 2h6q1.9 0 2 -2L18 6M10 10v7M14 10v7")
        "todo","notice"->{
            drawRoundRect(color,Offset(5*unit,3.5f*unit),androidx.compose.ui.geometry.Size(14*unit,17*unit),androidx.compose.ui.geometry.CornerRadius(radius),style=Stroke(stroke))
            path("M8 9l1.4 1.4L12 7.8M14 9h2M8 15h8")
        }
        "stats"->{
            path("M5 16.5v-4a1.5 1.5 0 0 1 3 0v4M10.5 16.5v-10a1.5 1.5 0 0 1 3 0v10M16 16.5v-6.5a1.5 1.5 0 0 1 3 0v6.5")
            path(when(ThemeCards.base(theme)){"water"->"M4 20Q8 19 12 20T20 20";"forest"->"M4 20Q12 19.5 20 20";"dawn"->"M4 20Q12 18.8 20 20";"dusk"->"M4 20Q9 20 12 19.3Q16 19.8 20 20";"paper"->"M4 20h16";else->"M4 20Q12 20.8 20 20"},.5f)
        }
        "close"->{line(6f,6f,18f,18f);line(18f,6f,6f,18f)}
        "back"->{line(14f,6f,8f,12f);line(8f,12f,14f,18f)}
        "next"->{line(10f,6f,16f,12f);line(16f,12f,10f,18f)}
        "plus"->{line(12f,5f,12f,19f);line(5f,12f,19f,12f)}
        "play"->{drawCircle(color.copy(alpha=.25f),10*unit,Offset(12*unit,12*unit),style=Stroke(stroke));path("M10 8L16 12L10 16Z")}
        "timer"->{drawCircle(color,8.5f*unit,Offset(12*unit,12*unit),style=Stroke(stroke));path("M12 6.5V12L15.5 14")}
        else->repeat(3){drawCircle(color,1.1.dp.toPx(),Offset((5+it*7)*unit,12*unit))}
    }
} }
@Composable fun AppIcon(entry:AppEntry,modifier:Modifier=Modifier){
    val pixels=with(LocalDensity.current){44.dp.roundToPx()}.coerceIn(72,192)
    val bitmap by produceState(AppIconCache.peek(entry,pixels),entry,pixels){
        value=runCatching{AppIconCache.load(entry,pixels)}.getOrNull()
    }
    val ready=bitmap
    if(ready!=null)Image(ready.asImageBitmap(),contentDescription=null,modifier=modifier)
    else Box(modifier)
}

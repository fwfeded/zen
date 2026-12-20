@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.zen.launcher

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import java.time.format.DateTimeFormatter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

private val RemovalSaver=Saver<PlanningRemoval?,String>(
    save={it?.let{item->Json.encodeToString(item)}},restore={runCatching{Json.decodeFromString<PlanningRemoval>(it)}.getOrNull()})
private val NoteSaver=Saver<PlanNote?,String>(
    save={it?.let{item->Json.encodeToString(item)}},restore={runCatching{Json.decodeFromString<PlanNote>(it)}.getOrNull()})

@Serializable internal data class QuickSubmission(
    val source:String,val text:String,val date:String,val listId:String?,val creatingList:Boolean,
    val id:String=UUID.randomUUID().toString(),val clearOnSuccess:Boolean=true
){
    // Activity recreation can resume the same submission before the first callback arrives.
    fun applyTo(state:AppState):AppState=when{
        creatingList && state.planLists.any{it.id==id}->state
        creatingList->PlanningTools.saveList(state,id,text)
        state.todos.any{it.id==id}->state
        else->PlanningTools.addTask(state,text,date,listId,id)
    }
}
/** The sheet is disposable. Keep its drafts and the in-flight submission with the activity. */
internal class QuickEntries {
    var drafts by mutableStateOf(mapOf<String,String>())
    var submitting by mutableStateOf<QuickSubmission?>(null)
    fun submit(a:MainActivity,request:QuickSubmission){
        submitting=request
        a.savePlanning(request::applyTo){ok->
            val current=submitting
            if(current?.id==request.id){
                if(ok&&current.clearOnSuccess&&drafts[request.source]==request.text)drafts=drafts-request.source
                submitting=null
            }
        }
    }
    fun save(out:Bundle){
        if(drafts.isNotEmpty())out.putBundle("quickDrafts",Bundle().apply{
            drafts.forEach{(key,text)->putString(key,text)}
        })
        submitting?.let{out.putString("quickPending",Json.encodeToString(it))}
    }
    fun restore(a:MainActivity,saved:Bundle){
        saved.getBundle("quickDrafts")?.let{bundle->
            drafts=bundle.keySet().associateWith{bundle.getString(it).orEmpty()}
        }
        // The stable submission ID makes a replay after recreation idempotent.
        saved.getString("quickPending")?.let{submit(a,Json.decodeFromString<QuickSubmission>(it))}
    }
}

private fun MainActivity.savePlanning(change:(AppState)->AppState,showError:Boolean=true,after:(Boolean)->Unit={}){
    var ok=false
    perform({ok=runCatching{zen().store.update(change)}.getOrDefault(false)},{
        if(!ok&&showError)message=tr(R.string.plan_save_failed,"未能保存，原记录保留。请重试。")
        after(ok)
    })
}

private data class DraftWrite(val value:Any,val needed:Boolean,val allowed:Boolean,val confirmDiscard:Boolean=false,val change:(AppState)->AppState)
private enum class SaveStatus { Quiet, Saving, Saved, Failed }

/** Reject the whole paste rather than silently saving only its first part. */
@Composable private fun limitedInput(limit:Int,change:(String)->Unit):(String)->Unit {
    val context=LocalContext.current
    val warning=remember(context,limit){lazy{
        android.widget.Toast.makeText(context,tr(R.string.plan_input_limit,"最多 %1\$d 个字符，本次输入未添加",limit),android.widget.Toast.LENGTH_SHORT)
    }}
    return {value->if(value.length<=limit)change(value) else warning.value.show()}
}

private class EditorAutoSave(
    private val capture:()->DraftWrite,
    private val mayNavigate:()->Boolean,
    private val write:((AppState)->AppState,(Boolean)->Unit)->Unit
){
    private var pending by mutableStateOf<DraftWrite?>(null)
    private var failed by mutableStateOf<Any?>(null)
    var confirmed by mutableStateOf<Any?>(null)
        private set
    private var afterSave:(()->Unit)?=null
    var blockedExit by mutableStateOf<(() -> Unit)?>(null)
    val hasPending get()=pending!=null

    fun status(draft:DraftWrite):SaveStatus=when{
        !draft.allowed->SaveStatus.Quiet
        hasPending->SaveStatus.Saving
        draft.needed&&failed==draft.value->SaveStatus.Failed
        draft.needed->SaveStatus.Saving
        confirmed==draft.value->SaveStatus.Saved
        else->SaveStatus.Quiet
    }

    fun flush(retry:Boolean=false,then:(()->Unit)?=null){
        if(then!=null&&!mayNavigate())return
        if(then!=null)afterSave=then
        // Read the input states here: a final keystroke can precede this call in the same frame.
        val draft=capture()
        if(!draft.allowed && draft.confirmDiscard && afterSave!=null){
            blockedExit=afterSave
            afterSave=null
            return
        }
        if(!draft.allowed||(!hasPending&&!draft.needed)){
            finishNavigation()
            return
        }
        if(pending?.value==draft.value)return
        if(!retry&&failed==draft.value){
            afterSave=null
            return
        }
        // A preceding queued write can still change the file even if the new input matches it now.
        pending=draft
        failed=null
        confirmed=null
        var changed=false
        write({state->draft.change(state).also{changed=it!=state}}){ok->
            if(pending!==draft)return@write
            pending=null
            if(capture().value!=draft.value){
                if(afterSave!=null)flush()
            }else if(ok){
                if(changed)confirmed=draft.value
                finishNavigation()
            }else{
                failed=draft.value
                afterSave=null
            }
        }
    }
    private fun finishNavigation(){
        val navigate=afterSave
        afterSave=null
        if(mayNavigate())navigate?.invoke()
    }
    fun clearConfirmation(){confirmed=null}
    fun dispose(){
        afterSave=null
        flush()
    }
}

@Composable private fun rememberEditorAutoSave(a:MainActivity,id:String,value:Any,capture:()->DraftWrite,mayNavigate:()->Boolean={true}):EditorAutoSave {
    val latest by rememberUpdatedState(capture)
    val navigate by rememberUpdatedState(mayNavigate)
    val saver=remember(a,id){EditorAutoSave({latest()},{navigate()}){change,after->a.savePlanning(change,showError=false,after=after)}}
    LaunchedEffect(saver,value){delay(400);saver.flush()}
    LaunchedEffect(saver,saver.confirmed){if(saver.confirmed!=null){delay(1600);saver.clearConfirmation()}}
    DisposableEffect(a,saver){
        val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_STOP)saver.flush()}
        a.lifecycle.addObserver(observer)
        onDispose{a.lifecycle.removeObserver(observer);saver.dispose()}
    }
    return saver
}

@Composable private fun PlanningSaveStatus(status:SaveStatus,tag:String,retry:()->Unit){
    when(status){
        SaveStatus.Quiet->Unit
        SaveStatus.Failed->Row(verticalAlignment=Alignment.CenterVertically){
            Text(tr(R.string.plan_unsaved,"未能保存"),Modifier.weight(1f,fill=false).testTag(tag),fontSize=12.sp,color=MaterialTheme.colorScheme.error)
            TextButton(onClick=retry,modifier=Modifier.testTag("planning-save-retry")){Text(tr(R.string.plan_retry,"重试"))}
        }
        else->Text(if(status==SaveStatus.Saved)tr(R.string.plan_saved,"已保存")else tr(R.string.plan_saving,"保存中…"),
            Modifier.testTag(tag).padding(vertical=6.dp),fontSize=12.sp,color=MaterialTheme.colorScheme.secondary)
    }
}

private fun planningDate(value:String):String=if(value.isEmpty())tr(R.string.plan_unscheduled,"未安排") else value
private fun pickPlanningDate(a:MainActivity,current:String,onDate:(String)->Unit){
    val date=runCatching{LocalDate.parse(current)}.getOrDefault(LocalDate.now())
    android.app.DatePickerDialog(a,{_,y,m,d->onDate(LocalDate.of(y,m+1,d).toString())},date.year,date.monthValue-1,date.dayOfMonth).show()
}

@Composable private fun PlanningHeader(a:MainActivity,title:String,onBack:(()->Unit)?=null,more:(()->Unit)?=null,
    overlayShortcut:Boolean=false,actions:(@Composable ()->Unit)?=null,onClose:()->Unit={a.panel=""}){
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
        if(onBack!=null)PanelNavigationButton("back",tr(R.string.ui_b6050ccef309,"返回上一页"),
            Modifier.testTag("planning-back"),onClick=onBack)
        Text(title,Modifier.weight(1f).semantics{heading()},fontFamily=ZenSerif,
            fontSize=if(actions==null)22.sp else 18.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
        if(more!=null)IconButton(onClick=more,modifier=Modifier.testTag("planning-more").semantics{
            contentDescription=if(overlayShortcut)tr(R.string.overlay_title,"跨应用待办")else tr(R.string.plan_edit_list,"编辑列表")
        }){LineIcon(if(overlayShortcut)"floating-task" else "more",MaterialTheme.colorScheme.onSurface)}
        if(actions!=null){
            actions()
            IconButton(onClick=onClose,modifier=Modifier.testTag("planning-close-task").semantics{
                contentDescription=tr(R.string.ui_e453bb7ac8e1,"关闭面板")
            }){LineIcon("close",MaterialTheme.colorScheme.onSurface)}
        }else PanelCloseButton(onClose)
    }
}

@Composable private fun PlanningEditorNavigation(saver:EditorAutoSave,back:()->Unit){
    val dismissal=LocalPanelDismissal.current
    DisposableEffect(dismissal,saver){
        val guard:(()->Unit)->Unit={close->saver.flush(then=close)}
        dismissal?.beforeClose=guard
        onDispose{if(dismissal!=null&&dismissal.beforeClose===guard)dismissal.beforeClose=null}
    }
    BackHandler{saver.flush(then=back)}
}

// List.equals and List.hashCode can traverse a disk-backed snapshot.
private class NoteSnapshotKey(private val notes:List<PlanNote>) {
    override fun equals(other:Any?)=other is NoteSnapshotKey && notes===other.notes
    override fun hashCode()=System.identityHashCode(notes)
}

private data class NoteFilter(val listId:String?=null,val taskId:String?=null,val text:String=""){
    val isDefault get()=listId==null && taskId==null && text.isEmpty()
}
private data class NoteLookup(val id:String,val note:PlanNote?)

// A lookup, including a confirmed absence, is valid only for the exact immutable note collection.
private class NoteRevision(val source:List<PlanNote>,val note:PlanNote?)
private class EditingNote(val id:String){
    var actionPending by mutableStateOf(false)
    @Volatile var observed:NoteRevision?=null
    @Volatile private var write:Pair<NoteRevision,NoteRevision>?=null

    fun at(source:List<PlanNote>):NoteRevision?{
        val versions=write
        return versions?.second?.takeIf{it.source===source}
            ?:versions?.first?.takeIf{it.source===source}
            ?:observed?.takeIf{it.source===source}
    }

    // Runs on the serial store worker. Publication may reach Compose before the main-thread callback.
    fun update(current:AppState,change:(PlanNote?)->AppState):Pair<AppState,PlanNote?>{
        val before=at(current.notes)?:NoteRevision(current.notes,readPlanningNote(current.notes,id))
        val next=change(before.note)
        val after=if(next.notes===current.notes)before else NoteRevision(next.notes,readPlanningNote(next.notes,id))
        write=before to after
        return next to after.note
    }
}
internal class NoteListEntry(val note:PlanNote) {
    val preview=notePreview(note.body)
}

internal class NoteResults(val rows:PlanningNoteRows,val firstRows:List<NoteListEntry?>){
    // Main-thread only and scoped to one immutable result, including its filter and sort order.
    // Returning to a deep viewport can now draw synchronously without launching an IO job per row.
    private val recent=object:LinkedHashMap<Int,NoteListEntry>(40,.75f,true){
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<Int,NoteListEntry>?)=size>32
    }
    fun cached(index:Int)=firstRows.getOrNull(index)?:recent[index]
    suspend fun load(index:Int):NoteListEntry=cached(index)?:withContext(Dispatchers.IO){
        NoteListEntry(rows[index])
    }.also{recent[index]=it}

}

internal class PlanningNoteSession(val source:List<PlanNote>){
    var firstPage by mutableStateOf<NoteResults?>(null)
        private set
    var firstPageFailed by mutableStateOf(false)
    var lastOpened:PlanNote?=null
    private var firstPageJob:Job?=null

    fun requestFirstPage(scope:CoroutineScope,retryFailed:Boolean=false){
        if(firstPage!=null||firstPageJob?.isActive==true||(firstPageFailed&&!retryFailed))return
        firstPageFailed=false
        firstPageJob=scope.launch(start=CoroutineStart.UNDISPATCHED){
            try{firstPage=readNoteRows(source,NoteFilter())}
            catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){firstPageFailed=true}
        }
    }
}
private val LocalPlanningNoteSession=staticCompositionLocalOf<PlanningNoteSession?>{null}

@Composable internal fun PlanningNoteSessionProvider(notes:List<PlanNote>,activity:MainActivity?=null,content:@Composable ()->Unit){
    val session=remember(NoteSnapshotKey(notes),activity){activity?.planningNoteSession(notes)?:PlanningNoteSession(notes)}
    CompositionLocalProvider(LocalPlanningNoteSession provides session,content=content)
}

private suspend fun readNoteRows(source:List<PlanNote>,filter:NoteFilter):NoteResults=withContext(Dispatchers.IO){
    fun read():NoteResults{
        val rows=planningNoteRows(source,filter.listId,filter.taskId,filter.text)
        // A 650 dp panel fits at most 14 single-line rows. Subsequent rows load as they appear.
        return NoteResults(rows,List(minOf(16,rows.size)){index->
            try{NoteListEntry(rows[index])}catch(_:NoteReadException){null}
        })
    }
    if(filter.isDefault)PerformanceTrace.measure("notes.firstPage",::read)else read()
}

private class PlanningNoteArchive(private val session:PlanningNoteSession) {
    private val source get()=session.source
    var firstPageFailed:Boolean
        get()=session.firstPageFailed
        set(value){session.firstPageFailed=value}
    private var filtered by mutableStateOf<Pair<NoteFilter,NoteResults>?>(null)
    var selected by mutableStateOf<NoteLookup?>(null)
    var counts by mutableStateOf<Map<String?,Int>?>(null)
        private set

    fun rows(filter:NoteFilter)=if(filter.isDefault)session.firstPage else filtered?.takeIf{it.first==filter}?.second

    fun requestFirstPage(scope:CoroutineScope)=session.requestFirstPage(scope)

    suspend fun browse(filter:NoteFilter){
        filtered=filter to readNoteRows(source,filter)
    }

    fun selectedRecord(id:String):NoteLookup?{
        selected?.takeIf{it.id==id}?.let{return it}
        val existing=session.lastOpened?.takeIf{it.id==id}?:session.firstPage?.firstRows?.firstOrNull{it?.note?.id==id}?.note
        return existing?.let{NoteLookup(id,it)}
    }

    fun select(id:String,note:PlanNote?){
        selected=NoteLookup(id,note)
        if(note!=null)session.lastOpened=note
    }

    suspend fun open(id:String){
        select(id,withContext(Dispatchers.IO){readPlanningNote(source,id)})
    }

    suspend fun loadCounts(){
        counts=withContext(Dispatchers.IO){planningNoteCounts(source)}
    }
}

@Composable private fun PlanningNotesStatus(failed:Boolean,retry:()->Unit){
    if(failed)Row(verticalAlignment=Alignment.CenterVertically){
        Text(tr(R.string.plan_read_notes_failed,"未能读取笔记"),Modifier.weight(1f),color=MaterialTheme.colorScheme.error)
        TextButton(onClick=retry){Text(tr(R.string.plan_retry,"重试"))}
    }else Text(tr(R.string.plan_loading_notes,"正在读取笔记"),Modifier.padding(vertical=16.dp),
        fontSize=13.sp,color=MaterialTheme.colorScheme.secondary)
}

private fun LazyListScope.planningNotes(results:NoteResults,papers:PaperSet,open:(PlanNote)->Unit){
    // LazyColumn indexes more than 100 offscreen keys during layout. Reading IDs here
    // touches the mapped file on the UI thread. Rows are immutable for one result, and
    // their local state, load jobs and saved return position are already scoped below.
    items(results.rows.size,contentType={ "planning-note" }){index->
        val initial=results.cached(index)
        if(initial!=null)PlanningNoteRow(initial,papers){open(initial.note)}
        else {
            var loaded by remember(results,index){mutableStateOf<NoteListEntry?>(null)}
            var failed by remember(results,index){mutableStateOf(false)}
            val note=loaded
            if(note!=null)PlanningNoteRow(note,papers){open(note.note)}
            else {
                if(!failed)LaunchedEffect(results,index){
                    try{loaded=results.load(index)}
                    catch(cancelled:CancellationException){throw cancelled}
                    catch(_:Exception){failed=true}
                }
                PlanningNotesStatus(failed){failed=false}
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable fun PlanningPanel(a:MainActivity,s:AppState,now:Long){
    val today=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    val prefs=remember{a.getSharedPreferences("planning-ui",0)}
    var tab by rememberSaveable{mutableStateOf(prefs.getString("tab","plan")?.takeIf{it in listOf("plan","tasks","lists","notes")}?:"plan")}
    val entries=a.quickEntries
    val drafts=entries.drafts
    val submitting=entries.submitting
    var selectedDay by rememberSaveable{mutableStateOf<String?>(null)}
    var previousToday by rememberSaveable{mutableStateOf(today)}
    // A midnight rollover must not silently redirect text already typed for yesterday.
    val pinnedDraft=previousToday.takeIf{it!=today&&!drafts["plan/home/$it"].isNullOrEmpty()}
    val date=selectedDay?:pinnedDraft?:today
    if(previousToday!=today)SideEffect{
        if(selectedDay==null)selectedDay=pinnedDraft
        previousToday=today
    }
    var path by rememberSaveable{mutableStateOf(listOf("home"))}
    val route=path.last()
    val quickDate=if(tab=="plan"&&route=="home")date else ""
    val draftKey=if(quickDate.isNotEmpty())"plan/home/$quickDate" else "$tab/$route"
    val draft=drafts[draftKey].orEmpty()
    val viewStates=rememberSaveableStateHolder()
    val notesListState=rememberLazyListState()
    var notesReturnPosition by rememberSaveable{mutableStateOf<IntArray?>(null)}
    var taskFilter by rememberSaveable{mutableStateOf("all")}
    var searching by rememberSaveable{mutableStateOf(false)}
    var query by rememberSaveable{mutableStateOf("")}
    var pendingNote by rememberSaveable(stateSaver=NoteSaver){mutableStateOf<PlanNote?>(null)}
    var removal by rememberSaveable(stateSaver=RemovalSaver){mutableStateOf<PlanningRemoval?>(null)}
    var editListId by rememberSaveable{mutableStateOf<String?>(null)}
    var overlayOptions by rememberSaveable{mutableStateOf(false)}
    val key=route.substringAfter('/',"")
    val shared=LocalPlanningNoteSession.current
    val archive=remember(NoteSnapshotKey(s.notes),shared){
        PlanningNoteArchive(shared?.takeIf{it.source===s.notes}?:PlanningNoteSession(s.notes))
    }
    val archiveScope=androidx.compose.runtime.key(archive){rememberCoroutineScope()}
    if(route=="home"&&tab=="plan"&&s.notes is IndexedStoredNotes&&a.planningTarget==null){
        // A restored planning panel can appear without going through the activity's open action.
        LaunchedEffect(archive){archive.requestFirstPage(archiveScope)}
    }
    val isList=route.startsWith("list/")
    val task=if(route.startsWith("task/"))s.todos.find{it.id==key}else null
    val noteDetail=route.startsWith("note/")
    val noteFilter=when {
        isList->NoteFilter(listId=key)
        task!=null->NoteFilter(taskId=task.id)
        route=="home"&&tab=="notes"->NoteFilter(text=query)
        else->null
    }
    val papers=rememberPapers(s.planLists)
    val showCounts=route=="home" && tab=="lists" && s.planLists.isNotEmpty()
    val emptyArchive=(noteFilter!=null || noteDetail || showCounts) && s.notes.isEmpty()
    val visibleNotes=noteFilter?.let{archive.rows(it)}
    val editing=if(noteDetail)remember(key){EditingNote(key)}else null
    val selectedNote=if(noteDetail)archive.selectedRecord(key)else null
    val detail=editing?.at(s.notes)?:if(noteDetail)remember(archive,key,selectedNote,emptyArchive){
        if(selectedNote!=null||emptyArchive)NoteRevision(s.notes,selectedNote?.note)else null
    }else null
    if(editing!=null&&detail!=null)SideEffect{
        if(detail.note!=null||!editing.actionPending)editing.observed=detail
        if(detail.note!=null&&pendingNote?.id==key)pendingNote=null
    }
    var readFailed by remember(archive,route,tab,query){mutableStateOf(false)}
    val failed=readFailed || (noteFilter?.isDefault==true && archive.firstPageFailed)
    fun retry(){readFailed=false;archive.firstPageFailed=false}
    val needsRead=(noteFilter!=null&&visibleNotes==null)||(noteDetail&&detail==null)||(showCounts&&archive.counts==null)
    if(needsRead && !emptyArchive && !failed){
        LaunchedEffect(archive,route,noteFilter,showCounts){
            try{
                when{
                    noteFilter?.isDefault==true->archive.requestFirstPage(archiveScope)
                    noteFilter!=null && visibleNotes==null->archive.browse(noteFilter)
                    noteDetail && detail==null->archive.open(key)
                    showCounts && archive.counts==null->archive.loadCounts()
                }
            }catch(cancelled:CancellationException){throw cancelled}
            catch(_:Exception){readFailed=true}
        }
    }
    val focus=LocalFocusManager.current
    val keyboard=LocalSoftwareKeyboardController.current
    val searchFocus=remember{FocusRequester()}
    var requestSearchFocus by remember{mutableStateOf(false)}
    // Validate the search buffer while the keyboard opens, never during cold launch.
    if(searching && tab=="notes" && route=="home" && s.notes is IndexedStoredNotes){
        LaunchedEffect(archive){
            withContext(Dispatchers.IO){
                try{s.notes.prepareSearch()}catch(_:NoteReadException){ /* Real queries retry and report failures. */ }
            }
        }
    }
    fun rememberNotesPosition(){
        if(route=="home"&&tab=="notes"&&visibleNotes!=null)
            notesReturnPosition=intArrayOf(notesListState.firstVisibleItemIndex,notesListState.firstVisibleItemScrollOffset)
    }
    fun navigate(next:String){rememberNotesPosition();focus.clearFocus();keyboard?.hide();path=path+next}
    fun back(){focus.clearFocus();keyboard?.hide();if(path.size>1)path=path.dropLast(1)else a.backFromPanel()}
    fun newNote(listId:String?=null,taskId:String?=null){val n=PlanNote(listId=listId,taskId=taskId);pendingNote=n;archive.select(n.id,null);navigate("note/${n.id}")}
    fun openNote(note:PlanNote){archive.select(note.id,note);navigate("note/${note.id}")}
    fun remove(kind:String,id:String,noteDraft:PlanNote?=null,allowNew:Boolean=false,after:(Boolean)->Unit={}){
        if(kind=="task"&&PlanningTools.taskInProgress(s,id)){a.message=tr(R.string.plan_end_first,"请先结束当前专注。");after(false);return}
        var undo:PlanningRemoval?=null
        a.savePlanning({current->
            val result=when(kind){"task"->PlanningTools.removeTask(current,id);"list"->PlanningTools.removeList(current,id)
                else->PlanningTools.removeNoteDraft(current,requireNotNull(noteDraft),allowNew)}
            undo=result.second
            result.first
        }){ok->
            if(ok){
                if(undo!=null)removal=undo
                if(path.lastOrNull()==route)back()
            }
            after(ok)
        }
    }
    if(path.size>1)BackHandler{back()}
    val target=a.planningTarget
    LaunchedEffect(target){if(target!=null){selectedDay=s.todos.find{it.id==target}?.date?.ifEmpty{today}?:today;tab="plan";path=listOf("home","task/$target");a.planningTarget=null}}

    // Keep all four tabs on one baseline. Only the body scrolls, including during asynchronous reads.
    val agendaSize=remember(s.todos,today){s.todos.count{it.date==today}}
    val panelHeight=when{
        route!="home" || androidx.compose.ui.platform.LocalDensity.current.fontScale>1.25f -> 650.dp
        agendaSize<=1 && s.notes.size<=2 && s.planLists.size<=2 && s.todos.size<=2 -> 408.dp
        agendaSize<=1 && s.notes.size<10 && s.todos.size<6 -> 460.dp
        agendaSize<=3 && s.notes.size<10 && s.todos.size<6 -> 540.dp
        else -> 650.dp
    }
    Column(Modifier.fillMaxWidth().heightIn(max=panelHeight).testTag("planning-panel")){
        when {
            route.startsWith("task/")-> {
                if(task==null){
                    PlanningHeader(a,tr(R.string.plan_task_details,"任务详情"),{back()})
                    Text(tr(R.string.plan_missing,"记录已移除。"))
                }else PlanningTaskEditor(a,s,task,visibleNotes,emptyArchive,failed,onRetry=::retry,onBack={back()},
                    onNote=::openNote,onNewNote={newNote(task.listId,task.id)},onDelete={result->remove("task",task.id,after=result)})
            }
            editing!=null-> {
                // A new archive generation is resolved in the background. Keep the field, focus and
                // input session alive while that lookup or the current note action finishes.
                val saved=detail?.note?:if(detail==null||editing.actionPending)editing.observed?.note else null
                // After returning from another screen, a formerly new note may already be saved.
                val newDraft=pendingNote?.takeIf{it.id==key&&(detail!=null||editing.observed!=null)}
                val note=saved?:newDraft
                if(note!=null){
                    PlanningNoteEditor(a,s,editing,note,saved,onBack={if(path.lastOrNull()==route)back()},
                        onTask={if(path.lastOrNull()==route){
                            if(pendingNote?.id==key&&editing.at(a.zen().store.state.value.notes)?.note!=null)pendingNote=null
                            navigate("task/$it")
                        }},
                        onDelete={draft,allowNew,result->remove("note",note.id,draft,allowNew,result)})
                }else if(detail==null){
                    PlanningHeader(a,tr(R.string.plan_tab_notes,"笔记"),{back()})
                    PlanningNotesStatus(failed,::retry)
                }else{
                    PlanningHeader(a,tr(R.string.plan_tab_notes,"笔记"),{back()})
                    Text(tr(R.string.plan_missing,"记录已移除。"))
                }
            }
            else -> {
                val list=if(route.startsWith("list/"))s.planLists.find{it.id==key}else null
                // Leave the tabs and the results reachable even when the IME takes half the screen.
                val typingSearch=!isList && tab=="notes" && searching && WindowInsets.isImeVisible
                // Keep the input and the current destination visible on short IME windows.
                val typingQuick=WindowInsets.isImeVisible && (isList||tab!="notes")
                val available=if(typingQuick)with(LocalDensity.current){
                    (LocalWindowInfo.current.containerSize.height-WindowInsets.ime.getBottom(this)).toDp()
                }else androidx.compose.ui.unit.Dp.Infinity
                val compact=available<360.dp
                val minimal=available<310.dp
                if(!typingSearch&&!compact)PlanningHeader(a,if(isList)list?.name?:tr(R.string.plan_tab_lists,"列表")else tr(R.string.plan_hub,"计划与笔记"),
                    onBack=if(isList)({back()})else if(a.hasParentPanel)({a.backFromPanel()})else null,
                    more={if(isList)editListId=list?.id else overlayOptions=true},overlayShortcut=!isList)
                if(!isList){
                    val tabs=listOf("plan" to tr(R.string.plan_tab_plan,"计划"),"tasks" to tr(R.string.plan_tab_tasks,"任务"),
                        "lists" to tr(R.string.plan_tab_lists,"列表"),"notes" to tr(R.string.plan_tab_notes,"笔记"))
                    if(!minimal)PlanningTabs(tabs,tab){id->
                        if(id!=tab){
                            rememberNotesPosition()
                            if(id=="notes"&&query.isEmpty()&&s.notes.isNotEmpty())archive.requestFirstPage(archiveScope)
                            tab=id;prefs.edit().putString("tab",id).apply();focus.clearFocus()
                        }
                    }
                    if(tab=="plan")Row(Modifier.fillMaxWidth().testTag("planning-datebar"),verticalAlignment=Alignment.CenterVertically){
                        IconButton(onClick={selectedDay=LocalDate.parse(date).minusDays(1).toString()},modifier=Modifier.semantics{contentDescription=tr(R.string.ui_8b0f9494ec48,"前一天")}){LineIcon("back",MaterialTheme.colorScheme.secondary)}
                        TextButton(onClick={pickPlanningDate(a,date){selectedDay=it}},modifier=Modifier.weight(1f).testTag("planning-date"),
                            contentPadding=PaddingValues(horizontal=2.dp)){
                            val label=if(date==today)tr(R.string.plan_today_date,"今天 · %1\$s",date.substringAfter('-').replace('-','.')) else date
                            Text(label,Modifier.fillMaxWidth(),textAlign=TextAlign.Center)
                        }
                        if(date!=today)TextButton(onClick={selectedDay=null},contentPadding=PaddingValues(horizontal=2.dp)){
                            Text(tr(R.string.plan_today,"今天"))
                        }
                        IconButton(onClick={selectedDay=LocalDate.parse(date).plusDays(1).toString()},modifier=Modifier.testTag("planning-next-day").semantics{contentDescription=tr(R.string.ui_af19ac0d4d33,"后一天")}){LineIcon("next",MaterialTheme.colorScheme.secondary)}
                    }
                    if(tab=="plan")PlanWeek(date){selectedDay=it}
                    if(tab=="tasks"&&!minimal)Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        listOf("all" to tr(R.string.plan_all,"全部"),"inbox" to tr(R.string.plan_unscheduled,"未安排")).forEach{(id,label)->
                            FilterChip(taskFilter==id,onClick={taskFilter=id},label={Text(label)},modifier=Modifier.testTag("planning-filter-$id"))}
                    }
                    if(tab=="notes")Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        if(searching){
                            val hint=tr(R.string.plan_search_notes,"搜索笔记")
                            val colors=MaterialTheme.colorScheme
                            BasicTextField(query,{query=it},Modifier.weight(1f).focusRequester(searchFocus)
                                .testTag("planning-note-search").semantics{contentDescription=hint},
                                singleLine=true,textStyle=MaterialTheme.typography.bodyLarge.copy(color=colors.onSurface),
                                cursorBrush=SolidColor(colors.primary),
                                keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),
                                keyboardActions=KeyboardActions(onSearch={focus.clearFocus();keyboard?.hide()}),
                                decorationBox={inner->
                                    Box(Modifier.fillMaxWidth().heightIn(min=48.dp)
                                        .background(colors.onSurface.copy(alpha=.07f),RoundedCornerShape(14.dp))
                                        .padding(horizontal=14.dp,vertical=8.dp),contentAlignment=Alignment.CenterStart){
                                        if(query.isEmpty())Text(hint,Modifier.clearAndSetSemantics{},color=colors.secondary)
                                        inner()
                                    }
                                })
                            if(requestSearchFocus)LaunchedEffect(Unit){
                                requestSearchFocus=false
                                searchFocus.requestFocus()
                                keyboard?.show()
                            }
                        }else Text(tr(R.string.plan_list_note_count,"笔记 %1\$d",s.notes.size),
                            Modifier.weight(1f),color=MaterialTheme.colorScheme.secondary,fontSize=13.sp)
                        IconButton(onClick={
                            searching=!searching
                            requestSearchFocus=searching
                            if(!searching){query="";focus.clearFocus();keyboard?.hide()}
                        },modifier=Modifier.testTag("planning-search").semantics{
                            contentDescription=if(searching)tr(R.string.plan_close_search,"关闭搜索")else tr(R.string.plan_search_notes,"搜索笔记")
                        }){LineIcon(if(searching)"close" else "search",MaterialTheme.colorScheme.secondary)}
                        if(!searching)PanelNavigationButton("write",tr(R.string.plan_write_note,"写笔记"),
                            modifier=Modifier.testTag("planning-new-note"),onClick={newNote()})
                    }
                }
                val taskGroups=if(isList||tab=="plan"||tab=="tasks")remember(s.todos,tab,date,taskFilter,key,isList){
                    s.todos.filter{t->when{
                        isList->t.listId==key
                        tab=="plan"->t.date==date
                        else->taskFilter!="inbox"||t.date.isEmpty()
                    }}.partition{!it.done}
                }else null
                val noteQuery=noteFilter?.text.orEmpty()
                val older=if(!isList&&tab=="plan"&&date==today)remember(s.todos,today){
                    s.todos.filter{!it.done&&it.date.isNotEmpty()&&it.date<today}.sortedBy{it.date}
                }else emptyList()
                val listTasks=if(showCounts)remember(s.todos){s.todos.groupingBy{it.listId}.eachCount()}else emptyMap()
                val listCompleted=if(showCounts)remember(s.todos){s.todos.filter{it.done}.groupingBy{it.listId}.eachCount()}else emptyMap()
                val listNotes=if(emptyArchive)emptyMap()else archive.counts
                // A lazy content provider may be measured after the user has already changed tabs.
                val listTab=tab
                val contentKey=when {isList->route;listTab=="plan"->"plan/$date";listTab=="tasks"->"tasks/$taskFilter";else->listTab}
                viewStates.SaveableStateProvider(contentKey){
                val state=if(contentKey=="notes")notesListState else rememberLazyListState()
                var doneOpen by rememberSaveable{mutableStateOf(false)}
                var pendingOpen by rememberSaveable{mutableStateOf(false)}
                var scrollQuery by rememberSaveable{mutableStateOf(noteQuery)}
                LaunchedEffect(noteQuery){if(scrollQuery!=noteQuery){state.scrollToItem(0);scrollQuery=noteQuery}}
                // A temporary loading row must not clamp a restored deep scroll position to zero.
                val loadingRows=(isList||listTab=="notes")&&!emptyArchive&&visibleNotes==null
                val displayedState=if(loadingRows)rememberLazyListState() else state
                if(contentKey=="notes"&&visibleNotes!=null)notesReturnPosition?.let{position->
                    SideEffect{
                        // The edited note can now sort first. Restore the viewport the user left.
                        state.requestScrollToItem(position[0].coerceAtMost((visibleNotes.rows.size-1).coerceAtLeast(0)),position[1])
                        notesReturnPosition=null
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f,fill=!isList||loadingRows).heightIn(min=108.dp)
                    .testTag("planning-content"),state=displayedState,verticalArrangement=Arrangement.spacedBy(8.dp)){
                    if(taskGroups!=null){
                        val (active,complete)=taskGroups
                        items(active,key={"task-${it.id}"}){task->PlanningTaskRow(a,s,task,papers,showDate=isList||listTab=="tasks",onEdit={navigate("task/${task.id}")})}
                        if(active.isEmpty()&&complete.isEmpty()&&older.isEmpty())item{PlanningEmpty(tr(R.string.plan_no_tasks,"暂无任务"))}
                        if(complete.isNotEmpty()){
                            item{TextButton(onClick={doneOpen=!doneOpen},modifier=Modifier.testTag("planning-completed")){Text(tr(R.string.plan_completed_count,"已完成 %1\$d",complete.size))}}
                            if(doneOpen)items(complete,key={"task-${it.id}"}){task->PlanningTaskRow(a,s,task,papers,showDate=isList||tab=="tasks",onEdit={navigate("task/${task.id}")})}
                        }
                        if(!isList&&listTab=="plan"&&older.isNotEmpty()){
                            item{TextButton(onClick={pendingOpen=!pendingOpen},modifier=Modifier.testTag("planning-earlier")){Text(tr(R.string.plan_earlier_count,"之前未完成 %1\$d",older.size))}}
                            if(pendingOpen)items(older,key={"older-${it.id}"}){task->Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                                Column(Modifier.weight(1f).clickable{navigate("task/${task.id}")}.padding(vertical=8.dp)){Text(task.text,fontSize=14.sp);Text(task.date,fontSize=12.sp,color=MaterialTheme.colorScheme.secondary)}
                                TextButton(onClick={a.savePlanning({DailyTools.moveTodo(it,task.id,today)})}){Text(tr(R.string.ui_246d6e031bff,"移到今天"))}
                            }}
                        }
                    }
                    if(!isList&&listTab=="lists"){
                        if(s.planLists.isEmpty())item{PlanningEmpty(tr(R.string.plan_no_lists,"用列表整理任务和笔记"))}
                        if(showCounts&&listNotes==null)item{PlanningNotesStatus(failed,::retry)}
                        items(s.planLists,key={"list-${it.id}"}){entry->
                            val tasks=listTasks[entry.id]?:0;val noteCount=listNotes?.get(entry.id)?:0
                            val summary=buildList{
                                if(tasks>0)add(tr(R.string.plan_list_task_count,"任务 %1\$d/%2\$d",listCompleted[entry.id]?:0,tasks))
                                if(noteCount>0)add(tr(R.string.plan_list_note_count,"笔记 %1\$d",noteCount))
                            }.joinToString(" · ").ifEmpty{if(listNotes==null)""else tr(R.string.plan_list_empty,"空列表")}
                            Row(Modifier.fillMaxWidth().notePaper(papers.style(entry.id)).clip(RoundedCornerShape(16.dp)).clickable{navigate("list/${entry.id}")}.padding(16.dp).testTag("planning-list-${entry.id}"),verticalAlignment=Alignment.CenterVertically){
                                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)){
                                    Text(entry.name,fontSize=17.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                                    if(summary.isNotEmpty())Text(summary,fontSize=12.sp,color=MaterialTheme.colorScheme.secondary,maxLines=2,overflow=TextOverflow.Ellipsis)
                                }
                                LineIcon("next",MaterialTheme.colorScheme.secondary)
                            }
                        }
                    }
                    if(isList||listTab=="notes"){
                        if(isList)item{Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){Text(tr(R.string.plan_tab_notes,"笔记"),Modifier.weight(1f),fontSize=14.sp);TextButton(onClick={newNote(key)}){Text(tr(R.string.plan_write_note,"写笔记"))}}}
                        if(emptyArchive||visibleNotes?.rows?.size==0)item{PlanningEmpty(if(noteQuery.isEmpty())tr(R.string.plan_no_notes,"暂无笔记")else tr(R.string.plan_no_results,"没有找到笔记"))}
                        else if(visibleNotes==null)item{PlanningNotesStatus(failed,::retry)}
                        else planningNotes(visibleNotes,papers,::openNote)
                    }
                }
                }
                if(isList||tab!="notes"){
                    val creatingList=!isList&&tab=="lists"
                    fun add(){
                        val value=entries.drafts[draftKey].orEmpty()
                        if(value.isBlank()||entries.submitting!=null)return
                        val request=QuickSubmission(draftKey,value,quickDate,if(isList)key else null,creatingList)
                        entries.submit(a,request)
                    }
                    Row(Modifier.fillMaxWidth().padding(top=8.dp).notePaper(papers.plain)
                        .padding(horizontal=4.dp),verticalAlignment=Alignment.CenterVertically){
                        androidx.compose.runtime.key(draftKey){
                            val hint=if(creatingList)tr(R.string.plan_add_list,"添加列表")else tr(R.string.plan_add_task,"添加任务")
                            val colors=MaterialTheme.colorScheme
                            BasicTextField(draft,limitedInput(if(creatingList)40 else 80){value->
                                val pending=entries.submitting
                                val current=entries.drafts
                                if(pending?.source==draftKey&&current[draftKey]!=value)entries.submitting=pending.copy(clearOnSuccess=false)
                                entries.drafts=if(value.isEmpty())current-draftKey else current+(draftKey to value)
                            },Modifier.weight(1f).testTag(if(creatingList)"planning-list-input"else"todo-input")
                                .semantics{contentDescription=hint},
                                singleLine=true,textStyle=MaterialTheme.typography.bodyLarge.copy(color=colors.onSurface),
                                cursorBrush=SolidColor(colors.primary),
                                keyboardOptions=KeyboardOptions(imeAction=ImeAction.Done),keyboardActions=KeyboardActions(onDone={add()}),
                                decorationBox={inner->
                                    Box(Modifier.fillMaxWidth().heightIn(min=if(compact)48.dp else 56.dp)
                                        .padding(horizontal=16.dp,vertical=6.dp),contentAlignment=Alignment.CenterStart){
                                        if(draft.isEmpty())Text(hint,Modifier.clearAndSetSemantics{},color=colors.onSurfaceVariant,maxLines=1)
                                        inner()
                                    }
                                })
                        }
                        IconButton(onClick={add()},enabled=draft.isNotBlank()&&submitting==null,modifier=Modifier.testTag(if(creatingList)"planning-list-add"else"todo-add").semantics{contentDescription=tr(R.string.plan_add,"添加")}){
                            Box(Modifier.size(34.dp).background(MaterialTheme.colorScheme.primary.copy(
                                alpha=if(draft.isBlank()||submitting!=null).48f else 1f),RoundedCornerShape(11.dp)),contentAlignment=Alignment.Center){
                                LineIcon("plus",MaterialTheme.colorScheme.onPrimary)
                            }
                        }
                    }
                }
            }
        }
        if(removal!=null)Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            Text(tr(R.string.plan_removed,"已移除"),Modifier.weight(1f),fontSize=12.sp)
            TextButton(onClick={val item=removal;if(item!=null)a.savePlanning({PlanningTools.restore(it,item)}){ok->if(ok&&removal==item)removal=null}},modifier=Modifier.testTag("planning-undo")){Text(tr(R.string.plan_undo,"撤销"))}
        }
    }
    if(overlayOptions)AlertDialog(onDismissRequest={overlayOptions=false},title={
        a.permissionsVersion
        ToggleRow(tr(R.string.overlay_title,"跨应用待办"),s.settings.todoOverlay&&TodoOverlayService.allowed(a)){a.setTodoOverlay(it)}
    },text={Column{
        val hidden by TodoOverlayService.hidden.collectAsState()
        if(s.settings.todoOverlay&&hidden)TextButton(onClick={a.resumeTodoOverlay()}){Text(tr(R.string.overlay_restore,"恢复显示"))}
        Text(tr(R.string.overlay_help,"悬浮显示今天的一项待办，轻点展开，拖动移位。锁屏或全部完成时隐藏。需开启悬浮窗和通知权限，部分页面无法显示。"),fontSize=13.sp)
    }},confirmButton={TextButton(onClick={overlayOptions=false}){Text(tr(R.string.ui_3fd47edce45b,"关闭"))}})
    editListId?.let{id->val list=s.planLists.find{it.id==id};if(list!=null){
        var name by rememberSaveable(id){mutableStateOf(list.name)}
        AlertDialog(onDismissRequest={editListId=null},title={Text(tr(R.string.plan_edit_list,"编辑列表"))},text={Column{
            OutlinedTextField(name,limitedInput(40){name=it},singleLine=true,modifier=Modifier.testTag("planning-list-name"))
            TextButton(onClick={editListId=null;remove("list",id)},modifier=Modifier.testTag("planning-delete-list")){Text(tr(R.string.plan_delete_list,"删除列表，保留内容"))}
        }},confirmButton={TextButton(onClick={a.savePlanning({PlanningTools.saveList(it,id,name)}){ok->if(ok)editListId=null}},enabled=name.isNotBlank()){Text(tr(R.string.plan_save,"保存"))}},
            dismissButton={TextButton(onClick={editListId=null}){Text(tr(R.string.ui_2cd0f3be8738,"取消"))}})
    }else editListId=null}
}

@Composable private fun PlanningEmpty(text:String){Text(text,Modifier.padding(vertical=24.dp),fontSize=14.sp,color=MaterialTheme.colorScheme.secondary)}

@Composable private fun PlanningTaskRow(a:MainActivity,s:AppState,task:Todo,papers:PaperSet,showDate:Boolean,onEdit:()->Unit){
    val paper=papers.style(task.listId)
    Row(Modifier.fillMaxWidth().notePaper(paper),verticalAlignment=Alignment.CenterVertically){
        TaskCheck(task.done,s.settings.theme,onChange={done->a.savePlanning({DailyTools.completeTodo(it,task.id,done)})},modifier=Modifier.testTag("todo-check-${task.id}").semantics{contentDescription="${if(task.done)tr(R.string.ui_e0534b8a4e46,"恢复")else tr(R.string.ui_c0b3fbff51cc,"完成")}：${task.text}"})
        Column(Modifier.weight(1f).testTag("planning-task-${task.id}").clickable(onClick=onEdit)
            .heightIn(min=60.dp).padding(vertical=12.dp),verticalArrangement=Arrangement.Center){
            Text(task.text,fontSize=16.sp,lineHeight=24.sp,textDecoration=if(task.done)TextDecoration.LineThrough else TextDecoration.None,color=if(task.done)MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface)
            val list=papers.byId[task.listId]?.first
            val meta=listOfNotNull(if(showDate)planningDate(task.date)else null,list).joinToString(" · ")
            if(meta.isNotEmpty())Text(meta,fontSize=12.sp,color=paper.detail,maxLines=1,overflow=TextOverflow.Ellipsis)
        }
        if(!task.done)IconButton(onClick={a.openTodoFocus(task.id,FocusFlow.taskAction(s,task.id))},modifier=Modifier.testTag("todo-focus-${task.id}").semantics{contentDescription=FocusFlow.taskAction(s,task.id).label}){
            LineIcon(if(FocusFlow.taskAction(s,task.id)==TodoFocusAction.VIEW)"timer"else"play",paper.ink,s.settings.theme)
        }
    }
}

@Composable private fun PlanningTabs(tabs:List<Pair<String,String>>,selected:String,select:(String)->Unit){
    val colors=MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical=4.dp).background(colors.primaryContainer,RoundedCornerShape(16.dp))
        .padding(3.dp).selectableGroup()){
        tabs.forEach{(id,label)->
            val active=id==selected
            Box(Modifier.weight(1f).heightIn(min=46.dp)
                .background(if(active)colors.surface else Color.Transparent,RoundedCornerShape(13.dp))
                .selectable(active,interactionSource=null,indication=null,role=Role.Tab,onClick={select(id)})
                .testTag("planning-tab-$id").padding(horizontal=2.dp,vertical=4.dp),contentAlignment=Alignment.Center){
                Text(label,style=MaterialTheme.typography.titleSmall,maxLines=1,
                    overflow=TextOverflow.Ellipsis,color=if(active)colors.primary else colors.onSurfaceVariant)
            }
        }
    }
}

private val cardTime=DateTimeFormatter.ofPattern("HH:mm")
private val cardDate=DateTimeFormatter.ofPattern("MM/dd")
private val cardYear=DateTimeFormatter.ofPattern("yyyy/MM/dd")

@Composable private fun PlanningNoteRow(entry:NoteListEntry,papers:PaperSet,onClick:()->Unit){
    val preview=entry.preview
    val note=entry.note
    val category=papers.byId[note.listId]
    val paper=category?.second?:papers.plain
    val base=LocalTextStyle.current
    val stamp=remember(note.updatedAt){
        if(note.updatedAt<=0L)"" else {
            val now=LocalDate.now()
            val date=Instant.ofEpochMilli(note.updatedAt).atZone(ZoneId.systemDefault())
            date.format(when{
                date.toLocalDate()==now->cardTime
                date.year==now.year->cardDate
                else->cardYear
            })
        }
    }
    Column(Modifier.fillMaxWidth().notePaper(paper,illustrated=true).clip(RoundedCornerShape(16.dp))
        .clickable(onClick=onClick).padding(horizontal=16.dp,vertical=12.dp).testTag("planning-note-${note.id}")){
        BasicText(preview.title.ifEmpty{tr(R.string.plan_empty_note,"空白笔记")},Modifier.padding(end=49.dp),
            style=remember(base,paper){base.copy(fontFamily=ZenSerif,fontSize=17.sp,lineHeight=25.sp,color=paper.ink)},
            maxLines=if(preview.excerpt.isEmpty())2 else 1,overflow=TextOverflow.Ellipsis)
        if(preview.excerpt.isNotEmpty())BasicText(preview.excerpt,Modifier.padding(top=5.dp),
            style=remember(base,paper){base.copy(fontSize=14.sp,lineHeight=22.sp,color=paper.ink)},
            maxLines=1,overflow=TextOverflow.Ellipsis)
        val small=remember(base,paper){base.copy(color=paper.detail,fontSize=12.sp,lineHeight=18.sp)}
        Row(Modifier.fillMaxWidth().padding(top=6.dp),verticalAlignment=Alignment.CenterVertically){
            Box(Modifier.size(6.dp).background(paper.detail,RoundedCornerShape(3.dp)))
            BasicText(category?.first?:tr(R.string.plan_no_list,"未分类"),Modifier.weight(1f).padding(horizontal=6.dp),
                style=small,maxLines=1,overflow=TextOverflow.Ellipsis)
            if(stamp.isNotEmpty())BasicText(stamp,style=small,maxLines=1)
        }
    }
}

@Composable private fun PlanningPicker(title:String,options:List<Pair<String,String>>,onSelect:(String)->Unit,onClose:()->Unit){
    AlertDialog(onDismissRequest=onClose,title={Text(title)},text={LazyColumn(Modifier.heightIn(max=350.dp)){
        items(options,key={it.first}){(id,label)->TextButton(onClick={onSelect(id);onClose()},modifier=Modifier.fillMaxWidth().testTag("planning-choice-$id")){Text(label,Modifier.fillMaxWidth())}}
    }},confirmButton={TextButton(onClick=onClose){Text(tr(R.string.ui_2cd0f3be8738,"取消"))}})
}

private data class TaskDraft(val text:String,val date:String,val next:String,val list:String?)
private fun taskDraft(text:String,date:String,next:String,list:String?)=
    TaskDraft(PlanningTools.normalizedTaskText(text),date,PlanningTools.normalizedTaskText(next),list)

@Composable private fun ColumnScope.PlanningTaskEditor(a:MainActivity,s:AppState,task:Todo,related:NoteResults?,emptyArchive:Boolean,
    readFailed:Boolean,onRetry:()->Unit,onBack:()->Unit,onNote:(PlanNote)->Unit,onNewNote:()->Unit,onDelete:((Boolean)->Unit)->Unit){
    var text by rememberSaveable(task.id){mutableStateOf(task.text)}
    var date by rememberSaveable(task.id){mutableStateOf(task.date)}
    var next by rememberSaveable(task.id){mutableStateOf(PlanningTools.nextStep(s,task.id))}
    var listId by rememberSaveable(task.id){mutableStateOf(task.listId)}
    var pickList by rememberSaveable{mutableStateOf(false)}
    var confirming by rememberSaveable(task.id){mutableStateOf(false)}
    var deleting by remember{mutableStateOf(false)}
    fun capture():DraftWrite{
        val input=taskDraft(text,date,next,listId)
        val state=a.zen().store.state.value
        val stored=state.todos.find{it.id==task.id}
        val previous=stored?.let{taskDraft(it.text,it.date,PlanningTools.nextStep(state,it.id),it.listId)}
        return DraftWrite(input,input!=previous,stored!=null&&input.text.isNotEmpty()&&!deleting,
            confirmDiscard=stored!=null&&input.text.isEmpty()&&!deleting){
            PlanningTools.editTask(it,task.id,input.text,input.date,input.next,input.list)
        }
    }
    val draft=capture()
    val saver=rememberEditorAutoSave(a,"task-${task.id}",draft.value,::capture)
    val valid=text.isNotBlank()
    val status=saver.status(draft)
    PlanningEditorNavigation(saver,onBack)
    saver.blockedExit?.let{exit->
        AlertDialog(onDismissRequest={saver.blockedExit=null},
            title={Text(tr(R.string.plan_unsaved_task,"任务内容为空，修改尚未保存"))},
            dismissButton={TextButton(modifier=Modifier.testTag("planning-keep-editing"),
                onClick={saver.blockedExit=null}){Text(tr(R.string.plan_keep_editing,"继续编辑"))}},
            confirmButton={TextButton(modifier=Modifier.testTag("planning-discard"),
                onClick={saver.blockedExit=null;exit()}){Text(tr(R.string.plan_discard,"放弃修改"))}})
    }
    PlanningHeader(a,tr(R.string.plan_task_details,"任务详情"),onBack={saver.flush(then=onBack)},actions={
        IconButton(onClick={
            if(PlanningTools.taskInProgress(a.zen().store.state.value,task.id))a.message=tr(R.string.plan_end_first,"请先结束当前专注。")
            else confirming=true
        },enabled=!deleting,modifier=Modifier.testTag("planning-delete-task").semantics{
            contentDescription=tr(R.string.plan_delete_task,"删除任务")
        }){LineIcon("trash",MaterialTheme.colorScheme.secondary)}
    },onClose={saver.flush{a.panel=""}})
    val relatedPapers=rememberPapers(s.planLists)
    LazyColumn(Modifier.weight(1f,fill=false).heightIn(min=160.dp).testTag("planning-task-content")){
        item{OutlinedTextField(text,limitedInput(80){text=it},Modifier.fillMaxWidth().testTag("planning-task-title"),label={Text(tr(R.string.plan_task_content,"任务内容"))},isError=!valid,minLines=1,maxLines=3)}
        item{if(!valid)Text(tr(R.string.plan_title_required,"请填写任务内容"),Modifier.testTag("planning-save-state"),fontSize=12.sp,color=MaterialTheme.colorScheme.error)
            else PlanningSaveStatus(status,"planning-save-state"){saver.flush(retry=true)}}
        item{
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Text(tr(R.string.plan_date,"安排日期"),Modifier.weight(1f))
                TextButton(onClick={pickPlanningDate(a,date){date=it}},modifier=Modifier.testTag("planning-task-date")){
                    Text(planningDate(date))
                }
                if(date.isNotEmpty())TextButton(onClick={date=""},modifier=Modifier.testTag("planning-clear-date")){
                    Text(tr(R.string.plan_clear,"清除"))
                }
            }
        }
        item{
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically){
                Text(tr(R.string.plan_tab_lists,"列表"))
                TextButton(onClick={pickList=true},modifier=Modifier.weight(1f,fill=false).testTag("planning-task-list")){
                    Text(s.planLists.find{it.id==listId}?.name?:tr(R.string.plan_no_list,"未分类"),
                        textAlign=TextAlign.End,maxLines=2,overflow=TextOverflow.Ellipsis)
                }
            }
        }
        item{OutlinedTextField(next,limitedInput(120){next=it},Modifier.fillMaxWidth().testTag("planning-next-step"),label={Text(tr(R.string.ui_1dde1d990ba1,"下一步（可选）"))},minLines=2,maxLines=4)}
        item{Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){Text(tr(R.string.plan_related_notes,"相关笔记"),Modifier.weight(1f),fontSize=14.sp);TextButton(onClick={saver.flush(then=onNewNote)}){Text(tr(R.string.plan_write_note,"写笔记"))}}}
        if(related!=null)planningNotes(related,relatedPapers){note->saver.flush{onNote(note)}}
        else if(!emptyArchive)item{PlanningNotesStatus(readFailed,onRetry)}
    }
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
        TextButton(onClick={saver.flush{a.savePlanning({DailyTools.completeTodo(it,task.id,!task.done)})}},
            enabled=valid&&!deleting,modifier=Modifier.weight(1f).testTag("planning-task-done")){
            Text(if(task.done)tr(R.string.plan_reopen,"恢复未完成")else tr(R.string.plan_mark_done,"标记完成"),
                Modifier.fillMaxWidth(),textAlign=TextAlign.Center)
        }
        if(!task.done)Button(onClick={if(text.isNotBlank())saver.flush{a.openTodoFocus(task.id,FocusFlow.taskAction(a.zen().store.state.value,task.id))}},
            contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp),
            enabled=valid&&!deleting,modifier=Modifier.weight(1.12f).testTag("planning-start-focus")){
            Text(FocusFlow.taskAction(s,task.id).label,Modifier.fillMaxWidth(),textAlign=TextAlign.Center)
        }
    }
    if(confirming)AlertDialog(onDismissRequest={confirming=false},
        title={Text(tr(R.string.plan_delete_question,"删除这项任务？"))},
        text={Text(text.trim().ifEmpty{task.text},maxLines=2,overflow=TextOverflow.Ellipsis)},
        dismissButton={TextButton(onClick={confirming=false}){Text(tr(R.string.ui_2cd0f3be8738,"取消"))}},
        confirmButton={
            TextButton(modifier=Modifier.testTag("planning-confirm-delete-task"),onClick={
                confirming=false
                // Let the pending edit reach storage first so undo includes the last keystroke.
                saver.flush{
                    if(!deleting){
                        deleting=true
                        onDelete{ok->deleting=ok}
                    }
                }
            }){Text(tr(R.string.ui_2f9daa828907,"删除"),color=MaterialTheme.colorScheme.error)}
        })
    if(pickList)PlanningPicker(tr(R.string.plan_select_list,"选择列表"),listOf("" to tr(R.string.plan_no_list,"未分类"))+s.planLists.map{it.id to it.name},onSelect={listId=it.ifEmpty{null}},onClose={pickList=false})
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PlanningNoteHeader(status:SaveStatus,canGoBack:Boolean,onBack:()->Unit,onRetry:()->Unit,actions:@Composable ()->Unit){
    Row(Modifier.fillMaxWidth().testTag("planning-editor-header"),verticalAlignment=Alignment.CenterVertically){
        PanelNavigationButton("back",tr(R.string.ui_b6050ccef309,"返回上一页"),
            Modifier.testTag("planning-back"),enabled=canGoBack,onClick=onBack)
        // A long translation or large text can wrap the status without displacing either control.
        FlowRow(Modifier.weight(1f),horizontalArrangement=Arrangement.SpaceBetween){
            Text(tr(R.string.plan_note_title,"笔记"),Modifier.align(Alignment.CenterVertically).semantics{heading()},
                fontFamily=ZenSerif,fontSize=18.sp)
            if(status!=SaveStatus.Quiet)Box(Modifier.align(Alignment.CenterVertically).semantics{liveRegion=LiveRegionMode.Polite}){
                PlanningSaveStatus(status,"planning-note-status",onRetry)
            }
        }
        actions()
    }
}

@Composable private fun PlanningNoteMetadata(listName:String?,task:Todo?,onTask:(String)->Unit){
    if(task==null){
        if(listName!=null)Text(listName,Modifier.testTag("planning-metadata").padding(vertical=4.dp),
            fontSize=13.sp,color=MaterialTheme.colorScheme.secondary,maxLines=2,overflow=TextOverflow.Ellipsis)
        return
    }
    Row(Modifier.fillMaxWidth().clickable(role=Role.Button,onClickLabel=tr(R.string.plan_open_linked_task,"打开关联任务")){onTask(task.id)}
        .heightIn(min=48.dp).testTag("planning-linked-task"),verticalAlignment=Alignment.CenterVertically){
        LineIcon("todo",MaterialTheme.colorScheme.secondary)
        Spacer(Modifier.width(6.dp))
        if(listName!=null){
            Text(listName,Modifier.widthIn(max=108.dp),fontSize=13.sp,color=MaterialTheme.colorScheme.secondary,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text(" · ",fontSize=13.sp,color=MaterialTheme.colorScheme.secondary)
        }
        Text(task.text,Modifier.weight(1f,fill=false),fontSize=13.sp,color=MaterialTheme.colorScheme.onSurface,maxLines=2,overflow=TextOverflow.Ellipsis)
        LineIcon("next",MaterialTheme.colorScheme.secondary)
    }
}

@Composable private fun ColumnScope.PlanningNoteEditor(a:MainActivity,s:AppState,editing:EditingNote,note:PlanNote,saved:PlanNote?,onBack:()->Unit,onTask:(String)->Unit,onDelete:(PlanNote,Boolean,(Boolean)->Unit)->Unit){
    var body by rememberSaveable(note.id){mutableStateOf(note.body)}
    var taskId by rememberSaveable(note.id){mutableStateOf(note.taskId)}
    var listId by rememberSaveable(note.id){mutableStateOf(note.listId)}
    var pick by rememberSaveable(note.id){mutableStateOf("")}
    var menuOpen by remember(note.id){mutableStateOf(false)}
    val inputFocus=remember(note.id){FocusRequester()}
    val keyboard=LocalSoftwareKeyboardController.current
    val isNew=saved==null
    LaunchedEffect(note.id){if(isNew){inputFocus.requestFocus();keyboard?.show()}}
    val task=remember(s.todos,taskId){taskId?.let{id->s.todos.find{it.id==id}}}
    fun capture():DraftWrite{
        val state=a.zen().store.state.value
        val revision=editing.at(state.notes)
        val stored=if(revision!=null)revision.note else saved
        val allowNew=isNew&&stored==null
        val linked=taskId?.let{id->if(state.todos===s.todos&&task?.id==id)task else state.todos.find{it.id==id}}
        val input=note.copy(body=body,taskId=taskId,listId=if(linked!=null)linked.listId else listId,updatedAt=0)
        val needed=if(stored==null)body.isNotBlank() else input!=stored.copy(updatedAt=0)
        return DraftWrite(input,needed,!editing.actionPending&&(stored!=null||allowNew)){current->
            editing.update(current){previous->
                if(previous!=null||allowNew)PlanningTools.saveNote(current,input.copy(updatedAt=System.currentTimeMillis()))else current
            }.first
        }
    }
    val draft=capture()
    val saver=rememberEditorAutoSave(a,"note-${note.id}",draft.value,::capture,mayNavigate={!editing.actionPending})
    fun createTask(){
        if(editing.actionPending||body.isBlank())return
        editing.actionPending=true
        val input=note.copy(body=body,taskId=taskId,listId=listId,updatedAt=System.currentTimeMillis())
        var linkedId:String?=null
        a.savePlanning({current->
            val (next,record)=editing.update(current){PlanningTools.taskFromNoteDraft(current,input,previousTaskId=note.taskId)}
            linkedId=record?.taskId
            next
        }){ok->
            val createdId=linkedId
            if(ok&&createdId!=null){taskId=createdId;onTask(createdId)}else{editing.actionPending=false;saver.flush()}
        }
    }
    fun deleteNote(){
        if(editing.actionPending)return
        editing.actionPending=true
        val latest=note.copy(body=body,taskId=taskId,listId=if(task!=null)task.listId else listId)
        if(body.isBlank()&&saved==null&&!saver.hasPending){
            val revision=editing.at(a.zen().store.state.value.notes)
            if(revision!=null&&revision.note==null){onBack();return}
        }
        onDelete(if(latest==saved)latest else latest.copy(updatedAt=System.currentTimeMillis()),isNew){ok->
            if(!ok){editing.actionPending=false;saver.flush()}
        }
    }
    PlanningEditorNavigation(saver,onBack)
    PlanningNoteHeader(saver.status(draft),canGoBack=!editing.actionPending,onBack={saver.flush(then=onBack)},onRetry={saver.flush(retry=true)}){
        Box{
            IconButton(onClick={menuOpen=true},enabled=!editing.actionPending,modifier=Modifier.size(48.dp).testTag("planning-more").semantics{
                contentDescription=tr(R.string.plan_note_options,"笔记更多操作")
                stateDescription=if(menuOpen)tr(R.string.ui_df647b73b990,"已展开")else tr(R.string.ui_ee60469308d3,"已折叠")
            }){LineIcon("more",MaterialTheme.colorScheme.onSurface)}
            DropdownMenu(expanded=menuOpen,onDismissRequest={menuOpen=false},shape=RoundedCornerShape(12.dp),
                containerColor=MaterialTheme.colorScheme.surface){
                DropdownMenuItem(text={Text(tr(R.string.plan_note_category,"设置分类"))},enabled=task==null,
                    onClick={menuOpen=false;pick="list"},modifier=Modifier.testTag("planning-note-list"))
                DropdownMenuItem(text={Text(if(task==null)tr(R.string.plan_link_task,"关联任务")else tr(R.string.plan_change_link,"更换关联"))},
                    onClick={menuOpen=false;pick="task"},modifier=Modifier.testTag("planning-link-task"))
                if(task==null)DropdownMenuItem(text={Text(tr(R.string.plan_create_task,"创建任务"))},enabled=body.isNotBlank(),
                    onClick={menuOpen=false;createTask()},modifier=Modifier.testTag("planning-note-to-task"))
                DropdownMenuItem(text={Text(tr(R.string.ui_e453bb7ac8e1,"关闭面板"))},
                    onClick={menuOpen=false;saver.flush{a.panel=""}},modifier=Modifier.testTag("planning-close-editor"))
                HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
                DropdownMenuItem(text={Text(tr(R.string.plan_delete_note,"删除笔记"),color=MaterialTheme.colorScheme.error)},
                    onClick={menuOpen=false;deleteNote()},modifier=Modifier.testTag("planning-delete-note"))
            }
        }
    }
    val visibleListId=if(task!=null)task.listId else listId
    val listName=remember(s.planLists,visibleListId){visibleListId?.let{id->s.planLists.find{it.id==id}?.name}}
    val paper=rememberPapers(s.planLists).style(visibleListId)
    PlanningNoteMetadata(listName,task){id->saver.flush{onTask(id)}}
    BasicTextField(body,limitedInput(PlanningTools.MAX_NOTE_LENGTH){if(!editing.actionPending)body=it},Modifier.fillMaxWidth().weight(1f)
        .notePaper(paper).focusRequester(inputFocus).testTag("planning-note-body").semantics{contentDescription=tr(R.string.plan_note_content,"笔记内容")},readOnly=editing.actionPending,
        visualTransformation=remember{PaperTitle(ZenSerif)},
        textStyle=TextStyle(fontSize=17.sp,lineHeight=30.sp,color=paper.ink),cursorBrush=SolidColor(MaterialTheme.colorScheme.primary),
        // BasicTextField owns the whole paper. A nested clickable consumes its caret and selection gestures.
        decorationBox={inner->Box(Modifier.fillMaxSize().padding(horizontal=16.dp,vertical=10.dp)){
            if(body.isEmpty())Text(tr(R.string.plan_note_placeholder,"直接写下想法…"),Modifier.clearAndSetSemantics{},fontSize=17.sp,color=MaterialTheme.colorScheme.secondary)
            inner()
        }})
    if(pick=="task")PlanningPicker(tr(R.string.plan_link_task,"关联任务"),listOf("" to tr(R.string.plan_unlink,"不关联"))+s.todos.filterNot{it.done}.map{it.id to it.text},
        onSelect={taskId=it.ifEmpty{null};if(taskId!=null)listId=s.todos.find{it.id==taskId}?.listId},onClose={pick=""})
    if(pick=="list")PlanningPicker(tr(R.string.plan_select_list,"选择列表"),listOf("" to tr(R.string.plan_no_list,"未分类"))+s.planLists.map{it.id to it.name},
        onSelect={listId=it.ifEmpty{null}},onClose={pick=""})
}

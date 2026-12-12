package dev.zen.launcher

import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.util.UUID

@Serializable data class PlanList(val id:String=UUID.randomUUID().toString(),val name:String)
@Serializable data class PlanNote(val id:String=UUID.randomUUID().toString(),val body:String="",
    val listId:String?=null,val taskId:String?=null,val updatedAt:Long=0)

/** An undo retains only removed records and references, never a stale whole-app snapshot. */
@Serializable data class PlanningRemoval(val task:Todo?=null,val note:PlanNote?=null,val list:PlanList?=null,
    val index:Int=0,val taskIds:List<String> = emptyList(),val noteIds:List<String> = emptyList(),
    val bookmark:FocusBookmark?=null)

object PlanningTools {
    const val MAX_NOTES=10_000
    const val MAX_NOTE_LENGTH=20_000
    const val MAX_NOTE_TOTAL=2_000_000
    fun validDate(date:String)=date.isEmpty()||(date.length==10&&runCatching{LocalDate.parse(date).year in 1..9999}.getOrDefault(false))
    fun nextStep(s:AppState,id:String?):String = s.todos.find{it.id==id}?.let{t->
        if(s.planningVersion==0&&t.nextStep.isEmpty())s.focusBookmark?.takeIf{it.todoId==id}?.nextStep.orEmpty() else t.nextStep
    }.orEmpty()
    fun migrate(s:AppState):AppState {
        require(s.planningVersion in 0..1)
        val lists=s.planLists.map{it.id}.toSet()
        val legacy=s.focusBookmark?.takeIf{s.planningVersion==0}
        val tasks=s.todos.map{t->t.copy(listId=t.listId?.takeIf{it in lists},
            nextStep=if(t.nextStep.isEmpty()&&legacy?.todoId==t.id)legacy.nextStep else t.nextStep)}
        val byId=tasks.associateBy{it.id}
        val notes=s.notes.map{n->val task=n.taskId?.let{byId[it]};n.copy(taskId=task?.id,
            listId=if(task!=null)task.listId else n.listId?.takeIf{it in lists})}
        val bookmark=s.focusBookmark?.let{b->byId[b.todoId]?.let{FocusBookmark(it.id,it.nextStep)}}
        return s.copy(planningVersion=1,todos=tasks,notes=notes,focusBookmark=bookmark)
    }
    // Loading, importing and undo repair all links. An ordinary edit starts from that snapshot.
    internal fun forEdit(s:AppState):AppState=if(s.planningVersion==1)s else migrate(s)
    private fun checkList(s:AppState,id:String?){require(id==null||s.planLists.any{it.id==id})}
    internal fun normalizedTaskText(value:String)=value.trim()
    fun addTask(s:AppState,text:String,date:String="",listId:String?=null,id:String=UUID.randomUUID().toString()):AppState {
        val base=forEdit(s);checkList(base,listId)
        val title=normalizedTaskText(text)
        require(title.length in 1..80&&validDate(date)&&base.todos.size<50_000&&base.todos.none{it.id==id})
        return base.copy(todos=base.todos+Todo(id,date,title,listId=listId))
    }
    fun editTask(s:AppState,id:String,text:String,date:String,next:String,listId:String?):AppState {
        val title=normalizedTaskText(text)
        val nextStep=normalizedTaskText(next)
        require(title.length in 1..80&&nextStep.length<=120&&validDate(date))
        val base=forEdit(s);checkList(base,listId)
        val previous=base.todos.find{it.id==id}?:return base
        val tasks=base.todos.map{if(it.id==id)it.copy(text=title,date=date,nextStep=nextStep,listId=listId)else it}
        val notes=if(previous.listId==listId)base.notes else base.notes.map{if(it.taskId==id)it.copy(listId=listId)else it}
        return base.copy(todos=tasks,notes=notes,
            timer=if(base.timer.todoId==id)base.timer.copy(taskTitle=title)else base.timer,
            focusBookmark=base.focusBookmark?.let{if(it.todoId==id)it.copy(nextStep=nextStep)else it})
    }
    fun saveList(s:AppState,id:String,name:String):AppState {
        require(name.trim().length in 1..40)
        val base=forEdit(s);val exists=base.planLists.any{it.id==id}
        require(exists||base.planLists.size<500)
        val list=PlanList(id,name.trim())
        return base.copy(planLists=if(exists)base.planLists.map{if(it.id==id)list else it}else base.planLists+list)
    }
    private fun checkNoteCapacity(notes:List<PlanNote>,previous:PlanNote?,next:PlanNote){
        require(previous!=null||notes.size<MAX_NOTES)
        require(notes.sumOf{it.body.length.toLong()}-(previous?.body?.length?:0)+next.body.length<=MAX_NOTE_TOTAL)
    }
    fun saveNote(s:AppState,note:PlanNote):AppState {
        val base=forEdit(s);checkList(base,note.listId)
        require(note.body.length<=MAX_NOTE_LENGTH&&note.updatedAt>=0)
        val old=base.notes.find{it.id==note.id}
        if(old==null&&note.body.isBlank())return base
        checkNoteCapacity(base.notes,old,note)
        val task=note.taskId?.let{id->base.todos.find{it.id==id}}
        require(note.taskId==null||task!=null)
        val next=note.copy(listId=if(task!=null)task.listId else note.listId)
        if(old?.copy(updatedAt=next.updatedAt)==next)return base
        return base.copy(notes=if(old==null)base.notes+next else base.notes.map{if(it.id==next.id)next else it})
    }
    fun taskFromNote(s:AppState,noteId:String,id:String=UUID.randomUUID().toString()):AppState {
        val base=forEdit(s);val note=base.notes.find{it.id==noteId}?:return base
        if(note.taskId!=null||note.body.isBlank())return base
        val title=note.body.lineSequence().firstOrNull{it.isNotBlank()}!!.trim().take(80)
        val next=addTask(base,title,listId=note.listId,id=id)
        return next.copy(notes=next.notes.map{if(it.id==noteId)it.copy(taskId=id)else it})
    }
    /** Preserve a link changed since editing began, while allowing an explicit unlink of the original task. */
    fun taskFromNoteDraft(s:AppState,draft:PlanNote,id:String=UUID.randomUUID().toString(),previousTaskId:String?=null):AppState {
        val base=forEdit(s)
        val currentTaskId=base.notes.find{it.id==draft.id}?.taskId
        if(currentTaskId!=null&&currentTaskId!=previousTaskId)return base
        return taskFromNote(saveNote(base,draft),draft.id,id)
    }
    fun taskInProgress(s:AppState,id:String)=s.timer.todoId==id&&s.timer.status in setOf("running","paused")
    fun removeTask(s:AppState,id:String):Pair<AppState,PlanningRemoval?> {
        val base=migrate(s);val t=base.todos.find{it.id==id}?:return base to null
        if(taskInProgress(base,id))return base to null
        val undo=PlanningRemoval(task=t,index=base.todos.indexOf(t),noteIds=base.notes.filter{it.taskId==id}.map{it.id},
            bookmark=base.focusBookmark?.takeIf{it.todoId==id})
        return base.copy(todos=base.todos.filterNot{it.id==id},notes=base.notes.map{if(it.taskId==id)it.copy(taskId=null)else it},
            focusBookmark=base.focusBookmark?.takeUnless{it.todoId==id}) to undo
    }
    fun removeNote(s:AppState,id:String):Pair<AppState,PlanningRemoval?> {
        val base=migrate(s);val n=base.notes.find{it.id==id}?:return base to null
        return base.copy(notes=base.notes.filterNot{it.id==id}) to PlanningRemoval(note=n,index=base.notes.indexOf(n))
    }
    fun removeNoteDraft(s:AppState,draft:PlanNote,allowNew:Boolean):Pair<AppState,PlanningRemoval?> {
        if(!allowNew&&readPlanningNote(s.notes,draft.id)==null)return s to null
        // Validate and incorporate the final keystroke in the same transaction as its removal.
        return removeNote(saveNote(s,draft),draft.id)
    }
    fun removeList(s:AppState,id:String):Pair<AppState,PlanningRemoval?> {
        val base=migrate(s);val list=base.planLists.find{it.id==id}?:return base to null
        val undo=PlanningRemoval(list=list,index=base.planLists.indexOf(list),
            taskIds=base.todos.filter{it.listId==id}.map{it.id},noteIds=base.notes.filter{it.listId==id}.map{it.id})
        return base.copy(planLists=base.planLists.filterNot{it.id==id},todos=base.todos.map{if(it.listId==id)it.copy(listId=null)else it},
            notes=base.notes.map{if(it.listId==id)it.copy(listId=null)else it}) to undo
    }
    private fun <T> insert(items:List<T>,at:Int,item:T)=items.toMutableList().apply{add(at.coerceIn(0,size),item)}.toList()
    fun restore(s:AppState,u:PlanningRemoval):AppState {
        var base=migrate(s)
        u.task?.let{t->if(base.todos.none{it.id==t.id})base=base.copy(todos=insert(base.todos,u.index,t),
            notes=base.notes.map{if(it.id in u.noteIds&&it.taskId==null&&it.listId==t.listId)it.copy(taskId=t.id)else it},
            focusBookmark=base.focusBookmark?:u.bookmark)}
        u.note?.let{n->if(base.notes.none{it.id==n.id}){
            require(n.body.length<=MAX_NOTE_LENGTH&&n.updatedAt>=0)
            checkNoteCapacity(base.notes,null,n)
            base=base.copy(notes=insert(base.notes,u.index,n))
        }}
        u.list?.let{l->if(base.planLists.none{it.id==l.id})base=base.copy(planLists=insert(base.planLists,u.index,l),
            todos=base.todos.map{if(it.id in u.taskIds&&it.listId==null)it.copy(listId=l.id)else it},
            notes=base.notes.map{if(it.id in u.noteIds&&it.listId==null)it.copy(listId=l.id)else it})}
        return migrate(base)
    }
}

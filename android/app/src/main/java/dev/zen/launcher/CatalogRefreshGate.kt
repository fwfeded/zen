package dev.zen.launcher

/** Main-thread refresh scheduling, extracted from the activity for race regression tests. */
internal class CatalogRefreshGate {
    private var running=false
    private var loaded=false
    private var pending=false
    fun request(force:Boolean):Boolean {
        if(running){if(force)pending=true;return false}
        if(!force&&loaded)return false
        running=true
        return true
    }
    fun finished(success:Boolean):Boolean {
        if(success)loaded=true
        running=pending
        pending=false
        return running
    }
}

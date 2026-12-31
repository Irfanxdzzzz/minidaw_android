package game.papiano.midieditor.editor

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * snapshotFlow may coalesce a transient A -> B -> A, but the worker can observe
 * B during completion of A. Dropping that completed sample without servicing
 * the actual request leaves the renderer waiting for an emission that may never
 * occur. Re-read and prepare until the request is current. A changed revision
 * or a newer flow emission cancels this loop via its owning collectLatest.
 */
internal suspend fun <Request, Sample> prepareLatestPreview(
    request:()->Request,
    isCurrentRevision:()->Boolean,
    prepare:suspend (Request)->Sample
):Pair<Request,Sample>? {
    while(isCurrentRevision()){
        coroutineContext.ensureActive()
        val wanted=request()
        val sample=prepare(wanted)
        coroutineContext.ensureActive()
        if(!isCurrentRevision())return null
        if(request()==wanted)return wanted to sample
    }
    return null
}

/** Publish a settled viewport even if snapshotFlow coalesces its intermediate movements. */
internal suspend fun <Request, Sample> collectLatestPreview(
    request:()->Request,
    isCurrentRevision:()->Boolean,
    prepare:suspend (Request)->Sample,
    publish:(Sample)->Unit
) {
    snapshotFlow(request).conflate().collectLatest {
        prepareLatestPreview(request,isCurrentRevision,prepare)?.let { (_,sample)->publish(sample) }
    }
}

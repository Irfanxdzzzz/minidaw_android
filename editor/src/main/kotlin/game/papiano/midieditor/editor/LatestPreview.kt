package game.papiano.midieditor.editor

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

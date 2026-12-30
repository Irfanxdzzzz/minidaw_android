package game.papiano.midieditor.midi

/** Powers of two yield nested levels of detail: zooming in can reveal more notes without
 * replacing every other note with its neighbour. Phase is always absolute, not camera-relative. */
internal fun previewStride(count:Int,budget:Int):Int {
    require(budget>0)
    val need=(count.toLong()+budget-1)/budget
    return if(need<=1L)1 else (Integer.highestOneBit((need-1).toInt()).toLong()*2).coerceAtMost(1L shl 30).toInt()
}

fun stablePreviewOrdinals(first:Int,end:Int,budget:Int):IntProgression {
    require(first>=0 && end>=first && budget>0)
    if(end-first<=budget)return first until end
    val stride=previewStride(end-first,budget)
    val aligned=(first.toLong()+stride-1)/stride*stride
    if(aligned>=end){
        // Only possible for a one-item budget. Choose the highest-priority global ordinal.
        val half=stride/2
        val i=((first.toLong()+half-1)/half*half).toInt()
        return i..i
    }
    return (aligned.toInt() until end step stride)
}

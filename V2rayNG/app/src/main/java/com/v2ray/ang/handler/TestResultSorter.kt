package com.v2ray.ang.handler

/**
 * Orders profiles by their last measured delay.
 *
 * The rules are intentionally narrow so the list a user sees after a test matches what they
 * would get from the menu: fastest first, untested or failed profiles last, and every tie keeps
 * the order it already had. Sorting is therefore stable, which matters because a whole batch can
 * share the same failure value (-1) and reshuffling those would look like the sort did nothing.
 */
object TestResultSorter {

    /** Delay values that mean "no usable measurement"; they must never outrank a real delay. */
    private const val NO_RESULT = 0L
    private const val FAILED = -1L

    /**
     * Returns [guids] reordered by [delayOf]. Profiles whose delay is null, zero, negative, or
     * absent sort after every measured profile, keeping their original relative order.
     */
    fun sortByDelay(guids: List<String>, delayOf: (String) -> Long?): List<String> {
        if (guids.size < 2) return guids
        return guids
            .mapIndexed { index, guid -> Triple(guid, rank(delayOf(guid)), index) }
            .sortedWith(compareBy({ it.second }, { it.third }))
            .map { it.first }
    }

    /** Absolute position a profile takes: measured delays first, then unmeasured, then failed. */
    private fun rank(delay: Long?): Long = when {
        delay == null -> Long.MAX_VALUE
        delay > NO_RESULT -> delay
        delay == FAILED -> Long.MAX_VALUE
        // A zero delay means the profile was never measured, not that it is infinitely fast.
        else -> Long.MAX_VALUE
    }
}

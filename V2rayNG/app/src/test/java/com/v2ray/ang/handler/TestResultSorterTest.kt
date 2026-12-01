package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TestResultSorterTest {

    private fun sort(guids: List<String>, delays: Map<String, Long>) =
        TestResultSorter.sortByDelay(guids) { delays[it] }

    @Test
    fun sortsFastestFirst() {
        val sorted = sort(listOf("a", "b", "c"), mapOf("a" to 300, "b" to 80, "c" to 150))

        assertEquals(listOf("b", "c", "a"), sorted)
    }

    @Test
    fun untestedAndFailedGoLastKeepingTheirOrder() {
        // -1 is a failed probe and 0/absent means never tested; neither may outrank a real delay.
        val sorted = sort(
            listOf("failed1", "slow", "untested", "fast", "failed2"),
            mapOf("failed1" to -1L, "slow" to 900, "fast" to 40, "failed2" to -1L),
        )

        assertEquals(listOf("fast", "slow", "failed1", "untested", "failed2"), sorted)
    }

    @Test
    fun equalDelaysKeepTheirOriginalOrder() {
        val sorted = sort(listOf("a", "b", "c", "d"), mapOf("a" to 50, "b" to 50, "c" to 50, "d" to 50))

        assertEquals(listOf("a", "b", "c", "d"), sorted)
    }

    @Test
    fun aSingleProfileOrEmptyListIsReturnedUnchanged() {
        assertEquals(listOf("only"), sort(listOf("only"), mapOf("only" to -1L)))
        assertEquals(emptyList<String>(), sort(emptyList(), emptyMap()))
    }

    @Test
    fun sortingIsStableEnoughToBeIdempotent() {
        val guids = listOf("x", "y", "z", "w")
        val delays = mapOf("x" to 120, "y" to -1L, "z" to 60, "w" to 0L)

        assertEquals(sort(guids, delays), sort(sort(guids, delays), delays))
    }
}

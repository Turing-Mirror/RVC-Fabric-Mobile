package com.turingmirror.rvcmobile.ui

import org.junit.Assert.*
import org.junit.Test

class PagingTest {
    @Test fun emptyListHasOneEmptyPage() {
        val page = pageSlice(emptyList<Int>(), 9, 10)
        assertEquals(0, page.index); assertEquals(1, page.pages); assertEquals(0, page.total)
        assertTrue(page.items.isEmpty())
    }
    @Test fun all147VoicesAreReachableExactlyOnce() {
        val source = (1..147).toList()
        val pages = (0..14).map { pageSlice(source, it, 10) }
        assertEquals(source, pages.flatMap { it.items })
        assertEquals(7, pages.last().items.size)
    }
    @Test fun filteringAndPageSizeChangesClampThePage() {
        assertEquals(0, pageSlice(listOf(1, 2), 14, 10).index)
        assertEquals(4, pageSlice((1..147).toList(), 14, 30).index)
        assertEquals(0, pageSlice(listOf(1), -1, 10).index)
    }
    @Test fun pageNumbersHaveStableEndsAndIncludeSelection() {
        assertEquals(listOf(0, 1, 2, 3, 4), pageWindow(0, 15))
        assertEquals(listOf(10, 11, 12, 13, 14), pageWindow(14, 15))
        for (index in 0..14) assertTrue(index in pageWindow(index, 15))
    }
    @Test(expected = IllegalArgumentException::class) fun invalidPageSizeIsRejected() {
        pageSlice(listOf(1), 0, 0)
    }
}

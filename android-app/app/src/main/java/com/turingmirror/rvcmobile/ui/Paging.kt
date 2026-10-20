package com.turingmirror.rvcmobile.ui

data class PageSlice<T>(val items: List<T>, val index: Int, val pages: Int, val total: Int)

fun <T> pageSlice(items: List<T>, requested: Int, size: Int): PageSlice<T> {
    require(size > 0)
    val pages = maxOf(1, (items.size + size - 1) / size)
    val index = requested.coerceIn(0, pages - 1)
    return PageSlice(items.drop(index * size).take(size), index, pages, items.size)
}

fun pageWindow(index: Int, pages: Int, count: Int = 5): List<Int> {
    require(pages > 0 && count > 0)
    val start = (index - count / 2).coerceIn(0, maxOf(0, pages - count))
    return (start until minOf(pages, start + count)).toList()
}

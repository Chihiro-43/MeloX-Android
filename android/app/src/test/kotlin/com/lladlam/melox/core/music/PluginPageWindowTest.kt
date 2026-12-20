package com.lladlam.melox.core.music

import com.lladlam.melox.core.music.model.MusicPage
import com.lladlam.melox.core.music.provider.ReviewedMediaSelection
import com.lladlam.melox.core.music.provider.pluginPageWindow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PluginPageWindowTest {
    @Test fun largePagesFollowOriginalOffsetsAndPreserveDuplicates() = runBlocking {
        val requests = ArrayList<Pair<Int, Int>>()
        val page = pluginPageWindow(2, 200) { index, width ->
            requests += index to width
            MusicPage(listOf("same", "item-$index"), index, width, 430L, true)
        }
        assertEquals(listOf(3 to 100, 4 to 100), requests)
        assertEquals(listOf("same", "item-3", "same", "item-4"), page.items)
        assertEquals(2, page.page)
        assertEquals(200, page.pageSize)
        assertTrue(page.hasMore)
    }
    @Test fun stableTotalsAndOpaqueMediaKeysAreMandatory() = runBlocking {
        assertTrue(runCatching { pluginPageWindow(1, 200) { p, n -> MusicPage(listOf(p), p, n, 250L+p, true) } }.isFailure)
        assertEquals(listOf("b", "a"), ReviewedMediaSelection.reorder(listOf("a", "b"), listOf("1", "0")))
        for (keys in listOf(listOf("1", "1"), listOf("0"), listOf("0", "2"), listOf("00", "1"))) {
            assertTrue(runCatching { ReviewedMediaSelection.reorder(listOf("a", "b"), keys) }.isFailure)
        }
    }
}

package com.lladlam.melox.core.provider.kugou

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class KugouGuestSearchPagesTest {
    @Test fun continuationCannotSilentlyAppendAnotherPluginOrNativeResults() = runBlocking {
        var selection: String? = "original"
        var nativeReads = 0
        var malformed = false
        val pages = KugouGuestSearchPages<String>()
        suspend fun read(page: Int) = pages.read("song", page, 30, { selection },
            native = { nativeReads++; "native" }, reviewed = { "$it:$page".takeUnless { malformed } })

        assertEquals("original:1", read(1))
        malformed = true
        assertEquals("CONFLICT", runCatching { read(2) }.exceptionOrNull()?.message)
        malformed = false
        selection = null
        assertEquals("CONFLICT", runCatching { read(2) }.exceptionOrNull()?.message)
        selection = "replacement"
        assertEquals("CONFLICT", runCatching { read(2) }.exceptionOrNull()?.message)
        assertEquals(0, nativeReads)
        assertEquals("replacement:1", read(1))
        assertEquals("replacement:2", read(2))
    }

    @Test fun firstPageFallbackRemainsNativeUntilExplicitRefresh() = runBlocking {
        var selection: String? = null
        val pages = KugouGuestSearchPages<String>()
        suspend fun read(page: Int) = pages.read("song", page, 30, { selection },
            native = { "native" }, reviewed = { "plugin" })

        assertEquals("native", read(1))
        selection = "enabled"
        assertEquals("native", read(2))
        assertEquals("plugin", read(1))
        assertEquals("plugin", read(2))
    }

    @Test fun editionsAndQueriesDoNotSharePins() = runBlocking {
        val standard = KugouGuestSearchPages<String>()
        val lite = KugouGuestSearchPages<String>()
        suspend fun read(window: KugouGuestSearchPages<String>, q: String, page: Int, selection: String?) =
            window.read(q, page, 30, { selection }, native = { "native" }, reviewed = { it })

        assertEquals("plugin", read(standard, "song", 1, "plugin"))
        assertEquals("native", read(lite, "song", 2, null))
        assertEquals("native", read(standard, "other", 1, null))
        assertEquals("plugin", read(standard, "song", 2, "plugin"))
    }
}

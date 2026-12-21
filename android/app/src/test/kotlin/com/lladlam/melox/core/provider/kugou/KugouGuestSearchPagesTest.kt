package com.lladlam.melox.core.provider.kugou

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class KugouGuestSearchPagesTest {
    @Test fun continuationCannotSilentlyAppendAnotherPluginOrNativeResults() = runBlocking {
        var selection: String? = "original"
        var nativeReads = 0
        var malformed = false
        val pages = KugouGuestSearchPages<String> { "guest" }
        suspend fun read(page: Int) = pages.read("song", page, 30, { selection },
            native = { nativeReads++; "native" }, reviewed = { pin, _ -> "$pin:$page".takeUnless { malformed } })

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
        val pages = KugouGuestSearchPages<String> { "guest" }
        suspend fun read(page: Int) = pages.read("song", page, 30, { selection },
            native = { "native" }, reviewed = { _, _ -> "plugin" })

        assertEquals("native", read(1))
        selection = "enabled"
        assertEquals("native", read(2))
        assertEquals("plugin", read(1))
        assertEquals("plugin", read(2))
    }

    @Test fun editionsAndQueriesDoNotSharePins() = runBlocking {
        val standard = KugouGuestSearchPages<String> { "guest" }
        val lite = KugouGuestSearchPages<String> { "guest" }
        suspend fun read(window: KugouGuestSearchPages<String>, q: String, page: Int, selection: String?) =
            window.read(q, page, 30, { selection }, native = { "native" }, reviewed = { pin, _ -> pin })

        assertEquals("plugin", read(standard, "song", 1, "plugin"))
        assertEquals("native", read(lite, "song", 2, null))
        assertEquals("native", read(standard, "other", 1, null))
        assertEquals("plugin", read(standard, "song", 2, "plugin"))
    }

    @Test fun inactivePluginCannotAppendNativeResultsFromAnotherSessionUntilRefresh() = runBlocking {
        var scope = "anonymous"
        val calls = mutableListOf<String>()
        val pages = KugouGuestSearchPages<String> { scope }
        suspend fun read(page: Int) = pages.read("song", page, 25, { null },
            native = { "$scope:$page".also(calls::add) },
            reviewed = { _, _ -> error("plugin is inactive") })

        assertEquals("anonymous:1", read(1))
        assertEquals("anonymous:2", read(2))
        scope = "signed-in"
        assertEquals("CONFLICT", runCatching { read(3) }.exceptionOrNull()?.message)
        assertEquals(listOf("anonymous:1", "anonymous:2"), calls)
        assertEquals("signed-in:1", read(1))
        assertEquals("signed-in:2", read(2))
    }

    @Test fun staleNativeCompletionNeverBecomesAUsablePin() = runBlocking {
        var scope = "first"
        val pages = KugouGuestSearchPages<String> { scope }
        var calls = 0
        suspend fun read(page: Int) = pages.read("song", page, 25, { null },
            native = {
                calls++
                if (calls == 1) {
                    scope = "after switch"
                    "stale"
                } else "fresh"
            }, reviewed = { _, _ -> error("plugin is inactive") })

        assertEquals("CANCELLED", runCatching { read(1) }.exceptionOrNull()?.message)
        assertEquals(1, calls)
        assertEquals("fresh", read(1))
        assertEquals("fresh", read(2))
    }

    @Test fun observedAccountRoundTripDuringPluginReadRejectsOldResultAndNeverFallsBack() = runBlocking {
        var scope = "first"
        val pages = KugouGuestSearchPages<String> { scope }
        var native = 0
        val error = runCatching {
            pages.read("song", 1, 25, { "approved-plugin" },
                native = { native++; "native" },
                reviewed = { pin, current ->
                    assertEquals("approved-plugin", pin)
                    assertTrue(current())
                    scope = "intermediate"
                    assertFalse(current())
                    scope = "first"
                    assertFalse(current())
                    "stale"
                })
        }.exceptionOrNull()
        assertEquals("CANCELLED", error?.message)
        assertEquals(0, native)
    }

    @Test fun switchDuringSelectionNeverStartsEitherRead() = runBlocking {
        var scope = "first"
        val pages = KugouGuestSearchPages<String> { scope }
        var native = 0
        var reviewed = 0
        val error = runCatching {
            pages.read("song", 1, 25, { scope = "other"; "approved-plugin" },
                native = { native++; "native" },
                reviewed = { _, _ -> reviewed++; "plugin" },
            )
        }.exceptionOrNull()
        assertEquals("CANCELLED", error?.message)
        assertEquals(0, native)
        assertEquals(0, reviewed)
    }

    @Test fun coroutineCancellationEscapesWithoutNativeFallback() = runBlocking {
        val pages = KugouGuestSearchPages<String> { "guest" }
        val cancelled = CancellationException("fixture cancellation")
        val error = runCatching {
            pages.read("song", 1, 25, { "approved-plugin" },
                native = { error("cancellation must not fall back") },
                reviewed = { _, _ -> throw cancelled },
            )
        }.exceptionOrNull()
        assertSame(cancelled, error)
    }
}

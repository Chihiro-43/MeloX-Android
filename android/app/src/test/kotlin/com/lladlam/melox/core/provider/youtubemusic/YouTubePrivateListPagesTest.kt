package com.lladlam.melox.core.provider.youtubemusic

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class YouTubePrivateListPagesTest {
    private val original = YouTubePrivateListScope(1, false, 0, "en-US")
    private fun unexpected(): Nothing = throw AssertionError("wrong source")

    @Test fun eachShelfKeepsItsOwnFirstPageSource() = runBlocking {
        val pages = YouTubePrivateListPages<String>()
        var plugin: String? = null
        assertEquals("native", pages.read("albums", 1, 20, { original }, { plugin }, { "native" }) { _, _ -> unexpected() })
        plugin = "v1"
        assertEquals("reviewed", pages.read("artists", 1, 20, { original }, { plugin }, { unexpected() }) { _, valid ->
            assertTrue(valid()); "reviewed"
        })
        assertEquals("native", pages.read("albums", 2, 20, { original }, { plugin }, { "native" }) { _, _ -> unexpected() })
    }

    @Test fun cannotSwitchChannelOrPluginInTheMiddleOfAList() {
        for ((scope, plugin) in listOf(original.copy(channelRevision = 2) to "v1", original to "v2", original.copy(expired = true) to null)) {
            val pages = YouTubePrivateListPages<String>()
            runBlocking { pages.read("playlists", 1, 30, { original }, { "v1" }, { unexpected() }) { _, _ -> "first" } }
            assertThrows(IllegalStateException::class.java) {
                runBlocking { pages.read("playlists", 2, 30, { scope }, { plugin }, { unexpected() }) { _, _ -> unexpected() } }
            }
        }
    }

    @Test fun failedReviewedContinuationCannotRecoverWithNativeRows() {
        val pages = YouTubePrivateListPages<String>()
        runBlocking { pages.read("albums", 1, 20, { original }, { "v1" }, { unexpected() }) { _, _ -> emptyList<String>() } }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { pages.read<List<String>>("albums", 2, 20, { original }, { "v1" }, { unexpected() }) { _, _ -> null } }
        }
    }

    @Test fun wideLegacyPagesRemainNativeEvenWithAPlugin() = runBlocking {
        val pages = YouTubePrivateListPages<String>()
        assertEquals("native", pages.read("artists", 1, 250, { original }, { unexpected() }, { "native" }) { _, _ -> unexpected() })
    }
}

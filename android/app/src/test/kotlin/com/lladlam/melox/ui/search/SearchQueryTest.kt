package com.lladlam.melox.ui.search

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.SourceId
import com.lladlam.melox.core.network.MeloXSearchKind
import com.lladlam.melox.ui.AppTab
import com.lladlam.melox.ui.rootBackTab
import org.junit.Assert.*
import org.junit.Test

class SearchQueryTest {
    private val sources = setOf(MusicSource.Netease, MusicSource.Local).mapTo(mutableSetOf(), SourceId::fromBuiltIn)
    private val query = SearchQuery(MusicSource.Netease, "music", MeloXSearchKind.Songs, sources)

    @Test fun onlySongLinksUseDirectLookupEvenInUnifiedSearch() {
        val link = query.copy(keyword = "https://music.163.com/#/song?id=42")
        assertEquals(42L, link.linkedSongId)
        assertFalse(link.unified)
        assertNull(link.copy(source = MusicSource.Local).linkedSongId)
        assertNull(query.copy(keyword = "https://music.163.com/playlist?id=42").linkedSongId)
        assertNull(query.copy(keyword = "https://example.com/song?id=42").linkedSongId)
    }

    @Test fun unifiedSearchRequiresMultipleSourcesAndSongs() {
        assertTrue(query.unified)
        assertFalse(query.copy(unifiedSources = sources.take(1).toSet()).unified)
        assertFalse(query.copy(kind = MeloXSearchKind.Albums).unified)
    }

    @Test fun backCanReachRootWhenHomeIsHidden() {
        assertEquals(AppTab.Library, rootBackTab(listOf(AppTab.Library, AppTab.Settings)))
        assertEquals(AppTab.Home, rootBackTab(listOf(AppTab.Library, AppTab.Home)))
        assertEquals(AppTab.Settings, rootBackTab(listOf(AppTab.Settings)))
    }
}

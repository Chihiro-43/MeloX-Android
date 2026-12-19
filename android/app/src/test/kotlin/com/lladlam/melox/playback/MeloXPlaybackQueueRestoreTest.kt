package com.lladlam.melox.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class MeloXPlaybackQueueRestoreTest {
    private val entries = listOf(
        SavedQueueEntry(0, "a", "first-a"),
        SavedQueueEntry(2, "b", "first-b"),
        SavedQueueEntry(3, "a", "second-a"),
    )

    @Test
    fun savedEntryWinsOverAnOldIndexAndKeepsPosition() {
        assertEquals(2 to 4200L, selectSavedQueueEntry(entries, 0, "a", "second-a", 4200L))
    }

    @Test
    fun legacySnapshotPrefersTheIndexedCopyOfTheSong() {
        assertEquals(2 to 4200L, selectSavedQueueEntry(entries, 3, "a", null, 4200L))
    }

    @Test
    fun missingSongStartsTheNextUsableEntryFromTheBeginning() {
        assertEquals(1 to 0L, selectSavedQueueEntry(entries, 1, "missing", null, 4200L))
    }
}

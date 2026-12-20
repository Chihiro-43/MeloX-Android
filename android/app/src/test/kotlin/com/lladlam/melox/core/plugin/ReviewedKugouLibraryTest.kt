package com.lladlam.melox.core.plugin

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LinkedPluginLibrary
import com.lladlam.melox.core.provider.kugou.KugouPlatform
import com.lladlam.melox.core.provider.kugou.KugouSession
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReviewedKugouLibraryTest {
    private val id = "9007199254741001"

    @Test fun onlyTheOriginalGlobalCollectionIsAccepted() {
        val request = ReviewedKugouLibrary.request(JSONArray().put(id).put(2).put(27))
        assertEquals(27L, request.start)
        assertEquals(54L, request.end)
        assertEquals(0L, request.firstWire)
        val info = JSONObject("""{"data":[{"global_collection_id":"19","listid":"$id"},{"global_collection_id":"$id","listid":"21"}]}""")
        assertEquals("21", ReviewedKugouLibrary.matchSummary(info, request.id).getString("listid"))
        assertThrows(IllegalStateException::class.java) { ReviewedKugouLibrary.matchSummary(info, "21") }
        assertThrows(IllegalArgumentException::class.java) { ReviewedKugouLibrary.request(JSONArray().put(id).put(2).put(27).put("override")) }
    }

    @Test fun rejectsForeignOwnersAndKeepsPositionalMembers() {
        val reply = JSONObject("""{"userid":"70","data":{"global_collection_id":"$id","total":2,"files":[{"hash":"A"},{"hash":"A"}]}}""")
        ReviewedKugouLibrary.verifyAccount(reply, 70)
        assertThrows(IllegalStateException::class.java) { ReviewedKugouLibrary.verifyAccount(reply, 71) }
        assertThrows(IllegalStateException::class.java) { ReviewedKugouLibrary.files(reply, "21") }
        val batch = ReviewedKugouLibrary.files(reply, id)
        assertEquals(2L, batch.total)
        assertEquals(listOf("A", "A"), batch.rows.map { it.getString("hash") })
    }

    @Test fun standardAndLiteScopesAreDistinctAndExpireOnACredentialChange() {
        val standard = KugouSession("test-account", 70, "", 0, "test-dfid", "test-mid", "", "", "", "")
        val lite = standard.copy(platform = KugouPlatform.Lite)
        assertNotEquals(LinkedPluginLibrary.kugouScope(MusicSource.Kugou, standard), LinkedPluginLibrary.kugouScope(MusicSource.KugouLite, lite))
        assertNull(LinkedPluginLibrary.kugouScope(MusicSource.KugouLite, standard))
        assertNotEquals(LinkedPluginLibrary.kugouScope(MusicSource.Kugou, standard), LinkedPluginLibrary.kugouScope(MusicSource.Kugou, standard.copy(token = "rotated")))
    }
}

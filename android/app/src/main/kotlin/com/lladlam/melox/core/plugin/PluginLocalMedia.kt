package com.lladlam.melox.core.plugin

import android.content.Context
import android.net.Uri
import com.lladlam.melox.core.music.provider.MeloXUnifiedFavorites
import com.lladlam.melox.core.provider.local.LocalMediaScanner
import com.lladlam.melox.core.provider.local.LocalMusicRepository
import com.lladlam.melox.core.provider.local.LocalPlaylist
import com.lladlam.melox.core.provider.local.LocalRecognitionCoordinator
import com.lladlam.melox.core.provider.local.LocalTrackRecord
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal class PluginLocalMedia(context: Context) {
    private val appContext = context.applicationContext
    private val repository = LocalMusicRepository(appContext)

    fun playbackUri(id: String): Uri? {
        if (!id.matches(Regex("[a-f0-9]{64}"))) return null
        return repository.track(id)?.contentUri?.let(Uri::parse)?.takeIf { it.scheme == "content" }
    }

    fun isFavorite(id: String): Boolean = repository.track(id)?.isFavorite == true

    fun setFavorite(id: String, favorite: Boolean) = repository.setFavorite(id, favorite)

    fun lyrics(trackId: String): JSONObject {
        val document = repository.track(trackId)?.cachedLyrics
        val lines = JSONArray()
        val result = JSONObject().put("lines", lines)
        if (document == null) return result
        result.put("isUnsynchronized", document.isUnsynchronized)
        var bytes = 0
        var syllableCount = 0
        for (line in document.lines.sortedBy { it.timeMs }.take(2000)) {
            if (line.timeMs !in 0..86_400_000) continue
            val entry = JSONObject().put("timeMs", line.timeMs).put("text", line.text.take(4096))
            val duration = line.durationMs?.takeIf { it in 0..86_400_000 }
            entry.put("durationMs", duration)
            entry.put("translation", line.translation?.take(4096))
            entry.put("romanization", line.romanization?.take(4096))
            if (!document.isUnsynchronized) {
                val timing = line.syllables.asSequence().filter {
                    it.startTimeMs >= line.timeMs && it.endTimeMs > it.startTimeMs &&
                        it.endTimeMs <= 86_400_000 && (duration == null || it.endTimeMs <= line.timeMs + duration)
                }.take(minOf(512, 8000 - syllableCount)).sortedBy { it.startTimeMs }.toList()
                if (timing.isNotEmpty()) {
                    entry.put("syllables", JSONArray(timing.map {
                        JSONObject().put("text", it.text.take(4096)).put("startTimeMs", it.startTimeMs).put("endTimeMs", it.endTimeMs)
                    }))
                    syllableCount += timing.size
                }
            }
            var size = entry.toString().toByteArray(Charsets.UTF_8).size + 1
            if (bytes + size > 120 * 1024) {
                entry.remove("syllables")
                size = entry.toString().toByteArray(Charsets.UTF_8).size + 1
            }
            if (bytes + size > 120 * 1024) break
            bytes += size
            lines.put(entry)
        }
        return result
    }

    fun search(input: JSONObject): JSONObject {
        val query = input.opt("query") as? String ?: error("INVALID_ARGUMENT")
        val page = input.opt("page") as? Number ?: error("INVALID_ARGUMENT")
        val size = input.opt("pageSize") as? Number ?: error("INVALID_ARGUMENT")
        require(query.length <= 1024 && page.toDouble() == page.toInt().toDouble() && page.toInt() > 0 &&
            size.toDouble() == size.toInt().toDouble() && size.toInt() in 1..100) { "INVALID_ARGUMENT" }
        val keyword = query.trim()
        val records = repository.tracks().filter { record ->
            listOf(record.recognizedTitle, record.recognizedArtist, record.recognizedAlbum,
                record.title, record.displayName, record.artist, record.album)
                .any { it?.contains(keyword, ignoreCase = true) == true }
        }
        return page(records, page.toInt(), size.toInt(), ::track)
    }

    fun albums(method: String, args: JSONArray): JSONObject {
        val tracks = repository.tracks()
        val grouped = tracks.mapNotNull { record ->
            val albumName = (record.recognizedAlbum ?: record.album).trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            albumName to record
        }.groupBy { (albumName, _) -> albumName.lowercase() }
            .values
            .map { entries ->
                val title = entries.first().first
                val records = entries.map { it.second }
                val id = PluginPackageTrust.sha256("album:$title".toByteArray(Charsets.UTF_8))
                val artistNames = records.map { (it.recognizedArtist ?: it.artist).trim() }
                    .filter { it.isNotEmpty() }.distinct().take(16)
                Triple(id, title, records to artistNames)
            }
            .sortedBy { it.second.lowercase() }

        return when (method) {
            "searchAlbums" -> {
                val query = args.getString(0).trim()
                val page = args.getInt(1)
                val size = args.getInt(2)
                val matched = grouped.filter { (_, title, extra) ->
                    query.isEmpty() || title.contains(query, ignoreCase = true) ||
                        extra.second.any { it.contains(query, ignoreCase = true) }
                }
                page(matched, page, size) { (id, title, extra) ->
                    albumSummary(id, title, extra.first, extra.second)
                }
            }
            "albumDetail" -> {
                val id = args.getString(0)
                val page = args.getInt(1)
                val size = args.getInt(2)
                val target = grouped.firstOrNull { it.first == id } ?: error("NOT_FOUND")
                val records = target.third.first
                JSONObject()
                    .put("summary", albumSummary(target.first, target.second, records, target.third.second))
                    .put("tracks", page(records, page, size, ::track))
            }
            else -> error("UNSUPPORTED_OPERATION")
        }
    }

    fun artists(method: String, args: JSONArray): JSONObject {
        val tracks = repository.tracks()
        val byArtist = linkedMapOf<String, MutableList<LocalTrackRecord>>()
        tracks.forEach { record ->
            val rawArtist = (record.recognizedArtist ?: record.artist).trim().ifBlank { "未知歌手" }
            rawArtist.split(Regex("\\s*(?:/|、|&|,|;|；)\\s*"))
                .map(String::trim)
                .filter(String::isNotEmpty)
                .ifEmpty { listOf("未知歌手") }
                .forEach { name ->
                    byArtist.getOrPut(name) { mutableListOf() }.add(record)
                }
        }
        val entries = byArtist.entries.map { (name, records) ->
            Triple(PluginPackageTrust.sha256("artist:$name".toByteArray(Charsets.UTF_8)), name, records)
        }.sortedBy { it.second.lowercase() }

        return when (method) {
            "searchArtists" -> {
                val query = args.getString(0).trim()
                val page = args.getInt(1)
                val size = args.getInt(2)
                val matched = entries.filter { (_, name, _) ->
                    query.isEmpty() || name.contains(query, ignoreCase = true)
                }
                page(matched, page, size) { (id, name, records) ->
                    artistSummary(id, name, records)
                }
            }
            "artistDetail" -> {
                val id = args.getString(0)
                val page = args.getInt(1)
                val size = args.getInt(2)
                val target = entries.firstOrNull { it.first == id } ?: error("NOT_FOUND")
                JSONObject()
                    .put("summary", artistSummary(target.first, target.second, target.third))
                    .put("tracks", page(target.third, page, size, ::track))
            }
            else -> error("UNSUPPORTED_OPERATION")
        }
    }

    suspend fun scan(): JSONObject {
        val before = repository.tracks().map { it.fileKey }.toSet()
        val records = LocalMediaScanner(appContext, repository).scanAll()
        val after = records.map { it.fileKey }.toSet()
        return JSONObject()
            .put("total", records.size)
            .put("added", (after - before).size)
            .put("updated", (after intersect before).size)
            .put("removed", (before - after).size)
    }

    suspend fun recognize(trackId: String): JSONObject {
        val outcome = LocalRecognitionCoordinator(appContext, repository, allowPluginRanking = false).recognize(trackId)
        val matched = outcome.matched
        return JSONObject()
            .put("matched", matched != null)
            .apply {
                if (matched != null) {
                    put("title", matched.name)
                    put("artists", matched.artists)
                    if (matched.album.isNotBlank()) put("album", matched.album)
                }
            }
    }

    fun playlists(method: String, args: JSONArray): Any = repository.transaction {
        val playlists = repository.playlists().filter { it.id != MeloXUnifiedFavorites.PlaylistId }
        fun lookup(index: Int = 0): LocalPlaylist = playlists.firstOrNull { it.id == args.getString(index) } ?: error("NOT_FOUND")
        fun name(index: Int): String = args.getString(index).trim().also { require(it.isNotEmpty() && it.length <= 4096) }
        when (method) {
            "playlists", "writablePlaylists" -> page(playlists, args.getInt(0), args.getInt(1), ::summary)
            "searchPlaylists" -> page(playlists.filter { it.name.contains(args.getString(0).trim(), ignoreCase = true) }, args.getInt(1), args.getInt(2), ::summary)
            "playlistDetail" -> {
                val playlist = lookup()
                val indexed = repository.tracks().associateBy { it.fileKey }
                val members = playlist.trackKeys.distinct().mapNotNull(indexed::get)
                val tracks = page(members, args.getInt(1), args.getInt(2), ::track)
                val items = tracks.getJSONArray("items")
                val memberIds = JSONArray()
                for (i in 0 until items.length()) memberIds.put(items.getJSONObject(i).getString("id"))
                JSONObject().put("summary", summary(playlist).put("trackCount", members.size)).put("tracks", tracks).put("memberIds", memberIds)
            }
            "createPlaylist" -> LocalPlaylist(UUID.randomUUID().toString(), name(0)).also(repository::savePlaylist).let(::summary)
            "renamePlaylist" -> lookup().let { repository.savePlaylist(it.copy(name = name(1))); JSONObject.NULL }
            "deletePlaylist" -> lookup().let { repository.removePlaylist(it.id); JSONObject.NULL }
            "addTrackToPlaylist" -> {
                val playlist = lookup(1)
                val id = args.getJSONObject(0).getString("id")
                require(repository.track(id) != null) { "NOT_FOUND" }
                if (id !in playlist.trackKeys) repository.savePlaylist(playlist.withTrack(id))
                JSONObject.NULL
            }
            "removePlaylistMember" -> lookup().let {
                repository.savePlaylist(it.copy(trackKeys = it.trackKeys.filterNot { key -> key == args.getString(1) }))
                JSONObject.NULL
            }
            "movePlaylistMember" -> lookup().let {
                val keys = it.trackKeys.toMutableList()
                val member = args.getString(1)
                val anchorId = args.getString(2)
                require(member != anchorId && keys.count { key -> key == member } == 1 &&
                    keys.count { key -> key == anchorId } == 1) { "INVALID_ARGUMENT" }
                keys.remove(member)
                val anchor = keys.indexOf(anchorId)
                keys.add(anchor + if (args.getBoolean(3)) 0 else 1, member)
                repository.savePlaylist(it.copy(trackKeys = keys))
                JSONObject.NULL
            }
            else -> error("UNSUPPORTED_OPERATION")
        }
    }

    private fun albumSummary(id: String, title: String, records: List<LocalTrackRecord>, artists: List<String>): JSONObject =
        JSONObject().put("id", id)
            .put("title", title.take(4096))
            .put("trackCount", records.size)
            .apply {
                if (artists.isNotEmpty()) {
                    put("artists", JSONArray(artists.map { JSONObject().put("name", it.take(512)) }))
                }
            }

    private fun artistSummary(id: String, name: String, records: List<LocalTrackRecord>): JSONObject {
        val albumCount = records.mapNotNull { (it.recognizedAlbum ?: it.album).trim().takeIf(String::isNotEmpty) }.distinct().size
        return JSONObject().put("id", id)
            .put("name", name.take(512))
            .put("songCount", records.size)
            .apply { if (albumCount > 0) put("albumCount", albumCount) }
    }

    private fun summary(playlist: LocalPlaylist): JSONObject = JSONObject().put("id", playlist.id)
        .put("title", playlist.name.take(4096)).put("trackCount", playlist.trackKeys.size).put("isEditable", true)

    private fun track(record: LocalTrackRecord): JSONObject =
        JSONObject().put("id", record.fileKey)
            .put("title", (record.recognizedTitle ?: record.title).ifBlank { record.displayName }.ifBlank { "未知歌曲" }.take(512))
            .put("artists", JSONArray().put(JSONObject().put("name", (record.recognizedArtist ?: record.artist).ifBlank { "未知歌手" }.take(256))))
            .apply {
                (record.recognizedAlbum ?: record.album).takeIf(String::isNotBlank)?.let { put("album", JSONObject().put("name", it.take(256))) }
                record.durationMs.takeIf { it in 1..86_400_000 }?.let { put("durationMs", it) }
            }

    private fun <T> page(records: List<T>, page: Int, size: Int, encode: (T) -> JSONObject): JSONObject {
        require(page > 0 && size in 1..100)
        val offset = ((page.toLong() - 1) * size).coerceAtMost(records.size.toLong()).toInt()
        val items = records.drop(offset).take(size).map(encode)
        return JSONObject().put("items", JSONArray(items)).put("page", page).put("pageSize", size)
            .put("total", records.size).put("hasMore", offset + items.size < records.size)
    }

    companion object {
        val playlistMethods = setOf("playlists", "writablePlaylists", "searchPlaylists", "playlistDetail", "createPlaylist",
            "renamePlaylist", "deletePlaylist", "addTrackToPlaylist", "removePlaylistMember", "movePlaylistMember")
        val albumMethods = setOf("searchAlbums", "albumDetail")
        val artistMethods = setOf("searchArtists", "artistDetail")
    }
}

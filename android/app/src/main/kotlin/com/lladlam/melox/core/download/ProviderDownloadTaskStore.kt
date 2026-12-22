package com.lladlam.melox.core.download

import com.lladlam.melox.core.music.model.AudioQualityTier
import com.lladlam.melox.core.music.model.MeloXTrackJson
import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.plugin.PluginErrors
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Saves retry intent only. Resolved URLs/headers, credentials and automatic network work are absent. */
internal class ProviderDownloadTaskStore(directory: File) {
    data class Task(val track: MusicTrack, val quality: AudioQualityTier, val revision: String, val errorCode: String? = null,
        val accountScope: String? = null)
    private val files = ProviderDownloadFiles(directory)

    fun load(): List<Task> = files.rows(ProviderDownloadFiles.Part.Tasks).let { rows ->
        (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::decode) }
    }

    private fun decode(value: JSONObject): Task? = runCatching {
        val track = requireNotNull(MeloXTrackJson.decode(value.getJSONObject("track")))
        require(ProviderDownloadIndexCodec.identity(value) == key(track.id))
        val quality = AudioQualityTier.entries.first { it.name == value.getString("quality") }
        val revision = value.getString("revision").also { require(it.matches(REVISION)) }
        require(value.getString("state") in setOf("pending", "failed"))
        val code = if (value.getString("state") == "pending") "DOWNLOAD_INTERRUPTED" else
            value.getString("errorCode").takeIf(PluginErrors::known) ?: "DOWNLOAD_FAILED"
        val accountScope = if (value.has("accountScope") && !value.isNull("accountScope"))
            value.getString("accountScope").also { require(it.matches(Regex("[a-f0-9]{64}"))) } else null
        Task(track, quality, revision, code, accountScope)
    }.getOrNull()

    fun save(task: Task) = run {
        require(task.revision.matches(REVISION))
        require(task.errorCode == null || PluginErrors.known(task.errorCode))
        require(task.accountScope == null || task.accountScope.matches(Regex("[a-f0-9]{64}")))
        val update = JSONObject().put("source", task.track.id.sourceId.value).put("id", task.track.id.value)
            .put("track", MeloXTrackJson.encode(task.track)).put("quality", task.quality.name).put("revision", task.revision)
            .put("state", if (task.errorCode == null) "pending" else "failed")
            .put("errorCode", task.errorCode ?: JSONObject.NULL)
            .put("accountScope", task.accountScope ?: JSONObject.NULL)
        files.update(ProviderDownloadFiles.Part.Tasks) { rows ->
            val matching = matches(rows, task.track.id)
            require(matching.isEmpty() || (matching.size == 1 && decode(matching.single()) != null)) { "unrecognized retry row" }
            ProviderDownloadIndexCodec.merge(rows, JSONArray().put(update), emptySet())
        }
    }

    /** Old cancellation/dismissal must never delete a newer retry for the same resource. */
    fun remove(id: MusicResourceId, revision: String) = run {
        files.update(ProviderDownloadFiles.Part.Tasks) { rows ->
            val matching = matches(rows, id)
            if (matching.isEmpty()) return@update rows
            require(matching.size == 1) { "ambiguous retry rows" }
            val existing = requireNotNull(decode(matching.single())) { "unrecognized retry row" }
            if (existing.revision != revision) return@update rows
            JSONArray().also { result ->
                for (i in 0 until rows.length()) if (rows.opt(i) !== matching.single()) result.put(rows.opt(i))
            }
        }
    }

    /** No network work. Caller checks the recorded destination off-main; remove only the same revision. */
    fun settleIfReadable(task: Task, fileName: String, uri: String?, readable: () -> Boolean): Boolean {
        val current = files.generation()
        val owners = JSONArray(current.index)
        val matching = matches(JSONArray(current.tasks), task.track.id)
        if (matching.size != 1 || decode(matching.single())?.revision != task.revision) return false
        if (!ProviderDownloadIndexCodec.uniqueOwner(owners, key(task.track.id), fileName, uri) || !readable()) return false
        return files.ifCurrent(current) { remove(task.track.id, task.revision) }
    }

    private fun matches(rows: JSONArray, id: MusicResourceId) =
        (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { ProviderDownloadIndexCodec.identity(it) == key(id) }

    private fun key(id: MusicResourceId) = ProviderDownloadIndexCodec.key(id.sourceId.value, id.value)
    private companion object {
        val REVISION = Regex("[a-f0-9-]{36}")
    }
}

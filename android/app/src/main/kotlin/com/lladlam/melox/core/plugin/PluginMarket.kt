package com.lladlam.melox.core.plugin

import com.lladlam.melox.core.music.model.SourceId
import com.lladlam.melox.core.network.MeloXHttpClient
import com.lladlam.melox.core.network.readBoundedBytes
import okhttp3.Request
import org.json.JSONObject

/** Only download from the market repository. The index cannot specify an arbitrary URL. */
internal object PluginMarket {
    private const val root = "https://raw.githubusercontent.com/MeloX-Third/MeloX-Plugin-Market/main/"
    private val slug = Regex("org\\.melox\\.[a-z0-9-]{1,60}")
    private val digest = Regex("[a-f0-9]{64}")
    private val client by lazy {
        MeloXHttpClient.shared.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    data class Entry(val source: SourceId, val name: String, val version: String,
        val sha256: String, val bytes: Int, val note: String)

    private fun fetch(path: String, limit: Int): ByteArray {
        val request = Request.Builder().url(root + path).header("Cache-Control", "no-cache").build()
        return client.newCall(request).execute().use { response ->
            check(response.code == 200) { "HTTP ${response.code}" }
            response.body.byteStream().readBoundedBytes(limit)
        }
    }

    fun list(): List<Entry> = parse(fetch("index.json", 128 * 1024).decodeToString())

    fun parse(json: String): List<Entry> {
        val index = JSONObject(json)
        require(index.get("schema") == 1)
        val plugins = index.getJSONArray("plugins")
        require(plugins.length() in 1..100)
        val seen = mutableSetOf<SourceId>()
        return List(plugins.length()) { i ->
            val row = plugins.getJSONObject(i)
            val id = row.getString("id")
            require(slug.matches(id))
            val source = requireNotNull(SourceId.parse("plugin:$id"))
            require(seen.add(source))
            val version = row.getString("version")
            val name = row.getString("name")
            val hash = row.getString("sha256")
            val size = row.get("bytes") as? Int ?: error("Invalid size")
            val note = row.optString("note")
            require(version.length <= 80 && PluginVersion.valid(version))
            require(digest.matches(hash) && size in 1..4 * 1024 * 1024)
            require(name.isNotBlank() && name.length <= 80 && note.length <= 160)
            require((name + note).none { it.isISOControl() })
            Entry(source, name, version, hash, size, note)
        }
    }

    fun download(entry: Entry): ByteArray {
        require(digest.matches(entry.sha256) && entry.bytes in 1..4 * 1024 * 1024)
        return fetch("packages/${entry.sha256}.melox-plugin", entry.bytes).also { verify(entry, it) }
    }

    fun verify(entry: Entry, bytes: ByteArray) {
        require(bytes.size == entry.bytes && PluginPackageTrust.sha256(bytes) == entry.sha256)
        val manifest = PluginArchiveReader.read(bytes).manifest
        require(manifest.apiVersion == 1 && manifest.sourceId == entry.source &&
            manifest.version == entry.version && manifest.name == entry.name)
    }
}

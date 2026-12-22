package com.lladlam.melox.core.download

import android.util.AtomicFile
import com.lladlam.melox.core.plugin.PluginJson
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException

/** No Context, jobs, network calls, or initialization writes. All production writers share one lock. */
internal class ProviderDownloadFiles(private val directory: File) {
    enum class Part(val nameOnDisk: String, val maxBytes: Int) {
        Index("index.json", 16 * 1024 * 1024), Tasks("tasks-v1.json", 1024 * 1024)
    }
    data class Generation(val index: String, val tasks: String)
    private fun raw(part: Part): String {
        val base = File(directory, part.nameOnDisk)
        return try {
            AtomicFile(base).openRead().use { input ->
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(bytes.size() + n <= part.maxBytes) { "download metadata too large" }
                    bytes.write(buffer, 0, n)
                }
                Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
            }
        } catch (missing: FileNotFoundException) {
            if (base.exists() || File(base.path + ".bak").exists() || !directory.isDirectory || !directory.canRead()) throw missing
            "[]"
        }
    }
    private fun parse(part: Part, raw: String): JSONArray {
        if (part == Part.Tasks) PluginJson.check(raw, part.maxBytes)
        return JSONArray(raw).also { if (part == Part.Tasks) require(it.length() <= 100) }
    }
    fun rows(part: Part): JSONArray = synchronized(lock) { parse(part, raw(part)) }
    fun generation(): Generation = synchronized(lock) { Generation(raw(Part.Index), raw(Part.Tasks)) }
    /** Write exactly one document atomically, conditional on *both* unchanged generations. Never multi-file rename. */
    fun ifCurrent(expected: Generation, action: () -> Unit): Boolean = synchronized(lock) {
        if (generation() != expected) false else { action(); true }
    }
    fun update(part: Part, transform: (JSONArray) -> JSONArray) = synchronized(lock) {
        val previous = raw(part)
        val after = transform(parse(part, previous)).toString()
        val bytes = after.toByteArray(Charsets.UTF_8)
        require(bytes.size <= part.maxBytes)
        parse(part, after)
        if (previous == after) return@synchronized
        val file = AtomicFile(File(directory, part.nameOnDisk))
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) }
        catch (t: Throwable) { file.failWrite(out); throw t }
    }
    private companion object { val lock = Any() }
}

package com.lladlam.melox.core.plugin

import android.app.Instrumentation
import android.content.ContextWrapper
import com.lladlam.melox.core.music.provider.MusicProviderRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking

/** Offline upgrade test. Only reads archives explicitly staged in the debug app cache. */
internal object PluginMigrationChecks {
    private val sources = listOf("bilibili", "jellyfin", "kugou", "kugou-lite", "kuwo",
        "local", "netease", "qishui", "qqmusic", "spotify", "youtube-music")

    fun run(test: Instrumentation, evidence: MutableList<String>) {
        val target = test.targetContext
        val fixtures = File(target.cacheDir, "migration")
        val failed = mutableListOf<String>()
        for (name in sources) {
            val root = File(target.cacheDir, "upgrade-${UUID.randomUUID()}").apply { check(mkdir()) }
            val sandbox = object : ContextWrapper(target) {
                override fun getApplicationContext() = this
                override fun getFilesDir() = root
                override fun getNoBackupFilesDir() = root
            }
            var stage = "parse"
            try {
                fun archive(dir: String): ByteArray {
                    val file = File(fixtures, "$dir/$name.melox-plugin")
                    require(file.length() in 1..4 * 1024 * 1024)
                    return file.readBytes()
                }
                val old = archive("old")
                val next = archive("new")
                val candidate = PluginArchiveReader.read(next)
                val id = candidate.manifest.sourceId
                check(id.value == "plugin:org.melox.$name")
                check(PluginArchiveReader.read(old).manifest.sourceId == id)
                val registry = MusicProviderRegistry(emptyList())
                val store = PluginPackageStore(sandbox)
                val factory = PluginManager.ProviderFactory { pkg ->
                    val runtime = PluginRuntime(sandbox, pkg)
                    try {
                        val methods = org.json.JSONArray(runBlocking { runtime.invoke("__validate") })
                        PluginIpcPolicy.requireDeclaredMethods(pkg.manifest, (0 until methods.length()).map { methods.getString(it) }.toSet())
                        PluginManager.LoadedProvider(PluginMusicProvider(pkg.manifest, runtime, pkg.archiveSha256), runtime)
                    } catch (t: Throwable) {
                        runtime.close()
                        throw t
                    }
                }
                fun manager() = PluginManager(store, registry, factory)
                fun verify() {
                    check((registry[id] as? PluginMusicProvider)?.archiveDigest == candidate.archiveSha256)
                }
                manager().use {
                    stage = "install old"
                    it.install(old)
                    check(registry[id] == null)
                    it.enable(id)
                    check(registry[id] != null)
                    stage = "upgrade"
                    it.update(id, next, approvedManifest = candidate.manifest)
                    verify()
                }
                manager().use {
                    stage = "restore"
                    it.restore()
                    verify()
                    stage = "disable"
                    it.disable(id)
                    check(registry[id] == null)
                    it.uninstall(id)
                    check(store.read(id) == null)
                    stage = "reinstall"
                    it.install(next)
                    check(registry[id] == null)
                    it.enable(id)
                    verify()
                    it.uninstall(id)
                    check(registry[id] == null && store.read(id) == null)
                }
                evidence += "PASS $name upgrade, restore, disable, uninstall, reinstall"
            } catch (e: Exception) {
                failed += name
                evidence += "FAIL $name $stage: ${e.javaClass.simpleName} ${e.message?.take(120)}"
            } finally {
                root.deleteRecursively()
            }
        }
        check(failed.isEmpty()) { "Failed sources: $failed" }
        val golden = org.junit.runner.JUnitCore.runClasses(
            com.lladlam.melox.playback.LegacyTrackLocatorGoldenTest::class.java,
            com.lladlam.melox.core.provider.local.StrictLocalIndexRowsTest::class.java,
        )
        check(golden.wasSuccessful()) { golden.failures.joinToString() }
        evidence += "PASS ${golden.runCount} legacy locator and strict local index cases"
    }
}

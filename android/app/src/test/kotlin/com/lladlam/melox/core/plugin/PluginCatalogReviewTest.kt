package com.lladlam.melox.core.plugin

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginCatalogReviewTest {
    private val key by lazy { java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
    private val expectedPublisher get() = PluginPackageTrust.sha256(key.public.encoded)
    private val source = "org.example.fixture"
    private val manifest get() = JSONObject().put("id",source).put("name","fixture").put("version","1.0.0")
        .put("apiVersion",2).put("entry","index.js").put("capabilities",JSONArray().put("albums"))
        .put("catalogReads",JSONArray().put(JSONObject().put("capability","albums").put("entry","albumDetail")
            .put("operation","album.info").put("revision",1).put("identityPolicy","anonymous")))
    private fun archive(value: JSONObject, integrity: Boolean = true, signed: Boolean = false, script: String = "globalThis.meloxPlugin={albumDetail(){}}") : ByteArray {
        val files = linkedMapOf("manifest.json" to value.toString().toByteArray(), "index.js" to script.toByteArray())
        if (integrity) files["integrity.json"] = JSONObject().put("version",1).put("files",
            JSONObject(files.mapValues { PluginPackageTrust.sha256(it.value) })).toString().toByteArray()
        if (signed) {
            val sig = java.security.Signature.getInstance("SHA256withRSA").apply {
                initSign(key.private); update("MeloX-package-v1\n".toByteArray()); update(files.getValue("integrity.json"))
            }.sign()
            files["publisher.json"] = JSONObject().put("algorithm","RSA-SHA256")
                .put("publicKey",java.util.Base64.getEncoder().encodeToString(key.public.encoded))
                .put("signature",java.util.Base64.getEncoder().encodeToString(sig)).toString().toByteArray()
        }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip -> files.forEach { (name,bytes) -> zip.putNextEntry(ZipEntry(name));zip.write(bytes);zip.closeEntry() } }
        return output.toByteArray()
    }
    @Test fun actualArchiveIsInspectableButNotInstallableAndCannotInheritLegacyOrMissingRules() {
        val bytes = archive(manifest)
        assertTrue(runCatching { PluginArchiveReader.read(bytes) }.isFailure)
        val pkg = PluginArchiveReader.inspect(bytes)
        assertEquals(PluginPackageTrust.sha256(bytes), pkg.archiveSha256)
        val review = PluginCatalogReview.open(bytes, emptyList())
        assertFalse(review.readyForExplicitReview)
        assertTrue(runCatching { review.confirm(pkg.archiveSha256,expectedPublisher,review.requested) }.isFailure)
        assertTrue(PluginPermissions.describe(pkg.manifest).contains("album.info"))
        assertTrue(PluginPermissions.expands(pkg.manifest.copy(apiVersion=1), pkg.manifest))
        assertTrue(PluginPermissions.expands(pkg.manifest,pkg.manifest.copy(apiVersion=1)))
        for (field in listOf("authentication","networkDomains","mediaDomainSuffixes","contributions","loginJarHost","lanCookie")) {
            assertTrue(field,runCatching { PluginArchiveReader.inspect(archive(manifest.put(field,JSONArray()))) }.isFailure)
        }
        val mixed = manifest.put("capabilities",JSONArray().put("playlistWrite"))
        mixed.getJSONArray("catalogReads").getJSONObject(0).put("capability","playlistWrite").put("entry","writablePlaylists")
        val readOnly = PluginArchiveReader.inspect(archive(mixed)).manifest
        assertTrue(PluginIpcPolicy.methodAllowed(readOnly,"writablePlaylists"))
        assertFalse(PluginIpcPolicy.methodAllowed(readOnly,"addTrackToPlaylist"))
        PluginIpcPolicy.requireDeclaredMethods(readOnly,setOf("writablePlaylists"))
        mixed.getJSONArray("catalogReads").getJSONObject(0).put("entry","addTrackToPlaylist")
        assertTrue(runCatching { PluginArchiveReader.inspect(archive(mixed)) }.isFailure)
        assertTrue(runCatching { PluginArchiveReader.inspect(archive(manifest,integrity=false)) }.isFailure)
        assertTrue(runCatching { PluginArchiveReader.inspect(archive(manifest.put("apiVersion",1))) }.isFailure)
    }
    @Test fun confirmationBindsExactArchiveAndOriginalInvocationBeforeAdapterRuns() {
        val bytes = archive(manifest,signed=true)
        val inspected = PluginArchiveReader.inspect(bytes)
        val scope = inspected.manifest.catalogReads.single().bind(inspected.manifest.sourceId.value,inspected.archiveSha256)
        var calls = 0
        val adapter = object:CatalogReadAdapter {
            override val scope = scope
            override val output = CatalogShape.Record(mapOf("title" to CatalogShape.Text(20)))
            override val maxCalls = 1
            override fun bind(entryArguments:JSONArray) = object:CatalogBoundRead {
                override val expectedArguments = mapOf("id" to entryArguments.getString(0))
                override fun isCurrent() = true
                override fun read(current:()->Boolean):JSONObject { check(current());calls++;return JSONObject().put("title","fixture") }
            }
        }
        assertFalse(PluginCatalogReview.open(bytes,listOf(adapter)).readyForExplicitReview)
        assertFalse(PluginCatalogReview.open(bytes,listOf(adapter),"b".repeat(64)).readyForExplicitReview)
        var constructed = 0
        val registration = CatalogAdapterRegistration(scope) { _,expected ->
            check(expected == scope);constructed++;adapter
        }
        val reviewed = PluginCatalogReview.openRegistered(bytes,listOf(registration),expectedPublisher)
        assertEquals(0,constructed)
        val pkg = reviewed.candidate
        assertTrue(reviewed.readyForExplicitReview)
        assertTrue(runCatching { reviewed.confirm("b".repeat(64),expectedPublisher,reviewed.requested) }.isFailure)
        assertTrue(runCatching { reviewed.confirm(pkg.archiveSha256,expectedPublisher,CatalogApproval(emptyList())) }.isFailure)
        var live = true
        val dispatch = PluginDispatch.capture(pkg,"albumDetail",JSONArray().put("18"),PluginCapability.Albums) { live }
        val consent = reviewed.confirm(pkg.archiveSha256,expectedPublisher,reviewed.requested)
        assertFalse(consent.matches(pkg.copy(script="different")))
        consent.claimTrial(pkg)
        assertTrue(runCatching { consent.claimTrial(pkg) }.isFailure)
        assertEquals(0,constructed)
        val session = consent.open(pkg,dispatch)
        assertEquals(1,constructed)
        val message = JSONObject().put("operation","catalogRead").put("id","album.info").put("args",JSONObject().put("id","18"))
        assertEquals("fixture",session.read(message).getJSONObject("data").getString("title"))
        val replacement = PluginArchiveReader.inspect(archive(manifest,signed=true,script="globalThis.meloxPlugin={albumDetail(){return false}}"))
        assertTrue(runCatching { consent.open(replacement, dispatch) }.isFailure)
        live=false
        assertFalse(session.isCurrent()); assertTrue(runCatching { session.read(message) }.isFailure)
        assertEquals(1,calls)
    }
}

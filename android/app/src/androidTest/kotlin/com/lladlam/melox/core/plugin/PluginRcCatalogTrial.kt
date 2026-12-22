package com.lladlam.melox.core.plugin

import android.app.Instrumentation
import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Opt-in, one ephemeral fixture publisher and adapter. No hosted service, real account or durable installation. */
internal object PluginRcCatalogTrial {
    fun run(test: Instrumentation, evidence: MutableList<String>) = runBlocking {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pin = PluginPackageTrust.sha256(keys.public.encoded)
        val descriptor = JSONObject().put("capability","authentication").put("entry","authenticationStatus")
            .put("operation","fixture.status").put("revision",1).put("identityPolicy","anonymous")
        val source = "org.melox.rc.trial" + java.util.UUID.randomUUID().toString().replace("-","")
        val manifest = JSONObject().put("apiVersion",2).put("id",source).put("name","Offline fixture")
            .put("version","1.0.0").put("entry","index.js").put("capabilities",JSONArray().put("authentication"))
            .put("catalogReads",JSONArray().put(descriptor))
        val script = """globalThis.meloxPlugin={authenticationStatus: async host=>{
          if (Object.keys(host).sort().join(',') !== 'apiVersion,catalogRead,platform') throw Error('unexpected host surface');
          const response=await host.catalogRead('fixture.status',{});
          if (response.status!==200||response.data.signedIn!==false||Object.keys(response.data).length!==1) throw Error('invalid fixture');
          return {type:'signedOut'};
        }};"""
        val files = linkedMapOf("manifest.json" to manifest.toString().toByteArray(), "index.js" to script.toByteArray())
        files["integrity.json"] = JSONObject().put("version",1).put("files",JSONObject(files.mapValues { PluginPackageTrust.sha256(it.value) })).toString().toByteArray()
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keys.private);update("MeloX-package-v1\n".toByteArray());update(files.getValue("integrity.json"))
        }.sign()
        files["publisher.json"] = JSONObject().put("algorithm","RSA-SHA256").put("publicKey",Base64.encodeToString(keys.public.encoded,Base64.NO_WRAP))
            .put("signature",Base64.encodeToString(signature,Base64.NO_WRAP)).toString().toByteArray()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip -> files.forEach { (name,bytes) -> zip.putNextEntry(ZipEntry(name));zip.write(bytes);zip.closeEntry() } }
        val bytes = out.toByteArray()
        check(runCatching { PluginArchiveReader.read(bytes) }.isFailure)
        val inspected = PluginArchiveReader.inspect(bytes)
        var reads = 0
        val adapter = object: CatalogReadAdapter {
            override val scope = inspected.manifest.catalogReads.single().bind(inspected.manifest.sourceId.value, inspected.archiveSha256)
            override val output = CatalogShape.Record(mapOf("signedIn" to CatalogShape.Flag))
            override val maxCalls = 1
            override fun bind(entryArguments: JSONArray) = object: CatalogBoundRead {
                override val expectedArguments = emptyMap<String,Any>()
                override fun isCurrent() = true
                override fun read(current: () -> Boolean): JSONObject {
                    check(current() && entryArguments.length() == 0); reads++
                    return JSONObject().put("signedIn",false).put("unprojectedFixture","discarded")
                }
            }
        }
        val manager = MeloXPlugins.get(test.targetContext)
        val trial = PluginCatalogReview.open(bytes,listOf(adapter),pin)
        val consent = trial.confirm(inspected.archiveSha256,pin,trial.requested)
        fun absent() = !manager.plugins.value.containsKey(inspected.manifest.sourceId)
        check(absent())
        val result = manager.evaluateCatalogRead(trial,consent,PluginCapability.Authentication,"authenticationStatus",JSONArray())
        check(JSONObject(result).getString("type") == "signedOut" && reads == 1 && absent())
        check(runCatching { manager.evaluateCatalogRead(trial,consent,PluginCapability.Authentication,"authenticationStatus",JSONArray()) }.isFailure)
        check(reads == 1 && absent())
        var currentOwner=true
        val registry=com.lladlam.melox.core.music.provider.MeloXMusicProviders.create(test.targetContext)
        val id=inspected.manifest.sourceId
        val receipt=manager.stageReviewedCatalog(trial) { currentOwner }
        check(manager.plugins.value[inspected.manifest.sourceId]?.status==PluginManager.Status.Disabled && reads==1)
        try {
            val enabled=manager.enableReviewedCatalog(receipt,inspected.archiveSha256,pin,trial.requested)
            check(enabled.status==PluginManager.Status.Enabled && reads==1)
            check(runCatching { manager.enableReviewedCatalog(receipt,inspected.archiveSha256,pin,trial.requested) }.isFailure)
            val published=registry.require(id) as com.lladlam.melox.core.music.provider.AuthenticationCapability
            check(published.authenticationStatus() is com.lladlam.melox.core.music.model.MusicAuthenticationState.SignedOut && reads==2)
            currentOwner=false;check(!receipt.current())
            check(runCatching { published.authenticationStatus() }.isFailure && reads==2)
            val replacement=manager.stageReviewedCatalog(trial) { true }
            check(registry[id]==null && !receipt.current() && replacement.current() && manager.plugins.value[inspected.manifest.sourceId]?.status==PluginManager.Status.Disabled)
            manager.revokeReviewedCatalog(receipt)
            check(manager.plugins.value[inspected.manifest.sourceId]?.status==PluginManager.Status.Disabled)
            manager.revokeReviewedCatalog(replacement)
            check(absent())
        } finally { manager.revokeReviewedCatalog(receipt) }
        evidence += "PASS session-only reviewed registration, disabled staging, separate enable, owner revocation and same-byte reinstall"
        evidence += "PASS signed offline scoped trial: inspected ZIP, exact consent, isolated QuickJS, one projected read; no installation or consent replay"
    }
}

package com.lladlam.melox.core.plugin

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.plugin.PluginNativeSignIn.Mode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeSignInContractTest {
    @Test fun transportIsNotSelectedByAPluginSuppliedUrlOrByItsLabel() {
        assertTrue(PluginNativeSignIn.supports(MusicSource.QQMusic, Mode.WeChat))
        assertTrue(PluginNativeSignIn.supports(MusicSource.Kugou, Mode.Kugou))
        assertTrue(PluginNativeSignIn.supports(MusicSource.KugouLite, Mode.Kugou))
        assertFalse(PluginNativeSignIn.supports(MusicSource.KugouLite, Mode.Kuwo))
        assertFalse(PluginNativeSignIn.supports(MusicSource.AppleMusic, Mode.QQ))
        PluginUiContract.page(page("qqQr"))
        assertTrue(runCatching { PluginUiContract.page(page("https://example.test/login")) }.isFailure)
    }
    @Test fun aSelfDeclaredManifestDoesNotAuthorizeNativeLogin() {
        val source = requireNotNull(com.lladlam.melox.core.music.model.SourceId.parse("plugin:org.melox.qqmusic"))
        val manifest = PluginManifest(source, "QQ", "0.2.0", 1, "index.js", setOf(PluginCapability.UserInterface),
            setOf("u.y.qq.com", "c6.y.qq.com"), LegacyAccountLink.policy(source)?.second)
        val state = PluginManager.State(manifest, PluginManager.Status.Enabled, archiveSha256 = "0".repeat(64), integrityChecked = true)
        assertFalse(PluginNativeSignIn.allowed(state, Mode.QQ))
    }
    private fun page(mode: String) = JSONObject().put("title", "Login").put("template", "connection")
        .put("controls", org.json.JSONArray().put(JSONObject().put("type", "nativeSignIn").put("id", "login")
            .put("value", mode).put("label", "Login")))
}

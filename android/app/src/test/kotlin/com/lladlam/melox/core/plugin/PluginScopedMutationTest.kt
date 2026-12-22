package com.lladlam.melox.core.plugin
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class PluginScopedMutationTest {
    private val scope=CatalogScope("plugin:org.test","a".repeat(64),"favorites","setFavorite","test.favorite",1,"bound")
    private val b=PluginScopedMutation.Binding(scope,"account-1","install-1","gesture-1")
    private val args=mapOf("id" to "target","favorite" to true)
    private val ticket=PluginScopedMutation.Ticket.fromExplicitConsent(b,args)
    private fun msg()=JSONObject().put("operation","catalogMutate").put("id",scope.operation).put("args",JSONObject(args))
    private fun port(bindingValue:PluginScopedMutation.Binding=b, send:()->Boolean)=object:PluginScopedMutation.Port {
        override val binding=bindingValue; override val arguments=args; override fun isCurrent()=true; override fun dispatchOnce()=send()
    }
    @Test fun oneConsentAcrossConcurrentReopens() {
        val sends=AtomicInteger()
        val p=port { sends.incrementAndGet(); true }
        val pool=Executors.newFixedThreadPool(4)
        try {
            val results=(1..12).map {pool.submit(Callable {runCatching {PluginScopedMutation.open(2,b,ticket,p){true}.mutate(msg())}})}.map {it.get()}
            assertEquals(1,sends.get());assertEquals(1,results.count {it.isSuccess})
            val data=results.single{it.isSuccess}.getOrThrow().getJSONObject("data")
            assertEquals(3,data.length());assertEquals("target",data.getString("id"));assertTrue(data.getBoolean("committed"))
        } finally { pool.shutdownNow() }
    }
    @Test fun lostReceiptNeverResendsAndSelectedDenialNeverDowngrades() {
        var n=0;val p=port{n++;error("private backend detail")}
        val c=PluginScopedMutation.open(2,b,ticket,p){true}
        val mismatch=msg().apply{getJSONObject("args").put("favorite",false)}
        assertEquals("INVALID_ARGUMENT",runCatching{c.mutate(mismatch)}.exceptionOrNull()?.message)
        repeat(2){assertEquals("WRITE_OUTCOME_UNKNOWN",runCatching{c.mutate(msg())}.exceptionOrNull()?.message)}
        assertEquals(1,n)
    }
    @Test fun reinstallAccountChangesAndV1CannotBorrowConsent() {
        val p=port{error("must never send")}
        for (bad in listOf(b.copy(installationRevision="install-2"),b.copy(accountRevision="account-2"),b.copy(invocation="gesture-2"),b.copy(scope=scope.copy(digest="b".repeat(64))))) {
            assertTrue(runCatching{PluginScopedMutation.open(2,bad,ticket,p){true}}.isFailure)
        }
        assertTrue(runCatching{PluginScopedMutation.open(1,b,ticket,p){true}}.isFailure)
        var current=true
        val c=PluginScopedMutation.open(2,b,ticket,p){current}
        current=false;assertEquals("PERMISSION_DENIED",runCatching{c.mutate(msg())}.exceptionOrNull()?.message)
        current=true;assertEquals("PERMISSION_DENIED",runCatching{c.mutate(msg())}.exceptionOrNull()?.message)
    }
}

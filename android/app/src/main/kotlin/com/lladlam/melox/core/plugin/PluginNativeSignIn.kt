package com.lladlam.melox.core.plugin

import android.content.Context
import android.os.SystemClock
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.provider.kugou.*
import com.lladlam.melox.core.provider.kuwo.KuwoPhoneAuthClient
import com.lladlam.melox.core.provider.qqmusic.*
import com.lladlam.melox.core.provider.qishui.*
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Fixed login transports. Rendered by trusted native UI; nothing entered here crosses the JS IPC. */
internal class PluginNativeSignIn private constructor(
    context: Context, private val manager: PluginManager, private val installed: PluginManager.State,
    private val mode: Mode, private val clock: () -> Long = SystemClock::elapsedRealtime,
) : Closeable {
    enum class Mode(val wire: String) { QQ("qqQr"), WeChat("wechatQr"), Kugou("kugouQr"), Kuwo("kuwoSms"),
        YouTubeWeb("youtubeWeb"), YouTubeChannel("youtubeChannel"), QishuiCar("qishuiCar") }
    enum class Status { Idle, Waiting, Scanned, Ready, Expired, Rejected }
    sealed interface Image {
        class Encoded(val bytes: ByteArray) : Image
        class Text(val value: String) : Image
    }
    data class View(val status: Status, val image: Image? = null)
    private class Credential(val accountId: String, val fields: Map<String, String>)
    private class CarChallenge(val qr: QishuiCarAuth.CarQr, val guard: QishuiCarAuth.Guard)
    private class CarGrant(val credential: QishuiCarAuth.CarCredential, val profile: QishuiCarAuth.CarProfile?)
    private class Transaction(val until: Long) {
        var qr: Any? = null
        var image: Image? = null
        var phone: String? = null
        var credential: Credential? = null
        var carGrant: CarGrant? = null
        var status = Status.Waiting
    }
    private val app = context.applicationContext
    private val source = installed.manifest.sourceId
    private val auth = requireNotNull(installed.manifest.authentication)
    private val binding = checkNotNull(LegacyAccountLink.policy(source)).first
    private val vault = PluginAccountVault(app, source)
    private val stamp = vault.sessionStamp()
    private val priorCar = if (mode == Mode.QishuiCar) {
        QishuiSessionStore.carDeviceId(app)
        QishuiSessionStore.read(app)
    } else null
    private val car by lazy { QishuiCarAuth() }
    private val lock = Mutex()
    @Volatile private var closed = false
    @Volatile private var transaction: Transaction? = null
    private var nextSms = 0L
    private val qq by lazy { QQMusicQrLoginClient() }
    private val kuwo by lazy { KuwoPhoneAuthClient() }
    private val kg by lazy {
        val lite = binding == MusicSource.KugouLite
        val identity = if (lite) KugouSessionStore.readLite(app) else KugouSessionStore.read(app)
        // Do not send the old legacy login's tokens when opening an independent plugin account.
        KugouLoginClient({ identity.copy(token = "", userId = 0, vipToken = "", vipType = 0, auth = "") },
            platform = if (lite) KugouPlatform.Lite else KugouPlatform.Standard)
    }

    private fun current() = !closed && manager.plugins.value[source] === installed && allowed(installed, mode) &&
        vault.sessionStamp() == stamp && (priorCar == null || QishuiSessionStore.read(app) == priorCar)
    private fun checkCurrent(expected: Transaction? = null) {
        check(current() && (expected == null || transaction === expected && clock() < expected.until)) { "AUTH_EXPIRED" }
    }
    private fun View.finishIfTerminal(t: Transaction): View {
        if (status in setOf(Status.Expired, Status.Rejected)) {
            transaction = null
            t.credential = null
            t.carGrant = null
        }
        return this
    }

    suspend fun begin(): View = lock.withLock {
        checkCurrent()
        require(mode != Mode.Kuwo)
        val tx = Transaction(clock() + if (mode == Mode.QishuiCar) 300_000L else 180_000L)
        transaction = tx
        try {
            when (mode) {
                Mode.QQ, Mode.WeChat -> {
                    val qr = qq.createSession(if (mode == Mode.QQ) QQMusicQrLoginMethod.QQ else QQMusicQrLoginMethod.WeChat)
                    checkCurrent(tx)
                    require(qr.imageBytes.size in 1..512 * 1024 && qr.imageMimeType in setOf("image/png", "image/jpeg", "image/gif"))
                    tx.qr = qr
                    tx.image = Image.Encoded(qr.imageBytes.copyOf())
                }
                Mode.Kugou -> {
                    val qr = kg.createQrSession()
                    checkCurrent(tx)
                    require(qr.qrContentUrl.length <= 512 && qr.qrContentUrl.startsWith("https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode="))
                    tx.qr = qr
                    tx.image = Image.Text(qr.qrContentUrl)
                }
                Mode.QishuiCar -> {
                    val created = car.createQr()
                    checkCurrent(tx)
                    require(created.pngBase64.length <= 700_000)
                    val pixels = android.util.Base64.decode(created.pngBase64, android.util.Base64.DEFAULT)
                    require(pixels.size in 1..512 * 1024)
                    tx.qr = CarChallenge(created, car.createGuard())
                    tx.image = Image.Encoded(pixels)
                }
                Mode.Kuwo, Mode.YouTubeWeb, Mode.YouTubeChannel -> error("UNSUPPORTED_OPERATION")
            }
            View(Status.Waiting, tx.image)
        } catch (e: Throwable) {
            if (transaction === tx) transaction = null
            throw e
        }
    }

    suspend fun poll(): View = lock.withLock {
        checkCurrent()
        val tx = transaction ?: return@withLock View(Status.Idle)
        if (clock() >= tx.until) return@withLock View(Status.Expired).finishIfTerminal(tx)
        if (tx.status == Status.Ready || mode == Mode.Kuwo) return@withLock View(tx.status, tx.image)
        try {
            val status = when (val qr = tx.qr) {
                is QQMusicQrLoginSession -> when (val state = qq.checkSession(qr)) {
                    QQMusicQrLoginState.Waiting -> Status.Waiting
                    QQMusicQrLoginState.Scanned -> Status.Scanned
                    QQMusicQrLoginState.Expired -> Status.Expired
                    QQMusicQrLoginState.Rejected -> Status.Rejected
                    is QQMusicQrLoginState.Authorized -> {
                        val session = QQMusicSessionStore.parse(state.cookie)
                        require(session.isLoggedIn)
                        tx.credential = credential(session.uin, mapOf("uin" to session.uin, "qm_keyst" to session.musicKey))
                        Status.Ready
                    }
                }
                is KugouQrLoginSession -> when (val state = kg.checkQrSession(qr.key)) {
                    KugouQrLoginState.Waiting -> Status.Waiting
                    KugouQrLoginState.Scanned -> Status.Scanned
                    KugouQrLoginState.Expired -> Status.Expired
                    is KugouQrLoginState.Unknown -> Status.Rejected
                    is KugouQrLoginState.Authorized -> {
                        val lite = binding == MusicSource.KugouLite
                        val session = if (lite) KugouSessionStore.readLite(app) else KugouSessionStore.read(app)
                        val id = state.userId.toString()
                        tx.credential = credential(id, mapOf("userid" to id, "token" to state.token,
                            "mid" to session.mid, "dfid" to session.dfid.ifBlank { "-" }))
                        Status.Ready
                    }
                }
                is CarChallenge -> {
                    val result = car.checkQr(qr.qr.token)
                    when (result.status) {
                        QishuiCarAuth.CarQrStatus.Waiting -> Status.Waiting
                        QishuiCarAuth.CarQrStatus.Scanned -> Status.Scanned
                        QishuiCarAuth.CarQrStatus.Expired -> Status.Expired
                        QishuiCarAuth.CarQrStatus.Refused -> Status.Rejected
                        QishuiCarAuth.CarQrStatus.Confirmed -> {
                            checkCurrent(tx)
                            val device = checkNotNull(priorCar).carDeviceId
                            val grant = car.exchange(result.authCode, qr.guard, device)
                            checkCurrent(tx)
                            val profile = try { car.profile(grant, device) }
                            catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (_: Exception) { null }
                            require(grant.expiresAt > System.currentTimeMillis() && (profile?.id.orEmpty().isNotBlank() || grant.openId.isNotBlank()))
                            tx.carGrant = CarGrant(grant, profile)
                            Status.Ready
                        }
                    }
                }
                else -> Status.Rejected
            }
            checkCurrent(tx)
            tx.status = status
            if (status == Status.Ready) { tx.qr = null; tx.image = null }
            View(status, tx.image).finishIfTerminal(tx)
        } catch (e: Throwable) {
            // The OAuth exchange may already have occurred. Do not repeat it from the poll loop.
            if (transaction === tx) transaction = null
            tx.credential = null
            tx.carGrant = null
            throw e
        }
    }

    suspend fun requestSms(phone: String): View = lock.withLock {
        require(mode == Mode.Kuwo && phone.matches(Regex("[0-9]{5,15}"))) { "INVALID_ARGUMENT" }
        checkCurrent()
        check(clock() >= nextSms) { "RATE_LIMITED" }
        nextSms = clock() + 60_000
        transaction = null
        kuwo.sendCode(phone)
        checkCurrent()
        transaction = Transaction(clock() + 180_000).also { it.phone = phone }
        View(Status.Waiting)
    }
    suspend fun verifySms(code: String): View = lock.withLock {
        require(mode == Mode.Kuwo && code.matches(Regex("[0-9]{4,8}"))) { "INVALID_ARGUMENT" }
        val old = checkNotNull(transaction) { "AUTH_EXPIRED" }
        checkCurrent(old)
        val phone = checkNotNull(old.phone) { "AUTH_EXPIRED" }
        // Consume the challenge before the potentially ambiguous write.
        old.phone = null
        val result = kuwo.login(phone, code)
        checkCurrent(old)
        require(result.isLoggedIn)
        old.credential = credential(result.userId, mapOf("uid" to result.userId, "loginSid" to result.token))
        old.status = Status.Ready
        View(Status.Ready)
    }
    suspend fun confirm() = withContext(Dispatchers.IO) {
        lock.withLock {
            val tx = checkNotNull(transaction) { "AUTH_EXPIRED" }
            checkCurrent(tx)
            val credential = tx.credential
            val carGrant = tx.carGrant
            check(credential != null || carGrant != null) { "AUTH_EXPIRED" }
            transaction = null
            tx.credential = null
            tx.carGrant = null
            manager.commitReviewedAccount(installed) {
                check(!closed && vault.sessionStamp() == stamp) { "AUTH_EXPIRED" }
                if (carGrant != null) {
                    val c = carGrant.credential
                    val profile = carGrant.profile
                    check(c.expiresAt > System.currentTimeMillis()) { "AUTH_EXPIRED" }
                    val previousPc = vault.selected()
                    // Confirmation switches the active channel only. Keep the PC slot encrypted for manual reuse.
                    if (previousPc != null) vault.activate(null)
                    try {
                        QishuiSessionStore.saveTicket(app, c.ticket, c.privateKeyB64, c.guardCert, c.guardTsSign,
                            c.accessCode, c.expiresAt, profile?.id?.takeIf(String::isNotBlank) ?: c.openId,
                            profile?.nickname.orEmpty(), profile?.avatarUrl.orEmpty(), expected = priorCar)
                    } catch (failure: Exception) {
                        if (previousPc != null && vault.selected() == null) {
                            runCatching { vault.activate(previousPc) }.exceptionOrNull()?.let(failure::addSuppressed)
                        }
                        throw failure
                    }
                } else {
                    val selected = checkNotNull(credential)
                    vault.importSessionAndActivate("${binding.displayName} · ${selected.accountId}", selected.fields, auth, selected.accountId)
                }
            }
        }
    }
    private fun credential(id: String, values: Map<String, String>): Credential {
        if (id.isBlank() || values.keys != auth.fields.toSet() || !LegacyAccountLink.validFields(source, values)) throw IOException("AUTH_EXPIRED")
        return Credential(id, values)
    }
    override fun close() { closed = true; transaction = null }

    companion object {
        internal fun supports(source: MusicSource, mode: Mode): Boolean = when (mode) {
            Mode.QQ, Mode.WeChat -> source == MusicSource.QQMusic
            Mode.Kugou -> source in setOf(MusicSource.Kugou, MusicSource.KugouLite)
            Mode.Kuwo -> source == MusicSource.Kuwo
            Mode.QishuiCar -> source == MusicSource.Qishui
            Mode.YouTubeWeb, Mode.YouTubeChannel -> source == MusicSource.YouTubeMusic
        }
        fun allowed(state: PluginManager.State, mode: Mode): Boolean {
            if (state.status != PluginManager.Status.Enabled || !state.integrityChecked ||
                PluginCapability.UserInterface !in state.manifest.capabilities) return false
            if (mode == Mode.YouTubeWeb || mode == Mode.YouTubeChannel) {
                val bound = com.lladlam.melox.core.provider.youtubemusic.LegacyYouTubeLibrary.binding
                return state.manifest.sourceId == bound.source && state.manifest.authentication == null &&
                    PluginCapability.UserLibrary in state.manifest.capabilities && bound.isTrusted(state.archiveSha256)
            }
            val auth = state.manifest.authentication ?: return false
            val source = LegacyAccountLink.approved(state.manifest.sourceId, state.archiveSha256, auth) ?: return false
            return supports(source, mode) && if (mode == Mode.QishuiCar)
                PluginCapability.SessionAdapter in state.manifest.capabilities && auth.type == "apiToken" else auth.type == "session"
        }
        fun open(context: Context, manager: PluginManager, state: PluginManager.State, mode: Mode): PluginNativeSignIn {
            require(mode != Mode.YouTubeWeb && mode != Mode.YouTubeChannel && allowed(state, mode) && manager.plugins.value[state.manifest.sourceId] === state)
            return PluginNativeSignIn(context, manager, state, mode)
        }
    }
}

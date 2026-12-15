package com.lladlam.melox.ui.account

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.lladlam.melox.core.provider.qishui.QishuiApiClient
import com.lladlam.melox.core.provider.qishui.QishuiApiClient.QrStatus
import com.lladlam.melox.core.provider.qishui.QishuiSessionStore
import com.lladlam.melox.ui.glass.MeloXGlassButton
import com.lladlam.melox.ui.glass.MeloXGlassButtonStyle
import com.lladlam.melox.ui.glass.MeloXPinnedListPage
import com.lladlam.melox.ui.legal.MeloXLegalLinks
import com.lladlam.melox.ui.MeloXBottomContentClearance
import androidx.compose.ui.res.stringResource
import com.lladlam.melox.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

@Composable
fun QishuiLoginScreen(onDismiss: () -> Unit, onLoggedIn: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val api = remember { QishuiApiClient({ QishuiSessionStore.read(context) }) }
    var refresh by remember { mutableIntStateOf(0) }
    var qr by remember { mutableStateOf<QishuiApiClient.Qr?>(null) }
    val loadingText = stringResource(R.string.qishui_qr_loading)
    var status by remember { mutableStateOf(loadingText) }
    var error by remember { mutableStateOf<String?>(null) }
    val latestOnLoggedIn by rememberUpdatedState(onLoggedIn)
    BackHandler(onBack = onDismiss)
    LaunchedEffect(refresh) {
        qr = null; error = null; status = loadingText
        try {
            val created = api.createQr(android.os.Build.MODEL.orEmpty())
            qr = created
            status = context.getString(R.string.qishui_qr_scan_instruction)
            val deadline = android.os.SystemClock.elapsedRealtime() + 200_000
            var pollDelay = 2_000L
            while (android.os.SystemClock.elapsedRealtime() + pollDelay < deadline) {
                delay(pollDelay)
                pollDelay = 2_000
                val state = api.pollQr(created)
                val session = state.session
                if (session != null) {
                    val profile = api.profile(session)
                        ?: throw IllegalStateException(context.getString(R.string.qishui_profile_missing))
                    coroutineContext.ensureActive()
                    QishuiSessionStore.save(context, session.sessionId, session.cookie, profile.id, profile.displayName)
                    latestOnLoggedIn()
                    return@LaunchedEffect
                }
                when (state.status) {
                    QrStatus.Expired -> {
                        status = context.getString(R.string.qishui_qr_expired)
                        return@LaunchedEffect
                    }
                    QrStatus.VerificationRequired -> {
                        status = context.getString(R.string.qishui_qr_verification_required)
                        return@LaunchedEffect
                    }
                    QrStatus.RateLimited -> {
                        status = context.getString(R.string.qishui_qr_rate_limited)
                        pollDelay = 60_000
                        if (android.os.SystemClock.elapsedRealtime() + pollDelay >= deadline) return@LaunchedEffect
                    }
                    QrStatus.Scanned -> status = context.getString(R.string.qishui_qr_scanned)
                    QrStatus.Confirmed -> status = context.getString(R.string.qishui_qr_confirmed)
                    QrStatus.Waiting -> Unit
                }
            }
            status = context.getString(R.string.qishui_qr_timeout)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: context.getString(R.string.qishui_login_failed)
        }
    }
    val bitmap = remember(qr) { qr?.let { value ->
        runCatching {
            val matrix = QRCodeWriter().encode(value.link, BarcodeFormat.QR_CODE, 640, 640)
            Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888).apply {
                setPixels(IntArray(640 * 640) { index -> if (matrix[index % 640, index / 640]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }, 0, 640, 0, 0, 640, 640)
            }
        }.getOrNull()
    } }
    MeloXPinnedListPage(title = stringResource(R.string.qishui_login_title), onNavigateBack = onDismiss, bottomPadding = MeloXBottomContentClearance) {
        item {
            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Text(stringResource(R.string.qishui_account_title), style = MaterialTheme.typography.titleLarge)
                if (bitmap != null) Image(bitmap.asImageBitmap(), stringResource(R.string.qishui_qr_content_description), Modifier.size(240.dp))
                else if (error == null && qr == null) CircularProgressIndicator()
                Text(error ?: status, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .72f))
                Text(stringResource(R.string.qishui_qr_hint),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .52f))
                MeloXGlassButton(onClick = { refresh++ }, style = MeloXGlassButtonStyle.BorderedProminent) { Text(stringResource(R.string.qishui_refresh_qr)) }
                MeloXLegalLinks()
            }
        }
    }
}

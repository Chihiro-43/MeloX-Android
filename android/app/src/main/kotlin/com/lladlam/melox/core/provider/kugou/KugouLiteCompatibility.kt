package com.lladlam.melox.core.provider.kugou

import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.provider.LegacyProviderRegistration

/** Legacy construction and playback cache identity for this source. */
internal val kugouLiteCompatibility = LegacyProviderRegistration(
    source = MusicSource.KugouLite,
    construct = {
        KugouLiteProvider(
            sessionProvider = { KugouSessionStore.readLite(context) },
            context = context,
            httpClient = httpClient,
            persistAuth = { auth -> KugouSessionStore.updateLiteEntitlements(context, auth = auth) },
            persistDfid = { dfid -> KugouSessionStore.updateLiteDfid(context, dfid) },
            onAuthExpired = { KugouSessionStore.clearLiteLogin(context) },
            persistVip = { vip ->
                KugouSessionStore.updateLiteEntitlements(
                    context = context,
                    vipType = vip.vipType,
                    vipExpiresAtEpochSeconds = vip.expiresAtEpochSeconds,
                    superVip = vip.superVip,
                    vipActive = vip.isVip,
                    freeListenEligible = vip.freeListen,
                )
            },
        )
    },
    playbackScope = { context ->
        KugouSessionStore.readLite(context).let { session ->
            listOf(session.userId, session.token, session.vipToken, session.dfid, session.auth).joinToString("|")
        }
    },
)

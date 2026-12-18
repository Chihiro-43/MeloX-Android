package com.lladlam.melox.ui.player

import androidx.compose.ui.Modifier

/**
 * Layout probe hook retained for player-root measurement call sites.
 *
 * The fork originally routed this through a diagnostics audit object that
 * only logged when a developer settings flag was enabled. Those diagnostics
 * are intentionally not part of the upstream contribution, so the hook is
 * kept as a no-op to preserve the call sites without pulling in debug code.
 */
internal fun Modifier.playerSizeProbe(tag: String): Modifier = this

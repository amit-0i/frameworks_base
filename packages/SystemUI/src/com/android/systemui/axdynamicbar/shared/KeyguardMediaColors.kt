/*
 * Copyright (C) 2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.shared

import android.graphics.drawable.Drawable
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import com.android.systemui.media.controls.shared.ARTWORK_COLOR_SAMPLE_SIZE
import com.android.systemui.media.controls.shared.extractArtworkColorScheme
import com.google.ux.material.libmonet.dynamiccolor.DynamicScheme
import java.util.WeakHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Both the pill and its expanded player can use the completed scheme for the same drawable.
private val artworkSchemes = WeakHashMap<Drawable, DynamicScheme?>()

@Composable
internal fun rememberKeyguardMediaColors(artwork: Drawable?): ColorScheme {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val fallback = remember(context, configuration) { dynamicDarkColorScheme(context) }
    if (artwork == null) return fallback

    val scheme by produceState(artworkSchemes[artwork], artwork) {
        if (!artworkSchemes.containsKey(artwork)) {
            // Drawable bounds may also be in use by the UI. Capture a small bitmap on main.
            val sample = try {
                artwork.toBitmap(ARTWORK_COLOR_SAMPLE_SIZE, ARTWORK_COLOR_SAMPLE_SIZE)
            } catch (_: RuntimeException) {
                null
            }
            artworkSchemes[artwork] = sample?.let {
                withContext(Dispatchers.Default) { extractArtworkColorScheme(it) }
            }
        }
        value = artworkSchemes[artwork]
    }

    return remember(fallback, scheme) {
        scheme?.let {
            fallback.copy(
                primary = Color(it.primary),
                onPrimary = Color(it.onPrimary),
                secondary = Color(it.secondary),
                secondaryContainer = Color(it.secondaryContainer),
                onSecondaryContainer = Color(it.onSecondaryContainer),
                tertiary = Color(it.tertiary),
                surface = Color(it.surface),
                onSurface = Color(it.onSurface),
                onSurfaceVariant = Color(it.onSurfaceVariant),
                surfaceContainerHigh = Color(it.surfaceContainerHigh),
                outline = Color(it.outline),
                outlineVariant = Color(it.outlineVariant),
            )
        } ?: fallback
    }
}

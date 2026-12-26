/*
 * Copyright (C) 2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.media.controls.shared

import android.graphics.Bitmap
import android.graphics.Color
import androidx.annotation.WorkerThread
import com.google.ux.material.libmonet.dynamiccolor.DynamicScheme
import com.google.ux.material.libmonet.hct.Hct
import com.google.ux.material.libmonet.scheme.SchemeContent
import com.google.ux.material.libmonet.scheme.SchemeMonochrome
import com.google.ux.material.libmonet.score.Score

internal const val ARTWORK_COLOR_SAMPLE_SIZE = 128
private const val NO_SEED = Color.TRANSPARENT

@WorkerThread
internal fun extractArtworkColorScheme(artwork: Bitmap): DynamicScheme? {
    try {
        if (artwork.isRecycled) return null
        val longestSide = maxOf(artwork.width, artwork.height)
        val sample = if (longestSide > ARTWORK_COLOR_SAMPLE_SIZE) {
            Bitmap.createScaledBitmap(
                artwork,
                (artwork.width * ARTWORK_COLOR_SAMPLE_SIZE / longestSide).coerceAtLeast(1),
                (artwork.height * ARTWORK_COLOR_SAMPLE_SIZE / longestSide).coerceAtLeast(1),
                true,
            )
        } else {
            artwork
        }
        val bitmap = if (sample.config == Bitmap.Config.HARDWARE) {
            sample.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        } else {
            sample
        }
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val populations = mutableMapOf<Int, Int>()
        for (pixel in pixels) {
            if (Color.alpha(pixel) < 128) continue
            val opaque = pixel or Color.BLACK
            populations[opaque] = (populations[opaque] ?: 0) + 1
        }
        if (populations.isEmpty()) return null

        // Keep the sampled colors so quantization does not merge small accents into grays.
        return artworkColorSchemeFromSeed(Score.score(populations, 1, NO_SEED).first())
    } catch (_: IllegalStateException) {
        // The media session may replace a bitmap while it is being sampled.
        return null
    }
}

internal fun artworkColorSchemeFromSeed(seed: Int): DynamicScheme {
    val color = Hct.fromInt(seed)
    return if (color.chroma < 5.0) {
        SchemeMonochrome(color, true, 0.0)
    } else {
        SchemeContent(color, true, 0.0)
    }
}

/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.systemui.nowplaying

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import android.view.Display
import android.view.View
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.isVisible
import com.android.systemui.res.R
import com.android.systemui.statusbar.phone.LyricsFetcher
import com.android.wm.shell.shared.handles.RegionSamplingHelper
import com.google.ux.material.libmonet.hct.Hct
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

class NowPlayingView(
    context: Context,
    private val samplingExecutor: Executor,
) : FrameLayout(context) {

    companion object {
        private const val TAG = "NowPlayingView"
        const val ICON_STYLE_DISABLED = 0
        const val ICON_STYLE_APP = 1
        const val ICON_STYLE_MUSIC = 2
        private const val MARQUEE_SPEED_PX_PER_SEC = 30f
        private const val MARQUEE_DELAY_MS = 1500L
        private const val MARQUEE_GAP_MULTIPLIER = 3f
        private const val MAX_WIDTH_RATIO = 0.55f
        private const val NEARBY_LYRIC_OPACITY = 0.88f
        private const val LYRIC_TRANSITION_MS = 300L
    }

    private val trackPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private val compactPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
    }

    private val lyricPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private val lyricNotePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val lyricNoteBounds = RectF()
    private val ellipsizedLyrics = LruCache<String, CharSequence>(16)
    private val lyricInterpolator = AnimationUtils.loadInterpolator(
        context,
        android.R.interpolator.fast_out_slow_in,
    )

    private var activeLyricColor = Color.WHITE
    private var nearbyLyricColor = Color.WHITE
    private var requestedLyricColor = Color.WHITE
    private var requestedNearbyLyricColor = Color.WHITE
    private var lyricBackgroundIsDark = true
    private var lyricDozing = false
    private var lyricVisible = false
    private var lyricRegionSampler: RegionSamplingHelper? = null
    private var samplingLyrics = false
    private val lyricScreenLocation = IntArray(2)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var marqueeStartRunnable: Runnable? = null

    var trackTitle: String = ""
        set(value) {
            field = value
            resetMarquee()
            if (value.isNotEmpty() && visible) {
                post {
                    if (!suppressed && visible) {
                        isVisible = true
                        alpha = currentAlpha
                    }
                }
            }
            invalidate()
        }

    var artistName: String = ""
        set(value) {
            field = value
            resetMarquee()
            invalidate()
        }

    var textColor: Int = 0xFFFFFFFF.toInt()
        set(value) {
            if (field == value && trackPaint.color == value) return
            field = value
            trackPaint.color = value
            artistPaint.color = value and 0x00FFFFFF or 0xB3000000.toInt()
            compactPaint.color = value
            updateIconTint()
            invalidate()
        }

    internal fun setLyricColors(active: Int, nearby: Int) {
        requestedLyricColor = active
        requestedNearbyLyricColor = nearby
        updateLyricColors()
    }

    internal fun setLyricDozing(dozing: Boolean) {
        if (lyricDozing == dozing) return
        lyricDozing = dozing
        updateLyricColors()
        updateLyricSampling()
    }

    private fun updateLyricColors() {
        val darkBackground = lyricDozing || lyricBackgroundIsDark
        activeLyricColor = lyricTone(requestedLyricColor, darkBackground, 92.0, 15.0)
        nearbyLyricColor = lyricTone(requestedNearbyLyricColor, darkBackground, 86.0, 24.0)
        lyricNotePaint.colorFilter = PorterDuffColorFilter(activeLyricColor, PorterDuff.Mode.SRC_IN)
        val shadow = if (darkBackground) Color.BLACK else Color.WHITE
        lyricPaint.setShadowLayer(1.5f * resources.displayMetrics.density, 0f, 0f, shadow)
        invalidate()
    }

    // Adjust tone while retaining the hue selected by the artwork, theme, or color picker.
    private fun lyricTone(
        color: Int,
        darkBackground: Boolean,
        lightTone: Double,
        darkTone: Double,
    ): Int {
        val hct = Hct.fromInt(color)
        val tone = if (darkBackground) maxOf(hct.tone, lightTone) else minOf(hct.tone, darkTone)
        if (tone == hct.tone) return color
        val chroma = if (hct.chroma < 5.0) 0.0 else hct.chroma
        return ColorUtils.setAlphaComponent(Hct.from(hct.hue, chroma, tone).toInt(), Color.alpha(color))
    }

    private fun updateLyricSampling() {
        val shouldSample =
            lyricsMode && lyricVisible && !lyricDozing && isAttachedToWindow &&
                display?.displayId == Display.DEFAULT_DISPLAY
        if (shouldSample == samplingLyrics) return
        samplingLyrics = shouldSample
        if (shouldSample) {
            val sampler = lyricRegionSampler ?: RegionSamplingHelper(
                this,
                object : RegionSamplingHelper.SamplingCallback {
                    override fun onRegionDarknessChanged(isRegionDark: Boolean) {
                        if (!samplingLyrics || lyricBackgroundIsDark == isRegionDark) return
                        lyricBackgroundIsDark = isRegionDark
                        updateLyricColors()
                    }

                    override fun getSampledRegion(sampledView: View): Rect = lyricSamplingBounds()
                },
                context.mainExecutor,
                samplingExecutor,
            ).also { lyricRegionSampler = it }
            sampler.setWindowVisible(true)
            sampler.start(lyricSamplingBounds())
        } else {
            lyricRegionSampler?.stop()
        }
    }

    private fun lyricSamplingBounds(): Rect {
        getLocationOnScreen(lyricScreenLocation)
        val baseline = lyricBaseline()
        val textSize = trackPaint.textSize
        val gap = textSize * 1.12f
        val contentWidth = width * MAX_WIDTH_RATIO
        val centerX = horizontalCenter(contentWidth)
        val left = (centerX - contentWidth / 2f).roundToInt().coerceIn(0, width)
        val right = (centerX + contentWidth / 2f).roundToInt().coerceIn(0, width)
        val top = (baseline - gap + trackPaint.ascent()).roundToInt().coerceIn(0, height)
        val bottom = (baseline + gap + trackPaint.descent()).roundToInt().coerceIn(0, height)
        return Rect(left, top, right, bottom).apply {
            offset(lyricScreenLocation[0], lyricScreenLocation[1])
        }
    }

    var verticalPosition: Float = 0.98f
        set(value) {
            field = value.coerceIn(0.1f, 1.0f)
            lyricRegionSampler?.updateSamplingRect()
            invalidate()
        }

    var horizontalPosition: Float = 0.5f
        set(value) {
            val position = value.coerceIn(0f, 1f)
            if (field == position) return
            field = position
            lyricRegionSampler?.updateSamplingRect()
            invalidate()
        }

    var iconStyle: Int = ICON_STYLE_DISABLED
        set(value) {
            field = value.coerceIn(ICON_STYLE_DISABLED, ICON_STYLE_MUSIC)
            invalidate()
        }

    var iconSizeDp: Int = 24
        set(value) {
            field = value.coerceIn(5, 40)
            updateIconSize()
            invalidate()
        }

    var useCompactStyle: Boolean = false
        set(value) {
            field = value
            resetMarquee()
            invalidate()
        }

    var lyricsMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            cancelLyricAnimation()
            settleLyrics()
            resetMarquee()
            updateLyricSampling()
            invalidate()
        }

    private data class LyricViewport(
        val lines: List<LyricsFetcher.LyricLine>,
        val position: Float,
    )

    private var lyricLines: List<LyricsFetcher.LyricLine> = emptyList()
    private var lyricIndex = -1
    private var lyricPosition = -1f
    private var outgoingLyrics: LyricViewport? = null
    private var lyricFade = 1f
    private var lyricLineAnimator: ValueAnimator? = null

    fun setLyricPosition(lines: List<LyricsFetcher.LyricLine>, index: Int) {
        val sameTimeline = lines === lyricLines
        if (index == lyricIndex && (sameTimeline || index < 0)) {
            lyricLines = lines
            return
        }

        val previous = LyricViewport(lyricLines, lyricPosition)
        val scroll = sameTimeline && abs(index - lyricIndex) == 1
        lyricLines = lines
        lyricIndex = index
        cancelLyricAnimation()

        if (lyricsMode && showing && isShown && ValueAnimator.areAnimatorsEnabled()) {
            val target = index.toFloat()
            if (!scroll) {
                outgoingLyrics = previous
                lyricPosition = target
                lyricFade = 0f
            }
            val startPosition = lyricPosition
            val startFade = lyricFade
            lyricLineAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = LYRIC_TRANSITION_MS
                interpolator = lyricInterpolator
                addUpdateListener {
                    val progress = it.animatedFraction
                    lyricPosition = startPosition + (target - startPosition) * progress
                    lyricFade = startFade + (1f - startFade) * progress
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        lyricLineAnimator = null
                        settleLyrics()
                        invalidate()
                    }
                })
            }
            lyricLineAnimator?.start()
        } else {
            settleLyrics()
        }
        invalidate()
    }

    private fun cancelLyricAnimation() {
        lyricLineAnimator?.removeAllListeners()
        lyricLineAnimator?.cancel()
        lyricLineAnimator = null
    }

    private fun settleLyrics() {
        lyricPosition = lyricIndex.toFloat()
        outgoingLyrics = null
        lyricFade = 1f
    }

    var appPackageName: String = ""
        set(value) {
            field = value
            updateAppIcon()
        }

    private var appIconBitmap: Bitmap? = null
    private var defaultIconBitmap: Bitmap? = null
    private var defaultIconTintedBitmap: Bitmap? = null
    private var iconSize: Int = 0
    private val iconPaddingCompact: Float by lazy { 
        resources.getDimensionPixelSize(R.dimen.nowplaying_icon_padding_compact).toFloat()
    }
    private val iconPaddingNormal: Float by lazy { 
        resources.getDimensionPixelSize(R.dimen.nowplaying_icon_padding_normal).toFloat()
    }
    private val titleArtistGap: Float by lazy {
        resources.getDimensionPixelSize(R.dimen.nowplaying_title_artist_gap).toFloat()
    }

    private var fadeAnimator: ValueAnimator? = null
    private var marqueeAnimator: ValueAnimator? = null
    private var currentAlpha: Float = 0f
    private var marqueeOffset: Float = 0f
    private var needsMarquee: Boolean = false
    private var cachedMaxWidth: Float = 0f
    private var cachedWidth: Int = 0
    private var contentLeft: Float = 0f
    private var contentTop: Float = 0f
    private var contentRight: Float = 0f
    private var contentBottom: Float = 0f
    private val hitSlop: Float by lazy {
        24f * resources.displayMetrics.density
    }

    var suppressed: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                fadeAnimator?.removeAllListeners()
                fadeAnimator?.cancel()
                fadeAnimator = null
                showing = false
                stopMarquee()
                visible = false
            }
        }

    var visible: Boolean
        get() = isVisible
        set(value) {
            isVisible = value && !suppressed
            if (!isVisible) {
                currentAlpha = 0f
                alpha = 0f
            }
        }

    init {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = true
        isFocusable = true
        setWillNotDraw(false)
        visible = false
        val density = resources.displayMetrics.density
        trackPaint.textSize = 14f * density
        artistPaint.textSize = 12f * density
        compactPaint.textSize = 14f * density
        textColor = 0xFFFFFFFF.toInt()
        updateFontFamily()
        updateIconSize()
    }

    private fun updateFontFamily() {
        try {
            val fontFamily = context.resources.getString(
                com.android.internal.R.string.config_bodyFontFamily
            )
            val typeface = Typeface.create(fontFamily, Typeface.NORMAL)
            trackPaint.typeface = typeface
            artistPaint.typeface = typeface
            compactPaint.typeface = typeface
            lyricPaint.typeface = typeface
        } catch (e: Exception) {
            Log.e(TAG, "Error loading system font, using default", e)
            val typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            trackPaint.typeface = typeface
            artistPaint.typeface = typeface
            compactPaint.typeface = typeface
            lyricPaint.typeface = typeface
        }
    }

    private fun updateIconSize() {
        iconSize = (iconSizeDp * resources.displayMetrics.density).toInt()
        
        loadDefaultIcon()
        if (appPackageName.isNotEmpty()) {
            updateAppIcon()
        }
    }

    private fun loadDefaultIcon() {
        try {
            val drawable = ContextCompat.getDrawable(context, R.drawable.ic_music_note_24dp)
            drawable?.let {
                defaultIconBitmap?.recycle()
                defaultIconBitmap = it.toBitmap(iconSize, iconSize)
                updateIconTint()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading default icon", e)
        }
    }

    private fun updateIconTint() {
        defaultIconBitmap?.let { original ->
            try {
                defaultIconTintedBitmap?.recycle()
                defaultIconTintedBitmap = null
                
                val tintedBitmap = Bitmap.createBitmap(iconSize, iconSize, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(tintedBitmap)
                
                val paint = Paint().apply {
                    colorFilter = android.graphics.PorterDuffColorFilter(
                        textColor,
                        android.graphics.PorterDuff.Mode.SRC_IN
                    )
                }
                
                canvas.drawBitmap(original, 0f, 0f, paint)
                defaultIconTintedBitmap = tintedBitmap
            } catch (e: Exception) {
                Log.e(TAG, "Error tinting icon", e)
            }
        }
    }

    private fun updateAppIcon() {
        if (appPackageName.isEmpty()) {
            appIconBitmap?.recycle()
            appIconBitmap = null
            invalidate()
            return
        }

        try {
            val pm = context.packageManager
            val appIcon = pm.getApplicationIcon(appPackageName)
            appIconBitmap?.recycle()
            appIconBitmap = appIcon.toBitmap(iconSize, iconSize)
            invalidate()
        } catch (e: PackageManager.NameNotFoundException) {
            appIconBitmap?.recycle()
            appIconBitmap = null
            invalidate()
        } catch (e: Exception) {
            Log.e(TAG, "Error loading app icon", e)
        }
    }

    var showing = false
        private set

    fun show() {
        if (showing || suppressed || !hasDisplayContent()) return
        showing = true
        visible = true
        fadeTo(1f)
    }

    fun hide() {
        if (!showing && !visible) return
        if (!showing && fadeAnimator?.isRunning == true) return
        showing = false
        stopMarquee()
        fadeTo(0f)
    }

    private fun fadeTo(target: Float) {
        fadeAnimator?.removeAllListeners()
        fadeAnimator?.cancel()
        fadeAnimator = ValueAnimator.ofFloat(currentAlpha, target).apply {
            duration = (300 * kotlin.math.abs(target - currentAlpha)).toLong()
            addUpdateListener {
                currentAlpha = it.animatedValue as Float
                alpha = currentAlpha
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!showing) visible = false
                }
            })
            start()
        }
    }

    private fun resetMarquee() {
        stopMarquee()
        marqueeOffset = 0f
        needsMarquee = false
    }

    private fun stopMarquee() {
        marqueeAnimator?.cancel()
        marqueeAnimator = null
        marqueeStartRunnable?.let { mainHandler.removeCallbacks(it) }
        marqueeStartRunnable = null
    }

    private fun scheduleMarquee(distance: Float) {
        if (!showing || !isAttachedToWindow || marqueeStartRunnable != null ||
            marqueeAnimator?.isRunning == true) return
        marqueeStartRunnable = Runnable {
            marqueeStartRunnable = null
            if (showing && needsMarquee && isAttachedToWindow) startMarqueeAnimation(distance)
        }.also { mainHandler.postDelayed(it, MARQUEE_DELAY_MS) }
    }

    private fun startMarqueeAnimation(totalDistance: Float) {
        val duration = ((totalDistance / MARQUEE_SPEED_PX_PER_SEC) * 1000).toLong()
        
        marqueeAnimator = ValueAnimator.ofFloat(0f, totalDistance).apply {
            this.duration = duration
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            
            addUpdateListener { animator ->
                marqueeOffset = animator.animatedValue as Float
                invalidate()
            }
            
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetMarquee()
        cachedWidth = w
        cachedMaxWidth = w * MAX_WIDTH_RATIO
        ellipsizedLyrics.evictAll()
    }

    fun contentCenterOnScreen(): android.graphics.PointF {
        val location = IntArray(2)
        getLocationOnScreen(location)
        return android.graphics.PointF(
            location[0] + (contentLeft + contentRight) / 2f,
            location[1] + (contentTop + contentBottom) / 2f,
        )
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.action == android.view.MotionEvent.ACTION_DOWN) {
            val x = event.x
            val y = event.y
            val inBounds = x >= (contentLeft - hitSlop)
                    && x <= (contentRight + hitSlop)
                    && y >= (contentTop - hitSlop)
                    && y <= (contentBottom + hitSlop)
            if (!inBounds) return false
        }
        return super.onTouchEvent(event)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (defaultIconBitmap == null) updateIconSize()
        if (showing) {
            currentAlpha = 1f
            alpha = 1f
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        lyricVisible = isVisible
        updateLyricSampling()
    }

    override fun onDetachedFromWindow() {
        lyricRegionSampler?.let { sampler ->
            removeOnAttachStateChangeListener(sampler)
            removeOnLayoutChangeListener(sampler)
            sampler.stopAndDestroy()
        }
        lyricRegionSampler = null
        samplingLyrics = false
        lyricVisible = false
        super.onDetachedFromWindow()
        
        fadeAnimator?.cancel()
        fadeAnimator = null
        stopMarquee()

        cancelLyricAnimation()
        settleLyrics()

        mainHandler.removeCallbacksAndMessages(null)
        
        appIconBitmap?.recycle()
        appIconBitmap = null
        defaultIconBitmap?.recycle()
        defaultIconBitmap = null
        defaultIconTintedBitmap?.recycle()
        defaultIconTintedBitmap = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (!hasDisplayContent()) return

        val yPosition = height * verticalPosition

        if (cachedWidth != width) {
            resetMarquee()
            cachedWidth = width
            cachedMaxWidth = width * MAX_WIDTH_RATIO
            ellipsizedLyrics.evictAll()
        }

        val centerX = horizontalCenter(cachedMaxWidth)
        if (lyricsMode) {
            drawLyricsStyle(canvas, centerX, lyricBaseline(), cachedMaxWidth)
        } else if (useCompactStyle) {
            drawCompactStyleWithMarquee(canvas, centerX, yPosition, cachedMaxWidth)
        } else {
            drawNormalStyle(canvas, centerX, yPosition, cachedMaxWidth)
        }
    }

    private fun horizontalCenter(contentWidth: Float): Float =
        contentWidth / 2f + (width - contentWidth) * horizontalPosition

    private fun lyricBaseline(): Float {
        val gap = trackPaint.textSize * 1.12f
        val top = gap - trackPaint.ascent()
        val bottom = height - gap - trackPaint.descent()
        return if (bottom >= top) (height * verticalPosition).coerceIn(top, bottom) else height / 2f
    }

    private fun hasDisplayContent(): Boolean = trackTitle.isNotEmpty() ||
        (lyricsMode && !lyricLines.getOrNull(lyricIndex)?.text.isNullOrBlank())

    private fun drawLyricsStyle(canvas: Canvas, centerX: Float, yPosition: Float, maxWidth: Float) {
        val mainSize = trackPaint.textSize
        val gap = mainSize * 1.12f
        lyricPaint.textSize = mainSize

        val outgoingNoteOpacity = outgoingLyrics?.let {
            drawLyricRows(canvas, centerX, yPosition, maxWidth, gap, it.lines, it.position, 1f - lyricFade)
        } ?: 0f
        val noteOpacity = outgoingNoteOpacity +
            drawLyricRows(canvas, centerX, yPosition, maxWidth, gap, lyricLines, lyricPosition, lyricFade)
        if (noteOpacity > 0f) {
            defaultIconBitmap?.let { icon ->
                val centerY = yPosition + (lyricPaint.ascent() + lyricPaint.descent()) / 2f
                val halfSize = mainSize * 0.6f
                lyricNoteBounds.set(
                    centerX - halfSize, centerY - halfSize, centerX + halfSize, centerY + halfSize,
                )
                lyricNotePaint.alpha = (255f * noteOpacity.coerceAtMost(1f)).roundToInt()
                canvas.drawBitmap(icon, null, lyricNoteBounds, lyricNotePaint)
            }
        }

        contentLeft = centerX - maxWidth / 2f
        contentRight = centerX + maxWidth / 2f
        contentTop = yPosition - gap - mainSize
        contentBottom = yPosition + gap + mainSize * 0.3f
    }

    // A gap keeps the same baseline and fades to a note as the previous line leaves.
    private fun drawLyricRows(
        canvas: Canvas,
        centerX: Float,
        baseline: Float,
        maxWidth: Float,
        gap: Float,
        lines: List<LyricsFetcher.LyricLine>,
        position: Float,
        layerOpacity: Float,
    ): Float {
        val firstIndex = floor(position).toInt()
        val fraction = position - firstIndex
        val firstHasText = !lines.getOrNull(firstIndex)?.text.isNullOrBlank()
        val nextHasText = !lines.getOrNull(firstIndex + 1)?.text.isNullOrBlank()
        val textOpacity = when {
            firstHasText && nextHasText -> 1f
            firstHasText -> 1f - fraction
            nextHasText -> fraction
            else -> 0f
        }
        if (textOpacity > 0f && layerOpacity > 0f) {
            for (index in firstIndex - 1..firstIndex + 2) {
                val line = lines.getOrNull(index)?.text?.takeUnless { it.isBlank() } ?: continue
                val row = index - position
                val distance = abs(row)
                val emphasis = (1f - distance).coerceIn(0f, 1f)
                val opacity = (2f - distance).coerceIn(0f, 1f) * textOpacity * layerOpacity
                if (opacity == 0f) continue

                // Keep truncation stable while type is scaling between rows.
                val text = ellipsizedLyrics[line] ?: TextUtils.ellipsize(
                    line, lyricPaint, maxWidth, TextUtils.TruncateAt.END,
                ).also { ellipsizedLyrics.put(line, it) }
                lyricPaint.color = ColorUtils.blendARGB(nearbyLyricColor, activeLyricColor, emphasis)
                val lineOpacity = NEARBY_LYRIC_OPACITY + (1f - NEARBY_LYRIC_OPACITY) * emphasis
                lyricPaint.alpha = (lyricPaint.alpha * lineOpacity * opacity).roundToInt()

                val y = baseline + row * gap
                val scale = 0.72f + 0.28f * emphasis
                canvas.save()
                canvas.scale(scale, scale, centerX, y)
                canvas.drawText(text, 0, text.length, centerX, y, lyricPaint)
                canvas.restore()
            }
        }
        return (1f - textOpacity) * layerOpacity
    }

    private fun drawCompactStyleWithMarquee(canvas: Canvas, centerX: Float, yPosition: Float, maxWidth: Float) {
        val separator = if (artistName.isNotEmpty()) " ~ " else ""
        val fullText = "$trackTitle$separator$artistName"
        
        compactPaint.textSize = trackPaint.textSize
        compactPaint.color = trackPaint.color
        compactPaint.typeface = trackPaint.typeface
        
        val iconToDraw = when (iconStyle) {
            ICON_STYLE_APP -> appIconBitmap
            ICON_STYLE_MUSIC -> defaultIconTintedBitmap
            else -> null
        }
        
        val iconWidth = if (iconToDraw != null) iconSize + iconPaddingCompact else 0f
        val availableTextWidth = maxWidth - iconWidth
        val textWidth = compactPaint.measureText(fullText)
        
        needsMarquee = textWidth > availableTextWidth
        
        canvas.save()
        try {
            if (needsMarquee) {
                val gapWidth = compactPaint.measureText(" ") * MARQUEE_GAP_MULTIPLIER
                val totalWidth = textWidth + gapWidth
                
                val startX = centerX - (maxWidth / 2f)
                
                if (iconToDraw != null) {
                    val iconX = startX
                    val iconY = yPosition - (iconSize / 2f) - (compactPaint.textSize / 4f)
                    canvas.drawBitmap(iconToDraw, iconX, iconY, null)
                }
                
                val textStartX = startX + iconWidth
                canvas.clipRect(textStartX, 0f, startX + maxWidth, height.toFloat())
                
                val offset1 = -marqueeOffset
                val offset2 = offset1 + totalWidth
                
                canvas.drawText(fullText, textStartX + offset1, yPosition, compactPaint)
                canvas.drawText(fullText, textStartX + offset2, yPosition, compactPaint)

                scheduleMarquee(totalWidth)
            } else {
                stopMarquee()
                val totalContentWidth = iconWidth + textWidth
                val startX = centerX - (totalContentWidth / 2f)
                
                if (iconToDraw != null) {
                    val iconX = startX
                    val iconY = yPosition - (iconSize / 2f) - (compactPaint.textSize / 4f)
                    canvas.drawBitmap(iconToDraw, iconX, iconY, null)
                }
                
                val textX = startX + iconWidth
                canvas.drawText(fullText, textX, yPosition, compactPaint)
            }
        } finally {
            canvas.restore()
        }

        val halfW = maxWidth / 2f
        val textH = compactPaint.textSize
        contentLeft = centerX - halfW
        contentRight = centerX + halfW
        contentTop = yPosition - textH
        contentBottom = yPosition + (textH * 0.3f)
    }

    private fun drawNormalStyle(canvas: Canvas, centerX: Float, yPosition: Float, maxWidth: Float) {
        var currentY = yPosition
        
        val iconToDraw = when (iconStyle) {
            ICON_STYLE_APP -> appIconBitmap
            ICON_STYLE_MUSIC -> defaultIconTintedBitmap
            else -> null
        }
        
        if (iconToDraw != null) {
            val iconX = centerX - (iconSize / 2f)
            val iconY = currentY - iconSize - iconPaddingNormal
            canvas.drawBitmap(iconToDraw, iconX, iconY, null)
        }
        
        val trackWidth = trackPaint.measureText(trackTitle)
        needsMarquee = trackWidth > maxWidth
        
        canvas.save()
        try {
            if (needsMarquee) {
                val gapWidth = trackPaint.measureText(" ") * MARQUEE_GAP_MULTIPLIER
                val totalWidth = trackWidth + gapWidth
                
                canvas.clipRect(centerX - maxWidth/2f, 0f, centerX + maxWidth/2f, height.toFloat())
                
                val offset1 = centerX - maxWidth/2f - marqueeOffset
                val offset2 = offset1 + totalWidth
                
                compactPaint.textSize = trackPaint.textSize
                compactPaint.color = trackPaint.color
                compactPaint.typeface = trackPaint.typeface
                
                canvas.drawText(trackTitle, offset1, currentY, compactPaint)
                canvas.drawText(trackTitle, offset2, currentY, compactPaint)
                
                scheduleMarquee(totalWidth)
            } else {
                stopMarquee()
                val truncatedTrack = TextUtils.ellipsize(
                    trackTitle,
                    trackPaint,
                    maxWidth,
                    TextUtils.TruncateAt.END
                ).toString()
                
                canvas.drawText(truncatedTrack, centerX, currentY, trackPaint)
            }
        } finally {
            canvas.restore()
        }

        if (artistName.isNotEmpty()) {
            val truncatedArtist = TextUtils.ellipsize(
                artistName,
                artistPaint,
                maxWidth,
                TextUtils.TruncateAt.END
            ).toString()
            
            val artistY = currentY + trackPaint.textSize + titleArtistGap
            canvas.drawText(truncatedArtist, centerX, artistY, artistPaint)
        }

        val halfW = maxWidth / 2f
        val bottomY = if (artistName.isNotEmpty())
            currentY + trackPaint.textSize + titleArtistGap + artistPaint.textSize
        else
            currentY + trackPaint.textSize
        contentLeft = centerX - halfW
        contentRight = centerX + halfW
        contentTop = yPosition - (if (iconStyle != ICON_STYLE_DISABLED) iconSize + iconPaddingNormal else 0f)
        contentBottom = bottomY
    }

    fun updateTextSize(trackSize: Float, artistSize: Float) {
        val density = resources.displayMetrics.density
        trackPaint.textSize = trackSize * density
        artistPaint.textSize = artistSize * density
        compactPaint.textSize = trackSize * density
        ellipsizedLyrics.evictAll()
        resetMarquee()
        lyricRegionSampler?.updateSamplingRect()
        invalidate()
    }
}

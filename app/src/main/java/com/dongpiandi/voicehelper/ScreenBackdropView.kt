package com.dongpiandi.voicehelper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.view.View
import kotlin.math.roundToInt

/** Cached full-screen backdrop. The expensive blur is rendered once per voice session. */
@SuppressLint("ViewConstructor")
internal class ScreenBackdropView(
    context: Context,
    screenWidth: Int,
    screenHeight: Int,
) : View(context) {
    private val bitmapPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val destination =
        RectF(
            0f,
            0f,
            screenWidth.coerceAtLeast(1).toFloat(),
            screenHeight.coerceAtLeast(1).toFloat(),
        )

    private var backdropBitmap: Bitmap? = null
    private val blur = BackdropSize.forScreen(screenWidth, screenHeight)
    private var backdropNode: RenderNode? = null

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
        scrimPaint.shader =
            LinearGradient(
                0f,
                0f,
                0f,
                screenHeight.coerceAtLeast(1).toFloat(),
                intArrayOf(
                    Color.argb(82, 4, 7, 11),
                    Color.argb(104, 4, 7, 11),
                    Color.argb(132, 2, 4, 7),
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
    }

    fun setBackdrop(bitmap: Bitmap) {
        clearBackdrop()
        backdropBitmap = bitmap
        val width = blur.width
        val height = blur.height
        val colorMatrix =
            ColorMatrix().apply {
                setSaturation(0.76f)
                postConcat(
                    ColorMatrix().apply {
                        setScale(0.88f, 0.88f, 0.88f, 1f)
                    },
                )
            }
        val effect =
            RenderEffect.createColorFilterEffect(
                ColorMatrixColorFilter(colorMatrix),
                RenderEffect.createBlurEffect(
                    34f / blur.scaleX,
                    34f / blur.scaleY,
                    Shader.TileMode.CLAMP,
                ),
            )
        backdropNode =
            RenderNode("voice-helper-screen-backdrop").also { node ->
                node.setPosition(0, 0, width, height)
                node.pivotX = 0f
                node.pivotY = 0f
                node.scaleX = blur.scaleX
                node.scaleY = blur.scaleY
                node.setRenderEffect(effect)
                val recording = node.beginRecording(width, height)
                recording.drawBitmap(bitmap, null, Rect(0, 0, width, height), bitmapPaint)
                node.endRecording()
            }
        invalidate()
    }

    fun clearBackdrop() {
        backdropNode?.discardDisplayList()
        backdropNode = null
        backdropBitmap?.recycle()
        backdropBitmap = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (canvas.isHardwareAccelerated) backdropNode?.let(canvas::drawRenderNode)
        canvas.drawRect(destination, scrimPaint)
    }
}

// Blur fewer pixels, then scale the node back to cover the exact screen bounds.
internal data class BackdropSize(val width: Int, val height: Int, val scaleX: Float, val scaleY: Float) {
    companion object {
        fun forScreen(screenWidth: Int, screenHeight: Int): BackdropSize {
            val w = screenWidth.coerceAtLeast(1)
            val h = screenHeight.coerceAtLeast(1)
            val ratio = minOf(1f, 960f / maxOf(w, h))
            val width = (w * ratio).roundToInt().coerceAtLeast(1)
            val height = (h * ratio).roundToInt().coerceAtLeast(1)
            return BackdropSize(width, height, w.toFloat() / width, h.toFloat() / height)
        }
    }
}

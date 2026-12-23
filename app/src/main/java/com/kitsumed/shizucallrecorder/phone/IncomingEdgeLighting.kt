package com.kitsumed.shizucallrecorder.phone

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import com.kitsumed.shizucallrecorder.BuildConfig

internal object IncomingEdgeLighting {
    private var activePulse: ValueAnimator? = null

    fun show(context: Context, color: EdgeColor, opacity: Float = 0.72f) {
        if (!BuildConfig.LOCAL_CALL_CAPTURE) return
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return
        val manager = app.getSystemService(WindowManager::class.java) ?: return
        activePulse?.cancel()

        val border = object : View(app) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color.argb
                style = Paint.Style.STROKE
                strokeWidth = resources.displayMetrics.density * 5f
            }

            override fun onDraw(canvas: Canvas) {
                val inset = paint.strokeWidth / 2f
                val radius = resources.displayMetrics.density * 26
                canvas.drawRoundRect(RectF(inset, inset, width - inset, height - inset), radius, radius, paint)
            }
        }
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { alpha = opacity }
        if (runCatching { manager.addView(border, layout) }.isFailure) return
        activePulse = ValueAnimator.ofFloat(0.25f, 1f, 0.25f).apply {
            duration = 1_000
            repeatCount = 5
            addUpdateListener { border.alpha = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    runCatching { manager.removeViewImmediate(border) }
                    if (activePulse === animation) activePulse = null
                }
            })
            start()
        }
    }
}

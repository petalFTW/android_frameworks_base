/*
 * Copyright (C) 2026 The petalOS Project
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

package com.android.systemui.petalos

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.AnticipateInterpolator
import android.widget.FrameLayout
import com.android.systemui.CoreStartable
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.doze.DozeMachine
import com.android.systemui.doze.DozeTransitionCallback
import com.android.systemui.doze.DozeTransitionListener
import com.android.systemui.statusbar.phone.DozeServiceHost
import javax.inject.Inject

// plug in w/ screen off -> DozeTriggers fires a pulse, we slap a ring on black over it
@SysUISingleton
class PetalChargeAnim @Inject constructor(
    @Application private val context: Context,
    private val broadcastDispatcher: BroadcastDispatcher,
    private val powerManager: PowerManager,
    private val windowManager: WindowManager,
    private val dozeTransitions: DozeTransitionListener,
    private val dozeHost: DozeServiceHost,
    private val aodPopup: PetalAodPopup,
) : CoreStartable {

    private val handler = Handler(Looper.getMainLooper())
    private var root: FrameLayout? = null
    private var anim: Animator? = null
    private var pendingAt = 0L

    private val plugReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (style() == STYLE_OFF || powerManager.isInteractive) return
            pendingAt = SystemClock.elapsedRealtime()
        }
    }

    private val dozeCallback = object : DozeTransitionCallback {
        override fun onDozeTransition(oldState: DozeMachine.State, newState: DozeMachine.State) {
            handler.post {
                try { onDoze(newState) } catch (e: RuntimeException) {
                    android.util.Log.w(TAG, "charge anim shat itself", e)
                    teardown()
                }
            }
        }
    }

    override fun start() {
        broadcastDispatcher.registerReceiver(plugReceiver, IntentFilter(Intent.ACTION_POWER_CONNECTED))
        dozeTransitions.addCallback(dozeCallback)
        // notif landed mid-ring, bail quietly and let the popup own the pulse. no stopPulsing here
        aodPopup.addCardShownListener { teardown() }
    }

    private fun style() = Settings.Secure.getInt(context.contentResolver, KEY_STYLE, STYLE_OFF)

    private fun onDoze(state: DozeMachine.State) {
        when (state) {
            DozeMachine.State.DOZE_PULSING, DozeMachine.State.DOZE_PULSING_BRIGHT -> {
                if (root != null) return
                val fresh = SystemClock.elapsedRealtime() - pendingAt < PENDING_TTL_MS
                pendingAt = 0L
                // notif card wins if both land at once, no stacking two windows
                if (fresh && !PetalAodPopup.wantsBrightPulse()) show()
            }
            DozeMachine.State.DOZE_REQUEST_PULSE -> Unit
            else -> teardown()
        }
    }

    private fun level(): Int {
        val bm = context.getSystemService(BatteryManager::class.java) ?: return 0
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
    }

    private fun show() {
        val ring = RingView(context, level())
        val view = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            // tap = they actually want the phone
            setOnClickListener { wake() }
        }
        val size = dp(150f)
        view.addView(ring, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        try {
            windowManager.addView(view, layoutParams())
        } catch (e: RuntimeException) {
            android.util.Log.w(TAG, "window said no", e)
            return
        }
        root = view

        ring.scaleX = 0f
        ring.scaleY = 0f
        val popIn = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener { ring.scaleX = it.animatedValue as Float; ring.scaleY = ring.scaleX }
        }
        val sweep = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { ring.progress = it.animatedValue as Float }
        }
        val popOut = ValueAnimator.ofFloat(1f, 0f).apply {
            startDelay = 700
            duration = 320
            interpolator = AnticipateInterpolator(1.4f)
            addUpdateListener { ring.scaleX = it.animatedValue as Float; ring.scaleY = ring.scaleX }
        }
        anim = AnimatorSet().apply {
            playSequentially(popIn, sweep, popOut)
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) {
                    if (cancelled) return
                    // don't sit there burning a full pulse on black
                    try { dozeHost.stopPulsing() } catch (e: RuntimeException) {
                        android.util.Log.w(TAG, "stopPulsing whined", e)
                    }
                    teardown()
                }
            })
            start()
        }
    }

    private fun wake() {
        try {
            powerManager.wakeUp(SystemClock.uptimeMillis(), PowerManager.WAKE_REASON_TAP, "petal:charge_anim_tap")
        } catch (e: RuntimeException) {
            android.util.Log.w(TAG, "wake failed", e)
        }
        teardown()
    }

    private fun teardown() {
        anim?.cancel()
        anim = null
        val r = root ?: return
        root = null
        try { windowManager.removeView(r) } catch (e: RuntimeException) {
            android.util.Log.w(TAG, "couldn't yank the window", e)
        }
    }

    // same window setup as the aod popup, that one's proven on doze
    private fun layoutParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.OPAQUE,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        setFitInsetsTypes(0)
        title = "PetalChargeAnim"
        packageName = context.packageName
    }

    private fun dp(v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics).toInt()

    private class RingView(context: Context, private val level: Int) : View(context) {
        private val stroke = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 11f, context.resources.displayMetrics,
        )
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            color = 0x26FFFFFF
        }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
        }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 30f, context.resources.displayMetrics,
            )
        }
        private val oval = RectF()
        private val hsv = FloatArray(3)

        var progress = 0f
            set(v) { field = v; invalidate() }

        // 10% and under = red, 80%+ = green, hue slides in between
        private fun colorFor(pct: Float): Int {
            val t = ((pct - 10f) / 70f).coerceIn(0f, 1f)
            hsv[0] = 120f * t
            hsv[1] = 0.85f
            hsv[2] = 1f
            return Color.HSVToColor(hsv)
        }

        override fun onDraw(canvas: Canvas) {
            val inset = stroke / 2f + 1f
            oval.set(inset, inset, width - inset, height - inset)
            canvas.drawOval(oval, track)
            val now = level * progress
            arc.color = colorFor(now)
            // round cap on a 0 sweep still leaves a dot, which is fine tbh
            canvas.drawArc(oval, -90f, 360f * now / 100f, false, arc)
            val y = height / 2f - (label.descent() + label.ascent()) / 2f
            canvas.drawText("${now.toInt()}%", width / 2f, y, label)
        }
    }

    companion object {
        private const val TAG = "PetalChargeAnim"
        const val KEY_STYLE = "petal_charge_anim"
        const val STYLE_OFF = 0
        // plug event has to be this close to the pulse or it ain't ours
        private const val PENDING_TTL_MS = 5000L
    }
}

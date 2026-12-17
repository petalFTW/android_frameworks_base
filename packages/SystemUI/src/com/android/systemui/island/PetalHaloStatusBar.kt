/*
 * Copyright (C) 2026 The petalOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.island

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.app.WindowConfiguration
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.database.ContentObserver
import android.os.Handler
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.util.TypedValue
import android.util.FloatProperty
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.ScreenLifecycle
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.res.R
import com.android.systemui.shared.system.TaskStackChangeListener
import com.android.systemui.shared.system.TaskStackChangeListeners
import com.android.systemui.shared.system.ActivityManagerWrapper
import com.android.systemui.shade.NotificationShadeWindowView
import com.android.systemui.statusbar.core.StatusBarInitializer.StatusBarViewLifecycleListener
import com.android.systemui.statusbar.phone.NotificationIconContainer
import com.android.systemui.statusbar.policy.Clock
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.statusbar.phone.fragment.dagger.HomeStatusBarComponent
import java.lang.ref.WeakReference
import javax.inject.Inject

// halo keeps the camera's neighbours moving together
@SysUISingleton
class PetalHaloStatusBar @Inject constructor(
    @Application private val context: Context,
    @Main private val handler: Handler,
    private val hider: StatusBarIconHider,
    private val shadeWindow: NotificationShadeWindowView,
    private val wakefulness: WakefulnessLifecycle,
    private val screenLifecycle: ScreenLifecycle,
    private val keyguardState: KeyguardStateController,
) : StatusBarViewLifecycleListener {

    private var startContent: View? = null
    private var endContent: View? = null
    private var icons: WeakReference<NotificationIconContainer>? = null
    private var halo = true
    private var bornAt = 0L
    private var homeDepthClockAvailable = false
    private var launcherDestinationHome = true
    private var homeTaskVisible = false
    private val depthClockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (sendingUserId != ActivityManager.getCurrentUser()) return
            homeDepthClockAvailable = intent.getBooleanExtra("available",
                intent.getBooleanExtra("visible", false))
            launcherDestinationHome = intent.getBooleanExtra("home", true)
            updateHomeDepthClockVisibility()
        }
    }
    private val tasks = object : TaskStackChangeListener {
        override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo) {
            homeTaskVisible = taskInfo.configuration.windowConfiguration.activityType ==
                WindowConfiguration.ACTIVITY_TYPE_HOME
            updateHomeDepthClockVisibility()
            if (homeTaskVisible) queryDepthClock()
        }
    }

    private fun updateHomeDepthClockVisibility() {
        bar?.findViewById<Clock?>(R.id.clock)?.setHomeDepthClockHidden(
            homeDepthClockAvailable && launcherDestinationHome && homeTaskVisible)
    }

    private fun queryDepthClock() {
        context.sendBroadcastAsUser(Intent(ACTION_QUERY_DEPTH_CLOCK), UserHandle.CURRENT,
            android.Manifest.permission.STATUS_BAR_SERVICE)
    }

    // next start-side move within this window is a held icon coming in, bounce it
    private var bounceArmedAt = 0L
    // notif islands out right now, by cluster, until they DISMISS (the collapsed pill still counts).
    // music/call/charging never land in here
    private val notifIslands = HashSet<Cluster>()
    private val running = HashMap<View, Animator>()
    private var bar: View? = null
    // icons we've faded for the camera hole, so they can all be put back
    private val faded = java.util.WeakHashMap<View, Boolean>()
    private val checked = HashSet<View>()
    private var unlockPendingAt = 0L
    private val unlockTimeout = Runnable {
        unlockPendingAt = 0L
        stopUnlockEmergence()
    }
    private val motionClips = HashMap<View, Rect?>()
    private val unlockViews = HashSet<View>()
    private val offsets = HashMap<View, Float>()
    private val islandCoverage = HashMap<View, Float>()
    private val offsetX = object : FloatProperty<View>("haloOffsetX") {
        override fun get(v: View): Float = offsets[v] ?: 0f
        override fun setValue(v: View, value: Float) {
            offsets[v] = value
            applyMotion(v)
        }
    }
    private val hole = Rect()
    private val box = Rect()
    private val loc = IntArray(2)
    // every status bar draw: anything sitting in the punch-hole fades by how much of it is in there
    private val holeCheck = ViewTreeObserver.OnPreDrawListener {
        try {
            emergeAfterUnlock()
            clipCameraMotion()
            fadeForHole()
        } catch (t: Throwable) { /* never block a frame */ }
        true
    }

    private val keyguardCallback = object : KeyguardStateController.Callback {
        override fun onKeyguardShowingChanged() {
            updateHomeDepthClockVisibility()
            if (keyguardState.isShowing) {
                unlockPendingAt = 0L
                stopUnlockEmergence()
            } else if (unlockPendingAt == 0L) {
                prepareUnlock()
            }
            bar?.invalidate()
        }

        override fun onKeyguardGoingAwayChanged() {
            if (keyguardState.isKeyguardGoingAway && unlockPendingAt == 0L) prepareUnlock()
        }
    }

    // lock screen bar: carrier text + system icons, halo'd too. falls into place on wake
    // waking starts ~300ms before the panel lights up. park both sides first, fall once it's on
    private var parked = false
    private val wakeObserver = object : WakefulnessLifecycle.Observer {
        override fun onStartedWakingUp() {
            applyKeyguardLayout()
            if (halo && keyguardState.isShowing && ValueAnimator.areAnimatorsEnabled()) park()
        }
    }
    private val screenObserver = object : ScreenLifecycle.Observer {
        override fun onScreenTurnedOn() {
            if (parked) fallIntoPlace()
        }
    }
    // screen-on never showed? drop them anyway, never leave them hanging off to the side
    private val fallAnyway = Runnable { if (parked) fallIntoPlace() }
    private var wakeObserving = false

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            readSetting()
            applyLayout()
        }
    }

    private val moved = View.OnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
        onMoved(v, left, right, oldLeft, oldRight)
    }

    // let every held icon in, armed so the glide that follows bounces. safe to call any time
    private val release = Runnable { releaseHeld() }
    // 350ms in: no notif island turned up for it, so in it comes
    private val decide = Runnable {
        if (notifIslands.isEmpty()) releaseHeld()
    }
    // notif island's done: wait for the icons to clear, but never let a music pill block it
    private val afterIsland = Runnable { hider.runWhenUncovered(release) }

    override fun onStatusBarViewInitialized(component: HomeStatusBarComponent) {
        val bar = component.getPhoneStatusBarView()
        this.bar = bar
        bar.viewTreeObserver.addOnPreDrawListener(holeCheck)
        startContent = bar.findViewById(R.id.status_bar_start_side_content)
        endContent = bar.findViewById(R.id.status_bar_end_side_content)
        icons = bar.findViewById<NotificationIconContainer?>(R.id.notificationIcons)?.let { WeakReference(it) }
        startContent?.addOnLayoutChangeListener(moved)
        endContent?.addOnLayoutChangeListener(moved)
        bornAt = SystemClock.uptimeMillis()
        sInstance = this
        homeTaskVisible = ActivityManagerWrapper.getInstance().runningTask
            ?.configuration?.windowConfiguration?.activityType == WindowConfiguration.ACTIVITY_TYPE_HOME
        updateHomeDepthClockVisibility()
        context.registerReceiverAsUser(depthClockReceiver, UserHandle.ALL,
            IntentFilter(ACTION_DEPTH_CLOCK_VISIBLE), android.Manifest.permission.STATUS_BAR_SERVICE,
            handler, Context.RECEIVER_EXPORTED)
        TaskStackChangeListeners.getInstance().registerTaskStackListener(tasks)
        queryDepthClock()
        keyguardState.addCallback(keyguardCallback)
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor(KEY_LAYOUT), false, observer, UserHandle.USER_ALL)
        readSetting()
        applyLayout()
        if (!wakeObserving) {
            wakefulness.addObserver(wakeObserver)
            screenLifecycle.addObserver(screenObserver)
            wakeObserving = true
        }
    }

    override fun onStatusBarViewDestroyed(component: HomeStatusBarComponent) {
        context.unregisterReceiver(depthClockReceiver)
        TaskStackChangeListeners.getInstance().unregisterTaskStackListener(tasks)
        bar?.findViewById<Clock?>(R.id.clock)?.setHomeDepthClockHidden(false)
        context.contentResolver.unregisterContentObserver(observer)
        keyguardState.removeCallback(keyguardCallback)
        if (wakeObserving) {
            wakefulness.removeObserver(wakeObserver)
            screenLifecycle.removeObserver(screenObserver)
            wakeObserving = false
        }
        bar?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnPreDrawListener(holeCheck)
        faded.keys.toList().forEach { it.transitionAlpha = 1f }
        faded.clear()
        bar = null
        startContent?.removeOnLayoutChangeListener(moved)
        endContent?.removeOnLayoutChangeListener(moved)
        cancelAll()
        if (sInstance === this) sInstance = null
        startContent = null
        endContent = null
        icons = null
    }

    private fun readSetting() {
        halo = Settings.System.getIntForUser(context.contentResolver, KEY_LAYOUT, 1,
            UserHandle.USER_CURRENT) == 1
    }

    // pure gravity swap. the move listener turns the swap itself into a glide
    private fun applyLayout() {
        val gap = dp(4f)
        (startContent?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = Gravity.CENTER_VERTICAL or (if (halo) Gravity.END else Gravity.START)
            lp.marginEnd = if (halo) gap else 0
            startContent?.layoutParams = lp
        }
        (endContent?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = if (halo) Gravity.START else Gravity.END
            lp.marginStart = if (halo) gap else 0
            endContent?.layoutParams = lp
        }
        // classic never holds anything, hand back whatever's waiting
        if (!halo) {
            unlockPendingAt = 0L
            stopUnlockEmergence()
            islandCoverage.keys.toList().forEach { v ->
                islandCoverage.remove(v)
                applyMotion(v)
            }
            releaseHeld(bounce = false)
        }
        applyKeyguardLayout()
    }

    private fun onMoved(v: View, left: Int, right: Int, oldLeft: Int, oldRight: Int) {
        if (v in unlockViews || (islandCoverage[v] ?: 0f) > 0f) return
        // first layout, or it was hidden/zero width: nothing to glide from
        if (oldLeft == 0 && oldRight == 0 || oldRight - oldLeft <= 0 || right - left <= 0) return
        if (v.visibility != View.VISIBLE || !v.isAttachedToWindow) return
        val dx = (oldLeft - left).toFloat()
        if (dx == 0f) return
        // rotation or a whole new bar width, let it snap
        if (Math.abs(dx) > v.rootView.width * 0.6f) return

        val now = SystemClock.uptimeMillis()
        val bounce = v === startContent && halo && now - bounceArmedAt < 600
        if (bounce) bounceArmedAt = 0L
        // carry on from wherever the last glide had it, never jump
        val from = offsetX.get(v) + dx
        running.remove(v)?.cancel()
        offsetX.setValue(v, from)
        val glide = ObjectAnimator.ofFloat(v, offsetX, from, 0f).apply {
            duration = if (bounce) 520 else 280
            interpolator = if (bounce) OvershootInterpolator(2.2f) else DecelerateInterpolator(1.5f)
        }
        running[v] = glide
        glide.start()
        // right side mirrors it: tucked toward the camera by the same amount, springs out with it
        if (bounce) mirror(endContent, dx)
    }

    private fun holdNewIcon(container: ViewGroup): Boolean {
        if (!halo || container !== icons?.get()) return false
        // status bar just got built and is dumping every icon at once, no holding
        if (SystemClock.uptimeMillis() - bornAt < 3000) return false
        if (!ValueAnimator.areAnimatorsEnabled()) return false
        // the island tends to turn up a beat after the icon, give it that beat
        handler.removeCallbacks(decide)
        handler.postDelayed(decide, 350)
        // whatever happens, nothing stays hidden past this
        handler.removeCallbacks(release)
        handler.postDelayed(release, 15000)
        return true
    }

    private fun notifIsland(cluster: Cluster, out: Boolean) {
        val was = notifIslands.isNotEmpty()
        if (out) notifIslands += cluster else notifIslands -= cluster
        if (was && notifIslands.isEmpty() && icons?.get()?.petalHasHeld() == true) {
            // let the collapse/dissolve get going first
            handler.removeCallbacks(afterIsland)
            handler.postDelayed(afterIsland, 150)
            handler.removeCallbacks(release)
            handler.postDelayed(release, 900)
        }
    }

    private fun releaseHeld(bounce: Boolean = true) {
        handler.removeCallbacks(decide)
        handler.removeCallbacks(afterIsland)
        handler.removeCallbacks(release)
        hider.cancelUncovered(release)
        val c = icons?.get() ?: return
        if (!c.petalHasHeld()) return
        if (bounce && halo) bounceArmedAt = SystemClock.uptimeMillis()
        c.petalReleaseHeld()
    }

    // keyguard bar already splits around the cutout, halo just flips which way each side leans
    private fun applyKeyguardLayout(root: View = shadeWindow) {
        // give the camera some breathing room
        val air = dp(16f)
        root.findViewById<TextView?>(R.id.keyguard_carrier_text)?.let {
            val g = Gravity.CENTER_VERTICAL or (if (halo) Gravity.END else Gravity.START)
            if (it.gravity != g) it.gravity = g
            val base = it.getTag(R.id.petal_halo_pad) as? Int ?: it.paddingEnd.also { p -> it.setTag(R.id.petal_halo_pad, p) }
            val want = if (halo) base + air else base
            if (it.paddingEnd != want) it.setPaddingRelative(it.paddingStart, it.paddingTop, want, it.paddingBottom)
        }
        root.findViewById<LinearLayout?>(R.id.status_icon_area)?.let {
            val g = Gravity.CENTER_VERTICAL or (if (halo) Gravity.START else Gravity.END)
            if (it.gravity != g) it.gravity = g
            val base = it.getTag(R.id.petal_halo_pad) as? Int ?: it.paddingStart.also { p -> it.setTag(R.id.petal_halo_pad, p) }
            val want = if (halo) base + air else base
            if (it.paddingStart != want) it.setPaddingRelative(want, it.paddingTop, it.paddingEnd, it.paddingBottom)
        }
    }

    private fun keyguardSides(): List<Pair<View, Float>> = listOfNotNull(
        shadeWindow.findViewById<View?>(R.id.keyguard_carrier_text)?.let { it to -1f },
        shadeWindow.findViewById<View?>(R.id.status_icon_area)?.let { it to 1f },
    )

    private fun emergeAfterUnlock() {
        if (unlockPendingAt == 0L) return
        if (keyguardState.isShowing) return
        val start = startContent ?: return
        val end = endContent ?: return
        val inner = start.findViewById<View?>(R.id.status_bar_start_side_except_heads_up)
        // move with Android's reveal, not after it has already finished
        if (!start.isShown || !end.isShown || start.alpha <= 0f || end.alpha <= 0f ||
            (inner != null && inner.alpha <= 0f)) return
        unlockPendingAt = 0L
        handler.removeCallbacks(unlockTimeout)
        for (v in listOf(start, end)) {
            val from = offsetX.get(v)
            val spring = ObjectAnimator.ofFloat(v, offsetX, from, 0f).apply {
                duration = 380
                interpolator = DecelerateInterpolator(1.5f)
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        unlockViews.remove(v)
                        restoreMotionClip(v)
                    }
                })
            }
            running[v] = spring
            spring.start()
        }
        clipCameraMotion()
    }

    private fun prepareUnlock() {
        if (!halo || !ValueAnimator.areAnimatorsEnabled() || !holeOnScreen() || hider.iconsCovered()) return
        val start = startContent ?: return
        val end = endContent ?: return
        if (start.width == 0 || end.width == 0) return
        stopUnlockEmergence()
        val centre = hole.exactCenterX()
        for (v in listOf(start, end)) {
            running.remove(v)?.cancel()
            offsetX.setValue(v, 0f)
            v.getLocationOnScreen(loc)
            val from = centre - (loc[0] + if (isPhysicalLeft(v)) 0 else v.width)
            rememberClip(v)
            unlockViews.add(v)
            offsetX.setValue(v, from)
        }
        unlockPendingAt = SystemClock.uptimeMillis()
        handler.removeCallbacks(unlockTimeout)
        handler.postDelayed(unlockTimeout, 1500)
        clipCameraMotion()
    }

    private fun isPhysicalLeft(v: View): Boolean =
        (v === startContent || v.id == R.id.keyguard_carrier_text) !=
            (v.layoutDirection == View.LAYOUT_DIRECTION_RTL)

    // each side only reveals through its own edge of the camera
    private fun clipCameraMotion() {
        if (motionClips.isEmpty() || !holeOnScreen()) return
        for ((v, original) in motionClips) {
            v.getLocationOnScreen(loc)
            val clip = if (isPhysicalLeft(v)) {
                Rect(0, 0, (hole.left - loc[0]).coerceIn(0, v.width), v.height)
            } else {
                Rect((hole.right - loc[0]).coerceIn(0, v.width), 0, v.width, v.height)
            }
            if (original != null && !clip.intersect(original)) clip.setEmpty()
            v.clipBounds = clip
        }
    }

    private fun rememberClip(v: View) {
        if (!motionClips.containsKey(v)) motionClips[v] = v.clipBounds?.let { Rect(it) }
    }

    private fun restoreMotionClip(v: View) {
        if (v !in unlockViews && (islandCoverage[v] ?: 0f) == 0f && motionClips.containsKey(v)) {
            v.clipBounds = motionClips.remove(v)
        }
    }

    private fun stopUnlockEmergence() {
        handler.removeCallbacks(unlockTimeout)
        unlockViews.toList().forEach { v ->
            running.remove(v)?.cancel()
            unlockViews.remove(v)
            restoreMotionClip(v)
            offsetX.setValue(v, 0f)
        }
    }

    private fun handlesCameraMotion(v: View): Boolean = halo &&
        (v === startContent || v === endContent ||
            v === shadeWindow.findViewById<View?>(R.id.keyguard_carrier_text) ||
            v === shadeWindow.findViewById<View?>(R.id.status_icon_area))

    private fun setIslandCoverage(v: View, progress: Float): Boolean {
        if (!handlesCameraMotion(v) || !holeOnScreen()) return false
        val p = progress.coerceIn(0f, 1f)
        if (p > 0f) {
            islandCoverage[v] = p
            rememberClip(v)
        } else {
            islandCoverage.remove(v)
        }
        applyMotion(v)
        clipCameraMotion()
        return true
    }

    private fun applyMotion(v: View) {
        val p = islandCoverage[v] ?: 0f
        val offset = offsets[v] ?: 0f
        if (p > 0f && holeOnScreen()) {
            v.getLocationOnScreen(loc)
            val restingLeft = loc[0] - v.translationX
            val edge = restingLeft + if (isPhysicalLeft(v)) 0f else v.width.toFloat()
            v.translationX = offset * (1f - p) + (hole.exactCenterX() - edge) * p
        } else {
            v.translationX = offset
            restoreMotionClip(v)
        }
    }

    // hold both sides a bit outward + up while the panel's still dark
    private fun park() {
        for ((v, side) in keyguardSides()) {
            val dir = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) -side else side
            running.remove(v)?.cancel()
            offsetX.setValue(v, dp(32f) * dir)
            v.translationY = -dp(6f).toFloat()
        }
        parked = true
        handler.removeCallbacks(fallAnyway)
        handler.postDelayed(fallAnyway, 1200)
    }

    // panel's on: both sides drop from wherever they're parked and settle at the camera
    private fun fallIntoPlace() {
        parked = false
        handler.removeCallbacks(fallAnyway)
        for ((v, _) in keyguardSides()) {
            running.remove(v)?.cancel()
            val x = ObjectAnimator.ofFloat(v, offsetX, offsetX.get(v), 0f).apply {
                duration = 600
                interpolator = OvershootInterpolator(1.6f)
            }
            val y = ObjectAnimator.ofFloat(v, View.TRANSLATION_Y, v.translationY, 0f).apply {
                duration = 420
                interpolator = DecelerateInterpolator(1.5f)
            }
            val set = AnimatorSet().apply { playTogether(x, y) }
            running[v] = set
            set.start()
        }
    }

    // camera hole in screen coords, a hair wider so nothing kisses the ring
    private fun holeOnScreen(): Boolean {
        val root = bar ?: return false
        val cutout = root.rootWindowInsets?.displayCutout ?: return false
        val top = cutout.boundingRectTop
        if (top.isEmpty) return false
        root.rootView.getLocationOnScreen(loc)
        hole.set(top)
        hole.offset(loc[0], loc[1])
        hole.inset(-dp(3f), 0)
        return true
    }

    private fun fadeForHole() {
        if (!holeOnScreen()) {
            if (faded.isNotEmpty()) {
                faded.keys.toList().forEach { it.transitionAlpha = 1f }
                faded.clear()
            }
            return
        }
        checked.clear()
        startContent?.let { walk(it) }
        endContent?.let { walk(it) }
        val stale = faded.keys.filter { it !in checked }
        stale.forEach {
            it.transitionAlpha = 1f
            faded.remove(it)
        }
    }

    // fade leaves, not wrappers whose width changes as icons come and go
    private fun walk(v: View) {
        if (v.visibility != View.VISIBLE) return
        if (v is ViewGroup && v.childCount > 0 && v.id != R.id.battery) {
            for (i in 0 until v.childCount) walk(v.getChildAt(i))
            return
        }
        if (v.width <= 0) return
        checked.add(v)
        v.getBoundsOnScreen(box)
        val overlap = if (Rect.intersects(box, hole)) {
            (minOf(box.right, hole.right) - maxOf(box.left, hole.left)).toFloat() / box.width()
        } else 0f
        val a = (1f - overlap * 1.6f).coerceIn(0f, 1f)
        if (a < 1f) {
            if (v.transitionAlpha != a) v.transitionAlpha = a
            faded[v] = true
        } else if (faded.remove(v) != null) {
            v.transitionAlpha = 1f
        }
    }

    // same overshoot as the left, opposite way. starts tucked into the hole (fade hides it)
    private fun mirror(v: View?, dx: Float) {
        v ?: return
        running.remove(v)?.cancel()
        val from = offsetX.get(v) - dx
        offsetX.setValue(v, from)
        val spring = ObjectAnimator.ofFloat(v, offsetX, from, 0f).apply {
            duration = 520
            interpolator = OvershootInterpolator(2.2f)
        }
        running[v] = spring
        spring.start()
    }

    // right side leans out a touch and springs back, sympathy for the left
    private fun nudge(v: View?) {
        v ?: return
        val dir = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1f else 1f
        val n = dp(5f).toFloat() * dir
        running.remove(v)?.cancel()
        val base = offsetX.get(v)
        val out = ObjectAnimator.ofFloat(v, offsetX, base, base + n).apply {
            duration = 150
            interpolator = DecelerateInterpolator()
        }
        val back = ObjectAnimator.ofFloat(v, offsetX, base + n, 0f).apply {
            duration = 380
            interpolator = OvershootInterpolator(2f)
        }
        val set = AnimatorSet().apply { playSequentially(out, back) }
        running[v] = set
        set.start()
    }

    private fun cancelAll() {
        unlockPendingAt = 0L
        handler.removeCallbacks(unlockTimeout)
        parked = false
        handler.removeCallbacks(fallAnyway)
        releaseHeld(bounce = false)
        notifIslands.clear()
        bounceArmedAt = 0L
        running.values.forEach { it.cancel() }
        unlockViews.clear()
        islandCoverage.clear()
        motionClips.keys.toList().forEach { restoreMotionClip(it) }
        offsets.clear()
        // anything we were sliding goes home, keyguard bar included
        running.keys.forEach {
            it.translationX = 0f
            it.translationY = 0f
        }
        running.clear()
        startContent?.translationX = 0f
        endContent?.translationX = 0f
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)
            .toInt()

    companion object {
        const val KEY_LAYOUT = "petal_statusbar_layout"
        private const val ACTION_DEPTH_CLOCK_VISIBLE = "org.petalos.action.DEPTH_HOME_CLOCK_VISIBLE"
        private const val ACTION_QUERY_DEPTH_CLOCK = "org.petalos.action.QUERY_DEPTH_HOME_CLOCK"

        @JvmStatic
        fun onKeyguardLayoutReady(root: View) {
            try {
                sInstance?.applyKeyguardLayout(root)
            } catch (t: Throwable) {
                // keep the lock screen alive if this goes sideways
            }
        }

        @JvmStatic
        fun applyIslandCoverage(view: View, progress: Float): Boolean =
            sInstance?.setIslandCoverage(view, progress) ?: false

        @JvmStatic
        fun usesCameraMotion(view: View): Boolean =
            sInstance?.handlesCameraMotion(view) == true

        @JvmStatic
        fun clockBounds(): Rect? {
            val clock = sInstance?.bar?.findViewById<View?>(R.id.clock) ?: return null
            if (clock.visibility == View.GONE || clock.width == 0) return null
            return Rect().also { clock.getBoundsOnScreen(it) }
        }

        @Volatile private var sInstance: PetalHaloStatusBar? = null

        // false means the notification island actually finished
        @JvmStatic
        fun onNotifIsland(cluster: Cluster, out: Boolean) {
            try {
                sInstance?.notifIsland(cluster, out)
            } catch (t: Throwable) {
                // never worth a crash
            }
        }

        // hold genuinely new icons till their island's done
        @JvmStatic
        fun holdIcon(container: ViewGroup): Boolean {
            return try {
                sInstance?.holdNewIcon(container) ?: false
            } catch (t: Throwable) {
                // if in doubt, show the icon
                false
            }
        }
    }
}

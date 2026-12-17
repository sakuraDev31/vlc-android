package org.videolan.vlc.gui.helpers

import android.annotation.SuppressLint
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import kotlin.math.abs

/**
 * Material 3 Expressive-inspired damped harmonic spring physics for touch
 * press-and-hold squish and bouncy release across nav bars, player HUD,
 * home cards, and settings rows.
 */
object SpringTouchHelper {

    private const val STIFFNESS = 420f
    private const val DAMPING_RATIO = 0.52f // bouncy overshoot on release

    private class SpringState(
        private val view: View,
        private val pressedScale: Float,
        private val pressedOffsetPx: Float
    ) : Choreographer.FrameCallback {

        private var scale = 1f
        private var targetScale = 1f
        private var velocity = 0f
        private var lastFrameNanos = 0L
        private var running = false

        fun press() {
            targetScale = pressedScale
            start()
        }

        fun release() {
            targetScale = 1f
            start()
        }

        private fun start() {
            if (!running) {
                running = true
                lastFrameNanos = 0L
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!view.isAttachedToWindow) {
                running = false
                return
            }
            val dt = if (lastFrameNanos == 0L) 1f / 60f
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
            lastFrameNanos = frameTimeNanos

            val omega = kotlin.math.sqrt(STIFFNESS)
            val damping = 2f * DAMPING_RATIO * omega
            val accel = -STIFFNESS * (scale - targetScale) - damping * velocity
            velocity += accel * dt
            scale += velocity * dt

            view.scaleX = scale
            view.scaleY = scale
            val progress = ((1f - scale) / (1f - pressedScale).coerceAtLeast(0.01f)).coerceIn(0f, 1.4f)
            view.translationY = progress * pressedOffsetPx

            if (abs(scale - targetScale) < 0.0015f && abs(velocity) < 0.004f) {
                scale = targetScale
                velocity = 0f
                view.scaleX = scale
                view.scaleY = scale
                view.translationY = if (targetScale < 1f) pressedOffsetPx else 0f
                running = false
            } else {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attach(view: View?, pressedScale: Float = 0.92f, pressedOffsetDp: Float = 1.5f) {
        if (view == null) return
        val key = view.id.takeIf { it != View.NO_ID } ?: view.hashCode()
        if (view.getTag(0x53505249) == key) return
        view.setTag(0x53505249, key)

        val offsetPx = pressedOffsetDp * view.resources.displayMetrics.density
        val state = SpringState(view, pressedScale, offsetPx)
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> state.press()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> state.release()
            }
            false
        }
    }

    /**
     * Attaches press-and-hold squish + bouncy release to both the floating
     * BottomNavigationView container and each individual navigation item.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachNavBar(navView: BottomNavigationView?) {
        if (navView == null) return
        val density = navView.resources.displayMetrics.density
        val barState = SpringState(navView, 0.97f, 2.5f * density)

        val attachItems: () -> Unit = {
            val menuView = navView.getChildAt(0) as? ViewGroup
            if (menuView != null) {
                for (i in 0 until menuView.childCount) {
                    val item = menuView.getChildAt(i)
                    val itemState = SpringState(item, 0.89f, 1.5f * density)
                    item.setOnTouchListener { _, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                itemState.press()
                                barState.press()
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                itemState.release()
                                barState.release()
                            }
                        }
                        false
                    }
                }
            }
        }
        navView.post { attachItems() }
    }

    fun attachRecyclerView(rv: RecyclerView?, pressedScale: Float = 0.96f, pressedOffsetDp: Float = 1.5f) {
        if (rv == null) return
        if (rv.getTag(0x53505252) == true) return
        rv.setTag(0x53505252, true)
        rv.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(child: View) {
                if (child.isClickable || child.hasOnClickListeners()) {
                    attach(child, pressedScale, pressedOffsetDp)
                }
            }
            override fun onChildViewDetachedFromWindow(child: View) {}
        })
    }
}

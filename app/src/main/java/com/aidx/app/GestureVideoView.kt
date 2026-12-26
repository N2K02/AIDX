@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.media3.ui.PlayerView

internal interface VideoGestures {
    val enabled: Boolean
    fun tap()
    fun doubleTap(side: Int)
    fun hold(on: Boolean)
    fun dragStart(kind: DragKind)
    fun drag(kind: DragKind, dx: Float, dy: Float)
    fun dragEnd(kind: DragKind, cancelled: Boolean)
}

/** Player view whose empty area answers swipes, double taps and long presses. Buttons keep working as usual. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class GestureVideoView(context: Context, private val gestures: VideoGestures) : PlayerView(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop * 2f
    private var kind: DragKind? = null
    private var holding = false
    private var startX = 0f
    private var startY = 0f

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { gestures.tap(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (gestures.enabled) gestures.doubleTap(GestureRules.doubleTap(e.x, width)) else gestures.tap()
            return true
        }
        override fun onLongPress(e: MotionEvent) { if (gestures.enabled && kind == null) { holding = true; gestures.hold(true) } }
    })

    override fun performClick(): Boolean = true // taps are handled by the detector

    override fun onTouchEvent(event: MotionEvent): Boolean {
        detector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startX = event.x; startY = event.y; kind = null }
            MotionEvent.ACTION_MOVE -> if (gestures.enabled && !holding) {
                val dx = event.x - startX
                val dy = event.y - startY
                if (kind == null) kind = GestureRules.classify(startX, startY, dx, dy, width, height, slop)?.also(gestures::dragStart)
                kind?.let { gestures.drag(it, dx, dy) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (holding) { holding = false; gestures.hold(false) }
                kind?.let { gestures.dragEnd(it, event.actionMasked == MotionEvent.ACTION_CANCEL) }
                kind = null
            }
        }
        return true
    }
}

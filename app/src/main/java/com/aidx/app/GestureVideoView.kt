@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import androidx.media3.ui.PlayerView

internal interface VideoGestures {
    val enabled: Boolean
    fun tap()
    /** The user left this swipe switched on. */
    fun wants(kind: DragKind): Boolean
    fun doubleTap(side: Int)
    fun hold(on: Boolean)
    fun dragStart(kind: DragKind)
    fun drag(kind: DragKind, dx: Float, dy: Float)
    fun dragEnd(kind: DragKind, cancelled: Boolean)
    /** The picture is enlarged, so one finger moves it. */
    val zoomed: Boolean
    /** Two fingers around [x], [y], measured from the middle of the view. */
    fun pinch(factor: Float, x: Float, y: Float, dx: Float, dy: Float)
    fun pinchEnd()
}

/** Player view whose empty area answers swipes, double taps, long presses and two fingers. Buttons keep working as usual. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class GestureVideoView(context: Context, private val gestures: VideoGestures) : PlayerView(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop * 2f
    private var kind: DragKind? = null
    private var holding = false
    private var startX = 0f
    private var startY = 0f
    private var pinching = false
    private var lastX = 0f
    private var lastY = 0f
    private val fingers = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            gestures.pinch(d.scaleFactor, d.focusX - width / 2f, d.focusY - height / 2f, d.focusX - lastX, d.focusY - lastY)
            lastX = d.focusX; lastY = d.focusY
            return true
        }
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { lastX = d.focusX; lastY = d.focusY; return gestures.enabled }
    }).apply { isQuickScaleEnabled = false }

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { gestures.tap(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (gestures.enabled) gestures.doubleTap(GestureRules.doubleTap(e.x, width)) else gestures.tap()
            return true
        }
        override fun onLongPress(e: MotionEvent) { if (gestures.enabled && kind == null && !pinching) { holding = true; gestures.hold(true) } }
    })

    override fun performClick(): Boolean = true // taps are handled by the detector

    override fun onTouchEvent(event: MotionEvent): Boolean {
        fingers.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && gestures.enabled) {
            // The second finger turns a swipe or a long press into zooming.
            pinching = true
            if (holding) { holding = false; gestures.hold(false) }
            kind?.let { gestures.dragEnd(it, true) }; kind = null
            val off = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }; detector.onTouchEvent(off); off.recycle()
        }
        if (pinching) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) { pinching = false; gestures.pinchEnd() }
            return true
        }
        detector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startX = event.x; startY = event.y; lastX = event.x; lastY = event.y; kind = null }
            MotionEvent.ACTION_MOVE -> if (gestures.enabled && gestures.zoomed && !holding) {
                gestures.pinch(1f, 0f, 0f, event.x - lastX, event.y - lastY); lastX = event.x; lastY = event.y
            } else if (gestures.enabled && !holding) {
                val dx = event.x - startX
                val dy = event.y - startY
                if (kind == null) kind = GestureRules.classify(startX, startY, dx, dy, width, height, slop)?.takeIf(gestures::wants)?.also(gestures::dragStart)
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

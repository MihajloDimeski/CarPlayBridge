package com.example.carplaybridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.hypot

enum class TouchAction {
    DOWN,
    MOVE,
    UP
}

data class CarPlayTouchEvent(
    val action: TouchAction,
    val x: Float,
    val y: Float,
    val sourceWidth: Int = VideoStreamEncoder.VIDEO_WIDTH,
    val sourceHeight: Int = VideoStreamEncoder.VIDEO_HEIGHT
)

object TouchEventBridge {
    private val _serviceActive = MutableStateFlow(false)
    val serviceActive: StateFlow<Boolean> = _serviceActive.asStateFlow()

    @Volatile
    private var activeService: TouchAccessibilityService? = null

    @Volatile
    private var dashboardTouchHandler: ((CarPlayTouchEvent) -> Boolean)? = null

    fun setDashboardTouchHandler(handler: ((CarPlayTouchEvent) -> Boolean)?) {
        dashboardTouchHandler = handler
        BridgeLog.i("Touch", "Dashboard direct touch handler ${if (handler != null) "ATTACHED" else "DETACHED"}")
    }

    fun attach(service: TouchAccessibilityService) {
        activeService = service
        _serviceActive.value = true
        BridgeLog.i("Touch", "TouchAccessibilityService connected and ready for gesture injection")
    }

    fun detach(service: TouchAccessibilityService) {
        if (activeService === service) {
            activeService = null
            _serviceActive.value = false
            BridgeLog.i("Touch", "TouchAccessibilityService disconnected")
        }
    }

    fun dispatchCarPlayTouch(event: CarPlayTouchEvent): Boolean {
        // Prefer direct native MotionEvent dispatch when the 1152x432 CarDashboardPresentation is active
        dashboardTouchHandler?.let { handler ->
            if (handler.invoke(event)) return true
        }
        val svc = activeService
        if (svc == null) {
            BridgeLog.d("Touch", "Ignoring touch ${event.action}(${event.x}, ${event.y}): AccessibilityService inactive")
            return false
        }
        return svc.injectTouchEvent(event)
    }
}

class TouchAccessibilityService : AccessibilityService() {

    companion object {
        private const val LOG_TAG = "Touch"
        private const val MOVE_STEP_DURATION_MS = 18L
        private const val TAP_DURATION_MS = 40L
    }

    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var hasMoved: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        TouchEventBridge.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive listener; gestures are injected reactively from CarPlay HID events.
    }

    override fun onInterrupt() {
        activeStroke = null
        BridgeLog.w(LOG_TAG, "TouchAccessibilityService interrupted")
    }

    override fun onDestroy() {
        activeStroke = null
        TouchEventBridge.detach(this)
        super.onDestroy()
    }

    /**
     * Scales incoming CarPlay touch coordinates (from 1152x432 head unit space) to the active
     * Android display bounds and injects DOWN / MOVE / UP gestures via dispatchGesture().
     */
    fun injectTouchEvent(event: CarPlayTouchEvent): Boolean {
        val (displayW, displayH) = resolveActiveDisplayBounds()
        val normX = (event.x / event.sourceWidth.coerceAtLeast(1)).coerceIn(0f, 1f)
        val normY = (event.y / event.sourceHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
        val targetX = (normX * (displayW - 1)).coerceIn(0f, (displayW - 1).toFloat())
        val targetY = (normY * (displayH - 1)).coerceIn(0f, (displayH - 1).toFloat())

        return when (event.action) {
            TouchAction.DOWN -> {
                downX = targetX
                downY = targetY
                lastX = targetX
                lastY = targetY
                hasMoved = false

                val path = Path().apply { moveTo(targetX, targetY) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, MOVE_STEP_DURATION_MS, true)
                activeStroke = stroke
                dispatchStroke(stroke, "DOWN ($targetX, $targetY)")
            }

            TouchAction.MOVE -> {
                val prev = activeStroke
                if (prev == null) {
                    injectTouchEvent(event.copy(action = TouchAction.DOWN))
                } else {
                    if (hypot((targetX - lastX).toDouble(), (targetY - lastY).toDouble()) < 1.5) {
                        return true
                    }
                    hasMoved = true
                    val path = Path().apply {
                        moveTo(lastX, lastY)
                        lineTo(targetX, targetY)
                    }
                    lastX = targetX
                    lastY = targetY
                    val nextStroke = prev.continueStroke(path, 0L, MOVE_STEP_DURATION_MS, true)
                    activeStroke = nextStroke
                    dispatchStroke(nextStroke, "MOVE ($targetX, $targetY)")
                }
            }

            TouchAction.UP -> {
                val prev = activeStroke
                activeStroke = null
                if (prev != null) {
                    val path = Path().apply {
                        moveTo(lastX, lastY)
                        lineTo(targetX, targetY)
                    }
                    val endDuration = if (hasMoved) MOVE_STEP_DURATION_MS else TAP_DURATION_MS
                    val finalStroke = prev.continueStroke(path, 0L, endDuration, false)
                    dispatchStroke(finalStroke, "UP ($targetX, $targetY)")
                } else {
                    val tapPath = Path().apply { moveTo(targetX, targetY) }
                    val tapStroke = GestureDescription.StrokeDescription(tapPath, 0L, TAP_DURATION_MS)
                    dispatchStroke(tapStroke, "TAP ($targetX, $targetY)")
                }
            }
        }
    }

    private fun dispatchStroke(stroke: GestureDescription.StrokeDescription, label: String): Boolean {
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    BridgeLog.d(LOG_TAG, "Gesture completed: $label")
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    BridgeLog.w(LOG_TAG, "Gesture cancelled: $label")
                }
            },
            null
        )
        if (!dispatched) {
            BridgeLog.w(LOG_TAG, "dispatchGesture returned false for $label")
        }
        return dispatched
    }

    private fun resolveActiveDisplayBounds(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        }
    }
}

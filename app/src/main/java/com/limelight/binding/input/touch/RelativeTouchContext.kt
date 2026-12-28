package com.limelight.binding.input.touch

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View

import com.limelight.Game
import com.limelight.nvstream.NvConnection
import com.limelight.nvstream.input.MouseButtonPacket
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.ui.CursorView

class RelativeTouchContext(
    private val conn: NvConnection,
    private val actionIndex: Int,
    private var targetView: View,
    private val prefConfig: PreferenceConfiguration,
    private val onCursorAbsoluteY: ((Float, Int) -> Unit)? = null,
    private val onCursorDeltaY: ((Float, Int) -> Unit)? = null
) : TouchContext {
    private var lastTouchX = 0
    private var lastTouchY = 0
    private var originalTouchX = 0
    private var originalTouchY = 0
    private var originalTouchTime: Long = 0
    private var cancelled = false
    private var confirmedMove = false
    private var confirmedDrag = false
    private var confirmedScroll = false
    private var distanceMoved = 0.0
    private var remainderX = 0.0
    private var remainderY = 0.0
    private var lastMoveTime: Long = 0
    private var xFactor = 0.6
    private var yFactor = 0.6
    private var sense = 1.0
    private var scrollSpeedPercent = 100
    private var gestureScrollSpeedPercent = 100
    private val scrollScaler = TouchpadScrollScaler()
    private val scrollScalerX = TouchpadScrollScaler()
    private enum class ScrollAxis { NONE, VERTICAL, HORIZONTAL }
    private var scrollAxis = ScrollAxis.NONE
    private var scrollAxisAccumX = 0.0
    private var scrollAxisAccumY = 0.0
    private var scrollVelX = 0.0
    private var scrollVelY = 0.0
    private var lastScrollEventTime = 0L
    private var inertialActive = false
    private var inertialLastFrameTime = 0L
    private var inertialVelX = 0.0
    private var inertialVelY = 0.0
    private val pressClickDetector = MacPressClickDetector()
    private var firmPressActive = false
    private var lastSignificantMoveTime: Long = 0
    private var pointerCount = 0
    private var maxPointerCountInGesture = 0

    private var lastTapUpTime: Long = 0
    /** 记录上一次成功单击的结束位置X */
    private var lastTapUpX = 0
    /** 记录上一次成功单击的结束位置Y */
    private var lastTapUpY = 0
    /** 标志位，表示当前是否处于"双击并按住"触发的拖拽模式 */
    private var isDoubleClickDrag = false
    /** 标志位，表示当前手势可能是双击的第二次点击，处于"待定"状态 */
    private var isPotentialDoubleClick = false
    /** 记录双击第二次点击的按下时间，用于按真实间隔回放第二击 */
    private var potentialSecondTapDownTime: Long = 0

    private val handler: Handler = Handler(Looper.getMainLooper())

    // 仅鼠标移动
    // 动态读取 Game 中的“仅鼠标移动”状态
    private val isMouseMoveOnlyEnabled: Boolean
        get() {
            var context = targetView.context
            while (context is android.content.ContextWrapper) {
                if (context is Game) {
                    return context.isMouseMoveOnlyEnabled
                }
                context = context.baseContext
            }
            return (context as? Game)?.isMouseMoveOnlyEnabled == true
        }

    // 网络发送代理方法
    private val forwardedButtonsDown = HashSet<Byte>()

    private fun sendMouseButtonDownProxy(button: Byte) {
        if (isMouseMoveOnlyEnabled) return
        forwardedButtonsDown += button
        conn.sendMouseButtonDown(button)
    }

    private fun sendMouseButtonUpProxy(button: Byte) {
        if (!forwardedButtonsDown.remove(button)) return
        conn.sendMouseButtonUp(button)
    }

    // 使用代理方法替换原有的 conn 发送
    private val buttonUpRunnables: Array<Runnable> = arrayOf(
        Runnable { sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_LEFT) },
        Runnable { sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_MIDDLE) },
        Runnable { sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_RIGHT) },
        Runnable { sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_X1) },
        Runnable { sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_X2) }
    )

    //  用于处理"双击并按住"的计时器
    private var doubleTapHoldRunnable: Runnable? = null

    /** 左键合成点击队列项：downAt为期望按下时刻(uptimeMillis)；未确认的延迟单击可被新手势取消 */
    private class QueuedLeftClick(val downAt: Long, val isPendingSingleTap: Boolean)

    /** 待交付的左键合成点击队列，逐个完整发送down/up，避免相互覆盖或截断 */
    private val leftClickQueue = java.util.ArrayDeque<QueuedLeftClick>()
    private var leftSyntheticActive = false
    private var leftSyntheticDownRunnable: Runnable? = null
    private var leftSyntheticDownClick: QueuedLeftClick? = null
    private var leftSyntheticUpRunnable: Runnable? = null
    /** 拖拽按下需等待合成点击队列清空后再发送 */
    private var dragButtonDownQueued = false
    /** 左键拖拽按下已经实际发送给主机 */
    private var dragButtonDownSent = false
    /** 左键拖拽按下排队期间缓存的移动事件 */
    private val queuedDragMoves = java.util.ArrayDeque<QueuedDragMove>()
    /** 已正常结束但仍等待点击队列清空的完整左键拖拽序列 */
    private val completedQueuedDrags = java.util.ArrayDeque<QueuedLeftDrag>()

    private data class QueuedDragMove(val deltaX: Int, val deltaY: Int)
    private data class QueuedLeftDrag(val moves: List<QueuedDragMove>)

    // 本地光标渲染器 - 用于显示虚拟鼠标光标
    private var localCursorRenderer: LocalCursorRenderer? = null
    // 是否启用本地光标渲染
    private var enableLocalCursorRendering = true

    private val inertialScrollRunnable = object : Runnable {
        override fun run() {
            if (!inertialActive) return
            val now = SystemClock.uptimeMillis()
            val dt = (now - inertialLastFrameTime).coerceIn(4L, 64L)
            inertialLastFrameTime = now

            val decay = Math.pow(INERTIAL_DECAY_PER_16MS, dt / 16.0)
            inertialVelX *= decay
            inertialVelY *= decay

            val speed = Math.hypot(inertialVelX, inertialVelY)
            if (speed < INERTIAL_STOP_VEL_UNITS_MS) {
                stopInertialScroll()
                return
            }

            if (Math.abs(inertialVelY) >= INERTIAL_AXIS_EPSILON) {
                scrollScaler.sendWheelUnits(inertialVelY * dt, conn::sendMouseHighResScroll)
            }
            if (Math.abs(inertialVelX) >= INERTIAL_AXIS_EPSILON) {
                scrollScalerX.sendWheelUnits(inertialVelX * dt, conn::sendMouseHighResHScroll)
            }
            handler.postDelayed(this, INERTIAL_FRAME_MS)
        }
    }

    private val dragTimerRunnable = Runnable {
        // Check if someone already set move
        if (confirmedMove) {
            return@Runnable
        }

        // The drag should only be processed for the primary finger
        if (actionIndex != maxPointerCountInGesture - 1) {
            return@Runnable
        }

        // We haven't been cancelled before the timer expired so begin dragging
        confirmedDrag = true
        if (prefConfig.isMacPressClickActive) {
            targetView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
        val button = getMouseButtonIndex()
        if (button == MouseButtonPacket.BUTTON_LEFT) {
            sendDragButtonDown()
        } else {
            sendMouseButtonDownProxy(button) 
        }
    }

    // 定义2次点击的间隔小于多久才为双击按住
    private val DOUBLE_TAP_TIME_THRESHOLD: Int = prefConfig.doubleTapTimeThreshold

    fun setTargetView(view: View) {
        this.targetView = view
    }

    /**
     * 初始化本地光标渲染器
     */
    fun initializeLocalCursorRenderer(cursorOverlay: CursorView, width: Int, height: Int) {
        val renderer = localCursorRenderer
        if (renderer == null) {
            localCursorRenderer = LocalCursorRenderer(cursorOverlay, width, height)
        } else {
            renderer.setViewDimensions(width, height)
        }
    }

    /**
     * 销毁本地光标渲染器
     */
    fun destroyLocalCursorRenderer() {
        localCursorRenderer?.let {
            it.hide()
            it.destroy()
        }
        localCursorRenderer = null
    }

    /**
     * 设置是否启用本地光标渲染
     */
    fun setEnableLocalCursorRendering(enable: Boolean) {
        this.enableLocalCursorRendering = enable
        localCursorRenderer?.let {
            if (enable) it.show() else it.hide()
        }
    }

    override fun getActionIndex(): Int = actionIndex

    private val isMacTrackpadMode: Boolean
        get() = prefConfig.isMacPressClickActive || prefConfig.isMacInertialScrollActive

    private val tapMovementThreshold: Int
        get() = if (isMacTrackpadMode) MAC_TAP_MOVEMENT_THRESHOLD else TAP_MOVEMENT_THRESHOLD

    private val tapDistanceThreshold: Double
        get() = if (isMacTrackpadMode) MAC_TAP_DISTANCE_THRESHOLD.toDouble() else TAP_DISTANCE_THRESHOLD.toDouble()

    private val tapTimeThreshold: Int
        get() = if (isMacTrackpadMode) MAC_TAP_TIME_THRESHOLD else TAP_TIME_THRESHOLD

    private fun isWithinTapBounds(touchX: Int, touchY: Int): Boolean {
        val xDelta = Math.abs(touchX - originalTouchX)
        val yDelta = Math.abs(touchY - originalTouchY)
        return xDelta <= tapMovementThreshold &&
            yDelta <= tapMovementThreshold &&
            distanceMoved <= tapDistanceThreshold
    }

    private fun isTap(eventTime: Long): Boolean {
        if (confirmedDrag || confirmedMove || confirmedScroll) {
            return false
        }

        // If this input wasn't the last finger down, do not report
        // a tap. This ensures we don't report duplicate taps for each
        // finger on a multi-finger tap gesture
        if (actionIndex + 1 != maxPointerCountInGesture) {
            return false
        }

        val timeDelta = eventTime - originalTouchTime
        return isWithinTapBounds(lastTouchX, lastTouchY) && timeDelta <= tapTimeThreshold
    }

    private fun getMouseButtonIndex(): Byte {
        return if (actionIndex == 1) MouseButtonPacket.BUTTON_RIGHT else MouseButtonPacket.BUTTON_LEFT
    }

    /** Processes a touch-down and arms tap, double-tap, or drag recognition. */
    override fun touchDownEvent(eventX: Int, eventY: Int, eventTime: Long, isNewFinger: Boolean): Boolean {
        // Get the view dimensions to scale inputs on this touch
        xFactor = Game.REFERENCE_HORIZ_RES / targetView.width.toDouble() * sense
        yFactor = Game.REFERENCE_VERT_RES / targetView.height.toDouble() * sense

        originalTouchX = eventX
        lastTouchX = eventX
        originalTouchY = eventY
        lastTouchY = eventY
        lastMoveTime = eventTime
        remainderX = 0.0
        remainderY = 0.0

        if (isNewFinger) {
            stopInertialScroll()
            resetScrollGestureState()
            gestureScrollSpeedPercent = scrollSpeedPercent
            if (actionIndex == 0) {
                if (enableLocalCursorRendering) {
                    localCursorRenderer?.show()
                }
                if (prefConfig.enableMacTouchMode || prefConfig.enableLocalCursorRendering) {
                    MacCursorWakeHelper.wakeIfNeeded(conn, force = eventTime - lastTapUpTime > IDLE_WAKE_THRESHOLD_MS)
                }
            }
            // 新手势开始时，取消可能存在的未确认延迟单击
            cancelPendingSingleTap()
            //  新手势开始，丢弃上一手势尚未发出的排队拖拽按下
            discardQueuedDrag()
            //  新手势开始，取消任何可能存在的按住计时器
            cancelDoubleTapHoldTimer()

            maxPointerCountInGesture = pointerCount
            originalTouchTime = eventTime
            cancelled = false
            confirmedDrag = false
            confirmedMove = false
            confirmedScroll = false
            isDoubleClickDrag = false
            firmPressActive = false
            lastSignificantMoveTime = 0L
            pressClickDetector.reset()
            distanceMoved = 0.0

            isPotentialDoubleClick = false // 重置双击待定状态

            if (isMouseMoveOnlyEnabled) {
                confirmedMove = true
                return true
            }

            if (prefConfig.enableDoubleClickDrag) {
                val timeSinceLastTap = eventTime - lastTapUpTime
                val xDelta = Math.abs(eventX - lastTapUpX)
                val yDelta = Math.abs(eventY - lastTapUpY)

                if (actionIndex == 0 && timeSinceLastTap <= DOUBLE_TAP_TIME_THRESHOLD &&
                    xDelta <= DOUBLE_TAP_MOVEMENT_THRESHOLD && yDelta <= DOUBLE_TAP_MOVEMENT_THRESHOLD
                ) {
                    //  符合双击条件，取消第一次单击的发送，进入"待定"状态。
                    //  若最终确认为"双击按住"，第一击将不会发给主机
                    cancelPendingSingleTap() // 关键：阻止第一次单击事件发送
                    isPotentialDoubleClick = true
                    potentialSecondTapDownTime = eventTime
                    cancelDragTimer()

                    //  启动"按住确认拖拽"计时器
                    startDoubleTapHoldTimer()
                    return true
                }
            }

            if (actionIndex == 0) {
                // Start the timer for engaging a drag
                startDragTimer()
            }
        }

        return true
    }

    /** Completes the current gesture and delivers any queued click or drag sequence. */
    override fun touchUpEvent(eventX: Int, eventY: Int, eventTime: Long) {
        pressClickDetector.reset()
        val wasFirmPress = firmPressActive
        firmPressActive = false
        if (confirmedScroll && prefConfig.isMacInertialScrollActive) {
            maybeStartInertialScroll(eventTime)
        }
        if (!inertialActive) {
            scrollScaler.reset()
            scrollScalerX.reset()
        }
        resetScrollGestureState()
        if (cancelled) {
            return
        }
        if (wasFirmPress) {
            cancelDragTimer()
            finishLeftDragGesture()
            confirmedDrag = false
            lastTapUpTime = 0
            return
        }

        // 决策点1：如果在"待定"状态下抬起，说明用户意图是"双击"
        if (isPotentialDoubleClick) {
            //  用户抬起了，说明是双击，取消"按住确认拖拽"计时器
            cancelDoubleTapHoldTimer()

            isPotentialDoubleClick = false

            //  第一、二击进入合成点击队列依次交付：第一击立即按下，
            //  第二击按"第一次抬起至第二次按下"的真实间隔按下，
            //  每击均保持100ms按下时长，且不会被后续双击覆盖或取消
            val now = SystemClock.uptimeMillis()
            val secondClickDelay = (potentialSecondTapDownTime - lastTapUpTime).coerceAtLeast(0L)
            scheduleLeftClick(now, false)
            // 第一击保持100ms按下，第二击的目标时刻从第一击抬起后开始计算，
            // 因而不会因点击保持时间把真实的抬起到按下间隔压缩成0ms。
            scheduleLeftClick(now + SYNTHETIC_CLICK_HOLD_MS + secondClickDelay, false)

            // Invalidate the tap time to prevent a triple-tap from becoming a double-tap drag
            lastTapUpTime = 0
            return
        }

        if (isDoubleClickDrag) {
            finishLeftDragGesture()
            isDoubleClickDrag = false
            lastTapUpTime = 0
            return
        }

        cancelDragTimer()

        val buttonIndex = getMouseButtonIndex()

        if (confirmedDrag) {
            if (buttonIndex == MouseButtonPacket.BUTTON_LEFT) {
                finishLeftDragGesture()
            } else {
                sendMouseButtonUpProxy(buttonIndex) 
            }
            // 拖动结束后重置点击时间，避免影响后续的双指右键
            lastTapUpTime = 0
        } else if (isTap(eventTime)) {
            // 只有在双击拖拽功能开启时，才需要延迟单击以判断是否为双击
            if (prefConfig.enableDoubleClickDrag && buttonIndex == MouseButtonPacket.BUTTON_LEFT) {
                // 记录时间和位置，用于下一次的touchDown判断
                lastTapUpTime = eventTime
                lastTapUpX = eventX
                lastTapUpY = eventY

                // 延迟单击入队；若后续确认为双击（仅双击或双击按住）则被取消或征用，不发给主机
                scheduleLeftClick(eventTime + DOUBLE_TAP_TIME_THRESHOLD, true)
            } else {
                // 如果功能关闭，或者不是左键单击（如右键），则立即发送，不延迟
                lastTapUpTime = 0 // 清除非左键单击的记录

                sendMouseButtonDownProxy(buttonIndex) 

                // Release the mouse button in 100ms to allow for apps that use polling
                // to detect mouse button presses.
                val buttonUpRunnable = buttonUpRunnables[buttonIndex - 1]
                handler.removeCallbacks(buttonUpRunnable)
                handler.postDelayed(buttonUpRunnable, SYNTHETIC_CLICK_HOLD_MS)
            }
        } else {
            // 无效点击，重置
            lastTapUpTime = 0
        }
    }

    /** Processes movement, buffering it when a left drag is waiting behind synthetic clicks. */
    override fun touchMoveEvent(eventX: Int, eventY: Int, eventTime: Long): Boolean {
        if (cancelled) {
            return true
        }

        // 决策点2：如果在"待定"状态下移动，说明用户意图是"双击拖拽"
        if (isPotentialDoubleClick) {
            val xDelta = Math.abs(eventX - originalTouchX)
            val yDelta = Math.abs(eventY - originalTouchY)
            if (xDelta > DRAG_START_THRESHOLD || yDelta > DRAG_START_THRESHOLD) {
                //  用户移动了，说明是拖拽，取消"按住确认拖拽"计时器
                cancelDoubleTapHoldTimer()
                //  确认是双击拖拽（不向主机发送双击），此时才请求鼠标按下
                isPotentialDoubleClick = false
                isDoubleClickDrag = true
                confirmedMove = true // 标记为已移动，避免后续逻辑冲突

                sendDragButtonDown()
            }
        }

        //  如果发生移动，说明不是单击，取消待处理的延迟单击
        if (!isWithinTapBounds(eventX, eventY)) {
            cancelPendingSingleTap()
        }

        if (eventX != lastTouchX || eventY != lastTouchY) {
            val stepDist = Math.hypot((eventX - lastTouchX).toDouble(), (eventY - lastTouchY).toDouble())
            if (stepDist >= FIRM_PRESS_MOVE_EPSILON_PX) {
                lastSignificantMoveTime = eventTime
            }
            checkForConfirmedMove(eventX, eventY)
            checkForConfirmedScroll()

            if (actionIndex == 0) {
                val rawDx = (eventX - lastTouchX).toDouble()
                val rawDy = (eventY - lastTouchY).toDouble()
                val dtMs = (eventTime - lastMoveTime).coerceIn(4L, 64L)
                lastMoveTime = eventTime

                if (pointerCount == 2) {
                    if (prefConfig.isMacInertialScrollActive) {
                        handleMacTwoFingerScroll(rawDx, rawDy, dtMs, eventTime)
                        lastTouchX = eventX
                        lastTouchY = eventY
                    } else {
                        val scrollDeltaY = Math.round(Math.abs(rawDy) * yFactor * if (rawDy < 0) -1 else 1).toInt()
                        if (confirmedScroll && scrollDeltaY != 0) {
                            scrollScaler.send(scrollDeltaY, gestureScrollSpeedPercent, conn::sendMouseHighResScroll)
                        }
                        if (scrollDeltaY != 0) {
                            lastTouchY = eventY
                        }
                        lastTouchX = eventX
                    }
                } else {
                    stopInertialScroll()
                    val gain = computeVelocityGain(rawDx, rawDy, dtMs)
                    val scaledX = rawDx * xFactor * gain + remainderX
                    val scaledY = rawDy * yFactor * gain + remainderY
                    val deltaX = scaledX.toInt()
                    val deltaY = scaledY.toInt()
                    remainderX = scaledX - deltaX
                    remainderY = scaledY - deltaY
                    lastTouchX = eventX
                    lastTouchY = eventY

                    if ((deltaX != 0 || deltaY != 0) && (confirmedMove || isDoubleClickDrag || confirmedDrag)) {
                        if (isDoubleClickDrag || (confirmedDrag && buttonIndexIsLeft())) {
                            if (dragButtonDownQueued) {
                                queuedDragMoves.add(QueuedDragMove(deltaX, deltaY))
                            } else {
                                sendDragMove(deltaX, deltaY)
                            }
                        } else {
                            sendDragMove(deltaX, deltaY)
                        }
                    }
                }
            } else {
                lastTouchX = eventX
                lastTouchY = eventY
            }
        }

        return true
    }

    /** Cancels the active gesture while allowing confirmed synthetic clicks to finish. */
    override fun cancelTouch() {
        stopInertialScroll()
        resetScrollGestureState()
        pressClickDetector.reset()
        lastSignificantMoveTime = 0L
        firmPressActive = false
        cancelled = true

        cancelDragTimer()
        //  取消手势时丢弃未确认的延迟单击与尚未发出的拖拽按下；已确认的合成点击继续交付
        val leftDragWasSent = dragButtonDownSent
        discardQueuedDrag()
        dragButtonDownSent = false
        cancelPendingSingleTap()
        //  取消手势时，也要清理这个新计时器
        cancelDoubleTapHoldTimer()

        if (isDoubleClickDrag) {
            if (leftDragWasSent) {
                sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_LEFT)
            }
            isDoubleClickDrag = false
        }

        if (confirmedDrag) {
            if (buttonIndexIsLeft()) {
                if (leftDragWasSent) {
                    sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_LEFT)
                }
            } else {
                sendMouseButtonUpProxy(getMouseButtonIndex())
            }
        }

        confirmedMove = false
        confirmedDrag = false
        confirmedScroll = false
        lastTapUpTime = 0
        isPotentialDoubleClick = false
    }

    //  启动"按住确认拖拽"计时器的方法
    private fun startDoubleTapHoldTimer() {
        cancelDoubleTapHoldTimer() // 防御性取消
        doubleTapHoldRunnable = Runnable {
            // 计时器触发，说明用户按住不动，确认为拖拽（不向主机发送双击，只按下）
            if (isPotentialDoubleClick) {
                isPotentialDoubleClick = false
                isDoubleClickDrag = true
                confirmedMove = true
                sendDragButtonDown()
            }
        }
        handler.postDelayed(doubleTapHoldRunnable!!, DOUBLE_TAP_HOLD_TO_DRAG_THRESHOLD.toLong())
    }

    //  取消"按住确认拖拽"计时器的方法
    private fun cancelDoubleTapHoldTimer() {
        doubleTapHoldRunnable?.let { handler.removeCallbacks(it) }
        doubleTapHoldRunnable = null
    }

    private fun startDragTimer() {
        cancelDragTimer()
        val delay = if (prefConfig.isMacPressClickActive) MAC_DRAG_TIME_THRESHOLD else DRAG_TIME_THRESHOLD
        handler.postDelayed(dragTimerRunnable, delay.toLong())
    }

    private fun cancelDragTimer() {
        handler.removeCallbacks(dragTimerRunnable)
    }

    //  把一个左键合成点击排入队列；downAt为期望按下时刻(uptimeMillis)
    /** Adds one synthetic left click to the FIFO queue and starts delivery if idle. */
    private fun scheduleLeftClick(downAt: Long, isPendingSingleTap: Boolean) {
        leftClickQueue.add(QueuedLeftClick(downAt, isPendingSingleTap))
        pumpLeftClicks()
    }

    //  依次交付队列中的点击：每次完整发送down+100ms up，再交付下一个
    /** Schedules the queue head without removing it until its button-down is sent. */
    private fun pumpLeftClicks() {
        if (leftSyntheticActive || leftSyntheticDownRunnable != null) {
            return
        }

        val next = leftClickQueue.peekFirst()
        if (next == null) {
            deliverQueuedDrag()
            return
        }

        val wait = next.downAt - SystemClock.uptimeMillis()
        val downRunnable = Runnable {
            leftSyntheticDownRunnable = null
            leftSyntheticDownClick = null
            // The queue item remains visible until its down is actually sent.
            // This keeps cancellation from removing a confirmed click's task.
            if (leftClickQueue.peekFirst() !== next) {
                pumpLeftClicks()
                return@Runnable
            }
            leftClickQueue.removeFirst()
            startLeftSyntheticClick()
        }
        leftSyntheticDownRunnable = downRunnable
        leftSyntheticDownClick = next
        if (wait > 0) {
            handler.postDelayed(downRunnable, wait)
        } else {
            downRunnable.run()
        }
    }

    /** Sends one queued click and schedules its independent button-up task. */
    private fun startLeftSyntheticClick() {
        leftSyntheticActive = true
        sendMouseButtonDownProxy(MouseButtonPacket.BUTTON_LEFT) 
        val upRunnable = Runnable {
            leftSyntheticUpRunnable = null
            sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_LEFT) 
            leftSyntheticActive = false
            pumpLeftClicks()
        }
        leftSyntheticUpRunnable = upRunnable
        handler.postDelayed(upRunnable, SYNTHETIC_CLICK_HOLD_MS)
    }

    //  取消尚未交付的延迟单击（第一击被双击/拖拽征用时调用）
    /** Removes only unconfirmed single taps, preserving confirmed queued clicks. */
    private fun cancelPendingSingleTap() {
        val iterator = leftClickQueue.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().isPendingSingleTap) {
                iterator.remove()
            }
        }
        val scheduledClick = leftSyntheticDownClick
        if (scheduledClick?.isPendingSingleTap == true) {
            leftSyntheticDownRunnable?.let { handler.removeCallbacks(it) }
            leftSyntheticDownRunnable = null
            leftSyntheticDownClick = null
            if (leftClickQueue.peekFirst() === scheduledClick) {
                leftClickQueue.removeFirst()
            }
        }
        pumpLeftClicks()
    }

    //  发送拖拽的左键按下；若有合成点击在途/在队列中则排队，
    //  避免旧点击的延迟松键提前释放新拖拽
    /** Sends or queues a left drag press until preceding synthetic clicks complete. */
    private fun sendDragButtonDown() {
        if (dragButtonDownQueued || dragButtonDownSent) {
            return
        }
        if (leftSyntheticActive || leftSyntheticDownRunnable != null || !leftClickQueue.isEmpty() ||
            !completedQueuedDrags.isEmpty()
        ) {
            dragButtonDownQueued = true
        } else {
            sendMouseButtonDownProxy(MouseButtonPacket.BUTTON_LEFT)
            dragButtonDownSent = true
        }
    }

    /** Returns whether this context owns the primary left mouse button. */
    private fun buttonIndexIsLeft(): Boolean = getMouseButtonIndex() == MouseButtonPacket.BUTTON_LEFT

    /**
     * Updates trackpad-style firm-press ("click down") state for single-finger touch.
     * Uses adaptive pressure + fingertip contact-area hysteresis with haptic feedback.
     */
    fun updateFirmPress(
        pressure: Float,
        size: Float,
        isDeepPress: Boolean,
        isInitialDown: Boolean,
        eventTime: Long = SystemClock.uptimeMillis()
    ) {
        if (actionIndex != 0 || cancelled || isMouseMoveOnlyEnabled || !prefConfig.isMacPressClickActive) {
            return
        }
        if (pointerCount != 1 || confirmedScroll) {
            return
        }
        if (isInitialDown) {
            pressClickDetector.onDown(eventTime, pressure, size)
            return
        }
        if (!firmPressActive && lastSignificantMoveTime > 0L && eventTime - lastSignificantMoveTime <= 24L) {
            pressClickDetector.onPointerMoved(eventTime, pressure, size)
        }
        val transition = pressClickDetector.update(eventTime, pressure, size, isDeepPress)
        if (transition == true && !firmPressActive && !confirmedDrag && !isDoubleClickDrag) {
            cancelPendingSingleTap()
            cancelDragTimer()
            cancelDoubleTapHoldTimer()
            isPotentialDoubleClick = false
            firmPressActive = true
            confirmedDrag = true
            targetView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            sendDragButtonDown()
        } else if (transition == false && firmPressActive) {
            firmPressActive = false
            confirmedDrag = false
            targetView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            finishLeftDragGesture()
        }
    }

    private fun handleMacTwoFingerScroll(rawDx: Double, rawDy: Double, dtMs: Long, eventTime: Long) {
        if (!confirmedScroll) return

        scrollAxisAccumX += rawDx
        scrollAxisAccumY += rawDy
        if (scrollAxis == ScrollAxis.NONE) {
            val absX = Math.abs(scrollAxisAccumX)
            val absY = Math.abs(scrollAxisAccumY)
            if (Math.hypot(absX, absY) < SCROLL_AXIS_LOCK_THRESHOLD_PX) {
                return
            }
            scrollAxis = if (absX > absY * SCROLL_AXIS_DOMINANCE_RATIO) {
                ScrollAxis.HORIZONTAL
            } else {
                ScrollAxis.VERTICAL
            }
        }

        val speedPxPerMs = Math.hypot(rawDx, rawDy) / dtMs.toDouble()
        val scrollNorm = ((speedPxPerMs - SCROLL_LOW_SPEED_PX_MS) / (SCROLL_HIGH_SPEED_PX_MS - SCROLL_LOW_SPEED_PX_MS))
            .coerceIn(0.0, 1.0)
        val scrollGain = SCROLL_MIN_GAIN + Math.pow(scrollNorm, 1.2) * (SCROLL_MAX_GAIN - SCROLL_MIN_GAIN)
        val scalePercent = gestureScrollSpeedPercent.coerceIn(1, 500) / 100.0

        if (scrollAxis == ScrollAxis.VERTICAL) {
            val wheelUnitsY = rawDy * yFactor * 5.0 * scalePercent * scrollGain
            if (wheelUnitsY != 0.0) {
                scrollScaler.sendWheelUnits(wheelUnitsY, conn::sendMouseHighResScroll)
                val instVelY = wheelUnitsY / dtMs.toDouble()
                scrollVelY = scrollVelY * (1.0 - SCROLL_VEL_EMA_ALPHA) + instVelY * SCROLL_VEL_EMA_ALPHA
                scrollVelX = 0.0
                lastScrollEventTime = eventTime
            }
        } else {
            val wheelUnitsX = -rawDx * xFactor * 5.0 * scalePercent * scrollGain
            if (wheelUnitsX != 0.0) {
                scrollScalerX.sendWheelUnits(wheelUnitsX, conn::sendMouseHighResHScroll)
                val instVelX = wheelUnitsX / dtMs.toDouble()
                scrollVelX = scrollVelX * (1.0 - SCROLL_VEL_EMA_ALPHA) + instVelX * SCROLL_VEL_EMA_ALPHA
                scrollVelY = 0.0
                lastScrollEventTime = eventTime
            }
        }
    }

    private fun maybeStartInertialScroll(eventTime: Long) {
        if (eventTime - lastScrollEventTime > INERTIAL_RELEASE_FRESHNESS_MS) return
        val speed = Math.hypot(scrollVelX, scrollVelY)
        if (speed < INERTIAL_MIN_START_VEL_UNITS_MS) return

        inertialVelX = scrollVelX.coerceIn(-INERTIAL_MAX_VEL_UNITS_MS, INERTIAL_MAX_VEL_UNITS_MS)
        inertialVelY = scrollVelY.coerceIn(-INERTIAL_MAX_VEL_UNITS_MS, INERTIAL_MAX_VEL_UNITS_MS)
        inertialLastFrameTime = SystemClock.uptimeMillis()
        inertialActive = true
        handler.removeCallbacks(inertialScrollRunnable)
        handler.postDelayed(inertialScrollRunnable, INERTIAL_FRAME_MS)
    }

    private fun stopInertialScroll() {
        if (!inertialActive) return
        inertialActive = false
        inertialVelX = 0.0
        inertialVelY = 0.0
        handler.removeCallbacks(inertialScrollRunnable)
        scrollScaler.reset()
        scrollScalerX.reset()
    }

    private fun resetScrollGestureState() {
        scrollAxis = ScrollAxis.NONE
        scrollAxisAccumX = 0.0
        scrollAxisAccumY = 0.0
        scrollVelX = 0.0
        scrollVelY = 0.0
        lastScrollEventTime = 0L
    }

    /** Sends a drag movement using the same cursor mode as ordinary touch movement. */
    private fun computeVelocityGain(rawDx: Double, rawDy: Double, dtMs: Long): Double {
        if (!prefConfig.isMacPointerAccelActive) {
            return 1.0
        }
        val speedPxPerMs = Math.hypot(rawDx, rawDy) / dtMs.toDouble()
        if (speedPxPerMs <= ACCEL_LOW_SPEED_PX_MS) {
            return ACCEL_MIN_GAIN
        }
        val normalized = ((speedPxPerMs - ACCEL_LOW_SPEED_PX_MS) / (ACCEL_HIGH_SPEED_PX_MS - ACCEL_LOW_SPEED_PX_MS))
            .coerceIn(0.0, 1.0)
        return ACCEL_MIN_GAIN + Math.pow(normalized, 1.25) * (ACCEL_MAX_GAIN - ACCEL_MIN_GAIN)
    }

    private fun sendDragMove(deltaX: Int, deltaY: Int) {
        if (prefConfig.enableMacTouchMode || prefConfig.enableLocalCursorRendering) {
            MacCursorWakeHelper.wakeIfNeeded(conn)
        }
        val renderer = localCursorRenderer
        if (renderer != null && this.enableLocalCursorRendering) {
            renderer.show()
            renderer.updateCursorPosition(deltaX.toFloat(), deltaY.toFloat())
            val absPos = renderer.getCursorAbsolutePosition()
            conn.sendMousePosition(
                absPos[0].toInt().toShort(),
                absPos[1].toInt().toShort(),
                targetView.width.toShort(),
                targetView.height.toShort()
            )
            onCursorAbsoluteY?.invoke(absPos[1], targetView.height)
        } else if (prefConfig.absoluteMouseMode) {
            conn.sendMouseMoveAsMousePosition(
                deltaX.toShort(),
                deltaY.toShort(),
                targetView.width.toShort(),
                targetView.height.toShort()
            )
            onCursorDeltaY?.invoke(deltaY.toFloat(), targetView.height)
        } else {
            conn.sendMouseMove(deltaX.toShort(), deltaY.toShort())
            onCursorDeltaY?.invoke(deltaY.toFloat(), targetView.height)
        }
    }

    /** Records or sends the drag release, preserving a queued drag's complete sequence. */
    private fun finishLeftDragGesture() {
        if (dragButtonDownQueued) {
            completedQueuedDrags.add(QueuedLeftDrag(queuedDragMoves.toList()))
            dragButtonDownQueued = false
            queuedDragMoves.clear()
            pumpLeftClicks()
        } else if (dragButtonDownSent) {
            sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_LEFT)
            dragButtonDownSent = false
        }
    }

    /** Drops only the current undelivered drag without releasing a synthetic click. */
    private fun discardQueuedDrag() {
        dragButtonDownQueued = false
        queuedDragMoves.clear()
    }

    /** Delivers a queued drag press, buffered movement, and normal release in order. */
    private fun deliverQueuedDragSequence(drag: QueuedLeftDrag) {
        sendMouseButtonDownProxy(MouseButtonPacket.BUTTON_LEFT)
        dragButtonDownSent = true
        drag.moves.forEach { move -> sendDragMove(move.deltaX, move.deltaY) }
        sendMouseButtonUpProxy(MouseButtonPacket.BUTTON_LEFT)
        dragButtonDownSent = false
    }

    /** Delivers completed drags before the current still-active queued drag. */
    private fun deliverQueuedDrag() {
        while (!completedQueuedDrags.isEmpty()) {
            deliverQueuedDragSequence(completedQueuedDrags.removeFirst())
        }

        if (dragButtonDownQueued) {
            dragButtonDownQueued = false
            sendMouseButtonDownProxy(MouseButtonPacket.BUTTON_LEFT)
            dragButtonDownSent = true
            while (!queuedDragMoves.isEmpty()) {
                val move = queuedDragMoves.removeFirst()
                sendDragMove(move.deltaX, move.deltaY)
            }
        }
    }

    private fun checkForConfirmedMove(eventX: Int, eventY: Int) {
        if (confirmedMove || confirmedDrag || isPotentialDoubleClick) return
        if (!isWithinTapBounds(eventX, eventY)) {
            confirmedMove = true
            cancelDragTimer()
            return
        }
        distanceMoved += Math.sqrt(Math.pow((eventX - lastTouchX).toDouble(), 2.0) + Math.pow((eventY - lastTouchY).toDouble(), 2.0))
        if (distanceMoved >= TAP_DISTANCE_THRESHOLD) {
            confirmedMove = true
            cancelDragTimer()
        }
    }

    private fun checkForConfirmedScroll() {
        confirmedScroll = actionIndex == 0 && pointerCount == 2 && confirmedMove
    }

    override fun isCancelled(): Boolean = cancelled

    override fun setPointerCount(pointerCount: Int) {
        if (this.pointerCount == 2 && pointerCount < 2 && confirmedScroll && prefConfig.isMacInertialScrollActive) {
            maybeStartInertialScroll(SystemClock.uptimeMillis())
        }
        if (this.pointerCount != pointerCount && !inertialActive) {
            scrollScaler.reset()
            scrollScalerX.reset()
            resetScrollGestureState()
        }
        this.pointerCount = pointerCount

        if (pointerCount > maxPointerCountInGesture) {
            maxPointerCountInGesture = pointerCount
        }
    }

    fun adjustMsense(sense: Double) {
        this.sense = sense
    }

    fun adjustScrollSpeed(percent: Int) {
        scrollSpeedPercent = percent.coerceIn(1, 500)
    }

    companion object {
        private const val TAP_MOVEMENT_THRESHOLD = 14
        private const val TAP_DISTANCE_THRESHOLD = 18
        private const val TAP_TIME_THRESHOLD = 250
        private const val MAC_TAP_MOVEMENT_THRESHOLD = 8
        private const val MAC_TAP_DISTANCE_THRESHOLD = 10
        private const val MAC_TAP_TIME_THRESHOLD = 180
        private const val FIRM_PRESS_MOVE_EPSILON_PX = 1.5
        private const val DRAG_TIME_THRESHOLD = 650
        private const val MAC_DRAG_TIME_THRESHOLD = 650
        private const val DRAG_START_THRESHOLD = 10
        //  定义双击后按住多久确认为拖拽
        private const val DOUBLE_TAP_HOLD_TO_DRAG_THRESHOLD = 200
        private const val SYNTHETIC_CLICK_HOLD_MS = 35L
        /** 定义双击时，两次点击位置的最大允许偏差 */
        private const val DOUBLE_TAP_MOVEMENT_THRESHOLD = 40
        private const val IDLE_WAKE_THRESHOLD_MS = 1500L
        private const val ACCEL_LOW_SPEED_PX_MS = 0.30
        private const val ACCEL_HIGH_SPEED_PX_MS = 2.8
        private const val ACCEL_MIN_GAIN = 0.45
        private const val ACCEL_MAX_GAIN = 2.3
        private const val SCROLL_AXIS_LOCK_THRESHOLD_PX = 10.0
        private const val SCROLL_AXIS_DOMINANCE_RATIO = 1.35
        private const val SCROLL_LOW_SPEED_PX_MS = 0.25
        private const val SCROLL_HIGH_SPEED_PX_MS = 2.4
        private const val SCROLL_MIN_GAIN = 1.0
        private const val SCROLL_MAX_GAIN = 3.5
        private const val SCROLL_VEL_EMA_ALPHA = 0.45
        private const val INERTIAL_FRAME_MS = 16L
        private const val INERTIAL_DECAY_PER_16MS = 0.92
        private const val INERTIAL_RELEASE_FRESHNESS_MS = 90L
        private const val INERTIAL_MIN_START_VEL_UNITS_MS = 0.45
        private const val INERTIAL_STOP_VEL_UNITS_MS = 0.15
        private const val INERTIAL_MAX_VEL_UNITS_MS = 40.0
        private const val INERTIAL_AXIS_EPSILON = 0.01

    }
}

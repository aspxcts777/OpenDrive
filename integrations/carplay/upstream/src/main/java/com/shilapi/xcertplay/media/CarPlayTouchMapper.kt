package com.shilapi.xcertplay.media

import android.view.MotionEvent
import com.shilapi.xcertplay.airplay.AirPlayContact

/** Converts Android MotionEvents into normalized CarPlay touch contacts. */
object CarPlayTouchMapper {
    private const val MAX_CONTACTS = 2

    fun contentRect(viewWidth: Int, viewHeight: Int, streamWidth: Int, streamHeight: Int): DoubleArray {
        require(viewWidth > 0 && viewHeight > 0 && streamWidth > 0 && streamHeight > 0)
        val scale = minOf(viewWidth.toDouble() / streamWidth, viewHeight.toDouble() / streamHeight)
        val width = streamWidth * scale
        val height = streamHeight * scale
        return doubleArrayOf((viewWidth - width) / 2, (viewHeight - height) / 2, width, height)
    }

    fun contacts(
        event: MotionEvent,
        viewWidth: Int,
        viewHeight: Int,
        streamWidth: Int = viewWidth,
        streamHeight: Int = viewHeight,
    ): List<AirPlayContact> {
        val width = viewWidth.coerceAtLeast(1)
        val height = viewHeight.coerceAtLeast(1)
        return contacts(event, contentRect(width, height, streamWidth.coerceAtLeast(1), streamHeight.coerceAtLeast(1)))
    }

    /** Uses the video transform content rectangle to avoid touch offsets from rounding. */
    fun contacts(event: MotionEvent, rect: DoubleArray): List<AirPlayContact> {
        require(rect.size == 4 && rect[2] > 0 && rect[3] > 0)
        val action = event.actionMasked
        val liftedIndex = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val allUp = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        val count = minOf(MAX_CONTACTS, event.pointerCount)
        if (action == MotionEvent.ACTION_DOWN &&
            (event.x < rect[0] || event.x > rect[0] + rect[2] || event.y < rect[1] || event.y > rect[1] + rect[3])
        ) return emptyList()
        val contacts = ArrayList<AirPlayContact>(count)
        for (index in 0 until event.pointerCount) {
            val pointerId = event.getPointerId(index)
            if (pointerId !in 0 until MAX_CONTACTS && contacts.size >= MAX_CONTACTS) continue
            val slotId = if (pointerId in 0 until MAX_CONTACTS) pointerId else contacts.size
            if (contacts.any { it.id == slotId }) continue
            contacts.add(
                AirPlayContact(
                    id = slotId,
                    x = ((event.getX(index) - rect[0]) / rect[2]).coerceIn(0.0, 1.0),
                    y = ((event.getY(index) - rect[1]) / rect[3]).coerceIn(0.0, 1.0),
                    down = !allUp && index != liftedIndex,
                ),
            )
            if (contacts.size >= MAX_CONTACTS) break
        }
        return contacts
    }
}

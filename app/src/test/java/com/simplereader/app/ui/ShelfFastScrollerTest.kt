package com.simplereader.app.ui

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShelfFastScrollerTest {
    @Test
    fun verticalScrollDoesNotRequestAnotherLayout() {
        val (list, _) = createShelf()
        list.scrollBy(0, list.dp(24))
        assertTrue(list.computeVerticalScrollOffset() > 0)
        assertFalse(list.isLayoutRequested)
    }

    @Test
    fun onlyTheEdgeGrabsTheActiveThumbAndCancellationKeepsTheOffset() {
        val (list, scroller) = createShelf()
        val edgeX = list.width - list.dp(8).toFloat()
        val contentX = list.width - list.dp(23).toFloat()
        val thumbY = list.dp(25).toFloat()
        assertFalse(touch(MotionEvent.ACTION_DOWN, edgeX, thumbY) {
            scroller.onInterceptTouchEvent(list, it)
        })

        list.scrollBy(0, list.dp(24))
        assertFalse(touch(MotionEvent.ACTION_DOWN, contentX, thumbY) {
            scroller.onInterceptTouchEvent(list, it)
        })
        assertTrue(touch(MotionEvent.ACTION_DOWN, edgeX, thumbY) {
            scroller.onInterceptTouchEvent(list, it)
        })
        touch(MotionEvent.ACTION_MOVE, edgeX, list.height / 2f) { scroller.onTouchEvent(list, it) }
        val afterMove = list.computeVerticalScrollOffset()
        assertTrue(afterMove > list.dp(24))

        touch(MotionEvent.ACTION_CANCEL, edgeX, 0f) { scroller.onTouchEvent(list, it) }
        assertEquals(afterMove, list.computeVerticalScrollOffset())
        assertFalse(touch(MotionEvent.ACTION_MOVE, edgeX, 0f) {
            scroller.onInterceptTouchEvent(list, it)
        })
    }

    private fun createShelf(): Pair<RecyclerView, ShelfFastScroller> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val list = RecyclerView(context)
        list.setPadding(0, 0, list.dp(16), 0)
        list.layoutManager = LinearLayoutManager(context)
        list.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = 30
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val row = View(parent.context)
                row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, list.dp(72))
                return object : RecyclerView.ViewHolder(row) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
        }
        val scroller = ShelfFastScroller.attach(list)
        val width = list.dp(320)
        val height = list.dp(400)
        list.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        list.layout(0, 0, width, height)
        return list to scroller
    }

    private fun View.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private inline fun <T> touch(action: Int, x: Float, y: Float, use: (MotionEvent) -> T): T {
        val event = MotionEvent.obtain(0L, 0L, action, x, y, 0)
        try {
            return use(event)
        } finally {
            event.recycle()
        }
    }
}

package com.simplereader.app.ui

import android.content.Context
import android.view.View
import android.view.View.MeasureSpec
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.simplereader.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderCatalogAdapterTest {
    @Test
    fun longHighlightedTitleLeavesAFullPageLabelVisible() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val title = ("A very long chapter title ".repeat(12) + "\ncontinued").trim()
        val pageLabel = "12345/54321"
        val adapter = ReaderCatalogAdapter(
            context, listOf(ReaderCatalogRow(title, pageLabel)), highlightedIndex = 0
        )
        val row = adapter.getView(0, null, ListView(context))
        val width = (200 * context.resources.displayMetrics.density).toInt()
        row.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        row.layout(0, 0, row.measuredWidth, row.measuredHeight)

        val titleView = row.findViewById<TextView>(R.id.catalogRowTitle)
        val pageView = row.findViewById<TextView>(R.id.catalogRowPage)
        assertEquals(title, titleView.text.toString())
        assertEquals(1, titleView.layout.lineCount)
        assertTrue(titleView.layout.getEllipsisCount(0) > 0)
        assertTrue(titleView.typeface.isBold)
        assertEquals(pageLabel, pageView.text.toString())
        assertEquals(View.VISIBLE, pageView.visibility)
        assertEquals(0, pageView.layout.getEllipsisCount(0))
        assertTrue(pageView.top >= titleView.bottom && pageView.bottom <= row.height)
    }

    @Test
    fun recycledRowClearsAndRestoresPageLabel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val list = ListView(context)
        val adapter = ReaderCatalogAdapter(
            context, listOf(ReaderCatalogRow("Chapter", "7/123"), ReaderCatalogRow("Empty")),
            highlightedIndex = 0
        )
        val row = adapter.getView(0, null, list)
        val pageView = row.findViewById<TextView>(R.id.catalogRowPage)
        adapter.getView(1, row, list)
        assertEquals(View.GONE, pageView.visibility)
        assertEquals("", pageView.text.toString())
        adapter.getView(0, row, list)
        assertEquals(View.VISIBLE, pageView.visibility)
        assertEquals("7/123", pageView.text.toString())
    }
}

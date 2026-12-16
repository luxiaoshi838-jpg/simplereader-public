package com.simplereader.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import com.simplereader.app.R

internal data class ReaderCatalogRow(val title: String, val pageLabel: String? = null)

internal class ReaderCatalogAdapter(
    context: Context,
    private val rows: List<ReaderCatalogRow>,
    private val highlightedIndex: Int,
    private val highlightedBaseSize: Float = 15f
) : BaseAdapter() {
    private val inflater = LayoutInflater.from(context)

    override fun getCount(): Int = rows.size
    override fun getItem(position: Int): ReaderCatalogRow = rows[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: inflater.inflate(R.layout.reader_catalog_row, parent, false).also {
            it.tag = RowViews(it.findViewById(R.id.catalogRowTitle), it.findViewById(R.id.catalogRowPage))
        }
        val views = view.tag as RowViews
        val row = getItem(position)
        val highlighted = position == highlightedIndex
        val color = if (highlighted) Color.rgb(230, 112, 42) else Color.rgb(42, 39, 31)
        val baseSize = if (highlighted) highlightedBaseSize else 15f
        views.title.apply {
            text = row.title
            textSize = if (highlighted) baseSize * 1.18f else baseSize
            setTypeface(Typeface.DEFAULT, if (highlighted) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(color)
        }
        views.page.apply {
            text = row.pageLabel.orEmpty()
            visibility = if (row.pageLabel == null) View.GONE else View.VISIBLE
            textSize = baseSize
            setTextColor(color)
        }
        return view
    }

    private data class RowViews(val title: TextView, val page: TextView)
}

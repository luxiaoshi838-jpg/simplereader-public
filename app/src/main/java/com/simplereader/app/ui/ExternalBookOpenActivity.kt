package com.simplereader.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.simplereader.app.data.db.SimpleReaderDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ExternalBookOpenActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.apply(this)
        super.onCreate(savedInstanceState)
        val uri = incomingUri(intent)
        if (uri == null) {
            Toast.makeText(this, "没有收到可打开的书籍文件", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val database = SimpleReaderDatabase.getDatabase(this)
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    ExternalBookStore.prepare(this@ExternalBookOpenActivity, database, uri, intent.type)
                }
                startActivity(
                    Intent(this@ExternalBookOpenActivity, ReaderActivity::class.java)
                        .putExtra("bookId", result.bookId)
                        .putExtra(ExternalBookStore.EXTRA_EXTERNAL_PENDING, result.pendingDecision)
                )
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                Toast.makeText(
                    this@ExternalBookOpenActivity,
                    error.message ?: "无法打开外部书籍",
                    Toast.LENGTH_LONG
                ).show()
                finish()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun incomingUri(source: Intent): Uri? {
        val stream = source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        val clip = source.clipData?.let { data ->
            (0 until data.itemCount).firstNotNullOfOrNull { data.getItemAt(it).uri }
        }
        val candidates = if (source.action == Intent.ACTION_SEND) {
            listOf(stream, clip, source.data)
        } else {
            listOf(source.data, clip, stream)
        }
        return candidates.firstOrNull { it?.scheme == "content" }
    }
}

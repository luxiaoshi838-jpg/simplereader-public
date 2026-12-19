package com.simplereader.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.util.LruCache
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.simplereader.app.R
import com.simplereader.app.crash.CrashLogStore
import com.simplereader.app.operation.DiagnosticLogFiles
import com.simplereader.app.operation.OperationLogDialogs
import com.simplereader.app.operation.ShelfCacheUiController
import com.simplereader.app.parser.EpubParser
import com.simplereader.app.data.backup.LocalLibraryScanner
import com.simplereader.app.data.backup.SimpleReaderBackupDecoder
import com.simplereader.app.data.backup.SimpleReaderBackupRestorer
import com.simplereader.app.data.cache.StructuredBookCache
import com.simplereader.app.reader.page.PageCacheStore
import com.simplereader.app.worker.ShelfCacheWorker
import com.simplereader.app.data.db.SimpleReaderDatabase
import com.simplereader.app.data.entity.Book
import com.simplereader.app.data.entity.BookGroup
import com.simplereader.app.data.model.DuplicateStatus
import com.simplereader.app.data.model.DuplicateStrategy
import com.simplereader.app.data.model.ImportCandidate
import com.simplereader.app.data.model.ImportItemResult
import com.simplereader.app.data.model.ImportPlanOptions
import com.simplereader.app.data.model.ImportSummary
import com.simplereader.app.data.model.PermissionStatus
import com.simplereader.app.data.model.ShelfBookItem
import com.simplereader.app.data.model.TargetGroupMode
import com.simplereader.app.data.repository.BookGroupRepository
import com.simplereader.app.data.repository.BookRepository
import com.simplereader.app.data.repository.FolderGrouping
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

class MainActivity : AppCompatActivity() {
    private lateinit var database: SimpleReaderDatabase
    private lateinit var bookRepository: BookRepository
    private lateinit var bookGroupRepository: BookGroupRepository
    private lateinit var mainRoot: View
    private lateinit var shelfGrid: RecyclerView
    private lateinit var readingStatsTextView: TextView
    private lateinit var shelfTabTextView: TextView
    private lateinit var editButton: TextView
    private lateinit var moreButton: TextView
    private var books = emptyList<ShelfBookItem>()
    private var groups = emptyList<BookGroup>()
    private var showingHistory = false
    private var shelfListMode = false
    private var shelfLayoutSwitchInFlight = false
    private var shelfSearchQuery = ""
    private var selectedGroupId: Long? = null
    private var shelfSelectionMode = false
    private val selectedShelfBookIds = linkedSetOf<Long>()
    private val selectedShelfGroupIds = linkedSetOf<Long>()
    private var pendingBackup: SimpleReaderBackupDecoder.DecodedBackup? = null
    private var shelfUiVisible = false
    private var readerLaunchInFlight = false
    private var shelfCoverGeneration = 0L
    private val shelfCoverJobs = Collections.synchronizedSet(mutableSetOf<Job>())
    private val shelfCoverSemaphore = Semaphore(3)
    private val shelfAdapter by lazy { ShelfAdapter() }
    private val coverBitmapCache = object : LruCache<Long, Bitmap>(12 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val permissionStatus = persistReadPermission(uri)
            DocumentFile.fromTreeUri(this, uri)?.let { root ->
                scanAndImportFolder(root, uri.toString(), permissionStatus)
            }
        }
    }

    private val openFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val permissionByUri = uris.associateWith(::persistReadPermission)
            importSelectedFiles(permissionByUri)
        }
    }

    private val crashLogFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            persistTreePermission(uri)
            DiagnosticLogFiles.setCrashFolder(this, uri)
            DiagnosticLogFiles.scheduleCrashSnapshot(this)
            Toast.makeText(this, "已设置崩溃日志文件夹", Toast.LENGTH_SHORT).show()
        }
    }

    private val operationLogFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            persistTreePermission(uri)
            DiagnosticLogFiles.setOperationFolder(this, uri)
            DiagnosticLogFiles.scheduleOperationSnapshot(this)
            Toast.makeText(this, "已设置操作日志文件夹", Toast.LENGTH_SHORT).show()
        }
    }

    private val exportDataLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            rememberBackupLocation(uri)
            exportReaderData(uri)
        }
    }

    private val importDataLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            prepareBackupRestore(uri)
        }
    }

    private val backupRootLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val backup = pendingBackup
        pendingBackup = null
        if (backup == null) {
            return@registerForActivityResult
        }
        if (uri == null) {
            Toast.makeText(this, "已取消恢复，未写入任何备份数据", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        val permissionStatus = persistReadPermission(uri)
        val root = DocumentFile.fromTreeUri(this, uri)
        if (root == null) {
            Toast.makeText(this, "无法读取所选原书总文件夹，未写入任何备份数据", Toast.LENGTH_LONG).show()
        } else {
            restoreBackupFromRoot(
                backup = backup,
                root = root,
                sourceTreeUri = uri.toString(),
                permissionStatus = permissionStatus
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.apply(this)
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        setContentView(R.layout.activity_main)

        database = SimpleReaderDatabase.getDatabase(this)
        bookRepository = BookRepository(database.bookDao())
        bookGroupRepository = BookGroupRepository(database.bookGroupDao())
        mainRoot = findViewById(R.id.mainRoot)
        mainRoot.setPadding(
            mainRoot.paddingLeft,
            statusBarHeight() + dp(12),
            mainRoot.paddingRight,
            mainRoot.paddingBottom
        )
        shelfGrid = findViewById(R.id.shelfGrid)
        shelfGrid.adapter = shelfAdapter
        shelfGrid.itemAnimator = null
        shelfGrid.setItemViewCacheSize(12)
        shelfListMode = getSharedPreferences(SHELF_UI_PREFS, Context.MODE_PRIVATE)
            .getBoolean(SHELF_LIST_MODE_KEY, false)
        applyShelfLayoutMode(updateButton = false)
        ShelfFastScroller.attach(shelfGrid)
        readingStatsTextView = findViewById(R.id.readingStatsTextView)
        ShelfCacheUiController.attach(this, readingStatsTextView) { updateUI() }
        shelfTabTextView = findViewById(R.id.shelfTabTextView)

        shelfTabTextView.apply {
            text = "书架"
            setOnClickListener {
                showingHistory = false
                selectedGroupId = null
                updateUI()
            }
        }
        findViewById<TextView>(R.id.historyTabTextView).apply {
            text = "阅读历史"
            setOnClickListener {
                showingHistory = true
                selectedGroupId = null
                updateUI()
            }
        }
        findViewById<TextView>(R.id.exportButton).apply {
            text = "数据导出"
            setOnClickListener { showDataExportOptions() }
        }

        findViewById<TextView>(R.id.importButton).apply {
            text = "导入"
            setOnClickListener { showImportOptions() }
        }
        editButton = findViewById<TextView>(R.id.editButton).apply {
            setOnClickListener {
                if (shelfSelectionMode) {
                    handleShelfSelectionPrimaryAction()
                } else {
                    toggleShelfLayoutMode()
                }
            }
        }
        updateShelfModeButton()
        findViewById<ImageView>(R.id.shelfNightButton).apply {
            ShelfDayNightModeIcon.apply(
                this,
                this@MainActivity,
                ReaderAppearance.shelfTextColor(this@MainActivity)
            )
            setOnClickListener {
                ReaderAppearance.toggleMode(this@MainActivity)
                applyShelfAppearance()
                ShelfDayNightModeIcon.apply(
                    this,
                    this@MainActivity,
                    ReaderAppearance.shelfTextColor(this@MainActivity)
                )
                shelfAdapter.notifyDataSetChanged()
            }
        }
        findViewById<TextView>(R.id.searchButton).apply {
            text = "⌕"
            setOnClickListener { showShelfSearch() }
        }
        moreButton = findViewById<TextView>(R.id.moreButton).apply {
            text = "⋮"
            contentDescription = "批量管理分组"
            setOnClickListener {
                if (shelfSelectionMode) exitShelfSelectionMode() else showMoreShelfActions()
            }
        }

        loadBooks()
        mainRoot.post { showPendingCrashLogIfNeeded() }
    }

    private fun showPendingCrashLogIfNeeded() {
        val crashLog = CrashLogStore.consumePendingIntoHistory(this) ?: return
        DiagnosticLogFiles.scheduleCrashSnapshot(this)
        showCrashLogDetail(crashLog, title = "新异常退出/闪退/崩溃日志")
    }

    private fun showCrashHistoryDialog() {
        val entries = CrashLogStore.listCrashHistory(this)
        if (entries.isEmpty()) {
            Toast.makeText(this, "暂无异常日志", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = entries.mapIndexed { index, entry ->
            "${index + 1}. ${entry.headline}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("异常日志 · 最近 ${entries.size}/20 条")
            .setItems(labels) { _, which ->
                val entry = entries.getOrNull(which) ?: return@setItems
                val content = CrashLogStore.readCrashHistoryEntry(this, entry.id) ?: return@setItems
                showCrashLogDetail(content, title = "异常日志 ${which + 1}/${entries.size}")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showCrashLogDetail(crashLog: String, title: String) {
        val logView = TextView(this).apply {
            text = crashLog
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        val content = ScrollView(this).apply {
            isFillViewport = true
            addView(logView)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(content)
            .setPositiveButton("保存日志文件") { _, _ ->
                DiagnosticLogFiles.exportCrashSnapshotNow(this)
                    .onSuccess { name -> Toast.makeText(this, "已保存：$name", Toast.LENGTH_LONG).show() }
                    .onFailure { error -> Toast.makeText(this, error.message ?: "保存日志失败", Toast.LENGTH_LONG).show() }
            }
            .setNeutralButton("最近20条") { _, _ -> showCrashHistoryDialog() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun createShelfLayoutManager(): RecyclerView.LayoutManager {
        if (shelfListMode) return LinearLayoutManager(this)
        return GridLayoutManager(this, 3).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (shelfAdapter.isFullSpan(position)) 3 else 1
            }
        }
    }

    private fun applyShelfLayoutMode(updateButton: Boolean = true) {
        if (!::shelfGrid.isInitialized) return
        val firstVisible = (shelfGrid.layoutManager as? LinearLayoutManager)
            ?.findFirstVisibleItemPosition()
            ?.takeIf { it >= 0 }
            ?: 0
        shelfGrid.stopScroll()
        shelfGrid.layoutManager = null
        shelfGrid.recycledViewPool.clear()
        shelfGrid.layoutManager = createShelfLayoutManager()
        shelfAdapter.notifyDataSetChanged()
        shelfGrid.scrollToPosition(firstVisible.coerceAtMost((shelfAdapter.itemCount - 1).coerceAtLeast(0)))
        if (updateButton && ::editButton.isInitialized && !shelfSelectionMode) updateShelfModeButton()
        shelfGrid.requestLayout()
    }

    private fun updateShelfModeButton() {
        if (!::editButton.isInitialized || shelfSelectionMode) return
        editButton.text = if (shelfListMode) "列表" else "宫格"
        editButton.contentDescription = if (shelfListMode) {
            "当前列表模式，点击切换为宫格"
        } else {
            "当前宫格模式，点击切换为列表"
        }
    }

    private fun toggleShelfLayoutMode() {
        if (!::shelfGrid.isInitialized || shelfLayoutSwitchInFlight) return
        shelfLayoutSwitchInFlight = true
        shelfGrid.stopScroll()
        shelfGrid.recycledViewPool.clear()
        shelfListMode = !shelfListMode
        getSharedPreferences(SHELF_UI_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(SHELF_LIST_MODE_KEY, shelfListMode)
            .commit()

        // Follow the mature bookshelf pattern used by projects such as Legado:
        // a layout-mode change recreates the shelf so the new Activity constructs exactly one
        // matching LayoutManager/view hierarchy. Do not hot-swap list/grid cards in-place.
        recreate()
    }

    private fun statusBarHeight(): Int {
        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resourceId > 0) resources.getDimensionPixelSize(resourceId) else 0
    }

    override fun onResume() {
        super.onResume()
        readerLaunchInFlight = false
        shelfUiVisible = true
        applyShelfAppearance()
        findViewById<ImageView>(R.id.shelfNightButton).let { button ->
            ShelfDayNightModeIcon.apply(
                button,
                this,
                ReaderAppearance.shelfTextColor(this)
            )
        }
        updateUI()
    }

    override fun onStop() {
        shelfUiVisible = false
        releaseShelfUiMemory("main_onStop")
        super.onStop()
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu?): Boolean = false

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selectedGroupId != null) {
            selectedGroupId = null
            shelfSearchQuery = ""
            updateUI()
        } else {
            super.onBackPressed()
        }
    }

    private fun loadBooks() {
        lifecycleScope.launch {
            combine(
                bookRepository.getShelfBooks(),
                bookGroupRepository.getAllGroups()
            ) { bookList, groupList ->
                bookList to groupList
            }.distinctUntilChanged().collectLatest { (bookList, groupList) ->
                books = bookList
                groups = groupList
                updateUI()
            }
        }
    }

    private sealed interface ShelfRenderItem {
        data class GroupItem(val group: BookGroup, val books: List<ShelfBookItem>) : ShelfRenderItem
        data class BookItem(val book: ShelfBookItem) : ShelfRenderItem
        data class EmptyItem(val message: String) : ShelfRenderItem
    }

    private inner class ShelfHolder(val container: FrameLayout) : RecyclerView.ViewHolder(container)

    private inner class ShelfAdapter : RecyclerView.Adapter<ShelfHolder>() {
        private var items: List<ShelfRenderItem> = emptyList()

        fun submit(newItems: List<ShelfRenderItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun isFullSpan(position: Int): Boolean = items.getOrNull(position) is ShelfRenderItem.EmptyItem

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): ShelfHolder {
            val container = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
            }
            return ShelfHolder(container)
        }

        override fun onBindViewHolder(holder: ShelfHolder, position: Int) {
            clearShelfImageRefs(holder.container)
            holder.container.removeAllViews()
            val boundItem = items[position]
            if (boundItem is ShelfRenderItem.EmptyItem) {
                holder.container.setPadding(0, 0, 0, 0)
            } else if (shelfListMode) {
                holder.container.setPadding(0, 0, 0, dp(10))
            } else {
                // Keep the same three-column spacing as the books shown inside a group.
                holder.container.setPadding(dp(3), 0, dp(3), dp(18))
            }
            val child = when (val item = boundItem) {
                is ShelfRenderItem.GroupItem -> if (shelfListMode) buildGroupListCard(item.group, item.books) else buildGroupCard(item.group, item.books)
                is ShelfRenderItem.BookItem -> if (shelfListMode) buildBookListCard(item.book) else buildBookCard(item.book)
                is ShelfRenderItem.EmptyItem -> buildEmptyText(item.message)
            }
            child.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            holder.container.addView(child)
        }

        override fun onViewRecycled(holder: ShelfHolder) {
            clearShelfImageRefs(holder.container)
            holder.container.removeAllViews()
            super.onViewRecycled(holder)
        }
    }

    private fun clearShelfImageRefs(view: View) {
        when (view) {
            is ImageView -> view.setImageDrawable(null)
            is android.view.ViewGroup -> for (i in 0 until view.childCount) clearShelfImageRefs(view.getChildAt(i))
        }
    }

    private fun updateUI() {
        if (!shelfUiVisible) return
        applyShelfAppearance()
        val filteredBooks = books.filter {
            shelfSearchQuery.isBlank() || it.title.contains(shelfSearchQuery, ignoreCase = true)
        }
        val visibleBooks = if (showingHistory) {
            filteredBooks.filter { it.lastReadTime > 0L }
        } else {
            filteredBooks
        }.sortedByDescending(::activityTime)

        val activeGroup = selectedGroupId?.let { id -> groups.firstOrNull { it.id == id } }
        if (selectedGroupId != null && activeGroup == null) selectedGroupId = null
        shelfTabTextView.text = if (selectedGroupId == null) "书架" else "‹ 全部书架"

        val renderItems = mutableListOf<ShelfRenderItem>()
        if (!showingHistory && selectedGroupId != null) {
            val group = groups.firstOrNull { it.id == selectedGroupId }
            val groupBooks = visibleBooks.filter { it.groupId == selectedGroupId }
            if (!ShelfCacheUiController.isLocked(this)) {
                readingStatsTextView.text = "${group?.displayName?.ifBlank { group.name } ?: "分组"} · ${groupBooks.size} 本"
            }
            renderItems += groupBooks.map(ShelfRenderItem::BookItem)
            if (groupBooks.isEmpty()) renderItems += ShelfRenderItem.EmptyItem("该分组暂无书籍")
            shelfAdapter.submit(renderItems)
            return
        }

        if (!ShelfCacheUiController.isLocked(this)) readingStatsTextView.text = "累计导入 ${books.size} 本"

        if (showingHistory) {
            renderItems += visibleBooks.map(ShelfRenderItem::BookItem)
            if (visibleBooks.isEmpty()) renderItems += ShelfRenderItem.EmptyItem("暂无阅读历史")
            shelfAdapter.submit(renderItems)
            return
        }

        val booksByGroup = visibleBooks.groupBy { it.groupId }
        val topLevelItems = mutableListOf<Pair<Long, ShelfRenderItem>>()
        groups.mapNotNull { group ->
            val groupBooks = booksByGroup[group.id].orEmpty()
            if (groupBooks.isEmpty()) null else group to groupBooks
        }.forEach { (group, groupBooks) ->
            topLevelItems += activityTime(groupBooks.first()) to ShelfRenderItem.GroupItem(group, groupBooks)
        }
        booksByGroup[null].orEmpty().forEach { book ->
            topLevelItems += activityTime(book) to ShelfRenderItem.BookItem(book)
        }
        renderItems += topLevelItems
            .sortedWith(
                compareByDescending<Pair<Long, ShelfRenderItem>> { it.first }
                    .thenBy { (_, item) ->
                        when (item) {
                            is ShelfRenderItem.GroupItem -> item.group.displayName.ifBlank { item.group.name }
                            is ShelfRenderItem.BookItem -> item.book.title
                            is ShelfRenderItem.EmptyItem -> item.message
                        }
                    }
            )
            .map { it.second }

        if (visibleBooks.isEmpty()) {
            renderItems += ShelfRenderItem.EmptyItem(
                if (shelfSearchQuery.isBlank()) "点击导入选择小说文件夹" else "没有匹配的书籍"
            )
        }
        shelfAdapter.submit(renderItems)
    }

    private fun applyShelfAppearance() {
        val palette = ReaderAppearance.palette(this)
        val primaryText = ReaderAppearance.shelfTextColor(this)
        val secondaryText = ReaderAppearance.shelfSecondaryTextColor(this)
        mainRoot.setBackgroundColor(palette.backgroundColor)
        window.decorView.setBackgroundColor(palette.backgroundColor)
        shelfTabTextView.setTextColor(primaryText)
        findViewById<TextView>(R.id.historyTabTextView).setTextColor(secondaryText)
        findViewById<TextView>(R.id.readingStatsTextView).setTextColor(secondaryText)
        ShelfDayNightModeIcon.apply(findViewById<ImageView>(R.id.shelfNightButton), this, primaryText)
        findViewById<TextView>(R.id.searchButton).setTextColor(primaryText)
        findViewById<TextView>(R.id.moreButton).setTextColor(primaryText)
        findViewById<TextView>(R.id.exportButton).setTextColor(primaryText)
        findViewById<TextView>(R.id.importButton).setTextColor(primaryText)
        findViewById<TextView>(R.id.editButton).setTextColor(primaryText)
    }

    private fun buildGroupListCard(group: BookGroup, groupBooks: List<ShelfBookItem>): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(104)
        }
        val preview = GridLayout(this).apply {
            columnCount = 2
            rowCount = 2
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setBackgroundColor(Color.rgb(232, 229, 220))
            val previewBooks = groupBooks.take(4)
            repeat(4) { index ->
                val book = previewBooks.getOrNull(index)
                val child = if (book != null) {
                    createBookCover(book, compact = true).apply { layoutParams = groupPreviewLayoutParams(index) }
                } else {
                    TextView(this@MainActivity).apply {
                        setBackgroundColor(Color.rgb(205, 202, 194))
                        layoutParams = groupPreviewLayoutParams(index)
                    }
                }
                addView(child)
            }
        }
        card.addView(preview, LinearLayout.LayoutParams(dp(72), dp(104)))
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(8), 0)
            addView(TextView(this@MainActivity).apply {
                text = group.displayName.ifBlank { group.name }
                textSize = 17f
                maxLines = 2
                setTextColor(ReaderAppearance.shelfTextColor(this@MainActivity))
            })
            addView(TextView(this@MainActivity).apply {
                text = "共 ${groupBooks.size} 本"
                textSize = 13f
                setTextColor(ReaderAppearance.shelfSecondaryTextColor(this@MainActivity))
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.setOnClickListener {
            if (shelfSelectionMode) toggleShelfGroupSelection(group.id) else showGroupBooksV2(group, groupBooks)
        }
        card.setOnLongClickListener {
            enterShelfSelectionMode()
            toggleShelfGroupSelection(group.id)
            true
        }
        return wrapSelectableShelfCard(card, selectedShelfGroupIds.contains(group.id))
    }

    private fun buildBookListCard(book: ShelfBookItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(104)
        }
        val cover = createBookCover(book, compact = false).apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(104))
        }
        card.addView(cover)
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(8), 0)
            addView(TextView(this@MainActivity).apply {
                text = book.title
                textSize = 17f
                maxLines = 2
                setTextColor(ReaderAppearance.shelfTextColor(this@MainActivity))
            })
            addView(TextView(this@MainActivity).apply {
                val status = if (book.fileStatus == "AVAILABLE") "" else " · ${book.fileStatus}"
                text = "已读 ${book.progressPercent()}%$status"
                textSize = 13f
                setTextColor(ReaderAppearance.shelfSecondaryTextColor(this@MainActivity))
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.setOnClickListener {
            if (shelfSelectionMode) toggleShelfBookSelection(book.id) else openBook(book.id)
        }
        card.setOnLongClickListener {
            enterShelfSelectionMode()
            toggleShelfBookSelection(book.id)
            true
        }
        return wrapSelectableShelfCard(card, selectedShelfBookIds.contains(book.id))
    }

    private fun buildGroupCard(group: BookGroup, groupBooks: List<ShelfBookItem>): View {
        val card = createShelfCard()
        val cover = GridLayout(this).apply {
            columnCount = 2
            rowCount = 2
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setBackgroundColor(Color.rgb(232, 229, 220))
            val previewBooks = groupBooks.take(4)
            repeat(4) { index ->
                val preview = previewBooks.getOrNull(index)
                val child = if (preview != null) {
                    createBookCover(preview, compact = true).apply {
                        layoutParams = groupPreviewLayoutParams(index)
                    }
                } else {
                    TextView(this@MainActivity).apply {
                        setBackgroundColor(Color.rgb(205, 202, 194))
                        layoutParams = groupPreviewLayoutParams(index)
                    }
                }
                addView(child)
            }
        }
        card.addView(cover, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(148)))
        card.addView(TextView(this).apply {
            text = group.displayName.ifBlank { group.name }
            textSize = 18f
            setTextColor(ReaderAppearance.shelfTextColor(this@MainActivity))
            maxLines = 2
        })
        card.addView(TextView(this).apply {
            text = "共 ${groupBooks.size} 本"
            textSize = 14f
            setTextColor(ReaderAppearance.shelfSecondaryTextColor(this@MainActivity))
        })
        card.setOnClickListener {
            if (shelfSelectionMode) {
                toggleShelfGroupSelection(group.id)
            } else {
                showGroupBooksV2(group, groupBooks)
            }
        }
        card.setOnLongClickListener {
            enterShelfSelectionMode()
            toggleShelfGroupSelection(group.id)
            true
        }
        return wrapSelectableShelfCard(card, selectedShelfGroupIds.contains(group.id))
    }

    private fun groupPreviewLayoutParams(index: Int): GridLayout.LayoutParams {
        return GridLayout.LayoutParams(
            GridLayout.spec(index / 2, 1, 1f),
            GridLayout.spec(index % 2, 1, 1f)
        ).apply {
            width = 0
            height = 0
            setMargins(dp(2), dp(2), dp(2), dp(2))
            setGravity(Gravity.FILL)
        }
    }

    private fun buildBookCard(book: ShelfBookItem): View {
        val card = createShelfCard()
        card.addView(createBookCover(book, compact = false))
        // v749: the shelf cover already carries the book title; do not repeat it below the cover.
        card.addView(TextView(this).apply {
            val status = if (book.fileStatus == "AVAILABLE") "" else " · ${book.fileStatus}"
            text = "已读 ${book.progressPercent()}%$status"
            textSize = 14f
            setTextColor(ReaderAppearance.shelfSecondaryTextColor(this@MainActivity))
        })
        card.setOnClickListener {
            if (shelfSelectionMode) {
                toggleShelfBookSelection(book.id)
            } else {
                openBook(book.id)
            }
        }
        card.setOnLongClickListener {
            enterShelfSelectionMode()
            toggleShelfBookSelection(book.id)
            true
        }
        return wrapSelectableShelfCard(card, selectedShelfBookIds.contains(book.id))
    }

    private fun createBookCover(book: ShelfBookItem, compact: Boolean): View {
        val fallback = TextView(this).apply {
            text = if (compact) book.title.take(9) else book.title.take(22)
            setTextColor(Color.rgb(232, 238, 244))
            textSize = if (compact) 7.5f else 12f
            gravity = Gravity.CENTER
            maxLines = if (compact) 4 else 5
            setPadding(dp(6), dp(8), dp(6), dp(8))
            background = BookCoverAssets.drawable(
                context = context,
                format = book.format,
                radiusPx = dp(if (compact) 3 else 5).toFloat()
            )
            setShadowLayer(dp(1).toFloat(), 0f, dp(1).toFloat(), Color.argb(150, 0, 0, 0))
        }
        val image = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "《${book.title}》封面"
        }
        val frame = FrameLayout(this).apply {
            tag = book.id
            addView(
                fallback,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                image,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        frame.layoutParams = if (compact) {
            GridLayout.LayoutParams().apply {
                width = dp(42)
                height = dp(48)
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
        } else {
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(148))
        }

        fun showBitmap(bitmap: Bitmap) {
            if (frame.tag != book.id) return
            image.setImageBitmap(bitmap)
            image.visibility = View.VISIBLE
            fallback.visibility = View.GONE
        }

        coverBitmapCache.get(book.id)?.let(::showBitmap)
        if (book.format.equals("EPUB", ignoreCase = true) && coverBitmapCache.get(book.id) == null) {
            val generation = shelfCoverGeneration
            val job = lifecycleScope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    shelfCoverSemaphore.withPermit {
                        runCatching {
                            StructuredBookCache.coverFile(this@MainActivity, book.id)
                                ?.takeIf { it.isFile }
                                ?.let { BookCoverAssets.decodeFile(it.absolutePath) }
                                ?: contentResolver.openInputStream(Uri.parse(book.filePath))?.use { input ->
                                    EpubParser.readCoverImage(input)?.let(BookCoverAssets::decodeBytes)
                                }
                        }.getOrNull()
                    }
                }
                if (bitmap != null && generation == shelfCoverGeneration && shelfUiVisible && !isFinishing && !isDestroyed) {
                    coverBitmapCache.put(book.id, bitmap)
                    showBitmap(bitmap)
                }
            }
            shelfCoverJobs.add(job)
            job.invokeOnCompletion { shelfCoverJobs.remove(job) }
        }
        return frame
    }

    private fun wrapSelectableShelfCard(card: LinearLayout, selected: Boolean): FrameLayout {
        // A freshly constructed card is not attached to a parent yet, so card.layoutParams may be null.
        // The outer wrapper receives its RecyclerView child params in ShelfAdapter.onBindViewHolder().
        // Never copy an unattached child's layoutParams onto the wrapper (Android 16 rejects null params).
        card.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        return FrameLayout(this).apply {
            addView(card)
            if (shelfSelectionMode) {
                addView(
                    selectionMark(selected),
                    FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply {
                        topMargin = if (shelfListMode) dp(38) else dp(120)
                        rightMargin = dp(4)
                    }
                )
            }
        }
    }

    private fun selectionMark(selected: Boolean): TextView {
        return TextView(this).apply {
            text = if (selected) "\u2713" else ""
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(2), if (selected) Color.rgb(239, 100, 45) else Color.rgb(150, 145, 136))
                setColor(if (selected) Color.rgb(239, 100, 45) else Color.WHITE)
            }
        }
    }
    private fun createShelfCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = 0
            layoutParams = GridLayout.LayoutParams().apply {
                width = shelfCardWidth()
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1)
                setMargins(dp(3), 0, dp(3), dp(18))
            }
        }
    }

    private fun shelfCardWidth(): Int {
        val horizontalPadding = dp(16 * 2)
        val itemMargins = dp(3 * 2 * 3)
        return ((resources.displayMetrics.widthPixels - horizontalPadding - itemMargins) / 3)
            .coerceAtLeast(dp(82))
    }

    private fun buildEmptyText(message: String): View = TextView(this).apply {
        text = message
        textSize = 18f
        setTextColor(Color.rgb(110, 106, 98))
        gravity = Gravity.CENTER
        minHeight = dp(160)
    }

    private fun openBook(bookId: Long) {
        // V764: block repeated taps/events until MainActivity resumes from the one reader instance.
        if (readerLaunchInFlight) {
            CrashLogStore.recordEvent(this, "reader_launch_suppressed book=$bookId")
            return
        }
        readerLaunchInFlight = true
        shelfUiVisible = false
        releaseShelfUiMemory("before_open_reader")
        runCatching {
            startActivity(
                Intent(this, ReaderActivity::class.java)
                    .putExtra("bookId", bookId)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }.onFailure {
            readerLaunchInFlight = false
            shelfUiVisible = true
            updateUI()
            throw it
        }
    }

    private fun releaseShelfUiMemory(reason: String) {
        shelfCoverGeneration += 1L
        shelfCoverJobs.toList().forEach(Job::cancel)
        shelfCoverJobs.clear()
        if (::shelfGrid.isInitialized) {
            shelfAdapter.submit(emptyList())
            shelfGrid.stopScroll()
            shelfGrid.recycledViewPool.clear()
        }
        coverBitmapCache.evictAll()
        BookCoverAssets.clearMemoryCache()
        CrashLogStore.recordMemorySnapshot(
            this,
            "shelf_release_$reason",
            "books=${books.size} groups=${groups.size} visible=$shelfUiVisible"
        )
    }

    private fun showGroupBooks(group: BookGroup, groupBooks: List<ShelfBookItem>) {
        showGroupBooksV2(group, groupBooks)
    }

    private fun showGroupActions(group: BookGroup, groupBooks: List<ShelfBookItem>) {
        AlertDialog.Builder(this)
            .setTitle(group.displayName.ifBlank { group.name })
            .setItems(arrayOf("打开分组", "管理分组", "重命名分组", "删除分组")) { _, which ->
                when (which) {
                    0 -> showGroupBooksV2(group, groupBooks)
                    1 -> showGroupManagement(group, groupBooks)
                    2 -> showRenameGroupDialog(group)
                    3 -> confirmDeleteGroup(group, groupBooks)
                }
            }
            .show()
    }

    private fun showGroupManagement(group: BookGroup, groupBooks: List<ShelfBookItem>) {
        val sortedBooks = groupBooks.sortedByDescending(::activityTime)
        val selected = BooleanArray(sortedBooks.size)
        val labels = sortedBooks.map { book ->
            "${book.title} · 已读 ${book.progressPercent()}%"
        }.toTypedArray()

        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(10), dp(6))
        }
        val titleText = TextView(this).apply {
            text = "分组管理 · ${group.displayName.ifBlank { group.name }}"
            textSize = 20f
            setTextColor(Color.rgb(30, 30, 30))
            maxLines = 1
        }
        val selectAllButton = TextView(this).apply {
            text = "全选"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(45, 105, 160))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            contentDescription = "全选分组书籍"
        }
        titleBar.addView(
            titleText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleBar.addView(
            selectAllButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(titleBar)
            .setMultiChoiceItems(labels, selected) { _, which, isChecked ->
                selected[which] = isChecked
            }
            .setNegativeButton("关闭", null)
            .setNeutralButton("移出分组", null)
            .setPositiveButton("删除书架", null)
            .create()

        dialog.setOnShowListener {
            dialog.listView.apply {
                isVerticalScrollBarEnabled = true
                isScrollbarFadingEnabled = false
                scrollBarStyle = android.view.View.SCROLLBARS_INSIDE_INSET
            }
            selectAllButton.setOnClickListener {
                selected.indices.forEach { index ->
                    selected[index] = true
                    dialog.listView.setItemChecked(index, true)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val selectedBooks = sortedBooks.filterIndexed { index, _ -> selected[index] }
                if (selectedBooks.isEmpty()) {
                    Toast.makeText(this@MainActivity, "请先选择书籍", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        selectedBooks.forEach { book ->
                            database.bookDao().getBook(book.id)?.let { entity ->
                                bookRepository.update(entity.copy(groupId = null))
                            }
                        }
                    }
                    Toast.makeText(
                        this@MainActivity,
                        "已将 ${selectedBooks.size} 本书移到未分组",
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selectedBooks = sortedBooks.filterIndexed { index, _ -> selected[index] }
                if (selectedBooks.isEmpty()) {
                    Toast.makeText(this@MainActivity, "请先选择书籍", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("批量删除书架")
                    .setMessage("将从书架移除 ${selectedBooks.size} 本书，不删除原文件。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                selectedBooks.forEach { book ->
                                    database.bookDao().deleteById(book.id)
                                }
                            }
                            Toast.makeText(
                                this@MainActivity,
                                "已从书架移除 ${selectedBooks.size} 本书",
                                Toast.LENGTH_SHORT
                            ).show()
                            dialog.dismiss()
                        }
                    }
                    .show()
            }
        }
        dialog.show()
    }

    private fun showBatchGroupManagement() {
        val manageableGroups = groups.sortedBy { group ->
            group.displayName.ifBlank { group.name }.lowercase()
        }
        if (manageableGroups.isEmpty()) {
            Toast.makeText(this, "暂无可管理的分组", Toast.LENGTH_SHORT).show()
            return
        }

        val selected = BooleanArray(manageableGroups.size)
        val bookCounts = books.groupingBy { it.groupId }.eachCount()
        val labels = manageableGroups.map { group ->
            val name = group.displayName.ifBlank { group.name }
            "$name · ${bookCounts[group.id] ?: 0} 本"
        }.toTypedArray()

        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(10), dp(10), dp(6))
        }
        val titleText = TextView(this).apply {
            text = "批量管理分组"
            textSize = 20f
            setTextColor(Color.rgb(30, 30, 30))
            maxLines = 1
        }
        val selectAllButton = TextView(this).apply {
            text = "全选"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(45, 105, 160))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            contentDescription = "全选分组"
        }
        titleBar.addView(
            titleText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleBar.addView(
            selectAllButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(titleBar)
            .setMultiChoiceItems(labels, selected) { _, which, isChecked ->
                selected[which] = isChecked
            }
            .setNegativeButton("关闭", null)
            .setPositiveButton("删除分组", null)
            .create()

        dialog.setOnShowListener {
            dialog.listView.apply {
                isVerticalScrollBarEnabled = true
                isScrollbarFadingEnabled = false
                scrollBarStyle = android.view.View.SCROLLBARS_INSIDE_INSET
            }
            selectAllButton.setOnClickListener {
                selected.indices.forEach { index ->
                    selected[index] = true
                    dialog.listView.setItemChecked(index, true)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val selectedGroups = manageableGroups.filterIndexed { index, _ -> selected[index] }
                if (selectedGroups.isEmpty()) {
                    Toast.makeText(this@MainActivity, "请先选择分组", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                confirmDeleteGroupsChoice(selectedGroups) {
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun showRenameGroupDialog(group: BookGroup) {
        val input = EditText(this).apply {
            hint = "分组名称"
            setText(group.displayName.ifBlank { group.name })
            selectAll()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("重命名分组")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newName = input.text.toString().trim()
                if (newName.isBlank()) {
                    input.error = "分组名称不能为空"
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    val error = withContext(Dispatchers.IO) {
                        runCatching {
                            bookGroupRepository.rename(group.id, newName)
                        }.exceptionOrNull()
                    }
                    if (error == null) {
                        Toast.makeText(
                            this@MainActivity,
                            "分组已重命名为：$newName",
                            Toast.LENGTH_SHORT
                        ).show()
                        dialog.dismiss()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "保存失败：${error.message ?: "未知错误"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
        dialog.show()
    }


    private fun confirmDeleteGroup(group: BookGroup, groupBooks: List<ShelfBookItem>) {
        confirmDeleteGroupsChoice(listOf(group))
    }

    private fun confirmDeleteGroupsChoice(
        groupsToDelete: List<BookGroup>,
        onCompleted: () -> Unit = {}
    ) {
        if (groupsToDelete.isEmpty()) return
        val groupIds = groupsToDelete.map { it.id }.toSet()
        val affectedBooks = books.filter { it.groupId in groupIds }
        val title = if (groupsToDelete.size == 1) {
            "删除分组 · ${groupsToDelete.first().displayName.ifBlank { groupsToDelete.first().name }}"
        } else {
            "删除 ${groupsToDelete.size} 个分组"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(
                "请选择删除方式：\n\n" +
                    "仅删除分组：只删除书架上的分组结构，组内 ${affectedBooks.size} 本书回到未分组。\n\n" +
                    "分组及书籍一起删除：删除分组，同时把组内书籍从书架移除。\n\n" +
                    "两种方式都不会删除手机中的本地书籍文件。"
            )
            .setNegativeButton("取消", null)
            .setNeutralButton("仅删除分组") { _, _ ->
                executeDeleteGroups(groupsToDelete, affectedBooks, removeBooksFromShelf = false, onCompleted)
            }
            .setPositiveButton("分组及书籍一起删除") { _, _ ->
                executeDeleteGroups(groupsToDelete, affectedBooks, removeBooksFromShelf = true, onCompleted)
            }
            .show()
    }

    private fun executeDeleteGroups(
        groupsToDelete: List<BookGroup>,
        affectedBooks: List<ShelfBookItem>,
        removeBooksFromShelf: Boolean,
        onCompleted: () -> Unit
    ) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    database.withTransaction {
                        if (removeBooksFromShelf) {
                            affectedBooks.forEach { book ->
                                database.bookmarkDao().deleteByBookId(book.id)
                                database.readProgressDao().deleteByBookId(book.id)
                                database.bookDao().deleteById(book.id)
                            }
                        } else {
                            groupsToDelete.forEach { group ->
                                database.bookDao().clearGroup(group.id)
                            }
                        }
                        groupsToDelete.forEach { group ->
                            database.bookGroupDao().deleteById(group.id)
                        }
                    }
                }
            }
            result.onSuccess {
                val message = if (removeBooksFromShelf) {
                    "已删除 ${groupsToDelete.size} 个分组，并从书架移除 ${affectedBooks.size} 本书；本地文件未删除"
                } else {
                    "已删除 ${groupsToDelete.size} 个分组，${affectedBooks.size} 本书已回归书架"
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                onCompleted()
            }.onFailure { error ->
                Toast.makeText(
                    this@MainActivity,
                    "删除分组失败：${error.message ?: "未知错误"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showBookActions(book: ShelfBookItem) {
        showBookActionsV2(book)
    }

    private fun showMoreShelfActions() {
        AlertDialog.Builder(this)
            .setTitle("书架管理")
            .setItems(arrayOf("书架目录缓存", "批量管理分组", "同步书架")) { _, which ->
                when (which) {
                    0 -> showShelfCacheOptions()
                    1 -> showBatchGroupManagement()
                    2 -> confirmSyncBookshelf()
                }
            }
            .show()
    }

    private fun showShelfCacheOptions() {
        AlertDialog.Builder(this)
            .setTitle("书架目录缓存")
            .setItems(arrayOf("全书架目录缓存", "全书架无目录书籍缓存")) { _, which ->
                when (which) {
                    0 -> startShelfCache(ShelfCacheWorker.MODE_ALL_BOOKS)
                    1 -> startShelfCache(ShelfCacheWorker.MODE_BOOKS_WITHOUT_CATALOG)
                }
            }
            .show()
    }

    private fun startShelfCache(mode: String) {
        ShelfCacheUiController.showPreparing(this, readingStatsTextView)
        ShelfCacheWorker.enqueue(this, mode)
        val scope = when (mode) {
            ShelfCacheWorker.MODE_BOOKS_WITHOUT_CATALOG -> "全书架无目录书籍"
            else -> "全书架"
        }
        Toast.makeText(
            this,
            "已开始${scope}目录缓存；可继续阅读或切换到其他应用",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun showBookActionsV2(book: ShelfBookItem) {
        AlertDialog.Builder(this)
            .setTitle(book.title)
            .setItems(arrayOf("\u6253\u5f00", "\u91cd\u547d\u540d\u4e66\u7c4d", "\u5bfc\u5165\u5206\u7ec4", "\u53ea\u5220\u9664\u4e66\u67b6", "\u5220\u9664\u4e66\u67b6\u53ca\u672c\u5730\u6587\u4ef6")) { _, which ->
                when (which) {
                    0 -> openBook(book.id)
                    1 -> showRenameBookDialog(book)
                    2 -> showMoveBookToGroup(book)
                    3 -> confirmDeleteBook(book)
                    4 -> confirmDeleteBook(book, deleteLocalFile = true)
                }
            }
            .show()
    }
    private fun showGroupBooksV2(group: BookGroup, groupBooks: List<ShelfBookItem>) {
        if (groupBooks.isEmpty()) {
            Toast.makeText(this, "该分组暂无书籍", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(
            Intent(this, GroupBooksActivity::class.java)
                .putExtra(GroupBooksActivity.EXTRA_GROUP_ID, group.id)
                .putExtra(GroupBooksActivity.EXTRA_GROUP_NAME, group.displayName.ifBlank { group.name })
        )
    }

    private fun showBookActionsLegacy(book: ShelfBookItem) {
        AlertDialog.Builder(this)
            .setTitle(book.title)
            .setItems(arrayOf("打开", "移入分组", "删除书架")) { _, which ->
                when (which) {
                    0 -> openBook(book.id)
                    1 -> showMoveBookToGroup(book)
                    2 -> confirmDeleteBook(book)
                }
            }
            .show()
    }

    private fun showRenameBookDialog(book: ShelfBookItem) {
        val input = EditText(this).apply {
            hint = "书籍名"
            setText(book.title)
            selectAll()
            setSingleLine(true)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("重命名书籍")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newTitle = input.text.toString().trim()
                if (newTitle.isBlank()) {
                    input.error = "书名不能为空"
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val entity = bookRepository.getBook(book.id) ?: error("书籍不存在")
                            val renamed = BookFileActions.renameBookFile(this@MainActivity, entity, newTitle)
                            bookRepository.update(renamed)
                            renamed.title
                        }
                    }
                    result.onSuccess { title ->
                        Toast.makeText(this@MainActivity, "已重命名为：$title", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    }.onFailure { error ->
                        Toast.makeText(
                            this@MainActivity,
                            "重命名失败：${error.message ?: "未知错误"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmSyncBookshelf() {
        val syncableGroups = groups.filter { !it.sourceTreeUri.isNullOrBlank() && !it.relativePath.isNullOrBlank() }
        if (syncableGroups.isEmpty()) {
            Toast.makeText(this, "没有可同步的文件夹分组", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("同步书架")
            .setMessage("将按分组对应的本地文件夹重新扫描：文件不存在的书籍会从书架消失，文件夹里新增的 TXT/EPUB 会加入对应分组。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始同步") { _, _ ->
                syncBookshelfFromFolders(syncableGroups)
            }
            .show()
    }

    private fun syncBookshelfFromFolders(syncableGroups: List<BookGroup>) {
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                runCatching {
                    var added = 0
                    var removed = 0
                    var skippedGroups = 0
                    syncableGroups.forEach { group ->
                        val groupFolder = resolveGroupFolder(group)
                        if (groupFolder == null || !runCatching { groupFolder.exists() }.getOrDefault(false)) {
                            skippedGroups++
                            return@forEach
                        }
                        val currentBooks = bookRepository.getBooksByGroup(group.id).first()
                        val existingNames = currentBooks.map { it.fileName.lowercase() }.toMutableSet()
                        currentBooks.forEach { book ->
                            if (!bookFileExists(book)) {
                                val deleted = removeBookFromShelfSafely(book.id)
                                if (deleted) {
                                    existingNames.remove(book.fileName.lowercase())
                                    removed++
                                }
                            }
                        }
                        runCatching { groupFolder.listFiles() }.getOrElse { emptyArray() }
                            .filter { it.isFile && it.isSupportedBook() }
                            .take(FOLDER_IMPORT_LIMIT)
                            .forEach files@{ file ->
                                val name = file.name ?: return@files
                                if (name.lowercase() in existingNames) return@files
                                val candidate = buildCandidate(
                                    file = file,
                                    sourceTreeUri = group.sourceTreeUri,
                                    relativeParentPath = group.relativePath,
                                    permissionStatus = PermissionStatus.PERSISTED
                                ).copy(
                                    suggestedGroupKey = group.sourceKey,
                                    suggestedGroupName = group.displayName.ifBlank { group.name },
                                    suggestedGroupRelativePath = group.relativePath,
                                    selected = true
                                )
                                val result = importCandidate(
                                    candidate,
                                    ImportPlanOptions(
                                        targetGroupMode = TargetGroupMode.SUGGESTED,
                                        duplicateStrategy = DuplicateStrategy.SKIP
                                    )
                                )
                                if (result is ImportItemResult.Inserted || result is ImportItemResult.Updated) {
                                    existingNames += name.lowercase()
                                    added++
                                }
                            }
                    }
                    "同步完成：新增 $added 本，移除 $removed 本，跳过 $skippedGroups 个不可访问分组"
                }
            }
            summary.onSuccess {
                Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
            }.onFailure { error ->
                Toast.makeText(
                    this@MainActivity,
                    "同步失败：${error.message ?: "未知错误"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private suspend fun removeBookFromShelfSafely(bookId: Long): Boolean {
        return runCatching {
            database.withTransaction {
                database.bookmarkDao().deleteByBookId(bookId)
                database.readProgressDao().deleteByBookId(bookId)
                database.bookDao().deleteById(bookId)
            }
        }.isSuccess
    }

    private fun resolveGroupFolder(group: BookGroup): DocumentFile? {
        val rootUri = group.sourceTreeUri?.takeIf { it.isNotBlank() } ?: return null
        var folder = runCatching {
            DocumentFile.fromTreeUri(this, Uri.parse(rootUri))
        }.getOrNull() ?: return null
        val rootName = runCatching { folder.name.orEmpty() }.getOrDefault("")
        group.relativePath
            ?.replace('\\', '/')
            ?.split('/')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() && it != "." && it != rootName }
            ?.forEach { segment ->
                folder = runCatching {
                    folder.findFile(segment)?.takeIf { it.isDirectory }
                }.getOrNull() ?: return null
            }
        return folder
    }

    private fun bookFileExists(book: Book): Boolean {
        val uri = runCatching { Uri.parse(book.filePath) }.getOrNull()
        return when {
            uri?.scheme.equals("content", ignoreCase = true) ->
                runCatching {
                    DocumentFile.fromSingleUri(this, uri ?: return false)?.exists() == true
                }.getOrDefault(false)
            uri?.scheme.equals("file", ignoreCase = true) ->
                File(uri?.path.orEmpty()).exists()
            else -> File(book.filePath).exists()
        }
    }

    private fun showMoveBookToGroup(book: ShelfBookItem) {
        lifecycleScope.launch {
            val existingGroups = withContext(Dispatchers.IO) {
                bookGroupRepository.getAllGroups().first()
            }
            val labels = (listOf("未分组") + existingGroups.map { group ->
                group.displayName.ifBlank { group.name }
            }).toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("导入分组")
                .setItems(labels) { _, which ->
                    lifecycleScope.launch {
                        val targetGroupId = if (which == 0) null else existingGroups[which - 1].id
                        withContext(Dispatchers.IO) {
                            database.bookDao().getBook(book.id)?.let { entity ->
                                bookRepository.update(entity.copy(groupId = targetGroupId))
                            }
                        }
                    }
                }
                .show()
        }
    }

    private fun enterShelfSelectionMode() {
        if (!shelfSelectionMode) {
            shelfSelectionMode = true
            updateShelfSelectionButtons()
        }
    }

    private fun exitShelfSelectionMode() {
        shelfSelectionMode = false
        selectedShelfBookIds.clear()
        selectedShelfGroupIds.clear()
        updateShelfModeButton()
        moreButton.text = "\u22ee"
        updateUI()
    }

    private fun toggleShelfBookSelection(bookId: Long) {
        if (!shelfSelectionMode) enterShelfSelectionMode()
        if (!selectedShelfBookIds.add(bookId)) selectedShelfBookIds.remove(bookId)
        updateShelfSelectionButtons()
        updateUI()
    }

    private fun toggleShelfGroupSelection(groupId: Long) {
        if (!shelfSelectionMode) enterShelfSelectionMode()
        if (!selectedShelfGroupIds.add(groupId)) selectedShelfGroupIds.remove(groupId)
        updateShelfSelectionButtons()
        updateUI()
    }

    private fun updateShelfSelectionButtons() {
        if (!shelfSelectionMode) return
        val bookCount = selectedShelfBookIds.size
        val groupCount = selectedShelfGroupIds.size
        editButton.text = when {
            groupCount >= 2 && bookCount == 0 -> "删除"
            groupCount == 1 && bookCount == 0 -> "操作"
            bookCount > 0 -> "操作"
            else -> "操作"
        }
        moreButton.text = "×"
        moreButton.contentDescription = "退出选择"
    }

    private fun handleShelfSelectionPrimaryAction() {
        val bookCount = selectedShelfBookIds.size
        val groupCount = selectedShelfGroupIds.size
        when {
            groupCount == 1 && bookCount == 0 -> {
                val groupId = selectedShelfGroupIds.first()
                val group = groups.firstOrNull { it.id == groupId } ?: return
                val groupBooks = books.filter { it.groupId == groupId }
                exitShelfSelectionMode()
                showGroupActions(group, groupBooks)
            }
            groupCount >= 2 && bookCount == 0 -> confirmDeleteSelectedGroups()
            bookCount > 0 && groupCount == 0 -> showShelfBookSelectionActions()
            bookCount + groupCount > 0 -> showMixedShelfSelectionActions()
            else -> Toast.makeText(this, "请先选择书籍或分组", Toast.LENGTH_SHORT).show()
        }
    }


    private fun showShelfBookSelectionActions() {
        val selectedBooks = books.filter { it.id in selectedShelfBookIds }
        if (selectedBooks.isEmpty()) return
        val single = selectedBooks.singleOrNull()
        val canCreateGroup = !showingHistory && selectedGroupId == null &&
            selectedBooks.size > 1 && selectedBooks.all { it.groupId == null }
        val actions = if (single != null) {
            listOf("重命名", "移动到其他分组", "删除")
        } else if (canCreateGroup) {
            listOf("合并到新分组", "移动到其他分组", "删除")
        } else {
            listOf("移动到其他分组", "删除")
        }
        AlertDialog.Builder(this)
            .setTitle("已选择 ${selectedBooks.size} 本")
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "重命名" -> single?.let {
                        exitShelfSelectionMode()
                        showRenameBookDialog(it)
                    }
                    "移动到其他分组" -> showMoveSelectedShelfBooksToGroup()
                    "合并到新分组" -> showMergeShelfBooksDialog(selectedBooks.map { it.id }.toSet())
                    "删除" -> confirmDeleteShelfSelection()
                }
            }
            .show()
    }

    private fun showMergeShelfBooksDialog(bookIds: Set<Long>) {
        val input = EditText(this).apply {
            hint = "分组名称"
            setSingleLine(true)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("合并到新分组")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("创建并移入", null)
            .create()
        dialog.setOnShowListener {
            val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            confirm.setOnClickListener {
                val groupName = input.text.toString().trim()
                if (groupName.isEmpty()) {
                    input.error = "分组名称不能为空"
                    return@setOnClickListener
                }
                confirm.isEnabled = false
                cancel.isEnabled = false
                dialog.setCancelable(false)
                lifecycleScope.launch {
                    try {
                        BookGroupRepository.groupUngroupedBooks(database, bookIds, groupName)
                        dialog.dismiss()
                        exitShelfSelectionMode()
                        Toast.makeText(this@MainActivity, "已将 ${bookIds.size} 本书移入「$groupName」", Toast.LENGTH_SHORT).show()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        input.error = error.message ?: "创建分组失败"
                    } finally {
                        confirm.isEnabled = true
                        cancel.isEnabled = true
                        dialog.setCancelable(true)
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showMixedShelfSelectionActions() {
        val actions = arrayOf("取消选择分组", "取消选择书籍", "删除书架")
        AlertDialog.Builder(this)
            .setTitle("批量操作")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> { selectedShelfGroupIds.clear(); updateShelfSelectionButtons(); updateUI() }
                    1 -> { selectedShelfBookIds.clear(); updateShelfSelectionButtons(); updateUI() }
                    2 -> confirmDeleteShelfSelection()
                }
            }
            .show()
    }

    private fun showMoveSelectedShelfBooksToGroup() {
        if (selectedShelfBookIds.isEmpty()) return
        lifecycleScope.launch {
            val existingGroups = withContext(Dispatchers.IO) { bookGroupRepository.getAllGroups().first() }
            val labels = (listOf("未分组") + existingGroups.map { it.displayName.ifBlank { it.name } }).toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("移入分组")
                .setItems(labels) { _, which ->
                    val targetGroupId = if (which == 0) null else existingGroups[which - 1].id
                    moveSelectedShelfBooksToGroup(targetGroupId)
                }
                .show()
        }
    }

    private fun moveSelectedShelfBooksToGroup(targetGroupId: Long?) {
        val ids = selectedShelfBookIds.toList()
        if (ids.isEmpty()) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                ids.forEach { id ->
                    bookRepository.getBook(id)?.let { entity ->
                        bookRepository.update(entity.copy(groupId = targetGroupId))
                    }
                }
            }
            Toast.makeText(this@MainActivity, "已移动 ${ids.size} 本书", Toast.LENGTH_SHORT).show()
            exitShelfSelectionMode()
        }
    }


    private fun confirmDeleteSelectedGroups() {
        val selectedGroups = groups.filter { it.id in selectedShelfGroupIds }
        if (selectedGroups.size < 2) return
        confirmDeleteGroupsChoice(selectedGroups) {
            exitShelfSelectionMode()
        }
    }


    private fun confirmDeleteShelfSelection() {
        val total = selectedShelfBookIds.size + selectedShelfGroupIds.size
        if (total == 0) {
            Toast.makeText(this, "请先选择书籍或分组", Toast.LENGTH_SHORT).show()
            return
        }
        if (selectedShelfGroupIds.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("删除书架项目")
                .setMessage(
                    "所选分组只会从书架删除，组内书籍回到未分组；" +
                        "所选书籍只会从书架移除。不会删除任何本地文件。"
                )
                .setNegativeButton("取消", null)
                .setPositiveButton("删除书架") { _, _ -> deleteShelfSelection(deleteLocalFiles = false) }
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除 ${selectedShelfBookIds.size} 本书")
            .setMessage("请选择删除方式。")
            .setNegativeButton("取消", null)
            .setNeutralButton("只删除书架") { _, _ -> deleteShelfSelection(deleteLocalFiles = false) }
            .setPositiveButton("删除书籍及本地") { _, _ -> deleteShelfSelection(deleteLocalFiles = true) }
            .show()
    }


    private fun deleteShelfSelection(deleteLocalFiles: Boolean) {
        val bookIds = selectedShelfBookIds.toList()
        val groupIds = selectedShelfGroupIds.toList()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    var localDeleted = 0
                    var localFailed = 0
                    database.withTransaction {
                        bookIds.forEach { id ->
                            val entity = database.bookDao().getBook(id)
                            if (deleteLocalFiles && entity != null) {
                                if (BookFileActions.deleteBookFile(this@MainActivity, entity)) localDeleted++ else localFailed++
                            }
                            database.bookmarkDao().deleteByBookId(id)
                            database.readProgressDao().deleteByBookId(id)
                            database.bookDao().deleteById(id)
                        }
                        groupIds.forEach { groupId ->
                            database.bookDao().clearGroup(groupId)
                            database.bookGroupDao().deleteById(groupId)
                        }
                    }
                    localDeleted to localFailed
                }
            }
            result.onSuccess { (localDeleted, localFailed) ->
                val message = when {
                    deleteLocalFiles -> "已删除书架记录；本地文件成功 $localDeleted 个，失败 $localFailed 个"
                    groupIds.isNotEmpty() && bookIds.isNotEmpty() -> "已删除所选书架项目；分组内书籍已回归书架"
                    groupIds.isNotEmpty() -> "已删除所选分组；组内书籍已回归书架"
                    else -> "已从书架删除所选书籍"
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                exitShelfSelectionMode()
            }.onFailure { error ->
                Toast.makeText(this@MainActivity, "删除失败：${error.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmDeleteBook(book: ShelfBookItem, deleteLocalFile: Boolean = false) {
        AlertDialog.Builder(this)
            .setTitle(if (deleteLocalFile) "\u5220\u9664\u4e66\u67b6\u53ca\u672c\u5730\u6587\u4ef6" else "\u53ea\u5220\u9664\u4e66\u67b6")
            .setMessage(if (deleteLocalFile) "\u5c06\u5220\u9664\u300a${book.title}\u300b\u7684\u4e66\u67b6\u8bb0\u5f55\u548c\u672c\u5730\u6587\u4ef6\uff0c\u6b64\u64cd\u4f5c\u4e0d\u53ef\u64a4\u9500\u3002" else "\u53ea\u4ece\u4e66\u67b6\u79fb\u9664\u300a${book.title}\u300b\uff0c\u4e0d\u5220\u9664\u539f\u6587\u4ef6\u3002")
            .setNegativeButton("\u53d6\u6d88", null)
            .setPositiveButton("\u5220\u9664") { _, _ ->
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            database.withTransaction {
                                val entity = database.bookDao().getBook(book.id)
                                if (deleteLocalFile && entity != null) BookFileActions.deleteBookFile(this@MainActivity, entity)
                                database.bookmarkDao().deleteByBookId(book.id)
                                database.readProgressDao().deleteByBookId(book.id)
                                database.bookDao().deleteById(book.id)
                            }
                        }
                    }
                    result.onSuccess { Toast.makeText(this@MainActivity, "\u5df2\u5220\u9664", Toast.LENGTH_SHORT).show() }
                        .onFailure { error -> Toast.makeText(this@MainActivity, "\u5220\u9664\u5931\u8d25\uff1a${error.message ?: "\u672a\u77e5\u9519\u8bef"}", Toast.LENGTH_LONG).show() }
                }
            }
            .show()
    }
    private fun showShelfSearch() {
        selectedGroupId = null
        showingHistory = false

        val input = EditText(this).apply {
            hint = "搜索书名或分组"
            setText(shelfSearchQuery)
            selectAll()
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val searchAction = TextView(this).apply {
            text = "搜索"
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(dp(16), 0, dp(16), 0)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Color.rgb(74, 126, 172))
            }
        }
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, dp(52), 1f))
            addView(searchAction, LinearLayout.LayoutParams(dp(76), dp(44)).apply {
                marginStart = dp(8)
            })
        }
        val resultsView = ListView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            addView(searchRow)
            addView(resultsView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(420)))
        }
        var currentResults = emptyList<ShelfBookItem>()

        fun groupNameFor(book: ShelfBookItem): String {
            return book.groupId?.let { id ->
                groups.firstOrNull { it.id == id }?.let { group ->
                    group.displayName.ifBlank { group.name }
                }
            } ?: "未分组"
        }

        fun renderResults(query: String) {
            currentResults = if (query.isBlank()) {
                books.sortedByDescending(::activityTime)
            } else {
                books.filter { book ->
                    book.title.contains(query, ignoreCase = true) ||
                        groupNameFor(book).contains(query, ignoreCase = true)
                }.sortedByDescending(::activityTime)
            }
            val labels = if (currentResults.isEmpty()) {
                listOf("没有匹配的书籍")
            } else {
                currentResults.map { book ->
                    "${book.title}\n${groupNameFor(book)} · ${book.format} · 已读 ${book.progressPercent()}%"
                }
            }
            resultsView.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    return super.getView(position, convertView, parent).also { view ->
                        (view as? TextView)?.apply {
                            maxLines = 2
                            textSize = 15f
                        }
                    }
                }
            }
            resultsView.setOnItemClickListener { _, _, which, _ ->
                currentResults.getOrNull(which)?.let { openBook(it.id) }
            }
        }

        fun executeSearch(): Boolean {
            shelfSearchQuery = input.text.toString().trim()
            selectedGroupId = null
            showingHistory = false
            renderResults(shelfSearchQuery)
            return true
        }

        renderResults(shelfSearchQuery)
        searchAction.setOnClickListener { executeSearch() }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)
            ) executeSearch() else false
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("搜索书架")
            .setView(container)
            .setNeutralButton("清除", null)
            .setNegativeButton("关闭", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                shelfSearchQuery = ""
                input.setText("")
                renderResults("")
            }
        }
        dialog.setOnDismissListener {
            shelfSearchQuery = ""
            selectedGroupId = null
            showingHistory = false
            updateUI()
        }
        dialog.show()
    }

    private fun showSettings() {
        val modes = arrayOf("跟随系统", "浅色模式", "深色模式")
        val values = arrayOf(AppTheme.MODE_SYSTEM, AppTheme.MODE_LIGHT, AppTheme.MODE_DARK)
        val checkedIndex = values.indexOf(AppTheme.currentMode(this)).takeIf { it >= 0 } ?: 0

        AlertDialog.Builder(this)
            .setTitle("设置")
            .setSingleChoiceItems(modes, checkedIndex) { dialog, which ->
                AppTheme.setMode(this, values[which])
                dialog.dismiss()
                recreate()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showDataExportOptions() {
        AlertDialog.Builder(this)
            .setTitle("数据导出")
            .setItems(arrayOf("导出", "同步", "崩溃日志", "操作日志", "日志位置设置")) { _, which ->
                when (which) {
                    0 -> launchDataExport()
                    1 -> syncDataExport()
                    2 -> showCrashHistoryDialog()
                    3 -> OperationLogDialogs.showOperationList(this)
                    4 -> showLogLocationSettings()
                }
            }
            .show()
    }

    private fun showLogLocationSettings() {
        val crashLabel = DiagnosticLogFiles.crashFolderLabel(this)
        val operationLabel = DiagnosticLogFiles.operationFolderLabel(this)
        AlertDialog.Builder(this)
            .setTitle("日志位置设置")
            .setItems(
                arrayOf(
                    "崩溃日志文件夹：$crashLabel",
                    "操作日志文件夹：$operationLabel"
                )
            ) { _, which ->
                when (which) {
                    0 -> crashLogFolderLauncher.launch(null)
                    1 -> operationLogFolderLauncher.launch(null)
                }
            }
            .show()
    }

    private fun persistTreePermission(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    private fun launchDataExport() {
        val stamp = java.text.SimpleDateFormat(
            "yyyyMMdd_HHmmss",
            java.util.Locale.getDefault()
        ).format(java.util.Date())
        exportDataLauncher.launch("简阅数据备份_${stamp}.json")
    }

    private fun syncDataExport() {
        val savedUri = getSharedPreferences(BACKUP_PREFS, MODE_PRIVATE)
            .getString(BACKUP_URI_KEY, null)
        if (savedUri.isNullOrBlank()) {
            Toast.makeText(this, "尚未选择过导出文件，请先执行一次导出", Toast.LENGTH_SHORT).show()
            launchDataExport()
            return
        }
        exportReaderData(Uri.parse(savedUri), isSync = true)
    }

    private fun rememberBackupLocation(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        getSharedPreferences(BACKUP_PREFS, MODE_PRIVATE)
            .edit()
            .putString(BACKUP_URI_KEY, uri.toString())
            .apply()
    }

    private fun exportReaderData(targetUri: Uri, isSync: Boolean = false) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val root = org.json.JSONObject()
                    val manifest = org.json.JSONObject()
                    val relationships = org.json.JSONObject()
                    val tablesJson = org.json.JSONObject()
                    val databaseHandle = database.openHelper.readableDatabase

                    manifest.put("format", "SimpleReaderBackup")
                    manifest.put("schemaVersion", BACKUP_SCHEMA_VERSION)
                    manifest.put("minimumCompatibleSchemaVersion", 1)
                    manifest.put("appPackage", packageName)
                    manifest.put("databaseVersion", 3)
                    manifest.put("exportedAtEpochMillis", System.currentTimeMillis())
                    manifest.put("encoding", "UTF-8")
                    manifest.put(
                        "includedData",
                        org.json.JSONArray(listOf("books", "book_groups", "bookmarks", "read_progress", "structured_cache", "reader_page_cache"))
                    )

                    relationships.put("books.groupId", "book_groups.id")
                    relationships.put("bookmarks.bookId", "books.id")
                    relationships.put("read_progress.bookId", "books.id")
                    relationships.put(
                        "bookLocationFields",
                        org.json.JSONArray(
                            listOf(
                                "books.filePath",
                                "books.sourceTreeUri",
                                "books.relativePath",
                                "books.fileName",
                                "books.format"
                            )
                        )
                    )

                    listOf("book_groups", "books", "bookmarks", "read_progress").forEach { table ->
                        val rows = org.json.JSONArray()
                        databaseHandle.query("SELECT * FROM $table").use { cursor ->
                            while (cursor.moveToNext()) {
                                val row = org.json.JSONObject()
                                for (columnIndex in 0 until cursor.columnCount) {
                                    val value: Any = when (cursor.getType(columnIndex)) {
                                        android.database.Cursor.FIELD_TYPE_NULL -> org.json.JSONObject.NULL
                                        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(columnIndex)
                                        android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(columnIndex)
                                        android.database.Cursor.FIELD_TYPE_BLOB -> android.util.Base64.encodeToString(
                                            cursor.getBlob(columnIndex),
                                            android.util.Base64.NO_WRAP
                                        )
                                        else -> cursor.getString(columnIndex)
                                    }
                                    row.put(cursor.getColumnName(columnIndex), value)
                                }
                                rows.put(row)
                            }
                        }
                        tablesJson.put(table, rows)
                    }

                    val structuredCache = StructuredBookCache.exportAll(this@MainActivity)
                    val pageCache = PageCacheStore.exportAll(this@MainActivity)
                    root.put("manifest", manifest)
                    root.put("relationships", relationships)
                    root.put("tables", tablesJson)
                    root.put("structuredCache", structuredCache)
                    root.put("pageCache", pageCache)

                    val output = contentResolver.openOutputStream(targetUri, "wt")
                        ?: error("无法打开所选保存位置")
                    output.bufferedWriter(Charsets.UTF_8).use { writer ->
                        writer.write(root.toString(2))
                    }

                    val bookCount = tablesJson.getJSONArray("books").length()
                    val groupCount = tablesJson.getJSONArray("book_groups").length()
                    val bookmarkCount = tablesJson.getJSONArray("bookmarks").length()
                    val progressCount = tablesJson.getJSONArray("read_progress").length()
                    val cacheCount = structuredCache.length()
                    val pageCacheCount = pageCache.length()
                    val action = if (isSync) "同步" else "导出"
                    "${action}完成：书籍 $bookCount 本、分组 $groupCount 个、书签 $bookmarkCount 条、阅读进度 $progressCount 条、可读缓存 $cacheCount 本、章节/分页缓存 $pageCacheCount 本"
                }
            }

            result.onSuccess { summary ->
                rememberBackupLocation(targetUri)
                Toast.makeText(this@MainActivity, summary, Toast.LENGTH_LONG).show()
            }.onFailure { error ->
                if (isSync) {
                    getSharedPreferences(BACKUP_PREFS, MODE_PRIVATE)
                        .edit()
                        .remove(BACKUP_URI_KEY)
                        .apply()
                }
                Toast.makeText(
                    this@MainActivity,
                    "数据${if (isSync) "同步" else "导出"}失败：${error.message ?: "未知错误"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun prepareBackupRestore(sourceUri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = contentResolver.openInputStream(sourceUri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?: error("无法读取所选备份文件")
                    SimpleReaderBackupDecoder.decode(text)
                }
            }
            result.onSuccess { backup ->
                restoreBackupFromSavedLocations(backup)
            }.onFailure { error ->
                pendingBackup = null
                Toast.makeText(
                    this@MainActivity,
                    "备份识别失败：${error.message ?: "未知错误"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun restoreBackupFromSavedLocations(
        backup: SimpleReaderBackupDecoder.DecodedBackup
    ) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    SimpleReaderBackupRestorer(
                        context = this@MainActivity,
                        database = database
                    ).restore(
                        backup = backup,
                        scannedFiles = emptyList()
                    )
                }
            }
            result.onSuccess { summary ->
                pendingBackup = null
                selectedGroupId = null
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("旧备份恢复完成")
                    .setMessage(summary.message())
                    .setPositiveButton("确定", null)
                    .show()
            }.onFailure { error ->
                pendingBackup = null
                Toast.makeText(
                    this@MainActivity,
                    "恢复失败，数据库未完成写入：${error.message ?: "未知错误"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun restoreBackupFromRoot(
        backup: SimpleReaderBackupDecoder.DecodedBackup,
        root: DocumentFile,
        sourceTreeUri: String,
        permissionStatus: PermissionStatus
    ) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val scannedFiles = LocalLibraryScanner(FOLDER_IMPORT_LIMIT).scan(
                        root = root,
                        sourceTreeUri = sourceTreeUri,
                        permissionStatus = permissionStatus
                    )
                    SimpleReaderBackupRestorer(
                        context = this@MainActivity,
                        database = database
                    ).restore(
                        backup = backup,
                        scannedFiles = scannedFiles
                    )
                }
            }
            result.onSuccess { summary ->
                selectedGroupId = null
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("旧备份恢复完成")
                    .setMessage(summary.message())
                    .setPositiveButton("确定", null)
                    .show()
            }.onFailure { error ->
                Toast.makeText(
                    this@MainActivity,
                    "恢复失败，数据库未完成写入：${error.message ?: "未知错误"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showImportOptions() {
        AlertDialog.Builder(this)
            .setTitle("导入与恢复")
            .setItems(
                arrayOf(
                    "选择按文件夹导入",
                    "选择单个或多个文件",
                    "从旧备份恢复（自动按备份位置）"
                )
            ) { _, which ->
                when (which) {
                    0 -> openFolderLauncher.launch(null)
                    1 -> openFilesLauncher.launch(
                        arrayOf(
                            "text/plain",
                            "application/epub+zip",
                            "application/vnd.ms-htmlhelp",
                            "application/x-chm",
                            "application/octet-stream"
                        )
                    )
                    2 -> importDataLauncher.launch(
                        arrayOf("application/json", "text/json", "application/octet-stream")
                    )
                }
            }
            .show()
    }

    private fun persistReadPermission(uri: Uri): PermissionStatus {
        return try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            PermissionStatus.PERSISTED
        } catch (_: SecurityException) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                Toast.makeText(this, "已保存读取权限；如需重命名本地文件，请重新按文件夹导入以授权写入", Toast.LENGTH_LONG).show()
                PermissionStatus.PERSISTED
            } catch (_: SecurityException) {
                Toast.makeText(this, "该来源无法持久授权，重启后可能需要重新选择", Toast.LENGTH_SHORT).show()
                PermissionStatus.SESSION_ONLY
            }
        }
    }

    private fun scanAndImportFolder(
        root: DocumentFile,
        sourceTreeUri: String,
        permissionStatus: PermissionStatus
    ) {
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                val result = mutableListOf<ImportCandidate>()
                collectFolderCandidates(
                    folder = root,
                    sourceTreeUri = sourceTreeUri,
                    relativePath = root.name ?: "未命名文件夹",
                    permissionStatus = permissionStatus,
                    candidates = result
                )
                result
            }
            showFolderImportMode(candidates)
        }
    }

    private suspend fun collectFolderCandidates(
        folder: DocumentFile,
        sourceTreeUri: String,
        relativePath: String,
        permissionStatus: PermissionStatus,
        candidates: MutableList<ImportCandidate>
    ) {
        if (candidates.size >= FOLDER_IMPORT_LIMIT) return
        folder.listFiles().forEach { file ->
            if (candidates.size >= FOLDER_IMPORT_LIMIT) return@forEach
            if (file.isDirectory) {
                val childName = file.name ?: return@forEach
                collectFolderCandidates(
                    folder = file,
                    sourceTreeUri = sourceTreeUri,
                    relativePath = joinPath(relativePath, childName),
                    permissionStatus = permissionStatus,
                    candidates = candidates
                )
            } else if (file.isSupportedBook()) {
                candidates += buildCandidate(
                    file = file,
                    sourceTreeUri = sourceTreeUri,
                    relativeParentPath = relativePath,
                    permissionStatus = permissionStatus
                )
            }
        }
    }

    private fun importSelectedFiles(permissionByUri: Map<Uri, PermissionStatus>) {
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                permissionByUri.mapNotNull { (uri, permissionStatus) ->
                    DocumentFile.fromSingleUri(this@MainActivity, uri)
                        ?.takeIf { it.isSupportedBook() }
                        ?.let { file ->
                            buildCandidate(
                                file = file,
                                sourceTreeUri = null,
                                relativeParentPath = null,
                                permissionStatus = permissionStatus
                            ).copy(
                                suggestedGroupKey = null,
                                suggestedGroupName = null,
                                suggestedGroupRelativePath = null
                            )
                        }
                }
            }
            showImportPreview(
                candidates = candidates,
                options = ImportPlanOptions(targetGroupMode = TargetGroupMode.UNGROUPED),
                selected = candidates.map { it.selected }.toBooleanArray()
            )
        }
    }

    private fun showFolderImportMode(
        candidates: List<ImportCandidate>,
        selected: BooleanArray = candidates.map { it.selected }.toBooleanArray(),
        baseOptions: ImportPlanOptions = ImportPlanOptions()
    ) {
        if (candidates.isEmpty()) {
            Toast.makeText(this, "未发现可导入的 TXT 或 EPUB 文件", Toast.LENGTH_SHORT).show()
            return
        }

        val levels = FolderGrouping.levelPreviews(candidates)
        val limitText = if (candidates.size >= FOLDER_IMPORT_LIMIT) {
            "，已达到单次上限 $FOLDER_IMPORT_LIMIT 本"
        } else {
            ""
        }
        val levelItems = levels.map { level ->
            val addedText = if (level.depth == 1) {
                "${level.groupCount} 个分组"
            } else {
                "${level.groupCount} 个分组，比上一层新增 ${level.additionalGroupCount} 个"
            }
            "按 ${level.depth} 层文件夹分组（$addedText）"
        }
        val items = (levelItems + "不分组导入").toTypedArray()
        var selectedIndex = 0

        val dialog = AlertDialog.Builder(this)
            .setTitle(
                "选择分组层级 · ${candidates.size} 本$limitText · 最深 ${levels.last().depth} 层"
            )
            .setSingleChoiceItems(items, selectedIndex) { _, which ->
                selectedIndex = which
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("下一步", null)
            .create()

        dialog.setOnShowListener {
            dialog.listView.apply {
                isVerticalScrollBarEnabled = true
                isScrollbarFadingEnabled = false
                scrollBarStyle = android.view.View.SCROLLBARS_INSIDE_INSET
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                dialog.dismiss()
                if (selectedIndex == levels.size) {
                    showImportPreview(
                        candidates,
                        baseOptions.copy(
                            targetGroupMode = TargetGroupMode.UNGROUPED,
                            targetGroupId = null,
                            targetGroupName = null
                        ),
                        selected
                    )
                } else {
                    showFolderGroupingPreview(
                        candidates = candidates,
                        depth = levels[selectedIndex].depth,
                        selected = selected,
                        baseOptions = baseOptions
                    )
                }
            }
        }
        dialog.show()
    }

    private fun showFolderGroupingPreview(
        candidates: List<ImportCandidate>,
        depth: Int,
        selected: BooleanArray,
        baseOptions: ImportPlanOptions
    ) {
        val groupedCandidates = FolderGrouping.applyDepth(candidates, depth)
        val groups = FolderGrouping.groupPreviews(candidates, depth)
        val previewText = buildString {
            groups.take(GROUP_PREVIEW_LIMIT).forEachIndexed { index, group ->
                append(index + 1)
                append(". ")
                append(group.name)
                append("（")
                append(group.bookCount)
                append(" 本）\n")
            }
            if (groups.size > GROUP_PREVIEW_LIMIT) {
                append("……另有 ")
                append(groups.size - GROUP_PREVIEW_LIMIT)
                append(" 个分组未在此处展开")
            }
        }
        val previewView = TextView(this).apply {
            text = previewText
            textSize = 15f
            setTextColor(Color.rgb(40, 40, 40))
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }

        AlertDialog.Builder(this)
            .setTitle("${depth} 层分组预览（${groups.size} 个分组）")
            .setView(FastScrollView(this).apply { addView(previewView) })
            .setNegativeButton("返回选择层级") { _, _ ->
                showFolderImportMode(candidates, selected, baseOptions)
            }
            .setNeutralButton("不分组") { _, _ ->
                showImportPreview(
                    candidates,
                    baseOptions.copy(
                        targetGroupMode = TargetGroupMode.UNGROUPED,
                        targetGroupId = null,
                        targetGroupName = null
                    ),
                    selected
                )
            }
            .setPositiveButton("使用此层级") { _, _ ->
                showImportPreview(
                    groupedCandidates,
                    baseOptions.copy(
                        targetGroupMode = TargetGroupMode.SUGGESTED,
                        targetGroupId = null,
                        targetGroupName = null
                    ),
                    selected
                )
            }
            .show()
    }

    private fun showImportPreview(
        candidates: List<ImportCandidate>,
        options: ImportPlanOptions,
        selected: BooleanArray
    ) {
        if (candidates.isEmpty()) {
            Toast.makeText(this, "未发现可导入的 TXT 或 EPUB 文件", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = candidates.map { candidate ->
            val duplicate = when (candidate.duplicateStatus) {
                DuplicateStatus.NEW -> "新文件"
                DuplicateStatus.SAME_URI -> "重复 URI"
                DuplicateStatus.POSSIBLE_DUPLICATE -> "可能重复"
                DuplicateStatus.INVALID -> "无效"
            }
            val group = when (options.targetGroupMode) {
                TargetGroupMode.UNGROUPED -> "未分组"
                TargetGroupMode.EXISTING,
                TargetGroupMode.NEW -> options.targetGroupName ?: "未分组"
                TargetGroupMode.SUGGESTED -> candidate.suggestedGroupName ?: "未分组"
            }
            "${candidate.displayName} · ${candidate.format} · $group · $duplicate"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("导入预览（${candidates.size} 本）")
            .setMultiChoiceItems(labels, selected) { _, which, isChecked ->
                selected[which] = isChecked
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("全选 / 设置", null)
            .setPositiveButton("开始导入") { _, _ ->
                val plan = candidates.mapIndexed { index, candidate ->
                    candidate.copy(selected = selected[index])
                }
                lifecycleScope.launch {
                    val summary = withContext(Dispatchers.IO) {
                        importCandidates(plan, options)
                    }
                    showImportSummary(summary)
                }
            }
            .create()
            .also { dialog ->
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        showImportQuickActions(candidates, options, selected)
                        dialog.dismiss()
                    }
                }
            }
            .show()
    }

    private fun showImportQuickActions(
        candidates: List<ImportCandidate>,
        options: ImportPlanOptions,
        selected: BooleanArray
    ) {
        val actions = arrayOf("全选", "取消全选", "选择文件夹层级", "不分组导入", "指定分组", "重复文件处理")
        AlertDialog.Builder(this)
            .setTitle("导入设置")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showImportPreview(candidates, options, BooleanArray(candidates.size) { true })
                    1 -> showImportPreview(candidates, options, BooleanArray(candidates.size) { false })
                    2 -> showFolderImportMode(candidates, selected, options)
                    3 -> showImportPreview(
                        candidates,
                        options.copy(targetGroupMode = TargetGroupMode.UNGROUPED, targetGroupId = null, targetGroupName = null),
                        selected
                    )
                    4 -> showTargetGroupOptions(candidates, options, selected)
                    5 -> showDuplicateStrategyOptions(candidates, options, selected)
                }
            }
            .show()
    }

    private fun showTargetGroupOptions(
        candidates: List<ImportCandidate>,
        options: ImportPlanOptions,
        selected: BooleanArray
    ) {
        lifecycleScope.launch {
            val existingGroups = withContext(Dispatchers.IO) {
                bookGroupRepository.getAllGroups().first()
            }
            val fixedOptions = listOf("新建分组")
            val groupLabels = existingGroups.map { "已有分组：${it.displayName.ifBlank { it.name }}" }
            val items = (fixedOptions + groupLabels).toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("指定分组")
                .setItems(items) { _, which ->
                    if (which == 0) {
                        promptNewGroupName(candidates, options, selected)
                    } else {
                        val group = existingGroups[which - fixedOptions.size]
                        showImportPreview(
                            candidates,
                            options.copy(
                                targetGroupMode = TargetGroupMode.EXISTING,
                                targetGroupId = group.id,
                                targetGroupName = group.displayName.ifBlank { group.name }
                            ),
                            selected
                        )
                    }
                }
                .show()
        }
    }

    private fun promptNewGroupName(
        candidates: List<ImportCandidate>,
        options: ImportPlanOptions,
        selected: BooleanArray
    ) {
        val input = EditText(this).apply {
            hint = "分组名称"
        }
        AlertDialog.Builder(this)
            .setTitle("新建分组")
            .setView(input)
            .setNegativeButton("取消") { _, _ ->
                showImportPreview(candidates, options, selected)
            }
            .setPositiveButton("确定") { _, _ ->
                val name = input.text.toString().trim().ifBlank { "新分组" }
                showImportPreview(
                    candidates,
                    options.copy(
                        targetGroupMode = TargetGroupMode.NEW,
                        targetGroupId = null,
                        targetGroupName = name
                    ),
                    selected
                )
            }
            .show()
    }

    private fun showDuplicateStrategyOptions(
        candidates: List<ImportCandidate>,
        options: ImportPlanOptions,
        selected: BooleanArray
    ) {
        val items = arrayOf("跳过重复", "更新已有记录", "保留两份（仅不同 URI）")
        AlertDialog.Builder(this)
            .setTitle("重复文件处理")
            .setItems(items) { _, which ->
                val strategy = when (which) {
                    1 -> DuplicateStrategy.UPDATE_EXISTING
                    2 -> DuplicateStrategy.KEEP_BOTH
                    else -> DuplicateStrategy.SKIP
                }
                showImportPreview(candidates, options.copy(duplicateStrategy = strategy), selected)
            }
            .show()
    }

    private suspend fun buildCandidate(
        file: DocumentFile,
        sourceTreeUri: String?,
        relativeParentPath: String?,
        permissionStatus: PermissionStatus
    ): ImportCandidate {
        val uri = file.uri.toString()
        val format = file.bookFormat()
        val displayName = file.name ?: "未命名书籍"
        val size = file.length().takeIf { it >= 0L }
        val existingByUri = if (format == null) null else bookRepository.getByFilePath(uri)
        val existingByIdentity = if (format == null || existingByUri != null) {
            null
        } else {
            bookRepository.findDuplicate(
                filePath = uri,
                sourceTreeUri = sourceTreeUri,
                relativePath = relativeParentPath,
                fileName = displayName,
                fileSize = size
            )
        }
        val duplicateStatus = when {
            format == null -> DuplicateStatus.INVALID
            existingByUri != null -> DuplicateStatus.SAME_URI
            existingByIdentity != null -> DuplicateStatus.POSSIBLE_DUPLICATE
            else -> DuplicateStatus.NEW
        }
        val groupName = relativeParentPath?.substringAfterLast("/")?.ifBlank { null }
        val groupKey = sourceTreeUri?.let { "$it|${relativeParentPath.orEmpty()}" }
        return ImportCandidate(
            uri = uri,
            displayName = displayName,
            format = format ?: "",
            sourceTreeUri = sourceTreeUri,
            relativeParentPath = relativeParentPath,
            suggestedGroupKey = groupKey,
            suggestedGroupName = groupName,
            size = size,
            lastModified = file.lastModified().takeIf { it > 0L },
            duplicateStatus = duplicateStatus,
            permissionStatus = permissionStatus,
            selected = duplicateStatus == DuplicateStatus.NEW
        )
    }

    private suspend fun importCandidates(
        candidates: List<ImportCandidate>,
        options: ImportPlanOptions
    ): ImportSummary {
        var imported = 0
        var updated = 0
        var skippedDuplicate = 0
        var notSelected = 0
        var invalid = 0
        var failed = 0

        for (candidate in candidates) {
            if (!candidate.selected) {
                notSelected++
                continue
            }
            if (candidate.duplicateStatus == DuplicateStatus.INVALID) {
                invalid++
                continue
            }
            if (candidate.duplicateStatus != DuplicateStatus.NEW && options.duplicateStrategy == DuplicateStrategy.SKIP) {
                skippedDuplicate++
                continue
            }

            val configuredCandidate = applyImportOptions(candidate, options)
            val result = runCatching {
                importCandidate(configuredCandidate, options)
            }.getOrElse { throwable ->
                ImportItemResult.Failed(throwable.message ?: "未知错误")
            }

            when (result) {
                is ImportItemResult.Inserted -> imported++
                is ImportItemResult.Updated -> updated++
                is ImportItemResult.Skipped -> skippedDuplicate++
                is ImportItemResult.Failed -> failed++
            }
        }

        return ImportSummary(
            found = candidates.size,
            imported = imported,
            updated = updated,
            skippedDuplicate = skippedDuplicate,
            notSelected = notSelected,
            invalid = invalid,
            failed = failed
        )
    }

    private fun applyImportOptions(
        candidate: ImportCandidate,
        options: ImportPlanOptions
    ): ImportCandidate {
        return when (options.targetGroupMode) {
            TargetGroupMode.SUGGESTED -> candidate
            TargetGroupMode.UNGROUPED -> candidate.copy(
                suggestedGroupKey = null,
                suggestedGroupName = null,
                suggestedGroupRelativePath = null
            )
            TargetGroupMode.EXISTING -> candidate.copy(
                suggestedGroupKey = options.targetGroupId?.let { "existing:$it" },
                suggestedGroupName = options.targetGroupName,
                suggestedGroupRelativePath = null
            )
            TargetGroupMode.NEW -> candidate.copy(
                suggestedGroupKey = options.targetGroupName?.let { "manual:$it" },
                suggestedGroupName = options.targetGroupName,
                suggestedGroupRelativePath = null
            )
        }
    }

    private suspend fun importCandidate(
        candidate: ImportCandidate,
        options: ImportPlanOptions
    ): ImportItemResult {
        val existing = bookRepository.findDuplicate(
            filePath = candidate.uri,
            sourceTreeUri = candidate.sourceTreeUri,
            relativePath = candidate.relativeParentPath,
            fileName = candidate.displayName,
            fileSize = candidate.size
        )
        val resolvedGroupId = resolveGroupId(candidate)

        if (existing != null) {
            when (options.duplicateStrategy) {
                DuplicateStrategy.SKIP -> {
                    val reason = if (existing.filePath == candidate.uri) {
                        "相同文件 URI 已存在"
                    } else {
                        "已存在相同位置或同名同大小书籍"
                    }
                    return ImportItemResult.Skipped(reason)
                }
                DuplicateStrategy.UPDATE_EXISTING -> {
                    val groupIdForUpdate = if (
                        options.targetGroupMode == TargetGroupMode.SUGGESTED &&
                        candidate.suggestedGroupKey == null
                    ) {
                        existing.groupId
                    } else {
                        resolvedGroupId
                    }
                    bookRepository.update(
                        existing.copy(
                            title = candidate.displayName
                                .removeSuffixIgnoreCase(".txt")
                                .removeSuffixIgnoreCase(".epub")
                                .removeSuffixIgnoreCase(".chm"),
                            filePath = candidate.uri,
                            format = candidate.format,
                            groupId = groupIdForUpdate,
                            fileName = candidate.displayName,
                            fileSize = candidate.size,
                            lastModified = candidate.lastModified,
                            sourceTreeUri = candidate.sourceTreeUri ?: existing.sourceTreeUri,
                            relativePath = candidate.relativeParentPath ?: existing.relativePath,
                            fileStatus = fileStatusFor(candidate.permissionStatus)
                        )
                    )
                    return ImportItemResult.Updated(existing.id)
                }
                DuplicateStrategy.KEEP_BOTH -> {
                    if (existing.filePath == candidate.uri) {
                        return ImportItemResult.Skipped("相同文件 URI 不能保留两份")
                    }
                }
            }
        }

        val book = Book(
            title = candidate.displayName
                .removeSuffixIgnoreCase(".txt")
                .removeSuffixIgnoreCase(".epub")
                .removeSuffixIgnoreCase(".chm"),
            filePath = candidate.uri,
            format = candidate.format,
            groupId = resolvedGroupId,
            fileName = candidate.displayName,
            fileSize = candidate.size,
            lastModified = candidate.lastModified,
            sourceTreeUri = candidate.sourceTreeUri,
            relativePath = candidate.relativeParentPath,
            fileStatus = fileStatusFor(candidate.permissionStatus)
        )
        val insertedId = bookRepository.insert(book)
        return if (insertedId != -1L) {
            ImportItemResult.Inserted(insertedId)
        } else {
            ImportItemResult.Skipped("导入写入前再次查重，书籍已存在")
        }
    }

    private suspend fun resolveGroupId(candidate: ImportCandidate): Long? {
        val sourceKey = candidate.suggestedGroupKey ?: return null
        val groupId = if (sourceKey.startsWith("existing:")) {
            sourceKey.removePrefix("existing:").toLongOrNull()
        } else {
            val existingGroup = bookGroupRepository.getGroupBySourceKey(sourceKey)
            existingGroup?.id ?: bookGroupRepository.insertOrGetExistingId(
                BookGroup(
                    name = candidate.suggestedGroupName ?: "未命名分组",
                    displayName = candidate.suggestedGroupName ?: "未命名分组",
                    sourceTreeUri = candidate.sourceTreeUri,
                    relativePath = candidate.suggestedGroupRelativePath,
                    sourceKey = sourceKey
                )
            )
        }
        return groupId?.takeIf { it > 0L }
    }

    private fun fileStatusFor(permissionStatus: PermissionStatus): String {
        return if (permissionStatus == PermissionStatus.PERSISTED) {
            "AVAILABLE"
        } else {
            "SESSION_ONLY"
        }
    }

    private fun showImportSummary(summary: ImportSummary) {
        Toast.makeText(
            this,
            "发现 ${summary.found} 本，导入 ${summary.imported} 本，更新 ${summary.updated} 本，" +
                "未选择 ${summary.notSelected} 本，重复跳过 ${summary.skippedDuplicate} 本，" +
                "无效 ${summary.invalid} 本，失败 ${summary.failed} 本",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun DocumentFile.isSupportedBook(): Boolean {
        return bookFormat() != null
    }

    private fun DocumentFile.bookFormat(): String? {
        val name = name ?: return null
        return when {
            name.endsWith(".txt", ignoreCase = true) -> "TXT"
            name.endsWith(".epub", ignoreCase = true) -> "EPUB"
            else -> null
        }
    }

    private fun activityTime(book: ShelfBookItem): Long {
        return maxOf(book.lastReadTime, book.addTime)
    }

    private fun String.removeSuffixIgnoreCase(suffix: String): String {
        return if (endsWith(suffix, ignoreCase = true)) {
            dropLast(suffix.length)
        } else {
            this
        }
    }

    private fun joinPath(parent: String, child: String): String {
        return if (parent.isBlank()) child else "$parent/$child"
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    companion object {
        private const val SHELF_UI_PREFS = "shelf_ui"
        private const val SHELF_LIST_MODE_KEY = "list_mode"
        private const val BACKUP_SCHEMA_VERSION = 1
        private const val BACKUP_PREFS = "simple_reader_backup"
        private const val BACKUP_URI_KEY = "backup_uri"
        private const val FOLDER_IMPORT_LIMIT = 10_000
        private const val GROUP_PREVIEW_LIMIT = 200
    }
}

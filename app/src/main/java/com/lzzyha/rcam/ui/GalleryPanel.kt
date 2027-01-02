package com.lzzyha.rcam.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.lzzyha.rcam.core.MediaEntry
import com.lzzyha.rcam.node.TrashItem
import com.lzzyha.rcam.service.CameraServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * In-app gallery for the cover panel, replacing the hop into the system gallery app:
 *
 *  - big-cell grid (3 columns) of the whole device gallery (photos + videos via the same
 *    MediaStore source the web album uses; falls back to our own captures when the
 *    media permission is off);
 *  - tap a cell → full-screen viewer, swipe left/right for prev/next, 返回 (or the
 *    back gesture) closes it, 删除 (two-step confirm) moves the shown item into the
 *    recycle bin and shows the next one (closes when the album is empty);
 *  - 选择 → multi-select, 全选, 删除 (two-step confirm, then a live-progress batch that
 *    copies into the recycle bin; rows that refuse to go are reported, never a system
 *    consent dialog — that dialog cannot be tapped on the flipped cover panel);
 *  - long-press a cell → jump straight into select mode with that item checked.
 *
 * Lives inside MainActivity's rotated root, so every coordinate/text follows the same
 * 2x design scale and 180° compensation as the viewfinder chrome.
 */
internal class GalleryPanel(
    private val activity: ComponentActivity,
    private val notice: (String) -> Unit,
) {
    // ---------------------------------------------------------------- state

    private var entries = ArrayList<MediaEntry>()
    private var selected = LinkedHashSet<String>()
    private var selectMode = false
    private var confirmDelete = false
    private var deleting = false
    private var loaded = false
    private var loadJob: Job? = null
    private var loadGeneration = 0

    // grid geometry (raw panel pixels; the cover density is 160 so 1 design dp = 2px)
    private var columns = 3
    private var cellPx = 212
    private var gapPx = 8
    private var sidePad = 14
    private var rowStep = 220
    private var builtRows = 0
    private val builtCells = ArrayList<Cell>()

    // viewer
    private var viewerIndex = -1
    private var viewerGeneration = 0
    private var viewerConfirmDelete = false
    private var viewerDeleting = false
    // Viewer reuse for the recycle bin: the same slice shows trashItems[viewerIndex]
    // with 关闭/恢复 buttons instead of 返回/删除 (user: tapping a bin cell must NOT
    // restore directly; open a preview first).
    private var viewerTrashMode = false
    private var downX = 0f
    private var downY = 0f

    // recycle bin
    private var trashItems = ArrayList<TrashItem>()
    private var trashOpen = false
    private var trashBuiltRows = 0
    private var trashLoadGeneration = 0
    private var confirmClear = false
    private var trashBusy = false
    private var trashDirty = false
    private val trashCells = ArrayList<TrashCell>()

    private val thumbPool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "rcam-gallery-thumb").apply { isDaemon = true }
    }
    private val thumbCache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // ---------------------------------------------------------------- views

    val root: FrameLayout = FrameLayout(activity).apply {
        setBackgroundColor(BG)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        // Eat stray taps so nothing reaches the viewfinder underneath.
        setOnClickListener { }
    }

    private val header: LinearLayout
    private val titleView: TextView
    private val actionsBox: LinearLayout
    private val scroll: ScrollView
    private val rowsBox: LinearLayout
    private val loadingView: TextView
    private val emptyView: TextView

    private val viewer: FrameLayout
    private val imageView: ImageView
    private val videoView: VideoView
    private val viewerCaption: TextView
    private val viewerBack: TextView
    // Created at declaration (not in init) so the reset runnable below may capture it.
    private val viewerDelete: TextView =
        actionButton("删除", UiToken.REC_SOLID, Color.WHITE) { onViewerDeleteTap() }

    private val trashRoot: FrameLayout
    private val trashTitle: TextView
    private val trashActions: LinearLayout
    private val trashScroll: ScrollView
    private val trashRowsBox: LinearLayout
    private val trashEmpty: TextView

    private val confirmReset = Runnable {
        if (confirmDelete) {
            confirmDelete = false
            renderHeader()
        }
    }
    private val confirmClearReset = Runnable {
        if (confirmClear) {
            confirmClear = false
            renderTrashHeader()
        }
    }
    private val viewerConfirmReset = Runnable {
        if (viewerConfirmDelete) {
            viewerConfirmDelete = false
            if (!viewerDeleting) viewerDelete.text = "删除"
        }
    }

    init {
        val headerH = d(32)   // 64px

        titleView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 14f))
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        actionsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(sidePad, 0, sidePad, 0)
            addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(actionsBox, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        root.addView(header, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, headerH, Gravity.TOP,
        ).apply { topMargin = d(4) })

        rowsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(sidePad, d(4), sidePad, d(10))
        }
        scroll = ScrollView(activity).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(rowsBox, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
            setOnScrollChangeListener { _, _, _, _, _ -> ensureVisibleRows() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> ensureVisibleRows() }
        }
        root.addView(scroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ).apply { topMargin = headerH + d(4) })

        loadingView = TextView(activity).apply {
            text = "加载中…"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 13f))
            setTextColor(UiToken.TEXT_LO)
        }
        root.addView(loadingView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))

        emptyView = TextView(activity).apply {
            text = "还没有照片"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 13f))
            setTextColor(UiToken.TEXT_LO)
            visibility = View.GONE
        }
        root.addView(emptyView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))

        // ---- full-screen viewer (slice over the grid) ----
        imageView = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        videoView = VideoView(activity).apply { visibility = View.GONE }
        viewerBack = actionButton("返回", NEUTRAL_BG, Color.WHITE) { closeViewer() }
        viewerCaption = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 12f))
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(d(6), 0, d(6), 0)
        }
        val viewerBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(sidePad, d(4), sidePad, d(4))
            addView(viewerBack, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(viewerCaption, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(viewerDelete, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = d(3) })
        }
        viewer = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            addView(imageView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(videoView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(viewerBar, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP,
            ))
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = ev.x; downY = ev.y; true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (abs(dx) > d(28) && abs(dx) > abs(dy) * 1.5f) {
                            stepViewer(if (dx < 0) 1 else -1)
                        }
                        true
                    }
                    else -> true
                }
            }
        }
        root.addView(viewer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        // ---- recycle bin (full-screen slice over the grid) ----
        trashTitle = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 14f))
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        trashActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val trashHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(sidePad, 0, sidePad, 0)
            addView(trashTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(trashActions, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }
        trashRowsBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(sidePad, d(4), sidePad, d(10))
        }
        trashScroll = ScrollView(activity).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(trashRowsBox, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
            setOnScrollChangeListener { _, _, _, _, _ -> ensureTrashVisibleRows() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> ensureTrashVisibleRows() }
        }
        trashEmpty = TextView(activity).apply {
            text = "回收站是空的"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 13f))
            setTextColor(UiToken.TEXT_LO)
            visibility = View.GONE
        }
        trashRoot = FrameLayout(activity).apply {
            setBackgroundColor(BG)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { }
            addView(trashHeader, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, headerH, Gravity.TOP,
            ).apply { topMargin = d(4) })
            addView(trashScroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply { topMargin = headerH + d(4) })
            addView(trashEmpty, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
            ))
        }
        root.addView(trashRoot, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        renderHeader()
    }

    // ---------------------------------------------------------------- open / close

    fun isOpen(): Boolean = root.visibility == View.VISIBLE

    fun open() {
        if (isOpen()) return
        deleting = false
        confirmDelete = false
        selectMode = false
        selected.clear()
        viewer.visibility = View.GONE
        viewerIndex = -1
        resetViewerDelete()
        trashOpen = false
        trashRoot.visibility = View.GONE
        root.visibility = View.VISIBLE
        // A fresh open always starts at the newest item; mid-session rebuilds (after a
        // delete) are the only ones that keep the scroll position.
        scroll.scrollTo(0, 0)
        renderHeader()
        refresh()
    }

    fun close() {
        if (!isOpen()) return
        loadJob?.cancel()
        loadGeneration++
        trashLoadGeneration++
        if (trashOpen) {
            trashOpen = false
            confirmClear = false
            root.removeCallbacks(confirmClearReset)
            trashRoot.visibility = View.GONE
        }
        if (viewer.visibility == View.VISIBLE) closeViewer()
        root.removeCallbacks(confirmReset)
        root.visibility = View.GONE
    }

    /** Back button / edge gesture. Returns true when the gallery consumed it. */
    fun handleBack(): Boolean {
        // Swallow back while a delete batch is copying: letting the panel close mid-batch
        // would leave the user with no idea whether it finished.
        if (deleting || viewerDeleting) return true
        if (viewer.visibility == View.VISIBLE) {
            closeViewer()
            return true
        }
        if (trashOpen) {
            closeTrash()
            return true
        }
        if (!isOpen()) return false
        if (selectMode) {
            exitSelectMode()
            return true
        }
        close()
        return true
    }

    // ---------------------------------------------------------------- loading

    private fun refresh() {
        loadJob?.cancel()
        val generation = ++loadGeneration
        val service = CameraServerService.current
        if (service == null) {
            entries.clear()
            loaded = true
            loadingView.visibility = View.GONE
            rebuildGrid()
            renderHeader()
            return
        }
        loaded = false
        loadingView.visibility = View.VISIBLE
        emptyView.visibility = View.GONE
        loadJob = activity.lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                val out = ArrayList<MediaEntry>()
                var offset = 0
                while (out.size < MAX_ITEMS) {
                    val (total, page) = runCatching { service.listMedia(offset, PAGE) }
                        .getOrDefault(0 to emptyList())
                    if (page.isEmpty()) break
                    out.addAll(page)
                    offset += page.size
                    if (out.size >= total) break
                }
                out
            }
            if (generation != loadGeneration) return@launch
            entries = ArrayList(list)
            loaded = true
            selected.clear()
            selectMode = false
            confirmDelete = false
            loadingView.visibility = View.GONE
            rebuildGrid()
            renderHeader()
        }
    }

    // ---------------------------------------------------------------- header

    private fun renderHeader() {
        titleView.text = when {
            deleting -> "正在移入回收站…"
            selectMode -> "已选 ${selected.size} 项"
            loaded -> "图库 · ${entries.size} 张"
            else -> "图库"
        }
        actionsBox.removeAllViews()
        if (selectMode) {
            val all = entries.isNotEmpty() && selected.size >= entries.size
            actionsBox.addView(actionButton(if (all) "取消全选" else "全选", NEUTRAL_BG, Color.WHITE) {
                toggleSelectAll()
            }, actionLp())
            val canDelete = selected.isNotEmpty() && !deleting
            val deleteLabel = when {
                deleting -> "删除中…"
                !canDelete -> "删除"
                confirmDelete -> "确认删除 ${selected.size}"
                else -> "删除 ${selected.size}"
            }
            actionsBox.addView(actionButton(
                deleteLabel,
                if (canDelete) UiToken.REC_SOLID else 0x33E5243F,
                if (canDelete) Color.WHITE else 0x80FFFFFF.toInt(),
            ) { onDeleteTap() }, actionLp())
            actionsBox.addView(actionButton("取消", NEUTRAL_BG, Color.WHITE) { exitSelectMode() }, actionLp())
        } else {
            // Extra right margin: the bin key sits apart from 选择/返回 (user request),
            // so a stray thumb can't hop between the three.
            actionsBox.addView(actionButton("回收站", NEUTRAL_BG, Color.WHITE) { openTrash() }, actionLp(gapRight = d(12)))
            actionsBox.addView(actionButton("选择", UiToken.ACCENT, UiToken.ON_ACCENT) {
                enterSelectMode(null)
            }, actionLp())
            actionsBox.addView(actionButton("返回", NEUTRAL_BG, Color.WHITE) { close() }, actionLp())
        }
    }

    private fun actionLp(gapLeft: Int = d(3), gapRight: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            leftMargin = gapLeft
            rightMargin = gapRight
        }

    private fun actionButton(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 13f))
            setTextColor(fg)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(d(12), d(5), d(12), d(5))
            background = rounded(bg, d(18))
            isClickable = true
            setOnClickListener { onClick() }
        }

    // ---------------------------------------------------------------- grid

    private fun rebuildGrid() {
        val keepScroll = scroll.scrollY
        rowsBox.removeAllViews()
        builtCells.clear()
        builtRows = 0
        if (entries.isEmpty()) {
            emptyView.visibility = if (loaded) View.VISIBLE else View.GONE
            return
        }
        emptyView.visibility = View.GONE
        val width = panelWidth()
        cellPx = ((width - sidePad * 2 - gapPx * (columns - 1)) / columns).coerceAtLeast(64)
        rowStep = cellPx + gapPx
        scroll.post {
            scroll.scrollTo(0, keepScroll)
            ensureVisibleRows()
        }
        ensureVisibleRows()
    }

    private fun panelWidth(): Int {
        val w = root.width
        if (w > 0) return w
        val dm = activity.resources.displayMetrics
        return maxOf(dm.widthPixels, dm.heightPixels)
    }

    private fun ensureVisibleRows() {
        if (entries.isEmpty() || cellPx <= 0) return
        val step = rowStep.coerceAtLeast(1)
        val first = scroll.scrollY / step
        val visible = (scroll.height.takeIf { it > 0 } ?: step) / step + 2
        ensureRows(first + visible + 1)
    }

    private fun ensureRows(wantRows: Int) {
        val totalRows = (entries.size + columns - 1) / columns
        val want = wantRows.coerceAtMost(totalRows)
        while (builtRows < want) {
            val rowIndex = builtRows
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            for (c in 0 until columns) {
                val index = rowIndex * columns + c
                val lp = LinearLayout.LayoutParams(cellPx, cellPx)
                if (c < columns - 1) lp.rightMargin = gapPx
                if (index < entries.size) {
                    val cell = makeCell(entries[index])
                    builtCells.add(cell)
                    row.addView(cell.frame, lp)
                    loadThumb(cell)
                } else {
                    row.addView(View(activity), lp)
                }
            }
            val rlp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (rowIndex > 0) topMargin = gapPx }
            rowsBox.addView(row, rlp)
            builtRows++
        }
    }

    private class Cell(
        val frame: FrameLayout,
        val image: ImageView,
        val badge: TextView,
        val check: TextView,
        val ring: View,
        val entry: MediaEntry,
    )

    private fun makeCell(entry: MediaEntry): Cell {
        val frame = FrameLayout(activity).apply {
            background = rounded(CELL_BG, d(8))
            clipToOutline = true
            isClickable = true
            isFocusable = true
        }
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        frame.addView(image, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        val badge = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 9f))
            setTextColor(Color.WHITE)
            background = rounded(0x99000000.toInt(), d(6))
            setPadding(d(4), d(1), d(4), d(2))
            visibility = View.GONE
        }
        if (entry.type == "video") {
            badge.visibility = View.VISIBLE
            badge.text = formatDuration(entry.durationMs)
        }
        frame.addView(badge, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START,
        ).apply { leftMargin = d(4); bottomMargin = d(4) })

        val check = TextView(activity).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, UiToken.sp(resources, 10f))
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
        }
        frame.addView(check, FrameLayout.LayoutParams(d(20), d(20), Gravity.TOP or Gravity.END).apply {
            topMargin = d(4); rightMargin = d(4)
        })

        val ring = View(activity).apply {
            background = GradientDrawable().apply {
                cornerRadius = d(8).toFloat()
                setColor(Color.TRANSPARENT)
                setStroke(d(2), UiToken.ACCENT)
            }
            isClickable = false
        }
        frame.addView(ring, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        val cell = Cell(frame, image, badge, check, ring, entry)
        frame.setOnClickListener {
            if (selectMode) toggleSelect(entry) else openViewer(entries.indexOfFirst { it.id == entry.id })
        }
        frame.setOnLongClickListener {
            if (!selectMode) {
                enterSelectMode(entry)
                true
            } else false
        }
        bindSelection(cell)
        return cell
    }

    private fun bindSelection(cell: Cell) {
        val picked = cell.entry.id in selected
        cell.check.visibility = if (selectMode) View.VISIBLE else View.GONE
        cell.check.text = if (picked) "✓" else ""
        cell.check.setTextColor(UiToken.ON_ACCENT)
        cell.check.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (picked) {
                setColor(UiToken.ACCENT)
            } else {
                setColor(0x66000000)
                setStroke(2, 0xE6FFFFFF.toInt())
            }
        }
        cell.ring.visibility = if (selectMode && picked) View.VISIBLE else View.GONE
    }

    private fun refreshSelectionViews() {
        for (cell in builtCells) bindSelection(cell)
    }

    // ---------------------------------------------------------------- selection

    private fun enterSelectMode(first: MediaEntry?) {
        selectMode = true
        selected.clear()
        if (first != null) selected.add(first.id)
        confirmDelete = false
        renderHeader()
        refreshSelectionViews()
    }

    private fun exitSelectMode() {
        if (!selectMode || deleting) return
        selectMode = false
        selected.clear()
        confirmDelete = false
        root.removeCallbacks(confirmReset)
        renderHeader()
        refreshSelectionViews()
    }

    private fun toggleSelect(entry: MediaEntry) {
        if (deleting) return
        if (!selected.remove(entry.id)) selected.add(entry.id)
        renderHeader()
        refreshSelectionViews()
        scroll.post { ensureVisibleRows() }
    }

    private fun toggleSelectAll() {
        if (deleting) return
        val all = entries.isNotEmpty() && selected.size >= entries.size
        selected.clear()
        if (!all) for (e in entries) selected.add(e.id)
        renderHeader()
        refreshSelectionViews()
    }

    private fun onDeleteTap() {
        if (deleting || selected.isEmpty()) return
        if (!confirmDelete) {
            confirmDelete = true
            renderHeader()
            root.removeCallbacks(confirmReset)
            root.postDelayed(confirmReset, 3000)
            return
        }
        root.removeCallbacks(confirmReset)
        confirmDelete = false
        renderHeader()
        deleteSelected()
    }

    /**
     * Moves the selection into the recycle bin.
     *
     * A select-all batch can be hundreds of files and gigabytes of 4K clips, so the
     * copy/remove loop runs on IO with a live progress title and a [deleting] latch:
     * taps on 删除/全选/取消/返回 are ignored while it runs, otherwise the same batch
     * would be queued twice and land in the bin twice.
     *
     * No system delete-consent dialog here: on the flipped cover panel that dialog
     * cannot be tapped at all, so a row we cannot remove is reported as failed instead.
     */
    private fun deleteSelected() {
        val targets = entries.filter { it.id in selected }
        if (targets.isEmpty() || deleting) return
        val service = CameraServerService.current
        if (service == null) {
            notice("相机服务未运行")
            return
        }
        deleting = true
        root.removeCallbacks(confirmReset)
        renderHeader()
        activity.lifecycleScope.launch {
            var done: List<MediaEntry> = emptyList()
            val failed = ArrayList<MediaEntry>()
            try {
                done = withContext(Dispatchers.IO) {
                    val done = ArrayList<MediaEntry>()
                    val total = targets.size
                    for ((index, entry) in targets.withIndex()) {
                        // 1) Copy into the recycle bin first. Nothing is removed unless the copy is safe.
                        val item = runCatching { service.trashPrepare(entry) }.getOrNull()
                        if (item == null) {
                            failed.add(entry)
                        } else if (runCatching { service.deleteForTrash(entry) }.getOrDefault(false)) {
                            // 2) The original is gone: promote the copy into the bin index.
                            runCatching { service.trashCommit(item) }
                            done.add(entry)
                        } else {
                            // The original refused to go (foreign row without MANAGE_MEDIA):
                            // drop the pending copy and leave the file alone.
                            runCatching { service.trashAbort(item) }
                            failed.add(entry)
                        }
                        val progress = index + 1
                        if (progress == total || progress % 2 == 0) {
                            activity.runOnUiThread {
                                if (deleting) titleView.text = "正在移入回收站 $progress/$total"
                            }
                        }
                    }
                    done
                }
                if (done.isNotEmpty()) removeEntries(done.map { it.id }.toSet())
                when {
                    done.isEmpty() && failed.isEmpty() -> {}
                    failed.isEmpty() -> notice("已移入回收站 ${done.size} 项")
                    done.isEmpty() -> notice("有 ${failed.size} 项无法删除")
                    else -> notice("已移入回收站 ${done.size} 项，${failed.size} 项无法删除")
                }
            } finally {
                deleting = false
                if (selectMode && selected.isEmpty()) exitSelectMode() else renderHeader()
            }
        }
    }

    private fun removeEntries(ids: Set<String>) {
        if (ids.isEmpty()) return
        entries.removeAll { it.id in ids }
        selected.removeAll(ids)
        for (id in ids) thumbCache.remove(id)
        if (viewer.visibility == View.VISIBLE && !viewerTrashMode && viewerIndex >= entries.size) closeViewer()
        if (selectMode && selected.isEmpty()) {
            // keep select mode; nothing selected now
        }
        rebuildGrid()
        renderHeader()
        refreshSelectionViews()
    }

    // ---------------------------------------------------------------- thumbnails

    private fun loadThumb(cell: Cell) {
        val id = cell.entry.id
        val hit = thumbCache.get(id)
        if (hit != null) {
            cell.image.setImageBitmap(hit)
            return
        }
        cell.image.tag = id
        cell.image.setImageDrawable(null)
        thumbPool.execute {
            val bitmap = runCatching {
                val file = CameraServerService.current?.mediaThumbOf(cell.entry)
                if (file != null && file.exists()) decodeThumb(file) else null
            }.getOrNull() ?: return@execute
            thumbCache.put(id, bitmap)
            activity.runOnUiThread {
                if (cell.image.tag == id) cell.image.setImageBitmap(bitmap)
            }
        }
    }

    private fun decodeThumb(file: java.io.File): Bitmap? =
        runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()

    // ---------------------------------------------------------------- viewer

    private fun openViewer(index: Int) {
        if (index !in entries.indices) return
        viewerTrashMode = false
        viewerBack.text = "返回"
        viewerIndex = index
        viewer.visibility = View.VISIBLE
        resetViewerDelete()
        showViewerEntry()
    }

    /** Bin preview: same viewer slice, 关闭/恢复 pills, swipe walks the bin list. */
    private fun openTrashViewer(index: Int) {
        if (index !in trashItems.indices) return
        // The trash slice was built after the viewer, so it sits on top of it in
        // z-order (and is clickable + opaque); lift the viewer back to the front or
        // the bin preview would open invisibly beneath the grid.
        root.removeView(viewer)
        root.addView(viewer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        viewerTrashMode = true
        viewerBack.text = "关闭"
        viewerIndex = index
        viewer.visibility = View.VISIBLE
        resetViewerDelete()
        showViewerEntry()
    }

    private fun closeViewer() {
        viewerGeneration++
        runCatching { videoView.stopPlayback() }
        videoView.visibility = View.GONE
        imageView.setImageDrawable(null)
        viewerIndex = -1
        viewerTrashMode = false
        viewer.visibility = View.GONE
        resetViewerDelete()
    }

    private fun stepViewer(delta: Int) {
        if (viewerDeleting) return
        val size = if (viewerTrashMode) trashItems.size else entries.size
        val next = viewerIndex + delta
        if (next !in 0 until size) return
        viewerIndex = next
        resetViewerDelete()
        showViewerEntry()
    }

    /** Drops the pending confirm state and restores the viewer pill for the active mode. */
    private fun resetViewerDelete() {
        root.removeCallbacks(viewerConfirmReset)
        viewerConfirmDelete = false
        if (viewerTrashMode) {
            viewerDelete.text = "恢复"
            viewerDelete.setTextColor(UiToken.ON_ACCENT)
            viewerDelete.background = rounded(UiToken.ACCENT, d(18))
        } else if (!viewerDeleting) {
            viewerDelete.text = "删除"
            viewerDelete.setTextColor(Color.WHITE)
            viewerDelete.background = rounded(UiToken.REC_SOLID, d(18))
        }
    }

    private fun onViewerDeleteTap() {
        if (viewerDeleting) return
        if (viewerTrashMode) {
            // Restore is non-destructive (the item can be deleted again), so it goes
            // straight through without a confirm step (恢复全部 has none either).
            trashItems.getOrNull(viewerIndex)?.let { restoreOne(it) }
            return
        }
        val entry = entries.getOrNull(viewerIndex) ?: return
        if (!viewerConfirmDelete) {
            viewerConfirmDelete = true
            viewerDelete.text = "确认删除"
            root.removeCallbacks(viewerConfirmReset)
            root.postDelayed(viewerConfirmReset, 3000)
            return
        }
        root.removeCallbacks(viewerConfirmReset)
        viewerConfirmDelete = false
        deleteViewerEntry(entry)
    }

    /**
     * Moves the single photo on screen into the recycle bin (two-step confirm above) and
     * advances to whatever slides into its slot; the viewer closes when the album is empty.
     */
    private fun deleteViewerEntry(entry: MediaEntry) {
        if (viewerDeleting) return
        val service = CameraServerService.current
        if (service == null) {
            notice("相机服务未运行")
            resetViewerDelete()
            return
        }
        viewerDeleting = true
        viewerDelete.text = "删除中…"
        activity.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                // Same order as the grid batch: copy into the bin first, then drop the original.
                val item = runCatching { service.trashPrepare(entry) }.getOrNull() ?: return@withContext false
                if (runCatching { service.deleteForTrash(entry) }.getOrDefault(false)) {
                    runCatching { service.trashCommit(item) }
                    true
                } else {
                    runCatching { service.trashAbort(item) }
                    false
                }
            }
            viewerDeleting = false
            resetViewerDelete()
            if (!ok) {
                notice("无法删除这一项")
                return@launch
            }
            notice("已移入回收站")
            removeEntries(setOf(entry.id))
            // Still open means the neighbour took this slot (removeEntries closed it when
            // the last item went); show that neighbour instead of the removed bitmap.
            if (viewer.visibility == View.VISIBLE) showViewerEntry()
        }
    }

    private fun showViewerEntry() {
        if (viewerTrashMode) {
            showTrashViewerEntry()
            return
        }
        val entry = entries.getOrNull(viewerIndex) ?: return
        val generation = ++viewerGeneration
        runCatching { videoView.stopPlayback() }
        videoView.visibility = View.GONE
        videoView.setOnPreparedListener(null)
        videoView.setOnErrorListener(null)
        imageView.setImageDrawable(null)
        imageView.visibility = View.VISIBLE
        viewerCaption.text = "${viewerIndex + 1} / ${entries.size} · ${entry.name}"
        val service = CameraServerService.current ?: return
        if (entry.type == "video") {
            val uri = runCatching { service.mediaUri(entry) }.getOrNull()
            if (uri == null) {
                notice("视频文件读不到")
                return
            }
            imageView.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            videoView.setOnPreparedListener { mp ->
                mp.isLooping = true
                videoView.start()
            }
            videoView.setOnErrorListener { _, _, _ ->
                if (generation == viewerGeneration) notice("无法播放这个视频")
                true
            }
            runCatching { videoView.setVideoURI(uri) }.onFailure { notice("无法播放这个视频") }
            return
        }
        activity.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    val uri = service.mediaUri(entry)
                    decodeFull(uri)
                }.getOrNull()
            }
            if (generation != viewerGeneration) return@launch
            if (bitmap == null) {
                notice("图片读不到")
                return@launch
            }
            imageView.setImageBitmap(bitmap)
        }
    }

    /** Full-screen preview of a bin item (photo or video) for the trash viewer. */
    private fun showTrashViewerEntry() {
        val item = trashItems.getOrNull(viewerIndex) ?: return
        val generation = ++viewerGeneration
        runCatching { videoView.stopPlayback() }
        videoView.visibility = View.GONE
        videoView.setOnPreparedListener(null)
        videoView.setOnErrorListener(null)
        imageView.setImageDrawable(null)
        imageView.visibility = View.VISIBLE
        viewerCaption.text = "${viewerIndex + 1} / ${trashItems.size} · ${item.name}"
        val service = CameraServerService.current ?: return
        val file = service.trashFile(item)
        if (file == null) {
            notice("文件读不到")
            return
        }
        if (item.type == "video") {
            imageView.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            videoView.setOnPreparedListener { mp ->
                mp.isLooping = true
                videoView.start()
            }
            videoView.setOnErrorListener { _, _, _ ->
                if (generation == viewerGeneration) notice("无法播放这个视频")
                true
            }
            runCatching { videoView.setVideoURI(Uri.fromFile(file)) }
                .onFailure { notice("无法播放这个视频") }
            return
        }
        activity.lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching { decodeFull(Uri.fromFile(file)) }.getOrNull()
            }
            if (generation != viewerGeneration) return@launch
            if (bitmap == null) {
                notice("图片读不到")
                return@launch
            }
            imageView.setImageBitmap(bitmap)
        }
    }

    /** Decode a photo for the 682×422 panel (2x headroom), honouring EXIF orientation. */
    private fun decodeFull(uri: Uri?): Bitmap? {
        if (uri == null) return null
        val maxW = 1364
        val maxH = 844
        val resolver = activity.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decoded = runCatching {
                val source = ImageDecoder.createSource(resolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val iw = info.size.width
                    val ih = info.size.height
                    if (iw > 0 && ih > 0) {
                        val scale = minOf(maxW.toFloat() / iw, maxH.toFloat() / ih, 1f)
                        if (scale < 1f) {
                            decoder.setTargetSize(
                                (iw * scale).roundToInt().coerceAtLeast(1),
                                (ih * scale).roundToInt().coerceAtLeast(1),
                            )
                        }
                    }
                }
            }.getOrNull()
            if (decoded != null) return decoded
        }
        // API 26–27 (or an ImageDecoder miss): plain stream decode with sample size.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        var sample = 1
        while (bounds.outWidth / sample > maxW || bounds.outHeight / sample > maxH) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull()
    }

    // ---------------------------------------------------------------- recycle bin

    private fun openTrash() {
        if (trashOpen) return
        confirmClear = false
        trashOpen = true
        trashItems = ArrayList()
        trashBuiltRows = 0
        trashCells.clear()
        trashRowsBox.removeAllViews()
        trashRoot.visibility = View.VISIBLE
        trashScroll.scrollTo(0, 0)
        trashEmpty.visibility = View.GONE
        renderTrashHeader()
        loadTrash()
    }

    private fun closeTrash() {
        if (!trashOpen) return
        root.removeCallbacks(confirmClearReset)
        confirmClear = false
        trashLoadGeneration++
        trashOpen = false
        trashRoot.visibility = View.GONE
        if (trashDirty) {
            trashDirty = false
            refresh()
        }
    }

    private fun loadTrash() {
        val generation = ++trashLoadGeneration
        val service = CameraServerService.current
        activity.lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { service?.listTrash() ?: emptyList() }
            if (!trashOpen || generation != trashLoadGeneration) return@launch
            trashItems = ArrayList(list)
            rebuildTrashGrid()
            renderTrashHeader()
        }
    }

    private fun renderTrashHeader() {
        trashTitle.text = "回收站 · ${trashItems.size} 项"
        trashActions.removeAllViews()
        if (trashItems.isNotEmpty()) {
            trashActions.addView(actionButton("恢复全部", NEUTRAL_BG, Color.WHITE) { restoreAll() }, actionLp())
            trashActions.addView(actionButton(
                if (confirmClear) "确认清空" else "清空",
                if (confirmClear) UiToken.REC_SOLID else NEUTRAL_BG,
                Color.WHITE,
            ) { onClearTap() }, actionLp())
        }
        trashActions.addView(actionButton("返回", NEUTRAL_BG, Color.WHITE) { closeTrash() }, actionLp())
    }

    private fun rebuildTrashGrid() {
        trashRowsBox.removeAllViews()
        trashCells.clear()
        trashBuiltRows = 0
        if (trashItems.isEmpty()) {
            trashEmpty.visibility = View.VISIBLE
            return
        }
        trashEmpty.visibility = View.GONE
        val width = panelWidth()
        cellPx = ((width - sidePad * 2 - gapPx * (columns - 1)) / columns).coerceAtLeast(64)
        rowStep = cellPx + gapPx
        ensureTrashVisibleRows()
    }

    private fun ensureTrashVisibleRows() {
        if (trashItems.isEmpty() || cellPx <= 0) return
        val step = rowStep.coerceAtLeast(1)
        val first = trashScroll.scrollY / step
        val visible = (trashScroll.height.takeIf { it > 0 } ?: step) / step + 2
        ensureTrashRows(first + visible + 1)
    }

    private fun ensureTrashRows(wantRows: Int) {
        val totalRows = (trashItems.size + columns - 1) / columns
        val want = wantRows.coerceAtMost(totalRows)
        while (trashBuiltRows < want) {
            val rowIndex = trashBuiltRows
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            for (c in 0 until columns) {
                val index = rowIndex * columns + c
                val lp = LinearLayout.LayoutParams(cellPx, cellPx)
                if (c < columns - 1) lp.rightMargin = gapPx
                if (index < trashItems.size) {
                    val cell = makeTrashCell(trashItems[index])
                    trashCells.add(cell)
                    row.addView(cell.frame, lp)
                    loadTrashThumb(cell)
                } else {
                    row.addView(View(activity), lp)
                }
            }
            val rlp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (rowIndex > 0) topMargin = gapPx }
            trashRowsBox.addView(row, rlp)
            trashBuiltRows++
        }
    }

    private class TrashCell(
        val frame: FrameLayout,
        val image: ImageView,
        val item: TrashItem,
    )

    private fun makeTrashCell(item: TrashItem): TrashCell {
        val frame = FrameLayout(activity).apply {
            background = rounded(CELL_BG, d(8))
            clipToOutline = true
            isClickable = true
            isFocusable = true
        }
        val image = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        frame.addView(image, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        // Tapping a bin cell opens the full-screen preview with 关闭/恢复 pills —
        // restoring used to fire on any touch, which was far too easy to hit by
        // accident (user request: never restore on a bare tap).
        frame.setOnClickListener {
            openTrashViewer(trashItems.indexOfFirst { it.id == item.id })
        }
        return TrashCell(frame, image, item)
    }

    private fun loadTrashThumb(cell: TrashCell) {
        val key = "t:" + cell.item.id
        val hit = thumbCache.get(key)
        if (hit != null) {
            cell.image.setImageBitmap(hit)
            return
        }
        cell.image.tag = key
        cell.image.setImageDrawable(null)
        thumbPool.execute {
            val bitmap = runCatching {
                val file = CameraServerService.current?.trashThumb(cell.item)
                if (file != null && file.exists()) decodeThumb(file) else null
            }.getOrNull() ?: return@execute
            thumbCache.put(key, bitmap)
            activity.runOnUiThread {
                if (cell.image.tag == key) cell.image.setImageBitmap(bitmap)
            }
        }
    }

    private fun restoreOne(item: TrashItem) {
        if (trashBusy) return
        val service = CameraServerService.current
        if (service == null) {
            notice("相机服务未运行")
            return
        }
        trashBusy = true
        activity.lifecycleScope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { service.restoreTrash(item) }.getOrDefault(false)
                }
                if (!trashOpen) {
                    if (ok) trashDirty = true
                    return@launch
                }
                if (ok) {
                    dropTrashItems(setOf(item.id))
                    notice("已恢复 ${item.name}")
                    // Bin viewer open on the restored item: slide to the next one,
                    // or close when the bin just went empty.
                    if (viewer.visibility == View.VISIBLE && viewerTrashMode) {
                        if (trashItems.isEmpty()) {
                            closeViewer()
                        } else {
                            viewerIndex = viewerIndex.coerceAtMost(trashItems.size - 1)
                            resetViewerDelete()
                            showViewerEntry()
                        }
                    }
                } else {
                    notice("恢复失败")
                }
            } finally {
                trashBusy = false
            }
        }
    }

    private fun restoreAll() {
        if (trashBusy || trashItems.isEmpty()) return
        val service = CameraServerService.current
        if (service == null) {
            notice("相机服务未运行")
            return
        }
        trashBusy = true
        val snapshot = trashItems.toList()
        activity.lifecycleScope.launch {
            try {
                val (ok, failed) = withContext(Dispatchers.IO) {
                    var good = 0
                    var bad = 0
                    for (it in snapshot) {
                        if (runCatching { service.restoreTrash(it) }.getOrDefault(false)) good++ else bad++
                    }
                    good to bad
                }
                if (ok > 0) trashDirty = true
                val remaining = withContext(Dispatchers.IO) { runCatching { service.listTrash() }.getOrDefault(emptyList()) }
                if (!trashOpen) return@launch
                trashItems = ArrayList(remaining)
                for (it in snapshot) thumbCache.remove("t:" + it.id)
                rebuildTrashGrid()
                renderTrashHeader()
                notice(if (failed == 0) "已恢复 $ok 项" else "已恢复 $ok 项，$failed 项失败")
            } finally {
                trashBusy = false
            }
        }
    }

    private fun onClearTap() {
        if (trashBusy || trashItems.isEmpty()) return
        if (!confirmClear) {
            confirmClear = true
            renderTrashHeader()
            root.removeCallbacks(confirmClearReset)
            root.postDelayed(confirmClearReset, 3000)
            return
        }
        root.removeCallbacks(confirmClearReset)
        confirmClear = false
        val service = CameraServerService.current
        if (service == null) {
            notice("相机服务未运行")
            renderTrashHeader()
            return
        }
        trashBusy = true
        val snapshot = trashItems.toList()
        activity.lifecycleScope.launch {
            try {
                val n = withContext(Dispatchers.IO) {
                    runCatching { service.emptyTrash() }.getOrDefault(0)
                }
                for (it in snapshot) thumbCache.remove("t:" + it.id)
                if (!trashOpen) return@launch
                trashItems = ArrayList()
                rebuildTrashGrid()
                renderTrashHeader()
                notice("回收站已清空 $n 项")
            } finally {
                trashBusy = false
            }
        }
    }

    private fun dropTrashItems(ids: Set<String>) {
        if (ids.isEmpty()) return
        trashItems.removeAll { it.id in ids }
        for (id in ids) thumbCache.remove("t:$id")
        rebuildTrashGrid()
        renderTrashHeader()
        trashDirty = true
    }

    // ---------------------------------------------------------------- helpers

    private fun formatDuration(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }

    private fun rounded(color: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = radiusPx.toFloat()
        setColor(color)
    }

    private fun d(value: Int): Int = UiToken.dp(activity.resources, value)

    companion object {
        private const val PAGE = 200
        private const val MAX_ITEMS = 2000
        private const val BG = 0xFF0E1015.toInt()
        private const val CELL_BG = 0xFF1B1E27.toInt()
        private const val NEUTRAL_BG = 0x55FFFFFF
    }
}

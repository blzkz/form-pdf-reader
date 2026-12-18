package io.github.blzkz.formpdfreader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.LruCache
import android.view.ActionMode
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.PopupWindow
import android.widget.Toast
import com.google.android.material.color.MaterialColors
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import uniffi.form_pdf_reader_ffi.AnnotationInfo
import uniffi.form_pdf_reader_ffi.AnnotationKind
import uniffi.form_pdf_reader_ffi.InkStroke
import uniffi.form_pdf_reader_ffi.InputResult
import uniffi.form_pdf_reader_ffi.Key
import uniffi.form_pdf_reader_ffi.PdfDocument
import uniffi.form_pdf_reader_ffi.PageRect
import uniffi.form_pdf_reader_ffi.PlacedSignatureInfo
import uniffi.form_pdf_reader_ffi.SearchHit
import uniffi.form_pdf_reader_ffi.SignatureLibrary

/**
 * Shows the pages of a [PdfDocument] and sends taps and typing to the form.
 *
 * Pages are laid out one below the other, one at a time or in pairs
 * ([Layout]), and drawn in tiles rendered on the PDFium thread
 * ([PdfEngine]). While zooming, the existing tiles are stretched until the
 * new ones arrive.
 *
 * Text is selected with a long press (then with the handles) or by dragging
 * with a mouse; the floating toolbar copies it. In the text field being
 * edited, a long press (then moving the finger), a double tap or dragging
 * with a mouse selects part of its text; the floating toolbar cuts, copies,
 * pastes or deletes it.
 */
class PdfPageView(context: Context) : View(context) {

    enum class Layout { CONTINUOUS, SINGLE, TWO_PAGES }

    /** How the zoom follows the size of the view. */
    enum class Fit { WIDTH, PAGE, NONE }

    /** Receives what happened after each input on the form. */
    var onInput: ((InputResult) -> Unit)? = null

    /** The current page, the page count, the zoom or the layout changed. */
    var onStateChanged: (() -> Unit)? = null

    private class PageInfo(val widthPt: Float, val heightPt: Float, val shownHeightPt: Float)

    /** Where a page is, in pixels of the whole content. */
    private class Slot(val page: Int, val x: Float, val y: Float, val w: Float, val h: Float)

    private data class TileKey(val page: Int, val row: Int, val col: Int)

    private class Tile(val bitmap: Bitmap, val scale: Float, val generation: Int)

    /** A point of a page that has to stay at (viewX, viewY) after a relayout. */
    private class Anchor(val page: Int, val fx: Float, val fy: Float, val viewX: Float, val viewY: Float)

    /** Selected characters [min, max] of a page; [anchor] stays while [focus] moves. */
    private class Selection(val page: Int, var anchor: Int, var focus: Int) {
        val start get() = min(anchor, focus)
        val end get() = max(anchor, focus)
    }

    private enum class Handle { START, END }

    private var doc: PdfDocument? = null

    /** Locked by a digital signature: taps and keys do not reach the form. */
    var readOnly = false

    /**
     * The highlights, underlines and strike-outs can be changed (the document
     * accepts annotations and is not locked): a long press on one offers to
     * change its colour or remove it, next to Copy.
     */
    var canEditMarks = false
    private var pages: List<PageInfo> = emptyList()
    private var slots: List<Slot> = emptyList()
    private var contentW = 0f
    private var contentH = 0f

    var layoutMode = Layout.CONTINUOUS
        private set
    var fit = Fit.WIDTH
        private set

    /**
     * The layout is chosen when the document is first shown: two pages side
     * by side in landscape (if it has more than one), otherwise continuous.
     */
    private var initialLayoutPending = true

    /** Pixels per PDF point. */
    private var scale = 1f

    /** Page shown in single-page view. */
    private var single = 0

    private var offsetX = 0f
    private var offsetY = 0f

    /** Increases every time the pages change: tiles of older generations are redrawn. */
    private var generation = 0
    private val pending = HashSet<TileKey>()
    private val tiles = object : LruCache<TileKey, Tile>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: TileKey, value: Tile) = value.bitmap.byteCount
    }

    private val density = resources.displayMetrics.density
    private val margin = 12f * density
    private val gap = 12f * density

    /** Scale at 100 % zoom: the page at its printed size. */
    private val pointScale = density * 160f / 72f
    private val minScale = pointScale * 0.1f
    private val maxScale = pointScale * 8f

    private val main = Handler(Looper.getMainLooper())
    private val scroller = OverScroller(context)
    private var scaling = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val shadowPaint = Paint().apply { color = Color.argb(50, 0, 0, 0) }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** Around the pages: a surface colour of the theme (light or dark). */
    private val background = MaterialColors.getColor(
        context, com.google.android.material.R.attr.colorSurfaceContainer, Color.rgb(0xE6, 0xE6, 0xE6),
    )
    private val accent = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, Color.rgb(0x75, 0x5B, 0x00))
    private val selectionPaint = Paint().apply { color = Color.argb(0x60, Color.red(accent), Color.green(accent), Color.blue(accent)) }

    /** Text being composed by the keyboard and already sent to the form. */
    private var composing = ""

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        // With a hardware keyboard Android draws its focus highlight over the
        // focused view: the whole document turned grey.
        defaultFocusHighlightEnabled = false
    }

    /** The field being edited (where it was tapped), kept visible above the keyboard. */
    private var editAnchor: Anchor? = null

    // -----------------------------------------------------------------------
    // Document
    // -----------------------------------------------------------------------

    /** Shows [document]. Page sizes are read on the PDFium thread. */
    fun setDocument(document: PdfDocument?) {
        clearSelection()
        inkStrokes.clear()
        inkPage = -1
        selectedAnnotation = null
        placed = emptyList()
        selectedSig = null
        placingId = null
        sigDrag = null
        endFieldEditing()
        hits = emptyList()
        hitIndex = -1
        doc = document
        tiles.evictAll()
        pending.clear()
        pages = emptyList()
        slots = emptyList()
        offsetX = 0f
        offsetY = 0f
        single = 0
        generation++
        if (document == null) {
            invalidate()
            return
        }
        reloadPages()
    }

    /** Reads the page sizes again (the form may have grown or shrunk). */
    fun reloadPages() {
        val d = doc ?: return
        PdfEngine.run({
            (0u until d.pageCount()).map { p ->
                val s = d.pageSize(p)
                PageInfo(s.width, s.height, d.contentHeight(p))
            }
        }) { r ->
            if (d !== doc) return@run
            r.onSuccess {
                val first = pages.isEmpty()
                pages = it
                single = single.coerceIn(0, max(0, pages.size - 1))
                if (initialLayoutPending && width > 0) chooseInitialLayout()
                relayout(null)
                redraw()
                notifyState()
                // On slow devices an XFA form finishes its layout after it is
                // shown: check its height for a while (otherwise it could not
                // be scrolled past the first page until something was tapped).
                if (first) for (delay in longArrayOf(500, 1000, 2000, 4000, 8000)) main.postDelayed({ checkStructure() }, delay)
            }
        }
    }

    /** Draws the pages again (after the form changed). */
    fun redraw() {
        generation++
        invalidate()
    }

    /** Frees the rendered tiles (the view is hidden). */
    fun trimMemory() {
        tiles.evictAll()
    }

    // -----------------------------------------------------------------------
    // State for the toolbar
    // -----------------------------------------------------------------------

    val pageCount: Int get() = pages.size

    /** The page at the top of the view (0-based). */
    val currentPage: Int
        get() {
            if (layoutMode == Layout.SINGLE) return single
            var best = slots.firstOrNull() ?: return 0
            val line = offsetY + height * 0.4f
            for (s in slots) if (s.y <= line && s.y > best.y) best = s
            return best.page
        }

    val zoomPercent: Int get() = (scale / pointScale * 100).roundToInt()

    private var lastState = ""

    private fun notifyState() {
        val s = "$currentPage/${pages.size}/$zoomPercent/$layoutMode/$fit"
        if (s != lastState) {
            lastState = s
            // What TalkBack says about the view.
            if (pages.isNotEmpty()) contentDescription = context.getString(R.string.a11y_document, currentPage + 1, pages.size)
            onStateChanged?.invoke()
        }
    }

    // -----------------------------------------------------------------------
    // Layout
    // -----------------------------------------------------------------------

    private fun rows(): List<List<Int>> = when (layoutMode) {
        Layout.CONTINUOUS -> pages.indices.map { listOf(it) }
        Layout.TWO_PAGES -> pages.indices.chunked(2)
        Layout.SINGLE -> listOf(listOf(single))
    }

    /** Height used to fit a page: a continuous XFA form is one very long page. */
    private fun fitHeightPt(p: PageInfo) = min(p.shownHeightPt, p.widthPt * 1.42f)

    private fun fitScale(f: Fit): Float {
        var best = Float.MAX_VALUE
        for (row in rows()) {
            val sumW = row.sumOf { pages[it].widthPt.toDouble() }.toFloat()
            if (sumW <= 0f) continue
            var s = (width - 2 * margin - gap * (row.size - 1)) / sumW
            if (f == Fit.PAGE) {
                val h = row.maxOf { fitHeightPt(pages[it]) }
                if (h > 0f) s = min(s, (height - 2 * margin) / h)
            }
            best = min(best, s)
        }
        return if (best == Float.MAX_VALUE) scale else best.coerceIn(minScale, maxScale)
    }

    private fun chooseInitialLayout() {
        initialLayoutPending = false
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        layoutMode = if (landscape && pages.size > 1) Layout.TWO_PAGES else Layout.CONTINUOUS
        single = 0
        fit = Fit.WIDTH
        offsetX = 0f
        offsetY = 0f
    }

    /** Places the pages; [anchor] keeps a point of a page in place. */
    private fun relayout(anchor: Anchor?) {
        if (pages.isEmpty() || width == 0 || height == 0) {
            slots = emptyList()
            return
        }
        if (fit != Fit.NONE) scale = fitScale(fit)
        val rows = rows()
        val rowWidths = rows.map { row -> row.sumOf { (pages[it].widthPt * scale).toDouble() }.toFloat() + gap * (row.size - 1) }
        contentW = max(width.toFloat(), (rowWidths.maxOrNull() ?: 0f) + 2 * margin)
        var y = margin
        if (layoutMode == Layout.SINGLE) {
            // A page smaller than the view is centred vertically.
            val h = pages[single].shownHeightPt * scale
            y = max(margin, (height - h) / 2)
        }
        val out = ArrayList<Slot>(pages.size)
        for ((i, row) in rows.withIndex()) {
            var x = (contentW - rowWidths[i]) / 2
            var rowH = 0f
            for (p in row) {
                val w = pages[p].widthPt * scale
                val h = pages[p].shownHeightPt * scale
                out += Slot(p, x, y, w, h)
                x += w + gap
                rowH = max(rowH, h)
            }
            y += rowH + gap
        }
        contentH = y - gap + margin
        if (layoutMode == Layout.SINGLE) contentH = max(contentH, height.toFloat())
        slots = out
        if (anchor != null) restore(anchor)
        clampOffsets()
    }

    private fun slotOf(page: Int): Slot? = slots.firstOrNull { it.page == page }

    private fun slotAt(x: Float, y: Float): Slot? {
        val cx = x + offsetX
        val cy = y + offsetY
        return slots.firstOrNull { cx >= it.x && cx <= it.x + it.w && cy >= it.y && cy <= it.y + it.h }
    }

    /** The point of the nearest page under (vx, vy) on the view. */
    private fun anchorAt(vx: Float, vy: Float, toX: Float = vx, toY: Float = vy): Anchor? {
        val cx = vx + offsetX
        val cy = vy + offsetY
        val s = slots.minByOrNull {
            max(0f, max(it.x - cx, cx - it.x - it.w)) + max(0f, max(it.y - cy, cy - it.y - it.h))
        } ?: return null
        return Anchor(s.page, (cx - s.x) / s.w, (cy - s.y) / s.h, toX, toY)
    }

    private fun restore(a: Anchor) {
        val s = slotOf(a.page) ?: return
        offsetX = s.x + a.fx * s.w - a.viewX
        offsetY = s.y + a.fy * s.h - a.viewY
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (initialLayoutPending && pages.isNotEmpty()) chooseInitialLayout()
        // After a rotation, the line at the top stays at the top.
        val a = if (oldw > 0) anchorAt(oldw / 2f, 0f, w / 2f, 0f) else null
        relayout(a)
        revealInline()
        // The keyboard has opened over the field being edited: bring it up.
        val e = editAnchor
        if (e != null && h < oldh) {
            slotOf(e.page)?.let { slot ->
                val y = slot.y + e.fy * slot.h
                if (y - offsetY > h - 64 * density) {
                    offsetY = y - h / 2f
                    clampOffsets()
                }
            }
        }
        notifyState()
    }

    private fun clampOffsets() {
        offsetY = offsetY.coerceIn(0f, max(0f, contentH - height))
        offsetX = offsetX.coerceIn(0f, max(0f, contentW - width))
    }

    // -----------------------------------------------------------------------
    // Navigation and zoom
    // -----------------------------------------------------------------------

    fun setLayout(mode: Layout) {
        initialLayoutPending = false
        if (mode == layoutMode) return
        val page = currentPage
        layoutMode = mode
        single = page
        relayout(null)
        goToPage(page)
    }

    fun setFitMode(f: Fit) {
        fit = f
        relayout(anchorAt(width / 2f, 0f))
        invalidate()
        notifyState()
    }

    /** Zooms keeping the point (vx, vy) of the view in place. */
    fun zoomTo(newScale: Float, vx: Float = width / 2f, vy: Float = height / 2f) {
        val a = anchorAt(vx, vy)
        fit = Fit.NONE
        scale = newScale.coerceIn(minScale, maxScale)
        relayout(a)
        actionMode?.invalidateContentRect()
        invalidate()
        notifyState()
    }

    fun setZoomPercent(percent: Int) = zoomTo(percent * pointScale / 100)

    fun zoomIn() {
        val p = zoomPercent
        setZoomPercent(ZOOM_STEPS.firstOrNull { it > p + 1 } ?: ZOOM_STEPS.last())
    }

    fun zoomOut() {
        val p = zoomPercent
        setZoomPercent(ZOOM_STEPS.lastOrNull { it < p - 1 } ?: ZOOM_STEPS.first())
    }

    fun goToPage(page: Int) {
        if (pages.isEmpty()) return
        val target = page.coerceIn(0, pages.size - 1)
        if (layoutMode == Layout.SINGLE) {
            if (target != single) clearSelection()
            single = target
            relayout(null)
            offsetY = 0f
            offsetX = (contentW - width) / 2
        } else {
            val s = slotOf(target) ?: return
            offsetY = s.y - margin
        }
        scroller.forceFinished(true)
        clampOffsets()
        actionMode?.invalidateContentRect()
        invalidate()
        notifyState()
    }

    private val pageStep get() = if (layoutMode == Layout.TWO_PAGES) 2 else 1

    fun nextPage() = goToPage(currentPage - currentPage % pageStep + pageStep)

    fun previousPage() = goToPage(currentPage - currentPage % pageStep - pageStep)

    private fun scrollByScreen(direction: Int) {
        if (layoutMode == Layout.SINGLE) {
            if (direction > 0) nextPage() else previousPage()
            return
        }
        scrollContent(0f, direction * (height - 48 * density))
    }

    private fun scrollContent(dx: Float, dy: Float) {
        offsetX += dx
        offsetY += dy
        clampOffsets()
        actionMode?.invalidateContentRect()
        invalidate()
        notifyState()
    }

    // -----------------------------------------------------------------------
    // Drawing
    // -----------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(background)
        val d = doc ?: return
        val s = scale
        for (slot in slots) {
            val l = slot.x - offsetX
            val t = slot.y - offsetY
            if (t > height || t + slot.h < 0 || l > width || l + slot.w < 0) continue
            val r = RectF(l, t, l + slot.w, t + slot.h)
            canvas.drawRect(r.left + 2 * density, r.top + 3 * density, r.right + 2 * density, r.bottom + 3 * density, shadowPaint)
            canvas.drawRect(r, pagePaint)
            drawTiles(canvas, d, slot.page, r, s)
            drawHits(canvas, slot.page, r, s)
        }
        drawSignatures(canvas)
        drawDigitalBox(canvas)
        drawSelection(canvas)
        drawAnnotOverlay(canvas)
    }

    private fun drawTiles(canvas: Canvas, d: PdfDocument, page: Int, r: RectF, s: Float) {
        val p = pages[page]
        val pageW = (p.widthPt * s).roundToInt()
        val shown = (p.shownHeightPt * s).roundToInt()
        val rows = (shown + TILE_H - 1) / TILE_H
        val cols = (pageW + TILE_W - 1) / TILE_W
        if (rows == 0 || cols == 0) return
        // Visible tiles, and the next row to scroll smoothly.
        val r0 = ((-r.top) / TILE_H).toInt().coerceIn(0, rows - 1)
        val r1 = ((height - r.top) / TILE_H).toInt().plus(1).coerceIn(0, rows - 1)
        val c0 = ((-r.left) / TILE_W).toInt().coerceIn(0, cols - 1)
        val c1 = ((width - r.left) / TILE_W).toInt().coerceIn(0, cols - 1)
        canvas.save()
        canvas.clipRect(r)
        for (row in r0..r1) {
            for (col in c0..c1) {
                val key = TileKey(page, row, col)
                val tile = tiles.get(key)
                if (tile != null) {
                    // A tile rendered at another zoom is stretched to the current one.
                    val f = s / tile.scale
                    val left = r.left + col * TILE_W * f
                    val top = r.top + row * TILE_H * f
                    canvas.drawBitmap(tile.bitmap, null, RectF(left, top, left + tile.bitmap.width * f, top + tile.bitmap.height * f), bitmapPaint)
                }
                val stale = tile == null || tile.scale != s || tile.generation != generation
                if (stale && !scaling) requestTile(d, key, s)
            }
        }
        canvas.restore()
    }

    private fun requestTile(d: PdfDocument, key: TileKey, s: Float) {
        if (key in pending || pending.size > 8) return
        val gen = generation
        val p = pages[key.page]
        val pageW = (p.widthPt * s).roundToInt().coerceAtLeast(1)
        val pageH = (p.heightPt * s).roundToInt().coerceAtLeast(1)
        val shown = (p.shownHeightPt * s).roundToInt()
        val x = key.col * TILE_W
        val y = key.row * TILE_H
        val w = min(TILE_W, pageW - x)
        val h = min(TILE_H, shown - y)
        if (w <= 0 || h <= 0) return
        pending.add(key)
        PdfEngine.run({ d.render(key.page.toUInt(), pageW, pageH, x, y, w, h) }) { r ->
            pending.remove(key)
            if (d !== doc) return@run
            val px = r.getOrNull()
            if (px != null && px.size == w * h * 4) {
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(px))
                tiles.put(key, Tile(bmp, s, gen))
            }
            invalidate()
        }
    }

    // -----------------------------------------------------------------------
    // Search results
    // -----------------------------------------------------------------------

    /** Search results; rectangles in points of the page. */
    private var hits: List<SearchHit> = emptyList()
    private var hitIndex = -1
    private val hitPaint = Paint().apply { color = Color.argb(0x60, 0xFF, 0xD5, 0x00) }
    private val currentHitPaint = Paint().apply { color = Color.argb(0xA0, 0xFF, 0x8A, 0x00) }

    fun setSearchHits(list: List<SearchHit>) {
        hits = list
        hitIndex = -1
        invalidate()
    }

    fun clearSearch() = setSearchHits(emptyList())

    /** The first result on the current page or after it. */
    fun firstHitFromCurrentPage(): Int {
        val page = currentPage
        return hits.indexOfFirst { it.page.toInt() >= page }.takeIf { it >= 0 } ?: 0
    }

    /** Scrolls to result [i] and highlights it as the current one. */
    fun showHit(i: Int) {
        val hit = hits.getOrNull(i) ?: return
        hitIndex = i
        val page = hit.page.toInt()
        if (layoutMode == Layout.SINGLE && page != single) {
            clearSelection()
            single = page
            relayout(null)
        }
        val slot = slotOf(page) ?: return
        val r = hit.rects.firstOrNull() ?: return
        val top = slot.y + r.top * scale
        val bottom = slot.y + r.bottom * scale
        val left = slot.x + r.left * scale
        val right = slot.x + r.right * scale
        if (top < offsetY || bottom > offsetY + height) offsetY = top - height / 3f
        if (left < offsetX || right > offsetX + width) offsetX = left - width / 4f
        scroller.forceFinished(true)
        clampOffsets()
        invalidate()
        notifyState()
    }

    private fun drawHits(canvas: Canvas, page: Int, r: RectF, s: Float) {
        for ((i, hit) in hits.withIndex()) {
            if (hit.page.toInt() != page) continue
            val paint = if (i == hitIndex) currentHitPaint else hitPaint
            for (rc in hit.rects) {
                canvas.drawRect(r.left + rc.left * s, r.top + rc.top * s, r.left + rc.right * s, r.top + rc.bottom * s, paint)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Handwritten signatures
    // -----------------------------------------------------------------------

    /**
     * Placed signatures changed: an unsaved change. Until the document is
     * saved they are only drawn here and can be moved, resized or removed;
     * saving writes them into the PDF.
     */
    var onSignaturesChanged: (() -> Unit)? = null

    /** A signature could not be placed. */
    var onSignatureError: ((Throwable) -> Unit)? = null

    private var signatureLibrary: SignatureLibrary? = null

    /** The signature waiting for a tap on the page. */
    private var placingId: String? = null
    private var placed: List<PlacedSignatureInfo> = emptyList()
    private var selectedSig: Int? = null

    /** Images of the signatures by id, with their height in pixels. */
    private val sigImages = HashMap<String, Pair<Bitmap, Int>>()
    private val sigLoading = HashSet<String>()

    /** Dragging a placed signature: rectangles in points of its page. */
    private class SigDrag(val index: Int, val resize: Boolean, val startX: Float, val startY: Float, val rect0: RectF, var cur: RectF)

    private var sigDrag: SigDrag? = null
    private val sigFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * density; color = accent }
    private val sigHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val sigCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 2 * density; strokeCap = Paint.Cap.ROUND }
    private val sigBitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val handleRadius = 12 * density

    /**
     * Waiting for where the digital signature goes: its page, centre and size
     * in points from the top left (size 0: the usual one, for a tap).
     */
    private var placingDigital: ((Int, Float, Float, Float, Float) -> Unit)? = null

    val isPlacingSignature get() = placingId != null || placingDigital != null

    /**
     * The box of the digital signature: drawn by dragging one finger (or the
     * mouse) on a page, as in Adobe; a tap puts it at the usual size there.
     * Two fingers still scroll and zoom.
     */
    fun startPlacingDigital(onPlaced: (page: Int, x: Float, y: Float, width: Float, height: Float) -> Unit) {
        placingId = null
        selectedSig = null
        placingDigital = onPlaced
        digitalBox = null
        invalidate()
    }

    /** The box being drawn, in points of [digitalBoxPage] (x0, y0, x1, y1). */
    private var digitalBox: FloatArray? = null
    private var digitalBoxPage = -1
    private var digitalDownX = 0f
    private var digitalDownY = 0f
    private var digitalMoved = false
    private var digitalMultiTouch = false
    private val digitalBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }

    /** The box drawn from (x0, y0) to (x1, y1): inside the page, and at least [DIGITAL_BOX_MIN_W]×[DIGITAL_BOX_MIN_H]. */
    private fun digitalBoxRect(page: Int, z: FloatArray): RectF {
        val info = pages.getOrNull(page)
        val pw = info?.widthPt ?: Float.MAX_VALUE
        val ph = info?.heightPt ?: Float.MAX_VALUE
        var l = min(z[0], z[2]).coerceAtLeast(0f)
        var t = min(z[1], z[3]).coerceAtLeast(0f)
        var r = max(z[0], z[2]).coerceAtMost(pw).coerceAtLeast(l + DIGITAL_BOX_MIN_W)
        var b = max(z[1], z[3]).coerceAtMost(ph).coerceAtLeast(t + DIGITAL_BOX_MIN_H)
        // Too near the edge to fit: moved inside.
        if (r > pw) { l -= r - pw; r = pw }
        if (b > ph) { t -= b - ph; b = ph }
        return RectF(max(l, 0f), max(t, 0f), r, b)
    }

    /** Drawing the box of the digital signature (see [startPlacingDigital]). */
    private fun handleDigitalBox(e: MotionEvent): Boolean {
        val cb = placingDigital ?: return false
        if (e.actionMasked == MotionEvent.ACTION_DOWN) digitalMultiTouch = false
        if (e.pointerCount > 1 || digitalMultiTouch) {
            // Two fingers: scroll and zoom; the box started is dropped.
            if (!digitalMultiTouch) {
                digitalMultiTouch = true
                digitalBox = null
                invalidate()
            }
            scaleGestures.onTouchEvent(e)
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val slot = slotAt(e.x, e.y)
                digitalBoxPage = slot?.page ?: -1
                digitalBox = slot?.let { toPagePoints(it.page, e.x, e.y) }?.let { floatArrayOf(it.x, it.y, it.x, it.y) }
                digitalDownX = e.x
                digitalDownY = e.y
                digitalMoved = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val z = digitalBox ?: return true
                if (!digitalMoved && hypot(e.x - digitalDownX, e.y - digitalDownY) < touchSlop) return true
                digitalMoved = true
                val p = toPagePoints(digitalBoxPage, e.x, e.y) ?: return true
                z[2] = p.x
                z[3] = p.y
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val z = digitalBox ?: return true
                digitalBox = null
                placingDigital = null
                invalidate()
                if (digitalMoved) {
                    val r = digitalBoxRect(digitalBoxPage, z)
                    cb(digitalBoxPage, r.centerX(), r.centerY(), r.width(), r.height())
                } else {
                    cb(digitalBoxPage, z[0], z[1], 0f, 0f)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                digitalBox = null
                invalidate()
            }
        }
        return true
    }

    /** The box of the digital signature while it is drawn. */
    private fun drawDigitalBox(canvas: Canvas) {
        val z = digitalBox?.takeIf { digitalMoved } ?: return
        val slot = slotOf(digitalBoxPage) ?: return
        val pr = digitalBoxRect(digitalBoxPage, z)
        val l = slot.x - offsetX
        val t = slot.y - offsetY
        val r = RectF(l + pr.left * scale, t + pr.top * scale, l + pr.right * scale, t + pr.bottom * scale)
        digitalBoxPaint.style = Paint.Style.FILL
        digitalBoxPaint.alpha = 40
        canvas.drawRect(r, digitalBoxPaint)
        digitalBoxPaint.style = Paint.Style.STROKE
        digitalBoxPaint.strokeWidth = 2 * density
        digitalBoxPaint.alpha = 255
        canvas.drawRect(r, digitalBoxPaint)
    }

    /** The next tap on a page places signature [id]. */
    fun startPlacingSignature(library: SignatureLibrary, id: String) {
        signatureLibrary = library
        placingId = id
        selectedSig = null
        invalidate()
    }

    fun cancelPlacingSignature() {
        placingId = null
        placingDigital = null
        digitalBox = null
    }

    /** Reads the placed signatures again (after placing one, or saving). */
    fun refreshSignatures(then: (() -> Unit)? = null) {
        val d = doc ?: return
        PdfEngine.run({ d.placedSignatures() }) { r ->
            if (d !== doc) return@run
            val list = r.getOrNull() ?: return@run
            // Saved: they are part of the page now, and PDFium draws them.
            if (list.isEmpty() && placed.isNotEmpty()) redraw()
            placed = list
            if ((selectedSig ?: -1) >= list.size) selectedSig = null
            invalidate()
            then?.invoke()
        }
    }

    /** Where a placed signature is on the view. */
    private fun sigViewRect(p: PlacedSignatureInfo, rect: RectF? = null): RectF? {
        val slot = slotOf(p.page.toInt()) ?: return null
        val r = rect ?: RectF(p.rect.left, p.rect.top, p.rect.right, p.rect.bottom)
        val l = slot.x - offsetX
        val t = slot.y - offsetY
        return RectF(l + r.left * scale, t + r.top * scale, l + r.right * scale, t + r.bottom * scale)
    }

    private fun sigImage(id: String, heightPx: Int): Bitmap? {
        val have = sigImages[id]
        val want = heightPx.coerceIn(16, 900)
        val lib = signatureLibrary
        if ((have == null || abs(have.second - want) * 4 > want) && id !in sigLoading && lib != null) {
            sigLoading += id
            PdfEngine.run({ lib.preview(id, want.toUInt()) }) { r ->
                sigLoading -= id
                r.getOrNull()?.let { img ->
                    sigImages[id] = Pair(Signatures.bitmapOf(img), want)
                    invalidate()
                }
            }
        }
        return have?.first
    }

    private fun drawSignatures(canvas: Canvas) {
        for (p in placed) {
            val i = p.index.toInt()
            val drag = sigDrag?.takeIf { it.index == i }
            val vr = sigViewRect(p, drag?.cur) ?: continue
            sigImage(p.id, vr.height().roundToInt())?.let {
                sigBitmapPaint.alpha = if (drag != null) 180 else 255
                canvas.drawBitmap(it, null, vr, sigBitmapPaint)
            }
            if (i != selectedSig) continue
            val fr = RectF(vr).apply { inset(-4 * density, -4 * density) }
            canvas.drawRoundRect(fr, 4 * density, 4 * density, sigFramePaint)
            // Bottom right: resize. Top right: remove.
            canvas.drawCircle(fr.right, fr.bottom, handleRadius * 0.75f, sigHandlePaint)
            if (drag == null) {
                canvas.drawCircle(fr.right, fr.top, handleRadius, sigHandlePaint)
                val k = handleRadius * 0.4f
                canvas.drawLine(fr.right - k, fr.top - k, fr.right + k, fr.top + k, sigCrossPaint)
                canvas.drawLine(fr.right - k, fr.top + k, fr.right + k, fr.top - k, sigCrossPaint)
            }
        }
    }

    /** A tap: places the signature waiting, or selects a placed one. */
    private fun placeOrSelectSignature(x: Float, y: Float): Boolean {
        placingDigital?.let { cb ->
            val slot = slotAt(x, y) ?: return true
            placingDigital = null
            cb(slot.page, (x + offsetX - slot.x) / scale, (y + offsetY - slot.y) / scale, 0f, 0f)
            return true
        }
        val id = placingId
        if (id != null) {
            val slot = slotAt(x, y) ?: return true
            val lib = signatureLibrary ?: return true
            val d = doc ?: return true
            placingId = null
            val px = (x + offsetX - slot.x) / scale
            val py = (y + offsetY - slot.y) / scale
            PdfEngine.run({ d.addSignature(lib, id, slot.page.toUInt(), px, py) }) { r ->
                r.onSuccess { i ->
                    refreshSignatures {
                        selectedSig = i.toInt()
                        invalidate()
                    }
                    onSignaturesChanged?.invoke()
                }.onFailure { e -> onSignatureError?.invoke(e) }
            }
            return true
        }
        val hit = placed.lastOrNull { sigViewRect(it)?.contains(x, y) == true }
        if (hit != null) {
            selectedSig = hit.index.toInt()
            invalidate()
            return true
        }
        if (selectedSig != null) {
            selectedSig = null
            invalidate()
        }
        return false
    }

    /** Moving, resizing or removing the selected signature. true if the event was for it. */
    private fun handleSignatureTouch(e: MotionEvent): Boolean {
        if (handleDigitalBox(e)) return true
        // A mouse click places the signature waiting (taps go through the gestures).
        if (placingId != null && e.isFromSource(InputDevice.SOURCE_MOUSE) && e.actionMasked == MotionEvent.ACTION_UP) {
            placeOrSelectSignature(e.x, e.y)
            return true
        }
        val drag = sigDrag
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val i = selectedSig ?: return false
                val p = placed.getOrNull(i) ?: return false
                val vr = sigViewRect(p) ?: return false
                val fr = RectF(vr).apply { inset(-4 * density, -4 * density) }
                val d = doc ?: return false
                if (hypot(e.x - fr.right, e.y - fr.top) < handleRadius * 1.6f) {
                    selectedSig = null
                    PdfEngine.run({ d.removeSignature(i.toUInt()) }) {
                        refreshSignatures()
                        onSignaturesChanged?.invoke()
                    }
                    return true
                }
                val resize = hypot(e.x - fr.right, e.y - fr.bottom) < handleRadius * 1.6f
                if (resize || fr.contains(e.x, e.y)) {
                    val r = RectF(p.rect.left, p.rect.top, p.rect.right, p.rect.bottom)
                    sigDrag = SigDrag(i, resize, e.x, e.y, r, RectF(r))
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                drag ?: return false
                val dx = (e.x - drag.startX) / scale
                val dy = (e.y - drag.startY) / scale
                val r = drag.rect0
                drag.cur = if (drag.resize) {
                    // The top left corner stays; the proportion too.
                    val w = max(r.width() + dx, 20f)
                    RectF(r.left, r.top, r.left + w, r.top + w * r.height() / r.width())
                } else {
                    RectF(r.left + dx, r.top + dy, r.right + dx, r.bottom + dy)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drag ?: return false
                sigDrag = null
                val d = doc ?: return true
                val c = drag.cur
                if (c != drag.rect0) {
                    PdfEngine.run({ d.moveSignature(drag.index.toUInt(), PageRect(c.left, c.top, c.right, c.bottom)) }) {
                        refreshSignatures()
                        onSignaturesChanged?.invoke()
                    }
                }
                invalidate()
                return true
            }
        }
        return drag != null
    }

    // -----------------------------------------------------------------------
    // Gestures
    // -----------------------------------------------------------------------

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollContent(dx, dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            // Single page that fits the width: a horizontal swipe turns the page.
            if (layoutMode == Layout.SINGLE && contentW <= width + 1 && abs(vx) > 2 * abs(vy)) {
                if (vx < 0) nextPage() else previousPage()
                return true
            }
            scroller.fling(
                offsetX.roundToInt(), offsetY.roundToInt(), -vx.roundToInt(), -vy.roundToInt(),
                0, max(0, (contentW - width).roundToInt()), 0, max(0, (contentH - height).roundToInt()),
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (placeOrSelectSignature(e.x, e.y)) return true
            if (annotTool != null) {
                annotTap(e.x, e.y, false)
                return true
            }
            if (selection != null) clearSelection() else tap(e.x, e.y)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (annotTool != null) {
                annotTap(e.x, e.y, true)
                return true
            }
            // In the field being edited it selects a word; elsewhere it is a
            // second tap.
            if (inField(e.x, e.y)) selectFieldWord(e.x, e.y) else onSingleTapUp(e)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (annotTool != null) return
            if (inField(e.x, e.y)) startFieldSelection(e.x, e.y) else startSelection(e.x, e.y)
        }
    })

    private val scaleGestures = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaling = true
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            // Keep the point under the fingers in place.
            val a = anchorAt(detector.focusX, detector.focusY)
                fit = Fit.NONE
            scale = (scale * detector.scaleFactor).coerceIn(minScale, maxScale)
            relayout(a)
            actionMode?.invalidateContentRect()
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaling = false
            invalidate()
            notifyState()
        }
    })

    /** A finger is on the screen (the long press result arrives later). */
    private var fingerDown = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // A touch outside the editor writes it, and does nothing else.
        if (inline != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            commitInline()
            swallowGesture = true
            return true
        }
        if (swallowGesture) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowGesture = false
            return true
        }
        if (handleSignatureTouch(event)) return true
        if (handleAnnotTouch(event)) return true
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) && !isTouchpadGesture(event)) return onMouseEvent(event)
        fingerDown = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
        // Selecting in a text field after a long press.
        if (fieldDragging) {
            onFieldDrag(event)
            return true
        }
        // Dragging a selection handle (or extending the selection after a long press).
        if (dragging != null) {
            onHandleDrag(event)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val h = handleAt(event.x, event.y)
            if (h != null) {
                beginHandleDrag(h, event.x, event.y)
                return true
            }
        }
        scaleGestures.onTouchEvent(event)
        if (!scaleGestures.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            offsetX = scroller.currX.toFloat()
            offsetY = scroller.currY.toFloat()
            clampOffsets()
            actionMode?.invalidateContentRect()
            notifyState()
            postInvalidateOnAnimation()
        }
    }

    // -----------------------------------------------------------------------
    // Mouse and touchpad
    // -----------------------------------------------------------------------

    /**
     * Two-finger scroll and pinch on a touchpad: Android sends them as
     * fingers on the screen (from the mouse source), so they scroll and zoom
     * like touch gestures.
     */
    private fun isTouchpadGesture(e: MotionEvent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val c = e.classification
            if (c == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE || c == MotionEvent.CLASSIFICATION_PINCH) return true
        }
        return e.pointerCount > 1
    }

    private var mouseDown: PointF? = null
    private var mouseSelecting = false

    /**
     * Click: like a tap. Drag: selects text (in the field being edited, its
     * text). The wheel scrolls (see onGenericMotionEvent).
     */
    private fun onMouseEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (e.isButtonPressed(MotionEvent.BUTTON_PRIMARY)) {
                    requestFocus()
                    if (inField(e.x, e.y)) {
                        fieldMouseDown(e.x, e.y)
                        return true
                    }
                    mouseDown = PointF(e.x, e.y)
                    mouseSelecting = false
                } else if (e.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
                    if (inField(e.x, e.y)) showFieldActionMode(e.x, e.y) else if (selection != null) showActionMode()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (fieldMouse) {
                    fieldDragTo(e.x, e.y)
                    return true
                }
                val down = mouseDown ?: return true
                if (mouseSelecting) {
                    dragTo(e.x, e.y)
                } else if (hypot(e.x - down.x, e.y - down.y) > touchSlop) {
                    mouseSelecting = true
                    clearSelection()
                    beginMouseSelection(down, e.x, e.y)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (fieldMouse) {
                    fieldMouse = false
                    fieldRelease(e.x, e.y)
                    return true
                }
                val down = mouseDown
                mouseDown = null
                if (mouseSelecting) {
                    mouseSelecting = false
                    showActionMode()
                } else if (down != null) {
                    if (selection != null) clearSelection() else tap(e.x, e.y)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                mouseDown = null
                mouseSelecting = false
                if (fieldMouse) {
                    fieldMouse = false
                    fieldRelease(e.x, e.y)
                }
            }
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.isFromSource(InputDevice.SOURCE_CLASS_POINTER) && e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val h = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if ((e.metaState and KeyEvent.META_CTRL_ON) != 0) {
                if (v != 0f) zoomTo(scale * 1.1f.pow(v), e.x, e.y)
                return true
            }
            val step = 64 * density
            var dx = h * step
            var dy = -v * step
            if ((e.metaState and KeyEvent.META_SHIFT_ON) != 0) {
                dx = -v * step
                dy = 0f
            }
            // Single page: scrolling past its end turns the page.
            if (layoutMode == Layout.SINGLE && dy != 0f) {
                val maxY = max(0f, contentH - height)
                if (dy > 0 && offsetY >= maxY - 1) {
                    if (single < pages.size - 1) nextPage()
                    return true
                }
                if (dy < 0 && offsetY <= 1) {
                    if (single > 0) {
                        previousPage()
                        scrollContent(0f, contentH)
                    }
                    return true
                }
            }
            scrollContent(dx, dy)
            return true
        }
        return super.onGenericMotionEvent(e)
    }

    // -----------------------------------------------------------------------
    // Text selection
    // -----------------------------------------------------------------------

    private var selection: Selection? = null

    /** Selection rectangles in pixels of the page drawn at [selectionScale]. */
    private var selectionRects: List<RectF> = emptyList()
    private var selectionScale = 1f
    private var selectionToken = 0

    /** Touch selections have handles; mouse selections do not. */
    private var showHandles = false
    private var dragging: Handle? = null
    private var dragDx = 0f
    private var dragDy = 0f
    /** Word selected by the long press: dragging afterwards never shrinks it. */
    private var longPressWord: IntRange? = null
    private var longPressPoint = PointF()
    private var charQueryBusy = false
    private var pendingDrag: PointF? = null
    private var actionMode: ActionMode? = null

    private val handleLeft: Drawable?
    private val handleRight: Drawable?

    init {
        val a = context.obtainStyledAttributes(intArrayOf(android.R.attr.textSelectHandleLeft, android.R.attr.textSelectHandleRight))
        handleLeft = a.getDrawable(0)?.mutate()?.apply { setTint(accent) }
        handleRight = a.getDrawable(1)?.mutate()?.apply { setTint(accent) }
        a.recycle()
    }

    val hasSelection: Boolean get() = selection != null

    fun clearSelection() {
        pressedMark = null
        markColors?.dismiss()
        selection = null
        selectionRects = emptyList()
        selectionToken++
        dragging = null
        longPressWord = null
        pendingDrag = null
        actionMode?.finish()
        actionMode = null
        invalidate()
    }

    /** Character at (x, y) of the view on [page], or -1, delivered on the UI thread. */
    private fun charAt(page: Int, x: Float, y: Float, then: (Int) -> Unit) {
        val d = doc ?: return
        val slot = slotOf(page) ?: return
        val p = pages[page]
        val s = scale
        val lx = (x - (slot.x - offsetX)).toDouble()
        val ly = (y - (slot.y - offsetY)).toDouble()
        PdfEngine.run({ d.textCharAt(page.toUInt(), (p.widthPt * s).toDouble(), (p.heightPt * s).toDouble(), lx, ly) }) { r ->
            if (d === doc) then(r.getOrDefault(-1))
        }
    }

    /**
     * Long press: selects the word under the finger; moving then extends it.
     * On a mark, the selection's toolbar also offers its colour and removing it.
     */
    private fun startSelection(x: Float, y: Float) {
        val d = doc ?: return
        val slot = slotAt(x, y) ?: return
        val page = slot.page
        val p = toPagePoints(page, x, y) ?: return
        val marks = canEditMarks && !readOnly
        charAt(page, x, y) { c ->
            if (c < 0) return@charAt
            PdfEngine.run({ d.textWordAt(page.toUInt(), c) to (if (marks) d.markupAt(page.toUInt(), p.x, p.y) else null) }) { r ->
                val (w, mark) = r.getOrNull() ?: return@run
                if (d !== doc || w.count <= 0) return@run
                clearSelection()
                pressedMark = mark
                selection = Selection(page, w.start, w.start + w.count - 1)
                showHandles = true
                requestSelectionRects()
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                if (fingerDown) {
                    // The same gesture keeps going: moving the finger extends it.
                    dragging = Handle.END
                    longPressWord = w.start..(w.start + w.count - 1)
                    longPressPoint = PointF(x, y)
                    dragDx = 0f
                    dragDy = 0f
                } else {
                    showActionMode()
                }
            }
        }
    }

    private fun beginMouseSelection(down: PointF, x: Float, y: Float) {
        val slot = slotAt(down.x, down.y) ?: return
        charAt(slot.page, down.x, down.y) { c ->
            if (c < 0 || !mouseSelecting) return@charAt
            selection = Selection(slot.page, c, c)
            showHandles = false
            requestSelectionRects()
            dragTo(x, y)
        }
    }

    /** Moves the selection's free end to the character at (x, y). */
    private fun dragTo(x: Float, y: Float) {
        val sel = selection ?: return
        if (charQueryBusy) {
            pendingDrag = PointF(x, y)
            return
        }
        charQueryBusy = true
        charAt(sel.page, x, y) { c ->
            charQueryBusy = false
            if (sel === selection && c >= 0) {
                val w = longPressWord
                // After a long press the selection always includes the word.
                val (anchor, focus) = when {
                    w == null -> sel.anchor to c
                    c >= w.first -> w.first to max(c, w.last)
                    else -> w.last to c
                }
                if (anchor != sel.anchor || focus != sel.focus) {
                    sel.anchor = anchor
                    sel.focus = focus
                    requestSelectionRects()
                }
            }
            pendingDrag?.let {
                pendingDrag = null
                dragTo(it.x, it.y)
            }
        }
    }

    private fun requestSelectionRects() {
        val d = doc ?: return
        val sel = selection ?: return
        val p = pages.getOrNull(sel.page) ?: return
        val s = scale
        val token = ++selectionToken
        PdfEngine.run({
            d.textRects(sel.page.toUInt(), (p.widthPt * s).toDouble(), (p.heightPt * s).toDouble(), sel.start, sel.end - sel.start + 1)
        }) { r ->
            if (token != selectionToken) return@run
            selectionRects = r.getOrNull().orEmpty().map { RectF(it.left, it.top, it.right, it.bottom) }
            selectionScale = s
            actionMode?.invalidateContentRect()
            invalidate()
        }
    }

    /** Selection rectangles on the view. */
    private fun selectionOnScreen(): List<RectF> {
        val sel = selection ?: return emptyList()
        val slot = slotOf(sel.page) ?: return emptyList()
        val f = scale / selectionScale
        val l = slot.x - offsetX
        val t = slot.y - offsetY
        return selectionRects.map { RectF(l + it.left * f, t + it.top * f, l + it.right * f, t + it.bottom * f) }
    }

    private fun handleBounds(h: Handle, rects: List<RectF>): Rect? {
        val d = (if (h == Handle.START) handleLeft else handleRight) ?: return null
        val r = (if (h == Handle.START) rects.firstOrNull() else rects.lastOrNull()) ?: return null
        val w = d.intrinsicWidth
        val x = if (h == Handle.START) r.left else r.right
        // The hotspot is the top corner next to the text.
        val left = if (h == Handle.START) x - w * 3 / 4f else x - w / 4f
        return Rect(left.roundToInt(), r.bottom.roundToInt(), (left + w).roundToInt(), (r.bottom + d.intrinsicHeight).roundToInt())
    }

    private fun drawSelection(canvas: Canvas) {
        if (selection == null) return
        val rects = selectionOnScreen()
        for (r in rects) canvas.drawRect(r, selectionPaint)
        if (!showHandles) return
        for (h in Handle.entries) {
            val d = (if (h == Handle.START) handleLeft else handleRight) ?: continue
            val b = handleBounds(h, rects) ?: continue
            d.bounds = b
            d.draw(canvas)
        }
    }

    private fun handleAt(x: Float, y: Float): Handle? {
        if (selection == null || !showHandles) return null
        val rects = selectionOnScreen()
        val slop = 8 * density
        return Handle.entries.firstOrNull { h ->
            val b = handleBounds(h, rects) ?: return@firstOrNull false
            x >= b.left - slop && x <= b.right + slop && y >= b.top - slop && y <= b.bottom + slop
        }
    }

    private fun beginHandleDrag(h: Handle, x: Float, y: Float) {
        val sel = selection ?: return
        val rects = selectionOnScreen()
        val line = (if (h == Handle.START) rects.firstOrNull() else rects.lastOrNull()) ?: return
        // The other end stays; the finger moves this one.
        sel.anchor = if (h == Handle.START) sel.end else sel.start
        sel.focus = if (h == Handle.START) sel.start else sel.end
        dragging = h
        longPressWord = null
        dragDx = x - (if (h == Handle.START) line.left else line.right)
        dragDy = y - line.centerY()
        actionMode?.finish()
        parent?.requestDisallowInterceptTouchEvent(true)
    }

    private fun onHandleDrag(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                // A finger held still after the long press does not move the end.
                if (longPressWord != null && hypot(e.x - longPressPoint.x, e.y - longPressPoint.y) < touchSlop) return
                actionMode?.finish()
                dragTo(e.x - dragDx, e.y - dragDy)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = null
                longPressWord = null
                showActionMode()
            }
        }
    }

    private fun selectAllOnPage() {
        val d = doc ?: return
        val sel = selection ?: return
        PdfEngine.run({ d.textCharCount(sel.page.toUInt()) }) { r ->
            val n = r.getOrDefault(0)
            if (sel !== selection || n <= 0) return@run
            sel.anchor = 0
            sel.focus = n - 1
            requestSelectionRects()
        }
    }

    /** Copies the selected text. False if nothing is selected. */
    fun copySelection(): Boolean {
        val d = doc ?: return false
        val sel = selection ?: return false
        PdfEngine.run({ d.textRange(sel.page.toUInt(), sel.start, sel.end - sel.start + 1) }) { r ->
            toClipboard(r.getOrNull().orEmpty())
        }
        return true
    }

    private fun toClipboard(text: String) {
        if (text.isEmpty()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(null, text))
        // Android 13+ confirms the copy itself.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showActionMode() {
        if (selection == null) return
        actionMode?.let {
            it.invalidateContentRect()
            return
        }
        actionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_COPY, 0, android.R.string.copy)
                menu.add(Menu.NONE, MENU_SELECT_ALL, 1, android.R.string.selectAll)
                pressedMark?.let { m ->
                    menu.add(Menu.NONE, MENU_MARK_COLOR, 2, R.string.mark_color)
                    val remove = when (m.kind) {
                        AnnotationKind.UNDERLINE -> R.string.mark_remove_underline
                        AnnotationKind.STRIKE_OUT -> R.string.mark_remove_strikeout
                        else -> R.string.mark_remove_highlight
                    }
                    menu.add(Menu.NONE, MENU_MARK_REMOVE, 3, remove)
                }
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    MENU_COPY -> {
                        copySelection()
                        clearSelection()
                    }
                    MENU_SELECT_ALL -> selectAllOnPage()
                    MENU_MARK_COLOR -> pressedMark?.let { showMarkColors(it) }
                    MENU_MARK_REMOVE -> pressedMark?.let { removeMark(it) }
                }
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (actionMode === mode) actionMode = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val rects = selectionOnScreen()
                if (rects.isEmpty()) return super.onGetContentRect(mode, view, outRect)
                val u = RectF(rects[0])
                for (r in rects) u.union(r)
                u.intersect(0f, 0f, width.toFloat(), height.toFloat())
                u.roundOut(outRect)
            }
        }, ActionMode.TYPE_FLOATING)
    }

    // -----------------------------------------------------------------------
    // Form input
    // -----------------------------------------------------------------------

    private fun tap(x: Float, y: Float) {
        if (doc == null || slotAt(x, y) == null) return
        if (readOnly) {
            // A document that cannot be edited: only its links.
            sendPointer(x, y, onPageUnder = true, linksOnly = true) { p, w, h, lx, ly -> followLink(p, w, h, lx, ly) }
            return
        }
        editAnchor = anchorAt(x, y)
        requestFocus()
        commitComposing()
        fieldActionMode?.finish()
        sendPointer(x, y, onPageUnder = true) { p, w, h, lx, ly -> tap(p, w, h, lx, ly) }
    }

    /**
     * Sends a pointer event at (x, y) of the view, on the page of the field
     * being edited (or, with [onPageUnder], the page under the point), and
     * remembers where the text field that gets the cursor is. Only
     * [linksOnly] events reach a read-only document.
     */
    private fun sendPointer(
        x: Float,
        y: Float,
        onPageUnder: Boolean = false,
        fromUser: Boolean = true,
        linksOnly: Boolean = false,
        then: (() -> Unit)? = null,
        event: PdfDocument.(UInt, Double, Double, Double, Double) -> InputResult,
    ) {
        if (readOnly && !linksOnly) return
        val d = doc ?: return
        val page = (if (onPageUnder) slotAt(x, y)?.page else field?.first) ?: return
        val slot = slotOf(page) ?: return
        val p = pages[page]
        val s = scale
        val pageW = (p.widthPt * s).toDouble()
        val pageH = (p.heightPt * s).toDouble()
        val lx = (x - (slot.x - offsetX)).toDouble()
        val ly = (y - (slot.y - offsetY)).toDouble()
        PdfEngine.run({ d.event(page.toUInt(), pageW, pageH, lx, ly) }) { r ->
            if (d !== doc) return@run
            r.onSuccess {
                it.field?.let { f -> field = page to RectF(f.left / s, f.top / s, f.right / s, f.bottom / s) }
                handleResult(it, fromUser)
            }
            then?.invoke()
        }
    }

    /** Sends an input to the form and handles its result on the UI thread. */
    private fun send(block: () -> InputResult) {
        if (readOnly) return
        PdfEngine.run(block) { r -> r.onSuccess { handleResult(it, true) } }
    }

    private fun handleResult(r: InputResult, fromUser: Boolean) {
        if (r.restructured) reloadPages() else if (r.redraw) redraw()
        editingField = r.textInput
        // The field may have moved (or another one has the cursor).
        if (!r.textInput || r.restructured) {
            field = null
            fieldActionMode?.finish()
        }
        if (fromUser) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (r.textInput) {
                requestFocus()
                imm.restartInput(this)
                imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            } else {
                editAnchor = null
                imm.hideSoftInputFromWindow(windowToken, 0)
            }
            // PDFium sometimes lays out one event later: check again.
            for (delay in longArrayOf(150, 450)) {
                main.postDelayed({ checkStructure() }, delay)
            }
            scheduleTimers()
        }
        // An internal link (or the form's script) asked for another page.
        r.gotoPage?.let { goToPage(it.toInt()) }
        onInput?.invoke(r)
    }

    private fun checkStructure() {
        val d = doc ?: return
        PdfEngine.run({ d.checkStructure() }) { r ->
            if (d !== doc) return@run
            r.onSuccess { if (it.restructured) reloadPages() }
        }
    }

    private var timersScheduled = false

    /** Runs PDFium's timers (caret blink, delayed scripts) while there are any. */
    private fun scheduleTimers() {
        val d = doc ?: return
        if (timersScheduled) return
        timersScheduled = true
        PdfEngine.run({ d.processTimers() }) { r ->
            timersScheduled = false
            val next = r.getOrNull() ?: return@run
            if (d !== doc) return@run
            redraw()
            main.postDelayed({ scheduleTimers() }, next.toLong().coerceIn(30, 1000))
        }
    }

    /** Commits the field being edited (before saving). */
    fun commitField(after: () -> Unit) {
        val d = doc ?: return after()
        commitComposing()
        PdfEngine.run({ d.killFocus() }) { r ->
            r.onSuccess { handleResult(it, false) }
            after()
        }
    }

    private fun typeText(text: String) {
        val d = doc ?: return
        if (text.isEmpty()) return
        fieldActionMode?.finish()
        send { d.typeText(text) }
    }

    private fun pressKey(key: Key, shift: Boolean = false, ctrl: Boolean = false) {
        val d = doc ?: return
        fieldActionMode?.finish()
        send { d.keyWith(key, shift, ctrl) }
    }

    private fun commitComposing() {
        composing = ""
    }

    // -----------------------------------------------------------------------
    // Keyboard
    // -----------------------------------------------------------------------

    override fun onCheckIsTextEditor(): Boolean = doc != null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Without suggestions most keyboards send each character directly.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_DONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                replaceComposing(text.toString())
                composing = ""
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                // Keyboards that compose words: the form receives the text as it
                // is composed, replacing the previous version.
                replaceComposing(text.toString())
                composing = text.toString()
                return true
            }

            override fun finishComposingText(): Boolean {
                composing = ""
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { pressKey(Key.BACKSPACE) }
                repeat(afterLength) { pressKey(Key.DELETE) }
                return true
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                pressKey(Key.TAB)
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) onKeyDown(event.keyCode, event)
                return true
            }
        }
    }

    /** Replaces the text being composed with [text] in the form. */
    private fun replaceComposing(text: String) {
        val common = composing.commonPrefixWith(text)
        repeat(composing.length - common.length) { pressKey(Key.BACKSPACE) }
        typeText(text.substring(common.length))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN -> {
                scrollByScreen(1)
                return true
            }
            KeyEvent.KEYCODE_PAGE_UP -> {
                scrollByScreen(-1)
                return true
            }
            KeyEvent.KEYCODE_ESCAPE -> if (selection != null) {
                clearSelection()
                return true
            }
        }
        // Shortcuts belong to the activity.
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return super.onKeyDown(keyCode, event)
        val key = keyFor(keyCode)
        if (key != null && doc != null) {
            // Shift with the arrows, Home or End selects.
            pressKey(key, shift = event.isShiftPressed)
            return true
        }
        val c = event.unicodeChar
        if (c != 0 && doc != null) {
            typeText(String(Character.toChars(c)))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun keyFor(keyCode: Int): Key? = when (keyCode) {
        KeyEvent.KEYCODE_DEL -> Key.BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> Key.DELETE
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Key.ENTER
        KeyEvent.KEYCODE_TAB -> Key.TAB
        KeyEvent.KEYCODE_ESCAPE -> Key.ESCAPE
        KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT
        KeyEvent.KEYCODE_DPAD_UP -> Key.UP
        KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN
        KeyEvent.KEYCODE_MOVE_HOME -> Key.HOME
        KeyEvent.KEYCODE_MOVE_END -> Key.END
        else -> null
    }

    /**
     * Ctrl shortcuts while a text field has the cursor: select all, copy,
     * cut, paste, and moving by words or to the start or end. False if no
     * field is being edited or the shortcut is not one of these.
     */
    fun fieldShortcut(keyCode: Int, ch: Char, shift: Boolean): Boolean {
        if (!editingField || doc == null) return false
        when (ch) {
            'a' -> fieldSelectAll()
            'c' -> fieldCopy(cut = false)
            'x' -> fieldCopy(cut = true)
            'v' -> fieldPaste()
            else -> {
                val key = keyFor(keyCode)?.takeIf { it != Key.TAB && it != Key.ENTER && it != Key.ESCAPE } ?: return false
                pressKey(key, shift, ctrl = true)
            }
        }
        return true
    }

    // -----------------------------------------------------------------------
    // Selection in the text field being edited
    // -----------------------------------------------------------------------

    /** The text field with the cursor: its page and rectangle in points. */
    private var field: Pair<Int, RectF>? = null

    /** A text field has the cursor (the keyboard types into the form). */
    var editingField = false
        private set

    /** Moving the finger after a long press selects in the field. */
    private var fieldDragging = false
    private var fieldMoved = false
    private val fieldPressPoint = PointF()

    /** The mouse button is down in the field. */
    private var fieldMouse = false
    private var lastFieldClick = 0L
    private val lastFieldClickPoint = PointF()

    private var fieldDragBusy = false
    private var fieldDragPending: PointF? = null

    private var fieldActionMode: ActionMode? = null
    private val fieldMenuPoint = PointF()

    private fun endFieldEditing() {
        field = null
        editingField = false
        fieldDragging = false
        fieldMouse = false
        fieldActionMode?.finish()
    }

    /** The keyboard forgets the word it was composing: the text changes under it. */
    private fun resetKeyboard() {
        commitComposing()
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(this)
    }

    /** (x, y) of the view is on the text field being edited. */
    private fun inField(x: Float, y: Float): Boolean {
        val (page, r) = field ?: return false
        val slot = slotOf(page) ?: return false
        val l = slot.x - offsetX
        val t = slot.y - offsetY
        return x >= l + r.left * scale && x <= l + r.right * scale && y >= t + r.top * scale && y <= t + r.bottom * scale
    }

    /** Long press in the field: the cursor goes there and moving the finger selects. */
    private fun startFieldSelection(x: Float, y: Float) {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        fieldActionMode?.finish()
        resetKeyboard()
        fieldPressPoint.set(x, y)
        fieldMoved = false
        if (!fingerDown) {
            selectFieldWord(x, y)
            return
        }
        fieldDragging = true
        parent?.requestDisallowInterceptTouchEvent(true)
        sendPointer(x, y, fromUser = false) { p, w, h, lx, ly -> press(p, w, h, lx, ly) }
    }

    private fun onFieldDrag(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                // A finger held still after the long press selects the word.
                if (!fieldMoved && hypot(e.x - fieldPressPoint.x, e.y - fieldPressPoint.y) < touchSlop) return
                fieldMoved = true
                fieldDragTo(e.x, e.y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                fieldDragging = false
                if (fieldMoved) {
                    fieldRelease(e.x, e.y) { showFieldActionMode(e.x, e.y) }
                } else {
                    fieldRelease(fieldPressPoint.x, fieldPressPoint.y) { selectFieldWord(fieldPressPoint.x, fieldPressPoint.y) }
                }
            }
        }
    }

    private fun fieldMouseDown(x: Float, y: Float) {
        fieldActionMode?.finish()
        resetKeyboard()
        val now = System.currentTimeMillis()
        val double = now - lastFieldClick < ViewConfiguration.getDoubleTapTimeout() &&
            hypot(x - lastFieldClickPoint.x, y - lastFieldClickPoint.y) < touchSlop
        lastFieldClick = if (double) 0L else now
        lastFieldClickPoint.set(x, y)
        if (double) {
            sendPointer(x, y, fromUser = false) { p, w, h, lx, ly -> doubleTap(p, w, h, lx, ly) }
            return
        }
        fieldMouse = true
        sendPointer(x, y) { p, w, h, lx, ly -> press(p, w, h, lx, ly) }
    }

    /** Moves the end of the selection; one move at a time, the latest wins. */
    private fun fieldDragTo(x: Float, y: Float) {
        if (fieldDragBusy) {
            fieldDragPending = PointF(x, y)
            return
        }
        fieldDragBusy = true
        sendPointer(x, y, fromUser = false, then = {
            fieldDragBusy = false
            fieldDragPending?.let {
                fieldDragPending = null
                fieldDragTo(it.x, it.y)
            }
        }) { p, w, h, lx, ly -> drag(p, w, h, lx, ly) }
    }

    private fun fieldRelease(x: Float, y: Float, then: (() -> Unit)? = null) {
        fieldDragPending = null
        sendPointer(x, y, fromUser = false) { p, w, h, lx, ly -> drag(p, w, h, lx, ly) }
        sendPointer(x, y, fromUser = false, then = then) { p, w, h, lx, ly -> release(p, w, h, lx, ly) }
    }

    private fun selectFieldWord(x: Float, y: Float) {
        resetKeyboard()
        sendPointer(x, y, fromUser = false, then = { showFieldActionMode(x, y) }) { p, w, h, lx, ly -> doubleTap(p, w, h, lx, ly) }
    }

    private fun fieldCopy(cut: Boolean) {
        val d = doc ?: return
        PdfEngine.run({
            val text = d.selectedText()
            text to (if (cut && text.isNotEmpty()) d.replaceSelection("") else null)
        }) { r ->
            val (text, result) = r.getOrNull() ?: return@run
            toClipboard(text)
            if (result != null && d === doc) handleResult(result, false)
        }
    }

    private fun fieldPaste() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        if (text.isNullOrEmpty()) return
        fieldReplace(text)
    }

    private fun fieldReplace(text: String) {
        val d = doc ?: return
        resetKeyboard()
        PdfEngine.run({ d.replaceSelection(text) }) { r -> r.onSuccess { if (d === doc) handleResult(it, false) } }
    }

    private fun fieldSelectAll() {
        val d = doc ?: return
        PdfEngine.run({ d.selectAllInField() }) { r -> r.onSuccess { if (d === doc) handleResult(it, false) } }
    }

    private fun showFieldActionMode(x: Float, y: Float) {
        if (!editingField) return
        fieldMenuPoint.set(x, y)
        fieldActionMode?.let {
            it.invalidateContentRect()
            return
        }
        fieldActionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, MENU_CUT, 0, android.R.string.cut)
                menu.add(Menu.NONE, MENU_COPY, 1, android.R.string.copy)
                menu.add(Menu.NONE, MENU_PASTE, 2, android.R.string.paste)
                menu.add(Menu.NONE, MENU_DELETE, 3, R.string.delete)
                menu.add(Menu.NONE, MENU_SELECT_ALL, 4, android.R.string.selectAll)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                when (item.itemId) {
                    MENU_CUT -> fieldCopy(cut = true)
                    MENU_COPY -> fieldCopy(cut = false)
                    MENU_PASTE -> fieldPaste()
                    MENU_DELETE -> fieldReplace("")
                    MENU_SELECT_ALL -> {
                        fieldSelectAll()
                        return true
                    }
                }
                mode.finish()
                return true
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (fieldActionMode === mode) fieldActionMode = null
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val r = (24 * density).roundToInt()
                val cx = fieldMenuPoint.x.roundToInt()
                val cy = fieldMenuPoint.y.roundToInt()
                outRect.set(cx - r, cy - r, cx + r, cy + r)
            }
        }, ActionMode.TYPE_FLOATING)
    }

    // -----------------------------------------------------------------------
    // Annotations
    // -----------------------------------------------------------------------

    /** What annotating does with the finger. */
    enum class AnnotTool { SELECT, HIGHLIGHT, UNDERLINE, STRIKEOUT, NOTE, TEXT, INK }

    /** Annotating with this tool (null: not annotating). */
    var annotTool: AnnotTool? = null
        set(value) {
            if (field == value) return
            commitInline()
            if (field == AnnotTool.INK) commitInk()
            field = value
            clearSelection()
            selectAnnotation(null)
            invalidate()
        }

    /** Colour of the new annotations (0xRRGGBB). */
    var annotColor = 0xFFD600
    var inkWidth = 2f

    /** Marking text with the eraser: dragging removes the mark. */
    var annotErasing = false

    /** Letter size of the new texts, in points. */
    var annotFontSize = 12f

    /** An annotation was added or removed (the document changed). */
    var onAnnotChanged: (() -> Unit)? = null
    var onAnnotSelected: ((AnnotationInfo?) -> Unit)? = null
    var onAnnotError: ((Throwable) -> Unit)? = null

    var selectedAnnotation: AnnotationInfo? = null
        private set

    /** Strokes of the drawing in progress, in points of [inkPage] (x0, y0, x1, y1…). */
    private val inkStrokes = mutableListOf<MutableList<Float>>()
    private var inkPage = -1
    private var inkDrawing = false
    private var annotMultiTouch = false
    private var markupStart: PointF? = null
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val annotFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = accent
    }
    private val annotTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    val hasInk: Boolean get() = inkStrokes.isNotEmpty()

    /** (x, y) of the view in points of [page] from its top left corner. */
    private fun toPagePoints(page: Int, x: Float, y: Float): PointF? {
        val slot = slotOf(page) ?: return null
        return PointF((x - (slot.x - offsetX)) / scale, (y - (slot.y - offsetY)) / scale)
    }

    private fun annotChanged() {
        redraw()
        onAnnotChanged?.invoke()
    }

    private fun selectAnnotation(a: AnnotationInfo?) {
        if (selectedAnnotation == a) return
        selectedAnnotation = a
        onAnnotSelected?.invoke(a)
        invalidate()
    }

    /** Writes the drawing in progress as one annotation. */
    fun commitInk(then: (() -> Unit)? = null) {
        val d = doc
        if (d == null || inkStrokes.isEmpty() || inkPage < 0) {
            inkStrokes.clear()
            then?.invoke()
            return
        }
        val page = inkPage
        val w = inkWidth
        val color = annotColor
        val strokes = inkStrokes.map { InkStroke(w, it.toList()) }
        inkStrokes.clear()
        inkPage = -1
        invalidate()
        PdfEngine.run({ d.addInk(page.toUInt(), strokes, w, color.toUInt()) }) { r ->
            r.onSuccess { if (d === doc) annotChanged() }.onFailure { onAnnotError?.invoke(it) }
            then?.invoke()
        }
    }

    fun discardInk() {
        inkStrokes.clear()
        inkPage = -1
        invalidate()
    }

    fun addNote(page: Int, x: Float, y: Float, text: String) {
        val d = doc ?: return
        val color = annotColor
        PdfEngine.run({ d.addNote(page.toUInt(), x, y, text, color.toUInt()) }) { r ->
            r.onSuccess { if (d === doc) annotChanged() }.onFailure { onAnnotError?.invoke(it) }
        }
    }

    private fun addFreeText(page: Int, e: InlineEdit, text: String) {
        val d = doc ?: return
        val color = annotColor
        val size = annotFontSize
        val (x, y) = e.x to e.y
        val zone = e.zoneW > 0f
        // It stays selected: it can be placed and adjusted right away.
        PdfEngine.run({
            if (zone) {
                d.addFreeTextIn(page.toUInt(), PageRect(x, y, x + e.zoneW, y + e.zoneH), text, size, color.toUInt())
            } else {
                d.addFreeText(page.toUInt(), x, y, text, size, color.toUInt())
            }
            d.annotations(page.toUInt()).last()
        }) { r -> annotReplaced(d, r) }
    }

    fun setAnnotationText(a: AnnotationInfo, text: String) {
        val d = doc ?: return
        PdfEngine.run({ d.setAnnotationText(a.page, a.index, text) }) { r ->
            r.onSuccess {
                if (d === doc) {
                    selectAnnotation(null)
                    annotChanged()
                }
            }.onFailure { onAnnotError?.invoke(it) }
        }
    }

    /** Changes the colour of the selected mark, text or drawing. */
    fun setSelectedColor(color: Int) {
        val d = doc ?: return
        val a = selectedAnnotation ?: return
        PdfEngine.run({ d.setAnnotationColor(a.page, a.index, color.toUInt()) }) { r -> annotReplaced(d, r) }
    }

    /** Changes the letter size of the selected text. */
    fun setSelectedFontSize(size: Float) {
        val d = doc ?: return
        val a = selectedAnnotation ?: return
        PdfEngine.run({ d.setFreeTextSize(a.page, a.index, size) }) { r -> annotReplaced(d, r) }
    }

    // The mark under a long press (see canEditMarks).
    private var pressedMark: AnnotationInfo? = null
    private var markColors: PopupWindow? = null

    /** The colours for the mark of the long press, over the selection. */
    private fun showMarkColors(mark: AnnotationInfo) {
        actionMode?.finish()
        markColors?.dismiss()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = (10 * density).toInt()
            setPadding(pad, pad, pad - (8 * density).toInt(), pad)
            background = GradientDrawable().apply {
                cornerRadius = 24 * density
                setColor(MaterialColors.getColor(this@PdfPageView, com.google.android.material.R.attr.colorSurfaceContainerHigh))
            }
            elevation = 6 * density
        }
        val ring = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
        val popup = PopupWindow(row, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, true)
        for (c in AnnotationBar.COLORS) {
            row.addView(View(context).apply {
                val size = (32 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = (8 * density).toInt() }
                contentDescription = String.format("#%06X", c)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF000000.toInt() or c)
                    if (c == mark.color.toInt()) setStroke((3 * density).toInt(), ring)
                }
                setOnClickListener {
                    popup.dismiss()
                    setMarkColor(mark, c)
                }
            })
        }
        popup.elevation = 6 * density
        popup.setOnDismissListener {
            if (markColors === popup) {
                markColors = null
                clearSelection()
            }
        }
        markColors = popup
        // Centred over the selection (under it if there is no room above).
        val rects = selectionOnScreen()
        val u = RectF(rects.firstOrNull() ?: RectF(0f, 0f, width.toFloat(), 0f))
        for (r in rects) u.union(r)
        row.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val w = row.measuredWidth
        val h = row.measuredHeight
        val space = 8 * density
        val x = (loc[0] + u.centerX() - w / 2f).coerceIn(loc[0].toFloat(), (loc[0] + width - w).toFloat().coerceAtLeast(loc[0].toFloat()))
        val above = loc[1] + u.top - space - h
        val y = if (above >= loc[1]) above else loc[1] + u.bottom + space
        popup.showAtLocation(this, Gravity.NO_GRAVITY, x.roundToInt(), y.roundToInt())
    }

    private fun setMarkColor(mark: AnnotationInfo, color: Int) {
        val d = doc ?: return
        if (color == mark.color.toInt()) return clearSelection()
        PdfEngine.run({ d.setAnnotationColor(mark.page, mark.index, color.toUInt()) }) { r ->
            r.onSuccess { if (d === doc) annotChanged() }.onFailure { onAnnotError?.invoke(it) }
        }
        clearSelection()
    }

    private fun removeMark(mark: AnnotationInfo) {
        val d = doc ?: return
        PdfEngine.run({ d.removeAnnotation(mark.page, mark.index) }) { r ->
            r.onSuccess { if (d === doc) annotChanged() }.onFailure { onAnnotError?.invoke(it) }
        }
        clearSelection()
    }

    fun deleteSelectedAnnotation() {
        val d = doc ?: return
        val a = selectedAnnotation ?: return
        PdfEngine.run({ d.removeAnnotation(a.page, a.index) }) { r ->
            r.onSuccess {
                if (d === doc) {
                    selectAnnotation(null)
                    annotChanged()
                }
            }.onFailure { onAnnotError?.invoke(it) }
        }
    }

    /**
     * A tap while annotating: select an annotation or, with the note and text
     * tools, place a new one (a tap on one of theirs selects it).
     */
    private fun annotTap(x: Float, y: Float, double: Boolean) {
        val tool = annotTool ?: return
        val slot = slotAt(x, y) ?: return selectAnnotation(null)
        val p = toPagePoints(slot.page, x, y) ?: return
        if (tool != AnnotTool.SELECT && tool != AnnotTool.NOTE && tool != AnnotTool.TEXT) return
        val d = doc ?: return
        PdfEngine.run({ d.annotationAt(slot.page.toUInt(), p.x, p.y) }) { r ->
            if (d !== doc) return@run
            val a = r.getOrNull()?.takeIf {
                tool == AnnotTool.SELECT || it.kind == (if (tool == AnnotTool.NOTE) AnnotationKind.NOTE else AnnotationKind.FREE_TEXT)
            }
            selectAnnotation(a)
            lastAnnotTap = SystemClock.uptimeMillis()
            when {
                a != null -> if (double) editAnnotation(a)
                tool == AnnotTool.NOTE -> startInline(InlineEdit(slot.page, p.x, p.y, InlineKind.NOTE))
                tool == AnnotTool.TEXT -> startInline(InlineEdit(slot.page, p.x, p.y, InlineKind.TEXT))
            }
        }
    }

    private fun editAnnotation(a: AnnotationInfo) {
        if (a.kind != AnnotationKind.NOTE && a.kind != AnnotationKind.FREE_TEXT) return
        val kind = if (a.kind == AnnotationKind.NOTE) InlineKind.NOTE else InlineKind.TEXT
        startInline(InlineEdit(a.page.toInt(), a.rect.left, a.rect.top, kind, edit = a))
    }

    /** Opens the editor on the selected note or text. */
    fun editSelected() {
        selectedAnnotation?.let { editAnnotation(it) }
    }

    // -----------------------------------------------------------------------
    // Writing on the page
    // -----------------------------------------------------------------------

    private enum class InlineKind { TEXT, NOTE }

    /**
     * What is being written on the page: (x, y) is its top left corner in
     * points; [zoneW] and [zoneH], the zone marked for a new text.
     */
    private class InlineEdit(val page: Int, val x: Float, val y: Float, val kind: InlineKind, val zoneW: Float = 0f, val zoneH: Float = 0f, val edit: AnnotationInfo? = null)

    private var inline: InlineEdit? = null
    private var inlineView: EditText? = null
    private var inlineScale = 0f

    /** The editor on the page is open. */
    val writingInline: Boolean get() = inline != null
    var onInlineChanged: (() -> Unit)? = null

    /** A touch on the page closed the editor: the rest of that gesture does nothing. */
    private var swallowGesture = false

    private fun startInline(e: InlineEdit) {
        commitInline()
        val host = parent as? ViewGroup ?: return
        inline = e
        selectAnnotation(null)
        val note = e.kind == InlineKind.NOTE
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            isSingleLine = false
            gravity = Gravity.TOP or Gravity.START
            includeFontPadding = false
            setText(e.edit?.contents.orEmpty())
            setSelection(text.length)
            background = GradientDrawable().apply {
                setColor(if (note) 0xFFFFF9C4.toInt() else Color.WHITE)
                setStroke((1.5f * density).toInt(), accent)
            }
            if (note) {
                setTextColor(Color.rgb(30, 30, 30))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                val pad = (8 * density).toInt()
                setPadding(pad, pad, pad, pad)
            } else {
                setTextColor(0xFF000000.toInt() or (e.edit?.color?.toInt() ?: annotColor))
            }
        }
        inlineView = input
        inlineScale = 0f
        host.addView(input, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        placeInline()
        input.requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        input.post { imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
        input.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> revealInline() }
        onInlineChanged?.invoke()
    }

    /** Puts the editor over its place on the page, at the size of the page. */
    private fun placeInline() {
        val e = inline ?: return
        val input = inlineView ?: return
        val slot = slotOf(e.page) ?: return
        val px = slot.x - offsetX + e.x * scale
        val py = slot.y - offsetY + e.y * scale
        if (e.kind == InlineKind.NOTE) {
            val x = px + NOTE_ICON * scale + 4 * density
            val w = min((260 * density).roundToInt(), width)
            if (input.layoutParams.width != w) input.layoutParams = input.layoutParams.apply { width = w }
            input.translationX = min(x, (width - w).toFloat()).coerceAtLeast(0f)
            input.translationY = py
            return
        }
        if (scale != inlineScale) {
            inlineScale = scale
            val size = e.edit?.fontSize ?: annotFontSize
            input.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * scale)
            val pad = (FREE_TEXT_PAD * scale).roundToInt()
            input.setPadding(pad, pad, pad, pad)
            val zoned = e.zoneW > 0f || e.edit?.zone == true
            val w = if (e.zoneW > 0f) e.zoneW else e.edit?.takeIf { it.zone }?.let { it.rect.right - it.rect.left } ?: 0f
            val minH = if (e.zoneH > 0f) e.zoneH else e.edit?.let { it.rect.bottom - it.rect.top } ?: 0f
            val lp = input.layoutParams
            lp.width = if (zoned) (w * scale).roundToInt() else FrameLayout.LayoutParams.WRAP_CONTENT
            input.layoutParams = lp
            input.minimumHeight = (minH * scale).roundToInt()
            input.minHeight = (minH * scale).roundToInt()
            // Without a zone it grows with the text, up to the edge of the page.
            input.maxWidth = ((slot.w - e.x * scale).coerceAtLeast(60 * density)).roundToInt()
            input.minWidth = (min(120f * density, slot.w - e.x * scale)).roundToInt()
        }
        input.translationX = px
        input.translationY = py
    }

    /** The editor stays above the keyboard and inside the view. */
    private fun revealInline() {
        val e = inline ?: return
        val input = inlineView ?: return
        val slot = slotOf(e.page) ?: return
        val top = slot.y + e.y * scale
        val bottom = top + input.height
        val margin = 12 * density
        val want = when {
            bottom - offsetY > height - margin -> min(top - margin, bottom - height + margin)
            top - offsetY < margin -> top - margin
            else -> return
        }
        offsetY = want
        clampOffsets()
        invalidate()
    }

    /** Writes what is in the editor in the document and closes it. */
    fun commitInline() {
        val e = inline ?: return
        val text = inlineView?.text?.toString().orEmpty().trimEnd()
        closeInline()
        val page = e.page
        val edit = e.edit
        when {
            edit != null && edit.kind == AnnotationKind.FREE_TEXT && text.isEmpty() -> {
                selectAnnotation(edit)
                deleteSelectedAnnotation()
            }
            edit != null -> if (text != edit.contents) setAnnotationText(edit, text)
            text.isEmpty() -> Unit
            e.kind == InlineKind.NOTE -> addNote(page, e.x, e.y, text)
            else -> addFreeText(page, e, text)
        }
    }

    private fun closeInline() {
        val input = inlineView
        inline = null
        inlineView = null
        if (input != null) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(input.windowToken, 0)
            (input.parent as? ViewGroup)?.removeView(input)
            onInlineChanged?.invoke()
        }
    }

    /** The zone being marked with the finger, in points of [zonePage] (x0, y0, x1, y1). */
    private var zonePage = -1
    private var zoneRect: FloatArray? = null
    private var zoneDownX = 0f
    private var zoneDownY = 0f
    private var zoneMoved = false

    /** With the text tool, one finger marks the zone to write in; a tap selects or writes there. */
    private fun handleZoneTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val slot = slotAt(e.x, e.y)
                zonePage = slot?.page ?: -1
                val p = slot?.let { toPagePoints(it.page, e.x, e.y) }
                zoneRect = p?.let { floatArrayOf(it.x, it.y, it.x, it.y) }
                zoneDownX = e.x
                zoneDownY = e.y
                zoneMoved = false
            }
            MotionEvent.ACTION_MOVE -> {
                val z = zoneRect ?: return
                if (!zoneMoved && hypot(e.x - zoneDownX, e.y - zoneDownY) < touchSlop) return
                zoneMoved = true
                val p = toPagePoints(zonePage, e.x, e.y) ?: return
                val info = pages.getOrNull(zonePage) ?: return
                z[2] = p.x.coerceIn(0f, info.widthPt)
                z[3] = p.y.coerceIn(0f, info.heightPt)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                val z = zoneRect
                zoneRect = null
                invalidate()
                if (z == null) return
                val w = abs(z[2] - z[0])
                val h = abs(z[3] - z[1])
                if (zoneMoved && w >= MIN_ZONE_W && h >= MIN_ZONE_H) {
                    startInline(InlineEdit(zonePage, min(z[0], z[2]), min(z[1], z[3]), InlineKind.TEXT, w, h))
                } else if (!zoneMoved) {
                    annotTap(e.x, e.y, false)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                zoneRect = null
                invalidate()
            }
        }
    }

    /** The annotation being moved or resized; it is written when released. */
    private class AnnotDrag(val resize: Boolean, val startX: Float, val startY: Float, val rect0: RectF, var cur: RectF, var moved: Boolean = false)

    private var annotDrag: AnnotDrag? = null
    private var lastAnnotTap = 0L

    private val AnnotationKind.canMove get() = this == AnnotationKind.NOTE || this == AnnotationKind.FREE_TEXT || this == AnnotationKind.INK
    private val AnnotationKind.canResize get() = this == AnnotationKind.FREE_TEXT || this == AnnotationKind.INK

    /** Frame of [r] (in points of the page of [a]) on the view. */
    private fun annotFrame(a: AnnotationInfo, r: RectF): RectF? {
        val slot = slotOf(a.page.toInt()) ?: return null
        val l = slot.x - offsetX
        val t = slot.y - offsetY
        val m = 4 * density
        return RectF(l + r.left * scale - m, t + r.top * scale - m, l + r.right * scale + m, t + r.bottom * scale + m)
    }

    /**
     * Moving the selected annotation (dragging inside its frame) or resizing
     * it (the corner). Anywhere else the finger scrolls as usual, so an
     * annotation is selected with a tap before dragging it. True if the event
     * was used here.
     */
    private fun handleAnnotDrag(e: MotionEvent): Boolean {
        val drag = annotDrag
        if (e.pointerCount > 1) {
            if (drag != null) {
                annotDrag = null
                invalidate()
            }
            return false
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val a = selectedAnnotation?.takeIf { it.kind.canMove } ?: return false
                val r = RectF(a.rect.left, a.rect.top, a.rect.right, a.rect.bottom)
                val fr = annotFrame(a, r) ?: return false
                val resize = a.kind.canResize && hypot(e.x - fr.right, e.y - fr.bottom) < handleRadius * 1.6f
                if (!resize && !fr.contains(e.x, e.y)) return false
                annotDrag = AnnotDrag(resize, e.x, e.y, r, RectF(r))
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                drag ?: return false
                val a = selectedAnnotation ?: return true
                if (!drag.moved && hypot(e.x - drag.startX, e.y - drag.startY) < touchSlop) return true
                drag.moved = true
                val dx = (e.x - drag.startX) / scale
                val dy = (e.y - drag.startY) / scale
                val r = drag.rect0
                val p = pages.getOrNull(a.page.toInt()) ?: return true
                val c = if (drag.resize) {
                    // The top left corner stays; the proportion too.
                    val w = max(r.width() + dx, 20f)
                    RectF(r.left, r.top, r.left + w, r.top + w * r.height() / r.width())
                } else {
                    RectF(r.left + dx, r.top + dy, r.right + dx, r.bottom + dy)
                }
                // Inside the page.
                c.offset(max(-c.left, min(0f, p.widthPt - c.right)), max(-c.top, min(0f, p.heightPt - c.bottom)))
                drag.cur = c
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drag ?: return false
                annotDrag = null
                val a = selectedAnnotation
                val d = doc
                if (a != null && d != null && e.actionMasked == MotionEvent.ACTION_UP) {
                    if (drag.moved) {
                        val c = drag.cur
                        PdfEngine.run({ d.setAnnotationRect(a.page, a.index, PageRect(c.left, c.top, c.right, c.bottom)) }) { r -> annotReplaced(d, r) }
                    } else {
                        // A second tap on it edits its text.
                        val now = SystemClock.uptimeMillis()
                        if (now - lastAnnotTap < ViewConfiguration.getDoubleTapTimeout() + 100) editAnnotation(a)
                        lastAnnotTap = now
                    }
                }
                invalidate()
                return true
            }
        }
        return drag != null
    }

    /** An annotation was made again (moved, another colour…): it stays selected. */
    private fun annotReplaced(d: PdfDocument, r: Result<AnnotationInfo>) {
        r.onSuccess {
            if (d === doc) {
                selectAnnotation(it)
                annotChanged()
            }
        }.onFailure { onAnnotError?.invoke(it) }
    }

    /**
     * Marking text and drawing take the finger (two fingers still scroll
     * and zoom). True if the event was used here.
     */
    private fun handleAnnotTouch(e: MotionEvent): Boolean {
        val tool = annotTool ?: return false
        if (handleAnnotDrag(e)) return true
        val zones = tool == AnnotTool.TEXT
        val markup = tool == AnnotTool.HIGHLIGHT || tool == AnnotTool.UNDERLINE || tool == AnnotTool.STRIKEOUT
        if (!markup && !zones && tool != AnnotTool.INK) return false
        if (e.actionMasked == MotionEvent.ACTION_DOWN) annotMultiTouch = false
        if (e.pointerCount > 1 || annotMultiTouch) {
            // Two fingers: scroll and zoom; what the first one started is dropped.
            if (!annotMultiTouch) {
                annotMultiTouch = true
                if (inkDrawing) {
                    inkDrawing = false
                    inkStrokes.removeLastOrNull()
                }
                markupStart = null
                zoneRect = null
                clearSelection()
            }
            scaleGestures.onTouchEvent(e)
            return true
        }
        if (zones) {
            handleZoneTouch(e)
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val slot = slotAt(e.x, e.y) ?: return true
                if (markup) {
                    markupStart = PointF(e.x, e.y)
                    clearSelection()
                    charAt(slot.page, e.x, e.y) { c ->
                        if (c < 0 || markupStart == null) return@charAt
                        selection = Selection(slot.page, c, c)
                        showHandles = false
                        requestSelectionRects()
                    }
                } else {
                    if (inkPage >= 0 && inkPage != slot.page) commitInk()
                    val p = toPagePoints(slot.page, e.x, e.y) ?: return true
                    inkPage = slot.page
                    inkStrokes.add(mutableListOf(p.x, p.y))
                    inkDrawing = true
                    invalidate()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (markup) {
                    if (markupStart != null && selection != null) dragTo(e.x, e.y)
                } else if (inkDrawing) {
                    val s = inkStrokes.lastOrNull() ?: return true
                    for (h in 0 until e.historySize) addInkPoint(s, e.getHistoricalX(h), e.getHistoricalY(h))
                    addInkPoint(s, e.x, e.y)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                if (markup) {
                    markupStart = null
                    commitMarkup(tool)
                } else {
                    inkDrawing = false
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                markupStart = null
                inkDrawing = false
                clearSelection()
            }
        }
        return true
    }

    private fun addInkPoint(s: MutableList<Float>, x: Float, y: Float) {
        val p = toPagePoints(inkPage, x, y) ?: return
        val n = s.size
        // Not points almost on top of each other (half a point of the page).
        if (n >= 2 && hypot(p.x - s[n - 2], p.y - s[n - 1]) < 0.5f) return
        s.add(p.x)
        s.add(p.y)
    }

    private fun commitMarkup(tool: AnnotTool) {
        val d = doc ?: return
        val sel = selection ?: return
        val kind = when (tool) {
            AnnotTool.HIGHLIGHT -> AnnotationKind.HIGHLIGHT
            AnnotTool.UNDERLINE -> AnnotationKind.UNDERLINE
            else -> AnnotationKind.STRIKE_OUT
        }
        val color = annotColor
        val erasing = annotErasing
        val (page, start, count) = Triple(sel.page.toUInt(), sel.start, sel.end - sel.start + 1)
        // Wait for the character under the finger (the selection may still grow).
        PdfEngine.run({ if (erasing) d.removeMarkup(page, kind, start, count) else d.addMarkup(page, kind, start, count, color.toUInt()).let { true } }) { r ->
            if (sel === selection) clearSelection()
            r.onSuccess { if (d === doc && it) annotChanged() }.onFailure { onAnnotError?.invoke(it) }
        }
    }

    /** The drawing in progress and the frame of the selected annotation. */
    private fun drawAnnotOverlay(canvas: Canvas) {
        placeInline()
        if (annotTool == null) return
        zoneRect?.let { z ->
            slotOf(zonePage)?.let { slot ->
                val l = slot.x - offsetX
                val t = slot.y - offsetY
                val r = RectF(l + min(z[0], z[2]) * scale, t + min(z[1], z[3]) * scale, l + max(z[0], z[2]) * scale, t + max(z[1], z[3]) * scale)
                annotFramePaint.strokeWidth = 1.5f * density
                annotFramePaint.style = Paint.Style.FILL
                annotFramePaint.alpha = 40
                canvas.drawRect(r, annotFramePaint)
                annotFramePaint.style = Paint.Style.STROKE
                annotFramePaint.alpha = 255
                canvas.drawRect(r, annotFramePaint)
            }
        }
        if (inkStrokes.isNotEmpty()) {
            val slot = slotOf(inkPage)
            if (slot != null) {
                val l = slot.x - offsetX
                val t = slot.y - offsetY
                inkPaint.color = Color.rgb((annotColor shr 16) and 0xFF, (annotColor shr 8) and 0xFF, annotColor and 0xFF)
                inkPaint.strokeWidth = max(1f, inkWidth * scale)
                for (s in inkStrokes) {
                    if (s.size == 2) {
                        canvas.drawPoint(l + s[0] * scale, t + s[1] * scale, inkPaint)
                        continue
                    }
                    val path = android.graphics.Path()
                    path.moveTo(l + s[0] * scale, t + s[1] * scale)
                    var i = 2
                    while (i + 1 < s.size) {
                        path.lineTo(l + s[i] * scale, t + s[i + 1] * scale)
                        i += 2
                    }
                    canvas.drawPath(path, inkPaint)
                }
            }
        }
        val a = selectedAnnotation ?: return
        val drag = annotDrag?.takeIf { it.moved }
        val r = drag?.cur ?: RectF(a.rect.left, a.rect.top, a.rect.right, a.rect.bottom)
        val fr = annotFrame(a, r) ?: return
        annotFramePaint.strokeWidth = 2 * density
        if (drag != null) {
            annotFramePaint.style = Paint.Style.FILL
            annotFramePaint.alpha = 50
            canvas.drawRoundRect(fr, 3 * density, 3 * density, annotFramePaint)
            annotFramePaint.style = Paint.Style.STROKE
            annotFramePaint.alpha = 255
            // A text is seen while it is dragged (in the font of the interface).
            if (a.kind == AnnotationKind.FREE_TEXT) {
                val k = r.width() / drag.rect0.width() * scale
                annotTextPaint.textSize = a.fontSize * k
                annotTextPaint.color = 0xFF000000.toInt() or a.color.toInt()
                val slot = slotOf(a.page.toInt())
                if (slot != null) {
                    a.contents.lines().forEachIndexed { i, line ->
                        canvas.drawText(line, slot.x - offsetX + (r.left + 3 * r.width() / drag.rect0.width()) * scale, fr.top + 4 * density + 3 * k + (i + 1) * a.fontSize * 1.25f * k - 0.25f * a.fontSize * k, annotTextPaint)
                    }
                }
            }
        }
        canvas.drawRoundRect(fr, 3 * density, 3 * density, annotFramePaint)
        if (a.kind.canResize) canvas.drawCircle(fr.right, fr.bottom, handleRadius * 0.75f, sigHandlePaint)
    }

    companion object {
        private const val TILE_W = 1024
        private const val TILE_H = 512
        private const val MENU_COPY = 1
        private const val MENU_SELECT_ALL = 2
        private const val MENU_CUT = 3
        private const val MENU_PASTE = 4
        private const val MENU_DELETE = 5

        /** Inner margin of a free text and side of a note's icon, in points (those of the core). */
        private const val FREE_TEXT_PAD = 3f
        private const val NOTE_ICON = 20f

        /** The least to drag to mark a zone, in points. */
        private const val MIN_ZONE_W = 30f
        /** The smallest box (in points) of a digital signature drawn with the finger. */
        private const val DIGITAL_BOX_MIN_W = 40f
        private const val DIGITAL_BOX_MIN_H = 16f
        private const val MIN_ZONE_H = 8f
        private const val MENU_MARK_COLOR = 6
        private const val MENU_MARK_REMOVE = 7

        /** Zoom levels of the zoom in/out buttons, in percent. */
        val ZOOM_STEPS = intArrayOf(10, 25, 33, 50, 67, 75, 90, 100, 110, 125, 150, 175, 200, 250, 300, 400, 500, 600, 800)
    }
}

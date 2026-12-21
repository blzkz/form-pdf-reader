package io.github.blzkz.formpdfreader

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.SuperscriptSpan
import android.text.style.TabStopSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.CircularProgressIndicator
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import uniffi.form_pdf_reader_ffi.PageRect
import uniffi.form_pdf_reader_ffi.PdfDocument
import uniffi.form_pdf_reader_ffi.ReadingBlock
import uniffi.form_pdf_reader_ffi.ReadingKind

/**
 * The reading mode: the text of the PDF laid out again for the width of the
 * screen, one block after another (the core finds the paragraphs, headings,
 * lists and columns; figures, tables and formulas are shown as pictures of
 * the page). It only reads the document, a page at a time as they are
 * needed: the pages near the one being read first.
 */
@SuppressLint("ViewConstructor")
class ReadingView(context: Context, private val doc: PdfDocument, private val pageCount: Int, startPage: Int) : RecyclerView(context) {
    /** The page at the top changed, or more pages were read. */
    var onStateChanged: (() -> Unit)? = null
    var onOpenUri: ((String) -> Unit)? = null

    /** Reading on (scrolling down): the floating buttons would cover the text. */
    var readingOn = false
        private set

    /** What the list shows. */
    private sealed class Item(val page: Int) {
        /** Where a page starts. */
        class Mark(page: Int) : Item(page)

        /** A page not read yet. */
        class Pending(page: Int) : Item(page)
        class Text(page: Int, val block: ReadingBlock) : Item(page)
    }

    private val density = resources.displayMetrics.density
    private val items = ArrayList<Item>()
    private val pending = HashSet<Int>()
    private var loading = false
    private var closed = false
    private val layout = LinearLayoutManager(context)
    private var textSize = Prefs.readingSize(context).toFloat()
    private var serif = Prefs.readingSerif(context)

    private val images = object : LruCache<ReadingBlock, Bitmap>((Runtime.getRuntime().maxMemory() / 10).toInt()) {
        override fun sizeOf(key: ReadingBlock, value: Bitmap) = value.byteCount
    }

    private val colorText = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurface, Color.BLACK)
    private val colorDim = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.DKGRAY)
    private val colorLink = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
    private val colorCode = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.LTGRAY)

    init {
        layoutManager = layout
        // Changing the items while reading must not move nor fade anything.
        itemAnimator = null
        clipToPadding = false
        isVerticalScrollBarEnabled = true
        setBackgroundColor(MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurface, Color.WHITE))
        for (p in 0 until pageCount) {
            items += Item.Pending(p)
            pending += p
        }
        adapter = Blocks()
        layout.scrollToPositionWithOffset(startPage.coerceIn(0, max(0, pageCount - 1)), 0)
        addOnScrollListener(object : OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                // Back at a move up, and at the end.
                if (dy > 0) readingOn = canScrollVertically(1) else if (dy < 0) readingOn = false
                loadNext()
                onStateChanged?.invoke()
            }
        })
        loadNext(startPage)
    }

    /** The page being read: the one at the top of the screen. */
    val currentPage: Int
        get() = items.getOrNull(layout.findFirstVisibleItemPosition())?.page ?: 0

    fun goToPage(page: Int) {
        val target = page.coerceIn(0, pageCount - 1)
        stopScroll()
        layout.scrollToPositionWithOffset(items.indexOfFirst { it.page == target }.coerceAtLeast(0), 0)
        loadNext(target)
        post { onStateChanged?.invoke() }
    }

    /** No longer shown: what is still being read is dropped. */
    fun close() {
        closed = true
        images.evictAll()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // On wide screens, a column of a comfortable width in the middle.
        val side = max(20 * density, (w - 680 * density) / 2).roundToInt()
        // Below, room for the floating buttons.
        setPadding(side, (12 * density).roundToInt(), side, (88 * density).roundToInt())
        if (oldw != 0 && w != oldw) refresh()
    }

    // -----------------------------------------------------------------------
    // Pages
    // -----------------------------------------------------------------------

    /** Reads the next page needed: the one being read, then those around it. */
    private fun loadNext(from: Int = currentPage) {
        if (loading || closed) return
        val next = pending.filter { it in from - BEHIND..from + AHEAD }.minByOrNull { if (it >= from) (it - from) * 2 else (from - it) * 3 } ?: return
        loading = true
        PdfEngine.run({ doc.readingPage(next.toUInt()) }) { r ->
            loading = false
            if (closed) return@run
            pending -= next
            show(next, r.getOrDefault(emptyList()))
            post { loadNext() }
        }
    }

    private fun show(page: Int, blocks: List<ReadingBlock>) {
        val at = items.indexOfFirst { it is Item.Pending && it.page == page }
        if (at < 0) return
        val new = ArrayList<Item>(blocks.size + 1)
        new += Item.Mark(page)
        blocks.mapTo(new) { Item.Text(page, it) }
        val before = page < currentPage
        items.removeAt(at)
        items.addAll(at, new)
        if (before) {
            // Above what is being read: that must stay where it is.
            adapter?.notifyItemRemoved(at)
            adapter?.notifyItemRangeInserted(at, new.size)
        } else {
            adapter?.notifyItemChanged(at)
            if (new.size > 1) adapter?.notifyItemRangeInserted(at + 1, new.size - 1)
        }
        onStateChanged?.invoke()
    }

    // -----------------------------------------------------------------------
    // Appearance
    // -----------------------------------------------------------------------

    fun setTextSize(sp: Int) {
        val size = sp.coerceIn(MIN_SIZE, MAX_SIZE)
        if (size == textSize.roundToInt()) return
        textSize = size.toFloat()
        Prefs.setReadingSize(context, size)
        images.evictAll()
        refresh()
    }

    fun setSerif(on: Boolean) {
        if (on == serif) return
        serif = on
        Prefs.setReadingSerif(context, on)
        refresh()
    }

    /** Draws everything again, without losing the place. */
    @SuppressLint("NotifyDataSetChanged")
    private fun refresh() {
        val at = layout.findFirstVisibleItemPosition()
        val top = layout.findViewByPosition(at)
        // How much of the first block was already read.
        val read = if (top != null && top.height > 0) (paddingTop - top.top).coerceAtLeast(0) / top.height.toFloat() else 0f
        adapter?.notifyDataSetChanged()
        if (at < 0) return
        layout.scrollToPositionWithOffset(at, 0)
        if (read > 0.02f) {
            post { layout.findViewByPosition(at)?.let { scrollBy(0, (it.height * read).roundToInt()) } }
        }
    }

    /** Pinching changes the size of the text. */
    private var pinchStart = 0f
    private var pinching = false
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var factor = 1f

        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            pinchStart = textSize
            factor = 1f
            pinching = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            factor *= d.scaleFactor
            setTextSize((pinchStart * factor).roundToInt())
            return true
        }
    })

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        if (pinching) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinching = false
                val c = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(c)
                c.recycle()
            }
            return true
        }
        return super.dispatchTouchEvent(e)
    }

    // -----------------------------------------------------------------------
    // Blocks
    // -----------------------------------------------------------------------

    private inner class Link(val uri: String?, val page: Int?) : ClickableSpan() {
        override fun onClick(widget: View) {
            if (page == null) {
                uri?.let { onOpenUri?.invoke(it) }
                return
            }
            // After the touch: the text takes the focus with it, and the
            // list would scroll back to keep it on the screen.
            post {
                this@ReadingView.requestFocus()
                goToPage(page)
            }
        }

        override fun updateDrawState(ds: android.text.TextPaint) {
            ds.color = colorLink
            ds.isUnderlineText = true
        }
    }

    private fun textOf(b: ReadingBlock, view: TextView): CharSequence {
        val s = SpannableStringBuilder()
        val list = b.kind == ReadingKind.LIST_ITEM
        if (list) s.append(b.marker).append('\t')
        for (span in b.spans) {
            val from = s.length
            s.append(span.text)
            fun set(what: Any) = s.setSpan(what, from, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val style = (if (span.bold) Typeface.BOLD else 0) or (if (span.italic) Typeface.ITALIC else 0)
            if (style != 0) set(StyleSpan(style))
            if (span.superscript) {
                set(RelativeSizeSpan(0.7f))
                set(SuperscriptSpan())
            }
            if (span.uri != null || span.page != null) set(Link(span.uri, span.page?.toInt()))
        }
        if (list) {
            // The marker, and the text beside it on every line.
            val first = (b.indent.toInt() * 20 * density).roundToInt()
            val rest = first + max(20 * density, view.paint.measureText(b.marker) + 8 * density).roundToInt()
            s.setSpan(LeadingMarginSpan.Standard(first, rest), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            s.setSpan(TabStopSpan.Standard(rest), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return s
    }

    private inner class Holder(view: View) : ViewHolder(view)

    private inner class Blocks : Adapter<Holder>() {
        override fun getItemCount() = items.size

        override fun getItemViewType(position: Int): Int = when (val i = items[position]) {
            is Item.Mark -> MARK
            is Item.Pending -> PENDING
            is Item.Text -> when (i.block.kind) {
                ReadingKind.IMAGE -> IMAGE
                ReadingKind.CODE -> CODE
                else -> TEXT
            }
        }

        private fun wide(height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val c = parent.context
            val view: View = when (viewType) {
                MARK -> TextView(c).apply {
                    gravity = Gravity.CENTER
                    setTextColor(colorDim)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    layoutParams = wide()
                }
                PENDING -> FrameLayout(c).apply {
                    addView(CircularProgressIndicator(c).apply { isIndeterminate = true }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                    layoutParams = wide((320 * density).roundToInt())
                }
                IMAGE -> ImageView(c).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    // The pictures are parts of a white page.
                    setBackgroundColor(Color.WHITE)
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, 6 * density)
                    }
                    clipToOutline = true
                    layoutParams = wide()
                }
                CODE -> HorizontalScrollView(c).apply {
                    val pad = (10 * density).roundToInt()
                    setBackgroundColor(colorCode)
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, 6 * density)
                    }
                    clipToOutline = true
                    addView(TextView(c).apply {
                        typeface = Typeface.MONOSPACE
                        setPadding(pad, pad, pad, pad)
                        setTextColor(colorText)
                        setTextIsSelectable(true)
                    })
                    layoutParams = wide()
                }
                else -> TextView(c).apply {
                    setTextIsSelectable(true)
                    movementMethod = LinkMovementMethod.getInstance()
                    breakStrategy = Layout.BREAK_STRATEGY_HIGH_QUALITY
                    hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                    layoutParams = wide()
                }
            }
            return Holder(view)
        }

        override fun onViewAttachedToWindow(holder: Holder) {
            // A selectable TextView taken from the pool does not select
            // until it is enabled again (an old bug of the platform).
            (holder.itemView as? TextView)?.takeIf { it.isTextSelectable }?.let {
                it.isEnabled = false
                it.isEnabled = true
            }
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val v = holder.itemView
            when (item) {
                is Item.Pending -> margins(v, 0f, 0f)
                is Item.Mark -> {
                    val shown = pageCount > 1
                    (v as TextView).text = if (shown) context.getString(R.string.page_of, item.page + 1, pageCount) else ""
                    v.setPadding(0, if (item.page == 0) 0 else (20 * density).roundToInt(), 0, (4 * density).roundToInt())
                    v.visibility = if (shown) View.VISIBLE else View.INVISIBLE
                    margins(v, 0f, 0f)
                }
                is Item.Text -> when (item.block.kind) {
                    ReadingKind.IMAGE -> bindImage(v as ImageView, item)
                    ReadingKind.CODE -> {
                        val t = (v as HorizontalScrollView).getChildAt(0) as TextView
                        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize * 0.8f)
                        t.text = item.block.spans.joinToString("") { it.text }
                        v.scrollTo(0, 0)
                        margins(v, 8f, 8f)
                    }
                    else -> bindText(v as TextView, item.block)
                }
            }
        }

        private fun margins(v: View, top: Float, bottom: Float) {
            (v.layoutParams as MarginLayoutParams).apply {
                topMargin = (top * density).roundToInt()
                bottomMargin = (bottom * density).roundToInt()
                marginStart = 0
                marginEnd = 0
            }
        }

        private fun bindText(v: TextView, b: ReadingBlock) {
            val heading = b.kind == ReadingKind.HEADING
            val scale = when {
                heading -> when (b.level.toInt()) {
                    1 -> 1.5f
                    2 -> 1.28f
                    else -> 1.1f
                }
                b.small -> 0.85f
                else -> 1f
            }
            val family = if (serif) Typeface.SERIF else Typeface.DEFAULT
            v.setTypeface(family, if (heading) Typeface.BOLD else Typeface.NORMAL)
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSize * scale)
            v.setLineSpacing(0f, if (heading) 1.12f else 1.3f)
            v.setTextColor(if (b.small) colorDim else colorText)
            v.text = textOf(b, v)
            ViewCompat.setAccessibilityHeading(v, heading)
            when {
                heading -> margins(v, if (b.level.toInt() == 3) 14f else 20f, 6f)
                b.kind == ReadingKind.LIST_ITEM -> margins(v, 3f, 3f)
                else -> margins(v, 6f, 6f)
            }
        }

        private fun bindImage(v: ImageView, item: Item.Text) {
            val b = item.block
            val (w, h) = imageSize(b)
            v.layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
            margins(v, 10f, 10f)
            // Only as wide as the picture, in the middle.
            val free = (this@ReadingView.width - paddingLeft - paddingRight - w).coerceAtLeast(0)
            (v.layoutParams as MarginLayoutParams).apply {
                marginStart = free / 2
                marginEnd = free / 2
            }
            v.contentDescription = context.getString(R.string.reading_image, item.page + 1)
            v.setOnClickListener { ImageDialog(context, doc, item.page, b.rect).show() }
            v.setTag(b)
            val have = images.get(b)
            v.setImageBitmap(have)
            if (have != null) return
            val scale = w / b.rect.width()
            PdfEngine.run({ renderPart(doc, item.page, b.rect, scale) }) { r ->
                val bmp = r.getOrNull() ?: return@run
                if (closed) return@run
                images.put(b, bmp)
                if (v.tag === b) v.setImageBitmap(bmp)
            }
        }
    }

    /** Pixels of a picture: as large as the text around it, up to the width of the column. */
    private fun imageSize(b: ReadingBlock): Pair<Int, Int> {
        val room = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val natural = density * 160f / 72f * textSize / 14f
        var scale = min(room / b.rect.width(), natural)
        scale = min(scale, 4096f / b.rect.height())
        return Pair(max(1, (b.rect.width() * scale).roundToInt()), max(1, (b.rect.height() * scale).roundToInt()))
    }

    companion object {
        const val MIN_SIZE = 12
        const val MAX_SIZE = 34

        /** Pages read ahead of the one shown, and behind it. */
        private const val AHEAD = 12
        private const val BEHIND = 6

        private const val MARK = 0
        private const val PENDING = 1
        private const val TEXT = 2
        private const val CODE = 3
        private const val IMAGE = 4

        internal fun PageRect.width() = (right - left).coerceAtLeast(1f)
        internal fun PageRect.height() = (bottom - top).coerceAtLeast(1f)

        /** The part [rect] of a page, at [scale] pixels per point (on the PDFium thread). */
        internal fun renderPart(doc: PdfDocument, page: Int, rect: PageRect, scale: Float): Bitmap {
            val size = doc.pageSize(page.toUInt())
            val w = max(1, (rect.width() * scale).roundToInt())
            val h = max(1, (rect.height() * scale).roundToInt())
            val px = doc.render(page.toUInt(), (size.width * scale).roundToInt(), (size.height * scale).roundToInt(), (rect.left * scale).roundToInt(), (rect.top * scale).roundToInt(), w, h)
            check(px.size == w * h * 4) { "render" }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(ByteBuffer.wrap(px)) }
        }
    }
}

/** A picture of the reading mode on the whole screen: pinch or double tap to zoom. */
private class ImageDialog(context: Context, doc: PdfDocument, page: Int, rect: PageRect) : Dialog(context, com.google.android.material.R.style.Theme_Material3_DayNight_NoActionBar) {
    init {
        val density = context.resources.displayMetrics.density
        val zoom = ZoomView(context)
        val close = MaterialButton(context, null, com.google.android.material.R.attr.materialIconButtonFilledTonalStyle).apply {
            setIconResource(R.drawable.ic_close)
            contentDescription = context.getString(R.string.close)
            setOnClickListener { dismiss() }
        }
        val box = FrameLayout(context).apply {
            setBackgroundColor(Color.rgb(0x30, 0x30, 0x30))
            addView(zoom)
            addView(close, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                val m = (12 * density).roundToInt()
                setMargins(m, m, m, m)
            })
        }
        applySystemInsets(box)
        setContentView(box)
        window?.let { androidx.core.view.WindowCompat.setDecorFitsSystemWindows(it, false) }
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        // Sharp enough to zoom in, without filling the memory.
        val w = rect.right - rect.left
        val h = rect.bottom - rect.top
        val scale = min(density * 160f / 72f * 2.5f, kotlin.math.sqrt(12_000_000f / max(1f, w * h))).coerceAtMost(4096f / max(w, h).coerceAtLeast(1f))
        PdfEngine.run({ ReadingView.renderPart(doc, page, rect, scale) }) { r ->
            r.getOrNull()?.let { zoom.setImage(it) } ?: dismiss()
        }
    }
}

/** An image that can be zoomed and moved with the fingers. */
private class ZoomView(context: Context) : View(context) {
    private var image: Bitmap? = null
    private val matrix = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var scale = 1f
    private var fit = 1f
    private var x = 0f
    private var y = 0f

    fun setImage(b: Bitmap) {
        image = b
        reset()
    }

    private fun reset() {
        val b = image ?: return
        if (width == 0 || height == 0) return
        fit = min(width / b.width.toFloat(), height / b.height.toFloat())
        scale = fit
        x = (width - b.width * scale) / 2
        y = (height - b.height * scale) / 2
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = reset()

    private fun zoomTo(target: Float, cx: Float, cy: Float) {
        val s = target.coerceIn(fit, max(fit * 8, 2f))
        x = cx - (cx - x) * s / scale
        y = cy - (cy - y) * s / scale
        scale = s
        move(0f, 0f)
    }

    /** Moves it, without losing its edges. */
    private fun move(dx: Float, dy: Float) {
        val b = image ?: return
        val w = b.width * scale
        val h = b.height * scale
        x = if (w <= width) (width - w) / 2 else (x + dx).coerceIn(width - w, 0f)
        y = if (h <= height) (height - h) / 2 else (y + dy).coerceIn(height - h, 0f)
        invalidate()
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(scale * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            move(-dx, -dy)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (abs(scale - fit) < 0.05f * fit) fit * 2.5f else fit, e.x, e.y)
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        if (!pinch.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val b = image ?: return
        matrix.setScale(scale, scale)
        matrix.postTranslate(x, y)
        canvas.drawBitmap(b, matrix, paint)
    }
}

package io.github.blzkz.formpdfreader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.Menu
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import uniffi.form_pdf_reader_ffi.OcrProgress
import uniffi.form_pdf_reader_ffi.OrientationModel
import uniffi.form_pdf_reader_ffi.ScanFilter
import uniffi.form_pdf_reader_ffi.ScanPage
import uniffi.form_pdf_reader_ffi.scanDetect
import uniffi.form_pdf_reader_ffi.scanFilter
import uniffi.form_pdf_reader_ffi.scanPdf

/**
 * Scanning paper documents: photos taken with the device's camera app (the
 * app needs no camera permission) or chosen from the gallery. For each
 * page the sheet is found in the photo (its corners can be moved), the
 * perspective straightened and a filter applied (colour, grey, or black
 * and white like a photocopy, kept without loss). The pages can go in the
 * PDF smaller and more compressed, for a file that weighs less, or with
 * all the pixels of the photo. The result is a PDF in the cache, returned
 * in [EXTRA_PATH].
 *
 * Everything happens on the device, with the app's own code.
 */
class ScanActivity : AppCompatActivity() {
    /** A page: its photo, the sheet's corners in it and how it is shown. */
    private class Page(val photo: File, var corners: FloatArray, var quarter: Int = 0, var filter: ScanFilter) {
        /** Turned by hand: the model does not turn it. */
        var manual = false
        /** The finished page (a JPEG, or a PNG if it is black and white) and its size, once cropped. */
        var output: File? = null
        var width = 0
        var height = 0
        /** The quarter turns the model gave the sheet to stand it upright. */
        var turns = 0
        /** The page as it goes in the PDF with [variantFor], when that is not [output]. */
        var variant: File? = null
        var variantFor: Quality? = null

        /** The page as it goes in the PDF with [q], if it is ready. */
        fun inPdf(q: Quality): File? = if (q == Quality.HIGH) output else variant?.takeIf { variantFor == q }

        /** What the page is made from, as it is now. */
        fun source() = Source(photo, quarter, corners.copyOf(), turns, filter)

        fun dropOutput() {
            output?.delete()
            output = null
            dropVariant()
        }

        fun dropVariant() {
            variant?.delete()
            variant = null
            variantFor = null
        }
    }

    /** A photo and how its sheet was cropped, turned and filtered. */
    private class Source(val photo: File, val quarter: Int, val corners: FloatArray, val turns: Int, val filter: ScanFilter)

    /**
     * How the pages go in the PDF: their longest side in pixels and the
     * quality of the JPEG. [HIGH] is the page as it is worked with on the
     * screen; [ORIGINAL] is made again from the photo, with all its pixels.
     */
    private enum class Quality(val side: Int, val jpeg: Int, val title: Int, val choice: Int) {
        ORIGINAL(ORIGINAL_SIDE, 90, R.string.scan_quality_original, R.string.scan_quality_original_choice),
        HIGH(OUT_SIDE.toInt(), JPEG_QUALITY, R.string.scan_quality_high, R.string.scan_quality_high_choice),
        MEDIUM(1600, 70, R.string.scan_quality_medium, R.string.scan_quality_medium_choice),
        LOW(1240, 55, R.string.scan_quality_low, R.string.scan_quality_low_choice),
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var area: FrameLayout
    private lateinit var crop: CropView
    private lateinit var preview: ImageView
    private lateinit var empty: TextView
    private lateinit var progress: View
    private lateinit var hint: TextView
    private lateinit var filters: MaterialButtonToggleGroup
    private lateinit var rotate: MaterialButton
    private lateinit var retake: MaterialButton
    private lateinit var delete: MaterialButton
    private lateinit var add: MaterialButton
    private lateinit var next: MaterialButton
    private lateinit var ocr: com.google.android.material.checkbox.MaterialCheckBox
    private lateinit var qualityButton: MaterialButton

    private val pages = mutableListOf<Page>()
    private var current = -1
    /** Cropping the current page (otherwise its result is shown). */
    private var cropping = true
    /** The current page straightened, before the filter. */
    private var straight: Bitmap? = null
    private var pendingPhoto: File? = null
    private var replacing = -1
    private var busy = false

    private var quality = Quality.MEDIUM
    /** What the pages weigh in the PDF with [quality], or -1 while it is worked out. */
    private var pdfSize = -1L
    private var sizeRun = 0

    private val dir by lazy { File(cacheDir, "scan").apply { mkdirs() } }

    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = pendingPhoto
        pendingPhoto = null
        if (ok && f != null && f.length() > 0) addPhoto(f) else f?.delete()
        updateUi()
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult updateUi()
        Io.run({ copy(uri) }) { r -> r.onSuccess { addPhoto(it) }.onFailure { e -> fail(e) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PdfEngine.start(applicationContext)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_scan)
        applySystemInsets(findViewById(R.id.root))
        toolbar = findViewById(R.id.toolbar)
        area = findViewById(R.id.scan_area)
        preview = findViewById(R.id.scan_preview)
        empty = findViewById(R.id.scan_empty)
        progress = findViewById(R.id.scan_progress)
        hint = findViewById(R.id.scan_hint)
        filters = findViewById(R.id.scan_filters)
        rotate = findViewById(R.id.scan_rotate)
        retake = findViewById(R.id.scan_retake)
        delete = findViewById(R.id.scan_delete)
        add = findViewById(R.id.scan_add)
        next = findViewById(R.id.scan_next)
        ocr = findViewById(R.id.scan_ocr)
        ocr.isChecked = Prefs.scanOcr(this)
        ocr.setOnCheckedChangeListener { _, on -> Prefs.setScanOcr(this, on) }
        qualityButton = findViewById(R.id.scan_quality)
        quality = runCatching { Quality.valueOf(Prefs.scanQuality(this)) }.getOrDefault(Quality.MEDIUM)
        qualityButton.setOnClickListener { chooseQuality() }
        crop = CropView(this)
        area.addView(crop, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        toolbar.setNavigationOnClickListener { close() }
        toolbar.inflateMenu(R.menu.scan)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.scan_camera -> camera()
                R.id.scan_gallery -> gallery()
                R.id.scan_previous -> show(current - 1)
                R.id.scan_following -> show(current + 1)
            }
            true
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })
        rotate.setOnClickListener { rotatePhoto() }
        retake.setOnClickListener {
            if (cropping) {
                replacing = current
                camera()
            } else {
                cropping = true
                show(current)
            }
        }
        delete.setOnClickListener { deletePage() }
        add.setOnClickListener { camera() }
        next.setOnClickListener { if (cropping) cropCurrent() else finishPdf() }
        filters.addOnButtonCheckedListener { _, id, checked ->
            if (!checked || cropping) return@addOnButtonCheckedListener
            val p = pages.getOrNull(current) ?: return@addOnButtonCheckedListener
            val f = when (id) {
                R.id.filter_gray -> ScanFilter.GRAY
                R.id.filter_bw -> ScanFilter.BLACK_WHITE
                else -> ScanFilter.COLOR
            }
            if (f != p.filter) {
                p.filter = f
                Prefs.setScanFilter(this, f.name)
                applyFilter(p)
            }
        }

        if (savedInstanceState != null) restore(savedInstanceState)
        updateUi()
        if (savedInstanceState == null) {
            val test = intent.getStringExtra(EXTRA_TEST_IMAGE)?.takeIf { applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 }
            when {
                // Test builds: a photo in the cache instead of the camera.
                test != null -> Io.run({ File(test).copyTo(File(dir, "foto-${System.nanoTime()}.jpg")) }) { r -> r.onSuccess { addPhoto(it) }.onFailure { e -> fail(e) } }
                intent.getBooleanExtra(EXTRA_GALLERY, false) -> gallery()
                else -> camera()
            }
        }
    }

    // -----------------------------------------------------------------------
    // Photos
    // -----------------------------------------------------------------------

    private fun camera() {
        val f = File(dir, "foto-${System.nanoTime()}.jpg")
        pendingPhoto = f
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        try {
            takePicture.launch(uri)
        } catch (_: ActivityNotFoundException) {
            pendingPhoto = null
            Toast.makeText(this, R.string.scan_no_camera, Toast.LENGTH_LONG).show()
            gallery()
        }
    }

    private fun gallery() = pickImage.launch(arrayOf("image/*"))

    private fun copy(uri: Uri): File {
        val f = File(dir, "foto-${System.nanoTime()}.jpg")
        requireNotNull(contentResolver.openInputStream(uri)) { uri.toString() }.use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    /**
     * [photo] upright (EXIF and the [quarter] turns given) and at most
     * [maxSide] pixels. [frugal]: a photo much larger than that is read at
     * half its size (whole, a 50 MP photo may not fit in memory).
     */
    private fun loadPhoto(photo: File, quarter: Int, maxSide: Int, frugal: Boolean = false): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(photo.absolutePath, bounds)
        val longest = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (if (frugal) longest / sample > maxSide * 3 / 2 else longest / (sample * 2) >= maxSide) sample *= 2
        val b = requireNotNull(BitmapFactory.decodeFile(photo.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })) { photo.name }
        val exif = when (ExifInterface(photo.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
        val deg = (exif + 90 * quarter) % 360
        val scale = min(1f, maxSide.toFloat() / max(b.width, b.height))
        if (deg == 0 && scale == 1f) return b
        val m = Matrix().apply {
            postScale(scale, scale)
            postRotate(deg.toFloat())
        }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun addPhoto(photo: File) {
        val filter = runCatching { ScanFilter.valueOf(Prefs.scanFilter(this)) }.getOrDefault(ScanFilter.COLOR)
        val page = Page(photo, DEFAULT_CORNERS.copyOf(), filter = filter)
        val at = replacing.takeIf { it in pages.indices }
        replacing = -1
        if (at != null) {
            pages[at].photo.delete()
            pages[at].dropOutput()
            pages[at] = page
            refreshSize()
        } else {
            pages.add(page)
        }
        val index = at ?: (pages.size - 1)
        cropping = true
        working(true)
        // The sheet, found in a small grey copy of the photo.
        Io.run({
            val small = loadPhoto(page.photo, page.quarter, DETECT_SIDE)
            val px = IntArray(small.width * small.height)
            small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
            val gray = ByteArray(px.size) { i ->
                val c = px[i]
                ((Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000).toByte()
            }
            Triple(gray, small.width, small.height)
        }) { r ->
            val (gray, w, h) = r.getOrElse { e ->
                working(false)
                return@run fail(e)
            }
            PdfEngine.run({ scanDetect(gray, w.toUInt(), h.toUInt()) }) { d ->
                d.getOrNull()?.let { page.corners = it.toFloatArray() }
                working(false)
                show(index)
            }
        }
    }

    /** Turns the current photo 90° to the right (and the corners with it). */
    private fun rotatePhoto() {
        val p = pages.getOrNull(current) ?: return
        p.quarter = (p.quarter + 1) % 4
        p.manual = true
        val c = p.corners
        // (x, y) → (1 − y, x); the corners keep their order from the top left.
        val r = FloatArray(8) { i -> if (i % 2 == 0) 1f - c[i + 1] else c[i - 1] }
        p.corners = floatArrayOf(r[6], r[7], r[0], r[1], r[2], r[3], r[4], r[5])
        p.dropOutput()
        refreshSize()
        show(current)
    }

    // -----------------------------------------------------------------------
    // Cropping and filters
    // -----------------------------------------------------------------------

    private fun show(index: Int) {
        if (index !in pages.indices) return
        if (index != current) {
            current = index
            straight = null
            cropping = pages[index].output == null
        }
        val p = pages[index]
        if (cropping) {
            working(true)
            Io.run({ loadPhoto(p.photo, p.quarter, PHOTO_SIDE) }) { r ->
                working(false)
                r.onSuccess {
                    crop.bitmap = it
                    crop.corners = p.corners
                }.onFailure { e -> fail(e) }
                updateUi()
            }
        } else {
            showResult(p)
        }
        updateUi()
    }

    /**
     * The page as it goes in the PDF: as it was scanned until the smaller
     * copy is ready, and also for the original (too large for the screen).
     */
    private fun showResult(p: Page) {
        (p.inPdf(quality).takeIf { quality != Quality.ORIGINAL } ?: p.output)?.let { preview.setImageBitmap(BitmapFactory.decodeFile(it.absolutePath)) }
    }

    /** Straightens the sheet of the current page and applies its filter. */
    private fun cropCurrent() {
        val p = pages.getOrNull(current) ?: return
        p.corners = crop.corners.copyOf()
        val photo = crop.bitmap ?: return
        working(true)
        val auto = !p.manual
        Io.run({
            val sheet = straighten(photo, p.corners)
            val turns = if (auto) uprightTurns(applicationContext, sheet) else 0
            Pair(turned(sheet, turns), turns)
        }) { r ->
            r.onSuccess { (sheet, turns) ->
                straight = sheet
                p.turns = turns
                cropping = false
                applyFilter(p)
            }.onFailure { e ->
                working(false)
                fail(e)
            }
        }
    }

    private fun applyFilter(p: Page) {
        val src = straight ?: return show(current)
        val filter = p.filter
        working(true)
        val w = src.width
        val h = src.height
        val rgba = ByteBuffer.allocate(w * h * 4).also { src.copyPixelsToBuffer(it) }.array()
        PdfEngine.run({ scanFilter(rgba, w.toUInt(), h.toUInt(), filter) }) { r ->
            val px = r.getOrElse { e ->
                working(false)
                return@run fail(e)
            }
            Io.run({
                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                out.copyPixelsFromBuffer(ByteBuffer.wrap(px))
                Pair(out, save(out, "pagina", filter == ScanFilter.BLACK_WHITE, JPEG_QUALITY))
            }) { s ->
                working(false)
                val (bmp, f) = s.getOrElse { e -> return@run fail(e) }
                p.dropOutput()
                p.output = f
                p.width = w
                p.height = h
                if (pages.getOrNull(current) === p) preview.setImageBitmap(bmp)
                refreshSize()
                updateUi()
            }
        }
    }

    private fun deletePage() {
        val p = pages.getOrNull(current) ?: return
        p.photo.delete()
        p.dropOutput()
        pages.removeAt(current)
        refreshSize()
        straight = null
        val n = current.coerceAtMost(pages.size - 1)
        current = -1
        if (n >= 0) show(n) else updateUi()
    }

    // -----------------------------------------------------------------------
    // The quality of the pages in the PDF
    // -----------------------------------------------------------------------

    private fun chooseQuality() {
        PopupMenu(this, qualityButton).apply {
            for (q in Quality.entries) {
                menu.add(0, q.ordinal, q.ordinal, q.choice).isChecked = q == quality
            }
            menu.setGroupCheckable(0, true, true)
            setOnMenuItemClickListener { item ->
                val q = Quality.entries[item.itemId]
                if (q != quality) {
                    quality = q
                    Prefs.setScanQuality(this@ScanActivity, q.name)
                    refreshSize()
                }
                true
            }
            show()
        }
    }

    /**
     * Makes the pages as they go in the PDF with the quality chosen (the
     * ones not made yet) and adds up what they weigh.
     */
    private fun refreshSize() {
        val run = ++sizeRun
        val q = quality
        pdfSize = -1L
        updateQuality()
        class Job(val page: Page, val out: File, val ready: File?, val source: Source)
        val jobs = pages.mapNotNull { p -> p.output?.let { Job(p, it, p.inPdf(q), p.source()) } }
        if (jobs.isEmpty()) return
        // A page that changes meanwhile has no file to read: it is made again by the next run.
        Io.run({ jobs.map { j -> j.ready ?: runCatching { make(j.out, j.source, q) }.getOrNull() } }) { r ->
            val files = r.getOrNull() ?: return@run
            var failed = false
            for ((i, job) in jobs.withIndex()) {
                val p = job.page
                val f = files[i]
                if (f == null) {
                    failed = failed || p.output === job.out
                    continue
                }
                if (f === job.ready || f === job.out) continue
                // A copy made now: for its page, unless that changed meanwhile.
                if (p.output === job.out && quality == q && p.inPdf(q) == null) {
                    p.dropVariant()
                    p.variant = f
                    p.variantFor = q
                } else {
                    f.delete()
                }
            }
            if (run != sizeRun) return@run
            // The whole photo did not fit in this device's memory: the page as it was scanned, then.
            if (failed && q == Quality.ORIGINAL) {
                quality = Quality.HIGH
                Toast.makeText(this, R.string.scan_quality_original_failed, Toast.LENGTH_LONG).show()
                return@run refreshSize()
            }
            val done = pages.filter { it.output != null }
            pdfSize = if (done.all { it.inPdf(q) != null }) done.sumOf { it.inPdf(q)!!.length() } else -1L
            updateQuality()
            pages.getOrNull(current)?.takeIf { !cropping && !busy }?.let { showResult(it) }
        }
    }

    private fun updateQuality() {
        val name = getString(quality.title)
        qualityButton.text = if (pdfSize > 0) getString(R.string.scan_quality_size, name, Formatter.formatShortFileSize(this, pdfSize)) else name
    }

    /** The page (the file [page], made from [source]) as it goes in the PDF with [q]. */
    private fun make(page: File, source: Source, q: Quality): File = if (q == Quality.ORIGINAL) original(source) else reduce(page, q)

    /**
     * The page made again from its photo with all the pixels this has: the
     * same crop, turns and filter as the page on the screen.
     */
    private fun original(s: Source): File {
        val q = Quality.ORIGINAL
        val photo = loadPhoto(s.photo, s.quarter, q.side, frugal = true)
        val sheet = straighten(photo, s.corners, q.side.toFloat())
        photo.recycle()
        val page = turned(sheet, s.turns)
        if (page !== sheet) sheet.recycle()
        val w = page.width
        val h = page.height
        val rgba = ByteBuffer.allocate(w * h * 4).also { page.copyPixelsToBuffer(it) }.array()
        page.recycle()
        val px = scanFilter(rgba, w.toUInt(), h.toUInt(), s.filter)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.copyPixelsFromBuffer(ByteBuffer.wrap(px))
        val f = save(out, "original", s.filter == ScanFilter.BLACK_WHITE, q.jpeg)
        out.recycle()
        return f
    }

    /**
     * A page in a file of the scan: a JPEG of quality [jpeg], or with
     * [lossless] (black and white pages) a grey PNG, which weighs many
     * times less and keeps the letters clean.
     */
    private fun save(page: Bitmap, name: String, lossless: Boolean, jpeg: Int): File {
        if (!lossless) {
            return File(dir, "$name-${System.nanoTime()}.jpg").also { f -> f.outputStream().use { page.compress(Bitmap.CompressFormat.JPEG, jpeg, it) } }
        }
        val rgba = ByteBuffer.allocate(page.width * page.height * 4).also { page.copyPixelsToBuffer(it) }.array()
        // Black or white: a page made smaller has greys at the edges of the strokes.
        val gray = ByteArray(page.width * page.height) { i -> if (rgba[4 * i].toInt() and 0xFF < 128) 0 else -1 }
        return File(dir, "$name-${System.nanoTime()}.png").also { GrayPng.write(it, gray, page.width, page.height) }
    }

    /** [page] as it goes in the PDF with [q]: itself, or a smaller copy (of the same kind of file). */
    private fun reduce(page: File, q: Quality): File {
        if (q == Quality.HIGH) return page
        val src = requireNotNull(BitmapFactory.decodeFile(page.absolutePath)) { page.name }
        val s = min(1f, q.side.toFloat() / max(src.width, src.height))
        val small = if (s < 1f) Bitmap.createScaledBitmap(src, max(1, (src.width * s).roundToInt()), max(1, (src.height * s).roundToInt()), true) else src
        return save(small, "reducida", page.extension == "png", q.jpeg)
    }

    // -----------------------------------------------------------------------
    // The PDF
    // -----------------------------------------------------------------------

    private fun finishPdf() {
        val q = quality
        val done = pages.mapNotNull { p -> p.output?.let { Triple(it, p.inPdf(q), p.source()) } }
        if (done.isEmpty()) return
        working(true)
        Io.run({
            done.map { (out, ready, source) ->
                // The original that cannot be made (no memory for the whole photo): the page as it was scanned.
                val f = ready ?: if (q == Quality.ORIGINAL) runCatching { original(source) }.getOrDefault(out) else reduce(out, q)
                if (f.extension == "png") {
                    // A black and white page: its pixels, which go in the PDF without loss.
                    val (gray, w, h) = GrayPng.read(f)
                    ScanPage(gray, w.toUInt(), h.toUInt(), true)
                } else {
                    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.absolutePath, size)
                    ScanPage(f.readBytes(), size.outWidth.toUInt(), size.outHeight.toUInt(), false)
                }
            }
        }) { r ->
            val list = r.getOrElse { e ->
                working(false)
                return@run fail(e)
            }
            val read = ocr.isChecked
            val onProgress = object : OcrProgress {
                override fun progress(done: UInt, total: UInt) {
                    runOnUiThread { if (done < total) hint.text = getString(R.string.ocr_progress, done.toInt() + 1, total.toInt()) }
                }
            }
            if (read) hint.setText(R.string.ocr_working)
            PdfEngine.run({
                val pdf = scanPdf(list)
                // The text of the pages as an invisible layer (if the models load).
                val engine = if (read) OcrModels.engine(applicationContext) else null
                engine?.addTextLayer(pdf, null, onProgress)?.pdf ?: pdf
            }) { pdf ->
                val bytes = pdf.getOrElse { e ->
                    working(false)
                    return@run fail(e)
                }
                Io.run({
                    val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date())
                    val out = File(File(cacheDir, "scans").apply { mkdirs() }, getString(R.string.scan_name, stamp) + ".pdf")
                    out.writeBytes(bytes)
                    out
                }) { w ->
                    working(false)
                    val out = w.getOrElse { e -> return@run fail(e) }
                    cleanUp()
                    setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_PATH, out.absolutePath))
                    finish()
                }
            }
        }
    }

    private fun close() {
        if (pages.isEmpty()) {
            cleanUp()
            finish()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.scan_discard_title)
            .setMessage(R.string.scan_discard)
            .setPositiveButton(R.string.discard) { _, _ ->
                cleanUp()
                finish()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun cleanUp() {
        Io.run({ dir.deleteRecursively() }) {}
    }

    // -----------------------------------------------------------------------
    // State
    // -----------------------------------------------------------------------

    private fun working(on: Boolean) {
        busy = on
        progress.isVisible = on
        updateUi()
    }

    private fun updateUi() {
        val p = pages.getOrNull(current)
        val has = p != null
        empty.isVisible = !has && !busy
        crop.isVisible = has && cropping
        preview.isVisible = has && !cropping
        filters.isVisible = has && !cropping
        rotate.isVisible = has && cropping
        retake.isVisible = has
        retake.setIconResource(if (cropping) R.drawable.ic_scan else R.drawable.ic_edit)
        val retakeText = getString(if (cropping) R.string.scan_retake else R.string.scan_adjust)
        retake.contentDescription = retakeText
        retake.tooltipText = retakeText
        delete.isVisible = has
        add.isVisible = has && !cropping
        ocr.isVisible = has && !cropping
        qualityButton.isVisible = has && !cropping
        next.isEnabled = !busy && has && (cropping || pages.any { it.output != null })
        next.setText(if (cropping) R.string.scan_crop else R.string.scan_save)
        hint.setText(if (!has) R.string.scan_empty_hint else if (cropping) R.string.scan_hint_crop else R.string.scan_hint_result)
        toolbar.subtitle = if (has) getString(R.string.scan_page_of, current + 1, pages.size) else null
        toolbar.menu.findItem(R.id.scan_previous)?.isVisible = current > 0
        toolbar.menu.findItem(R.id.scan_following)?.isVisible = current in 0 until pages.size - 1
        if (p != null && !cropping) {
            filters.check(
                when (p.filter) {
                    ScanFilter.GRAY -> R.id.filter_gray
                    ScanFilter.BLACK_WHITE -> R.id.filter_bw
                    ScanFilter.COLOR -> R.id.filter_color
                },
            )
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putStringArray(STATE_PHOTOS, pages.map { it.photo.absolutePath }.toTypedArray())
        out.putFloatArray(STATE_CORNERS, pages.flatMap { it.corners.asList() }.toFloatArray())
        out.putIntArray(STATE_TURNS, pages.map { it.quarter }.toIntArray())
        out.putBooleanArray(STATE_MANUAL, pages.map { it.manual }.toBooleanArray())
        out.putIntArray(STATE_UPRIGHT, pages.map { it.turns }.toIntArray())
        out.putStringArray(STATE_OUTPUTS, pages.map { it.output?.absolutePath.orEmpty() }.toTypedArray())
        out.putIntArray(STATE_SIZES, pages.flatMap { listOf(it.width, it.height) }.toIntArray())
        out.putStringArray(STATE_FILTERS, pages.map { it.filter.name }.toTypedArray())
        out.putString(STATE_PENDING, pendingPhoto?.absolutePath)
        out.putInt(STATE_CURRENT, current)
        out.putInt(STATE_REPLACING, replacing)
    }

    private fun restore(s: Bundle) {
        val photos = s.getStringArray(STATE_PHOTOS).orEmpty()
        val corners = s.getFloatArray(STATE_CORNERS) ?: FloatArray(0)
        val turns = s.getIntArray(STATE_TURNS) ?: IntArray(0)
        val outputs = s.getStringArray(STATE_OUTPUTS).orEmpty()
        val sizes = s.getIntArray(STATE_SIZES) ?: IntArray(0)
        val filterNames = s.getStringArray(STATE_FILTERS).orEmpty()
        val manual = s.getBooleanArray(STATE_MANUAL) ?: BooleanArray(0)
        val upright = s.getIntArray(STATE_UPRIGHT) ?: IntArray(0)
        for (i in photos.indices) {
            val p = Page(File(photos[i]), corners.copyOfRange(8 * i, 8 * i + 8), turns.getOrElse(i) { 0 }, runCatching { ScanFilter.valueOf(filterNames[i]) }.getOrDefault(ScanFilter.COLOR))
            p.manual = manual.getOrElse(i) { false }
            p.turns = upright.getOrElse(i) { 0 }
            outputs.getOrNull(i)?.takeIf { it.isNotEmpty() && File(it).exists() }?.let {
                p.output = File(it)
                p.width = sizes.getOrElse(2 * i) { 0 }
                p.height = sizes.getOrElse(2 * i + 1) { 0 }
            }
            pages.add(p)
        }
        pendingPhoto = s.getString(STATE_PENDING)?.let { File(it) }
        replacing = s.getInt(STATE_REPLACING, -1)
        val c = s.getInt(STATE_CURRENT, -1)
        if (c in pages.indices) show(c)
        refreshSize()
    }

    private fun fail(e: Throwable) {
        Toast.makeText(this, getString(R.string.scan_error, e.message ?: e.toString()), Toast.LENGTH_LONG).show()
        updateUi()
    }

    companion object {
        /** The scanned PDF (in the app's cache). */
        const val EXTRA_PATH = "io.github.blzkz.formpdfreader.SCAN_PATH"

        /** Test builds: start with this photo (a file the app can read). */
        const val EXTRA_TEST_IMAGE = "io.github.blzkz.formpdfreader.SCAN_TEST_IMAGE"

        /** Start with a photo from the gallery instead of the camera. */
        const val EXTRA_GALLERY = "io.github.blzkz.formpdfreader.SCAN_GALLERY"

        private val DEFAULT_CORNERS = floatArrayOf(0.05f, 0.05f, 0.95f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f)
        private const val DETECT_SIDE = 400
        private const val PHOTO_SIDE = 2400
        private const val OUT_SIDE = 2200f
        /** The longest side of a page with the original quality: a 12 MP photo, whole. */
        private const val ORIGINAL_SIDE = 4096
        private const val JPEG_QUALITY = 85

        private const val STATE_PHOTOS = "photos"
        private const val STATE_CORNERS = "corners"
        private const val STATE_TURNS = "turns"
        private const val STATE_MANUAL = "manual"
        private const val STATE_UPRIGHT = "upright"
        private const val STATE_OUTPUTS = "outputs"
        private const val STATE_SIZES = "sizes"
        private const val STATE_FILTERS = "filters"
        private const val STATE_PENDING = "pending"
        private const val STATE_CURRENT = "current"
        private const val STATE_REPLACING = "replacing"

        /** How sure the model has to be to turn a page by itself. */
        private const val UPRIGHT_CONFIDENCE = 0.6f

        @Volatile
        private var orientation: OrientationModel? = null

        /** The model, loaded from the assets the first time (null if it fails). */
        private fun orientationModel(c: Context): OrientationModel? =
            orientation ?: synchronized(this) {
                orientation ?: runCatching {
                    OrientationModel.load(c.assets.open("models/doc_ori.onnx").use { it.readBytes() })
                }.onFailure { android.util.Log.w("ScanActivity", "orientation model", it) }.getOrNull().also { orientation = it }
            }

        /** The quarter turns that stand [page] upright, if the model is sure of how it is turned (0 if not). */
        fun uprightTurns(c: Context, page: Bitmap): Int {
            val model = orientationModel(c) ?: return 0
            val s = min(1f, 600f / max(page.width, page.height))
            val small = Bitmap.createScaledBitmap(page, max(1, (page.width * s).roundToInt()), max(1, (page.height * s).roundToInt()), true)
            val rgba = ByteBuffer.allocate(small.width * small.height * 4).also { small.copyPixelsToBuffer(it) }.array()
            val u = runCatching { model.upright(rgba, small.width.toUInt(), small.height.toUInt()) }.getOrNull() ?: return 0
            return if (u.confidence < UPRIGHT_CONFIDENCE) 0 else u.turns.toInt()
        }

        /** [page] turned [turns] quarters to the right. */
        fun turned(page: Bitmap, turns: Int): Bitmap {
            if (turns % 4 == 0) return page
            val m = Matrix().apply { postRotate(90f * turns) }
            return Bitmap.createBitmap(page, 0, 0, page.width, page.height, m, true)
        }

        fun intent(c: Context, gallery: Boolean = false): Intent = Intent(c, ScanActivity::class.java).putExtra(EXTRA_GALLERY, gallery)

        /** The sheet in [photo] (corners in fractions) as an upright rectangle of at most [side] pixels. */
        fun straighten(photo: Bitmap, corners: FloatArray, side: Float = OUT_SIDE): Bitmap {
            val w = photo.width
            val h = photo.height
            val src = FloatArray(8) { i -> if (i % 2 == 0) corners[i] * w else corners[i] * h }
            fun dist(a: Int, b: Int) = hypot(src[2 * a] - src[2 * b], src[2 * a + 1] - src[2 * b + 1])
            var ow = max(dist(0, 1), dist(3, 2))
            var oh = max(dist(0, 3), dist(1, 2))
            val s = min(1f, side / max(ow, oh))
            ow = max(1f, ow * s)
            oh = max(1f, oh * s)
            val dst = floatArrayOf(0f, 0f, ow, 0f, ow, oh, 0f, oh)
            val m = Matrix()
            m.setPolyToPoly(src, 0, dst, 0, 4)
            val out = Bitmap.createBitmap(ow.roundToInt(), oh.roundToInt(), Bitmap.Config.ARGB_8888)
            Canvas(out).apply {
                drawColor(Color.WHITE)
                drawBitmap(photo, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            }
            return out
        }
    }
}

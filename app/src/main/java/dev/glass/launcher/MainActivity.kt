package dev.glass.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.MediaStore
import android.text.TextPaint
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.view.MotionEvent
import android.view.View
import android.widget.OverScroller
import android.widget.Toast
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.roundToInt

private const val LOOK = 7 // raise when the drawing changes, so cached icons are redrawn

class MainActivity : Activity() {
    private lateinit var view: GlassView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        edgeToEdge()
        view = GlassView(this) {
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
            runCatching { startActivityForResult(pick, 1) }
        }
        setContentView(view)
        getPreferences(MODE_PRIVATE).getString("wallpaper", null)?.let { view.load(Uri.parse(it)) }
    }

    @Suppress("DEPRECATION")
    private fun edgeToEdge() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
    }

    override fun onResume() { super.onResume(); view.reload() }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request != 1 || result != RESULT_OK) return
        val uri = data?.data ?: return
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        if (view.load(uri)) {
            view.usePhoto()
            getPreferences(MODE_PRIVATE).edit().putString("wallpaper", uri.toString()).apply()
        } else Toast.makeText(this, "Couldn't open that image", Toast.LENGTH_SHORT).show()
    }
}

private class App(val label: String, val target: ComponentName, val icon: Drawable, val stamp: Long) {
    var glyph: Bitmap? = null
    var busy = false
    var tones: IntArray? = null // flat tinted mode
    var toneStyle = 0
    var flatArt: Bitmap? = null
    var flatVersion = 0
}

class GlassView(context: Context, private val onPick: () -> Unit) : View(context) {
    private val dp = resources.displayMetrics.density
    private var apps = listOf<App>()
    private var dock = listOf<App>()
    private var held: App? = null
    private var picked: Bitmap? = null
    private var sharp: Bitmap? = null
    private var soft: Bitmap? = null
    private var rimTile: Bitmap? = null
    private var rimDock: Bitmap? = null
    private var rimPill: Bitmap? = null
    private var rimWidget: Bitmap? = null
    private var offset = 0f // horizontal page position in pixels
    private var startPage = 0
    private val prefs = context.getSharedPreferences("styles", Context.MODE_PRIVATE)
    private var flat = prefs.getInt("flat", 0) // 0 glass, 1 tinted dark, 2 tinted light, 3 original shades
    private var hue = prefs.getInt("hue", 150)
    private var strength = prefs.getInt("strength", 45)
    private var ramp = IconGlass.ramp(hue.toFloat(), strength / 100f)
    private var rampVersion = 1
    private var flung = false
    private var lensCache = HashMap<Long, Triple<FloatArray, FloatArray, FloatArray>>()
    private val triangles = IconGlass.triangles()
    private var look = context.getSharedPreferences("styles", Context.MODE_PRIVATE).getInt("look", 0)
    private val scroller = OverScroller(context)
    private val worker = Executors.newFixedThreadPool(3)
    private val styles = context.getSharedPreferences("styles", Context.MODE_PRIVATE)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val lip = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { style = Paint.Style.STROKE }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val initial = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(208, 163, 131); textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 12 * dp; textAlign = Paint.Align.CENTER
        setShadowLayer(4 * dp, 0f, dp, Color.argb(150, 0, 0, 0))
    }

    private val tileTints = listOf(tint(.52f, .4f, .28f, 20f, 12f, 7f), tint(.34f, .23f, .14f, 28f, 18f, 12f))
    private val dockTints = listOf(tint(.55f, .48f, .4f, 24f, 17f, 11f), tint(.58f, .47f, .38f, 36f, 26f, 19f))
    private val symbolPaints = listOf(
        Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = tint(.84f, .9f, .97f, 71f, 90f, 94f) },
        Paint(Paint.FILTER_BITMAP_FLAG))

    private fun tint(r: Float, g: Float, b: Float, lr: Float, lg: Float, lb: Float) = ColorMatrixColorFilter(floatArrayOf(
        r, 0f, 0f, 0f, lr,
        0f, g, 0f, 0f, lg,
        0f, 0f, b, 0f, lb,
        0f, 0f, 0f, 1f, 0f))

    // ---- layout: iOS-style pages
    private fun iconSize() = (width / 4f * .68f).toInt()
    private fun pitch() = width / 4f * 1.16f
    @Suppress("DEPRECATION")
    private fun topInset() = (rootWindowInsets?.systemWindowInsetTop ?: 0).toFloat()
    @Suppress("DEPRECATION")
    private fun bottomInset() = (rootWindowInsets?.systemWindowInsetBottom ?: 0).toFloat()
    private fun top() = topInset() + 16 * dp
    private fun dockHeight() = iconSize() + 28 * dp
    private fun dockTop() = height - bottomInset() - 8 * dp - dockHeight()
    private fun pillTop() = dockTop() - 40 * dp
    private fun rows() = max(1, ((pillTop() - top()) / pitch()).toInt())
    private fun perPage() = rows() * 4
    private fun held0() = if (rows() >= 4) 8 else 0 // cells taken by the widgets on page one
    private fun pages() = max(1, (apps.size + held0() + perPage() - 1) / perPage())
    private fun limit() = ((pages() - 1) * width).toFloat()
    private fun dockX(j: Int): Float {
        val slot = (width - 20 * dp) / 4f
        return 10 * dp + slot * (j + (4 - dock.size) / 2f) + (slot - iconSize()) / 2f
    }

    // ---- apps
    fun reload() {
        val pm = context.packageManager
        val own = context.packageName
        val known = (apps + dock).associateBy { it.target }
        thread {
            val found = runCatching {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .filter { it.activityInfo.packageName != own }
                    .map {
                        val t = ComponentName(it.activityInfo.packageName, it.activityInfo.name)
                        val stamp = runCatching { pm.getPackageInfo(t.packageName, 0).lastUpdateTime }.getOrDefault(0L)
                        known[t]?.takeIf { old -> old.stamp == stamp } ?: App(
                            runCatching { it.loadLabel(pm).toString() }.getOrDefault(t.packageName), t,
                            runCatching { it.loadIcon(pm) }.getOrElse { pm.defaultActivityIcon }, stamp)
                    }
                    .sortedBy { it.label.lowercase() }
            }.getOrNull() ?: return@thread
            // dock: phone, messages, browser, camera
            val wanted = listOf(
                Intent(Intent.ACTION_DIAL),
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING),
                Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")),
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            val picks = wanted.mapNotNull { intent ->
                val pkg = runCatching { pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName }.getOrNull()
                found.firstOrNull { it.target.packageName == pkg }
            }.toMutableList()
            // some phones don't answer those questions, so match by package name too
            for (word in listOf("dialer", "mms", "messag", "chrome", "browser", "camera")) {
                if (picks.size >= 4) break
                found.firstOrNull { app -> word in app.target.packageName && picks.none { it.target.packageName == app.target.packageName } }
                    ?.let { picks.add(it) }
            }
            found.filter { it !in picks }.take(max(0, 4 - picks.size)).forEach { picks.add(it) }
            post {
                dock = picks
                apps = found.filter { it !in picks }
                offset = offset.coerceIn(0f, limit())
                invalidate()
            }
        }
    }

    // ---- wallpaper
    fun load(uri: Uri): Boolean {
        picked = runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val k = max(1f, max(info.size.width, info.size.height) / 2400f)
                d.setTargetSize(max(1, (info.size.width / k).toInt()), max(1, (info.size.height / k).toInt()))
            }
        }.getOrNull() ?: return false
        prepare()
        return true
    }

    fun usePhoto() { styles.edit().putInt("paper", 0).apply(); prepare() }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = prepare()

    private fun prepare() {
        if (width < 8 || height < 8) return
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val smoothPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val paper = styles.getInt("paper", 1)
        val p = if (paper == 0) picked else null
        if (p != null) {
            val s = max(width.toFloat() / p.width, height.toFloat() / p.height)
            val w = p.width * s
            val h = p.height * s
            c.drawBitmap(p, null, RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), smoothPaint)
        } else {
            val w = width / 2
            val h = height / 2
            val art = if (paper == 2) IconGlass.wallpaper(w, h) else IconGlass.fireworks(w, h)
            val dusk = Bitmap.createBitmap(art, w, h, Bitmap.Config.ARGB_8888)
            c.drawBitmap(dusk, null, Rect(0, 0, width, height), smoothPaint)
        }
        sharp = bmp
        soft = blur(Bitmap.createScaledBitmap(bmp, max(1, width / 4), max(1, height / 4), true))
        lensCache.clear()
        rimTile = null
        rimDock = null
        rimPill = null
        rimWidget = null
        invalidate()
    }

    private fun blur(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        var a = IntArray(w * h)
        var b = IntArray(w * h)
        src.getPixels(a, 0, w, 0, 0, w, h)
        repeat(2) { pass ->
            for (y in 0 until h) for (x in 0 until w) {
                var r = 0
                var g = 0
                var bl = 0
                for (k in -1..1) {
                    val p = if (pass % 2 == 0) a[y * w + (x + k).coerceIn(0, w - 1)] else a[(y + k).coerceIn(0, h - 1) * w + x]
                    r += Color.red(p); g += Color.green(p); bl += Color.blue(p)
                }
                b[y * w + x] = Color.rgb(r / 3, g / 3, bl / 3)
            }
            val t = a; a = b; b = t
        }
        return Bitmap.createBitmap(a, w, h, Bitmap.Config.ARGB_8888)
    }

    // ---- glass
    private fun squircle(w: Float, h: Float, k: Float): Path {
        val c = k * .3f
        return Path().apply {
            moveTo(k, 0f); lineTo(w - k, 0f); cubicTo(w - c, 0f, w, c, w, k)
            lineTo(w, h - k); cubicTo(w, h - c, w - c, h, w - k, h)
            lineTo(k, h); cubicTo(c, h, 0f, h - c, 0f, h - k)
            lineTo(0f, k); cubicTo(0f, c, c, 0f, k, 0f); close()
        }
    }

    // A glass surface at screen position x, y (the canvas is already moved there), bending what's behind it
    private fun glass(c: Canvas, x: Float, y: Float, w: Int, h: Int, k: Float, filter: ColorMatrixColorFilter, rim: Bitmap) {
        if (flat > 0) {
            val alpha = if (filter === dockTints[look]) 160 else 236
            shade.clearShadowLayer()
            shade.color = (ramp[if (flat == 2) 232 else 42] and 0xffffff) or (alpha shl 24)
            c.drawPath(squircle(w.toFloat(), h.toFloat(), k), shade)
            return
        }
        val bg = soft ?: return
        shade.color = Color.BLACK
        shade.setShadowLayer(9 * dp, 0f, 3 * dp, Color.argb(80, 40, 16, 4))
        c.drawPath(squircle(w.toFloat(), h.toFloat(), k), shade)
        val (mesh, verts, texs) = lensCache.getOrPut(w * 100000L + h) {
            val m = IconGlass.lens(w, h, k)
            Triple(m, FloatArray(m.size / 2), FloatArray(m.size / 2))
        }
        val sx = bg.width / width.toFloat()
        val sy = bg.height / height.toFloat()
        for (i in 0 until mesh.size / 4) {
            verts[2 * i] = mesh[4 * i]
            verts[2 * i + 1] = mesh[4 * i + 1]
            texs[2 * i] = (x + mesh[4 * i] + mesh[4 * i + 2]) * sx
            texs[2 * i + 1] = (y + mesh[4 * i + 1] + mesh[4 * i + 3]) * sy
        }
        fill.shader = BitmapShader(bg, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
        fill.colorFilter = filter
        c.drawVertices(Canvas.VertexMode.TRIANGLES, verts.size, verts, 0, texs, 0, null, 0, triangles, 0, triangles.size, fill)
        c.drawBitmap(rim, 0f, 0f, null)
    }

    private fun drawIcon(canvas: Canvas, app: App, x: Float, y: Float, s: Int) {
        if (flat > 0) { drawFlat(canvas, app, x, y, s); return }
        val rim = rimTile?.takeIf { it.width == s }
            ?: Bitmap.createBitmap(IconGlass.frame(s, s, .31f * s, s / 214f), s, s, Bitmap.Config.ARGB_8888).also { rimTile = it }
        canvas.save()
        canvas.translate(x, y)
        if (app === held) canvas.scale(.92f, .92f, s / 2f, s / 2f)
        glass(canvas, x, y, s, s, .31f * s, tileTints[look], rim)
        val art = app.glyph
        if (art == null || art.width != s) request(app, s)
        if (art != null) canvas.drawBitmap(art, 0f, 0f, symbolPaints[look])
        else {
            initial.textSize = s * .42f
            canvas.drawText(app.label.take(1).uppercase(), s / 2f, s * .65f, initial)
        }
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        val wall = sharp ?: return
        canvas.drawBitmap(wall, 0f, 0f, null)
        if (flat == 1) canvas.drawColor(Color.argb(70, 0, 0, 0)) // iOS dims the wallpaper in dark tinted
        val s = iconSize()
        if (s < 8) return
        val cell = width / 4f
        val per = perPage()
        apps.forEachIndexed { i, app ->
            val cellNo = i + held0()
            val page = (cellNo / per) * width - offset
            if (page > -width && page < width) {
                val x = page + (cellNo % 4) * cell + (cell - s) / 2
                val y = top() + ((cellNo % per) / 4) * pitch()
                drawIcon(canvas, app, x, y, s)
                val name = TextUtils.ellipsize(app.label, text, cell - 8 * dp, TextUtils.TruncateAt.END)
                canvas.drawText(name, 0, name.length, x + s / 2f, y + s + 17 * dp, text)
            }
        }
        if (held0() > 0 && offset < width) widgets(canvas, -offset)
        if (dock.isEmpty()) return

        // search pill, showing page dots while pages move
        val pw = (92 * dp).toInt()
        val ph = (30 * dp).toInt()
        val px = (width - pw) / 2f
        val pillRim = rimPill?.takeIf { it.width == pw }
            ?: Bitmap.createBitmap(IconGlass.frame(pw, ph, ph * .5f, s / 214f), pw, ph, Bitmap.Config.ARGB_8888).also { rimPill = it }
        canvas.save()
        canvas.translate(px, pillTop())
        glass(canvas, px, pillTop(), pw, ph, ph * .5f, dockTints[look], pillRim)
        canvas.restore()
        val moving = offset % width > 1f
        if (moving) {
            val gap = 10 * dp
            val first = width / 2f - (pages() - 1) * gap / 2
            val current = (offset / width).roundToInt()
            for (p in 0 until pages()) {
                shade.clearShadowLayer()
                shade.color = if (p == current) Color.WHITE else Color.argb(110, 255, 255, 255)
                canvas.drawCircle(first + p * gap, pillTop() + ph / 2f, 3 * dp, shade)
            }
        } else canvas.drawText("Search", width / 2f, pillTop() + ph / 2f + 4 * dp, text)

        val w = (width - 20 * dp).toInt()
        val h = dockHeight().toInt()
        val rim = rimDock?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(IconGlass.frame(w, h, .42f * h, s / 214f), w, h, Bitmap.Config.ARGB_8888).also { rimDock = it }
        canvas.save()
        canvas.translate(10 * dp, dockTop())
        glass(canvas, 10 * dp, dockTop(), w, h, .42f * h, dockTints[look], rim)
        canvas.restore()
        dock.forEachIndexed { j, app -> drawIcon(canvas, app, dockX(j), dockTop() + (dockHeight() - s) / 2f, s) }
    }

    // ---- flat tinted icons
    private fun drawFlat(canvas: Canvas, app: App, x: Float, y: Float, s: Int) {
        canvas.save()
        canvas.translate(x, y)
        if (app === held) canvas.scale(.92f, .92f, s / 2f, s / 2f)
        val map = app.tones
        if (map == null || map.size != s * s || app.toneStyle != flat) requestTones(app, s)
        if (map != null && map.size == s * s) {
            val art = app.flatArt?.takeIf { app.flatVersion == rampVersion }
                ?: Bitmap.createBitmap(IconGlass.tint(map, ramp), s, s, Bitmap.Config.ARGB_8888).also {
                    app.flatArt = it; app.flatVersion = rampVersion
                }
            canvas.drawBitmap(art, 0f, 0f, null)
        } else {
            shade.clearShadowLayer()
            shade.color = ramp[42]
            canvas.drawPath(squircle(s.toFloat(), s.toFloat(), .31f * s), shade)
        }
        canvas.restore()
    }

    // The icon exactly as the app supplies it
    private fun original(icon: Drawable, n: Int): IntArray {
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        if (icon is AdaptiveIconDrawable) {
            for (layer in listOf(icon.background, icon.foreground)) {
                layer?.setBounds(-n / 4, -n / 4, n + n / 4, n + n / 4)
                layer?.draw(c)
            }
        } else {
            icon.setBounds(0, 0, n, n)
            icon.draw(c)
        }
        val px = IntArray(n * n)
        b.getPixels(px, 0, n, 0, 0, n, n)
        b.recycle()
        return px
    }

    private fun requestTones(app: App, s: Int) {
        if (app.busy || worker.isShutdown) return
        app.busy = true
        val style = flat
        worker.execute {
            val made = runCatching { IconGlass.tones(original(app.icon, s), s, style) }.getOrElse { IntArray(s * s) }
            post { app.tones = made; app.toneStyle = style; app.flatArt = null; app.busy = false; invalidate() }
        }
    }

    private fun retint() {
        ramp = IconGlass.ramp(hue.toFloat(), strength / 100f)
        rampVersion++
        prefs.edit().putInt("hue", hue).putInt("strength", strength).apply()
        invalidate()
    }

    private fun rounded(fill: Int, radius: Float): GradientDrawable {
        val shape = GradientDrawable()
        shape.setColor(fill)
        shape.cornerRadius = radius
        return shape
    }

    private fun customize() {
        val pad = (18 * dp).toInt()
        val sheet = LinearLayout(context)
        sheet.orientation = LinearLayout.VERTICAL
        sheet.setPadding(pad, pad / 2, pad, pad)
        var dialog: AlertDialog? = null

        fun heading(name: String) {
            val label = TextView(context)
            label.setText(name)
            label.setTextColor(Color.argb(160, 255, 255, 255))
            label.setPadding(0, pad / 2, 0, pad / 3)
            sheet.addView(label)
        }
        // an iOS segmented control; returns a function that repaints the selection
        fun segments(names: List<String>, chosen: () -> Int, pick: (Int) -> Unit): () -> Unit {
            val row = LinearLayout(context)
            row.background = rounded(Color.argb(36, 255, 255, 255), 14 * dp)
            row.setPadding(4, 4, 4, 4)
            val items = names.map { TextView(context) }
            val repaint = {
                items.forEachIndexed { i, item ->
                    item.background = rounded(if (i == chosen()) Color.WHITE else Color.TRANSPARENT, 11 * dp)
                    item.setTextColor(if (i == chosen()) Color.BLACK else Color.WHITE)
                }
            }
            items.forEachIndexed { i, item ->
                item.setText(names[i])
                item.gravity = Gravity.CENTER
                item.setPadding(0, pad / 2, 0, pad / 2)
                item.setOnClickListener { pick(i); repaint() }
                row.addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            repaint()
            sheet.addView(row)
            return repaint
        }
        fun track(colors: IntArray): GradientDrawable {
            val line = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors)
            line.cornerRadius = 12 * dp
            return line
        }
        fun slider(top: Int, start: Int, change: (Int) -> Unit): SeekBar {
            val bar = SeekBar(context)
            bar.setMax(top)
            bar.setProgress(start)
            bar.maxHeight = (16 * dp).toInt()
            bar.minHeight = (16 * dp).toInt()
            bar.setPadding(pad, pad / 2, pad, pad / 2)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { change(progress) }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            sheet.addView(bar)
            return bar
        }

        heading("Style")
        val style = segments(listOf("Amber", "Brown", "Dark", "Light", "Shades"), { if (flat == 0) look else flat + 1 }) {
            if (it < 2) { flat = 0; look = it } else flat = it - 1
            prefs.edit().putInt("flat", flat).putInt("look", look).apply()
            invalidate()
        }
        heading("Tint colour")
        var amount: SeekBar? = null
        fun tinted() {
            if (flat == 0) { flat = 1; prefs.edit().putInt("flat", flat).apply(); style() }
            retint()
            amount?.progressDrawable = track(intArrayOf(IconGlass.ramp(0f, 0f)[165], IconGlass.ramp(hue.toFloat(), 1f)[165]))
        }
        val colour = slider(360, hue) { hue = it; tinted() }
        colour.progressDrawable = track(IntArray(13) { IconGlass.ramp(it * 30f, .9f)[170] })
        amount = slider(100, strength) { strength = it; tinted() }
        amount?.progressDrawable = track(intArrayOf(IconGlass.ramp(0f, 0f)[165], IconGlass.ramp(hue.toFloat(), 1f)[165]))

        val swatches = LinearLayout(context)
        // grey, red, amber, yellow, sage, blue, violet, rose
        for ((h, k) in listOf(0 to 0, 29 to 85, 62 to 85, 95 to 80, 150 to 45, 255 to 85, 305 to 80, 355 to 70)) {
            val dot = View(context)
            dot.background = rounded(IconGlass.ramp(h.toFloat(), k / 100f)[165], 40 * dp)
            dot.setOnClickListener { colour.setProgress(h); amount?.setProgress(k) }
            val size = LinearLayout.LayoutParams(0, (34 * dp).toInt(), 1f)
            size.setMargins(8, pad / 2, 8, 0)
            swatches.addView(dot, size)
        }
        sheet.addView(swatches)

        heading("Wallpaper")
        segments(listOf("Fireworks", "Dusk", "Photo"), { listOf(2, 0, 1)[styles.getInt("paper", 1)] }) {
            if (it == 2) { dialog?.dismiss(); onPick() }
            else { styles.edit().putInt("paper", it + 1).apply(); prepare() }
        }

        val made = AlertDialog.Builder(context).setView(sheet).create()
        dialog = made
        made.window?.setBackgroundDrawable(rounded(Color.argb(238, 28, 28, 32), 30 * dp))
        made.window?.setGravity(Gravity.BOTTOM)
        made.window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        made.show()
    }

    private fun inkColor() = if (flat == 0) Color.rgb(250, 243, 232) else ramp[if (flat == 2) 40 else 222]
    private fun onInk() = if (flat == 0) Color.rgb(40, 24, 14) else ramp[if (flat == 2) 232 else 42]

    // ---- widgets: a clock and this month, from the phone's own time
    private fun widgetW() = (width / 4f + iconSize()).toInt()
    private fun widgetH() = (pitch() + iconSize()).toInt()
    private fun widgetX(n: Int) = (width / 4f - iconSize()) / 2f + n * width / 2f

    private fun widgets(c: Canvas, shift: Float) {
        val w = widgetW()
        val h = widgetH()
        val k = .2f * w
        val rim = rimWidget?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(IconGlass.frame(w, h, k, iconSize() / 214f), w, h, Bitmap.Config.ARGB_8888).also { rimWidget = it }
        val now = Calendar.getInstance()
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkColor(); textAlign = Paint.Align.CENTER; strokeCap = Paint.Cap.ROUND
            typeface = Typeface.DEFAULT_BOLD
        }
        for (n in 0..1) {
            val x = widgetX(n) + shift
            c.save()
            c.translate(x, top())
            glass(c, x, top(), w, h, k, tileTints[look], rim)
            if (n == 0) clockFace(c, w / 2f, h / 2f, w * .43f, now, ink) else month(c, w, h, now, ink)
            c.restore()
            ink.color = inkColor()
            c.drawText(if (n == 0) "Clock" else "Calendar", x + w / 2f, top() + h + 17 * dp, text)
        }
        postInvalidateDelayed(60000 - System.currentTimeMillis() % 60000)
    }

    private fun clockFace(c: Canvas, cx: Float, cy: Float, r: Float, now: Calendar, ink: Paint) {
        fun spoke(turn: Float, from: Float, to: Float, width: Float) {
            val a = turn * 2 * Math.PI - Math.PI / 2
            ink.strokeWidth = width
            c.drawLine(cx + (cos(a) * from).toFloat(), cy + (sin(a) * from).toFloat(),
                cx + (cos(a) * to).toFloat(), cy + (sin(a) * to).toFloat(), ink)
        }
        for (i in 0 until 48) spoke(i / 48f, if (i % 4 == 0) r * .82f else r * .9f, r, 1.4f * dp)
        ink.textSize = r * .24f
        for ((i, t) in listOf("12", "3", "6", "9").withIndex()) {
            val a = i * Math.PI / 2 - Math.PI / 2
            c.drawText(t, cx + (cos(a) * r * .63f).toFloat(), cy + (sin(a) * r * .63f).toFloat() + r * .085f, ink)
        }
        val m = now.get(Calendar.MINUTE) / 60f
        spoke((now.get(Calendar.HOUR) + m) / 12f, 0f, r * .5f, 5 * dp)
        spoke(m, 0f, r * .78f, 3.5f * dp)
        c.drawCircle(cx, cy, 4 * dp, ink)
    }

    private fun month(c: Canvas, w: Int, h: Int, now: Calendar, ink: Paint) {
        val pad = w * .09f
        val col = (w - 2 * pad) / 7f
        val row = (h - 2 * pad) / 8f
        ink.textSize = row * .62f
        ink.textAlign = Paint.Align.LEFT
        c.drawText(now.getDisplayName(Calendar.MONTH, Calendar.LONG, Locale.getDefault())?.uppercase() ?: "", pad, pad + row * .7f, ink)
        ink.textAlign = Paint.Align.CENTER
        "MTWTFSS".forEachIndexed { i, d -> c.drawText(d.toString(), pad + col * (i + .5f), pad + row * 1.8f, ink) }
        val first = (now.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
        val lead = (first.get(Calendar.DAY_OF_WEEK) + 5) % 7
        val today = now.get(Calendar.DAY_OF_MONTH)
        for (day in 1..now.getActualMaximum(Calendar.DAY_OF_MONTH)) {
            val cell = lead + day - 1
            val x = pad + col * (cell % 7 + .5f)
            val y = pad + row * (cell / 7 + 2.9f)
            ink.color = inkColor()
            if (day == today) {
                c.drawCircle(x, y - row * .22f, row * .48f, ink)
                ink.color = onInk()
            }
            c.drawText(day.toString(), x, y, ink)
        }
    }

    // ---- icons: style 0 uses the best layer Android offers, 1 reads the middle only, 2 is the plain shape
    private fun glyph(app: App, n: Int, style: Int): Bitmap {
        val name = "icon-$LOOK-${app.target.flattenToString().hashCode()}-${app.stamp}-$style-$n.png"
        val file = File(context.cacheDir, name)
        if (file.exists()) BitmapFactory.decodeFile(file.path)?.let { if (it.width == n) return it }

        val m = n * 2 // drawn large, then halved, for smooth edges
        val adaptive = app.icon as? AdaptiveIconDrawable
        fun render(vararg layers: Drawable?): IntArray {
            val b = Bitmap.createBitmap(m, m, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(b)
            for (d in layers) {
                if (d == null) continue
                if (adaptive != null) d.setBounds(-m / 4, -m / 4, m + m / 4, m + m / 4) else d.setBounds(0, 0, m, m)
                d.draw(canvas)
            }
            val px = IntArray(m * m)
            b.getPixels(px, 0, m, 0, 0, m, m)
            b.recycle()
            return px
        }

        var mask: FloatArray? = null
        if (style == 0 && adaptive != null) {
            val mono: Drawable? = if (Build.VERSION.SDK_INT >= 33) adaptive.monochrome else null
            if (mono != null) mask = IconGlass.mono(render(mono))
            if (mask == null) mask = IconGlass.foreground(render(adaptive.foreground), m)
        }
        val ready = mask
        val pixels = if (ready != null) IconGlass.bevel(IconGlass.fit(ready, m), m) else {
            val source = when {
                adaptive == null -> render(app.icon)
                style == 2 -> render(adaptive.foreground)
                else -> render(adaptive.background, adaptive.foreground)
            }
            IconGlass.icon(source, m, style)
        }
        val out = Bitmap.createBitmap(pixels, n, n, Bitmap.Config.ARGB_8888)
        runCatching { file.outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        return out
    }

    private fun request(app: App, s: Int) {
        if (app.busy || worker.isShutdown) return
        app.busy = true
        val style = styles.getInt(app.target.flattenToString(), 0)
        worker.execute {
            val made = runCatching { glyph(app, s, style) }.getOrElse { Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888) }
            post { app.glyph = made; app.busy = false; invalidate() }
        }
    }

    override fun onDetachedFromWindow() {
        worker.shutdown()
        super.onDetachedFromWindow()
    }

    // ---- touch
    private fun appAt(x: Float, y: Float): App? {
        val s = iconSize()
        if (y >= dockTop()) return dock.indices.firstOrNull { x >= dockX(it) && x <= dockX(it) + s }?.let { dock[it] }
        if (y < top() || y >= top() + rows() * pitch()) return null
        val page = ((x + offset) / width).toInt()
        val col = ((x + offset - page * width) / (width / 4f)).toInt().coerceIn(0, 3)
        return apps.getOrNull(page * perPage() + ((y - top()) / pitch()).toInt() * 4 + col - held0())
    }

    private fun settle(page: Int) {
        val target = page.coerceIn(0, pages() - 1) * width
        scroller.startScroll(offset.toInt(), 0, target - offset.toInt(), 0, 280)
        postInvalidateOnAnimation()
    }

    private fun cycleStyle(app: App) {
        if (app.busy) return
        val key = app.target.flattenToString()
        val next = (styles.getInt(key, 0) + 1) % 3
        styles.edit().putInt(key, next).apply()
        app.glyph = null
        invalidate()
        Toast.makeText(context, "Icon style ${next + 1} of 3", Toast.LENGTH_SHORT).show()
    }

    private fun launch(app: App) {
        val open = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(app.target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { context.startActivity(open) }.onFailure {
            Toast.makeText(context, "Couldn't open that app", Toast.LENGTH_SHORT).show()
            reload()
        }
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true); flung = false; startPage = (offset / max(1, width)).roundToInt()
            held = appAt(e.x, e.y); invalidate(); return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            held = null; offset = (offset + distanceX).coerceIn(0f, limit()); invalidate(); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            flung = true; settle(startPage + if (velocityX < 0) 1 else -1); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val app = appAt(e.x, e.y)
            if (app != null) launch(app)
            else if (held0() > 0 && offset < 1 && e.y >= top() && e.y < top() + widgetH()) {
                val open = if (e.x < width / 2f) Intent(AlarmClock.ACTION_SHOW_ALARMS)
                else Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR)
                val clock = if (e.x < width / 2f) (apps + dock).firstOrNull { "clock" in it.target.packageName } else null
                if (clock != null) launch(clock) else runCatching { context.startActivity(open) }
            }
            else if (e.y >= pillTop() && e.y < dockTop() && e.x > width / 2f - 50 * dp && e.x < width / 2f + 50 * dp)
                runCatching { context.startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra("query", "")) }
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            val app = appAt(e.x, e.y)
            if (app != null && flat == 0) cycleStyle(app) else customize()
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            held = null
            if (!flung && width > 0) settle((offset / width).roundToInt())
            invalidate()
        }
        return handled
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) { offset = scroller.currX.toFloat(); postInvalidateOnAnimation() }
    }
}

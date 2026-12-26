package dev.glass.launcher

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.TextPaint
import android.text.TextUtils
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.OverScroller
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.max

private const val LOOK = 4 // raise when the drawing changes, so cached icons are redrawn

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
        if (view.load(uri)) getPreferences(MODE_PRIVATE).edit().putString("wallpaper", uri.toString()).apply()
        else Toast.makeText(this, "Couldn't open that image", Toast.LENGTH_SHORT).show()
    }
}

private class App(val label: String, val target: ComponentName, val icon: Drawable, val stamp: Long) {
    var glyph: Bitmap? = null
    var busy = false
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
    private var scroll = 0f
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

    // Measured from the reference: out = wallpaper * gain + lift
    private val tileTint = tint(.275f, .157f, .067f, 39f, 30f, 23f)
    private val dockTint = tint(.55f, .45f, .37f, 42f, 31f, 23f)

    private fun tint(r: Float, g: Float, b: Float, lr: Float, lg: Float, lb: Float) = ColorMatrixColorFilter(floatArrayOf(
        r, 0f, 0f, 0f, lr,
        0f, g, 0f, 0f, lg,
        0f, 0f, b, 0f, lb,
        0f, 0f, 0f, 1f, 0f))

    // ---- layout
    private fun iconSize() = (width / 4f * .68f).toInt()
    private fun pitch() = width / 4f * 1.12f
    @Suppress("DEPRECATION")
    private fun topInset() = (rootWindowInsets?.systemWindowInsetTop ?: 0).toFloat()
    @Suppress("DEPRECATION")
    private fun bottomInset() = (rootWindowInsets?.systemWindowInsetBottom ?: 0).toFloat()
    private fun margin() = topInset() + 20 * dp
    private fun dockHeight() = iconSize() + 28 * dp
    private fun dockTop() = height - bottomInset() - 10 * dp - dockHeight()
    private fun dockX(j: Int): Float {
        val slot = (width - 20 * dp) / 4f
        return 10 * dp + slot * (j + (4 - dock.size) / 2f) + (slot - iconSize()) / 2f
    }
    private fun limit() = max(0f, margin() + ((apps.size + 3) / 4) * pitch() - dockTop() + 8 * dp)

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
            }.distinct()
            post {
                dock = picks
                apps = found.filter { it !in picks }
                scroll = scroll.coerceIn(0f, limit())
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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = prepare()

    private fun prepare() {
        if (width < 8 || height < 8) return
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val smoothPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val p = picked
        if (p != null) {
            val s = max(width.toFloat() / p.width, height.toFloat() / p.height)
            val w = p.width * s
            val h = p.height * s
            c.drawBitmap(p, null, RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), smoothPaint)
        } else {
            val w = width / 2
            val h = height / 2
            val dusk = Bitmap.createBitmap(IconGlass.wallpaper(w, h), w, h, Bitmap.Config.ARGB_8888)
            c.drawBitmap(dusk, null, Rect(0, 0, width, height), smoothPaint)
        }
        sharp = bmp
        soft = blur(Bitmap.createScaledBitmap(bmp, max(1, width / 8), max(1, height / 8), true))
        rimTile = null
        rimDock = null
        invalidate()
    }

    private fun blur(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        var a = IntArray(w * h)
        var b = IntArray(w * h)
        src.getPixels(a, 0, w, 0, 0, w, h)
        repeat(4) { pass ->
            for (y in 0 until h) for (x in 0 until w) {
                var r = 0
                var g = 0
                var bl = 0
                for (k in -2..2) {
                    val p = if (pass % 2 == 0) a[y * w + (x + k).coerceIn(0, w - 1)] else a[(y + k).coerceIn(0, h - 1) * w + x]
                    r += Color.red(p); g += Color.green(p); bl += Color.blue(p)
                }
                b[y * w + x] = Color.rgb(r / 5, g / 5, bl / 5)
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

    // Draws a glass surface whose top-left is at screen position x, y (the canvas is already moved there)
    private fun glass(c: Canvas, x: Float, y: Float, w: Int, h: Int, k: Float, filter: ColorMatrixColorFilter, rim: Bitmap) {
        val bg = soft ?: return
        val wall = sharp ?: return
        val path = squircle(w.toFloat(), h.toFloat(), k)
        shade.color = Color.BLACK
        shade.setShadowLayer(9 * dp, 0f, 3 * dp, Color.argb(80, 50, 20, 5))
        c.drawPath(path, shade)
        val local = Matrix()
        local.setScale(width.toFloat() / bg.width, height.toFloat() / bg.height)
        local.postTranslate(-x, -y)
        fill.shader = BitmapShader(bg, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(local) }
        fill.colorFilter = filter
        c.drawPath(path, fill)
        // thick-glass lip: surroundings squeezed into the edge
        val lens = Matrix()
        lens.setTranslate(-x - w / 2f, -y - h / 2f)
        lens.postScale(1 / 1.22f, 1 / 1.22f)
        lens.postTranslate(w / 2f, h / 2f)
        lip.shader = BitmapShader(wall, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(lens) }
        lip.alpha = 48
        lip.strokeWidth = 7 * iconSize() / 214f
        val inset = lip.strokeWidth / 2
        c.save()
        c.scale(1 - 2 * inset / w, 1 - 2 * inset / h, w / 2f, h / 2f)
        c.drawPath(path, lip)
        c.restore()
        c.drawBitmap(rim, 0f, 0f, null)
    }

    private fun drawIcon(canvas: Canvas, app: App, x: Float, y: Float, s: Int) {
        val rim = rimTile?.takeIf { it.width == s }
            ?: Bitmap.createBitmap(IconGlass.frame(s, s, .31f * s, s / 214f), s, s, Bitmap.Config.ARGB_8888).also { rimTile = it }
        canvas.save()
        canvas.translate(x, y)
        if (app === held) canvas.scale(.92f, .92f, s / 2f, s / 2f)
        glass(canvas, x, y, s, s, .31f * s, tileTint, rim)
        val art = app.glyph
        if (art == null || art.width != s) request(app, s)
        if (art != null) canvas.drawBitmap(art, 0f, 0f, null)
        else {
            initial.textSize = s * .42f
            canvas.drawText(app.label.take(1).uppercase(), s / 2f, s * .65f, initial)
        }
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        val wall = sharp ?: return
        canvas.drawBitmap(wall, 0f, 0f, null)
        val s = iconSize()
        if (s < 8) return
        val cell = width / 4f
        val bottom = dockTop()

        canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), bottom - 4 * dp)
        apps.forEachIndexed { i, app ->
            val x = (i % 4) * cell + (cell - s) / 2
            val y = margin() + (i / 4) * pitch() - scroll
            if (y < height && y + pitch() > 0) {
                drawIcon(canvas, app, x, y, s)
                val name = TextUtils.ellipsize(app.label, text, cell - 8 * dp, TextUtils.TruncateAt.END)
                canvas.drawText(name, 0, name.length, x + s / 2f, y + s + 18 * dp, text)
            }
        }
        canvas.restore()

        if (dock.isEmpty()) return
        val w = (width - 20 * dp).toInt()
        val h = dockHeight().toInt()
        val rim = rimDock?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(IconGlass.frame(w, h, .42f * h, s / 214f), w, h, Bitmap.Config.ARGB_8888).also { rimDock = it }
        canvas.save()
        canvas.translate(10 * dp, bottom)
        glass(canvas, 10 * dp, bottom, w, h, .42f * h, dockTint, rim)
        canvas.restore()
        dock.forEachIndexed { j, app -> drawIcon(canvas, app, dockX(j), bottom + (dockHeight() - s) / 2f, s) }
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
        if (y >= dockTop()) {
            val s = iconSize()
            return dock.indices.firstOrNull { x >= dockX(it) && x <= dockX(it) + s }?.let { dock[it] }
        }
        val row = (y + scroll - margin()) / pitch()
        if (row < 0) return null
        return apps.getOrNull(row.toInt() * 4 + (x / (width / 4f)).toInt().coerceIn(0, 3))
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
            scroller.forceFinished(true); held = appAt(e.x, e.y); invalidate(); return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            held = null; scroll = (scroll + distanceY).coerceIn(0f, limit()); invalidate(); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            scroller.fling(0, scroll.toInt(), 0, -velocityY.toInt(), 0, 0, 0, limit().toInt()); postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean { appAt(e.x, e.y)?.let { launch(it) }; return true }
        override fun onLongPress(e: MotionEvent) {
            val app = appAt(e.x, e.y)
            if (app != null) cycleStyle(app) else onPick()
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            held = null
            invalidate()
        }
        return handled
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) { scroll = scroller.currY.toFloat(); postInvalidateOnAnimation() }
    }
}

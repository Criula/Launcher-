package dev.glass.launcher

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.OverScroller
import android.widget.Toast
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.sin
import java.util.concurrent.Executors
import kotlin.math.max

class MainActivity : Activity() {
    private lateinit var view: GlassView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        view = GlassView(this) {
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
            runCatching { startActivityForResult(pick, 1) }
        }
        setContentView(view)
        getPreferences(MODE_PRIVATE).getString("wallpaper", null)?.let { view.load(Uri.parse(it)) }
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

private class App(val label: String, val target: ComponentName, val icon: Drawable) { var glyph: Bitmap? = null; var busy = false }

class GlassView(context: Context, private val onPick: () -> Unit) : View(context) {
    private val dp = resources.displayMetrics.density
    private var apps = listOf<App>()
    private var picked: Bitmap? = null
    private var sharp: Bitmap? = null
    private var soft: Bitmap? = null
    private var scroll = 0f
    private val scroller = OverScroller(context)
    private val worker = Executors.newSingleThreadExecutor()
    private val styles = context.getSharedPreferences("styles", Context.MODE_PRIVATE)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 12 * dp; textAlign = Paint.Align.CENTER
        setShadowLayer(4 * dp, 0f, dp, Color.argb(150, 0, 0, 0))
    }

    // Brown tint measured from the reference: out = wallpaper * gain + lift
    private val tint = ColorMatrixColorFilter(floatArrayOf(
        .275f, 0f, 0f, 0f, 39f,
        0f, .157f, 0f, 0f, 30f,
        0f, 0f, .067f, 0f, 23f,
        0f, 0f, 0f, 1f, 0f))

    fun reload() {
        val pm = context.packageManager
        val own = context.packageName
        val known = apps.associateBy { it.target }
        thread {
            val found = runCatching {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .filter { it.activityInfo.packageName != own }
                    .map {
                        val t = ComponentName(it.activityInfo.packageName, it.activityInfo.name)
                        known[t] ?: App(
                            runCatching { it.loadLabel(pm).toString() }.getOrDefault(t.packageName), t,
                            runCatching { it.loadIcon(pm) }.getOrElse { pm.defaultActivityIcon })
                    }
                    .sortedBy { it.label.lowercase() }
            }.getOrNull() ?: return@thread
            post {
                apps = found
                scroll = scroll.coerceIn(0f, limit())
                invalidate()
            }
        }
    }

    // Cap both sides of the picture, so a very tall or wide image can't run out of memory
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
        if (width == 0 || height == 0) return
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = picked
        if (p != null) {
            val s = max(width.toFloat() / p.width, height.toFloat() / p.height)
            val w = p.width * s
            val h = p.height * s
            c.drawBitmap(p, null, RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        } else sunset(c)
        sharp = bmp
        soft = blur(Bitmap.createScaledBitmap(bmp, max(1, width / 8), max(1, height / 8), true))
        invalidate()
    }

    private fun sunset(c: Canvas) {
        val sky = Paint()
        sky.shader = LinearGradient(0f, 0f, 0f, height.toFloat(),
            intArrayOf(Color.rgb(147, 112, 92), Color.rgb(207, 160, 136), Color.rgb(76, 48, 36)), null, Shader.TileMode.CLAMP)
        c.drawPaint(sky)
        val cloud = Paint(Paint.ANTI_ALIAS_FLAG)
        for ((cx, cy, rad) in listOf(Triple(.2f, .3f, .55f), Triple(.85f, .18f, .45f), Triple(.55f, .62f, .7f))) {
            cloud.shader = RadialGradient(cx * width, cy * height, rad * width,
                Color.argb(120, 233, 196, 166), Color.argb(0, 233, 196, 166), Shader.TileMode.CLAMP)
            c.drawCircle(cx * width, cy * height, rad * width, cloud)
        }
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(36, 26, 16); strokeCap = Paint.Cap.ROUND }
        val r = java.util.Random(7)
        fun branch(x: Float, y: Float, a: Float, len: Float, w: Float) {
            val x2 = x + cos(a) * len
            val y2 = y + sin(a) * len
            ink.strokeWidth = w
            c.drawLine(x, y, x2, y2, ink)
            if (w > 2 * dp) {
                branch(x2, y2, a - .3f - r.nextFloat() * .5f, len * .76f, w * .65f)
                branch(x2, y2, a + .3f + r.nextFloat() * .5f, len * .76f, w * .65f)
            } else repeat(14) {
                val lx = x2 + (r.nextFloat() - .5f) * 34 * dp
                val ly = y2 + (r.nextFloat() - .5f) * 34 * dp
                c.drawOval(lx - 4 * dp, ly - 2 * dp, lx + 4 * dp, ly + 2 * dp, ink)
            }
        }
        branch(width * 1.02f, height * 1f, -2f, width * .2f, 9 * dp)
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

    private fun squircle(s: Float, inset: Float): Path {
        val a = inset
        val z = s - inset
        val k = s * .31f - inset
        val c = k * .3f
        return Path().apply {
            moveTo(a + k, a); lineTo(z - k, a); cubicTo(z - c, a, z, a + c, z, a + k)
            lineTo(z, z - k); cubicTo(z, z - c, z - c, z, z - k, z)
            lineTo(a + k, z); cubicTo(a + c, z, a, z - c, a, z - k)
            lineTo(a, a + k); cubicTo(a, a + c, a + c, a, a + k, a); close()
        }
    }

    // One edge stroke, kept inside the tile. Widths are in reference pixels (tile = 214).
    private fun rim(c: Canvas, s: Float, inset: Float, w: Float, x1: Float, y1: Float, colors: IntArray, stops: FloatArray) {
        val u = s / 214f
        line.strokeWidth = w * u
        line.shader = LinearGradient(0f, 0f, x1 * s, y1 * s, colors, stops, Shader.TileMode.CLAMP)
        c.drawPath(squircle(s, (inset + w / 2) * u), line)
    }

    private fun tile(c: Canvas, x: Float, y: Float, s: Float, bg: Bitmap) {
        val path = squircle(s, 0f)
        shade.color = Color.BLACK
        shade.setShadowLayer(s * .05f, 0f, s * .02f, Color.argb(75, 60, 25, 5))
        c.drawPath(path, shade)
        val local = Matrix()
        local.setScale(width.toFloat() / bg.width, height.toFloat() / bg.height)
        local.postTranslate(-x, -y)
        fill.shader = BitmapShader(bg, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(local) }
        fill.colorFilter = tint
        c.drawPath(path, fill)

        sharp?.let { wall ->
            val half = s / 2f
            val lens = Matrix()
            lens.setTranslate(-x - half, -y - half)
            lens.postScale(1 / 1.22f, 1 / 1.22f)
            lens.postTranslate(half, half)
            line.shader = BitmapShader(wall, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(lens) }
            line.alpha = 48
            line.strokeWidth = 7 * s / 214f
            c.drawPath(squircle(s, 3.5f * s / 214f), line)
            line.alpha = 255
        }

        fun warm(a: Int) = Color.argb(a, 255, 215, 185)
        fun dark(a: Int) = Color.argb(a, 30, 6, 0)
        val glow = intArrayOf(warm(22), warm(0), warm(0), warm(14))
        for (w in floatArrayOf(9f, 5f, 2f)) rim(c, s, 0f, w, 0f, 1f, glow, floatArrayOf(0f, .14f, .88f, 1f))
        rim(c, s, 0f, 2f, 1f, 0f, intArrayOf(dark(200), dark(0), dark(0), dark(140)), floatArrayOf(0f, .08f, .92f, 1f))
        rim(c, s, 2f, 1.8f, 1f, 0f, intArrayOf(warm(33), warm(0), warm(0), warm(28)), floatArrayOf(0f, .18f, .82f, 1f))
        rim(c, s, 0f, 1.8f, 1f, 1f, intArrayOf(warm(125), warm(22), warm(0), warm(16), warm(100)), floatArrayOf(0f, .16f, .5f, .84f, 1f))
    }

    // Style 0: the app's own one-colour layer, else split the flat art. 1: split the middle only. 2: plain shape.
    private fun glyph(app: App, n: Int, style: Int): Bitmap {
        val adaptive = app.icon as? AdaptiveIconDrawable
        fun render(vararg layers: Drawable?): IntArray {
            val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(b)
            for (d in layers) {
                if (d == null) continue
                if (adaptive != null) d.setBounds(-n / 4, -n / 4, n + n / 4, n + n / 4) else d.setBounds(0, 0, n, n)
                d.draw(canvas)
            }
            val px = IntArray(n * n)
            b.getPixels(px, 0, n, 0, 0, n, n)
            b.recycle()
            return px
        }
        var mask: FloatArray? = null
        val mono: Drawable? = if (Build.VERSION.SDK_INT >= 33) adaptive?.monochrome else null
        if (style == 0 && mono != null) {
            val a = render(mono)
            val m = FloatArray(n * n) { (a[it] ushr 24) / 255f }
            val cover = m.count { it > .5f } / (n * n).toFloat()
            if (cover in 0.02f..0.6f) mask = m
        }
        if (mask == null && style < 2) {
            val px = if (adaptive != null) render(adaptive.background, adaptive.foreground) else render(app.icon)
            mask = IconGlass.split(if (style == 1) IconGlass.zoom(px, n, .68f) else px, n)
        }
        val shape = mask ?: render(adaptive?.foreground ?: app.icon).let { a -> FloatArray(n * n) { (a[it] ushr 24) / 255f } }
        val glass = Bitmap.createBitmap(IconGlass.shade(IconGlass.fit(shape, n), n), n, n, Bitmap.Config.ARGB_8888)

        val out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val alpha = glass.extractAlpha()
        val u = n / 214f
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.argb(110, 35, 10, 0)
        p.maskFilter = BlurMaskFilter(7 * u, BlurMaskFilter.Blur.NORMAL)
        c.drawBitmap(alpha, 0f, 3 * u, p)
        c.drawBitmap(glass, 0f, 0f, null)
        // nothing may spill past the tile
        val outside = squircle(n.toFloat(), 2 * u).apply { fillType = Path.FillType.INVERSE_WINDING }
        c.drawPath(outside, Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) })
        alpha.recycle()
        glass.recycle()
        return out
    }

    // Icons are processed one at a time off the main thread, so scrolling stays smooth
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

    private fun appAt(x: Float, y: Float): App? {
        val cell = width / 4f
        val row = (y + scroll - 56 * dp) / (cell * 1.12f)
        if (row < 0) return null
        return apps.getOrNull(row.toInt() * 4 + (x / cell).toInt().coerceIn(0, 3))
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

    override fun onDraw(canvas: Canvas) {
        val wall = sharp ?: return
        val bg = soft ?: return
        canvas.drawBitmap(wall, 0f, 0f, null)
        val cell = width / 4f
        val s = (cell * .68f).toInt()
        if (s < 8) return
        apps.forEachIndexed { i, app ->
            val x = (i % 4) * cell + (cell - s) / 2
            val y = 56 * dp + (i / 4) * cell * 1.12f - scroll
            if (y > height || y + cell * 1.12f < 0) return@forEachIndexed
            canvas.save()
            canvas.translate(x, y)
            tile(canvas, x, y, s.toFloat(), bg)
            val art = app.glyph
            if (art == null || art.width != s) request(app, s)
            if (art != null) canvas.drawBitmap(art, 0f, 0f, null)
            canvas.restore()
            val name = TextUtils.ellipsize(app.label, text, cell - 8 * dp, TextUtils.TruncateAt.END)
            canvas.drawText(name, 0, name.length, x + s / 2f, y + s + 18 * dp, text)
        }
    }

    private fun limit() = max(0f, 56 * dp + ((apps.size + 3) / 4) * width / 4f * 1.12f - height + 72 * dp)

    private fun launch(x: Float, y: Float) {
        val app = appAt(x, y) ?: return
        val open = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(app.target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { context.startActivity(open) }.onFailure {
            Toast.makeText(context, "Couldn't open that app", Toast.LENGTH_SHORT).show()
            reload()
        }
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            scroll = (scroll + distanceY).coerceIn(0f, limit()); invalidate(); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            scroller.fling(0, scroll.toInt(), 0, -velocityY.toInt(), 0, 0, 0, limit().toInt()); postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean { launch(e.x, e.y); return true }
        override fun onLongPress(e: MotionEvent) {
            val app = appAt(e.x, e.y)
            if (app != null) cycleStyle(app) else onPick()
        }
    })

    override fun onTouchEvent(event: MotionEvent) = gestures.onTouchEvent(event)

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) { scroll = scroller.currY.toFloat(); postInvalidateOnAnimation() }
    }
}

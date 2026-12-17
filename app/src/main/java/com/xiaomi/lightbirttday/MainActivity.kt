package com.xiaomi.lightbirttday

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/* Colores de los foquitos (los usan la vista de luces y los iconos de la app). */
private val LIGHT_COLORS = intArrayOf(
    Color.rgb(255, 59, 48),
    Color.rgb(255, 204, 0),
    Color.rgb(52, 199, 89),
    Color.rgb(10, 132, 255),
    Color.rgb(255, 149, 0)
)

/** Un marco de luces: la pantalla completa o una ventana flotante/dividida. */
data class LightFrame(
    val rect: RectF,
    val layer: Int = 0,               // orden de apilado: mayor = más al frente
    val isScreen: Boolean = false,
    val key: String = ""
)

/* ------------------------------------------------------------------ */
/*  Vista de luces (optimizada)                                        */
/*                                                                     */
/*  - Cada foquito es un "sprite" (bitmap) prerenderizado: por cuadro   */
/*    solo se cambia su transparencia y se dibuja.                     */
/*  - El cable y la posición de cada foquito se calculan una sola vez  */
/*    por tamaño de marco y se guardan en caché.                       */
/*  - La animación se detiene cuando la ventana no es visible.         */
/* ------------------------------------------------------------------ */
class LightsView(context: Context) : View(context) {

    private var shown: List<LightFrame> = emptyList()
    private var screenRects: List<RectF> = emptyList()
    private var windowRects: List<RectF> = emptyList()   // de atrás hacia delante

    var frames: List<LightFrame>
        get() = shown
        set(value) {
            shown = value
            screenRects = value.filter { it.isScreen }.map { RectF(it.rect) }
            windowRects = value.filter { !it.isScreen }.sortedBy { it.layer }.map { RectF(it.rect) }
            invalidate()
        }

    // --- Estilo (ajusta a tu gusto) ---
    private val d = resources.displayMetrics.density
    private val bulbRadius = 4f * d
    private val spacing = 34f * d         // distancia entre foquitos
    private val inset = 2f * d            // separación con el borde
    private val swagLength = 96f * d      // distancia entre "ganchos" del cable
    private val sag = 7f * d              // profundidad de la curva del cable

    private val wirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 20, 20, 20)
        strokeWidth = 1.5f * d
        style = Paint.Style.STROKE
    }
    private val spritePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // --- Sprites de los foquitos (uno por color) ---
    private var spriteOx = 0f
    private var spriteOy = 0f
    private val sprites: Array<Bitmap> = buildSprites()

    private fun buildSprites(): Array<Bitmap> {
        val r = bulbRadius
        val wpx = ceil(6.4f * r).toInt() + 2
        val hpx = ceil(6.4f * r).toInt() + 2
        spriteOx = wpx / 2f
        spriteOy = 2f * r + 1f

        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val socketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(35, 35, 35); style = Paint.Style.FILL
        }
        val bulbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; style = Paint.Style.FILL
        }
        val socketRect = RectF(-r * 0.55f, -r * 0.35f, r * 0.55f, r * 0.45f)
        val highlightRect = RectF(-r * 0.30f, r * 0.45f, -r * 0.02f, r * 1.05f)
        val shape = Path().apply {
            moveTo(-r * 0.48f, 0f)
            quadTo(-r * 0.95f, r * 1.05f, 0f, r * 2.25f)
            quadTo(r * 0.95f, r * 1.05f, r * 0.48f, 0f)
            close()
        }

        return Array(LIGHT_COLORS.size) { index ->
            val bmp = Bitmap.createBitmap(wpx, hpx, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.translate(spriteOx, spriteOy)

            glow.color = LIGHT_COLORS[index]
            glow.alpha = 75
            c.drawCircle(0f, r * 1.2f, r * 3.2f, glow)       // halo exterior
            glow.alpha = 110
            c.drawCircle(0f, r * 1.2f, r * 1.8f, glow)       // halo interior

            c.drawRoundRect(socketRect, r * 0.2f, r * 0.2f, socketPaint)   // casquillo

            bulbPaint.color = LIGHT_COLORS[index]
            c.drawPath(shape, bulbPaint)                      // bombilla tipo lágrima

            highlight.alpha = 190
            c.drawOval(highlightRect, highlight)              // reflejo
            bmp
        }
    }

    // --- Geometría en caché: cable + posición/ángulo de cada foquito ---
    private class Geometry(
        val cable: Path,
        val x: FloatArray,
        val y: FloatArray,
        val angle: FloatArray
    )

    private val geoCache = LinkedHashMap<Long, Geometry>(8, 0.75f, true)

    private fun geometryFor(w: Float, h: Float): Geometry {
        val key = (w.roundToInt().toLong() shl 32) or (h.roundToInt().toLong() and 0xFFFFFFFFL)
        geoCache[key]?.let { return it }

        val cable = buildCable(w, h)
        val measure = PathMeasure(cable, false)
        val length = measure.length
        val count = (length / spacing).toInt().coerceAtLeast(4)
        val step = length / count
        val xs = FloatArray(count)
        val ys = FloatArray(count)
        val angles = FloatArray(count)
        val pos = FloatArray(2)
        val tan = FloatArray(2)
        for (i in 0 until count) {
            measure.getPosTan(i * step, pos, tan)
            xs[i] = pos[0]
            ys[i] = pos[1]
            // Los foquitos cuelgan hacia adentro, perpendiculares al borde (0/90/180/270°),
            // con una pequeña inclinación que sigue la curva del cable.
            val raw = Math.toDegrees(atan2(tan[1].toDouble(), tan[0].toDouble())).toFloat()
            val snapped = (raw / 90f).roundToInt() * 90f
            angles[i] = snapped + 0.4f * (raw - snapped)
        }

        val g = Geometry(cable, xs, ys, angles)
        geoCache[key] = g
        if (geoCache.size > 8) {                     // se descarta el menos usado
            val it = geoCache.keys.iterator()
            it.next()
            it.remove()
        }
        return g
    }

    /**
     * Cable en forma de guirnalda: sigue el borde y entre "ganchos" se curva un poco hacia
     * adentro. Recorrido en sentido horario: arriba → derecha → abajo → izquierda.
     */
    private fun buildCable(w: Float, h: Float): Path {
        val cable = Path()
        cable.moveTo(0f, 0f)

        fun addSide(x0: Float, y0: Float, x1: Float, y1: Float) {
            val dx = x1 - x0
            val dy = y1 - y0
            val len = hypot(dx, dy)
            val n = max(1, (len / swagLength).roundToInt())
            val nx = -dy / len          // normal hacia el interior
            val ny = dx / len
            for (i in 0 until n) {
                val ax = x0 + dx * i / n
                val ay = y0 + dy * i / n
                val bx = x0 + dx * (i + 1) / n
                val by = y0 + dy * (i + 1) / n
                // La flecha de una curva cuadrática es la mitad del desplazamiento del control
                cable.quadTo(
                    (ax + bx) / 2f + nx * sag * 2f,
                    (ay + by) / 2f + ny * sag * 2f,
                    bx, by
                )
            }
        }

        addSide(0f, 0f, w, 0f)
        addSide(w, 0f, w, h)
        addSide(w, h, 0f, h)
        addSide(0f, h, 0f, 0f)
        return cable
    }

    // --- Animación del parpadeo (30 fps, solo mientras la ventana es visible) ---
    private var phase = 0f
    private var lastDraw = 0L

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = SystemClock.uptimeMillis()
            if (shown.isNotEmpty() && now - lastDraw >= 33) {
                phase = it.animatedValue as Float
                lastDraw = now
                invalidate()
            }
        }
    }

    private fun startAnim() { if (!animator.isStarted) animator.start() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (windowVisibility == VISIBLE) startAnim()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) startAnim() else animator.cancel()
    }

    // --- Dibujo ---
    private fun clipOut(canvas: Canvas, r: RectF) {
        if (Build.VERSION.SDK_INT >= 26) {
            canvas.clipOutRect(r)
        } else {
            @Suppress("DEPRECATION") canvas.clipRect(r, Region.Op.DIFFERENCE)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val screens = screenRects
        val wins = windowRects

        // El marco de pantalla queda oculto detrás de las ventanas flotantes
        for (r in screens) {
            val save = canvas.save()
            for (w in wins) clipOut(canvas, w)
            drawFrame(canvas, r)
            canvas.restoreToCount(save)
        }

        // Cada ventana queda oculta detrás de las que están delante de ella
        for (i in wins.indices) {
            val save = canvas.save()
            for (j in i + 1 until wins.size) clipOut(canvas, wins[j])
            drawFrame(canvas, wins[i])
            canvas.restoreToCount(save)
        }
    }

    private fun drawFrame(canvas: Canvas, r: RectF) {
        val w = r.width() - 2 * inset
        val h = r.height() - 2 * inset
        if (w <= spacing || h <= spacing) return

        val g = geometryFor(w, h)

        canvas.save()
        canvas.translate(r.left + inset, r.top + inset)
        canvas.drawPath(g.cable, wirePaint)

        val n = g.x.size
        for (i in 0 until n) {
            val wave = 0.5f + 0.5f * sin(2.0 * PI * (phase + i * 0.17)).toFloat()
            spritePaint.alpha = ((0.30f + 0.70f * wave) * 255f).toInt()

            canvas.save()
            canvas.translate(g.x[i], g.y[i])
            canvas.rotate(g.angle[i])
            canvas.drawBitmap(sprites[i % sprites.size], -spriteOx, -spriteOy, spritePaint)
            canvas.restore()
        }
        canvas.restore()
    }
}

/* ------------------------------------------------------------------ */
/*  Servicio de accesibilidad: overlay por ENCIMA de las barras        */
/* ------------------------------------------------------------------ */
class LightsAccessibilityService : AccessibilityService() {

    private fun isRecentsVisible(): Boolean = try {
        windows.any { w ->
            val pkg = w.root?.packageName?.toString()
            pkg != null && pkg in launcherPackages && w.type != AccessibilityWindowInfo.TYPE_APPLICATION
        } || windows.any { w ->
            val title = w.title?.toString()?.lowercase().orEmpty()
            "recents" in title || "recent" in title || "tasks" in title
        }
    } catch (e: Exception) {
        false
    }

    companion object {
        const val PREFS = "xmas_lights"
        const val KEY_ON = "on"
        const val KEY_MODE = "mode"   // 0 = pantalla completa, 1 = pantalla completa + ventanas flotantes
        @Volatile var instance: LightsAccessibilityService? = null
    }

    private lateinit var wm: WindowManager
    private var view: LightsView? = null
    @Volatile private var screen = Point(0, 0)

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    // La consulta de ventanas se hace en un hilo aparte para no bloquear el dibujo de las luces.
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("xmas-worker").apply { start() }
    private val bg = Handler(worker.looper)
    private var busy = false
    private var lastRun = 0L
    private var lastSent: List<LightFrame> = emptyList()
    private val trailing = Runnable { runRefresh() }

    // Estado de la multitarea (solo se usa en el hilo de fondo salvo `settling`)
    private var inRecents = false
    private var launcherInactiveSince = 0L
    @Volatile private var settling = false

    private val launcherPackages: Set<String> by lazy {
        val set = hashSetOf(
            "com.miui.home", "com.mi.android.globallauncher",
            "com.sec.android.app.launcher", "com.android.launcher3"
        )
        try {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName?.let { set.add(it) }
        } catch (e: Exception) { /* se usa la lista fija */ }
        set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // En modo "pantalla completa" no hay ventanas que seguir: se ignoran los eventos
        if (view == null || currentMode() == 0) return
        requestRefresh()
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (view != null && prefs.getBoolean(KEY_ON, false)) show()   // rotación: nuevo tamaño
    }

    override fun onUnbind(intent: Intent?): Boolean {
        hide()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        worker.quitSafely()
        super.onDestroy()
    }

    private fun currentMode(): Int = prefs.getInt(KEY_MODE, 0).coerceIn(0, 1)

    /** Aplica el estado guardado (encendido/apagado y modo) sin recrear la ventana si ya existe. */
    fun apply() {
        if (!prefs.getBoolean(KEY_ON, false)) {
            hide()
            return
        }
        if (view == null) {
            show()
        } else {
            lastSent = emptyList()
            runRefresh()
        }
    }

    private fun realScreenSize(): Point {
        val p = Point()
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            p.set(b.width(), b.height())
        } else {
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(p)
        }
        return p
    }

    private fun show() {
        hide()
        try {
            screen = realScreenSize()
            val lp = WindowManager.LayoutParams(
                screen.x, screen.y,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,   // dibujo por GPU
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0; y = 0
                if (Build.VERSION.SDK_INT >= 28) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            lastSent = emptyList()
            view = LightsView(this).also { wm.addView(it, lp) }
            runRefresh()
        } catch (e: Exception) {
            android.util.Log.e("XmasLights", "No se pudo mostrar el overlay", e)
            Toast.makeText(this, "Overlay: ${e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun hide() {
        main.removeCallbacks(trailing)
        view?.let { runCatching { wm.removeView(it) } }
        view = null
    }

    /**
     * Pide una actualización de los marcos: una inmediata (como máximo cada 100 ms) y otra
     * "de cierre" 350 ms después del último evento, para que nunca queden marcos viejos.
     */
    private fun requestRefresh() {
        if (!busy && SystemClock.uptimeMillis() - lastRun >= 100) runRefresh()
        main.removeCallbacks(trailing)
        main.postDelayed(trailing, 350)
    }

    private fun runRefresh() {
        if (view == null) return
        if (busy) {                       // ya hay una consulta en curso: reintenta pronto
            main.removeCallbacks(trailing)
            main.postDelayed(trailing, 120)
            return
        }
        busy = true
        lastRun = SystemClock.uptimeMillis()
        val mode = currentMode()
        bg.post {
            val list = try { computeFrames(mode) } catch (e: Exception) { null }
            main.post {
                busy = false
                val v = view
                if (v != null) {
                    var follow = 0L
                    if (list != null && list != lastSent) {
                        lastSent = list
                        v.frames = list
                        follow = 250L            // hubo cambios: revisa otra vez hasta estabilizar
                    }
                    if (settling) follow = 150L  // esperando a que termine la animación de la multitarea
                    if (follow > 0L) {
                        main.removeCallbacks(trailing)
                        main.postDelayed(trailing, follow)
                    }
                }
            }
        }
    }

    private fun launcherIsActive(): Boolean = try {
        val pkg = rootInActiveWindow?.packageName?.toString()
        pkg != null && pkg in launcherPackages
    } catch (e: Exception) {
        false
    }

    /** Se ejecuta en el hilo de fondo. */
    private fun computeFrames(mode: Int): List<LightFrame> {
        val sw = screen.x
        val sh = screen.y
        val list = ArrayList<LightFrame>(4)

        // Marco grande alrededor de toda la pantalla (siempre)
        list.add(LightFrame(RectF(0f, 0f, sw.toFloat(), sh.toFloat()), isScreen = true, key = "screen"))
        if (mode != 1) {
            settling = false
            return list
        }

        // Recolecta ventanas flotantes y divididas (excluyendo apps a pantalla completa)
        val floatingFrames = ArrayList<LightFrame>()
        val r = Rect()
        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            w.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) continue
            val fullScreen = r.width() >= sw * 0.97f && r.height() >= sh * 0.90f
            if (fullScreen) continue
            floatingFrames.add(LightFrame(RectF(r), layer = w.layer, key = "window-${w.id}"))
        }

        val now = SystemClock.uptimeMillis()
        val recentsOpen = isRecentsVisible()
        if (recentsOpen) {
            inRecents = true
            launcherInactiveSince = 0L
        } else if (inRecents) {
            if (launcherInactiveSince == 0L) {
                launcherInactiveSince = now
            } else if (now - launcherInactiveSince >= 600L) {
                inRecents = false
                launcherInactiveSince = 0L
            }
        }
        settling = inRecents && launcherInactiveSince != 0L

        // En pantalla de inicio (launcher) con ventana flotante, se muestra el marco flotante;
        // solo se ocultan tarjetas cuando estamos en recientes o cerrándolo sin ventana flotante.
        if (!inRecents || (launcherIsActive() && floatingFrames.isNotEmpty())) {
            list.addAll(floatingFrames)
        }
        return list
    }
}

/* ------------------------------------------------------------------ */
/*  Iconos dibujados por código (sin imágenes)                         */
/* ------------------------------------------------------------------ */

/** Teléfono con foquitos en el borde; opcionalmente con una ventana flotante dentro. */
class ModeIconView(context: Context, private val withWindow: Boolean) : View(context) {

    private val d = resources.displayMetrics.density
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        color = Color.rgb(205, 210, 230)
    }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * d
        color = Color.rgb(170, 178, 210)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val box = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize((46 * d).toInt(), widthMeasureSpec),
            resolveSize((68 * d).toInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        // Teléfono
        box.set(2 * d, 2 * d, w - 2 * d, h - 2 * d)
        fill.color = Color.rgb(14, 18, 38)
        canvas.drawRoundRect(box, 9 * d, 9 * d, fill)
        canvas.drawRoundRect(box, 9 * d, 9 * d, outline)
        dots(canvas, box.left + 5 * d, box.top + 5 * d, box.right - 5 * d, box.bottom - 5 * d, 8 * d, 1.9f * d)

        // Ventana flotante
        if (withWindow) {
            box.set(w * 0.30f, h * 0.36f, w * 0.78f, h * 0.70f)
            fill.color = Color.rgb(44, 54, 100)
            canvas.drawRoundRect(box, 4 * d, 4 * d, fill)
            canvas.drawRoundRect(box, 4 * d, 4 * d, thin)
            dots(canvas, box.left + 2.5f * d, box.top + 2.5f * d, box.right - 2.5f * d, box.bottom - 2.5f * d, 6.5f * d, 1.4f * d)
        }
    }

    private fun dots(c: Canvas, l: Float, t: Float, r: Float, b: Float, step: Float, radius: Float) {
        var i = 0
        val nx = max(1, ((r - l) / step).roundToInt())
        val ny = max(1, ((b - t) / step).roundToInt())
        for (k in 0..nx) {
            val x = l + (r - l) * k / nx
            dot(c, x, t, i++, radius)
            dot(c, x, b, i++, radius)
        }
        for (k in 1 until ny) {
            val y = t + (b - t) * k / ny
            dot(c, l, y, i++, radius)
            dot(c, r, y, i++, radius)
        }
    }

    private fun dot(c: Canvas, x: Float, y: Float, i: Int, radius: Float) {
        fill.color = LIGHT_COLORS[i % LIGHT_COLORS.size]
        c.drawCircle(x, y, radius, fill)
    }
}

/** Círculo de selección: vacío = apagado, dorado con palomita = activo. */
class CheckDot(context: Context) : View(context) {

    private val d = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        color = Color.argb(120, 255, 255, 255)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(255, 204, 0)
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.rgb(16, 20, 40)
    }
    private val path = Path()

    var checked = false
        set(value) {
            if (field != value) { field = value; invalidate() }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = (26 * d).toInt()
        setMeasuredDimension(resolveSize(s, widthMeasureSpec), resolveSize(s, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = 11f * d
        if (checked) {
            canvas.drawCircle(cx, cy, radius, fill)
            path.reset()
            path.moveTo(cx - 5f * d, cy + 0.5f * d)
            path.lineTo(cx - 1.5f * d, cy + 4f * d)
            path.lineTo(cx + 5.5f * d, cy - 3.5f * d)
            canvas.drawPath(path, tick)
        } else {
            canvas.drawCircle(cx, cy, radius, ring)
        }
    }
}

/** Tarjeta rectangular y clickeable: icono + título + descripción + indicador de selección. */
class ModeCard(
    context: Context,
    withWindow: Boolean,
    title: String,
    subtitle: String
) : LinearLayout(context) {

    private val d = resources.displayMetrics.density
    private val check = CheckDot(context)
    private val titleView = TextView(context)
    private var lastState: Boolean? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding((16 * d).toInt(), (14 * d).toInt(), (16 * d).toInt(), (14 * d).toInt())
        isClickable = true
        isFocusable = true
        contentDescription = "$title. $subtitle"

        addView(
            ModeIconView(context, withWindow),
            LinearLayout.LayoutParams((46 * d).toInt(), (68 * d).toInt())
        )

        titleView.apply {
            text = title
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitleView = TextView(context).apply {
            text = subtitle
            textSize = 13f
            setTextColor(Color.rgb(160, 168, 196))
            setPadding(0, (3 * d).toInt(), 0, 0)
        }
        val texts = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(titleView)
            addView(subtitleView)
        }
        addView(
            texts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (14 * d).toInt()
                marginEnd = (10 * d).toInt()
            }
        )
        addView(check, LinearLayout.LayoutParams((26 * d).toInt(), (26 * d).toInt()))

        render(false)
    }

    /** Dibuja la tarjeta como seleccionada (borde dorado + palomita) o no. */
    fun render(selected: Boolean) {
        if (lastState == selected) return
        lastState = selected

        val radius = 14 * d
        val bg = GradientDrawable().apply {
            cornerRadius = radius
            setColor(if (selected) Color.rgb(34, 44, 86) else Color.rgb(22, 28, 54))
            setStroke(
                ((if (selected) 2.5f else 1f) * d).toInt().coerceAtLeast(1),
                if (selected) Color.rgb(255, 204, 0) else Color.argb(70, 255, 255, 255)
            )
        }
        val mask = GradientDrawable().apply {
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        background = RippleDrawable(ColorStateList.valueOf(Color.argb(50, 255, 255, 255)), bg, mask)
        check.checked = selected
        titleView.setTextColor(if (selected) Color.WHITE else Color.rgb(215, 220, 235))
        isSelected = selected
    }
}

/* ------------------------------------------------------------------ */
/*  Pantalla principal                                                 */
/* ------------------------------------------------------------------ */
class LauncherActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var cardFull: ModeCard
    private lateinit var cardWindows: ModeCard
    private lateinit var settingsBtn: TextView

    private val prefs by lazy {
        getSharedPreferences(LightsAccessibilityService.PREFS, Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()

        val title = TextView(this).apply {
            text = "🎄 Luces navideñas"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Elige un modo para encender las luces"
            textSize = 14f
            setTextColor(Color.rgb(160, 168, 196))
            gravity = Gravity.CENTER
            setPadding(0, (6 * d).toInt(), 0, (24 * d).toInt())
        }

        cardFull = ModeCard(
            this, false,
            "Pantalla completa",
            "Foquitos alrededor de toda la pantalla"
        ).apply { setOnClickListener { onModeTapped(0) } }

        cardWindows = ModeCard(
            this, true,
            "Pantalla completa + ventanas flotantes",
            "También enmarca cada ventana flotante o dividida"
        ).apply { setOnClickListener { onModeTapped(1) } }

        status = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(190, 196, 220))
            gravity = Gravity.CENTER
            setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt())
        }

        settingsBtn = TextView(this).apply {
            text = "Abrir ajustes de accesibilidad"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(pad, (14 * d).toInt(), pad, (14 * d).toInt())
            isClickable = true
            isFocusable = true
            val shape = GradientDrawable().apply {
                cornerRadius = 12 * d
                setColor(Color.rgb(44, 54, 100))
            }
            val mask = GradientDrawable().apply {
                cornerRadius = 12 * d
                setColor(Color.WHITE)
            }
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), shape, mask)
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        fun lp(bottomDp: Int) = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = (bottomDp * d).toInt() }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            addView(title, lp(0))
            addView(subtitle, lp(0))
            addView(cardFull, lp(12))
            addView(cardWindows, lp(12))
            addView(status, lp(4))
            addView(settingsBtn, lp(0))
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(16, 20, 40))
            addView(
                content,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            setOnApplyWindowInsetsListener { v, insets ->
                applyBarInsets(v, insets)
                insets
            }
        }
        setContentView(scroll)
    }

    @Suppress("DEPRECATION")
    private fun applyBarInsets(v: View, insets: WindowInsets) {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
        } else {
            v.setPadding(
                insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    /**
     * Tocar una tarjeta activa ese modo y desactiva el otro.
     * Tocar la tarjeta que ya está activa apaga las luces.
     */
    private fun onModeTapped(mode: Int) {
        val svc = LightsAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Primero activa el servicio “Luces navideñas”", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        val on = prefs.getBoolean(LightsAccessibilityService.KEY_ON, false)
        val current = prefs.getInt(LightsAccessibilityService.KEY_MODE, 0).coerceIn(0, 1)

        val editor = prefs.edit()
        if (on && current == mode) {
            editor.putBoolean(LightsAccessibilityService.KEY_ON, false)
        } else {
            editor.putInt(LightsAccessibilityService.KEY_MODE, mode)
            editor.putBoolean(LightsAccessibilityService.KEY_ON, true)
        }
        editor.apply()

        svc.apply()
        refresh()
    }

    private fun refresh() {
        val connected = LightsAccessibilityService.instance != null
        val on = prefs.getBoolean(LightsAccessibilityService.KEY_ON, false)
        val mode = prefs.getInt(LightsAccessibilityService.KEY_MODE, 0).coerceIn(0, 1)

        cardFull.render(connected && on && mode == 0)
        cardWindows.render(connected && on && mode == 1)

        status.text = when {
            !connected -> "El servicio de accesibilidad está apagado.\nActívalo en Ajustes → Accesibilidad → Luces navideñas."
            !on -> "Las luces están apagadas"
            mode == 0 -> "Luces encendidas · pantalla completa"
            else -> "Luces encendidas · pantalla completa + ventanas flotantes"
        }
        settingsBtn.visibility = if (connected) View.GONE else View.VISIBLE
    }
}
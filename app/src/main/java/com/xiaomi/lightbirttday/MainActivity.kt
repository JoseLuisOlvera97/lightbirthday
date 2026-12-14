package com.xiaomi.lightbirttday

import android.graphics.PathMeasure
import android.graphics.Path
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.PI
import kotlin.math.sin

/* Marco con metadatos para respetar el orden visual de las tarjetas. */
data class LightFrame(
    val rect: RectF,
    val drawingOrder: Int = 0,
    val depth: Int = 0,
    val sequence: Int = 0,
    val occludes: Boolean = true,
    val key: String = ""
)

/* ------------------------------------------------------------------ */
/*  Vista: dibuja foquitos alrededor de uno o varios rectángulos       */
/* ------------------------------------------------------------------ */
class LightsView(context: Context) : View(context) {

    /** Rectángulos (en coordenadas de pantalla) alrededor de los cuales se dibujan las luces. */
    private var cur: List<LightFrame> = emptyList()
    private var vel = FloatArray(0)
    private var stamp = 0L
    private var moving = false

    /**
     * Rectángulos alrededor de los cuales se dibujan las luces. Las posiciones llegan con retraso
     * (el sistema tarda en responder), así que se estima la velocidad de cada marco y se dibuja
     * un poco "adelantado" para compensar el retraso y que el movimiento se vea fluido.
     */
    var frames: List<LightFrame>
        get() = cur
        set(value) {
            val now = SystemClock.uptimeMillis()
            // Conserva la última geometría válida si HyperOS devuelve
            // temporalmente un rectángulo vacío durante la animación.
            val incoming = value.mapNotNull { frame ->
                val r = frame.rect
                val valid = r.left.isFinite() &&
                        r.top.isFinite() &&
                        r.right.isFinite() &&
                        r.bottom.isFinite() &&
                        r.width() > 1f &&
                        r.height() > 1f

                if (valid) {
                    frame.copy(rect = RectF(r))
                } else {
                    cur.firstOrNull { it.key == frame.key }?.let { previous ->
                        frame.copy(rect = RectF(previous.rect))
                    }
                }
            }
            val hasCards = incoming.any { it.occludes && it.key != "screen" }
            val dt = (now - stamp).coerceIn(16L, 200L).toFloat()
            val nv = FloatArray(value.size * 4)

            // En Recents NO extrapolamos posiciones: HyperOS entrega rectángulos con retraso
            // y puede cambiar el orden de las tarjetas durante el gesto. Dibujamos la última
            // geometría real recibida para evitar saltos y congelamientos por predicción errónea.
            val sameOrder = !hasCards && incoming.size == cur.size &&
                    incoming.indices.all { incoming[it].key == cur[it].key }
            if (sameOrder && stamp != 0L) {
                for (i in incoming.indices) {
                    val a = cur[i].rect
                    val b = value[i].rect
                    val dx = floatArrayOf(b.left-a.left, b.top-a.top, b.right-a.right, b.bottom-a.bottom)
                    for (j in 0..3) {
                        if (kotlin.math.abs(dx[j]) >= 0.5f) {
                            val old = vel.getOrElse(i * 4 + j) { 0f }
                            nv[i * 4 + j] = 0.25f * old + 0.75f * dx[j] / dt
                        }
                    }
                }
            }
            for (i in nv.indices) if (kotlin.math.abs(nv[i]) < 0.05f) nv[i] = 0f
            moving = !hasCards && nv.any { it != 0f }
            cur = incoming.map { it.copy(rect = RectF(it.rect)) }
            vel = nv
            stamp = now
            invalidate()
        }

    private val colors = intArrayOf(
        Color.rgb(255, 59, 48),
        Color.rgb(255, 204, 0),
        Color.rgb(52, 199, 89),
        Color.rgb(10, 132, 255),
        Color.rgb(255, 149, 0)
    )

    private val d = resources.displayMetrics.density
    private val bulbRadius = 4f * d
    private val spacing = 34f * d

    // --- Estilo del cable (ajusta estos 3 valores a tu gusto) ---
    private val inset = 2f * d          // separación con el borde (antes 6f * d): más chico = más pegado
    private val swagLength = 96f * d    // distancia entre "ganchos" donde el cable toca la orilla
    private val sag = 7f * d            // profundidad de la curva hacia adentro entre ganchos

    private val wirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 20, 20, 20)
        strokeWidth = 1.5f * d
        style = Paint.Style.STROKE
    }
    private val bulbPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Objetos reutilizables (antes se creaban en cada cuadro dentro de drawFrame)
    private val cable = Path()
    private val measure = PathMeasure()
    private val position = FloatArray(2)
    private val tangent = FloatArray(2)
    private val bulbShape = Path()
    private val socketRect = RectF()
    private val highlightRect = RectF()
    private val socketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(35, 35, 35)
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private var phase = 0f
    private var lastDraw = 0L
    private val p = FloatArray(2)

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            // ~30 fps es suficiente para el parpadeo y evita sobrecargar al sistema
            val now = SystemClock.uptimeMillis()
            // 60 fps mientras los marcos se mueven; 30 fps si están quietos
            if (cur.isNotEmpty() && now - lastDraw >= (if (moving) 16 else 33)) {
                phase = it.animatedValue as Float
                lastDraw = now
                invalidate()
            }
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); animator.start() }
    override fun onDetachedFromWindow() { animator.cancel(); super.onDetachedFromWindow() }

    private fun pointAt(dist: Float, w: Float, h: Float, out: FloatArray) {
        var s = dist
        when {
            s < w -> { out[0] = s; out[1] = 0f }
            s < w + h -> { s -= w; out[0] = w; out[1] = s }
            s < 2 * w + h -> { s -= w + h; out[0] = w - s; out[1] = h }
            else -> { s -= 2 * w + h; out[0] = 0f; out[1] = h - s }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val hasCards = cur.any { it.occludes && it.key != "screen" }
        // La predicción se conserva únicamente para el modo normal. En Recents usamos
        // las coordenadas recibidas, sin adelantar tarjetas con velocidades estimadas.
        val elapsed = if (hasCards) 0f else
            ((SystemClock.uptimeMillis() - stamp) + 20L).coerceAtMost(70L).toFloat()

        val current = cur.mapIndexed { i, frame ->
            val r = frame.rect
            val k = i * 4
            frame.copy(rect = RectF(
                r.left + vel.getOrElse(k) { 0f } * elapsed,
                r.top + vel.getOrElse(k + 1) { 0f } * elapsed,
                r.right + vel.getOrElse(k + 2) { 0f } * elapsed,
                r.bottom + vel.getOrElse(k + 3) { 0f } * elapsed
            ))
        }

        // Orden de atrás hacia delante. Para cada tarjeta, las tarjetas posteriores
        // recortan su área: así solo quedan visibles los segmentos realmente expuestos.
        val cards = current.filter { it.occludes && it.key != "screen" }.sortedWith(
            compareBy<LightFrame> { it.depth }
                .thenBy { it.drawingOrder }
                .thenBy { it.sequence }
        )

        // El marco de pantalla completa también debe quedar oculto detrás de TODAS
        // las tarjetas; antes se dibujaba sin recorte y sus foquitos atravesaban las apps.
        for (frame in current.filter { !it.occludes || it.key == "screen" }) {
            val save = canvas.save()
            cards.forEach { card -> canvas.clipOutRect(card.rect) }
            drawFrame(canvas, frame.rect)
            canvas.restoreToCount(save)
        }

        for (i in cards.indices) {
            val save = canvas.save()
            for (frontIndex in i + 1 until cards.size) {
                canvas.clipOutRect(cards[frontIndex].rect)
            }
            drawFrame(canvas, cards[i].rect)
            canvas.restoreToCount(save)
        }
    }

    /**
     * Cable en forma de guirnalda: sigue el borde del rectángulo y entre "ganchos" se curva
     * un poco hacia adentro. Se recorre en sentido horario: arriba → derecha → abajo → izquierda.
     */
    private fun buildCable(w: Float, h: Float) {
        cable.reset()
        cable.moveTo(0f, 0f)

        fun addSide(x0: Float, y0: Float, x1: Float, y1: Float) {
            val dx = x1 - x0
            val dy = y1 - y0
            val len = kotlin.math.hypot(dx, dy)
            val n = kotlin.math.max(1, kotlin.math.round(len / swagLength).toInt())
            // Normal hacia el interior (recorrido horario)
            val nx = -dy / len
            val ny = dx / len
            for (i in 0 until n) {
                val ax = x0 + dx * i / n
                val ay = y0 + dy * i / n
                val bx = x0 + dx * (i + 1) / n
                val by = y0 + dy * (i + 1) / n
                // En una curva cuadrática la flecha en el centro es la mitad del desplazamiento
                // del punto de control, por eso se multiplica por 2.
                cable.quadTo(
                    (ax + bx) / 2f + nx * sag * 2f,
                    (ay + by) / 2f + ny * sag * 2f,
                    bx, by
                )
            }
        }

        addSide(0f, 0f, w, 0f)   // arriba
        addSide(w, 0f, w, h)     // derecha
        addSide(w, h, 0f, h)     // abajo
        addSide(0f, h, 0f, 0f)   // izquierda
    }

    private fun drawFrame(canvas: Canvas, r: RectF) {
        val w = r.width() - 2 * inset
        val h = r.height() - 2 * inset
        if (w <= spacing || h <= spacing) return

        canvas.save()
        canvas.translate(r.left + inset, r.top + inset)

        buildCable(w, h)
        canvas.drawPath(cable, wirePaint)

        // Medir la misma trayectoria del cable.
        measure.setPath(cable, false)
        val length = measure.length
        val count = (length / spacing).toInt().coerceAtLeast(4)
        val step = length / count

        for (i in 0 until count) {
            measure.getPosTan(i * step, position, tangent)

            // Los foquitos cuelgan hacia adentro, perpendiculares al borde (0/90/180/270°),
            // con una pequeña inclinación que sigue la curva del cable para verse naturales.
            val raw = Math.toDegrees(
                kotlin.math.atan2(tangent[1].toDouble(), tangent[0].toDouble())
            ).toFloat()
            val snapped = Math.round(raw / 90f) * 90f
            val angle = snapped + 0.4f * (raw - snapped)

            val wave = 0.5f + 0.5f *
                    kotlin.math.sin(2.0 * PI * (phase + i * 0.17)).toFloat()
            val alpha = 0.30f + 0.70f * wave
            val color = colors[i % colors.size]

            canvas.save()
            canvas.translate(position[0], position[1])
            canvas.rotate(angle)

            // Halo de iluminación.
            glowPaint.color = color
            glowPaint.alpha = (alpha * 75).toInt()
            canvas.drawCircle(0f, bulbRadius * 1.2f, bulbRadius * 3.2f, glowPaint)

            // Halo interior.
            glowPaint.alpha = (alpha * 110).toInt()
            canvas.drawCircle(0f, bulbRadius * 1.2f, bulbRadius * 1.8f, glowPaint)

            // Casquillo oscuro.
            socketRect.set(
                -bulbRadius * 0.55f, -bulbRadius * 0.35f,
                bulbRadius * 0.55f, bulbRadius * 0.45f
            )
            canvas.drawRoundRect(socketRect, bulbRadius * 0.2f, bulbRadius * 0.2f, socketPaint)

            // Silueta de bombilla tipo lágrima.
            bulbShape.reset()
            bulbShape.moveTo(-bulbRadius * 0.48f, 0f)
            bulbShape.quadTo(-bulbRadius * 0.95f, bulbRadius * 1.05f, 0f, bulbRadius * 2.25f)
            bulbShape.quadTo(bulbRadius * 0.95f, bulbRadius * 1.05f, bulbRadius * 0.48f, 0f)
            bulbShape.close()

            bulbPaint.color = color
            bulbPaint.alpha = (alpha * 255).toInt()
            canvas.drawPath(bulbShape, bulbPaint)

            // Reflejo blanco.
            highlightPaint.alpha = (alpha * 190).toInt()
            highlightRect.set(
                -bulbRadius * 0.30f, bulbRadius * 0.45f,
                -bulbRadius * 0.02f, bulbRadius * 1.05f
            )
            canvas.drawOval(highlightRect, highlightPaint)

            canvas.restore()
        }

        canvas.restore()
    }

}

/* ------------------------------------------------------------------ */
/*  Servicio de accesibilidad: overlay por ENCIMA de las barras        */
/* ------------------------------------------------------------------ */
class LightsAccessibilityService : AccessibilityService() {

    companion object {
        const val PREFS = "xmas_lights"
        const val KEY_ON = "on"
        const val KEY_MODE = "mode"   // 0 = pantalla, 1 = pantalla + ventanas flotantes, 2 = solo ventanas
        @Volatile var instance: LightsAccessibilityService? = null
    }

    private lateinit var wm: WindowManager
    private var view: LightsView? = null
    @Volatile private var screen = Point(0, 0)

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    // La consulta de ventanas se hace en un hilo aparte para que el hilo principal
    // (que dibuja y anima las luces) nunca se bloquee.
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("xmas-worker").apply { start() }
    private val bg = Handler(worker.looper)
    private var busy = false
    private var lastRun = 0L
    private var lastSent: List<LightFrame> = emptyList()
    private val trailing = Runnable { runRefresh() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // En modo "solo pantalla completa" no hay nada que seguir
        if (view == null || prefs.getInt(KEY_MODE, 0) == 0) return
        requestRefresh()
    }

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (view != null) apply()   // rotación: recrear con el nuevo tamaño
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

    /** Aplica el estado guardado (encendido/apagado y modo). */
    fun apply() {
        if (prefs.getBoolean(KEY_ON, false)) show() else hide()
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
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,   // sin esto se dibuja por CPU y se traba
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
        val mode = prefs.getInt(KEY_MODE, 0)
        bg.post {
            val list = try { computeFrames(mode) } catch (e: Exception) { null }
            main.post {
                busy = false
                val v = view
                if (v != null && list != null && list != lastSent) {
                    lastSent = list
                    v.frames = list
                    // Hubo cambios: revisa otra vez en 250 ms hasta que se estabilice
                    main.removeCallbacks(trailing)
                    main.postDelayed(trailing, 250)
                }
            }
        }
    }

    /** Se ejecuta en el hilo de fondo. */
    private fun computeFrames(mode: Int): List<LightFrame> {
        val list = ArrayList<LightFrame>()
        val sw = screen.x
        val sh = screen.y

        // Marco grande alrededor de toda la pantalla
        if (mode == 0 || mode == 1) {
            list.add(LightFrame(RectF(0f, 0f, sw.toFloat(), sh.toFloat()), occludes = false, key = "screen"))
        }

        // Ventanas flotantes / divididas (la multitarea no se enmarca: su ventana ocupa toda la pantalla)
        if (mode == 1 || mode == 2) {
            val r = Rect()
            for (w in windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                w.getBoundsInScreen(r)
                if (r.width() <= 0 || r.height() <= 0) continue
                val fullScreen = r.width() >= sw * 0.97f && r.height() >= sh * 0.90f
                if (mode == 1 && fullScreen) continue     // ya tiene el marco grande
                list.add(LightFrame(RectF(r), drawingOrder = w.layer, key = "window-${w.id}"))
            }
        }
        return list
    }
}

/* ------------------------------------------------------------------ */
/*  Pantalla principal                                                 */
/* ------------------------------------------------------------------ */
class LauncherActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var toggleBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var settingsBtn: Button

    private val prefs by lazy {
        getSharedPreferences(LightsAccessibilityService.PREFS, Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (24 * d).toInt()

        val title = TextView(this).apply {
            text = "🎄 Luces navideñas"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, pad / 2, 0, pad)
        }
        toggleBtn = Button(this).apply { textSize = 18f; setOnClickListener { toggle() } }
        modeBtn = Button(this).apply { setOnClickListener { changeMode() } }
        settingsBtn = Button(this).apply {
            text = "Abrir ajustes de accesibilidad"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(16, 20, 40))
            setPadding(pad, pad, pad, pad)
            addView(title)
            addView(status)
            addView(toggleBtn)
            addView(modeBtn)
            addView(settingsBtn)
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun toggle() {
        val svc = LightsAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Primero activa el servicio “Luces navideñas”", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        val on = !prefs.getBoolean(LightsAccessibilityService.KEY_ON, false)
        prefs.edit().putBoolean(LightsAccessibilityService.KEY_ON, on).apply()
        svc.apply()
        refresh()
    }

    private fun changeMode() {
        val mode = (prefs.getInt(LightsAccessibilityService.KEY_MODE, 0) + 1) % 3
        prefs.edit().putInt(LightsAccessibilityService.KEY_MODE, mode).apply()
        LightsAccessibilityService.instance?.apply()
        refresh()
    }

    private fun refresh() {
        val connected = LightsAccessibilityService.instance != null
        val on = prefs.getBoolean(LightsAccessibilityService.KEY_ON, false)
        val mode = prefs.getInt(LightsAccessibilityService.KEY_MODE, 0)

        status.text = when {
            !connected -> "El servicio de accesibilidad está apagado.\nActívalo en Ajustes → Accesibilidad → Luces navideñas."
            on -> "Las luces están encendidas"
            else -> "Las luces están apagadas"
        }
        toggleBtn.text = if (connected && on) "Desactivar luces" else "Activar luces"
        modeBtn.text = when (mode) {
            0 -> "Modo: solo pantalla completa"
            1 -> "Modo: pantalla completa + ventanas flotantes"
            else -> "Modo: solo ventanas flotantes"
        }
        settingsBtn.visibility = if (connected) View.GONE else View.VISIBLE
    }
}
package io.github.deaanchora.qqfarm

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.roundToInt

/** Shared by the settings app and QQ. All drawing uses literal colours and runtime density. */
internal class PorcelainPalette(val dark: Boolean, val density: Float) {
    fun tone(light: Long, night: Long) = (if (dark) night else light).toInt()
    fun px(dp: Float) = dp * density
    fun dp(dp: Int) = px(dp.toFloat()).roundToInt()

    val canvasBase = tone(0xFFFBF5F4, 0xFF1A1319)
    val sakuraGlow = tone(0xD7EC9EC0, 0xD286426B)
    val champagneGlow = tone(0xCDF5C97F, 0xC37C502E)
    val roseGlow = tone(0xA5F0ADC5, 0xA06C3458)
    val peachGlow = tone(0x9BF3CE9B, 0x966B472B)
    val lilacGlow = tone(0xC8CAB2EC, 0xC85F3B78)
    val cardFill = intArrayOf(tone(0x74FFFFFF, 0x76473644), tone(0x3EFFFDFC, 0x462F232D), tone(0x58FFF4F8, 0x64432F3D))
    val overlayFill = intArrayOf(tone(0xC6FFFFFF, 0xD03B2C37), tone(0xA8FFF9FB, 0xBC271D25))
    val glassShadow = tone(0x4475425C, 0x88140B13)
    val caustic = tone(0x38FFE9C4, 0x1CFFE5BA)
    val divider = tone(0x99E6D6DD, 0x80574550)
    val textPrimary = tone(0xFF3B3036, 0xFFF8EDF4)
    val textSecondary = tone(0xFF57454F, 0xFFE0CBD7)
    val textTertiary = tone(0xFF65535E, 0xFFCBB2C1)
    val accent = tone(0xFFB34C74, 0xFFEFAAC6)
    val accentInk = tone(0xFF963758, 0xFFF3B6CE)
    val accentSoft = tone(0xEBF7EAF0, 0xCC422B3A)
    val roseBorder = tone(0x99BA869E, 0x8CF1B8D4)
    val primaryStart = tone(0xFFB34C74, 0xFFA6466D)
    val primaryEnd = tone(0xFF8C3657, 0xFF7E3253)
    val onPrimary = 0xFFFFFDFB.toInt()
    val mint = tone(0xFF489985, 0xFF75BEA9)
    val mintInk = tone(0xFF216B59, 0xFF9AD5C3)
    val mintSoft = tone(0xE0E5F2EE, 0xCF254139)
    val unread = tone(0xFF618DBD, 0xFF87ADD7)
    val unreadInk = tone(0xFF365E89, 0xFFB4D0EE)
    val unreadSoft = tone(0xD9E8F0FA, 0xCF2C3E54)
    val warn = tone(0xFF96642D, 0xFFF0BD75)
    val warnSoft = tone(0xE8F8EFDF, 0xD846351F)
    val danger = tone(0xFFA53652, 0xFFF296A9)
    val dangerSoft = tone(0xEBFBEAEE, 0xD847262F)

    val trackOffTop = tone(0xB8F4EDF4, 0xC45D4A59)
    val trackOffBot = tone(0xCECEBCCE, 0xD8402C3A)
    val pearl = tone(0xFFF7E6EE, 0xFFE8CBDC)
    val ballTop = tone(0xB8FFFCF8, 0xBB67465B)
    val ballBot = tone(0xA6F9CFDF, 0xB5382731)
    val ballRing = tone(0xF2FFF2D6, 0xD2FFDFBA)
    val ballShadow = tone(0x66A94D76, 0xAD160D15)
}

internal fun porcelainPalette(context: Context): PorcelainPalette {
    val resources = context.resources
    return PorcelainPalette(
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES,
        resources.displayMetrics.density
    )
}

internal fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha shl 24)

internal abstract class PaintedDrawable : Drawable() {
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var opacity = 255

    protected fun fill(color: Int) {
        paint.shader = null
        paint.color = color
        paint.alpha = Color.alpha(color) * opacity / 255
    }

    protected fun shader(shader: Shader) {
        fill(Color.WHITE)
        paint.shader = shader
    }

    override fun getAlpha() = opacity
    override fun setAlpha(alpha: Int) {
        opacity = alpha
        invalidateSelf()
    }
    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }
    @Deprecated("Legacy Drawable opacity hint")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

internal class AmbientBackdropDrawable(private val palette: PorcelainPalette) : PaintedDrawable() {
    private var lights = emptyList<Shader>()

    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val spread = maxOf(w, h * 0.68f)
        fun ellipse(x: Float, y: Float, rx: Float, ry: Float, angle: Float, colors: IntArray, stops: FloatArray) =
            RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply {
                    setScale(rx, ry)
                    postRotate(angle)
                    postTranslate(bounds.left + w * x, bounds.top + h * y)
                })
            }
        fun bloom(x: Float, y: Float, scale: Float, color: Int) = ellipse(
            x, y, spread * scale, spread * scale, 0f,
            intArrayOf(color, withAlpha(color, Color.alpha(color) * 5 / 9), withAlpha(color, 0)),
            floatArrayOf(0f, 0.43f, 1f)
        )
        fun ribbon(x: Float, y: Float, angle: Float) = ellipse(
            x, y, w * 0.70f, minOf(w, h) * 0.14f, angle,
            intArrayOf(0x00FFF8EF, palette.tone(0x02FFF8EF, 0x01FFF8EF),
                palette.tone(0x32FFF8EF, 0x18FFF0DA), 0x00FFF8EF),
            floatArrayOf(0f, 0.70f, 0.86f, 1f)
        )
        lights = listOf(
            bloom(0.14f, 0.14f, 0.78f, palette.sakuraGlow),
            bloom(0.88f, 0.17f, 0.66f, palette.champagneGlow),
            bloom(0.12f, 0.54f, 0.63f, palette.roseGlow),
            bloom(0.88f, 0.60f, 0.65f, palette.peachGlow),
            bloom(0.52f, 0.90f, 0.73f, palette.lilacGlow),
            ribbon(0.63f, 0.29f, -21f),
            ribbon(0.42f, 0.75f, -17f)
        )
    }

    override fun draw(canvas: Canvas) {
        fill(palette.canvasBase)
        canvas.drawRect(bounds, paint)
        for (light in lights) {
            shader(light)
            canvas.drawRect(bounds, paint)
        }
    }
}

/** Cached optical geometry; only paths and gradients (no blur or software rendering). */
private open class LiquidGlassDrawable(
    private val palette: PorcelainPalette,
    private val colors: IntArray,
    private val radiusDp: Float,
    private val rimTint: Int? = null,
    private val mutedSheen: Boolean = false
) : PaintedDrawable() {
    private val shape = RectF()
    private val outer = RectF()
    private val inner = RectF()
    private val glassPath = Path()
    private val dome = Path()
    private var radius = 0f
    private var body: Shader? = null
    private var sheen: Shader? = null
    private var bounce: Shader? = null
    private var rim: Shader? = null
    private var innerLight: Shader? = null

    override fun onBoundsChange(bounds: Rect) = with(palette) {
        shape.set(bounds)
        body = null
        if (shape.isEmpty) return@with
        val w = shape.width()
        val h = shape.height()
        val x = shape.left
        val y = shape.top
        radius = minOf(px(radiusDp), w / 2f, h / 2f)
        outer.set(shape)
        outer.inset(px(0.625f), px(0.625f))
        inner.set(shape)
        inner.inset(px(1.1f), px(1.1f))
        glassPath.rewind()
        glassPath.addRoundRect(shape, radius, radius, Path.Direction.CW)
        fun diagonal(colors: IntArray, stops: FloatArray? = null) = LinearGradient(
            x, y, shape.right, y + maxOf(h, w * 0.48f), colors, stops, Shader.TileMode.CLAMP
        )
        fun vertical(height: Float, colors: IntArray, stops: FloatArray? = null) = LinearGradient(
            x, y, x, y + height, colors, stops, Shader.TileMode.CLAMP
        )
        body = diagonal(colors, if (colors.size == 3) floatArrayOf(0f, 0.52f, 1f) else null)
        rim = diagonal(intArrayOf(tone(0xFAFFFFFF, 0x9EFFF6FC),
            tone(0x88FFE6C0, 0x7EFFDBB1), rimTint ?: tone(0x66C99AB0, 0x66C99AB0),
            tone(0xEBFFF8F0, 0x78FFEED8)), floatArrayOf(0f, 0.29f, 0.58f, 1f))
        dome.rewind()
        dome.moveTo(x, y)
        dome.lineTo(shape.right, y)
        dome.lineTo(shape.right, y + h * 0.14f)
        dome.cubicTo(x + w * 0.72f, y + h * 0.37f, x + w * 0.28f, y + h * 0.42f, x, y + h * 0.28f)
        dome.close()
        val sheenTop = if (mutedSheen) 0x26FFFFFF else tone(0x6CFFFFFF, 0x2CFFF4FB)
        sheen = vertical(h * 0.36f, intArrayOf(sheenTop,
            if (mutedSheen) 0x08FFFFFF else tone(0x1EFFFFFF, 0x08FFF4FB), withAlpha(sheenTop, 0)),
            floatArrayOf(0f, 0.50f, 1f))
        bounce = RadialGradient(shape.right - w * 0.12f, shape.bottom - h * 0.07f,
            maxOf(w * 0.44f, h * 0.32f), caustic, withAlpha(caustic, 0), Shader.TileMode.CLAMP)
        val innerTop = tone(if (mutedSheen) 0x68FFFFFF else 0xF8FFFFFF, 0x54FFF5FC)
        innerLight = vertical(h, intArrayOf(innerTop, withAlpha(innerTop, 0), withAlpha(innerTop, 0),
            tone(if (mutedSheen) 0x40FFFFFF else 0x8CFFFFFF, 0x28FFF5FC)), floatArrayOf(0f, 0.36f, 0.80f, 1f))
    }

    override fun draw(canvas: Canvas) {
        val fill = body ?: return
        shader(fill)
        canvas.drawRoundRect(shape, radius, radius, paint)
        val saved = canvas.save()
        canvas.clipPath(glassPath)
        sheen?.let { shader(it); canvas.drawPath(dome, paint) }
        bounce?.let { shader(it); canvas.drawRect(shape, paint) }
        canvas.restoreToCount(saved)
        paint.style = Paint.Style.STROKE
        rim?.let {
            val r = (radius - palette.px(0.625f)).coerceAtLeast(0f)
            paint.strokeWidth = palette.px(1.25f)
            shader(it)
            canvas.drawRoundRect(outer, r, r, paint)
        }
        innerLight?.let {
            val r = (radius - palette.px(1.1f)).coerceAtLeast(0f)
            paint.strokeWidth = palette.px(1f)
            shader(it)
            canvas.drawRoundRect(inner, r, r, paint)
        }
        paint.style = Paint.Style.FILL
    }

    override fun getOutline(outline: Outline) = outline.setRoundRect(bounds, radius)
}

internal fun GlassCardDrawable(palette: PorcelainPalette, radiusDp: Int, isOverlay: Boolean = false): Drawable =
    LiquidGlassDrawable(palette, if (isOverlay) palette.overlayFill else palette.cardFill, radiusDp.toFloat())

internal fun View.clipGlassViewport(palette: PorcelainPalette, radiusDp: Int) {
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, palette.px(radiusDp.toFloat()))
        }
    }
    clipToOutline = true
}

internal fun View.liftGlass(palette: PorcelainPalette, elevationDp: Int) {
    elevation = palette.px(elevationDp.toFloat())
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        outlineAmbientShadowColor = palette.glassShadow
        outlineSpotShadowColor = palette.glassShadow
    }
}

private const val PRESSED = 16842919 // framework state_pressed
private const val FOCUSED = 16842908 // framework state_focused
private const val CHECKED = 16842912 // framework state_checked

internal fun PrimaryButtonDrawable(palette: PorcelainPalette, radiusDp: Int): StateListDrawable = with(palette) {
    fun face(start: Int, end: Int, edge: Int = roseBorder) =
        LiquidGlassDrawable(this, intArrayOf(start, end), radiusDp.toFloat(), edge, mutedSheen = true)
    StateListDrawable().apply {
        addState(intArrayOf(PRESSED), face(primaryEnd, tone(0xFF75304A, 0xFF662640)))
        addState(intArrayOf(FOCUSED), face(primaryStart, primaryEnd, accent))
        addState(intArrayOf(), face(primaryStart, primaryEnd))
    }
}

internal fun GlassButtonDrawable(
    palette: PorcelainPalette, radiusDp: Int, tintSoft: Boolean = false, tint: Int = palette.accentSoft
): StateListDrawable = with(palette) {
    fun face(colors: IntArray, edge: Int = roseBorder) = LiquidGlassDrawable(this, colors, radiusDp.toFloat(), edge)
    StateListDrawable().apply {
        addState(intArrayOf(PRESSED), face(intArrayOf(tint, tint), accent))
        addState(intArrayOf(FOCUSED), face(intArrayOf(overlayFill.first(), tint), accent))
        addState(intArrayOf(), face(if (tintSoft) intArrayOf(tint, tint) else cardFill))
    }
}

internal fun PillDrawable(palette: PorcelainPalette, bgColor: Int, strokeColor: Int): Drawable =
    LiquidGlassDrawable(palette, intArrayOf(bgColor, withAlpha(bgColor, Color.alpha(bgColor) * 4 / 5)),
        999f, strokeColor, mutedSheen = true)

internal fun InputBoxDrawable(palette: PorcelainPalette, radiusDp: Int): StateListDrawable = with(palette) {
    fun face(edge: Int? = null) = LiquidGlassDrawable(this,
        intArrayOf(tone(0x90FFFFFF, 0xA641303C), tone(0x68FFF9F6, 0x88291D26)), radiusDp.toFloat(), edge)
    StateListDrawable().apply {
        addState(intArrayOf(FOCUSED), face(accent))
        addState(intArrayOf(PRESSED), face(accent))
        addState(intArrayOf(), face())
    }
}

internal fun InputPopupDrawable(palette: PorcelainPalette, radiusDp: Int): Drawable = with(palette) {
    LiquidGlassDrawable(this, intArrayOf(tone(0xFFFFFCFA, 0xFF41313C), tone(0xFFF5E7EE, 0xFF2D212A)), radiusDp.toFloat())
}

private class ControlFace(
    palette: PorcelainPalette, w: Int, h: Int, top: Int, bottom: Int, edge: Int, colored: Boolean = false
) : LiquidGlassDrawable(palette, intArrayOf(top, bottom), h / 2f, edge, mutedSheen = colored) {
    private val width = palette.dp(w)
    private val height = palette.dp(h)
    override fun getIntrinsicWidth() = width
    override fun getIntrinsicHeight() = height
}

internal fun RoseSwitchThumbDrawable(palette: PorcelainPalette): Drawable = with(palette) {
    ControlFace(this, 20, 20, onPrimary, pearl, roseBorder)
}

internal fun RoseSwitchTrackDrawable(palette: PorcelainPalette): StateListDrawable = with(palette) {
    fun face(on: Boolean) = ControlFace(
        this, 44, 24, if (on) primaryStart else trackOffTop, if (on) primaryEnd else trackOffBot,
        roseBorder, colored = on
    )
    object : StateListDrawable() {
        override fun getPadding(padding: Rect): Boolean {
            val inset = dp(2)
            padding.set(inset, 0, inset, 0)
            return true
        }
    }.apply {
        addState(intArrayOf(CHECKED), face(true))
        addState(intArrayOf(), face(false))
    }
}

/** Same drawable pair as the native Switch; clicks and accessibility live on the row. */
internal class PorcelainToggleView(context: Context, private val palette: PorcelainPalette) : View(context) {
    private val track = RoseSwitchTrackDrawable(palette)
    private val thumb = RoseSwitchThumbDrawable(palette)
    var checked = false
        set(value) {
            if (field == value) return
            field = value
            track.state = if (value) intArrayOf(CHECKED) else intArrayOf()
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        track.setBounds(0, 0, width, height)
        track.draw(canvas)
        val size = thumb.intrinsicHeight
        val inset = palette.dp(2)
        val left = if (checked != (layoutDirection == LAYOUT_DIRECTION_RTL)) width - inset - size else inset
        val top = (height - size) / 2
        thumb.setBounds(left, top, left + size, top + size)
        thumb.draw(canvas)
    }
}

internal class RoseSeekBarDrawable(private val palette: PorcelainPalette) : PaintedDrawable() {
    private val track = RectF()
    private var progress: Shader? = null
    override fun getIntrinsicHeight() = palette.dp(6)
    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        val r = palette.px(3f)
        track.set(bounds.left.toFloat(), bounds.exactCenterY() - r, bounds.right.toFloat(), bounds.exactCenterY() + r)
        progress = LinearGradient(track.left, 0f, track.right, 0f, palette.primaryStart, palette.primaryEnd, Shader.TileMode.CLAMP)
    }

    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        val r = track.height() / 2f
        fill(palette.trackOffBot)
        canvas.drawRoundRect(track, r, r, paint)
        if (level > 0) progress?.let {
            shader(it)
            canvas.drawRoundRect(track.left, track.top, track.left + track.width() * level / 10000f, track.bottom, r, r, paint)
        }
    }
}

internal class RoseSeekBarThumbDrawable(private val palette: PorcelainPalette) : PaintedDrawable() {
    private var core: Shader? = null
    override fun getIntrinsicWidth() = palette.dp(20)
    override fun getIntrinsicHeight() = palette.dp(20)
    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        core = LinearGradient(0f, bounds.top.toFloat(), 0f, bounds.bottom.toFloat(),
            palette.primaryStart, palette.primaryEnd, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        val r = minOf(bounds.width(), bounds.height()) / 2f
        fill(palette.roseBorder)
        canvas.drawCircle(x, y, r, paint)
        fill(palette.onPrimary)
        canvas.drawCircle(x, y, (r - 1f).coerceAtLeast(0f), paint)
        shader(core ?: return)
        canvas.drawCircle(x, y, r * 0.68f, paint)
    }
}

/** A right-edge scroll rail, inset from system bars when used in the full-bleed settings viewport. */
internal class ChampagneGlowScrollbarView(
    context: Context, private val palette: PorcelainPalette, private val fullBleed: Boolean = false
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val maskMode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    private val stripWidth = palette.dp(24)
    private val railHalfWidth = palette.px(if (fullBleed) 11f else 7f)
    // Flush against the right screen bezel in fullBleed mode, or the glass panel border in overlay mode.
    private val edgeX = stripWidth - if (fullBleed) palette.px(1.5f) else 0f
    private val thumbX = edgeX
    private val railLeft = edgeX - railHalfWidth
    private val railRight = if (fullBleed) stripWidth.toFloat() else edgeX + railHalfWidth
    private val aura = if (fullBleed) {
        LinearGradient(railLeft, 0f, railRight, 0f,
            if (palette.dark) intArrayOf(0x00DA9E9B, 0x3CDA9E9B, 0x7AECC8A1, 0xC4FFF4E7.toInt(), 0x99E6A7C5.toInt())
            else intArrayOf(0x00F0C4B9, 0x4AF0C4B9, 0xA8FFE8C6.toInt(), 0xDCFFF9E9.toInt(), 0xB8FFEED6.toInt()),
            floatArrayOf(0f, 0.34f, 0.68f, 0.88f, 1f), Shader.TileMode.CLAMP)
    } else {
        LinearGradient(railLeft, 0f, railRight, 0f,
            if (palette.dark) intArrayOf(0x00DA9E9B, 0x40DA9E9B, 0x76ECC8A1, 0xB2FFF4E7.toInt(), 0x6BE6A7C5, 0x00E6A7C5)
            else intArrayOf(0x00F0C4B9, 0x4DF0C4B9, 0xA6FFE8C6.toInt(), 0xCCFFF9E9.toInt(), 0x8CEFC4D2.toInt(), 0x00EFC4D2),
            floatArrayOf(0f, 0.20f, 0.42f, 0.50f, 0.63f, 1f), Shader.TileMode.CLAMP)
    }
    private val cutHalo = if (fullBleed) {
        LinearGradient(edgeX - palette.px(4.5f), 0f, railRight, 0f,
            intArrayOf(0x00EDC3CE, 0x70EDC3CE, 0xC8FFF4D9.toInt(), 0x99FFF0D4.toInt()),
            floatArrayOf(0f, 0.42f, 0.80f, 1f), Shader.TileMode.CLAMP)
    } else {
        LinearGradient(edgeX - palette.px(4f), 0f, edgeX + palette.px(4f), 0f,
            intArrayOf(0x00EDC3CE, 0x70EDC3CE, 0xB8FFF4D9.toInt(), 0x70EDC3CE, 0x00EDC3CE),
            floatArrayOf(0f, 0.27f, 0.50f, 0.73f, 1f), Shader.TileMode.CLAMP)
    }
    private val cutColor = palette.tone(0xEBFFFDF2, 0xB3FFF5E8)
    private val halo = RadialGradient(0f, 0f, 1f,
        intArrayOf(0xCCFFFAF0.toInt(), 0x9AF9ECD5.toInt(), 0x52EAD0D6, 0x24E3D6DD, 0x00E3D6DD),
        floatArrayOf(0f, 0.22f, 0.46f, 0.64f, 1f), Shader.TileMode.CLAMP)
    private val edgeWhisper = RadialGradient(0f, 0f, 1f,
        intArrayOf(0x00D9A2B8, 0x38D9A2B8, 0x00D9A2B8), floatArrayOf(0f, 0.56f, 1f), Shader.TileMode.CLAMP)
    private val beam = LinearGradient(0f, 0f, 0f, 100f,
        intArrayOf(0x00FFFAF0, 0xB8FFF9E9.toInt(), 0xFFFFFEF5.toInt(), 0xFFFFFEF5.toInt(), 0xB8FFF9E9.toInt(), 0x00FFFAF0),
        floatArrayOf(0f, 0.20f, 0.45f, 0.55f, 0.80f, 1f), Shader.TileMode.CLAMP)
    private val spindle = Path().apply {
        moveTo(50f, 0f)
        cubicTo(50f, 20f, 0f, 28f, 0f, 50f)
        cubicTo(0f, 72f, 50f, 80f, 50f, 100f)
        cubicTo(50f, 80f, 100f, 72f, 100f, 50f)
        cubicTo(100f, 28f, 50f, 20f, 50f, 0f)
        close()
    }
    private var cornerFade: Shader? = null
    private var topInset = 0
    private var bottomInset = 0
    private var railStart = 0f
    private var railEnd = 0f
    private var scroller: ScrollView? = null
    private var child: View? = null
    private var listening = false
    private var range = 0
    private var railTop = 0f
    private var travel = 0f
    private var thumbTop = 0f
    private var thumbHeight = 0f
    private var activePointer = -1
    private var grabOffset = 0f
    private var glow = REST_GLOW
    private var glowTarget = REST_GLOW
    private val animator = ValueAnimator().apply {
        interpolator = DecelerateInterpolator()
        addUpdateListener { glow = it.animatedValue as Float; invalidate() }
    }
    private val settle = Runnable { if (activePointer == -1) animateGlow(REST_GLOW, 260L) }
    private val onChildLayout = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateThumb() }
    private val onViewportLayout = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        bindChild()
        updateThumb()
    }
    private val onScroll = OnScrollChangeListener { _, _, y, _, oldY ->
        updateThumb()
        if (y != oldY && range > 0) boost()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO // Native ScrollView remains accessible.
    }

    fun attachTo(scrollView: ScrollView) {
        if (scroller !== scrollView) {
            stopListening()
            scroller = scrollView
        }
        scrollView.isVerticalScrollBarEnabled = false
        if (isAttachedToWindow) startListening()
    }

    fun overlayLayoutParams() = FrameLayout.LayoutParams(stripWidth,
        FrameLayout.LayoutParams.MATCH_PARENT, Gravity.TOP or Gravity.RIGHT)

    fun setRailInsets(top: Int, bottom: Int, right: Int) {
        val params = layoutParams as FrameLayout.LayoutParams
        if (params.rightMargin != right) {
            params.rightMargin = right
            layoutParams = params
        }
        if (topInset == top && bottomInset == bottom) return
        topInset = top
        bottomInset = bottom
        updateRailBounds()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startListening()
    }

    override fun onDetachedFromWindow() {
        stopListening()
        super.onDetachedFromWindow()
    }

    private fun startListening() {
        val scroll = scroller ?: return
        if (listening) return
        listening = true
        scroll.setOnScrollChangeListener(onScroll)
        scroll.addOnLayoutChangeListener(onViewportLayout)
        bindChild()
        updateThumb()
    }

    private fun bindChild() {
        val next = scroller?.getChildAt(0)
        if (child === next) return
        child?.removeOnLayoutChangeListener(onChildLayout)
        child = next
        next?.addOnLayoutChangeListener(onChildLayout)
    }

    private fun stopListening() {
        if (!listening) return
        scroller?.setOnScrollChangeListener(null as OnScrollChangeListener?)
        scroller?.removeOnLayoutChangeListener(onViewportLayout)
        child?.removeOnLayoutChangeListener(onChildLayout)
        child = null
        listening = false
        if (activePointer != -1) parent?.requestDisallowInterceptTouchEvent(false)
        activePointer = -1
        removeCallbacks(settle)
        animator.cancel()
        glow = REST_GLOW
        glowTarget = REST_GLOW
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = updateRailBounds()

    private fun updateRailBounds() {
        railStart = topInset.coerceAtMost(height).toFloat()
        railEnd = maxOf(railStart, (height - bottomInset).toFloat())
        val length = railEnd - railStart
        val fade = minOf(palette.px(24f), length / 2f)
        cornerFade = if (length > 0f) LinearGradient(0f, railStart, 0f, railEnd,
            intArrayOf(Color.TRANSPARENT, Color.BLACK, Color.BLACK, Color.TRANSPARENT),
            floatArrayOf(0f, fade / length, 1f - fade / length, 1f), Shader.TileMode.CLAMP) else null
        updateThumb()
    }

    private fun updateThumb() {
        val scroll = scroller ?: return
        val viewport = (scroll.height - scroll.paddingTop - scroll.paddingBottom).coerceAtLeast(0)
        val margins = child?.layoutParams as? ViewGroup.MarginLayoutParams
        val content = (child?.height ?: 0) + (margins?.topMargin ?: 0) + (margins?.bottomMargin ?: 0)
        range = if (viewport > 0) (content - viewport).coerceAtLeast(0) else 0
        val usableHeight = railEnd - railStart
        val endGap = minOf(palette.px(22f), usableHeight * 0.15f)
        railTop = railStart + endGap
        val length = usableHeight - 2f * endGap
        val maxThumb = length * 0.45f
        thumbHeight = if (range > 0) (length * viewport / content)
            .coerceIn(minOf(palette.px(52f), maxThumb), maxThumb) else 0f
        travel = length - thumbHeight
        thumbTop = railTop + if (range > 0) travel * scroll.scrollY.coerceIn(0, range) / range else 0f
        invalidate()
    }

    private fun animateGlow(target: Float, durationMs: Long) {
        if (target == glowTarget) return
        glowTarget = target
        animator.cancel()
        animator.setFloatValues(glow, target)
        animator.duration = durationMs
        animator.start()
    }

    private fun boost() {
        animateGlow(1f, 105L)
        removeCallbacks(settle)
        if (activePointer == -1) postDelayed(settle, 650L)
    }

    override fun onDraw(canvas: Canvas) {
        val fade = cornerFade ?: return
        val rail = canvas.saveLayer(railLeft, railStart, railRight, railEnd, null)
        paint.color = Color.WHITE
        paint.shader = aura
        canvas.drawRect(railLeft, railStart, railRight, railEnd, paint)
        paint.shader = cutHalo
        canvas.drawRect(edgeX - palette.px(4.5f), railStart, minOf(railRight, edgeX + palette.px(4.5f)), railEnd, paint)
        paint.shader = null
        paint.color = cutColor
        val halfCut = palette.px(0.75f)
        canvas.drawRect(edgeX - halfCut, railStart, minOf(railRight, edgeX + halfCut), railEnd, paint)
        paint.color = Color.WHITE
        paint.shader = fade
        paint.xfermode = maskMode
        canvas.drawRect(railLeft, railStart, railRight, railEnd, paint)
        paint.xfermode = null
        canvas.restoreToCount(rail)
        if (thumbHeight <= 0f) return

        val activity = ((glow - REST_GLOW) / (1f - REST_GLOW)).coerceIn(0f, 1f)
        val halfHalo = palette.px((22f + 6f * activity) / 2f)
        val halfBody = thumbHeight / 2f
        val haloLayer = canvas.save()
        canvas.translate(thumbX, thumbTop + halfBody)
        val haloExtension = if (fullBleed) railTop - railStart else palette.px(22f)
        canvas.scale(halfHalo, halfBody + haloExtension)
        paint.alpha = (glow * 255).roundToInt()
        if (!palette.dark) {
            paint.shader = edgeWhisper
            canvas.drawCircle(0f, 0f, 1f, paint)
        }
        paint.shader = halo
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.restoreToCount(haloLayer)

        val beamWidth = palette.px(4.2f + 1.4f * activity)
        val beamLayer = canvas.save()
        canvas.translate(thumbX - beamWidth / 2f, thumbTop)
        canvas.scale(beamWidth / 100f, thumbHeight / 100f)
        paint.alpha = 255 // Retain the ivory center even while the halo settles.
        paint.shader = beam
        canvas.drawPath(spindle, paint)
        canvas.restoreToCount(beamLayer)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val scroll = scroller ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (range <= 0 || travel <= 0f || event.y < railStart || event.y > railEnd) return false
                // Do not intercept touches on cards underneath the optical halo.
                if (fullBleed && event.x < stripWidth - palette.px(16f)) return false
                activePointer = event.getPointerId(0)
                parent.requestDisallowInterceptTouchEvent(true)
                scroll.fling(0)
                grabOffset = if (abs(event.y - thumbTop - thumbHeight / 2f) <= thumbHeight / 2f)
                    event.y - thumbTop else thumbHeight / 2f
                boost()
                scrub(scroll, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointer)
                if (index >= 0) scrub(scroll, event.getY(index))
            }
            MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == activePointer) {
                val index = if (event.actionIndex == 0) 1 else 0
                activePointer = event.getPointerId(index)
                grabOffset = event.getY(index) - thumbTop
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val index = event.findPointerIndex(activePointer)
                if (event.actionMasked == MotionEvent.ACTION_UP && index >= 0) {
                    scrub(scroll, event.getY(index))
                    performClick()
                }
                activePointer = -1
                parent.requestDisallowInterceptTouchEvent(false)
                boost()
            }
        }
        return true
    }

    private fun scrub(scroll: ScrollView, y: Float) {
        if (range <= 0 || travel <= 0f) return
        val target = ((y - grabOffset - railTop) / travel).coerceIn(0f, 1f) * range
        scroll.scrollTo(scroll.scrollX, target.roundToInt())
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private companion object {
        const val REST_GLOW = 0.88f
    }
}

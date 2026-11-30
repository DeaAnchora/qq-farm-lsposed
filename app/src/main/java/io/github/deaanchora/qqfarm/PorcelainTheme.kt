package io.github.deaanchora.qqfarm

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import kotlin.math.roundToInt

/** Shared by the settings app and QQ. All drawing uses literal colours and runtime density. */
internal class PorcelainPalette(val dark: Boolean, val density: Float) {
    private fun tone(light: Long, night: Long) = (if (dark) night else light).toInt()
    fun px(dp: Float) = dp * density
    fun dp(dp: Int) = px(dp.toFloat()).roundToInt()

    val canvasBase = tone(0xFFFBF8F7, 0xFF1B151A)
    val sakuraGlow = tone(0xFFF0C4D6, 0xFF73405E)
    val champagneGlow = tone(0xFFF2D39D, 0xFF64452D)
    val lilacGlow = tone(0xFFDCCCF0, 0xFF553761)
    val cardFillTop = tone(0xCCFFFFFF, 0xBD3E313B)
    val cardFillBot = tone(0xA8FFFCFA, 0xA830262E)
    val overlayFillTop = tone(0xECFFFFFF, 0xEE382C35)
    val overlayFillBot = tone(0xE2FFFCFA, 0xE8261E24)
    val cardEdge = tone(0x78D2BAC6, 0x4DFFF3FA)
    val pearlHighlight = tone(0xEAFFFFFF, 0x3AFFF5FC)
    val divider = tone(0x99E6D6DD, 0x80574550)
    val textPrimary = tone(0xFF3B3036, 0xFFF8EDF4)
    val textSecondary = tone(0xFF61505A, 0xFFE0CBD7)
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

    val trackOffTop = tone(0xFFEDE5EF, 0xFF564452)
    val trackOffBot = tone(0xFFD9CEDF, 0xFF41313D)
    val pearl = tone(0xFFF7E6EE, 0xFFE8CBDC)
    val ballTop = tone(0xFFFFFCF7, 0xFF67465B)
    val ballBot = tone(0xFFF1C9DA, 0xFF382731)
    val ballRing = tone(0xFFFFE9CE, 0xFFC29A7B)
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
    private var glows = emptyList<Shader>()

    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        val w = bounds.width()
        val h = bounds.height()
        val spread = maxOf(w.toFloat(), h * 0.68f)
        fun glow(x: Float, y: Float, scale: Float, color: Int, opacity: Int) = RadialGradient(
            bounds.left + w * x, bounds.top + h * y, spread * scale,
            intArrayOf(withAlpha(color, opacity), withAlpha(color, opacity * 5 / 9), withAlpha(color, 0)),
            floatArrayOf(0f, 0.43f, 1f), Shader.TileMode.CLAMP
        )
        glows = listOf(
            glow(0.19f, 0.22f, 0.70f, palette.sakuraGlow, 192),
            glow(0.88f, 0.22f, 0.61f, palette.champagneGlow, 165),
            glow(0.56f, 0.93f, 0.71f, palette.lilacGlow, 174)
        )
    }

    override fun draw(canvas: Canvas) {
        fill(palette.canvasBase)
        canvas.drawRect(bounds, paint)
        for (glow in glows) {
            shader(glow)
            canvas.drawRect(bounds, paint)
        }
    }
}

private open class GlazedDrawable(
    private val top: Int, private val bottom: Int, private val edge: Int,
    private val pearl: Int, private val radius: Float
) : PaintedDrawable() {
    private val outer = RectF()
    private val inner = RectF()
    private var gradient: Shader? = null
    private var refraction: Shader? = null

    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        outer.set(bounds)
        outer.inset(0.5f, 0.5f)
        inner.set(outer)
        inner.inset(1f, 1f)
        gradient = LinearGradient(0f, outer.top, 0f, bounds.bottom.toFloat(), top, bottom, Shader.TileMode.CLAMP)
        refraction = LinearGradient(
            0f, inner.top, 0f, inner.top + minOf(bounds.height() * 0.62f, radius * 1.6f).coerceAtLeast(1f),
            pearl, withAlpha(pearl, 0), Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        if (outer.isEmpty) return
        shader(gradient ?: return)
        canvas.drawRoundRect(outer, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        fill(edge)
        canvas.drawRoundRect(outer, radius, radius, paint)
        refraction?.let {
            shader(it)
            val r = (radius - 1f).coerceAtLeast(0f)
            canvas.drawRoundRect(inner, r, r, paint)
        }
        paint.style = Paint.Style.FILL
    }

    override fun getOutline(outline: Outline) = outline.setRoundRect(bounds, radius)
}

internal fun GlassCardDrawable(palette: PorcelainPalette, radiusDp: Int, isOverlay: Boolean = false): Drawable =
    with(palette) {
        GlazedDrawable(
            if (isOverlay) overlayFillTop else cardFillTop, if (isOverlay) overlayFillBot else cardFillBot,
            cardEdge, pearlHighlight, dp(radiusDp).toFloat()
        )
    }

private const val PRESSED = 16842919 // framework state_pressed
private const val FOCUSED = 16842908 // framework state_focused
private const val CHECKED = 16842912 // framework state_checked

internal fun PrimaryButtonDrawable(palette: PorcelainPalette, radiusDp: Int): StateListDrawable = with(palette) {
    fun glaze(start: Int, end: Int, edge: Int = roseBorder) =
        GlazedDrawable(start, end, edge, 0x66FFF4F9, dp(radiusDp).toFloat())
    StateListDrawable().apply {
        addState(intArrayOf(PRESSED), glaze(primaryEnd, if (dark) 0xFF662640.toInt() else 0xFF75304A.toInt()))
        addState(intArrayOf(FOCUSED), glaze(primaryStart, primaryEnd, accent))
        addState(intArrayOf(), glaze(primaryStart, primaryEnd))
    }
}

internal fun GlassButtonDrawable(
    palette: PorcelainPalette, radiusDp: Int, tintSoft: Boolean = false, tint: Int = palette.accentSoft
): StateListDrawable = with(palette) {
    fun glaze(start: Int, end: Int, edge: Int = roseBorder) =
        GlazedDrawable(start, end, edge, pearlHighlight, dp(radiusDp).toFloat())
    StateListDrawable().apply {
        addState(intArrayOf(PRESSED), glaze(tint, tint, accent))
        addState(intArrayOf(FOCUSED), glaze(overlayFillTop, tint, accent))
        addState(intArrayOf(), glaze(if (tintSoft) tint else cardFillTop, if (tintSoft) tint else cardFillBot))
    }
}

internal fun PillDrawable(bgColor: Int, strokeColor: Int): GradientDrawable = GradientDrawable().apply {
    // The platform clamps an oversized radius to half the shorter edge.
    cornerRadius = 999f
    setColor(bgColor)
    setStroke(1, strokeColor)
}

internal fun InputBoxDrawable(palette: PorcelainPalette, radiusDp: Int): StateListDrawable = with(palette) {
    fun glaze(edge: Int) = GlazedDrawable(cardFillTop, overlayFillBot, edge, pearlHighlight, dp(radiusDp).toFloat())
    StateListDrawable().apply {
        addState(intArrayOf(FOCUSED), glaze(accent))
        addState(intArrayOf(PRESSED), glaze(accent))
        addState(intArrayOf(), glaze(cardEdge))
    }
}

private class ControlFace(
    palette: PorcelainPalette, w: Int, h: Int, top: Int, bottom: Int, edge: Int, pearl: Int
) : GlazedDrawable(top, bottom, edge, pearl, palette.px(h / 2f)) {
    private val width = palette.dp(w)
    private val height = palette.dp(h)
    override fun getIntrinsicWidth() = width
    override fun getIntrinsicHeight() = height
}

internal fun RoseSwitchThumbDrawable(palette: PorcelainPalette): Drawable = with(palette) {
    ControlFace(this, 20, 20, onPrimary, pearl, roseBorder, Color.WHITE)
}

internal fun RoseSwitchTrackDrawable(palette: PorcelainPalette): StateListDrawable = with(palette) {
    fun face(on: Boolean) = ControlFace(
        this, 44, 24, if (on) primaryStart else trackOffTop, if (on) primaryEnd else trackOffBot,
        roseBorder, if (on) 0x50FFF5FC else pearlHighlight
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

package cz.dl.diktuj

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Paleta gruvbox dark. */
object G {
    const val BG0 = 0xFF1D2021.toInt()
    const val BG = 0xFF282828.toInt()
    const val BG1 = 0xFF3C3836.toInt()
    const val BG2 = 0xFF504945.toInt()
    const val FG = 0xFFEBDBB2.toInt()
    const val FG4 = 0xFFA89984.toInt()
    const val GRAY = 0xFF928374.toInt()
    const val RED = 0xFFFB4934.toInt()
    const val GREEN = 0xFFB8BB26.toInt()
    const val YELLOW = 0xFFFABD2F.toInt()
    const val BLUE = 0xFF83A598.toInt()
    const val AQUA = 0xFF8EC07C.toInt()
    const val ORANGE = 0xFFFE8019.toInt()
    const val PURPLE = 0xFFD3869B.toInt()

    val MONO: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    val SANS: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val SANS_MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeWidth: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (strokeWidth > 0) setStroke(strokeWidth, stroke)
    }

/** Podklad s jemným „vlněním“ při dotyku, ve stejném tvaru. */
fun ripple(content: Drawable, radius: Float, color: Int = 0x33EBDBB2): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(color), content, rounded(0xFFFFFFFF.toInt(), radius))

fun Context.label(text: String, sp: Float, color: Int = G.FG, face: Typeface = G.SANS): TextView =
    TextView(this).apply {
        this.text = text
        textSize = sp
        setTextColor(color)
        typeface = face
        includeFontPadding = false
    }

/** Zaoblené tlačítko / štítek. */
fun Context.pill(text: String, bg: Int, fg: Int, onClick: (() -> Unit)? = null, radiusDp: Float = 999f): TextView =
    label(text, 14f, fg, G.SANS_MEDIUM).apply {
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(11), dp(16), dp(11))
        val r = dpf(radiusDp)
        background = if (onClick != null) ripple(rounded(bg, r), r) else rounded(bg, r)
        if (onClick != null) {
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

/** Karta: zaoblený panel BG1. */
fun Context.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(G.BG1, dpf(18f))
    setPadding(dp(16), dp(14), dp(16), dp(14))
}

fun Context.input(hint: String, password: Boolean = false): EditText = EditText(this).apply {
    this.hint = hint
    setSingleLine()
    textSize = 15f
    setTextColor(G.FG)
    setHintTextColor(G.GRAY)
    typeface = G.SANS
    background = rounded(G.BG, dpf(12f), G.BG2, dp(1))
    setPadding(dp(14), dp(12), dp(14), dp(12))
    textCursorDrawable = GradientDrawable().apply { setColor(G.ORANGE); setSize(dp(2), 0) }
    highlightColor = 0x55FE8019
    inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
}

fun lp(w: Int = LinearLayout.LayoutParams.MATCH_PARENT, h: Int = LinearLayout.LayoutParams.WRAP_CONTENT,
       top: Int = 0, end: Int = 0, weight: Float = 0f) =
    LinearLayout.LayoutParams(w, h, weight).apply { topMargin = top; marginEnd = end }

/** Velké kulaté tlačítko nahrávání: v klidu tmavý kruh s červenou tečkou, při nahrávání červený s pulzem. */
class RecordButton(ctx: Context) : View(ctx) {
    var recording = false
        set(v) {
            if (field == v) return
            field = v
            if (v) pulse.start() else pulse.cancel()
            contentDescription = if (v) "Zastavit nahrávání" else "Začít nahrávat"
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var phase = 0f
    private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1600
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    init {
        isClickable = true
        contentDescription = "Začít nahrávat"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), s)
    }

    override fun onDetachedFromWindow() {
        pulse.cancel()
        super.onDetachedFromWindow()
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f * (if (isPressed) 0.82f else 0.86f)
        paint.style = Paint.Style.FILL
        if (recording) {
            paint.color = G.RED
            paint.alpha = ((1f - phase) * 90).toInt()
            canvas.drawCircle(cx, cy, r * (1f + 0.16f * phase), paint)
            paint.alpha = 255
            canvas.drawCircle(cx, cy, r, paint)
            val s = r * 0.30f
            rect.set(cx - s, cy - s, cx + s, cy + s)
            paint.color = G.BG0
            canvas.drawRoundRect(rect, s * 0.25f, s * 0.25f, paint)
        } else {
            paint.color = G.BG1
            canvas.drawCircle(cx, cy, r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = r * 0.04f
            paint.color = G.BG2
            canvas.drawCircle(cx, cy, r * 0.98f, paint)
            paint.style = Paint.Style.FILL
            paint.color = G.RED
            canvas.drawCircle(cx, cy, r * 0.30f, paint)
        }
    }
}

package com.lordmacu.inspector.ui.bubble

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Capa de "Señalar": cubre la pantalla, captura UN toque (sus coordenadas absolutas) y no deja que llegue a la app.
 * Va sin foco (la tecla atrás no le llega): se cancela con su botón. No sirve con TalkBack: la capa consume el toque y
 * la exploración por voz no puede "señalar" un elemento de la app (limitación conocida).
 */
@SuppressLint("ViewConstructor")
internal class PointerLayer(context: Context, private val onPick: (Int, Int) -> Unit, private val onCancel: () -> Unit) : FrameLayout(context) {
    init {
        setBackgroundColor(0x33000000)
        val d = resources.displayMetrics.density
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xF0202124.toInt())  // blanco sobre este fondo: más de 15:1
            setPadding((12 * d).toInt(), (6 * d).toInt(), (6 * d).toInt(), (6 * d).toInt())
        }
        bar.addView(
            TextView(context).apply {
                text = "Toca el elemento de la app que quieres inspeccionar"
                setTextColor(Color.WHITE); textSize = 14f
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            },
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        bar.addView(
            Button(context).apply {
                text = "Cancelar"
                contentDescription = "Cancelar la selección de un elemento"
                setOnClickListener { onCancel() }
            },
        )
        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) onPick(e.rawX.toInt(), e.rawY.toInt())
        return true
    }
}

/** Recuadro de resalte sobre el elemento elegido (ventana no tocable). Colores con buen contraste en claro y oscuro. */
internal class HighlightView(context: Context) : View(context) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.rgb(0, 229, 255); strokeWidth = 3 * resources.displayMetrics.density
    }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.rgb(24, 24, 24); strokeWidth = 1.5f * resources.displayMetrics.density
    }
    private val fill = Paint().apply { style = Paint.Style.FILL; color = Color.argb(48, 0, 229, 255) }
    var bounds: Rect? = null
        set(v) { field = v; invalidate() }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(c: Canvas) {
        val r = bounds ?: return
        c.drawRect(r, fill)
        c.drawRect(r, stroke)
        c.drawRect(Rect(r).apply { inset((stroke.strokeWidth).toInt(), (stroke.strokeWidth).toInt()) }, inner)
    }
}

package com.lordmacu.fixture.analisis

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.lordmacu.fixture.R

class AnalisisActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val btn = Button(this).apply {
            id = R.id.boton_analisis
            text = "Analizar"
            setOnClickListener(AlTocar(intent.getBooleanExtra("b", false)))
        }
        val tv = TextView(this)
        Pantalla.tv = tv
        setContentView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; fitsSystemWindows = true; addView(btn); addView(tv) })
        if (savedInstanceState == null && intent.getBooleanExtra("auto", false)) btn.postDelayed({ btn.performClick() }, 800)
    }
}

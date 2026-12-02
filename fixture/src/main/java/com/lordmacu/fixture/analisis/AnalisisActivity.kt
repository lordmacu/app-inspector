package com.lordmacu.fixture.analisis

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import com.lordmacu.fixture.R

class AnalisisActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val btn = Button(this).apply {
            id = R.id.boton_analisis
            text = "Analizar"
            setOnClickListener(AlTocar(intent.getBooleanExtra("b", false)))
        }
        setContentView(btn)
        if (savedInstanceState == null && intent.getBooleanExtra("auto", false)) btn.postDelayed({ btn.performClick() }, 800)
    }
}

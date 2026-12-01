package com.lordmacu.fixture.screens

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import com.lordmacu.fixture.R

class ViewsActivity : FragmentActivity() {
    private val h = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply { id = R.id.contenedor })
        if (savedInstanceState != null) return
        supportFragmentManager.beginTransaction().replace(R.id.contenedor, ListaFragment(), "lista").commit()
        ScreensScenario.step("lista")
        h.postDelayed({
            // supportFragmentManager ya ejecutó la transacción: las vistas existen
            val lista = supportFragmentManager.findFragmentByTag("lista")?.view
            if (lista == null) { android.util.Log.w("fixture", "fx-screen lista-sin-vista"); return@postDelayed }
            ScreensScenario.step("click-titulo")
            lista.findViewById<TextView>(R.id.titulo).performClick()
            // Un toque largo conocido (sin listener): los e2e esperan ui.longclick del titulo.
            android.util.Log.i("fixture", "fx-longclick titulo")
            lista.findViewById<TextView>(R.id.titulo).performLongClick()
            lista.findViewById<Button>(R.id.boton_detalle).performClick()
            h.post {
                ScreensScenario.step("detalle")
                AvisoDialog(this).also { ScreensScenario.step("aviso"); it.show() }.let { d ->
                    h.postDelayed({ if (!isFinishing && !isDestroyed) d.dismiss() }, 500)
                }
            }
        }, 800)
        h.postDelayed({
            ScreensScenario.step("compose")
            startActivity(Intent(this, ComposeActivity::class.java).putExtra("auto", intent.getBooleanExtra("auto", false)))
        }, 1500)
    }

}

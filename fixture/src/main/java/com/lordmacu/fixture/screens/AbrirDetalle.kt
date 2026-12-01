package com.lordmacu.fixture.screens

import android.view.View
import com.lordmacu.fixture.R
import androidx.fragment.app.FragmentActivity

/** Listener con nombre propio (no lambda): los e2e esperan ver esta clase. */
class AbrirDetalle(private val activity: FragmentActivity) : View.OnClickListener {
    override fun onClick(v: View) {
        ScreensScenario.step("click-detalle")
        activity.supportFragmentManager.beginTransaction()
            .replace(R.id.contenedor, DetalleFragment(), "detalle")
            .commit()
    }
}

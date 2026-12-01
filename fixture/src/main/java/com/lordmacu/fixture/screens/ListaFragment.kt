package com.lordmacu.fixture.screens

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.lordmacu.fixture.R

class ListaFragment : Fragment() {
    override fun onCreateView(i: LayoutInflater, c: ViewGroup?, s: Bundle?): View {
        val ctx = requireContext()
        val titulo = TextView(ctx).apply { id = R.id.titulo; text = "Lista" }
        val boton = Button(ctx).apply {
            id = R.id.boton_detalle
            text = "Ver detalle"
            setOnClickListener(AbrirDetalle(requireActivity()))
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(titulo)
            addView(boton)
        }
    }
}

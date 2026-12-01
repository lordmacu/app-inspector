package com.lordmacu.fixture.screens

import android.app.Dialog
import android.content.Context
import android.widget.TextView

class AvisoDialog(ctx: Context) : Dialog(ctx) {
    init {
        setTitle("aviso-fx")
        setContentView(TextView(ctx).apply { text = "aviso-fx" })
    }
}

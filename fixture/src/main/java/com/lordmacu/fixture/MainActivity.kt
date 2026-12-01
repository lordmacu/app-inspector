package com.lordmacu.fixture

import android.app.Activity
import android.util.Log
import android.widget.TextView
import com.lordmacu.fixture.flow.ByteProbe
import com.lordmacu.fixture.flow.Pipeline

class MainActivity : Activity() {
    private lateinit var tv: TextView

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        tv = TextView(this)
        setContentView(tv)
    }

    override fun onResume() {
        super.onResume()
        val r = Pipeline.run("hola")
        tv.text = r
        Log.i("fixture", "result=$r")
        Log.i("fixture", "bytes=" + ByteProbe.run())
    }
}

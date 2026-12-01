package com.lordmacu.fixture

import android.app.Activity
import android.util.Log
import android.widget.TextView
import com.lordmacu.fixture.events.EventScenario
import com.lordmacu.fixture.flow.Pipeline
import com.lordmacu.fixture.net.NetScenario

class MainActivity : Activity() {
    private lateinit var tv: TextView
    private var scenarioStarted = false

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
        val sc = intent?.getStringExtra("scenario")
        if (sc != null && !scenarioStarted) {
            scenarioStarted = true
            Thread {
                try {
                    if (sc == "net" || sc == "all") {
                        val n = NetScenario().run()
                        Log.i("fixture-net", "hello=${n.hello} echo=${n.echo} ws=${n.ws} legacy=${n.legacy} nio=${n.nio} udp=${n.udp}")
                    }
                    if (sc == "events" || sc == "all") EventScenario(this).run()
                } catch (t: Throwable) {
                    Log.e("fixture", "scenario-error", t)
                }
                Log.i("fixture", "scenario-done $sc")
            }.start()
        }
    }
}

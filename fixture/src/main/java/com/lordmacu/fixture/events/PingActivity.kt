package com.lordmacu.fixture.events

import android.app.Activity
import android.os.Bundle

class PingActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}

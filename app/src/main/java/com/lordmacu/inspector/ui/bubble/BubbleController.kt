package com.lordmacu.inspector.ui.bubble

import android.content.Context

/** La burbuja solo aparece sobre una app habilitada que no sea el propio Inspector. */
fun shouldShowBubble(foreground: String?, enabled: Set<String>, inspectorPkg: String): Boolean =
    foreground != null && foreground != inspectorPkg && foreground in enabled

class BubbleController(private val context: Context) {
    fun start() {}
    fun stop() {}
}

package com.lordmacu.inspector.screens

enum class ScreenKind { ACTIVITY, FRAGMENT, NAV, DIALOG, WINDOW, A11Y }

/** Un tramo de pantalla. [endTs]/[endSeq] null = sigue abierto. Los nombres son los crudos (ofuscados). */
data class ScreenSpan(
    val id: Long, val kind: ScreenKind, val name: String, val objId: Long, val parentId: Long?,
    val startTs: Long, val endTs: Long?, val startSeq: Long, val endSeq: Long?,
)

sealed interface ScreenChange {
    data class Open(val span: ScreenSpan) : ScreenChange
    data class Close(val id: Long, val endTs: Long, val endSeq: Long) : ScreenChange
}

/** Marca de accesibilidad. [kind]: 0 ventana, 1 clic, 2 clic largo. [traceSeq]: eventos de traza grabados en ese momento. */
data class UiMark(
    val ts: Long, val kind: Int, val cls: String, val viewId: String = "", val text: String = "",
    val bounds: String = "", val traceSeq: Long = 0,
)

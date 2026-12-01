package com.lordmacu.inspector.store

import com.lordmacu.inspector.wire.Presets

data class FilterSet(val include: List<String>, val exclude: List<String>) {
    companion object {
        val APP_PRESET = FilterSet(include = emptyList(), exclude = Presets.APP_EXCLUDE)
    }
}

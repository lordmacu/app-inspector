package com.lordmacu.inspector.wire

object Presets {
    val APP_EXCLUDE: List<String> = listOf(
        "android.", "androidx.", "java.", "javax.", "jdk.", "kotlin.", "kotlinx.",
        "com.android.", "com.google.", "dalvik.", "libcore.", "sun.", "org.json.",
        "org.apache.harmony.", "org.apache.http.", "org.xmlpull.", "org.xml.", "org.w3c.", "gov.nist.", "\$Proxy",
    )
}

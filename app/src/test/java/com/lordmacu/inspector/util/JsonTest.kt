package com.lordmacu.inspector.util

import org.junit.Assert.assertEquals
import org.junit.Test

class JsonTest {
    @Test fun escapesQuotesNewlinesAndControlChars() {
        assertEquals("\"a\\\"b\\\\c\\nd\\te\\u0001\"", Json.quote("a\"b\\c\nd\te\u0001"))
        assertEquals("null", Json.quote(null))
    }
}

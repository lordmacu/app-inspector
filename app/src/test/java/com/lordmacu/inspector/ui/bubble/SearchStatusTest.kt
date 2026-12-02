package com.lordmacu.inspector.ui.bubble

import com.lordmacu.inspector.store.SearchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchStatusTest {
    @Test fun states() {
        assertEquals("Buscando… revisados 0 de 50", searchStatus(SearchState(), true, false, 50))
        assertEquals("Sin resultados", searchStatus(SearchState(done = true), false, false, 50))
        assertEquals("Búsqueda detenida en #10", searchStatus(SearchState(scannedUpTo = 10), false, true, 50))
        assertNull(searchStatus(SearchState(), false, false, 50))
        assertEquals("x", searchStatus(SearchState(error = "x"), true, false, 50))
    }
}

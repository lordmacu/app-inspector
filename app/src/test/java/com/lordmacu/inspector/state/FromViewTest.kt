package com.lordmacu.inspector.state

import com.lordmacu.inspector.wire.AgentMessage.HeapObject
import com.lordmacu.inspector.wire.HeapField
import com.lordmacu.inspector.wire.WireValue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FromViewTest {
    private val objs = HashMap<Long, HeapObject>()
    private var next = 1L
    private fun obj(cls: String, fields: List<HeapField> = emptyList(), arrayLen: Int? = null): HeapObject =
        HeapObject(0, next++, cls, next.toInt(), 16, arrayLen, 0, fields).also { objs[it.handle] = it }
    private fun o(f: String, cls: String, owner: String? = null) = HeapField(f, "L$cls;", WireValue.Obj(cls, 1), owner)
    private fun i(f: String, v: Int) = HeapField(f, "I", WireValue.IntV(v))

    private val src = object : FromView.HeapSource {
        var recyclers: List<HeapObject> = emptyList()
        override suspend fun find(realClass: String, max: Int) = recyclers
        override suspend fun open(handle: Long, index: Int?): HeapObject {
            val o = objs.getValue(handle)
            // el campo i-ésimo apunta a un objeto registrado por su clase (suficiente para el grafo falso)
            val sig = when (val v = o.fields[index!!].value) { is WireValue.Obj -> v.classSig; is WireValue.Arr -> v.classSig; else -> error("no es referencia") }
            return objs.values.first { it.classSig == sig && it.handle in links[handle to index].orEmpty() }
        }
        val links = HashMap<Pair<Long, Int>, Set<Long>>()
    }
    private fun link(from: HeapObject, idx: Int, to: HeapObject) { src.links[from.handle to idx] = setOf(to.handle) }

    @Test fun listsCollectionFieldsOfAdapterAndSuperclasses() {
        val data = obj("java.util.ArrayList", listOf(i("size", 3), o("elementData", "[Ljava.lang.Object;").let { HeapField("elementData", "[Ljava/lang/Object;", WireValue.Arr("[Ljava.lang.Object;", 10, 1)) }))
        val elems = obj("[Ljava.lang.Object;", listOf(HeapField("[0]", "Ljava/lang/Object;", WireValue.Null), HeapField("[1]", "Ljava/lang/Object;", WireValue.Obj("com.x.Movie", 5))), arrayLen = 10)
        link(data, 1, elems)
        val arr = obj("[Lcom.x.Movie;", listOf(HeapField("[0]", "Lcom/x/Movie;", WireValue.Obj("com.x.Movie", 5))), arrayLen = 7)
        val adapter = obj("com.x.MovieAdapter", listOf(
            o("items", "java.util.ArrayList", "com.x.MovieAdapter"),
            HeapField("cache", "[Lcom/x/Movie;", WireValue.Arr("[Lcom.x.Movie;", 7, 2), "com.x.BaseAdapter"),
            o("context", "android.content.Context", "com.x.BaseAdapter"),
            i("n", 4)))
        link(adapter, 0, data); link(adapter, 1, arr)
        val rec = obj(FromView.RECYCLER, listOf(i("mX", 0), o("mAdapter", "com.x.MovieAdapter")))
        link(rec, 1, adapter)
        src.recyclers = listOf(rec)
        val r = runBlocking { FromView.run(src) }
        assertEquals(1, r.recyclers)
        assertEquals(listOf("com.x.MovieAdapter.items", "com.x.BaseAdapter.cache"), r.candidates.map { it.field })
        assertEquals(3, r.candidates[0].size); assertEquals("com.x.Movie", r.candidates[0].elemento)
        assertEquals(7, r.candidates[1].size); assertEquals("com.x.Movie", r.candidates[1].elemento)
        assertFalse(r.listAdapter)
    }

    @Test fun listAdapterFollowsDifferAndFlagsIt() {
        val list = obj("java.util.ArrayList", listOf(i("size", 0)))
        val differ = obj("androidx.recyclerview.widget.AsyncListDiffer", listOf(o("mList", "java.util.ArrayList", "androidx.recyclerview.widget.AsyncListDiffer")))
        link(differ, 0, list)
        val adapter = obj("com.x.A", listOf(o("mDiffer", "androidx.recyclerview.widget.AsyncListDiffer", "androidx.recyclerview.widget.ListAdapter")))
        link(adapter, 0, differ)
        val rec = obj(FromView.RECYCLER, listOf(o("mAdapter", "com.x.A")))
        link(rec, 0, adapter)
        src.recyclers = listOf(rec)
        val r = runBlocking { FromView.run(src) }
        assertTrue(r.listAdapter)
        assertEquals("androidx.recyclerview.widget.AsyncListDiffer.mList", r.candidates.single().field)
        assertEquals(0, r.candidates.single().size); assertNull(r.candidates.single().elemento)
    }

    @Test fun noRecyclerOrAdapterYieldsEmpty() {
        src.recyclers = listOf(obj(FromView.RECYCLER, listOf(HeapField("mAdapter", "Lx;", WireValue.Null))))
        val r = runBlocking { FromView.run(src) }
        assertEquals(1, r.recyclers); assertTrue(r.candidates.isEmpty())
    }
}

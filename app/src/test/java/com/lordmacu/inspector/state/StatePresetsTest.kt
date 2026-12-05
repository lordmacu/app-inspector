package com.lordmacu.inspector.state

import com.lordmacu.inspector.mapping.HookLine
import com.lordmacu.inspector.mapping.deob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatePresetsTest {
    @Test fun noMappingKeepsRealLines() {
        val p = StatePresets.plan(null)
        assertEquals(StatePresets.CANDIDATES, p.lines)
        assertTrue(p.skipped.isEmpty())
    }

    @Test fun mappedTranslatesClassMethodAndSig() {
        val p = StatePresets.plan(deob(
            "kotlinx.coroutines.flow.StateFlowImpl -> a.b:\n    void setValue(java.lang.Object) -> c\n    boolean compareAndSet(java.lang.Object,java.lang.Object) -> d\n"))
        assertTrue(p.lines.toString(), p.lines.contains("La/b;|c|(Ljava/lang/Object;)V|state|state.flow|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.contains("La/b;|d|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|"))
        assertTrue(p.lines.toString(), p.lines.contains("Landroidx/lifecycle/MutableLiveData;|setValue|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|"))
        assertTrue(p.skipped.isEmpty())
        // la clase renombrada no deja su linea real (nunca cargaria y contaria como "no encontrado")
        assertTrue(p.lines.toString(), p.lines.none { it.startsWith("Lkotlinx/coroutines/flow/StateFlowImpl;") })
    }

    private fun flow(p: com.lordmacu.inspector.mapping.Plan) = p.lines.filter { it.split('|')[4] == "state.flow" }

    @Test fun noMappingHooksOnlyUpdateStateForFlow() =
        assertEquals(listOf("Lkotlinx/coroutines/flow/StateFlowImpl;|updateState|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|"), flow(StatePresets.plan(null)))

    @Test fun mappedUpdateStateIsPreferredAlone() {
        // Nunca updateState junto a setValue/compareAndSet: cada escritura contaría dos veces.
        val p = StatePresets.plan(deob("kotlinx.coroutines.flow.StateFlowImpl -> a.b:\n    void setValue(java.lang.Object) -> c\n" +
            "    boolean compareAndSet(java.lang.Object,java.lang.Object) -> d\n    boolean updateState(java.lang.Object,java.lang.Object) -> k\n"))
        assertEquals(listOf("La/b;|k|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|"), flow(p))
        assertTrue(p.skipped.isEmpty())
    }

    @Test fun inlinedUpdateStateFallsBackToSetValueAndCompareAndSet() {
        // R8 inlineó updateState en sus dos llamadores: se enganchan ellos y updateState no cuenta como omitido.
        val p = StatePresets.plan(deob("kotlinx.coroutines.flow.StateFlowImpl -> a.b:\n" +
            "    1:4:boolean updateState(java.lang.Object,java.lang.Object):324:327 -> c\n    1:4:void setValue(java.lang.Object):316 -> c\n" +
            "    5:9:boolean updateState(java.lang.Object,java.lang.Object):324:327 -> d\n    5:9:boolean compareAndSet(java.lang.Object,java.lang.Object):319 -> d\n"))
        assertEquals(listOf("La/b;|c|(Ljava/lang/Object;)V|state|state.flow|arg0,this|", "La/b;|d|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|"), flow(p))
        assertTrue(p.skipped.toString(), p.skipped.isEmpty())
    }

    @Test fun noMappingHooksComposePrimitiveHolders() {
        val compose = StatePresets.plan(null).lines.filter { it.split('|')[4] == "state.compose" }.map { it.split('|').take(3).joinToString("|") }
        assertEquals(listOf(
            "Landroidx/compose/runtime/SnapshotMutableStateImpl;|setValue|(Ljava/lang/Object;)V",
            "Landroidx/compose/runtime/SnapshotMutableIntStateImpl;|setIntValue|(I)V",
            "Landroidx/compose/runtime/SnapshotMutableLongStateImpl;|setLongValue|(J)V",
            "Landroidx/compose/runtime/SnapshotMutableFloatStateImpl;|setFloatValue|(F)V",
            "Landroidx/compose/runtime/SnapshotMutableDoubleStateImpl;|setDoubleValue|(D)V"), compose)
    }

    @Test fun methodKeptWithRealNameOutsideMappingIsEmittedNotSkipped() {
        // Clase renombrada; postValue no sale en ninguna línea (R8 lo dejó con su nombre): se emite y el agente dirá si existe.
        val p = StatePresets.plan(deob("androidx.lifecycle.MutableLiveData -> a.b:\n    void setValue(java.lang.Object) -> c\n"))
        assertTrue(p.lines.toString(), p.lines.contains("La/b;|postValue|(Ljava/lang/Object;)V|state|state.livedata.post|arg0,this|"))
        assertTrue(p.skipped.toString(), p.skipped.isEmpty())
    }

    @Test fun absentClassUsesRealLineWhenOnlyAnInlinedFrameMentionsIt() {
        // El único rastro de SnapshotMutableStateImpl es un callee inlineado (llamador con `:20:20`): no es un cuerpo hospedado.
        val p = StatePresets.plan(deob("a.Otra -> a.c:\n" +
            "    1:3:void androidx.compose.runtime.SnapshotMutableStateImpl.setValue(java.lang.Object):136:137 -> m\n    1:3:void foo():20:20 -> m\n"))
        assertTrue(p.lines.toString(), p.lines.contains("Landroidx/compose/runtime/SnapshotMutableStateImpl;|setValue|(Ljava/lang/Object;)V|state|state.compose|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.none { it.startsWith("La/c;") })
    }

    @Test fun inlinedMutableLiveDataFallsBackToLiveData() {
        val p = StatePresets.plan(deob(
            "androidx.lifecycle.MutableLiveData -> a.b:\n    1:2:void setValue(java.lang.Object):10:11 -> x\n    1:2:void postValue(java.lang.Object):5 -> x\n" +
                "androidx.lifecycle.LiveData -> a.a:\n    void setValue(java.lang.Object) -> j\n    void postValue(java.lang.Object) -> k\n"))
        assertTrue(p.lines.toString(), p.lines.contains("La/a;|j|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|"))
        // la clase base engancha en su lugar: el setValue inlineado no cuenta como omitido
        assertTrue(p.skipped.toString(), p.skipped.isEmpty())
    }

    private fun list(p: com.lordmacu.inspector.mapping.Plan) = p.lines.filter { it.split('|')[4] == "state.list" }
    private val LA1 = "Landroidx/recyclerview/widget/ListAdapter;|submitList|(Ljava/util/List;)V|state|state.list|arg0,this,arg0.size:I|"
    private val LA2 = "Landroidx/recyclerview/widget/ListAdapter;|submitList|(Ljava/util/List;Ljava/lang/Runnable;)V|state|state.list|arg0,this,arg0.size:I|"

    // AsyncListDiffer no va aparte: ListAdapter lo llama y contaría dos veces.
    @Test fun noMappingHooksListAdapterOnly() = assertEquals(listOf(LA1, LA2), list(StatePresets.plan(null)))

    @Test fun mappedListAdapterTranslatesBothOverloads() {
        val p = StatePresets.plan(deob("androidx.recyclerview.widget.ListAdapter -> a.b:\n    void submitList(java.util.List) -> c\n    void submitList(java.util.List,java.lang.Runnable) -> d\n"))
        assertEquals(listOf("La/b;|c|(Ljava/util/List;)V|state|state.list|arg0,this,arg0.size:I|", "La/b;|d|(Ljava/util/List;Ljava/lang/Runnable;)V|state|state.list|arg0,this,arg0.size:I|"), list(p))
        assertTrue(p.skipped.toString(), p.skipped.isEmpty())
    }

    @Test fun inlinedListAdapterFallsBackToAsyncListDiffer() {
        // R8 inlinó los delegados de ListAdapter en la app: se engancha AsyncListDiffer (un solo nivel; nunca los dos juntos).
        val p = StatePresets.plan(deob("androidx.recyclerview.widget.ListAdapter -> a.b:\n" +
            "a.Otra -> a.z:\n    1:2:void androidx.recyclerview.widget.ListAdapter.submitList(java.util.List,java.lang.Runnable):9:10 -> m\n    1:2:void foo():20:20 -> m\n" +
            "androidx.recyclerview.widget.AsyncListDiffer -> a.d:\n    void submitList(java.util.List,java.lang.Runnable) -> e\n"))
        assertEquals(listOf("La/d;|e|(Ljava/util/List;Ljava/lang/Runnable;)V|state|state.list|arg0,this,arg0.size:I|"), list(p))
        assertTrue(p.skipped.toString(), p.skipped.none { it.startsWith("state.list") })
    }

    @Test fun onlyTheListAdapterOverloadTheAppUsesIsHooked() {
        // R8 quitó submitList(List, Runnable) (nadie lo llama): queda la otra; AsyncListDiffer no se suma (contaría doble).
        val p = StatePresets.plan(deob("androidx.recyclerview.widget.ListAdapter -> a.b:\n    void submitList(java.util.List) -> c\n" +
            "androidx.recyclerview.widget.AsyncListDiffer -> a.d:\n    void submitList(java.util.List,java.lang.Runnable) -> e\n"))
        assertEquals(listOf("La/b;|c|(Ljava/util/List;)V|state|state.list|arg0,this,arg0.size:I|"), list(p))
    }

    @Test fun listAdapterMergedIntoAnotherClassIsFoundHosted() {
        // Real (fixture release): R8 fusionó ListAdapter y submitList(List) quedó como `D` en la clase que la absorbió.
        val p = StatePresets.plan(deob("a.Otra -> E2.c:\n    0:7:void androidx.recyclerview.widget.AsyncListDiffer.submitList(java.util.List,java.lang.Runnable):254:254 -> D\n" +
            "    0:7:void androidx.recyclerview.widget.AsyncListDiffer.submitList(java.util.List):231 -> D\n    0:7:void androidx.recyclerview.widget.ListAdapter.submitList(java.util.List):128 -> D\n"))
        assertEquals(listOf("LE2/c;|D|(Ljava/util/List;)V|state|state.list|arg0,this,arg0.size:I|"), list(p))
    }

    @Test fun allCandidatesAreValidHookLines() {
        for (l in StatePresets.CANDIDATES) assertTrue(l, HookLine.isValid(l))
        assertEquals(setOf("state.flow", "state.livedata", "state.livedata.post", "state.compose", "state.list"), StatePresets.CANDIDATES.map { it.split('|')[4] }.toSet())
    }

    // Extracto real de la fixture release sin keep: Compose y sus holders primitivos fusionados en ParcelableSnapshotMutable*, LiveData quitada,
    // postValue y compareAndSet inlineados en la app, updateState vivo.
    private val release = deob(javaClass.getResource("/state-presets-release-mapping.txt")!!.readText())

    @Test fun releaseMergedComposeClassIsFoundByOriginalOwner() {
        val p = StatePresets.plan(release)
        assertTrue(p.lines.toString(), p.lines.contains("LA/l0;|setValue|(Ljava/lang/Object;)V|state|state.compose|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.none { it.startsWith("Landroidx/compose/runtime/SnapshotMutableStateImpl;") })
    }

    @Test fun releaseComposePrimitiveHoldersFoundByOriginalOwner() {
        val p = StatePresets.plan(release)
        for (l in listOf("LA/i0;|g|(I)V", "LA/j0;|g|(J)V", "LA/h0;|h|(F)V"))
            assertTrue(p.lines.toString(), p.lines.contains("$l|state|state.compose|arg0,this|"))
        // La fixture no usa mutableDoubleStateOf: su clase no está en el dex ni en el mapping (línea real: se armaría si cargara).
        assertTrue(p.lines.toString(), p.lines.contains("Landroidx/compose/runtime/SnapshotMutableDoubleStateImpl;|setDoubleValue|(D)V|state|state.compose|arg0,this|"))
    }

    @Test fun releaseLiveDataSetValueHostedAndInlinedPostValueSkipped() {
        val p = StatePresets.plan(release)
        assertTrue(p.lines.toString(), p.lines.contains("Landroidx/lifecycle/x;|a|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.none { it.contains("state.livedata.post") })
        // inlineado en otra clase (la lambda del escenario), no "no está en el mapping"
        assertTrue(p.skipped.toString(), p.skipped.any { it.startsWith("state.livedata.post") && it.contains("inlineado por R8") })
    }

    @Test fun planOverRealMappingBuildsTheMethodIndexOnce() {
        // Antes: un recorrido de todo el mapping por cada hospedado/mentioned (~20 por plan); ahora una pasada perezosa por Deobfuscator.
        val d = deob(javaClass.getResource("/state-presets-release-mapping.txt")!!.readText())
        StatePresets.plan(d); StatePresets.plan(d)
        assertEquals(1, d.methodIndexBuilds)
    }

    @Test fun releaseStateFlowUsesOnlyUpdateState() {
        // compareAndSet (update {}) y varios setValue están inlineados en la app: todos llegan a updateState.
        val p = StatePresets.plan(release)
        assertEquals(listOf("Lu2/K;|j|(Ljava/lang/Object;Ljava/lang/Object;)Z|state|state.flow|arg1,this|"), flow(p))
        assertTrue(p.skipped.toString(), p.skipped.none { it.startsWith("state.flow") })
    }

    /** T19: la línea de la propia clase falta (R8 la fusionó): el método se busca por su dueño original en la clase destino. */
    @Test fun classLineMissingFindsMethodByOriginalOwner() {
        val p = StatePresets.plan(deob("androidx.compose.runtime.ParcelableSnapshotMutableState -> A.k0:\n" +
            "    0:1:void androidx.compose.runtime.SnapshotMutableStateImpl.setValue(java.lang.Object):136:136 -> setValue\n"))
        assertTrue(p.lines.toString(), p.lines.contains("LA/k0;|setValue|(Ljava/lang/Object;)V|state|state.compose|arg0,this|"))
    }

    /** T19: clase marcada R8$$REMOVED cuyo método quedó hospedado en otra, o con la clase base viva: se prueban antes de darla por perdida. */
    @Test fun removedClassStillTriesHostedThenBaseFallback() {
        val p = StatePresets.plan(deob(
            "androidx.compose.runtime.SnapshotMutableStateImpl -> R8\$\$REMOVED\$\$CLASS\$\$2:\n" +
                "androidx.compose.runtime.ParcelableSnapshotMutableState -> A.k0:\n" +
                "    0:1:void androidx.compose.runtime.SnapshotMutableStateImpl.setValue(java.lang.Object):136:136 -> setValue\n" +
                "androidx.lifecycle.MutableLiveData -> R8\$\$REMOVED\$\$CLASS\$\$3:\n" +
                "androidx.lifecycle.LiveData -> a.a:\n    void setValue(java.lang.Object) -> j\n    void postValue(java.lang.Object) -> k\n"))
        assertTrue(p.lines.toString(), p.lines.contains("LA/k0;|setValue|(Ljava/lang/Object;)V|state|state.compose|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.contains("La/a;|j|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.contains("La/a;|k|(Ljava/lang/Object;)V|state|state.livedata.post|arg0,this|"))
        // MutableLiveData quitada pero LiveData engancha: nada omitido
        assertTrue(p.skipped.toString(), p.skipped.isEmpty())
    }

    @Test fun baseClassFallbackFindsHostedMethodInMergedClass() {
        // LiveData fusionada en MutableLiveData: postValue de MutableLiveData no existe, pero el de LiveData vive (hospedado) en la clase destino.
        val p = StatePresets.plan(deob(
            "androidx.lifecycle.MutableLiveData -> a.b:\n    1:2:void setValue(java.lang.Object):10:11 -> x\n" +
                "    void androidx.lifecycle.LiveData.postValue(java.lang.Object):286 -> k\n" +
                "androidx.lifecycle.LiveData -> R8\$\$REMOVED\$\$CLASS\$\$1:\n"))
        assertTrue(p.lines.toString(), p.lines.contains("La/b;|k|(Ljava/lang/Object;)V|state|state.livedata.post|arg0,this|"))
    }
}

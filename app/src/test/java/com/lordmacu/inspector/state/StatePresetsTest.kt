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

    @Test fun inlinedMutableLiveDataFallsBackToLiveData() {
        val p = StatePresets.plan(deob(
            "androidx.lifecycle.MutableLiveData -> a.b:\n    1:2:void setValue(java.lang.Object):10:11 -> x\n    1:2:void postValue(java.lang.Object):5 -> x\n" +
                "androidx.lifecycle.LiveData -> a.a:\n    void setValue(java.lang.Object) -> j\n    void postValue(java.lang.Object) -> k\n"))
        assertTrue(p.lines.toString(), p.lines.contains("La/a;|j|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|"))
        assertTrue(p.skipped.single().contains("inlineado por R8"))
    }

    @Test fun allCandidatesAreValidHookLines() {
        for (l in StatePresets.CANDIDATES) assertTrue(l, HookLine.isValid(l))
        assertEquals(setOf("state.flow", "state.livedata", "state.livedata.post", "state.compose"), StatePresets.CANDIDATES.map { it.split('|')[4] }.toSet())
    }

    // Extracto real de la fixture release sin keep: Compose fusionado en ParcelableSnapshotMutableState, LiveData quitada, postValue inlineado.
    private val release = deob(javaClass.getResource("/state-presets-release-mapping.txt")!!.readText())

    @Test fun releaseMergedComposeClassIsFoundByOriginalOwner() {
        val p = StatePresets.plan(release)
        assertTrue(p.lines.toString(), p.lines.contains("LA/k0;|setValue|(Ljava/lang/Object;)V|state|state.compose|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.none { it.startsWith("Landroidx/compose/runtime/SnapshotMutableStateImpl;") })
    }

    @Test fun releaseLiveDataSetValueHostedAndInlinedPostValueSkipped() {
        val p = StatePresets.plan(release)
        assertTrue(p.lines.toString(), p.lines.contains("Landroidx/lifecycle/x;|a|(Ljava/lang/Object;)V|state|state.livedata|arg0,this|"))
        assertTrue(p.lines.toString(), p.lines.none { it.contains("state.livedata.post") })
        assertTrue(p.skipped.toString(), p.skipped.any { it.startsWith("state.livedata.post") })
    }

    @Test fun releaseStateFlowSetValueFoundCompareAndSetOnlyIfKept() {
        val p = StatePresets.plan(release)
        assertTrue(p.lines.toString(), p.lines.contains("Lkotlinx/coroutines/flow/M;|c|(Ljava/lang/Object;)V|state|state.flow|arg0,this|"))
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
        assertTrue(p.skipped.toString(), p.skipped.any { it.startsWith("state.livedata:") && it.contains("quitada por R8") })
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

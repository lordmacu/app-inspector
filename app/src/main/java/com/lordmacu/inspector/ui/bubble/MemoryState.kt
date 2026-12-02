package com.lordmacu.inspector.ui.bubble

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lordmacu.inspector.capture.Capture
import com.lordmacu.inspector.capture.CaptureConfig
import com.lordmacu.inspector.capture.CaptureRow
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.memory.AllocRun
import com.lordmacu.inspector.memory.MemoryException
import com.lordmacu.inspector.memory.MemoryRepo
import com.lordmacu.inspector.memory.RepoMemorySource
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.HistoRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Lo que necesitan las vistas de Memoria: consultas con nombres reales y el resolutor para formatear. */
internal class MemEnv(val repo: MemoryRepo, val source: RepoMemorySource, val names: NameResolver, val mapping: Deobfuscator? = null) {
    /** Clases para autocompletar: las [known] (último histograma) y las del mapping. CPU: llamar fuera del hilo principal. */
    fun suggestClasses(q: String, known: List<String>, limit: Int = 8): List<String> {
        if (q.length < 2) return emptyList()
        val a = known.filter { it.contains(q, ignoreCase = true) && it != q }.take(limit)
        return (a + (mapping?.realClassNames(q, limit) ?: emptyList()).filter { it != q }).distinct().take(limit)
    }
}

/** Un pedido a la vez con su estado observable. */
internal class Slot<T>(scope: CoroutineScope) {
    var state by mutableStateOf<MemState<T>>(MemState.Idle)
    val loader = MemLoader<T>(scope) { state = it }
}

/** Qué mostrar en la subvista Objetos. */
internal sealed interface ObjReq {
    data class Instances(val classSig: String) : ObjReq
    data class Statics(val classSig: String) : ObjReq
    data class Handle(val handle: Long, val label: String) : ObjReq
    data class Obj(val obj: HeapObj, val pauseNs: Long = 0) : ObjReq
}

internal enum class MemSub(val label: String) { CLASES("Clases"), OBJETOS("Objetos"), TEXTO("Texto"), CAPTURAS("Capturas"), ASIGNACIONES("Asignaciones") }

internal class CaptureEditTarget(val old: CaptureConfig?, val cfg: CaptureConfig)

/** Estado de la subvista Capturas (vive con la sesión: cambiar de subvista no lo pierde). */
internal class CapturesState {
    var configs by mutableStateOf<List<CaptureConfig>?>(null)
    var editing by mutableStateOf<CaptureEditTarget?>(null)
    var msg by mutableStateOf<String?>(null)
    var filter by mutableStateOf<String?>(null)
    var query by mutableStateOf("")
    var searchRows by mutableStateOf<List<CaptureRow>?>(null)
    var searching by mutableStateOf(false)
    var detail by mutableStateOf<Capture?>(null)
    var detailBusy by mutableStateOf(false)
    var reindexing by mutableStateOf(false)
    var reindexCancel by mutableStateOf(false)
    val saveLock = Mutex()
}

/**
 * Estado de la pestaña, uno por app y sesión, en [BubbleController]: sobrevive al cambio de pestaña y de subvista y a
 * replegar el panel (histograma, navegación, búsqueda y la grabación de asignaciones no se pierden ni se cancelan).
 */
internal class MemoryUiState(private val scope: CoroutineScope) {
    var sub by mutableStateOf(MemSub.CLASES)
    var objReq by mutableStateOf<ObjReq?>(null)
    val histo = Slot<List<HistoRow>>(scope)
    var rows by mutableStateOf<List<HistoRow>?>(null)
    var prevRows by mutableStateOf<List<HistoRow>?>(null)
    /** Histograma con nombres reales y ordenado: se arma una vez, fuera de Main. */
    var histoItems by mutableStateOf<List<HistoItem>>(emptyList())
    var lastPauseNs by mutableStateOf<Long?>(null)
    var showGrowth by mutableStateOf(false)
    var classQuery by mutableStateOf("")
    var classPage by mutableStateOf(0)
    var pickedClass by mutableStateOf<String?>(null)
    var openName by mutableStateOf("")
    val text = Slot<List<TextHit>>(scope)
    var textOpts by mutableStateOf(TextOptions(""))
    var textLastPauseNs by mutableStateOf<Long?>(null)
    val os = ObjectSession(scope)
    val browser get() = os.browser
    val inst = Slot<List<HeapObj>>(scope)
    val first = Slot<HeapObj>(scope)   // carga inicial de estáticos / handle
    var loadedFor by mutableStateOf<ObjReq?>(null)
    val cap = CapturesState()

    // Asignaciones: la grabación vive aquí (no en la vista), con su cuenta regresiva.
    var allocResult by mutableStateOf<AllocRun?>(null)
    var allocSeconds by mutableStateOf(10)
    var allocEvery by mutableStateOf(64)
    var allocLeft by mutableStateOf<Int?>(null)
    var allocError by mutableStateOf<String?>(null)
    var allocTab by mutableStateOf(0)
    private var allocJob: Job? = null
    private val allocStop = MutableSharedFlow<Unit>(replay = 1)
    val allocRunning get() = allocLeft != null

    fun openObject(req: ObjReq) {
        objReq = req; loadedFor = null; browser.reset(); os.notice = null; os.pauseNs = 0; sub = MemSub.OBJETOS
    }

    fun startAlloc(repo: MemoryRepo) {
        if (allocJob != null) return
        val secs = allocSeconds; val every = allocEvery
        allocError = null; allocResult = null; allocLeft = secs; allocStop.resetReplayCache()
        allocJob = scope.launch {
            val tick = launch { while (true) { delay(1000); allocLeft = allocLeft?.minus(1)?.coerceAtLeast(0) } }
            try {
                val r = repo.alloc(secs, every, allocStop)
                // Ordenar fuera de Main: hasta cientos de clases y sitios.
                allocResult = withContext(Dispatchers.Default) {
                    r.copy(
                        classes = r.classes.sortedByDescending { it.count }.take(MemoryLimits.HISTO_PAGE),
                        sites = r.sites.sortedByDescending { it.count }.take(MemoryLimits.HISTO_PAGE),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MemoryException) {
                allocError = e.message
            } catch (e: Exception) {
                allocError = GENERIC_ERROR
            } finally {
                tick.cancel(); allocLeft = null; allocJob = null
            }
        }
    }

    fun stopAlloc() { allocStop.tryEmit(Unit) }
    fun cancelAlloc() { allocJob?.cancel() }

    /** La sesión terminó o cambió: nada de lo pendiente debe seguir. */
    fun dispose() {
        allocJob?.cancel(); histo.loader.cancel(); text.loader.cancel(); inst.loader.cancel(); first.loader.cancel()
        os.step.loader.cancel(); os.refs.loader.cancel()
    }
}

package com.lordmacu.fixture.estado

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

// R8 elimina o inlinea estas clases si nadie las lee: se conservan (ofuscadas) con las reglas de fixture/proguard-rules.pro. token nace null: el constructor no cuenta como cambio.
class Sesion { @Volatile var token: String? = null; @Volatile var contador: Int = 0 }
object Config {
    @JvmStatic @Volatile var modo: String = ""
    @JvmStatic val flujo = MutableStateFlow("")  // el constructor no cuenta como cambio
    // e2e (I6): la llama `inspector call`; sus escrituras deben verse en Estado con este método como escritor.
    @JvmStatic fun fijar(v: String) { modo = v; flujo.value = v }
}
object Tardia { @JvmStatic @Volatile var valor: Int = 0 }  // solo la carga este escenario

object EstadoScenario {
    // Los contenedores quedan retenidos aqui para que "¿quien lo tiene?" (referrers) tenga un referente real.
    @JvmStatic @Volatile var retenidos: List<Any> = emptyList()

    fun run(n: Int = 10_000, log: (String) -> Unit) {
        val s = Sesion()
        repeat(3) { i -> s.token = "tok-$i"; log("estado token=${s.token}"); Thread.sleep(100) }
        Config.modo = "fx-estado"; repeat(n) { s.contador = it + 1 }; log("estado contador=${s.contador}")
        Tardia.valor = 7; log("estado listo")
    }

    // Contenedores estándar. Debe correr en un hilo propio (no el principal): espera al hilo de postValue.
    fun runContenedores(log: (String) -> Unit) {
        val flow = MutableStateFlow(0)
        flow.value = 1; flow.value = 2; flow.value = 3; flow.update { it + 1 }
        log("estado flow=${flow.value}")
        val nulo = MutableStateFlow<String?>("x"); nulo.value = null  // kotlinx guarda null como su símbolo NULL: así llega a updateState
        log("estado nulo=${nulo.value}")
        val main = Handler(Looper.getMainLooper())
        val lv = MutableLiveData<String>()
        Thread { lv.postValue("lv-1") }.also { it.start(); it.join() }
        // F4: el setValue de postValue ya está en la cola del principal; este runnable va detrás (FIFO), así que lv-2 llega después.
        val done = java.util.concurrent.CountDownLatch(1)
        main.post { lv.value = "lv-2"; done.countDown() }
        done.await()
        log("estado livedata=${lv.value}")
        val st = mutableStateOf(0); st.value = 5
        log("estado compose=${st.value}")
        val ni = mutableIntStateOf(0); ni.intValue = 7  // holder primitivo: su propia clase (SnapshotMutableIntStateImpl)
        log("estado compose int=${ni.intValue}")
        retenidos = listOf(flow, lv, st, ni)
        log("estado retenidos=${retenidos.size}"); log("estado contenedores listo")
    }
}

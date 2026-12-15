package com.lordmacu.inspector.daemon

import com.lordmacu.inspector.agent.AgentClient
import com.lordmacu.inspector.agent.AgentSource
import com.lordmacu.inspector.mapping.Deobfuscator
import com.lordmacu.inspector.mapping.FilterTranslator
import com.lordmacu.inspector.mapping.R8Mapping
import com.lordmacu.inspector.mapping.ScreenHookPlanner
import com.lordmacu.inspector.store.FilterSet
import com.lordmacu.inspector.wire.AgentMessage
import com.lordmacu.inspector.wire.Commands
import com.lordmacu.inspector.wire.InputValue
import com.lordmacu.inspector.wire.Presets
import com.lordmacu.inspector.wire.TextFormat
import com.lordmacu.inspector.wire.DISABLED_PREFIX
import com.lordmacu.inspector.wire.UNAVAILABLE_PREFIX
import com.lordmacu.inspector.wire.WireValue
import kotlin.concurrent.thread
import kotlin.system.exitProcess

object InspectorCtl {
    private const val USAGE =
        "uso: launch <pkg> [--trace] [--main] [--exc 0|1|2] [--include <prefijo>]... [--cfg <archivo>] [--procs <p1,p2>] [--native-tls] [--webview-dbg] [--late] | agents <pkg> | status | stop <pkg> | dump <pid> <segundos> [--include <prefijo>]... [--limits <n>] [--no-trace] [--pretty] [--bytes] [--net] [--headers] [--hooks-file <archivo>] [--mapping <mapping.txt>] | plan <pkg> --mapping <mapping.txt> --out <archivo> | exceptions <pkg> <sesiÃ³n|live> | follow <pkg> <sesiÃ³n|live> <hash> | follow <pkg> <sesiÃ³n|live> --method <Clase.mÃ©todo> --ret\n" +
            "  mem <pid> --steps <archivo>: consultas de memoria directas al agente (una por lÃ­nea: histo top=N | find <firma> max=N [sub] [hash=H] | classes <firma> | open @k [field=i|nombre] [from=n] | refs @k [max=N] | alloc-start every=N ms=M | alloc-stop | methods <firma> [inherited] | call [main] [static] <clase> <mÃ©todo> <firma> [on=@k] [timeout=ms] <args> | sleep <ms>; @k = primer handle de la respuesta del paso k)\n" +
            "  ivs <pid> --steps <archivo>: intervención directa al agente (solo con 'allow intervene' en el cfg; una por línea: rule-return <clase> <método> <firma> <valor> [if=<cond>] [once] | rule-arg <clase> <método> <firma> <n> <valor> [if=<cond>] [once] | rule-clear <id> | net-rule <MÉTODO|*> <patrón> <archivo> [once] | net-rule-clear <id> | bp <clase> <método> <firma> [line=<n>] [timeout=<ms>] [once] [main] [if=<cond>] | bp-clear <id> | wait-park | resume @k|all|<parkId> [into|over|out] | frame @k [depth=<n>] | set-local @k slot=<n> [depth=<n>] <valor> | clear-all | sleep <ms>; <valor> = 99, true, null, \"texto\" (%XX), #handle; @k = parkId que guardó el wait-park del paso k; <archivo> = respuesta HTTP/1.1 completa; reglas (de valores y de red) y puntos se numeran 1, 2, ... por su tipo)\n" +
            "  bp <pkg> set <Clase.método> [--sig s] [--line n] [--once] [--main] [--timeout s] [--if c] | list | clear <id> | resume <parkId|all> [over|into|out] | frame <parkId> <n> | set-local <parkId> <n> <slot> <valor> | wait [--timeout s]; rule <pkg> return <Clase.método> <valor> | arg <Clase.método> <n> <valor> [--sig s] [--if c] [--once] | list | clear <id>; net-rule <pkg> <MÉTODO|%2A> <patrón> [--status n] [--header K:%20V]... [--body t | --body-file <ruta>] [--once] | list | clear <id>; iv <pkg> status | undo-all | log [--session id] [--after seq] [--limit n] | allow on|off (cambiarlo desde la PC se salta el aviso de la burbuja y queda en iv log; el texto va con %XX; necesita «Permitir intervenir» de esa app)\n" +
            "  modules <pkg> | native-read <pkg> <módulo+0xOFF|0xADDR> <len> | native-find <pkg> <patrón-hex|texto-%XX con --text> [--text] [--module <lib.so>] [--max n] [--from 0xADDR] [--to 0xADDR] [--after 0xADDR (= scannedTo previo)] | dex-scan <pkg> [--all] [--from 0xADDR] [--to 0xADDR] [--max n] (dex en memoria por magic + cabecera; --all incluye lo file-backed del sistema; pagina con nextFrom) | native-read ... <len> --b64 (solo {address,length,b64}) | classes <pkg> (--implements <interfaz> | --assignable-to <clase o interfaz> | --declares <método> | --annotated <tipo de anotación (subcadena) o *> (exige --in-app) | --returns <retorno JNI, p. ej. [B>) [--in-app] [--from n] [--max n] | heap-histo <pkg> [--top n] | heap <pkg> <Clase> [--max n] [--sub] | object <pkg> <handle|Clase@hash> [--field i] [--from n] | referrers <pkg> <handle> | alloc <pkg> <seg> [--every n] | statics <pkg> <Clase> [--field i] | heap-text <pkg> <texto-%XX> [--ci] [--hex] [--in s,c,b] [--max n] [--after scannedTo] | capture <pkg> <Clase.método> [--sig <firma-%XX>] [--depth n] [--no-this] [--no-args] [--no-ret] [--rate n] [--off] [--no-stack] | capture <pkg> (--returns <retorno JNI> | --declares <método>) --in-app [--arm] [--from n] [--max n] (por predicado; sin --arm solo lista, y --from/--max pagina esa lista; --arm recorre todo, ignora --from/--max y reemplaza el predicado anterior) | captures <pkg> [--session id|live] [--method m] [--limit n] [--text <t-%XX> [--before id] | --after id] (con --text más nuevas primero, página siguiente = --before <next>; sin texto ascendente, --after <next>) | capture-ops <pkg> [--session id|live] [--method Clase.m[,Clase.m...]] [--after id] [--limit 1..50] [--bytes] (agrupa por instancia init/update/doFinal en una operación) | capture-get <pkg> <id> [--session id|live]: memoria de una app con sesión viva (texto libre codificado %XX; tools/ctl.ps1 lo codifica solo)\n" +
            "  native-hook <pkg> set <módulo> <patrón-hex|0xADDR|+0xOFF|sym:NOMBRE|insn:sha256> [--dump x0:32,x2=>+12:256] [--max-hits n] [--hw] [--all] | list | clear <id|all>: engancha cualquier función nativa de un .so (por patrón de bytes en sus regiones ejecutables, por dirección, por símbolo, o por patrón de instrucciones ARMv8 con insn:sha256 para crypto/sha256.block de Go sin símbolo) y vuelca registros (x0..x30, sp, pc; por defecto x0..x7) + la memoria apuntada (REG:bytes, o REG[+OFF][(->|=>)+OFF..]:bytes hasta 4 saltos: REG+OFF = arrancar en REG+OFF; -> deref de 64 bits, => ref de ART de 32 bits, luego +OFF; x0+0xc10->+0:256 = *(x0+0xc10); máx. 8192 bytes; token ret [solo --hw] = captura-en-retorno: los regs se leen a la entrada y ret es el valor devuelto al salir, p. ej. SSL_read con x0,x1:512,ret); los disparos salen por 'events <pkg> --category nhook'. El módulo puede ser el nombre del .so o una ruta parcial con / (conscrypt/lib64/libcrypto.so) para elegir entre dos con el mismo nombre; --all engancha en TODOS los que casen (una ranura por módulo). SET necesita «Permitir intervenir» de esa app (parchea su código); máx. 8 ganchos a la vez\n" +            "  apps | allow-call <pkg> on|off | trace <pkg> <sesion|live> [--after n] [--limit n] [--since-ms n] [--include p] | events <pkg> <sesion|live> [--category c] [--after n] [--limit n] | net <pkg> <sesion|live> [--url t] [--limit n] | net-get <pkg> <sesion|live> <id> [--max-body n] | net-pin <pkg> <sesion|live> <id> [--off] (fija la petición: no se evicta y net-get la da sin recortar) | net-capture-rule <pkg> <patrón-URL> | list | clear [patrón] (guarda req+resp completos de las URLs que casen) | get <pkg> <objetivo> | methods <pkg> <Clase> [--inherited] | call <pkg> <Clase.metodo> <args-JSON> [--on #n|Clase@hash] [--on-main] [--timeout s] [--sig firma] [--observe (dispara SOLO las capturas armadas dentro de la llamada; nunca breakpoints ni reglas)]: API para la PC (get, call y sus argumentos van en %XX con tools/ctl.ps1). En los argumentos de call, un texto \"#12\" o \"Clase@hash\" es TEXTO para parametros String/Object; para pasar un objeto vivo usa {\"ref\":\"#12\"} o {\"ref\":\"Clase@hash\"}. Nota: el permiso allow-call se lee una vez por pedido (apagarlo a media llamada no la cancela)\n" +
            "  ui-tap <pkg> (--view <viewId> | --id <n>) [--long] | ui-swipe <pkg> (--view v | --id n) --dir up|down|left|right [--frac 0.0-1.0] [--dur ms] | ui-swipe <pkg> --from x,y --to x,y [--dur ms] | ui-input <pkg> [--view v] [--text <%XX>] [--key back|home|recents|notifications|enter]: tocar/deslizar/escribir por accesibilidad (--long = pulsación larga; swipe por nodo+dirección = scroll, el dedo va en --dir; o por coordenadas; necesita «Permitir intervenir»)\n" +
            "  screen <pkg> | ui <pkg> | snapshot <pkg> [--png] | mapping <pkg> <versiÃ³n> <mapping.txt> | sessions <pkg> | taps <pkg> <sesión|live> (toques y cambios de pantalla) | tap <pkg> <sesión|live> <n> (qué corrió tras el toque n) | find-value <pkg> <sesión|live> <texto> [--ci] (dónde salió un valor; las capturas siempre ignoran mayúsculas) | profile <pkg> <sesion|live> [--tid t] [--top n] [--app: solo código de la app (paquete = applicationId; con R8 sin mapping queda vacío), la app va primero] | jank <pkg> <sesion|live> (arbol de llamadas, tiempos y tirones del hilo principal) | anaperf <pkg> (retenciÃ³n de escritura del indexado) | app-launch <pkg> [--trace] [--main] [--native-tls] [--late] [--webview-dbg] [--memcap <mod>] [--procs <p1,p2>] (--procs: graba también esos procesos hijo, una sesión por proceso; --main: incluir el hilo principal/UI en la traza; por defecto no, evita ANR; --late: adjunta al proceso vivo sin relanzar, auto en apps con anti-tamper) | app-reconnect <pkg> <pid> (reconecta a un agente ya inyectado sin relanzar): consultas al Inspector (@inspector.app; necesita su servicio de accesibilidad activo)\n" +
            "  summary <pkg> <sesión|live> | trace-set <pkg> (--on | --off | --include <p1,p2> | --exclude <p1,p2>)... | methods-live <pkg> [--after n] [--limit n] | state-value <pkg> <sesión|live> <seq> [--offset n] [--limit n] | prefs <pkg> [<archivo>] | read-file <pkg> <ruta-%XX> [--offset n] [--len n] [--enc text|hex|base64] | sqlite <pkg> <db-%XX> <consulta-%XX> [--max n] | read <pkg> <handle> [--offset n] [--len n] [--enc text|hex|base64] (solo lectura; tools/ctl.ps1 codifica %XX las rutas y el SQL)\n" +
            "  --cfg: archivo de arranque (líneas 'hook <línea>', 'inc <p>', 'exc <p>'; lo escribe 'plan'); --hooks-file: una línea de la gramática de ganchos por renglón, van con HOOKS_ADD; " +
            "--mapping: planea los ganchos de androidx (Fragment, Navigation) con el mapping.txt de R8, traduce los --include y desofusca las clases\n" +
            "  --net: red decodificada (HTTP, WebSocket...) en una línea por intercambio; --headers (implica --net): además las " +
            "cabeceras completas de cada intercambio, '    > nombre: valor' del pedido y '    < nombre: valor' de la respuesta"

    @JvmStatic
    fun main(args: Array<String>) {
        when (args.firstOrNull()) {
            "launch" -> if (args.size >= 2) launch(args) else usage()
            "stop" -> if (args.size == 2) DaemonClient().stop(args[1]).onSuccess { println("ok") }.onFailure { println(it.message); exitProcess(1) } else usage()
            "status" -> if (args.size == 1) DaemonClient().status().onSuccess { println("ok $it") }.onFailure { println(it.message); exitProcess(1) } else usage()
            "agents" -> if (args.size == 2) DaemonClient().agents(args[1]).onSuccess { println("ok $it") }.onFailure { println(it.message); exitProcess(1) } else usage()
            "dump" -> if (args.size >= 3) dump(args) else usage()
            "mem" -> if (args.size == 4 && args[2] == "--steps") mem(args[1], args[3]) else usage()
            "ivs" -> if (args.size == 4 && args[2] == "--steps") ivs(args[1], args[3]) else usage()
            "plan" -> if (args.size >= 2) plan(args) else usage()
            "screen" -> if (args.size == 2) query("screen ${args[1]}") else usage()
            "exceptions" -> if (args.size == 3) query("exceptions ${args[1]} ${args[2]}") else usage()
            "follow" -> if (args.size == 4 || (args.size == 6 && args[3] == "--method" && args[5] == "--ret")) query(args.joinToString(" "), 120_000) else usage()
            "find-value" -> if (args.size == 4 || (args.size == 5 && args[4] == "--ci")) query(args.joinToString(" "), 120_000) else usage()
            "profile", "jank" -> if (args.size >= 3) query(args.joinToString(" "), 120_000) else usage()
            "state", "state-history", "state-search" -> if (args.size >= 3) query(args.joinToString(" "), 120_000) else usage()
            // Resumen de sesión, valor completo de un cambio de estado, conmutar/ver la traza y métodos vistos: la validación la hace el servidor.
            "summary", "state-value" -> if (args.size >= 3) query(args.joinToString(" "), 120_000) else usage()
            "trace-set", "methods-live" -> if (args.size >= 2) query(args.joinToString(" ")) else usage()
            // Solo lectura del data dir de la app (prefs, read-file, sqlite) y trozo de un handle (read); rutas y SQL llegan %XX de tools/ctl.ps1.
            "prefs", "read-file", "sqlite", "read" -> if (args.size >= 2) query(args.joinToString(" "), 60_000) else usage()
            "taps" -> if (args.size == 3) query(args.joinToString(" "), 120_000) else usage()
            "tap" -> if (args.size == 4) query(args.joinToString(" "), 120_000) else usage()
            "ui" -> if (args.size == 2) query("ui ${args[1]}") else usage()
            // Toque e inyección de texto por accesibilidad (la validación fina la hace el servidor); el --text llega %XX. Necesitan «Permitir intervenir».
            "ui-tap", "ui-swipe", "ui-input" -> if (args.size >= 2) query(args.joinToString(" "), 15_000) else usage()
            "app-launch" -> {
                val line = appLaunchLine(args) ?: usage()
                query(line, 120_000)
            }
            "app-reconnect" -> if (args.size == 3) query("reconnect ${args[1]} ${args[2]}", 120_000) else usage()
            "snapshot" -> if (args.size == 2 || (args.size == 3 && args[2] == "--png")) snapshot(args[1], args.size == 3) else usage()
            "mapping" -> if (args.size == 4) mappingPut(args[1], args[2], args[3]) else usage()
            "sessions" -> if (args.size == 2) query("sessions ${args[1]}") else usage()
            "anaperf" -> if (args.size == 2) query("anaperf ${args[1]}") else usage()
            // Memoria: la validación fina (opciones, rangos) la hace el servidor. Un comando ocupa una conexión hasta 60 s; alloc, además su ventana.
            "modules", "native-read", "native-find", "native-hwbp", "native-hwbp-watch", "native-hwbp-poll", "native-hwbp-stop", "native-hwbp-resume", "pcap", "pdump", "dex-scan", "class-dump", "classes", "heap-histo", "heap", "object", "referrers", "pin", "unpin", "statics", "heap-text", "capture", "captures", "capture-ops", "capture-get" ->
                if (args.size >= 2) query(args.joinToString(" "), 90_000) else usage()
            // Ganchos nativos (inline-hook): set engancha por patrón/dirección, list y clear gestionan las ranuras. SET necesita «Permitir intervenir».
            "native-hook" -> if (args.size >= 3) {
                val line = try { nativeHookLine(args.toList()) } catch (e: IllegalArgumentException) { println("err ${e.message}"); exitProcess(1) }
                query(line, 90_000)
            } else usage()
            // API para la PC (fase 9): apps, allow-call, trace, events, net, net-get, get, methods, call. La validación la hace el servidor.
            "apps" -> if (args.size == 1) query("apps") else usage()
            "allow-call" -> if (args.size == 3) query(args.joinToString(" ")) else usage()
            "trace", "events", "net", "net-get", "methods" -> if (args.size >= 3) query(args.joinToString(" "), 120_000) else usage()
            // Retención de red: fijar una petición o una regla de captura por patrón de URL (el patrón llega %XX de tools/ctl.ps1).
            "net-pin" -> if (args.size >= 4) query(args.joinToString(" ")) else usage()
            "net-capture-rule" -> if (args.size >= 3) query(args.joinToString(" ")) else usage()
            // get/call: el texto libre (objetivo, argumentos JSON, --on, --sig) llega codificado %XX desde tools/ctl.ps1; aquí se
            // decodifica y se pone entre comillas para el socket.
            "get" -> if (args.size == 3) query(apiLine(args), 120_000) else usage()
            "call" -> if (args.size >= 3) query(apiLine(args), 180_000) else usage()
            // Intervenir: la validación la hace el servidor; `bp wait` puede esperar hasta 60 s.
            "bp", "rule", "iv" -> if (args.size >= 3) query(args.joinToString(" "), 75_000) else usage()
            "net-rule" -> if (args.size >= 3) netRule(args.drop(1)) else usage()
            "alloc" -> if (args.size >= 3) query(args.joinToString(" "), 90_000 + (args[2].toIntOrNull()?.coerceIn(1, 60) ?: 60) * 1000) else usage()
            else -> usage()
        }
    }

    /**
     * `app-launch <pkg> [--trace] [--main] [--native-tls] [--late] [--webview-dbg] [--memcap <mod>] [--procs <p1,p2>]` →
     * línea `launch` del socket (la ruta que graba); null = uso inválido. El servidor valida los nombres de `--procs`.
     */
    internal fun appLaunchLine(args: Array<String>): String? {
        if (args.size < 2) return null
        val flags = args.drop(2)
        fun valueOf(name: String): String? {                                 // --x <valor>: un valor que empiece por -- no se come el flag
            val i = flags.indexOf(name)
            return if (i < 0) "" else flags.getOrNull(i + 1)?.takeIf { it.isNotEmpty() && !it.startsWith("--") }
        }
        val memCap = valueOf("--memcap") ?: return null
        val procs = valueOf("--procs") ?: return null
        if (!AgentOptions.validMemCap(memCap)) return null
        val valued = setOf("--memcap", "--procs")
        val rest = flags.filterIndexed { i, t -> t !in valued && (i == 0 || flags[i - 1] !in valued) }
        if (!rest.all { it == "--trace" || it == "--main" || it == "--native-tls" || it == "--late" || it == "--webview-dbg" }) return null
        return "launch ${args[1]} ${if ("--trace" in rest) 1 else 0} ${if ("--main" in rest) 1 else 0}" +
            (if ("--native-tls" in rest) " nativetls=1" else "") + (if (memCap.isNotEmpty()) " memcap=$memCap" else "") +
            (if ("--late" in rest) " late=1" else "") + (if (procs.isNotEmpty()) " procs=$procs" else "") +
            (if ("--webview-dbg" in rest) " webviewdbg=1" else "")
    }

    /** Línea de `native-hook`: el valor de `--dump` llega %XX desde ctl.ps1 (`->` sería una redirección en el sh) y se decodifica aquí. */
    internal fun nativeHookLine(a: List<String>): String =
        a.mapIndexed { i, t ->
            if (i > 0 && a[i - 1] == "--dump") pctDecode(t).also {
                // tras decodificar debe seguir la gramática del dump: un %20 o %0A añadiría argumentos o cortaría la línea
                require(com.lordmacu.inspector.query.QueryProtocol.DUMP_SPEC.matches(it)) { "el valor de --dump no es válido (usa x0:32,x0+0xc10->+0:256,x2=>+12:16)" }
            } else t
        }.joinToString(" ")

    /** `%XX` (UTF-8) a texto; sin `%` queda igual. */
    internal fun pctDecode(s: String): String {
        if ('%' !in s) return s
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val hex = if (s[i] == '%' && i + 3 <= s.length) s.substring(i + 1, i + 3).takeIf { t -> t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } } else null
            if (hex != null) { out.write(hex.toInt(16)); i += 3 }
            else {
                val cp = s.codePointAt(i)
                out.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)); i += Character.charCount(cp)
            }
        }
        return out.toString(Charsets.UTF_8)
    }

    /** Un argumento de la linea del socket: tal cual si es simple, o entre comillas con escapes de comilla y barra (igual que `quoteArg` del CLI de Node). */
    internal fun quoteArg(s: String): String {
        if (s.isNotEmpty() && s.none { it == ' ' || it == '"' || it == '\\' }) return s
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    /** Línea del socket de `get`/`call`: los argumentos (menos la orden y la app) se decodifican y se citan. */
    internal fun apiLine(a: Array<String>): String =
        a.mapIndexed { i, t ->
            if (i < 2) t else pctDecode(t).also { d ->
                // %0A / %0D cortarían la línea del socket: se rechazan los caracteres de control
                if (d.any { it < ' ' || it.code == 127 }) { println("err el argumento ${i + 1} lleva caracteres de control"); exitProcess(1) }
            }.let(::quoteArg)
        }.joinToString(" ")

    /** El agente no cumplió el protocolo de `dump` (p. ej. nunca mandó HELLO). */
    class DumpException(message: String) : RuntimeException(message)

    internal const val HELLO_TIMEOUT_MS = 10_000L

    /**
     * Cuerpo de `dump`: espera el HELLO (acotado por [helloTimeoutMs]; si no llega se cierra la fuente y se lanza
     * [DumpException]), manda filtros/límites/start y imprime durante [durationMs] por [out].
     */
    internal fun runDump(
        source: AgentSource, durationMs: Long, helloTimeoutMs: Long,
        include: List<String>, limits: Int?, out: (String) -> Unit,
        trace: Boolean = true, pretty: Boolean = false, bytes: Boolean = false, net: Boolean = false,
        headers: Boolean = false,
        hooks: List<String>? = null,
        classNames: (String) -> String = { it },
        filters: FilterSet? = null,
    ) {
        val gotFirst = java.util.concurrent.atomic.AtomicBoolean(false)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        // El temporizador arranca ANTES de esperar el HELLO: un agente mudo no puede colgar el comando.
        thread(isDaemon = true) {
            try { Thread.sleep(helloTimeoutMs) } catch (_: InterruptedException) { return@thread }
            if (!gotFirst.get()) { timedOut.set(true); source.close() }
        }
        thread(isDaemon = true) { Thread.sleep(durationMs); source.close() }
        // HELLO primero: CMD_LIMITS de 8 bytes tumbaría la conexión de un agente v1 (espera 4).
        val msgs = source.messages().iterator()
        val first = try { if (msgs.hasNext()) msgs.next() else null } catch (_: java.io.IOException) { null }
        gotFirst.set(true)
        if (first == null) {
            source.close()
            throw DumpException(
                if (timedOut.get()) "el agente no respondió (sin HELLO) en ${helloTimeoutMs / 1000.0} s; " +
                    "el agente atiende a un solo cliente: si la burbuja del Inspector está conectada a esta app, ciérrala o detén la sesión"
                else "el agente cerró la conexión antes de enviar HELLO",
            )
        }
        val agentVersion = (first as? AgentMessage.Hello)?.version ?: 1
        if (agentVersion > AgentMessage.PROTOCOL_VERSION) {
            source.close()
            throw DumpException(
                "el agente habla el protocolo v$agentVersion y este InspectorCtl solo entiende hasta v${AgentMessage.PROTOCOL_VERSION}: " +
                    "instala la misma versión del Inspector que la del agente",
            )
        }
        val f = filters ?: FilterSet(include, if (include.isEmpty()) Presets.APP_EXCLUDE else emptyList())
        source.send(Commands.filters(f.include, f.exclude))
        var hookReqs = 0
        if (!hooks.isNullOrEmpty()) {
            if (agentVersion >= 3) {
                val batches = hookBatches(hooks, out)
                if (batches.size > 1) out("[aviso] ${hooks.size} ganchos: van en ${batches.size} HOOKS_ADD (tope por comando: $HOOKS_MAX_LINES líneas y 64 KiB)")
                for (b in batches) source.send(Commands.hooksAdd(++hookReqs, b))
            } else out("[hooks] agente v$agentVersion: sin HOOKS_ADD")
        }
        limits?.let { source.send(limitsFor(agentVersion, it)) }
        if (trace) source.send(Commands.start())
        val defs = HashMap<Long, AgentMessage.MethodDef>()
        val hookDefs = HashMap<Int, AgentMessage.HookDef>()
        val warnedUnavailable = HashSet<Int>()
        val threads = HashMap<Int, String>()
        val netDump = if (net) com.lordmacu.inspector.net.NetDump(headers = headers) else null
        var lastDropped: AgentMessage.Dropped? = null
        fun show(m: AgentMessage) {
            when (m) {
                is AgentMessage.MethodDef -> defs[m.key] = m
                is AgentMessage.ThreadName -> threads[m.tid] = m.name
                is AgentMessage.HookDef -> {
                    hookDefs[m.hookId] = m
                    if (!pretty && !net) out("HOOK_DEF ${m.hookId} [${m.category}] ${m.name}")
                    else if (m.name.startsWith(UNAVAILABLE_PREFIX) && warnedUnavailable.add(m.hookId)) {
                        out("[aviso] gancho no disponible: ${m.name.removePrefix(UNAVAILABLE_PREFIX)}")
                    } else if (m.name.startsWith(DISABLED_PREFIX) && warnedUnavailable.add(m.hookId)) {
                        out("[info] gancho desactivado por opción: ${m.name.removePrefix(DISABLED_PREFIX)}")
                    }
                }
                is AgentMessage.Dropped -> if (net) lastDropped = m else if (bytes) out("DROPPED total=${m.total} trace=${m.trace} hooks=${m.hooks}")
                // estados: 0 instalado, 1 pendiente (clase sin cargar), 2 no disponible, 3 línea inválida
                is AgentMessage.HooksResult -> if (m.reqId in 1..hookReqs) {
                    out(
                        "[hooks] req=${m.reqId} " + if (m.status == 0) "estados=" + m.results.joinToString(",") { it.state.toString() }
                        else "rechazado status=${m.status}" + if (m.status == 1) " (más de 64 líneas)" else " (el agente no admite ganchos)",
                    )
                    // pendiente = la clase aún no se cargó (o R8 la renombró y falta el mapping): puede no disparar nunca
                    m.results.filter { it.state == 1 }.map { it.hookId }.distinct().forEach {
                        out("[aviso] gancho pendiente: ${hookDefs[it]?.name ?: "#$it"}")
                    }
                }
                else -> {}
            }
            if (netDump != null && m is AgentMessage.Hook) { netDump.hook(m, hookDefs).forEach(out); return }
            val line = when {
                // capturas (fase 5): la copia decodificada, en ambos formatos
                m is AgentMessage.Hook && hookDefs[m.hookId]?.category == "capture" -> TextFormat.captureLine(m, hookDefs[m.hookId], classNames)
                m is AgentMessage.Hook && pretty -> TextFormat.hookLine(m, hookDefs, classNames)
                // Formato estable que parsean tools/e2e-*.ps1: HOOK <-|-> nombre [hilo] obj=<hex> v1, v2
                m is AgentMessage.Hook -> TextFormat.escape(
                    "HOOK " + (if (m.phase == 0) "->" else "<-") + " " + (hookDefs[m.hookId]?.name ?: "#${m.hookId}") +
                        " [" + (threads[m.tid] ?: m.tid.toString()) + "] obj=" + java.lang.Long.toHexString(m.objId) + " " +
                        m.values.joinToString(", ") { if (bytes && it is WireValue.Bytes) fullBytes(it) else TextFormat.value(it, classNames) },
                )
                else -> TextFormat.line(m, defs)
            }
            line?.let(out)
        }
        try {
            show(first)
            for (m in msgs) show(m)
        } catch (_: java.io.IOException) { // cierre por tiempo agotado
        }
        netDump?.finish()?.forEach(out)
        lastDropped?.takeIf { it.total > 0 }?.let {
            // TODO(protocolo v3): contador de descartes solo de red (el agente ya tiene gNetDropped).
            out("[aviso] el agente descartó ${it.total} eventos (ganchos: ${it.hooks}, traza: ${it.trace}); los de ganchos incluyen los topes por segundo de logs, SQL, prefs y excepciones, así que no implican que falte tráfico de red")
        }
        source.close()
    }

    internal const val MEM_STEP_TIMEOUT_MS = 60_000L

    /** Un paso de `mem --steps` ya parseado: el comando (con `reqId` = número de paso) o una espera. */
    internal sealed interface MemStep {
        class Send(
            val frame: (handles: Map<Int, Long>, lastObj: Map<Long, AgentMessage.HeapObject>) -> ByteArray,
            val terminal: (AgentMessage.Reply) -> Boolean,
        ) : MemStep
        data class Sleep(val ms: Long) : MemStep
    }

    /** Parsea la línea del paso [k] (1 = primero). Lanza IllegalArgumentException con el motivo en español. */
    internal fun parseMemStep(k: Int, line: String): MemStep {
        // `text "<patrón>" [ci] [hex] [in=s,c,b] [max=N]`: el patrón entre comillas puede llevar espacios y `=`; se saca antes de partir.
        var textPattern: String? = null
        var rest = line.trim()
        if (rest.startsWith("text ")) {
            val m = Regex("^text\\s+\"([^\"]*)\"(.*)$").matchEntire(rest)
                ?: Regex("^text\\s+(\\S+)(.*)$").matchEntire(rest) ?: throw IllegalArgumentException("text \"<patrón>\" [ci] [hex] [in=s,c,b] [max=N]")
            textPattern = m.groupValues[1]
            rest = "text" + m.groupValues[2]
        }
        val t = rest.split(Regex("\\s+"))
        val opts = t.drop(1).filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        fun int(name: String, def: Int? = null): Int =
            opts[name]?.let { it.toIntOrNull() ?: throw IllegalArgumentException("$name no es un número: $it") } ?: def
                ?: throw IllegalArgumentException("falta $name=")
        fun ref(): Int = t.getOrNull(1)?.takeIf { it.startsWith("@") }?.drop(1)?.toIntOrNull()
            ?: throw IllegalArgumentException("se esperaba @k (número de paso)")
        fun handleOf(h: Map<Int, Long>, r: Int) = h[r] ?: throw IllegalArgumentException("el paso $r no devolvió ningún handle")
        val status: (AgentMessage.Reply) -> Boolean = { it is AgentMessage.ReplyStatus }
        return when (t[0]) {
            "histo" -> MemStep.Send({ _, _ -> Commands.heapHisto(k, int("top", 300)) }) { it is AgentMessage.HeapHistoResult || it is AgentMessage.ReplyStatus }
            "find" -> {
                val sig = t.getOrNull(1)?.takeIf { '=' !in it } ?: throw IllegalArgumentException("falta la firma")
                val hash = opts["hash"]?.let { h ->
                    (if (h.startsWith("0x")) h.drop(2).toLongOrNull(16) else h.toLongOrNull())?.toInt()
                        ?: throw IllegalArgumentException("hash inválido: $h")
                }
                val max = int("max", 200)
                val sub = "sub" in t
                MemStep.Send({ _, _ -> Commands.heapFind(k, sig, max, sub, hash) }, status)
            }
            "text" -> {
                val hex = "hex" in t
                val pattern = textPattern ?: throw IllegalArgumentException("falta el patrón")
                val bytes = if (hex) {
                    val h = pattern.filter { !it.isWhitespace() }
                    if (h.isEmpty() || h.length % 2 != 0 || !h.all { it in "0123456789abcdefABCDEF" }) throw IllegalArgumentException("hex inválido: $pattern")
                    ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
                } else pattern.toByteArray(Charsets.UTF_8)
                if (bytes.isEmpty() || bytes.size > 256) throw IllegalArgumentException("el patrón debe tener 1 a 256 bytes")
                val where = (opts["in"] ?: "s,c,b").split(',').fold(0) { acc, p ->
                    acc or when (p.trim()) {
                        "s" -> 1; "c" -> 2; "b" -> 4
                        else -> throw IllegalArgumentException("in= solo admite s, c y b: $p")
                    }
                }
                val mode = if (hex) 2 else if ("ci" in t) 1 else 0
                val max = int("max", 100)
                MemStep.Send({ _, _ -> Commands.heapFindText(k, bytes, where, mode, max) }, status)
            }
            "classes" -> {
                val sig = t.getOrNull(1) ?: throw IllegalArgumentException("falta la firma")
                MemStep.Send({ _, _ -> Commands.heapFindClasses(k, sig) }, status)
            }
            "open" -> {
                val r = ref()
                val field = opts["field"]
                val from = int("from", 0)
                MemStep.Send({ h, last ->
                    val handle = handleOf(h, r)
                    // Un nombre se resuelve con el último HEAP_OBJECT de ese handle (también en vistas de estáticos).
                    val index = field?.let { f ->
                        f.toIntOrNull() ?: last[handle]?.let { o -> o.fields.indexOfFirst { it.name == f }.takeIf { it >= 0 }?.plus(o.from) }
                            ?: throw IllegalArgumentException("el objeto #$handle no tiene el campo $f")
                    }
                    Commands.objOpen(k, handle, index, from)
                }, status)
            }
            "refs" -> {
                val r = ref()
                val max = int("max", 100)
                // OBJ_REFERRERS: HEAP_REFS y después siempre REPLY_STATUS (con la pausa)
                MemStep.Send({ h, _ -> Commands.objReferrers(k, handleOf(h, r), max) }, status)
            }
            "alloc-start" -> {
                val every = int("every", 64)
                val ms = int("ms", 10_000)
                MemStep.Send({ _, _ -> Commands.allocStart(k, every, ms) }, status)
            }
            // `pin @k` fija el handle del paso k (el GC no lo recolecta); `unpin @k|all` lo suelta.
            "pin" -> { val r = ref(); MemStep.Send({ h, _ -> Commands.pin(k, 1, handleOf(h, r)) }, status) }
            "unpin" -> if (t.getOrNull(1) == "all") MemStep.Send({ _, _ -> Commands.pin(k, 3, 0) }, status)
                else { val r = ref(); MemStep.Send({ h, _ -> Commands.pin(k, 2, handleOf(h, r)) }, status) }
            "alloc-stop" -> MemStep.Send({ _, _ -> Commands.allocStop(k) }, status)
            // CLASS_METHODS (fase 9): `methods <firma> [inherited]`.
            "methods" -> {
                val sig = t.getOrNull(1)?.takeIf { it != "inherited" } ?: throw IllegalArgumentException("falta la firma de la clase")
                val inherited = "inherited" in t.drop(2)
                MemStep.Send({ _, _ -> Commands.classMethods(k, sig, inherited) }) { it is AgentMessage.Methods }
            }
            // CALL (fase 9): `call [main] [static] <clase> <método> <firma> [on=@k] [timeout=ms] <args…>`; los args se
            // interpretan según los tipos de la firma (p. ej. (JJ)J → longs).
            "call" -> parseCall(k, t)
            "sleep" -> MemStep.Sleep(t.getOrNull(1)?.toLongOrNull() ?: throw IllegalArgumentException("sleep <ms>"))
            else -> throw IllegalArgumentException("paso desconocido: ${t[0]}")
        }
    }

    /** Descriptores de cada parámetro de una firma `(...)R` (p. ej. `(ILjava/lang/String;)V` → `["I", "Ljava/lang/String;"]`). */
    internal fun paramDescriptors(sig: String): List<String> {
        val open = sig.indexOf('('); val close = sig.indexOf(')')
        if (open < 0 || close < 0 || close < open) return emptyList()
        val out = ArrayList<String>()
        var i = open + 1
        while (i < close) {
            val start = i
            while (i < close && sig[i] == '[') i++
            i = if (i < close && sig[i] == 'L') (sig.indexOf(';', i).let { if (it in 0 until close) it + 1 else close })
                else i + 1
            out += sig.substring(start, i)
        }
        return out
    }

    /** Un argumento textual de `call` convertido al [InputValue] que pide su descriptor de parámetro. */
    private fun parseArg(desc: String, token: String, handles: Map<Int, Long>): InputValue = when (desc.firstOrNull()) {
        'I' -> InputValue.I(token.toInt())
        'J' -> InputValue.J(token.toLong())
        'Z' -> InputValue.Z(token == "true" || token == "1")
        'B' -> InputValue.B(token.toByte())
        'S' -> InputValue.S(token.toShort())
        'C' -> InputValue.C(token.firstOrNull() ?: throw IllegalArgumentException("char vacío"))
        'F' -> InputValue.F(token.toFloat())
        'D' -> InputValue.D(token.toDouble())
        'L', '[' ->
            if (token == "null") InputValue.Null
            else if (desc == "Ljava/lang/String;") InputValue.Str(token)
            else if (token.startsWith("@")) InputValue.Handle(handles[token.drop(1).toIntOrNull() ?: throw IllegalArgumentException("@k inválido: $token")]
                ?: throw IllegalArgumentException("el paso ${token.drop(1)} no devolvió handle"))
            else throw IllegalArgumentException("para $desc usa null o @k (handle): $token")
        else -> throw IllegalArgumentException("descriptor de parámetro no soportado: $desc")
    }

    private fun parseCall(k: Int, t: List<String>): MemStep {
        var i = 1
        var onMain = false; var static = false
        while (t.getOrNull(i) == "main" || t.getOrNull(i) == "static") { if (t[i] == "main") onMain = true else static = true; i++ }
        val clazz = t.getOrNull(i++) ?: throw IllegalArgumentException("falta la clase")
        val method = t.getOrNull(i++) ?: throw IllegalArgumentException("falta el método")
        val sig = t.getOrNull(i++) ?: throw IllegalArgumentException("falta la firma")
        val rest = t.drop(i)
        val onRef = rest.firstOrNull { it.startsWith("on=") }?.removePrefix("on=")?.removePrefix("@")?.toIntOrNull()
        val timeout = rest.firstOrNull { it.startsWith("timeout=") }?.removePrefix("timeout=")?.toIntOrNull() ?: 0
        val pin = "pin=1" in rest
        val argTokens = rest.filterNot { it.startsWith("on=") || it.startsWith("timeout=") || it == "pin=1" }
        val params = paramDescriptors(sig)
        if (argTokens.size != params.size) throw IllegalArgumentException("la firma pide ${params.size} argumento(s) y se dieron ${argTokens.size}")
        return MemStep.Send({ h, _ ->
            val handle = onRef?.let { h[it] ?: throw IllegalArgumentException("el paso $it no devolvió handle") } ?: 0L
            val args = params.mapIndexed { idx, d -> parseArg(d, argTokens[idx], h) }
            Commands.call(k, onMain, static, clazz, method, sig, handle, timeout, args, pin = pin)
        }) { it is AgentMessage.CallResult }
    }

    private val CALL_STATUS = mapOf(
        0 to "ok", 1 to "ocupado", 3 to "no existe", 6 to "argumento inválido", 8 to "tipo incompatible",
        9 to "no permitido", 10 to "ambigua", 11 to "lanzó", 12 to "venció el tiempo",
    )
    private val METHODS_STATUS = mapOf(0 to "ok", 3 to "no existe", 5 to "truncado", 10 to "ambigua")

    /** Valor devuelto por CALL con una etiqueta de tipo (`INT 5`, `LONG 5`, `"main"`, `OBJ ...`). */
    private fun callValue(v: WireValue): String = when (v) {
        is WireValue.Void -> "void"
        is WireValue.Null -> "null"
        is WireValue.IntV -> "INT ${v.v}"
        is WireValue.LongV -> "LONG ${v.v}"
        is WireValue.FloatV -> "FLOAT ${v.v}"
        is WireValue.DoubleV -> "DOUBLE ${v.v}"
        is WireValue.BoolV -> "BOOL ${v.v}"
        is WireValue.CharV -> "CHAR '${v.v}'"
        is WireValue.Str -> "\"${v.text}\"" + if (v.truncated) "…" else ""
        is WireValue.Obj -> "OBJ ${v.classSig}@${Integer.toHexString(v.hash)}"
        is WireValue.Arr -> "ARR ${v.classSig}[${v.length}]@${Integer.toHexString(v.hash)}"
        else -> TextFormat.value(v)
    }

    private val MEM_STATUS = mapOf(
        0 to "ok", 1 to "ocupado", 2 to "no soportado", 3 to "no existe", 4 to "error de JVMTI", 5 to "truncado", 6 to "argumento inválido",
    )

    /** Valor de un campo en `mem`: objetos y arreglos con su firma completa (`Lcom/x/Entrada;@1a2b`). */
    private fun memValue(v: WireValue): String = when (v) {
        is WireValue.Obj -> v.classSig + "@" + Integer.toHexString(v.hash)
        is WireValue.Arr -> v.classSig + "[" + v.length + "]@" + Integer.toHexString(v.hash)
        is WireValue.Boxed -> memValue(v.value)
        else -> TextFormat.value(v)
    }

    private fun memFields(fields: List<com.lordmacu.inspector.wire.HeapField>) = fields.joinToString("") { " ${it.name}=${memValue(it.value)}" }

    /** Texto de una respuesta de memoria (las líneas `[mem] …` que afirman los tools/e2e-*.ps1). */
    internal fun memLines(m: AgentMessage): List<String> = when (m) {
        is AgentMessage.ReplyStatus ->
            listOf("[mem] status ${m.status} ${MEM_STATUS[m.status] ?: "?"} count=${m.count} pausa=${ms(m.pauseNs)} ms req=${m.reqId} ${m.message}")
        is AgentMessage.HeapHistoResult ->
            listOf("[mem] histo pausa=${ms(m.pauseNs)} ms objetos=${m.objects} bytes=${m.bytes} clases=${m.rows.size}") +
                m.rows.map { "[mem]   ${it.classSig} objetos=${it.count} bytes=${it.bytes}" }
        is AgentMessage.HeapObject -> listOf(
            when {
                // size = bits de GetClassStatus; 4 = JVMTI_CLASS_STATUS_INITIALIZED
                m.statics && (m.size and 4L) == 0L -> "[mem] estáticos ${m.classSig} sin inicializar"
                m.statics -> "[mem] estáticos ${m.classSig}" + memFields(m.fields)
                m.arrayLen != null -> "[mem] obj #${m.handle} ${m.classSig} largo=${m.arrayLen} desde=${m.from}" + memFields(m.fields)
                else -> "[mem] obj #${m.handle} ${m.classSig}" + memFields(m.fields)
            },
        )
        is AgentMessage.HeapRefs -> listOf("[mem] refs status=${m.status} n=${m.refs.size}") +
            m.refs.map { "[mem]   ref tipo=${it.kind} #${it.handle} ${it.classSig}@${Integer.toHexString(it.hash)} vía=${it.via}" }
        is AgentMessage.AllocStats ->
            listOf("[mem] alloc status=${m.status} ms=${ms(m.durationNs)} cadaN=${m.sampleEvery} total=${m.totalCount} bytes=${m.totalBytes} muestreados=${m.sampled} perdidos=${m.lost}") +
                m.classes.map { "[mem]   ${it.classSig} objetos=${it.count} bytes=${it.bytes}" } +
                m.sites.map { s -> "[mem]   sitio ${s.classSig} objetos=${s.count} bytes=${s.bytes} en " + s.frames.joinToString(" < ") { "${it.cls}.${it.method}:${it.line}@${it.pc}" } }
        is AgentMessage.AgentCaps -> listOf("[mem] caps ${m.bits}")
        // API (fase 9): METHODS, CALL_RESULT e IV_EVENT (tipo 7 = una llamada hecha/vencida).
        is AgentMessage.Methods ->
            listOf("[methods] status ${m.status} ${METHODS_STATUS[m.status] ?: "?"} n=${m.methods.size} req=${m.reqId}") +
                m.methods.map { "[methods]   ${it.cls} ${it.name} ${it.sig} mods=0x${Integer.toHexString(it.modifiers)}" }
        is AgentMessage.CallResult -> listOf(
            "[call] status ${m.status} ${CALL_STATUS[m.status] ?: "?"} req=${m.reqId} ms=${ms(m.durationNs)} handle=${m.handle} " +
                callValue(m.value) + (if (m.excClass.isNotEmpty() || m.excMessage.isNotEmpty()) " ${m.excClass} ${m.excMessage}" else ""),
        )
        is AgentMessage.IvEvent -> listOf("[iv] evento ${m.kind} ${m.detail}")
        else -> emptyList()
    }.map(TextFormat::escape)

    private fun ms(ns: Long) = String.format(java.util.Locale.ROOT, "%.1f", ns / 1e6)

    /**
     * Cuerpo de `mem --steps`: una sola conexión; manda cada paso con `reqId` = su número y espera su respuesta final
     * (≤ [stepTimeoutMs]) imprimiendo lo que llega. false si algún paso no se pudo mandar o no tuvo respuesta.
     */
    internal fun runMem(
        source: AgentSource, steps: List<String>, out: (String) -> Unit,
        helloTimeoutMs: Long = HELLO_TIMEOUT_MS, stepTimeoutMs: Long = MEM_STEP_TIMEOUT_MS,
    ): Boolean {
        val q = java.util.concurrent.LinkedBlockingQueue<Any>()
        val end = Any()
        thread(isDaemon = true) {
            try { for (m in source.messages()) q.put(m) } catch (_: Exception) { }
            q.put(end)
        }
        val first = q.poll(helloTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (first !is AgentMessage.Hello) {
            source.close()
            throw DumpException(
                if (first == null) "el agente no respondió (sin HELLO) en ${helloTimeoutMs / 1000.0} s; el agente atiende a un solo cliente"
                else "el agente cerró la conexión antes de enviar HELLO",
            )
        }
        val handles = HashMap<Int, Long>()
        val lastObj = HashMap<Long, AgentMessage.HeapObject>()
        var ok = true
        fun note(m: AgentMessage) {
            memLines(m).forEach(out)
            val h = when (m) {
                is AgentMessage.HeapObject -> { lastObj[m.handle] = m; m.handle }
                is AgentMessage.HeapRefs -> m.refs.firstOrNull { it.handle != 0L }?.handle
                is AgentMessage.CallResult -> m.handle.takeIf { it != 0L }
                else -> null
            }
            if (m is AgentMessage.Reply && h != null) handles.putIfAbsent(m.reqId, h)
        }
        for ((i, line) in steps.withIndex()) {
            val k = i + 1
            val step = try { parseMemStep(k, line) } catch (e: IllegalArgumentException) { out("[mem] paso $k inválido: ${e.message}"); ok = false; continue }
            var closedEarly = false
            if (step is MemStep.Sleep) {
                out("[mem] paso $k: sleep ${step.ms}")
                Thread.sleep(step.ms)
                // Lo que llegó mientras tanto (p. ej. el ALLOC_STATS de un alloc-start que termina solo) se imprime ahora.
                while (true) { val m = q.poll() ?: break; if (m === end) { out("[mem] el agente cerró la conexión"); ok = false; closedEarly = true; break } else note(m as AgentMessage) }
                if (closedEarly) break
                continue
            }
            step as MemStep.Send
            val frame = try { step.frame(handles, lastObj) } catch (e: IllegalArgumentException) { out("[mem] paso $k: ${e.message}"); ok = false; continue }
            out("[mem] paso $k: ${line.trim()}")
            source.send(frame)
            val deadline = System.currentTimeMillis() + stepTimeoutMs
            var closed = false
            while (true) {
                val m = q.poll(maxOf(1, deadline - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS)
                if (m == null) { out("[mem] paso $k: sin respuesta en ${stepTimeoutMs / 1000} s"); ok = false; break }
                if (m === end) { out("[mem] el agente cerró la conexión"); closed = true; break }
                m as AgentMessage
                note(m)
                if (m is AgentMessage.Reply && m.reqId == k && step.terminal(m)) break
            }
            if (closed) { ok = false; break }
        }
        source.close()
        return ok
    }

    // ---- ivs: intervención directa al agente (fase 7) ----

    internal const val IVS_STEP_TIMEOUT_MS = 30_000L

    /** Un paso de `ivs --steps` ya parseado: el comando (`reqId` = número de paso), esperar una pausa o una espera. */
    internal sealed interface IvsStep {
        class Send(val frame: ByteArray) : IvsStep
        /** `wait-park`: no manda nada; espera el próximo IV_PARKED y guarda su parkId bajo el número de este paso (`@k`). */
        data class WaitPark(val step: Int) : IvsStep
        data class Sleep(val ms: Long) : IvsStep
    }

    /** `<valor>` de `ivs`: 99, -3, 9999999999, 1.5, true, false, null, "texto" (con %XX), #handle. */
    internal fun parseIvsValue(t: String): InputValue = when {
        t == "null" -> InputValue.Null
        t == "true" || t == "false" -> InputValue.Z(t == "true")
        t.startsWith("#") -> InputValue.Handle(t.drop(1).toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("handle inválido: $t"))
        t.length >= 2 && t.startsWith("\"") && t.endsWith("\"") -> InputValue.Str(pctDecode(t.substring(1, t.length - 1)))
        t.toIntOrNull() != null -> InputValue.I(t.toInt())
        t.toLongOrNull() != null -> InputValue.J(t.toLong())
        '.' in t && t.toDoubleOrNull() != null -> InputValue.D(t.toDouble())
        else -> throw IllegalArgumentException("valor inválido: $t (99, true, null, \"texto\", #handle)")
    }

    /**
     * Parsea el paso [k]. [nextRule]/[nextBp] dan el id de la próxima regla/punto (1, 2, ...); [parkOf] devuelve el
     * parkId que guardó un `wait-park` previo (`@k` = parkId del paso k; `all` = todos; o un número literal). Lanza
     * IllegalArgumentException con el motivo.
     */
    internal fun parseIvsStep(k: Int, line: String, nextRule: () -> Int, nextBp: () -> Int, parkOf: (Int) -> Int?): IvsStep {
        val t = line.trim().split(Regex("\\s+"))
        val cond = t.firstOrNull { it.startsWith("if=") }?.let { pctDecode(it.removePrefix("if=")) } ?: ""
        val once = if ("once" in t) 1 else 0
        val opts = t.drop(1).filter { '=' in it && !it.startsWith("if=") }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val pos = t.filter { !it.startsWith("if=") && it != "once" && it != "main" && '=' !in it }
        fun optInt(name: String, def: Int): Int = opts[name]?.let { it.toIntOrNull() ?: throw IllegalArgumentException("$name no es un número: $it") } ?: def
        // @k (parkId del paso k), all (todos = 0xFFFFFFFF -> -1) o un número literal.
        fun ref(tok: String?): Int = when {
            tok == null -> throw IllegalArgumentException("se esperaba @k, all o un parkId")
            tok == "all" -> -1
            tok.startsWith("@") -> {
                val s = tok.drop(1).toIntOrNull() ?: throw IllegalArgumentException("referencia inválida: $tok")
                parkOf(s) ?: throw IllegalArgumentException("el paso $s no pausó ningún hilo")
            }
            else -> tok.toIntOrNull() ?: throw IllegalArgumentException("parkId inválido: $tok")
        }
        return when (t[0]) {
            "rule-return" -> {
                if (pos.size != 5) throw IllegalArgumentException("rule-return <clase> <método> <firma> <valor> [if=<cond>] [once]")
                val v = parseIvsValue(pos[4])
                IvsStep.Send(Commands.ivRuleSet(k, nextRule(), pos[1], pos[2], pos[3], 0, 0, v, cond, once))
            }
            "rule-arg" -> {
                if (pos.size != 6) throw IllegalArgumentException("rule-arg <clase> <método> <firma> <n> <valor> [if=<cond>] [once]")
                val n = pos[4].toIntOrNull()?.takeIf { it in 0..255 } ?: throw IllegalArgumentException("argumento inválido: ${pos[4]}")
                val v = parseIvsValue(pos[5])
                IvsStep.Send(Commands.ivRuleSet(k, nextRule(), pos[1], pos[2], pos[3], 1, n, v, cond, once))
            }
            "rule-clear" -> IvsStep.Send(Commands.ivRuleClear(k, pos.getOrNull(1)?.toIntOrNull() ?: throw IllegalArgumentException("rule-clear <id>")))
            "net-rule" -> {
                if (pos.size != 4) throw IllegalArgumentException("net-rule <MÉTODO|*> <patrón> <archivo> [once]")
                val method = if (pos[1] == "*") "" else pos[1]
                val file = java.io.File(pos[3])
                if (!file.isFile) throw IllegalArgumentException("no existe el archivo de respuesta: ${pos[3]}")
                IvsStep.Send(Commands.ivNetRuleSet(k, nextRule(), method, pos[2], once, file.readBytes()))
            }
            "net-rule-clear" -> IvsStep.Send(Commands.ivNetRuleClear(k, pos.getOrNull(1)?.toIntOrNull() ?: throw IllegalArgumentException("net-rule-clear <id>")))
            // bp <clase> <método> <firma> [line=<n>] [timeout=<ms>] [once] [main] [if=<cond>]; line -1 = entrada; timeout 0 = por defecto.
            "bp" -> {
                if (pos.size != 4) throw IllegalArgumentException("bp <clase> <método> <firma> [line=<n>] [timeout=<ms>] [once] [main] [if=<cond>]")
                var flags = once
                if ("main" in t) flags = flags or 2
                IvsStep.Send(Commands.ivBpSet(k, nextBp(), pos[1], pos[2], pos[3], optInt("line", -1), flags, optInt("timeout", 0), cond))
            }
            "bp-clear" -> IvsStep.Send(Commands.ivBpClear(k, pos.getOrNull(1)?.toIntOrNull() ?: throw IllegalArgumentException("bp-clear <id>")))
            "wait-park" -> IvsStep.WaitPark(k)
            // resume @k|all|<parkId> [continue|into|over|out]
            "resume" -> {
                val mode = when (pos.getOrNull(2)) {
                    null, "continue" -> 0; "into" -> 1; "over" -> 2; "out" -> 3
                    else -> throw IllegalArgumentException("modo inválido: ${pos[2]} (continue|into|over|out)")
                }
                IvsStep.Send(Commands.ivResume(k, ref(pos.getOrNull(1)), mode))
            }
            // frame @k [depth=<n>]
            "frame" -> IvsStep.Send(Commands.ivInspect(k, ref(pos.getOrNull(1)), optInt("depth", 0)))
            // set-local @k slot=<n> [depth=<n>] <valor>
            "set-local" -> {
                val slot = opts["slot"]?.toIntOrNull() ?: throw IllegalArgumentException("set-local @k slot=<n> [depth=<n>] <valor>")
                val v = parseIvsValue(pos.getOrNull(2) ?: throw IllegalArgumentException("falta el valor"))
                IvsStep.Send(Commands.ivSetLocal(k, ref(pos.getOrNull(1)), optInt("depth", 0), slot, v))
            }
            "clear-all" -> IvsStep.Send(Commands.ivClearAll(k))
            "sleep" -> IvsStep.Sleep(pos.getOrNull(1)?.toLongOrNull() ?: throw IllegalArgumentException("sleep <ms>"))
            else -> throw IllegalArgumentException("paso desconocido: ${t[0]}")
        }
    }

    private val IV_STATUS = mapOf(
        0 to "ok", 1 to "ocupado", 2 to "no soportado", 3 to "no existe", 4 to "error de JVMTI", 5 to "truncado",
        6 to "argumento inválido", 7 to "no está en pausa", 8 to "tipo incompatible", 9 to "no permitido",
    )

    private fun localLine(l: com.lordmacu.inspector.wire.IvLocal) =
        "[iv]   local ${l.name} ${l.sig} reg=${l.slot}" + (if (l.handle != 0L) " handle=${l.handle}" else "") + " = ${TextFormat.value(l.value)}"
    /**
     * Texto de un mensaje en `ivs` (las líneas `[iv] …` que afirman los tools/e2e-iv-*.ps1). [defs] acumula los
     * HOOK_DEF: así un HOOK sintético `net.iv.read` (fase 7, Task 5: un trozo de respuesta falsa servida) sale como
     * `[net] net.iv.read <bytes>`. El resto de los HOOK no se muestran (la intervención va por IV_EVENT).
     */
    internal fun ivsLines(m: AgentMessage, defs: MutableMap<Int, AgentMessage.HookDef> = HashMap()): List<String> = when (m) {
        is AgentMessage.ReplyStatus -> listOf("[iv] status ${m.status} count ${m.count} req=${m.reqId} ${IV_STATUS[m.status] ?: "?"}: ${m.message}")
        is AgentMessage.IvEvent -> listOf("[iv] evento ${m.kind} regla ${m.ruleId} ${m.detail}")
        is AgentMessage.IvParked -> listOf(
            "[iv] parked park=${m.parkId} bp=${m.bpId} motivo=${m.reason} tid=${m.tid} timeout=${m.timeoutMs} this=${m.thisHandle} marcos=${m.frames.size}",
        ) + m.frames.take(1).map { "[iv]   marco0 ${it.cls}.${it.method}${it.sig}:${it.line}" } + m.locals.map(::localLine)
        is AgentMessage.IvResumed -> listOf("[iv] resumed park=${m.parkId} motivo=${m.reason} pausa=${ms(m.pauseNs)} ms")
        is AgentMessage.IvFrame -> listOf("[iv] frame park=${m.parkId} depth=${m.depth} locales=${m.locals.size}") + m.locals.map(::localLine)
        is AgentMessage.AgentCaps -> listOf("[iv] caps ${m.bits}")
        is AgentMessage.HookDef -> { defs[m.hookId] = m; emptyList() }
        is AgentMessage.Hook -> if (defs[m.hookId]?.name == "net.iv.read") {
            val b = m.values.firstOrNull { it is WireValue.Bytes } as WireValue.Bytes?
            if (b != null) listOf("[net] net.iv.read ${String(b.data, Charsets.ISO_8859_1)}") else emptyList()
        } else emptyList()
        else -> emptyList()
    }.map(TextFormat::escape)

    /**
     * Cuerpo de `ivs --steps`: una sola conexión; manda cada paso con `reqId` = su número, espera su REPLY_STATUS
     * (≤ [stepTimeoutMs]) e imprime lo que llega (también los IV_EVENT durante los `sleep`). false si algún paso falló.
     */
    internal fun runIvs(
        source: AgentSource, steps: List<String>, out: (String) -> Unit,
        helloTimeoutMs: Long = HELLO_TIMEOUT_MS, stepTimeoutMs: Long = IVS_STEP_TIMEOUT_MS,
    ): Boolean {
        val q = java.util.concurrent.LinkedBlockingQueue<Any>()
        val end = Any()
        thread(isDaemon = true) {
            try { for (m in source.messages()) q.put(m) } catch (_: Exception) { }
            q.put(end)
        }
        val first = q.poll(helloTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (first !is AgentMessage.Hello) {
            source.close()
            throw DumpException(
                if (first == null) "el agente no respondió (sin HELLO) en ${helloTimeoutMs / 1000.0} s; el agente atiende a un solo cliente"
                else "el agente cerró la conexión antes de enviar HELLO",
            )
        }
        var ok = true
        var rules = 0
        var bps = 0
        var closed = false
        val defs = HashMap<Int, AgentMessage.HookDef>()
        val parkByStep = HashMap<Int, Int>()  // paso de `wait-park` -> parkId (para `@k`)
        // Imprime lo que llega hasta `deadline` o hasta que `stop` lo acepte (true).
        fun drainUntil(deadline: Long, stop: (AgentMessage) -> Boolean): Boolean {
            while (true) {
                val left = deadline - System.currentTimeMillis()
                val m = (if (left > 0) q.poll(left, java.util.concurrent.TimeUnit.MILLISECONDS) else q.poll()) ?: return false
                if (m === end) { out("[iv] el agente cerró la conexión"); closed = true; return false }
                m as AgentMessage
                ivsLines(m, defs).forEach(out)
                if (stop(m)) return true
            }
        }
        for ((i, line) in steps.withIndex()) {
            val k = i + 1
            val step = try { parseIvsStep(k, line, { ++rules }, { ++bps }, { parkByStep[it] }) } catch (e: IllegalArgumentException) { out("[iv] paso $k inválido: ${e.message}"); ok = false; continue }
            out("[iv] paso $k: ${line.trim()}")
            when (step) {
                is IvsStep.Sleep -> drainUntil(System.currentTimeMillis() + step.ms) { false }
                is IvsStep.WaitPark -> {
                    if (!drainUntil(System.currentTimeMillis() + stepTimeoutMs) { m -> (m is AgentMessage.IvParked).also { if (it) parkByStep[step.step] = (m as AgentMessage.IvParked).parkId } } && !closed) {
                        out("[iv] paso $k: no llegó IV_PARKED en ${stepTimeoutMs / 1000} s"); ok = false
                    }
                }
                is IvsStep.Send -> {
                    source.send(step.frame)
                    if (!drainUntil(System.currentTimeMillis() + stepTimeoutMs) { it is AgentMessage.ReplyStatus && it.reqId == k } && !closed) {
                        out("[iv] paso $k: sin respuesta en ${stepTimeoutMs / 1000} s"); ok = false
                    }
                }
            }
            if (closed) { ok = false; break }
        }
        source.close()
        return ok
    }

    private const val HEX = "0123456789abcdef"
    internal const val HOOKS_MAX_LINES = 64 // tope del agente por HOOKS_ADD (más → status 1, nada se instala)
    private const val HOOKS_MAX_FRAME = Commands.MAX_COMMAND_BYTES // Commands.hooksAdd: tipo + payload

    /**
     * Reparte [lines] en lotes que el agente y `Commands.hooksAdd` aceptan (≤ [HOOKS_MAX_LINES] líneas y trama ≤ 64 KiB).
     * Una línea que sola no cabe se omite con aviso.
     */
    internal fun hookBatches(lines: List<String>, warn: (String) -> Unit): List<List<String>> {
        val head = 1 + 4 + 2 // tipo + reqId + n
        val out = ArrayList<List<String>>()
        var cur = ArrayList<String>()
        var size = head
        for (l in lines) {
            val b = 4 + l.toByteArray(Charsets.UTF_8).size
            if (head + b > HOOKS_MAX_FRAME) { warn("[aviso] gancho omitido: la línea pasa de 64 KiB (${l.take(60)}…)"); continue }
            if (cur.size == HOOKS_MAX_LINES || size + b > HOOKS_MAX_FRAME) { out += cur; cur = ArrayList(); size = head }
            cur += l
            size += b
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** Texto del archivo de arranque (`plan`, lo lee el agente con `cfg=`): una línea `hook <línea>` por gancho. */
    internal fun cfgText(pkg: String, lines: List<String>, skipped: List<String>): String = buildString {
        append("# archivo de arranque de ").append(pkg).append(" (InspectorCtl plan)\n")
        for (s in skipped) append("# omitido: ").append(s.replace('\n', ' ')).append('\n')
        for (l in lines) append("hook ").append(l).append('\n')
    }

    private fun readMapping(path: String): Deobfuscator =
        Deobfuscator(java.io.File(path).bufferedReader().use { R8Mapping.parse(it) })

    /** Líneas de un `--hooks-file`: sin vacías ni comentarios `#`. */
    private fun readHookLines(path: String): List<String> =
        java.io.File(path).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun plan(args: Array<String>) {
        val pkg = args[1]
        var mapping: String? = null
        var outPath: String? = null
        var i = 2
        while (i < args.size) {
            val v = args.getOrNull(i + 1) ?: usage()
            when (args[i]) {
                "--mapping" -> mapping = v
                "--out" -> outPath = v
                else -> usage()
            }
            i += 2
        }
        if (mapping == null || outPath == null) usage()
        val p = ScreenHookPlanner.plan(readMapping(mapping))
        java.io.File(outPath).writeText(cfgText(pkg, p.lines, p.skipped))
        p.skipped.forEach { println("[aviso] gancho omitido: $it") }
        println("ok ${p.lines.size} ganchos -> $outPath")
    }

    /**
     * Archivo de arranque local de `launch --cfg` (ctl corre como root/shell en el dispositivo): sin seguir symlinks, solo
     * archivo regular (nunca un FIFO), a lo sumo 256 KiB y UTF-8 válido. Viaja dentro del pedido al daemon.
     */
    internal fun readLocalCfg(path: java.nio.file.Path): String =
        InspectorDaemon.decodeUtf8Strict(InspectorDaemon.readBoundedRegular(path, InspectorDaemon.MAX_CFG_BYTES))
            ?: throw IllegalArgumentException("no es UTF-8 válido: $path")

    /**
     * `--bytes`: `bytes[N] n=K trunc=0|1 "<texto>"` (N = largo original, K = bytes recibidos): ASCII imprimible tal cual;
     * barra, comillas, CR, LF y TAB escapados; el resto como `\xHH`. Para que un e2e busque texto dentro del payload.
     */
    internal fun fullBytes(v: WireValue.Bytes): String {
        val sb = StringBuilder("bytes[").append(v.totalLen).append("] n=").append(v.data.size)
            .append(" trunc=").append(if (v.truncated) 1 else 0).append(" \"")
        for (b in v.data) {
            val c = b.toInt() and 0xFF
            when (c) {
                '\\'.code -> sb.append("\\\\")
                '"'.code -> sb.append("\\\"")
                '\r'.code -> sb.append("\\r")
                '\n'.code -> sb.append("\\n")
                '\t'.code -> sb.append("\\t")
                in 0x20..0x7e -> sb.append(c.toChar())
                else -> sb.append("\\x").append(HEX[c shr 4]).append(HEX[c and 0xF])
            }
        }
        return sb.append('"').toString()
    }

    /** CMD_LIMITS según la versión del agente: v2 lleva también `maxBytes`, v1 solo el tope de cadenas. */
    internal fun limitsFor(agentVersion: Int, maxStringBytes: Int): ByteArray =
        if (agentVersion >= 2) Commands.limits(maxStringBytes, Commands.DEFAULT_MAX_BYTES) else Commands.limitsV1(maxStringBytes)

    /** Pide una consulta a `@inspector.app`; imprime el JSON (o `err ...` con salida 1). Sin servicio de accesibilidad el connect falla al instante. */
    private fun query(line: String, timeoutMs: Int = 30_000, body: java.io.File? = null, sink: (ByteArray) -> Unit = { println(String(it, Charsets.UTF_8)) }) {
        val s = android.net.LocalSocket()
        try {
            try { s.connect(android.net.LocalSocketAddress(com.lordmacu.inspector.query.QueryServer.NAME, android.net.LocalSocketAddress.Namespace.ABSTRACT)) }
            catch (_: java.io.IOException) { println("err el servicio de accesibilidad del Inspector está apagado: actívalo en Ajustes > Accesibilidad"); exitProcess(1) }
            // Los nombres abstractos no tienen dueño: ctl corre como root y no debe hablar (ni mandar el mapping) a un impostor.
            val expected = runCatching { android.system.Os.stat(InspectorDaemon.DATA_DIR).st_uid }.getOrNull()
            val peer = runCatching { s.peerCredentials.uid }.getOrNull()
            if (expected == null || peer != expected) { println("err otro proceso ocupa @inspector.app (uid $peer, se esperaba el del Inspector)"); exitProcess(1) }
            s.soTimeout = timeoutMs
            val out = s.outputStream
            // Si el servidor responde `err` antes de leer el cuerpo, escribir da EPIPE: se ignora y se lee igual la respuesta.
            try {
                out.write((line + "\n").toByteArray())
                body?.inputStream()?.use { it.copyTo(out) }
                out.flush()
            } catch (_: java.io.IOException) { }
            val inp = java.io.BufferedInputStream(s.inputStream)
            val head = StringBuilder()
            while (head.length < 300) { val b = inp.read(); if (b < 0 || b == '\n'.code) break; head.append(b.toChar()) }
            val n = head.removePrefix("ok ").toString().toIntOrNull()
            if (!head.startsWith("ok ") || n == null) { println(if (head.isEmpty()) "err sin respuesta del Inspector" else head); exitProcess(1) }
            val buf = ByteArray(n)
            try { java.io.DataInputStream(inp).readFully(buf) } catch (_: java.io.EOFException) { println("err respuesta incompleta"); exitProcess(1) }
            sink(buf)
        } catch (e: java.net.SocketTimeoutException) { println("err tiempo de espera agotado"); exitProcess(1) }
        catch (e: java.io.IOException) { println("err de comunicación con el Inspector: ${e.message}"); exitProcess(1) }
        finally { runCatching { s.close() } }
    }

    /**
     * Instantánea de la app (JSON por la salida). Con `--png` pide además la imagen por el socket y la deja en un temporal privado
     * del dispositivo (`/data/local/tmp/inspector-shot-<uuid>.png`, 0600, nunca en almacenamiento compartido) e imprime `png <ruta>`;
     * `tools/ctl.ps1` la baja a la PC y la borra.
     */
    private fun snapshot(pkg: String, png: Boolean) {
        if (!png) { query("snapshot $pkg", 60_000); return }
        var json = ""
        query("snapshot $pkg", 60_000, sink = { json = String(it, Charsets.UTF_8); println(json) })
        val id = Regex("\"id\":([0-9]+)").find(json)?.groupValues?.get(1) ?: exitProcess(1)
        if (Regex("\"png\":0[,}]").containsMatchIn(json)) { println("no se guardó imagen (pantalla en negro)"); return }
        val f = java.io.File("/data/local/tmp/inspector-shot-${java.util.UUID.randomUUID()}.png")
        query("shot $pkg $id", 60_000, sink = {
            java.nio.file.Files.createFile(
                f.toPath(), java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")),
            )
            f.writeBytes(it)
        })
        println("png ${f.path}")
    }

    /** `net-rule`: `--body-file <ruta en el dispositivo>` se manda como `--body-len n` + los bytes tras la línea (no cabe en 512 caracteres). */
    private fun netRule(a: List<String>) {
        val i = a.indexOf("--body-file")
        if (i < 0) return query("net-rule " + a.joinToString(" "), 40_000)
        val f = a.getOrNull(i + 1)?.let { java.io.File(it) }
        if (f == null || !f.isFile) { println("err no existe el archivo del cuerpo"); exitProcess(1) }
        query("net-rule " + (a.take(i) + listOf("--body-len", "${f.length()}") + a.drop(i + 2)).joinToString(" "), 40_000, f)
    }

    private fun mappingPut(pkg: String, version: String, path: String) {
        val f = java.io.File(path)
        if (!f.isFile) { println("err no existe $path"); exitProcess(1) }
        query("mapping $pkg $version ${f.length()}", 120_000, f)
    }

    private fun usage(): Nothing { System.err.println(USAGE); exitProcess(2) }

    private fun launch(args: Array<String>) {
        var trace = false
        var traceMain = false
        val include = mutableListOf<String>()
        var exc = AgentOptions.DEFAULT_EXC
        var cfg: String? = null
        var procs = emptyList<String>()
        var nativeTls = false
        var webviewDbg = false
        var memCap = ""
        var late = false
        var i = 2
        while (i < args.size) {
            when (args[i]) {
                "--trace" -> trace = true
                "--main" -> traceMain = true
                "--include" -> include += args.getOrNull(++i) ?: usage()
                "--exc" -> exc = AgentOptions.parseExc(args.getOrNull(++i)) ?: usage()
                "--cfg" -> cfg = args.getOrNull(++i) ?: usage()
                "--procs" -> procs = (args.getOrNull(++i) ?: usage()).split(',').filter { it.isNotEmpty() }
                "--native-tls" -> nativeTls = true
                "--webview-dbg" -> webviewDbg = true
                "--memcap" -> memCap = (args.getOrNull(++i) ?: usage()).takeIf { AgentOptions.validMemCap(it) && !it.startsWith("--") } ?: usage()  // "--memcap --trace" no se come el flag
                "--late" -> late = true
                else -> usage()
            }
            i++
        }
        val text = cfg?.let { p ->
            try { readLocalCfg(java.nio.file.Paths.get(p)) } catch (e: Exception) { println("err cfg: ${e.message}"); exitProcess(1) }
        }
        DaemonClient().launchReply(args[1], trace, include, exc, text, procs, nativeTls, traceMain, webviewDbg, memCap, late)
            .onSuccess { r ->
                println(r)  // `ok <pid>`, más ` procs-ignored` si el daemon fue por late/packer y no atendió --procs
                if (r.endsWith(" procs-ignored")) println("aviso: --procs no se aplicó (adjuntar tardío por --late o packer detectado): solo el proceso principal tiene agente")
            }
            .onFailure { println(it.message); exitProcess(1) }
    }

    /** Cliente con el uid del dueño de /proc/<pid> como esperado: rechaza un socket @inspector.<pid> tomado por otra app. */
    private fun ctlClient(pid: Int): AgentClient {
        // /proc/<pid>/status, no el st_uid del directorio (0 en apps no-dumpables)
        val uid = RealProcFs.uidOf(pid) ?: run {
            System.err.println("err no existe el proceso $pid"); exitProcess(1)
        }
        return AgentClient(pid, uid, "pid $pid")
    }

    private fun mem(pidArg: String, stepsPath: String) {
        val pid = pidArg.toIntOrNull() ?: usage()
        val steps = java.io.File(stepsPath).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        val client = ctlClient(pid)
        try { client.connect() } catch (e: java.io.IOException) {
            System.err.println("err no se pudo conectar al agente de $pid (@inspector.$pid): ¿la app corre con el inspector y no hay otro cliente conectado? (${e.message})")
            exitProcess(1)
        }
        val ok = try { runMem(client, steps, { println(it) }) } catch (e: DumpException) { System.err.println(e.message); exitProcess(1) }
        if (!ok) exitProcess(1)
    }

    private fun ivs(pidArg: String, stepsPath: String) {
        val pid = pidArg.toIntOrNull() ?: usage()
        val steps = java.io.File(stepsPath).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        val client = ctlClient(pid)
        try { client.connect() } catch (e: java.io.IOException) {
            System.err.println("err no se pudo conectar al agente de $pid (@inspector.$pid): ¿la app corre con el inspector y no hay otro cliente conectado (p. ej. la sesión del Inspector)? (${e.message})")
            exitProcess(1)
        }
        val ok = try { runIvs(client, steps, { println(it); System.out.flush() }) } catch (e: DumpException) { System.err.println(e.message); exitProcess(1) }
        if (!ok) exitProcess(1)
    }

    private fun dump(args: Array<String>) {
        val pid = args[1].toIntOrNull() ?: usage()
        val seconds = args[2].toLongOrNull() ?: usage()
        val include = mutableListOf<String>()
        var limits: Int? = null
        var trace = true
        var pretty = false
        var bytes = false
        var net = false
        var headers = false
        var hooksFile: String? = null
        var mapping: String? = null
        var i = 3
        while (i < args.size) {
            if (args[i] == "--no-trace") { trace = false; i++; continue } // sin START: solo ganchos (siempre activos)
            if (args[i] == "--pretty") { pretty = true; i++; continue } // ganchos como `[cat] nombre #obj valores`
            if (args[i] == "--net") { net = true; i++; continue } // ganchos de red decodificados (HTTP, WebSocket...) en texto
            if (args[i] == "--headers") { net = true; headers = true; i++; continue } // --net + cabeceras de cada intercambio
            if (args[i] == "--bytes") { bytes = true; i++; continue } // BYTES completos + DROPPED (e2e de red)
            val v = args.getOrNull(i + 1) ?: usage()
            when (args[i]) {
                "--include" -> include += v
                "--limits" -> limits = v.toIntOrNull() ?: usage()
                "--hooks-file" -> hooksFile = v
                "--mapping" -> mapping = v
                else -> usage()
            }
            i += 2
        }
        var hooks: List<String>? = hooksFile?.let { readHookLines(it) }
        var classNames: (String) -> String = { it }
        var filters: FilterSet? = null
        if (mapping != null) {
            val d = readMapping(mapping)
            val p = ScreenHookPlanner.plan(d)
            p.skipped.forEach { println("[aviso] gancho omitido: $it") }
            hooks = (hooks ?: emptyList()) + p.lines
            val t = FilterTranslator.toAgent(FilterSet(include, if (include.isEmpty()) Presets.APP_EXCLUDE else emptyList()), d)
            if (t.collapsed) println("[aviso] los filtros traducidos no cabían: se mandan paquetes enteros (puede incluir de más)")
            filters = t.filters
            classNames = { d.realClass(it) }
        }
        val client = ctlClient(pid)
        client.connect()
        // --bytes: salida con buffer (las lineas de red son largas; un flush por linea frena al cliente y al agente).
        val ps = if (bytes || net) java.io.PrintStream(java.io.BufferedOutputStream(java.io.FileOutputStream(java.io.FileDescriptor.out), 1 shl 20), false)
        else System.out
        // flush en todas las salidas (el finally de abajo); con buffer, un hilo vacía la salida cada 500 ms para que un volcado largo se vea.
        if (ps !== System.out) kotlin.concurrent.thread(isDaemon = true) {
            while (true) { Thread.sleep(500); synchronized(ps) { ps.flush() } }
        }
        try {
            runDump(client, seconds * 1000, HELLO_TIMEOUT_MS, include, limits, { synchronized(ps) { ps.println(it) } }, trace, pretty, bytes, net, headers,
                hooks, classNames, filters)
            synchronized(ps) { ps.flush() }
        } catch (e: DumpException) {
            ps.flush()
            System.err.println(e.message)
            exitProcess(1)
        } finally {
            ps.flush()
        }
    }
}

package com.lordmacu.inspector.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.lordmacu.inspector.screens.ScreenChange
import com.lordmacu.inspector.screens.ScreenKind
import com.lordmacu.inspector.screens.ScreenSpan
import com.lordmacu.inspector.screens.ScreenTracker
import com.lordmacu.inspector.screens.UiMark
import com.lordmacu.inspector.ui.NameResolver
import com.lordmacu.inspector.wire.AgentMessage

private val PKG_RE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

private fun requirePkg(pkg: String): String {
    require(PKG_RE.matches(pkg)) { "paquete inválido: $pkg" }
    return pkg
}

/** La base de sesiones la creó una versión más nueva del Inspector: no se abre (no se pierde nada). */
class SessionStoreTooNewException(val pkg: String, val dbVersion: Int, val appVersion: Int) : RuntimeException(
    "esta base la creó una versión más nueva del Inspector ($pkg: schema v$dbVersion, esta versión entiende hasta v$appVersion)",
)

/** Registro por proceso: el servicio, la pantalla Apps y la burbuja comparten una sola conexión por app. */
object SessionStores {
    private val map = HashMap<String, SessionStore>()

    fun get(context: Context, pkg: String): SessionStore {
        val app = context.applicationContext ?: context
        val key = app.getDatabasePath("${requirePkg(pkg)}.db").absolutePath
        return synchronized(map) { map.getOrPut(key) { SessionStore(app, pkg) } }
    }

    /** Como [get], pero abre la base y devuelve un error legible si no se puede (p. ej. la creó una versión más nueva). */
    fun tryGet(context: Context, pkg: String): Result<SessionStore> = runCatching {
        get(context, pkg).also { it.writableDatabase }
    }

    /** Paquetes con base de datos de sesiones (archivos <pkg>.db). */
    fun knownPackages(context: Context): List<String> {
        val dir = (context.applicationContext ?: context).getDatabasePath("x.db").parentFile ?: return emptyList()
        return dir.list().orEmpty().filter { it.endsWith(".db") }.map { it.removeSuffix(".db") }.filter { PKG_RE.matches(it) }
    }
}

open class SessionStore(context: Context, pkg: String) : SQLiteOpenHelper(
    context, "${requirePkg(pkg)}.db", null, SCHEMA_VERSION,
) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        // WAL: los lectores (UI) no bloquean al grabador ni al revés.
        db.enableWriteAheadLogging()
        // con WAL, NORMAL no corrompe; un corte de luz puede perder los últimos commits, aceptable en capturas y mucho más rápido
        db.execSQL("PRAGMA synchronous=NORMAL")
    }

    private val pkgName = pkg
    private val shotsRoot = java.io.File((context.applicationContext ?: context).filesDir, "shots/$pkg")

    /** Carpeta de las capturas de una sesión (`files/shots/<pkg>/<sesión>/`); solo privada del Inspector. */
    fun shotsDir(sessionId: Long): java.io.File = java.io.File(shotsRoot, "$sessionId")

    /** Una base más nueva se rechaza con un error legible (SQLiteOpenHelper lanzaría una SQLiteException genérica). */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw SessionStoreTooNewException(pkgName, oldVersion, newVersion)
    }

    override fun onCreate(db: SQLiteDatabase) = createSchema(db)

    /**
     * v2 → v3: `sessions.hook_count` y las tablas `hook_defs`/`hooks`. Se migra paso a paso (1→2→3).
     *
     * v1 → v2: `sessions.event_count` (la pantalla Apps ya no cuenta eventos con COUNT(*)) e índice
     * UNIQUE(session_id, seq). seq es correlativo desde 1 por sesión, así que MAX(seq) es la cuenta.
     */
    /** Autorreparación del schema v3 (nunca publicado en una forma anterior): idempotente. */
    override fun onOpen(db: SQLiteDatabase) {
        if (!db.isReadOnly) {
            createHookTables(db); createScreenTables(db); createObjTables(db); AnalysisSchema.upgrade(db); createIvTables(db)
            sweepShots(db)
            AnalysisSchema.sweepGone(db)  // FTS renombradas por un borrado/reset interrumpido: se vacían y sueltan aquí
            // Sesiones cerradas sin indexar (migradas, proceso muerto): se ponen al día en segundo plano.
            if (indexObjects) db.rawQuery("SELECT id FROM sessions WHERE obj_index=0 AND ended_at IS NOT NULL", null)
                .use { c -> while (c.moveToNext()) indexer.kick(c.getLong(0)) }
        }
    }

    /** Borra las carpetas de capturas cuya sesión ya no existe (borrado interrumpido, base restaurada). */
    private fun sweepShots(db: SQLiteDatabase) {
        val dirs = shotsRoot.listFiles { f -> f.isDirectory } ?: return
        val live = db.rawQuery("SELECT id FROM sessions", null).use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0).toString()) } }
        dirs.filter { it.name !in live }.forEach { it.deleteRecursively() }
    }

    // SQLiteOpenHelper envuelve onUpgrade en una transacción: si algo falla se revierte todo y la versión no sube.
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = upgrade(db, oldVersion, newVersion)

    fun openSession(versionName: String, pid: Int, startedAt: Long, proc: String? = null): Long {
        val cv = ContentValues().apply {
            put("name", "Sesión $versionName · pid $pid" + (proc?.let { " · $it" } ?: ""))
            put("version_name", versionName)
            put("pid", pid)
            put("started_at", startedAt)
        }
        return writableDatabase.insertOrThrow("sessions", null, cv)
    }

    /** Resolutor de nombres reales por sesión en grabación (lo pone el grabador; sin él, los textos de captura se indexan con nombres crudos). */
    val captureNames = java.util.concurrent.ConcurrentHashMap<Long, NameResolver>()

    /** Un lote por transacción con sentencias compiladas reutilizadas (mucho más rápido que ContentValues). */
    open fun appendBatch(sessionId: Long, batch: List<AgentMessage>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val first = db.rawQuery("SELECT COALESCE(MAX(seq),0) FROM events WHERE session_id=?", arrayOf("$sessionId"))
                .use { it.moveToFirst(); it.getLong(0) }
            var seq = first
            val firstHook = db.rawQuery("SELECT COALESCE(MAX(seq),0) FROM hooks WHERE session_id=?", arrayOf("$sessionId"))
                .use { it.moveToFirst(); it.getLong(0) }
            var hseq = firstHook
            val categories = HashMap<Int, String>()  // categoría por hook_id (el HOOK_DEF puede venir en un lote anterior)
            val tracker by lazy { trackerFor(db, sessionId) }
            var captureWriter: CaptureStore.Writer? = null
            val unknown = HashSet<Int>()  // hook_id sin HOOK_DEF aún: sin categoría (''), no se consulta en cada fila
            val ev = db.compileStatement(
                "INSERT INTO events(session_id,seq,kind,ts,tid,depth,key,threw,payload) VALUES(?,?,?,?,?,?,?,?,?)",
            )
            val me = db.compileStatement("INSERT OR REPLACE INTO methods(session_id,key,class_sig,name,sig) VALUES(?,?,?,?,?)")
            val th = db.compileStatement("INSERT OR REPLACE INTO threads(session_id,tid,name) VALUES(?,?,?)")
            val hd = db.compileStatement("INSERT OR REPLACE INTO hook_defs(session_id,hook_id,category,name) VALUES(?,?,?,?)")
            val hk = db.compileStatement(
                "INSERT INTO hooks(session_id,seq,ts,tid,hook_id,phase,obj_id,category,payload) VALUES(?,?,?,?,?,?,?,?,?)",
            )
            try {
                for (m in batch) when (m) {
                    is AgentMessage.HookDef -> hd.run {
                        categories[m.hookId] = m.category
                        captureWriter?.onDef(m)
                        if (m.category == SCREEN_CATEGORY) tracker.onDef(m)
                        unknown.remove(m.hookId)
                        clearBindings(); bindLong(1, sessionId); bindLong(2, m.hookId.toLong()); bindString(3, m.category)
                        bindString(4, m.name); executeInsert()
                        // Ganchos que llegaron antes que su definición: se les asigna ahora la categoría.
                        db.execSQL(
                            "UPDATE hooks SET category=? WHERE session_id=? AND hook_id=? AND category=''",
                            arrayOf<Any>(m.category, sessionId, m.hookId),
                        )
                    }
                    is AgentMessage.Hook -> {
                        val cat = categories[m.hookId] ?: if (m.hookId in unknown) "" else categoryOf(db, sessionId, m.hookId).also {
                            if (it.isEmpty()) unknown += m.hookId else categories[m.hookId] = it
                        }
                        if (cat == CaptureStore.CATEGORY) {
                            // Las capturas van a `captures`/`capture_text` en esta misma transacción; el resumen por segundo no se guarda.
                            (captureWriter ?: CaptureStore.Writer(db, sessionId, captureNames[sessionId] ?: NameResolver.Raw).also { captureWriter = it }).add(m)
                        } else hk.run {
                            clearBindings(); bindLong(1, sessionId); bindLong(2, ++hseq); bindLong(3, m.ts); bindLong(4, m.tid.toLong())
                            bindLong(5, m.hookId.toLong()); bindLong(6, m.phase.toLong()); bindLong(7, m.objId)
                            bindString(8, cat)
                            bindBlob(9, ValueCodec.encodeList(m.values)); executeInsert()
                            if (cat == SCREEN_CATEGORY) applyScreen(db, sessionId, tracker.feed(m, seq))
                        }
                    }
                    is AgentMessage.MethodDef -> me.run {
                        clearBindings(); bindLong(1, sessionId); bindLong(2, m.key); bindString(3, m.classSig)
                        bindString(4, m.name); bindString(5, m.sig); executeInsert()
                    }
                    is AgentMessage.ThreadName -> th.run {
                        clearBindings(); bindLong(1, sessionId); bindLong(2, m.tid.toLong()); bindString(3, m.name)
                        executeInsert()
                    }
                    is AgentMessage.Enter -> ev.run {
                        clearBindings(); bindLong(1, sessionId); bindLong(2, ++seq); bindLong(3, KIND_ENTER.toLong()); bindLong(4, m.ts)
                        bindLong(5, m.tid.toLong()); bindLong(6, m.depth.toLong()); bindLong(7, m.key); bindLong(8, 0)
                        bindBlob(9, ValueCodec.encodeList(m.args)); executeInsert()
                    }
                    is AgentMessage.Exit -> ev.run {
                        clearBindings(); bindLong(1, sessionId); bindLong(2, ++seq); bindLong(3, KIND_EXIT.toLong()); bindLong(4, m.ts)
                        bindLong(5, m.tid.toLong()); bindLong(6, m.depth.toLong()); bindLong(7, m.key)
                        bindLong(8, if (m.threw) 1 else 0); bindBlob(9, ValueCodec.encode(m.value)); executeInsert()
                    }
                    else -> {}
                }
                captureWriter?.flushCounts()
            } finally {
                ev.close(); me.close(); th.close(); hd.close(); hk.close(); captureWriter?.close()
            }
            if (seq != first) {
                db.compileStatement("UPDATE sessions SET event_count=? WHERE id=?").use {
                    it.bindLong(1, seq); it.bindLong(2, sessionId); it.executeUpdateDelete()
                }
            }
            if (hseq != firstHook) {
                db.compileStatement("UPDATE sessions SET hook_count=? WHERE id=?").use {
                    it.bindLong(1, hseq); it.bindLong(2, sessionId); it.executeUpdateDelete()
                }
            }
            db.setTransactionSuccessful()
        } catch (e: Throwable) {
            synchronized(trackers) { trackers.remove(sessionId) }  // la transacción se revierte: el tracker quedó adelantado
            // Sesión borrada mientras se grababa: error tipado (la clave foránea falla en la primera fila).
            // (runCatching: el diagnóstico no debe tapar la excepción original)
            if (e is android.database.sqlite.SQLiteConstraintException &&
                runCatching { !db.rawQuery("SELECT 1 FROM sessions WHERE id=?", arrayOf("$sessionId")).use { it.moveToFirst() } }.getOrDefault(false)) throw SessionDeletedException(sessionId)
            throw e
        } finally {
            db.endTransaction()
        }
        // Fuera de la ruta caliente: el indexador de objetos va por detrás en su propio hilo.
        if (indexObjects) indexer.kick(sessionId)
        kickAnalysis(sessionId)
    }

    /** Pruebas de sobrecarga: false graba sin índice de objetos. `databases/no-obj-index` (la demo de la fase 4) lo apaga en el dispositivo. */
    @Volatile internal var indexObjects = !noObjIndexSwitch(context)

    private fun noObjIndexSwitch(context: Context): Boolean {
        // Solo en apps depurables: en producción un archivo olvidado no debe apagar el índice en silencio.
        if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return false
        val on = context.getDatabasePath("no-obj-index").exists()
        if (on) android.util.Log.w("SessionStore", "databases/no-obj-index presente: el índice de objetos está APAGADO")
        return on
    }

    private val indexerLazy = lazy { ObjectIndexer(this) }
    private val indexer by indexerLazy

    /**
     * Indexado de análisis (FTS de valores, red, traspasos): lo enciende el servicio en el almacén de la sesión viva
     * (`InspectorService.storeFor`). Apagado por defecto para que otros procesos (burbuja, pantalla Apps) y los tests
     * no indexen de fondo; la demo de rendimiento alterna este interruptor (brazos A/B).
     */
    @Volatile var indexAnalysis = false
    private val anaPending = java.util.Collections.synchronizedSet(HashSet<Long>())
    private val anaExecLazy = lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "ana-indexer").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }
    }

    /** Pone al día (en un hilo de prioridad mínima) el indexador de análisis de la sesión viva; coalesce avisos repetidos. */
    private fun kickAnalysis(sessionId: Long) {
        if (!indexAnalysis) return
        if (!anaPending.add(sessionId)) return
        try {
            anaExecLazy.value.execute {
                anaPending.remove(sessionId)  // un aviso durante la pasada programa otra
                // La instancia la comparte el registro con las consultas; su mutex serializa. Base cerrada/borrada: se abandona sin ruido.
                // Sesión ya borrada: no se registra un indexador que nadie liberaría.
                runCatching {
                    val exists = readableDatabase.rawQuery("SELECT 1 FROM sessions WHERE id=?", arrayOf("$sessionId")).use { it.moveToFirst() }
                    if (exists) kotlinx.coroutines.runBlocking { analysisIndexer(sessionId).catchUp() }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            anaPending.remove(sessionId)  // store cerrado
        }
    }

    /** Para el indexador al cerrar y no vuelve a abrir la base por su cuenta (los avisos posteriores se ignoran). */
    override fun close() {
        // Apagar los interruptores ANTES de detener: así una tarea ya encolada en anaExec no hace getOrPut de una
        // instancia nueva (no detenida) tras vaciar el registro.
        indexObjects = false
        indexAnalysis = false
        stopIndexers(null)
        if (anaExecLazy.isInitialized()) {
            anaExecLazy.value.shutdownNow()
            anaExecLazy.value.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
        }
        if (indexerLazy.isInitialized()) indexer.shutdown()
        super.close()
    }

    internal fun maxSeq(sessionId: Long, table: String): Long =
        readableDatabase.rawQuery("SELECT COALESCE(MAX(seq),0) FROM $table WHERE session_id=?", arrayOf("$sessionId"))
            .use { it.moveToFirst(); it.getLong(0) }

    /** Candado por sesión: indexador de fondo y [ensureIndexed] no se pisan (la clave primaria evita duplicados igualmente). */
    private val indexLocks = java.util.concurrent.ConcurrentHashMap<Long, Any>()
    internal fun indexLock(sessionId: Long): Any = indexLocks.getOrPut(sessionId) { Any() }

    /** Espera/conduce el índice hasta el `seq` de traza [uptoSeq] (y todos los ganchos grabados): nunca devuelve parcial. */
    suspend fun ensureIndexed(sessionId: Long, uptoSeq: Long, progress: (Float) -> Unit = {}) =
        ObjectIndex.ensureIndexed(this, sessionId, uptoSeq, progress)

    /** Marcas de agua del índice: seq de `events` y de `hooks` ya indexados, y si la sesión está cerrada. */
    internal fun indexState(sessionId: Long): Triple<Long, Long, Boolean>? = readableDatabase.rawQuery(
        "SELECT obj_idx_ev, obj_idx_hk, ended_at IS NOT NULL FROM sessions WHERE id=?", arrayOf("$sessionId"),
    ).use { if (it.moveToFirst()) Triple(it.getLong(0), it.getLong(1), it.getInt(2) != 0) else null }

    /** Índice de filas ya guardadas: un lote, una transacción; avanza la marca de agua de [src] a [lastSeq] en ella. */
    internal fun insertRefs(sessionId: Long, src: Int, lastSeq: Long, rows: List<Pair<Long, AgentMessage>>) {
        val db = writableDatabase
        WriteHold.measured {
            db.beginTransaction()
            try {
                db.compileStatement("INSERT OR IGNORE INTO obj_refs(session_id,hash,src,seq,role) VALUES(?,?,?,?,?)").use { st ->
                    for ((seq, m) in rows) ObjectIndex.forEachRef(m) { hash, src, role ->
                        st.clearBindings(); st.bindLong(1, sessionId); st.bindLong(2, hash.toLong()); st.bindLong(3, src.toLong())
                        st.bindLong(4, seq); st.bindLong(5, role.toLong()); st.executeInsert()
                    }
                }
                db.execSQL("UPDATE sessions SET ${if (src == 0) "obj_idx_ev" else "obj_idx_hk"}=? WHERE id=?", arrayOf<Any>(lastSeq, sessionId))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /** Un solo UPDATE condicional: cerrada y con las marcas de agua al día de sus conteos (sin carrera con el cierre). */
    internal fun markObjIndexedIfComplete(sessionId: Long) {
        writableDatabase.execSQL(
            "UPDATE sessions SET obj_index=1 WHERE id=? AND ended_at IS NOT NULL AND obj_idx_ev>=event_count AND obj_idx_hk>=hook_count",
            arrayOf<Any>(sessionId),
        )
    }

    open fun setNativeLibs(sessionId: Long, json: String) {
        writableDatabase.execSQL("UPDATE sessions SET native_libs=? WHERE id=?", arrayOf<Any>(json, sessionId))
    }

    /** Un tracker por sesión viva; se crea con los ids siguientes a los ya escritos y los HOOK_DEF `screen` conocidos. */
    private val trackers = HashMap<Long, ScreenTracker>()

    private fun trackerFor(db: SQLiteDatabase, sessionId: Long): ScreenTracker = synchronized(trackers) {
        trackers.getOrPut(sessionId) {
            val next = db.rawQuery("SELECT COALESCE(MAX(id),0)+1 FROM screens WHERE session_id=?", arrayOf("$sessionId"))
                .use { it.moveToFirst(); it.getLong(0) }
            ScreenTracker(next).also { t ->
                db.rawQuery(
                    "SELECT hook_id, category, name FROM hook_defs WHERE session_id=? AND category=?",
                    arrayOf("$sessionId", SCREEN_CATEGORY),
                ).use { c -> while (c.moveToNext()) t.onDef(AgentMessage.HookDef(c.getInt(0), c.getString(1), c.getString(2))) }
                db.rawQuery(
                    "SELECT id, kind, name, obj_id, parent_id, start_ts, start_seq FROM screens WHERE session_id=? AND end_ts IS NULL ORDER BY id",
                    arrayOf("$sessionId"),
                ).use { c ->
                    while (c.moveToNext()) {
                        val kind = ScreenKind.entries.firstOrNull { it.name.equals(c.getString(1), true) } ?: continue
                        t.seed(ScreenSpan(c.getLong(0), kind, c.getString(2), c.getLong(3), if (c.isNull(4)) null else c.getLong(4), c.getLong(5), null, c.getLong(6), null))
                    }
                }
            }
        }
    }

    private fun applyScreen(db: SQLiteDatabase, sessionId: Long, changes: List<ScreenChange>) {
        for (c in changes) when (c) {
            is ScreenChange.Open -> c.span.let {
                db.execSQL(
                    "INSERT INTO screens(session_id,id,kind,name,obj_id,parent_id,start_ts,end_ts,start_seq,end_seq) " +
                        "VALUES(?,?,?,?,?,?,?,NULL,?,NULL)",
                    arrayOf<Any?>(sessionId, it.id, it.kind.name.lowercase(), it.name, it.objId, it.parentId, it.startTs, it.startSeq),
                )
            }
            is ScreenChange.Close -> db.execSQL(
                "UPDATE screens SET end_ts=?, end_seq=? WHERE session_id=? AND id=?", arrayOf<Any>(c.endTs, c.endSeq, sessionId, c.id),
            )
        }
    }

    /**
     * Cierra los tramos que quedaron abiertos: con el tracker vivo, al último `ts` visto; los huérfanos (proceso muerto,
     * transacción revertida) al mayor `ts` de la sesión. `end_seq` = eventos de traza grabados.
     */
    private fun closeOpenScreens(db: SQLiteDatabase, sessionId: Long) {
        val eventSeq = db.rawQuery("SELECT COALESCE(MAX(seq),0) FROM events WHERE session_id=?", arrayOf("$sessionId"))
            .use { it.moveToFirst(); it.getLong(0) }
        // El último tramo dura hasta lo último que se vio de la sesión: tracker, último evento o último gancho.
        fun lastTs(table: String) = db.rawQuery("SELECT ts FROM $table WHERE session_id=? ORDER BY seq DESC LIMIT 1", arrayOf("$sessionId"))
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val tracker = synchronized(trackers) { trackers.remove(sessionId) }
        val endTs = maxOf(tracker?.lastTs ?: 0L, lastTs("events"), lastTs("hooks"))
        tracker?.let { applyScreen(db, sessionId, it.closeAll(endTs, eventSeq)) }
        db.execSQL(
            "UPDATE screens SET end_ts=max(start_ts, ?), end_seq=? WHERE session_id=? AND end_ts IS NULL",
            arrayOf<Any>(endTs, eventSeq, sessionId),
        )
    }

    /** Tramos abiertos ahora (sin tope por antigüedad, a diferencia de [screens]). */
    fun openScreens(sessionId: Long): List<ScreenSpan> = screens(sessionId, Int.MAX_VALUE, onlyOpen = true)

    fun screens(sessionId: Long, limit: Int = 500, onlyOpen: Boolean = false): List<ScreenSpan> = readableDatabase.rawQuery(
        "SELECT id, kind, name, obj_id, parent_id, start_ts, end_ts, start_seq, end_seq FROM screens " +
            "WHERE session_id=?" + (if (onlyOpen) " AND end_ts IS NULL" else "") + " ORDER BY id DESC LIMIT ?",
        arrayOf("$sessionId", "$limit"),
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val kind = ScreenKind.entries.firstOrNull { it.name.equals(c.getString(1), true) } ?: continue  // tipo de una versión futura
                add(
                    ScreenSpan(
                        c.getLong(0), kind, c.getString(2), c.getLong(3), if (c.isNull(4)) null else c.getLong(4), c.getLong(5),
                        if (c.isNull(6)) null else c.getLong(6), c.getLong(7), if (c.isNull(8)) null else c.getLong(8),
                    ),
                )
            }
        }
    }.reversed()  // los ÚLTIMOS [limit] tramos, en orden cronológico

    fun appendMarks(sessionId: Long, marks: List<UiMark>) {
        if (marks.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            var seq = db.rawQuery("SELECT COALESCE(MAX(seq),0) FROM ui_marks WHERE session_id=?", arrayOf("$sessionId"))
                .use { it.moveToFirst(); it.getLong(0) }
            db.compileStatement(
                "INSERT INTO ui_marks(session_id,seq,ts,kind,cls,view_id,text,bounds,trace_seq) VALUES(?,?,?,?,?,?,?,?,?)",
            ).use { st ->
                for (m in marks) {
                    st.clearBindings(); st.bindLong(1, sessionId); st.bindLong(2, ++seq); st.bindLong(3, m.ts)
                    st.bindLong(4, m.kind.toLong()); st.bindString(5, m.cls); st.bindString(6, m.viewId)
                    st.bindString(7, m.text); st.bindString(8, m.bounds); st.bindLong(9, m.traceSeq); st.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun marks(sessionId: Long, afterSeq: Long, limit: Int): List<Pair<Long, UiMark>> = readableDatabase.rawQuery(
        "SELECT seq, ts, kind, cls, view_id, text, bounds, trace_seq FROM ui_marks WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?",
        arrayOf("$sessionId", "$afterSeq", "$limit"),
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                add(c.getLong(0) to UiMark(c.getLong(1), c.getInt(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6), c.getLong(7)))
            }
        }
    }

    /** Los últimos [limit] toques (clic y clic largo, no las marcas de ventana), en orden cronológico. */
    fun recentTaps(sessionId: Long, limit: Int): List<UiMark> = readableDatabase.rawQuery(
        "SELECT ts, kind, cls, view_id, text, bounds, trace_seq FROM ui_marks WHERE session_id=? AND kind>0 ORDER BY seq DESC LIMIT ?",
        arrayOf("$sessionId", "$limit"),
    ).use { c ->
        buildList { while (c.moveToNext()) add(UiMark(c.getLong(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getLong(6))) }
    }.reversed()

    fun closeSession(sessionId: Long, endedAt: Long, dropped: Long) {
        closeOpenScreens(writableDatabase, sessionId)
        writableDatabase.execSQL(
            "UPDATE sessions SET ended_at=?, dropped=?, " +
                "event_count=(SELECT COALESCE(MAX(seq),0) FROM events WHERE session_id=?), " +
                "hook_count=(SELECT COALESCE(MAX(seq),0) FROM hooks WHERE session_id=?) WHERE id=?",
            arrayOf<Any>(endedAt, dropped, sessionId, sessionId, sessionId),
        )
        if (indexObjects) indexer.kick(sessionId)
        kickAnalysis(sessionId)  // vaciado final del análisis de la sesión que cierra
    }

    /**
     * Cierra las sesiones que quedaron abiertas (ended_at NULL) por un proceso que murió: el servicio lo llama al
     * arrancar, antes de grabar nada, con las que siguen vivas en [alive]. Devuelve cuántas cerró.
     */
    fun closeOrphans(endedAt: Long, alive: Set<Long> = emptySet()): Int {
        val db = writableDatabase
        val ids = db.rawQuery("SELECT id FROM sessions WHERE ended_at IS NULL", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
            .filter { it !in alive }
        for (id in ids) {
            closeOpenScreens(db, id)
            db.execSQL(
                "UPDATE sessions SET ended_at=?, event_count=(SELECT COALESCE(MAX(seq),0) FROM events WHERE session_id=?), " +
                    "hook_count=(SELECT COALESCE(MAX(seq),0) FROM hooks WHERE session_id=?) WHERE id=? AND ended_at IS NULL",
                arrayOf<Any>(endedAt, id, id, id),
            )
        }
        if (indexObjects) ids.forEach { indexer.kick(it) }
        return ids.size
    }

    /** `started_at` de una sesión (null si no existe), sin listar todas. */
    fun startedAt(sessionId: Long): Long? = readableDatabase.rawQuery("SELECT started_at FROM sessions WHERE id=?", arrayOf("$sessionId"))
        .use { if (it.moveToFirst()) it.getLong(0) else null }

    fun sessions(): List<SessionInfo> = readableDatabase.rawQuery(
        "SELECT s.id, s.name, s.version_name, s.pid, s.started_at, s.ended_at, s.dropped, s.event_count, s.hook_count, s.native_libs, s.imported_from, s.obj_index " +
            "FROM sessions s ORDER BY s.started_at DESC, s.id DESC",
        null,
    ).use { c ->
        buildList {
            while (c.moveToNext()) add(
                SessionInfo(
                    c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4),
                    if (c.isNull(5)) null else c.getLong(5), c.getLong(7), c.getLong(6), c.getLong(8),
                    c.getString(9), c.getString(10), c.getInt(11) != 0,
                ),
            )
        }
    }

    fun events(sessionId: Long, afterSeq: Long, limit: Int): List<EventRow> = readableDatabase.rawQuery(
        "SELECT seq, kind, ts, tid, depth, key, threw, payload FROM events WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?",
        arrayOf("$sessionId", "$afterSeq", "$limit"),
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val ts = c.getLong(2); val tid = c.getInt(3); val depth = c.getInt(4); val key = c.getLong(5)
                val payload = c.getBlob(7)
                val msg = when (c.getInt(1)) {
                    KIND_ENTER -> AgentMessage.Enter(ts, tid, depth, key, ValueCodec.decodeList(payload))
                    KIND_EXIT -> AgentMessage.Exit(ts, tid, depth, key, c.getInt(6) != 0, ValueCodec.decode(payload))
                    else -> null  // tipo de evento de una versión futura: se salta
                }
                if (msg != null) add(EventRow(c.getLong(0), msg))
            }
        }
    }

    fun hookDefs(sessionId: Long): Map<Int, AgentMessage.HookDef> = readableDatabase.rawQuery(
        "SELECT hook_id, category, name FROM hook_defs WHERE session_id=?", arrayOf("$sessionId"),
    ).use { c ->
        buildMap { while (c.moveToNext()) put(c.getInt(0), AgentMessage.HookDef(c.getInt(0), c.getString(1), c.getString(2))) }
    }

    private fun categoryOf(db: SQLiteDatabase, sessionId: Long, hookId: Int): String =
        db.rawQuery("SELECT category FROM hook_defs WHERE session_id=? AND hook_id=?", arrayOf("$sessionId", "$hookId"))
            .use { if (it.moveToFirst()) it.getString(0) else "" }

    /**
     * Ganchos con `seq > afterSeq` en orden; [category] filtra por la categoría de su `HOOK_DEF` (null = todos).
     * Devuelve como máximo [limit] (tope [MAX_HOOK_PAGE]) filas y, además, las que quepan en ~[HOOK_PAGE_BYTES] de
     * payload (mínimo una): en Android un CursorWindow son ~2 MB y una fila mayor lanzaría. Quien pagina debe
     * continuar desde el último `seq` devuelto, no desde `afterSeq + limit`.
     */
    fun hooks(sessionId: Long, afterSeq: Long, limit: Int, category: String? = null): List<HookRow> {
        val n = limit.coerceIn(0, MAX_HOOK_PAGE)
        if (n == 0) return emptyList()
        val where = hooksWhere(category)
        val base = buildList { add("$sessionId"); add("$afterSeq"); if (category != null) add(category) }
        val db = readableDatabase
        // 1) tamaños (length() de un BLOB no lo lee): se corta la página por bytes.
        var last = afterSeq
        var bytes = 0L
        var count = 0
        db.rawQuery("SELECT seq, length(payload) FROM ${hooksFrom(category)} WHERE $where ORDER BY seq LIMIT $n", base.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val len = c.getLong(1)
                if (count > 0 && bytes + len > HOOK_PAGE_BYTES) break
                bytes += len; count++; last = c.getLong(0)
            }
        }
        if (count == 0) return emptyList()
        // 2) payloads de esa página (mismo índice, acotado por seq <= last).
        return db.rawQuery(
            "SELECT seq, ts, tid, hook_id, phase, obj_id, payload FROM ${hooksFrom(category)} WHERE $where AND seq<=? ORDER BY seq",
            (base + "$last").toTypedArray(),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        HookRow(
                            c.getLong(0),
                            AgentMessage.Hook(
                                c.getLong(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getLong(5),
                                ValueCodec.decodeList(c.getBlob(6)),
                            ),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Ganchos de [category] con `minSeq <= seq < beforeSeq` del más nuevo al más viejo, como máximo [limit] (<= 128:
     * un CursorWindow son ~2 MB); [hookId]/[objId] filtran por gancho y objeto. Para leer "lo último" sin cargar la sesión.
     */
    fun hooksBefore(sessionId: Long, beforeSeq: Long, minSeq: Long, limit: Int, category: String, hookId: Int? = null, objId: Long? = null): List<HookRow> {
        val n = limit.coerceIn(0, 128)
        if (n == 0) return emptyList()
        // Estado con gancho y objeto: índice parcial exacto (la categoría va como literal para que el planificador pueda usarlo).
        val stateObj = hookId != null && objId != null && category == "state"
        val args = arrayListOf("$sessionId")
        if (!stateObj) args += category
        args += "$minSeq"; args += "$beforeSeq"
        var extra = ""
        if (hookId != null) { extra += " AND hook_id=?"; args += "$hookId" }
        if (objId != null) { extra += " AND obj_id=?"; args += "$objId" }
        val from = when {
            stateObj -> "hooks INDEXED BY idx_hooks_state_obj_seq"
            // Con hookId, por (session_id, hook_id, seq): un gancho sin eventos recientes no recorre toda la categoría (I5).
            hookId != null -> "hooks INDEXED BY idx_hooks_session_hook_seq"
            else -> hooksFrom(category)
        }
        return readableDatabase.rawQuery(
            "SELECT seq, ts, tid, hook_id, phase, obj_id, payload FROM $from " +
                "WHERE session_id=? AND ${if (stateObj) "category='state'" else "category=?"} AND seq>=? AND seq<?$extra ORDER BY seq DESC LIMIT $n",
            args.toTypedArray(),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(HookRow(c.getLong(0), AgentMessage.Hook(c.getLong(1), c.getInt(2), c.getInt(3), c.getInt(4), c.getLong(5), ValueCodec.decodeList(c.getBlob(6)))))
                }
            }
        }
    }

    /** Ids de [category] con al menos un evento: una sola consulta, un EXISTS por definición sobre (session_id, hook_id, seq). */
    fun hookIdsWithEvents(sessionId: Long, category: String): Set<Int> = readableDatabase.rawQuery(
        "SELECT d.hook_id FROM hook_defs d WHERE d.session_id=? AND d.category=? AND EXISTS " +
            "(SELECT 1 FROM hooks h INDEXED BY idx_hooks_session_hook_seq WHERE h.session_id=d.session_id AND h.hook_id=d.hook_id)",
        arrayOf("$sessionId", category),
    ).use { c -> buildSet { while (c.moveToNext()) add(c.getInt(0)) } }

    /** Fija el plan del filtro por categoría al índice (session_id, category, seq): sin TEMP B-TREE ni escaneo. */
    internal fun hooksFrom(category: String?) = if (category != null) "hooks INDEXED BY idx_hooks_session_cat_seq" else "hooks"

    internal fun hooksWhere(category: String?) = "session_id=? AND seq>?" + (if (category != null) " AND category=?" else "")

    fun methods(sessionId: Long): Map<Long, AgentMessage.MethodDef> = readableDatabase.rawQuery(
        "SELECT key, class_sig, name, sig FROM methods WHERE session_id=?", arrayOf("$sessionId"),
    ).use { c ->
        buildMap { while (c.moveToNext()) put(c.getLong(0), AgentMessage.MethodDef(c.getLong(0), c.getString(1), c.getString(2), c.getString(3))) }
    }

    /** Métodos vistos en la sesión con rowid > [afterRow], en orden de descubrimiento (= inserción). Pair = (rowid cursor, def); el cursor se pasa de vuelta como [afterRow] para leer solo lo nuevo. */
    // rowid global y monótono entre sesiones: no cambiar a ids por-sesión (rompería el cursor cross-sesión de methods-live).
    fun methodsSince(sessionId: Long, afterRow: Long, limit: Int): List<Pair<Long, AgentMessage.MethodDef>> = readableDatabase.rawQuery(
        "SELECT rowid, key, class_sig, name, sig FROM methods WHERE session_id=? AND rowid>? ORDER BY rowid LIMIT ?", arrayOf("$sessionId", "$afterRow", "$limit"),
    ).use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0) to AgentMessage.MethodDef(c.getLong(1), c.getString(2), c.getString(3), c.getString(4))) }
    }

    fun threads(sessionId: Long): Map<Int, String> = readableDatabase.rawQuery(
        "SELECT tid, name FROM threads WHERE session_id=?", arrayOf("$sessionId"),
    ).use { c ->
        buildMap { while (c.moveToNext()) put(c.getInt(0), c.getString(1)) }
    }

    fun rename(sessionId: Long, name: String) {
        writableDatabase.update("sessions", ContentValues().apply { put("name", name) }, "id=?", arrayOf("$sessionId"))
    }

    /**
     * Poda: conserva las [keep] sesiones cerradas más recientes; borra (vía [delete]) las más viejas salvo las
     * renombradas por el usuario (nombre distinto del de [openSession]) y las importadas. La viva (ended_at NULL) nunca entra.
     * Llamar fuera del hilo de grabación. Devuelve cuántas borró.
     */
    fun pruneOldSessions(keep: Int = MAX_SESSIONS_PER_APP): Int {
        val ids = readableDatabase.rawQuery(
            "SELECT id FROM sessions WHERE ended_at IS NOT NULL ORDER BY started_at DESC, id DESC LIMIT -1 OFFSET ? ",
            arrayOf("$keep"),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        var n = 0
        for (id in ids) {
            val auto = readableDatabase.rawQuery(
                "SELECT 1 FROM sessions WHERE id=? AND imported_from IS NULL AND name = 'Sesión ' || version_name || ' · pid ' || pid",
                arrayOf("$id"),
            ).use { it.moveToFirst() }
            if (auto) { delete(id); n++ }
        }
        return n
    }

    /**
     * Borra los eventos por lotes (una transacción cada uno) para que el grabador pueda intercalar escrituras. Toma el
     * candado del indexador de la sesión: ningún lote del indexador entra entre los borrados.
     */
    fun delete(sessionId: Long) {
        captureNames.remove(sessionId)
        stopIndexers(sessionId)
        val db = writableDatabase
        synchronized(indexLock(sessionId)) {
            for (table in listOf("hooks", "events") + MEM_TABLES + ANA_TABLES) {
                // Las capturas llevan copias de hasta 60 KB: lotes chicos para no retener el bloqueo de escritura.
                val batch = if (table == "captures" || table == "capture_text") DELETE_BATCH_CAPTURES else DELETE_BATCH
                while (WriteHold.measured {
                        db.delete(table, "rowid IN (SELECT rowid FROM $table WHERE session_id=? LIMIT $batch)", arrayOf("$sessionId"))
                    } > 0
                ) Unit
            }
            while (WriteHold.measured {
                    db.delete("obj_refs", "(session_id,hash,src,seq,role) IN (SELECT session_id,hash,src,seq,role FROM obj_refs WHERE session_id=? LIMIT $DELETE_BATCH)", arrayOf("$sessionId"))
                } > 0
            ) Unit
            synchronized(trackers) { trackers.remove(sessionId) }
            // Fila y FTS en una transacción corta: borrar la fila y RENOMBRAR la FTS (barato; el DROP de una FTS grande
            // retiene la escritura cientos de ms, I1). El indexador revisa la fila dentro de su propia transacción.
            WriteHold.measured {
                db.beginTransaction()
                try {
                    db.delete("sessions", "id=?", arrayOf("$sessionId"))
                    AnalysisSchema.renameValFtsToGone(db, sessionId)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            AnalysisSchema.sweepGone(db)  // vacía la FTS renombrada por lotes y la suelta (ya barato)
            shotsDir(sessionId).deleteRecursively()
        }
        indexLocks.remove(sessionId)
    }

    /**
     * Registro por sesión de indexadores de análisis: UNA instancia por sesión (`getOrPut`). El servicio arranca el de
     * la sesión viva; las consultas (`find-value`, perfil, toques) piden el de esa sesión en vez de construir el suyo,
     * así el `mutex` por instancia serializa `reset`+`write` del servicio y de una consulta sobre la MISMA FTS (si no,
     * una borra la tabla que la otra llena, o se duplican docids). `delete`/`close` lo detienen y lo quitan del registro.
     */
    private val analysisIndexers = HashMap<Long, com.lordmacu.inspector.analysis.AnalysisIndexer>()

    fun analysisIndexer(sessionId: Long): com.lordmacu.inspector.analysis.AnalysisIndexer = synchronized(analysisIndexers) {
        analysisIndexers.getOrPut(sessionId) { com.lordmacu.inspector.analysis.AnalysisIndexer(this, sessionId) }
    }

    internal fun stopIndexers(sessionId: Long?) {
        val l = synchronized(analysisIndexers) {
            if (sessionId == null) analysisIndexers.values.toList().also { analysisIndexers.clear() }
            else analysisIndexers.remove(sessionId)?.let { listOf(it) } ?: emptyList()
        }
        l.forEach { it.stop(deleted = sessionId != null) }
    }

    /**
     * El indexador se saca a sí mismo del registro al terminar una sesión CERRADA y completa (I1): así el mapa queda
     * acotado a ~las sesiones vivas. Solo quita [instance] si sigue siendo la del registro (otra ya pudo reemplazarla).
     */
    internal fun releaseIndexer(sessionId: Long, instance: com.lordmacu.inspector.analysis.AnalysisIndexer) =
        synchronized(analysisIndexers) { if (analysisIndexers[sessionId] === instance) analysisIndexers.remove(sessionId) }

    /** Borra `net_x`/`async_edges` de la sesión por lotes de [DELETE_BATCH] (cada uno su transacción corta, medida): el `reset` del indexador no retiene la escritura. */
    internal fun deleteAnalysisRowsBatched(sessionId: Long) {
        val db = writableDatabase
        for (table in listOf("net_x", "async_edges")) {
            while (true) {
                val removed = WriteHold.measured {
                    db.delete(table, "rowid IN (SELECT rowid FROM $table WHERE session_id=? LIMIT $DELETE_BATCH)", arrayOf("$sessionId"))
                }
                if (removed == 0) break
            }
        }
    }

    companion object {
        /** Migración escalonada entre versiones del esquema. */
        fun upgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                if (!hasColumn(db, "sessions", "event_count")) {
                    db.execSQL("ALTER TABLE sessions ADD COLUMN event_count INTEGER NOT NULL DEFAULT 0")
                }
                // Un duplicado (no debería haberlo) impediría crear el índice único: se queda la primera fila.
                db.execSQL("DELETE FROM events WHERE rowid NOT IN (SELECT MIN(rowid) FROM events GROUP BY session_id, seq)")
                db.execSQL("DROP INDEX IF EXISTS idx_events_session_seq")
                db.execSQL("CREATE UNIQUE INDEX idx_events_session_seq ON events(session_id, seq)")
                db.execSQL(
                    "UPDATE sessions SET event_count=(SELECT COALESCE(MAX(seq),0) FROM events e WHERE e.session_id=sessions.id)",
                )
            }
            if (oldVersion < 3) {
                if (!hasColumn(db, "sessions", "hook_count")) {
                    db.execSQL("ALTER TABLE sessions ADD COLUMN hook_count INTEGER NOT NULL DEFAULT 0")
                }
                createHookTables(db)
            }
            if (oldVersion < 4) createScreenTables(db)
            if (oldVersion < 5) {
                if (!hasColumn(db, "sessions", "native_libs")) db.execSQL("ALTER TABLE sessions ADD COLUMN native_libs TEXT")
                if (!hasColumn(db, "sessions", "imported_from")) db.execSQL("ALTER TABLE sessions ADD COLUMN imported_from TEXT")
                // 0 = sin indexar: las sesiones migradas se indexan a pedido con ObjectIndex.backfill.
                if (!hasColumn(db, "sessions", "obj_index")) db.execSQL("ALTER TABLE sessions ADD COLUMN obj_index INTEGER NOT NULL DEFAULT 0")
                // Marcas de agua del indexador (último seq indexado de events / hooks).
                if (!hasColumn(db, "sessions", "obj_idx_ev")) db.execSQL("ALTER TABLE sessions ADD COLUMN obj_idx_ev INTEGER NOT NULL DEFAULT 0")
                if (!hasColumn(db, "sessions", "obj_idx_hk")) db.execSQL("ALTER TABLE sessions ADD COLUMN obj_idx_hk INTEGER NOT NULL DEFAULT 0")
                createObjTables(db)
            }
            if (oldVersion < 6) createMemTables(db)
            if (oldVersion < 7) {
                // Bases v6 de desarrollo (v6 nunca se publicó) pueden carecer de `captures.summary`: sin ella, cada
                // INSERT de capturas revierte todo el lote del grabador. La PK de `alloc_rows` también cambió en la 7b
                // pero ALTER no la arregla: en el emulador sigue valiendo `pm clear` para esos datos.
                if (!hasColumn(db, "captures", "summary")) db.execSQL("ALTER TABLE captures ADD COLUMN summary TEXT NOT NULL DEFAULT ''")
                AnalysisSchema.upgrade(db)
            }
            if (oldVersion < 8) createIvTables(db)
            if (oldVersion < 9) createMethodsIndex(db)
        }

        /** v9: methodsSince (WHERE session_id AND rowid>? ORDER BY rowid) sin TEMP B-TREE. Idempotente. */
        private fun createMethodsIndex(db: SQLiteDatabase) =
            db.execSQL("CREATE INDEX IF NOT EXISTS methods_session ON methods(session_id)")

        /** Esquema completo vigente (bases nuevas, exportación, fixtures). */
        fun createSchema(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, version_name TEXT NOT NULL, " +
                    "pid INTEGER NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER, dropped INTEGER NOT NULL DEFAULT 0, " +
                    "event_count INTEGER NOT NULL DEFAULT 0, hook_count INTEGER NOT NULL DEFAULT 0, " +
                    "native_libs TEXT, imported_from TEXT, obj_index INTEGER NOT NULL DEFAULT 0, " +
                    "obj_idx_ev INTEGER NOT NULL DEFAULT 0, obj_idx_hk INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL(
                "CREATE TABLE methods(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "key INTEGER NOT NULL, class_sig TEXT NOT NULL, name TEXT NOT NULL, sig TEXT NOT NULL, PRIMARY KEY(session_id, key))",
            )
            db.execSQL(
                "CREATE TABLE threads(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "tid INTEGER NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, tid))",
            )
            db.execSQL(
                "CREATE TABLE events(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, " +
                    "kind INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, depth INTEGER NOT NULL, key INTEGER NOT NULL, " +
                    "threw INTEGER NOT NULL DEFAULT 0, payload BLOB NOT NULL)",
            )
            db.execSQL("CREATE UNIQUE INDEX idx_events_session_seq ON events(session_id, seq)")
            createHookTables(db)
            createScreenTables(db)
            createObjTables(db)
            createMemTables(db)
            AnalysisSchema.upgrade(db)
            createIvTables(db)
            createMethodsIndex(db)
        }

        /** Tablas de intervención (v8). Solo crea: idempotente. `spec` = JSON con claves en inglés. */
        private fun createIvTables(db: SQLiteDatabase) {
            val fk = "session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE"
            for (sql in listOf(
                // kind: bp | rule | net; un id puede reusarse en la misma sesión (de ahí created_ts en la clave); removed_ts null = vigente
                "iv_rules($fk, id INTEGER NOT NULL, kind TEXT NOT NULL, spec TEXT NOT NULL, created_ts INTEGER NOT NULL, " +
                    "removed_ts INTEGER, PRIMARY KEY(session_id, id, created_ts))",
                "iv_log($fk, seq INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, kind INTEGER NOT NULL, " +
                    "rule_id INTEGER NOT NULL, obj_id INTEGER NOT NULL, detail TEXT NOT NULL, PRIMARY KEY(session_id, seq))",
                "iv_parks($fk, park_id INTEGER NOT NULL, bp_id INTEGER NOT NULL, tid INTEGER NOT NULL, thread_name TEXT NOT NULL, " +
                    "reason INTEGER NOT NULL, since INTEGER NOT NULL, timeout_ms INTEGER NOT NULL, this_handle INTEGER NOT NULL, " +
                    "frames TEXT NOT NULL, resumed_ts INTEGER, resume_reason INTEGER, PRIMARY KEY(session_id, park_id))",
            )) db.execSQL("CREATE TABLE IF NOT EXISTS $sql")
        }

        /** Tablas de memoria y capturas (v6). Solo crea: idempotente. Las de `captures` las llena la Task 8b. */
        private fun createMemTables(db: SQLiteDatabase) {
            val fk = "session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE"
            for (sql in listOf(
                "heap_histos($fk, id INTEGER NOT NULL, ts INTEGER NOT NULL, trace_seq INTEGER NOT NULL, objects INTEGER NOT NULL, " +
                    "bytes INTEGER NOT NULL, pause_ns INTEGER NOT NULL, PRIMARY KEY(session_id, id))",
                "heap_histo_rows($fk, histo_id INTEGER NOT NULL, class_sig TEXT NOT NULL, count INTEGER NOT NULL, " +
                    "bytes INTEGER NOT NULL, PRIMARY KEY(session_id, histo_id, class_sig))",
                // kind 0 objeto, 1 vista de estáticos; `fields` = ValueCodec.encodeList, `meta` = JSON {n:[nombres],t:[tipos]}
                "heap_objects($fk, id INTEGER NOT NULL, ts INTEGER NOT NULL, handle INTEGER NOT NULL, class_sig TEXT NOT NULL, " +
                    "hash INTEGER NOT NULL, size INTEGER NOT NULL, kind INTEGER NOT NULL DEFAULT 0, array_len INTEGER, " +
                    "from_idx INTEGER NOT NULL DEFAULT 0, fields BLOB NOT NULL, meta TEXT NOT NULL, PRIMARY KEY(session_id, id))",
                "alloc_runs($fk, id INTEGER NOT NULL, start_ts INTEGER NOT NULL, end_ts INTEGER NOT NULL, duration_ns INTEGER NOT NULL, " +
                    "sample_every INTEGER NOT NULL, total_count INTEGER NOT NULL, total_bytes INTEGER NOT NULL, " +
                    "sampled INTEGER NOT NULL, lost INTEGER NOT NULL, PRIMARY KEY(session_id, id))",
                // frames = '' en las filas por clase; JSON [[cls,método,línea,pc],…] en las de sitio
                "alloc_rows($fk, run_id INTEGER NOT NULL, idx INTEGER NOT NULL, class_sig TEXT NOT NULL, frames TEXT NOT NULL, " +
                    "count INTEGER NOT NULL, bytes INTEGER NOT NULL, PRIMARY KEY(session_id, run_id, idx))",
                // mode: 0 exacto, 1 ignora mayúsculas, 2 hex
                "heap_text_searches($fk, id INTEGER NOT NULL, ts INTEGER NOT NULL, pattern TEXT NOT NULL, where_mask INTEGER NOT NULL, " +
                    "mode INTEGER NOT NULL, pause_ns INTEGER NOT NULL, total INTEGER NOT NULL, truncated INTEGER NOT NULL, " +
                    "PRIMARY KEY(session_id, id))",
                // kind = banderas: 1 corte antes, 2 corte después, 4 retenedores parciales; start_off/end_off = coincidencia en el extracto
                "heap_text_hits($fk, search_id INTEGER NOT NULL, idx INTEGER NOT NULL, handle INTEGER NOT NULL, class_sig TEXT NOT NULL, " +
                    "hash INTEGER NOT NULL, size INTEGER NOT NULL, array_len INTEGER, from_idx INTEGER NOT NULL DEFAULT 0, " +
                    "kind INTEGER NOT NULL, start_off INTEGER NOT NULL, end_off INTEGER NOT NULL, excerpt BLOB NOT NULL, " +
                    "retainers TEXT NOT NULL, PRIMARY KEY(session_id, search_id, idx))",
                "captures($fk, id INTEGER NOT NULL, ts INTEGER NOT NULL, tid INTEGER NOT NULL, hook_id INTEGER NOT NULL, " +
                    "name TEXT NOT NULL, sig TEXT NOT NULL, phase INTEGER NOT NULL, omitted INTEGER NOT NULL DEFAULT 0, " +
                    "truncated INTEGER NOT NULL DEFAULT 0, flags INTEGER NOT NULL DEFAULT 0, copies BLOB NOT NULL, summary TEXT NOT NULL DEFAULT '', PRIMARY KEY(session_id, id))",
                // omitidas/recortadas ACUMULADAS por gancho de captura (las manda el agente en cada HOOK y en el resumen de 1 s)
                "capture_hooks($fk, hook_id INTEGER NOT NULL, name TEXT NOT NULL, omitted INTEGER NOT NULL, trimmed INTEGER NOT NULL, " +
                    "PRIMARY KEY(session_id, hook_id))",
                "capture_text($fk, capture_id INTEGER NOT NULL, path TEXT NOT NULL, text_lc TEXT NOT NULL, " +
                    "PRIMARY KEY(session_id, capture_id, path))",
            )) db.execSQL("CREATE TABLE IF NOT EXISTS $sql")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_heap_objects_class ON heap_objects(session_id, class_sig)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_heap_text_hits_class ON heap_text_hits(session_id, class_sig)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_captures_name ON captures(session_id, name, id)")
        }

        /** Tablas de pantallas (v4). Solo crea: una migración desde v3 no toca nada existente. */
        private fun createScreenTables(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS screens(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "id INTEGER NOT NULL, kind TEXT NOT NULL, name TEXT NOT NULL, obj_id INTEGER NOT NULL, parent_id INTEGER, " +
                    "start_ts INTEGER NOT NULL, end_ts INTEGER, start_seq INTEGER NOT NULL, end_seq INTEGER, PRIMARY KEY(session_id, id))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS ui_marks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "seq INTEGER NOT NULL, ts INTEGER NOT NULL, kind INTEGER NOT NULL, cls TEXT NOT NULL, view_id TEXT NOT NULL, " +
                    "text TEXT NOT NULL, bounds TEXT NOT NULL, trace_seq INTEGER NOT NULL, PRIMARY KEY(session_id, seq))",
            )
        }

        /** Tablas de ganchos (v3). `hooks.seq` es correlativo desde 1 por sesión, independiente del de `events`. */
        private fun createHookTables(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS hook_defs(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "hook_id INTEGER NOT NULL, category TEXT NOT NULL, name TEXT NOT NULL, PRIMARY KEY(session_id, hook_id))",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS hooks(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, seq INTEGER NOT NULL, " +
                    "ts INTEGER NOT NULL, tid INTEGER NOT NULL, hook_id INTEGER NOT NULL, phase INTEGER NOT NULL, " +
                    "obj_id INTEGER NOT NULL, category TEXT NOT NULL DEFAULT '', payload BLOB NOT NULL)",
            )
            // Bases v3 de un commit anterior (sin `category`) o tablas previas: se añade la columna y se rellena
            // desde hook_defs ANTES de crear el índice que la usa.
            if (!hasColumn(db, "hooks", "category")) {
                db.execSQL("ALTER TABLE hooks ADD COLUMN category TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "UPDATE hooks SET category=COALESCE((SELECT d.category FROM hook_defs d " +
                        "WHERE d.session_id=hooks.session_id AND d.hook_id=hooks.hook_id), '')",
                )
            }
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_hooks_session_seq ON hooks(session_id, seq)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_hooks_session_hook_seq ON hooks(session_id, hook_id, seq)")
            // `category` está desnormalizada en cada fila (se copia del HOOK_DEF al insertar): el filtro por categoría
            // pagina por este índice, ya ordenado por seq, sin JOIN ni TEMP B-TREE.
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_hooks_session_cat_seq ON hooks(session_id, category, seq)")
            // Valor anterior de una vigilancia (estado en vivo): último evento de (gancho, objeto) antes de un seq, sin ventana.
            // Parcial: solo las filas de estado pagan el índice. onOpen lo crea en bases que ya existían.
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_hooks_state_obj_seq ON hooks(session_id, hook_id, obj_id, seq) WHERE category='state'")
        }

        private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                var found = false
                while (c.moveToNext()) if (c.getString(1) == column) found = true
                found
            }

        /** Tablas del índice de objetos y capturas (v5). Solo crea: idempotente. */
        private fun createObjTables(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS obj_refs(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "hash INTEGER NOT NULL, src INTEGER NOT NULL, seq INTEGER NOT NULL, role INTEGER NOT NULL, " +
                    "PRIMARY KEY(session_id, hash, src, seq, role)) WITHOUT ROWID",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS ui_snapshots(session_id INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, " +
                    "id INTEGER NOT NULL, ts INTEGER NOT NULL, trace_seq INTEGER NOT NULL, screen TEXT, tree BLOB, png TEXT, " +
                    "PRIMARY KEY(session_id, id))",
            )
        }

        const val SCHEMA_VERSION = 9
        /** Sesiones cerradas que se conservan por app; las renombradas/importadas no cuentan para borrar. */
        const val MAX_SESSIONS_PER_APP = 20
        const val SCREEN_CATEGORY = "screen"
        const val KIND_ENTER = 0
        const val KIND_EXIT = 1
        const val MAX_HOOK_PAGE = 500
        const val HOOK_PAGE_BYTES = 1_500_000L
        const val DELETE_BATCH = 50_000
        const val DELETE_BATCH_CAPTURES = 500
        /** Tablas v6 con rowid: se vacían por lotes al borrar la sesión. */
        val MEM_TABLES = listOf(
            "heap_histo_rows", "heap_histos", "heap_objects", "alloc_rows", "alloc_runs", "heap_text_hits", "heap_text_searches",
            "capture_text", "captures", "capture_hooks",
        )
        /** Tablas v7 del análisis (todas con rowid): igual, por lotes. La FTS `val_fts_<id>` se borra con DROP TABLE. */
        val ANA_TABLES = listOf("net_x", "async_edges", "prof_methods", "prof_nodes", "prof_jank")
    }
}

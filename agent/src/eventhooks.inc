// Seccion de EVENTOS ligeros de la tabla de ganchos (Task 5). Se incluye dentro del namespace anonimo de
// hooktable.cpp; hookTable() la concatena despues de kHooks.
//
// Valores en el orden que espera TextFormat.hookLine del Inspector: prefs (clave, valor); sql (sql, args, ms);
// log (prioridad, tag, msg); intent (accion, componente, extras); crypto.init (modo, algoritmo, clave);
// crypto.final (entrada, salida); dex.load (ruta); lib.load (nombre); exception (clase, mensaje, metodo, linea).
// Los argumentos se leen en la entrada (al retornar los registros pueden estar reutilizados): lo que el retorno
// necesita se guarda con ENTRY_*.
#define STR "Ljava/lang/String;"
#define INTENT_SIG "Landroid/content/Intent;"
#define EDITOR "android/app/SharedPreferencesImpl$EditorImpl"
#define PREFS "android/app/SharedPreferencesImpl"
#define LOGCLS "android/util/Log"
#define SQLCLS "android/database/sqlite/SQLiteConnection"
#define CIPHER "javax/crypto/Cipher"
#define MAC "javax/crypto/Mac"
#define MDIGEST "java/security/MessageDigest"
#define BDCL "dalvik/system/BaseDexClassLoader"
#define AMPROXY "android/app/IActivityManager$Stub$Proxy"
#define CTX "android/app/ContextImpl"
#define INSTR "android/app/Instrumentation"
#define EDIT_RET ")Landroid/content/SharedPreferences$Editor;"
#define PFILE "this$0.mFile.path"
#define LOGH(m, prio)                                                                                         \
  {LOGCLS, m, "(" STR STR ")I", "log", "log", {CONST_INT(prio), ARG(0), ARG(1)}, {}},                          \
  {LOGCLS, m, "(" STR STR "Ljava/lang/Throwable;)I", "log", "log", {CONST_INT(prio), ARG(0), ARG(1)}, {}}
#define PUT(m, t) {EDITOR, m, "(" STR t EDIT_RET, "prefs", "prefs.put", {ARG(0), ARG(1), FIELD(-1, PFILE, STR)}, {}}
#define GET(m, t, r) {PREFS, m, "(" STR t ")" r, "prefs", "prefs.get", {}, {ARG(0), RET(), FIELD(-1, "mFile.path", STR)}}
#define SQLH(m, r)                                                                                         \
  {SQLCLS, m, "(" STR "[Ljava/lang/Object;Landroid/os/CancellationSignal;)" r, "sql", "sql.exec", {},     \
   {ARG(0), ENTRY_ARG_TEXT(1), ELAPSED_US(), OUTCOME()}}
#define INTENT_VALUES(i) {FIELD(i, "mAction", STR), FIELD(i, "mComponent.mClass", STR), INTENT_EXTRAS(i)}
#define EXECSTART(t) \
  {INSTR, "execStartActivity", "(Landroid/content/Context;Landroid/os/IBinder;Landroid/os/IBinder;" t INTENT_SIG \
   "ILandroid/os/Bundle;)Landroid/app/Instrumentation$ActivityResult;", "intent", "intent.start", INTENT_VALUES(4), {}}
#define INITH(sig) {CIPHER, "init", sig, "crypto", "crypto.init", {ARG(0), FIELD(-1, "transformation", STR), FIELD(1, "key", "[B")}, {}}
// Mac.init(Key[, params]): la Key (SecretKeySpec para HMAC) va en arg0 (no arg1 como Cipher); algoritmo en el receptor.
#define MACINITH(sig) {MAC, "init", sig, "crypto", "crypto.init", {FIELD(-1, "algorithm", STR), FIELD(0, "key", "[B")}, {}}

const HookSpec kEventHooks[] = {
    // --- logs: Log.println_native es nativo (sin breakpoints): se enganchan los metodos Java que lo llaman ---
    LOGH("v", 2), LOGH("d", 3), LOGH("i", 4), LOGH("w", 5), LOGH("e", 6),
    {LOGCLS, "println", "(I" STR STR ")I", "log", "log", {ARG(0), ARG(1), ARG(2)}, {}},
    {LOGCLS, "w", "(" STR "Ljava/lang/Throwable;)I", "log", "log", {CONST_INT(5), ARG(0), ARG(1)}, {}},
    {LOGCLS, "wtf", "(" STR STR ")I", "log", "log", {CONST_INT(7), ARG(0), ARG(1)}, {}},
    {LOGCLS, "wtf", "(" STR STR "Ljava/lang/Throwable;)I", "log", "log", {CONST_INT(7), ARG(0), ARG(1)}, {}},
    {LOGCLS, "wtf", "(" STR "Ljava/lang/Throwable;)I", "log", "log", {CONST_INT(7), ARG(0), ARG(1)}, {}},
    // --- SharedPreferences ---
    PUT("putString", STR), PUT("putInt", "I"), PUT("putLong", "J"), PUT("putFloat", "F"), PUT("putBoolean", "Z"),
    PUT("putStringSet", "Ljava/util/Set;"),
    GET("getString", STR, STR), GET("getInt", "I", "I"), GET("getLong", "J", "J"), GET("getFloat", "F", "F"),
    GET("getBoolean", "Z", "Z"), GET("getStringSet", "Ljava/util/Set;", "Ljava/util/Set;"),
    {EDITOR, "remove", "(" STR EDIT_RET, "prefs", "prefs.remove", {ARG(0), FIELD(-1, PFILE, STR)}, {}},
    {EDITOR, "clear", "(" EDIT_RET, "prefs", "prefs.clear", {FIELD(-1, PFILE, STR)}, {}},
    // commit()/apply(): el archivo (this$0 = SharedPreferencesImpl, mFile = File, path)
    {EDITOR, "commit", "()Z", "prefs", "prefs.commit", {FIELD(-1, PFILE, STR)}, {}},
    {EDITOR, "apply", "()V", "prefs", "prefs.commit", {FIELD(-1, PFILE, STR)}, {}},
    // --- SQLite: todas las rutas pasan por SQLiteConnection.execute*; ms = entrada -> retorno ---
    SQLH("execute", "V"), SQLH("executeForLong", "J"), SQLH("executeForString", STR), SQLH("executeForChangedRowCount", "I"),
    SQLH("executeForLastInsertedRowId", "J"),
    {SQLCLS, "executeForCursorWindow", "(" STR "[Ljava/lang/Object;Landroid/database/CursorWindow;IIZLandroid/os/CancellationSignal;)I",
     "sql", "sql.exec", {}, {ARG(0), ENTRY_ARG_TEXT(1), ELAPSED_US(), OUTCOME()}},
    {SQLCLS, "prepare", "(" STR "Landroid/database/sqlite/SQLiteStatementInfo;)V", "sql", "sql.exec", {},
     {ARG(0), CONST_NULL(), ELAPSED_US(), OUTCOME_THREW_ONLY()}},  // errores de compilacion (no such table, sintaxis)
    // --- intents: actividades (Instrumentation), broadcasts (toda variante termina en el proxy de IActivityManager)
    // y servicios (ContextImpl) ---
    EXECSTART("Landroid/app/Activity;"), EXECSTART(STR),
    {AMPROXY, "broadcastIntentWithFeature",
     "(Landroid/app/IApplicationThread;" STR INTENT_SIG STR "Landroid/content/IIntentReceiver;I" STR "Landroid/os/Bundle;[" STR "[" STR
     "[" STR "ILandroid/os/Bundle;ZZI)I", "intent", "intent.broadcast", INTENT_VALUES(2), {}},
    {AMPROXY, "broadcastIntent",
     "(Landroid/app/IApplicationThread;" INTENT_SIG STR "Landroid/content/IIntentReceiver;I" STR "Landroid/os/Bundle;[" STR
     "ILandroid/os/Bundle;ZZI)I", "intent", "intent.broadcast", INTENT_VALUES(1), {}},
    {CTX, "startServiceCommon", "(" INTENT_SIG "ZLandroid/os/UserHandle;)Landroid/content/ComponentName;", "intent",
     "intent.service", INTENT_VALUES(0), {}},
    {CTX, "bindServiceCommon",
     "(" INTENT_SIG "Landroid/content/ServiceConnection;J" STR "Landroid/os/Handler;Ljava/util/concurrent/Executor;"
     "Landroid/os/UserHandle;)Z", "intent", "intent.service", INTENT_VALUES(0), {}},
    // --- cripto: init en las sobrecargas internas (las demas delegan en ellas); doFinal (entrada, salida) ---
    INITH("(ILjava/security/Key;Ljava/security/SecureRandom;)V"),
    INITH("(ILjava/security/Key;Ljava/security/spec/AlgorithmParameterSpec;Ljava/security/SecureRandom;)V"),
    INITH("(ILjava/security/Key;Ljava/security/AlgorithmParameters;Ljava/security/SecureRandom;)V"),
    {CIPHER, "doFinal", "()[B", "crypto", "crypto.final", {}, {RET()}},
    {CIPHER, "doFinal", "([B)[B", "crypto", "crypto.final", {}, {ARG(0), RET()}},
    {CIPHER, "doFinal", "([BII)[B", "crypto", "crypto.final", {}, {ARG_BYTES(0, 1, 2), RET()}},
    {CIPHER, "doFinal", "([BII[BI)I", "crypto", "crypto.final", {}, {ARG_BYTES(0, 1, 2), RET_BYTES_FROM_ENTRY(3, 4)}},
    {CIPHER, "doFinal", "([BII[B)I", "crypto", "crypto.final", {}, {ARG_BYTES(0, 1, 2), RET_BYTES_FROM_ENTRY(3, -1)}},
    {CIPHER, "update", "([B)[B", "crypto", "crypto.update", {}, {ARG(0), RET()}},
    {CIPHER, "update", "([BII)[B", "crypto", "crypto.update", {}, {ARG_BYTES(0, 1, 2), RET()}},
    {CIPHER, "update", "([BII[B)I", "crypto", "crypto.update", {}, {ARG_BYTES(0, 1, 2), RET_BYTES_FROM_ENTRY(3, -1)}},
    {CIPHER, "update", "([BII[BI)I", "crypto", "crypto.update", {}, {ARG_BYTES(0, 1, 2), RET_BYTES_FROM_ENTRY(3, 4)}},
    // --- Mac (HMAC): init (algoritmo + clave), update (entrada), doFinal (salida). Las dos sobrecargas de init
    //     van ambas a chooseProvider (no delegan entre si), por eso se enganchan las dos. doFinal([B) NO se engancha:
    //     en libcore hace update(input) + doFinal(), que ya emiten entrada y salida (engancharla duplicaba el final) ---
    MACINITH("(Ljava/security/Key;Ljava/security/spec/AlgorithmParameterSpec;)V"),
    MACINITH("(Ljava/security/Key;)V"),
    {MAC, "update", "([B)V", "crypto", "crypto.update", {ARG(0)}, {}},
    {MAC, "update", "([BII)V", "crypto", "crypto.update", {ARG_BYTES(0, 1, 2)}, {}},
    {MAC, "doFinal", "()[B", "crypto", "crypto.final", {}, {RET()}},
    // --- MessageDigest: update (entrada), digest (salida). Sin init/clave; el algoritmo del receptor no se lee
    //     en el retorno (donde esta la salida), asi que el evento no lo trae: para algoritmo + reconstruccion usa el preset.
    //     digest([B) NO se engancha: es update(input) + digest() (mismo motivo que Mac.doFinal([B))
    //     shortcut: digest([BII)I y Mac.doFinal([BI)V escriben la salida en un buffer y no se enganchan; si hace falta, RET_BYTES_FROM_ENTRY ---
    {MDIGEST, "update", "([B)V", "crypto", "crypto.update", {ARG(0)}, {}},
    {MDIGEST, "update", "([BII)V", "crypto", "crypto.update", {ARG_BYTES(0, 1, 2)}, {}},
    {MDIGEST, "digest", "()[B", "crypto", "crypto.final", {}, {RET()}},
    // --- carga dinamica ---
    // Constructores de BaseDexClassLoader (los mas internos: DexClassLoader, PathClassLoader, InMemoryDexClassLoader y
    // cualquier subclase propia terminan en uno de ellos): ruta, o bytes restantes de los ByteBuffer.
    {BDCL, "<init>", "(" STR "Ljava/io/File;" STR "Ljava/lang/ClassLoader;Z)V", "dex", "dex.load", {ARG(0)}, {}},
    {BDCL, "<init>", "(" STR STR "Ljava/lang/ClassLoader;[Ljava/lang/ClassLoader;[Ljava/lang/ClassLoader;Z)V", "dex", "dex.load",
     {ARG(0)}, {}},
    {BDCL, "<init>", "([Ljava/nio/ByteBuffer;" STR "Ljava/lang/ClassLoader;)V", "dex", "dex.load", {BUFFER_BYTES(0)}, {}},
    {"java/lang/Runtime", "loadLibrary0", "(Ljava/lang/ClassLoader;Ljava/lang/Class;" STR ")V", "lib", "lib.load", {ARG(2)}, {}, 0, -1, markNativeDirty, nullptr, libLoadedReturn},
    {"java/lang/Runtime", "load0", "(Ljava/lang/Class;" STR ")V", "lib", "lib.load", {ARG(1)}, {}, 0, -1, markNativeDirty, nullptr, libLoadedReturn},
    // --- excepciones: las emite events.cpp desde los eventos JVMTI Exception/ExceptionCatch (ganchos "virtuales") ---
    {nullptr, nullptr, nullptr, "exception", "exception.throw", {}, {}, kHookVirtual},
    {nullptr, nullptr, nullptr, "exception", "exception.catch", {}, {}, kHookVirtual},
};

#undef STR
#undef INTENT_SIG
#undef EDITOR
#undef PREFS
#undef LOGCLS
#undef SQLCLS
#undef CIPHER
#undef MAC
#undef MDIGEST
#undef MACINITH
#undef BDCL
#undef PFILE
#undef AMPROXY
#undef CTX
#undef INSTR
#undef EDIT_RET
#undef LOGH
#undef PUT
#undef GET
#undef SQLH
#undef INTENT_VALUES
#undef EXECSTART
#undef INITH

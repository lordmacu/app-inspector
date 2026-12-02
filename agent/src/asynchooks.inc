// Seccion de TRASPASOS ENTRE HILOS de la tabla de ganchos (fase 6, spec 8c punto 1). Se incluye dentro del namespace
// anonimo de hooktable.cpp; hookTable() la concatena AL FINAL (despues de kScreenHooks): no mueve los hookId previos.
// Firmas sondeadas en Android 15 / API 35: docs/notes/2026-12-01-ganchos-async-android15.md. Todas del boot classpath.
//
// Categoria "async": arranca APAGADA (armada sin breakpoints) y la encienden START/traceFromStart (setCapture ->
// hooksSetCategoryEnabled). Lo consume app/.../analysis/AsyncPairer.kt: el PRIMER valor de cada post/run es el objeto
// que se traspasa (Message, Runnable, Thread) y se empareja por su hash.
//  - async.msg.post: entrada de MessageQueue.enqueueMessage (Message, su callback y su Handler destino).
//  - async.msg.run: entrada de Handler.dispatchMessage (Message) y su retorno (objId = hash del Handler; sin valores):
//    el cierre se asocia a la entrada abierta del mismo hilo (pila), no por hash.
//  - async.exec.post/run/done: ThreadPoolExecutor.execute / beforeExecute / afterExecute (el Runnable).
//  - async.thread.start: Thread.start (el Thread y su nombre); async.thread.begin/end: virtuales que emite agent.cpp en
//    ThreadStart/ThreadEnd con objId = hash del Thread (sin valores).
#define MQ "android/os/MessageQueue"
#define TPE "java/util/concurrent/ThreadPoolExecutor"

const HookSpec kAsyncHooks[] = {
    {MQ, "enqueueMessage", "(Landroid/os/Message;J)Z", "async", "async.msg.post",
     {ARG(0), FIELD(0, "callback", "Ljava/lang/Runnable;"), FIELD(0, "target", "Landroid/os/Handler;")}, {}},
    {"android/os/Handler", "dispatchMessage", "(Landroid/os/Message;)V", "async", "async.msg.run", {ARG(0)}, {THIS_ID()}},
    {TPE, "execute", "(Ljava/lang/Runnable;)V", "async", "async.exec.post", {ARG(0)}, {}},
    {TPE, "beforeExecute", "(Ljava/lang/Thread;Ljava/lang/Runnable;)V", "async", "async.exec.run", {ARG(1)}, {}},
    {TPE, "afterExecute", "(Ljava/lang/Runnable;Ljava/lang/Throwable;)V", "async", "async.exec.done", {ARG(0)}, {}},
    {"java/lang/Thread", "start", "()V", "async", "async.thread.start", {THIS(), FIELD(-1, "name", "Ljava/lang/String;")}, {}},
    {nullptr, nullptr, nullptr, "async", "async.thread.begin", {}, {}, kHookVirtual},
    {nullptr, nullptr, nullptr, "async", "async.thread.end", {}, {}, kHookVirtual},
};

#undef MQ
#undef TPE

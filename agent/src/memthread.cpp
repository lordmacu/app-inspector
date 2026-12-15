#include "memthread.h"

#include <atomic>

#include "alloc.h"
#include "apiclasses.h"
#include "apimethods.h"
#include "apiwire.h"
#include "handles.h"
#include "heap.h"
#include "nativehook.h"
#include "classdump.h"
#include "dexdump.h"
#include "nativeops.h"

namespace insp {

namespace {
MemSlot gSlot;
std::atomic<bool> gClear{false};

void pinCmd(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  MemReply rep(c.gen, c.reqId);
  auto h = static_cast<jlong>(c.handle);
  if (c.flags == 1) {
    switch (handlePin(ti, jni, h, c.gen)) {
      case 0: rep.status(0, 1, 0, "fijado: el GC no lo recolectará hasta unpin o hasta que cierres la sesión"); break;
      case 3: rep.status(3, 0, 0, "el objeto ya no existe (GC): fíjalo con pin o con call --pin antes de que se recolecte"); break;
      case 5: rep.status(5, 0, 0, kPinFull); break;
      default: rep.status(6, 0, 0, "una clase no se fija: no se recolecta mientras la app la use"); break;
    }
    return;
  }
  size_t n = handleUnpin(jni, c.flags == 3 ? 0 : h);
  rep.status(0, static_cast<uint32_t>(n), 0, n ? "soltado" : "no estaba fijado");
}

void dispatch(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  switch (c.type) {
    case CMD_HEAP_HISTO: heapHisto(ti, jni, c); break;
    case CMD_HEAP_FIND: heapFind(ti, jni, c); break;
    case CMD_OBJ_OPEN: objOpen(ti, jni, c); break;
    case CMD_OBJ_REFERRERS: objReferrers(ti, jni, c); break;
    case CMD_HANDLE_READ: handleRead(ti, jni, c); break;
    case CMD_ALLOC_START: allocRun(ti, jni, c); break;
    case CMD_ALLOC_STOP: MemReply(c.gen, c.reqId).status(3, 0, 0, "no hay muestreo en curso en esta conexión"); break;
    case CMD_PIN: pinCmd(ti, jni, c); break;
    case CMD_MODULES: nativeModules(c); break;
    case CMD_NATIVE_READ: nativeRead(c); break;
    case CMD_NATIVE_FIND: nativeFind(c); break;
    case CMD_NATIVE_HOOK_SET: nativeHookSet(c); break;
    case CMD_NATIVE_HOOK_CLEAR: nativeHookClear(c); break;
    case CMD_NATIVE_HOOK_LIST: nativeHookList(c); break;
    case CMD_DEX_SCAN: dexScan(c); break;
    case CMD_CLASS_DUMP: classDump(ti, jni, c); break;
    case CMD_CLASSES: classesEnum(ti, jni, c); break;
    case CMD_CLASS_METHODS: {  // 0x98 llega como MemCmd (flags = API_INHERITED, classSig); se reconstruye el ApiCmd
      ApiCmd a;
      a.type = c.type; a.reqId = c.reqId; a.gen = c.gen; a.flags = c.flags; a.classSig = c.classSig;
      apiMethods(ti, jni, a);
      break;
    }
    default: MemReply(c.gen, c.reqId).status(2, 0, 0, "no soportado por este agente"); break;
  }
}
}  // namespace

void apiBusyBegin();  // agent.cpp

void JNICALL memThreadMain(jvmtiEnv* ti, JNIEnv* jni, void*) {
  apiBusyBegin();  // su reflexion Java no debe disparar breakpoints/reglas/traza propios ni aparcar el hilo
  allocIgnoreThisThread();
  auto clear = [&] {
    try { handlesClearOld(ti, jni, emitterClientGen()); } catch (...) {}
  };
  auto run = [&](const MemCmd& c) {
    if (c.gen != emitterClientGen()) return;  // el cliente que pidio ya no esta
    try {
      if (jni->PushLocalFrame(256) == JNI_OK) {
        struct Pop { JNIEnv* j; ~Pop() { j->PopLocalFrame(nullptr); } } pop{jni};  // tambien si lanza
        dispatch(ti, jni, c);
      } else {
        jni->ExceptionClear();
        MemReply(c.gen, c.reqId).status(4, 0, 0, "sin memoria para referencias locales");
      }
    } catch (...) {  // sin memoria: se contesta y el hilo sigue
      MemReply(c.gen, c.reqId).status(4, 0, 0, "error interno (sin memoria)");
    }
    if (jni->ExceptionCheck()) jni->ExceptionClear();
  };
  for (;;) memServeOnce(gSlot, gClear, 500, clear, run);
}

bool memPost(const MemCmd& c) { return gSlot.tryPost(c); }

void memRequestClear() { gClear.store(true); }

}  // namespace insp

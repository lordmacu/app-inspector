#include "memthread.h"

#include <atomic>

#include "handles.h"
#include "heap.h"

namespace insp {

namespace {
MemSlot gSlot;
std::atomic<bool> gClear{false};

void dispatch(jvmtiEnv* ti, JNIEnv* jni, const MemCmd& c) {
  switch (c.type) {
    case CMD_HEAP_HISTO: heapHisto(ti, jni, c); break;
    case CMD_HEAP_FIND: heapFind(ti, jni, c); break;
    case CMD_OBJ_OPEN: objOpen(ti, jni, c); break;
    case CMD_OBJ_REFERRERS: objReferrers(ti, jni, c); break;
    default: MemReply(c.gen, c.reqId).status(2, 0, 0, "no soportado por este agente"); break;
  }
}
}  // namespace

void JNICALL memThreadMain(jvmtiEnv* ti, JNIEnv* jni, void*) {
  for (;;) {
    MemCmd c;
    if (gSlot.take(c, 500)) {
      if (c.gen == emitterClientGen()) {  // el cliente que pidio sigue ahi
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
      }
      gSlot.done();
    }
    if (gClear.exchange(false)) {
      try { handlesClearOld(ti, jni, emitterClientGen()); } catch (...) {}
    }
  }
}

bool memPost(const MemCmd& c) { return gSlot.tryPost(c); }

void memRequestClear() { gClear.store(true); }

}  // namespace insp

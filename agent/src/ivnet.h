#pragma once
#include <jni.h>

#include <cstddef>
#include <cstdint>
#include <string>

#include "ivwire.h"
#include "jvmti.h"

namespace insp {

// Reglas de red (fase 7, Task 5): respuestas HTTP/1.1 falsas por patron de URL y degradacion de h2 por ALPN. El estado
// puro vive en netcore.h; aqui va el pegamento JNI/JVMTI, protegido por un mutex (hilos de la app y hilo servidor).
// Sin reglas ni conexiones seguidas, ivnetActive() es false y los ganchos no entran aqui (camino libre: un atomico).

bool ivnetActive();

// --- Desde los ganchos (hooks.cpp), hilo de la app, sin excepcion ajena pendiente y dentro de un LocalFrame ---
// conn = el objeto conexion (identidad real): dos conexiones vivas con el mismo objId -> no se sirve nada (IV_EVENT 8).
// Escritura byte[] en claro (tls.write [BII y [B, tcp.write de socketWrite), en trozos: empareja con reglas y marca la conexion.
void ivnetOnWrite(JNIEnv*, uint64_t objId, const uint8_t* p, size_t n, bool tls, jobject conn = nullptr);
// Escritura NIO (engine.wrap, SocketChannelImpl.write; bytes del HOOK ya armado): no modificable, solo IV_EVENT 8 si coincide.
// lost = bytes recortados o ilegibles: la conexion queda insegura.
void ivnetOnNioWrite(JNIEnv*, uint64_t objId, const uint8_t* p, size_t n, bool tls, bool lost);
// El HOOK de una escritura se descarto (HotCap/NoFrame) o sus bytes no se pudieron leer: no se aplican reglas en esa
// conexion. objId 0 = no se sabe cual: todas las seguidas.
void ivnetOnWriteLost(uint64_t objId);
// Entrada de read([BII)I (tls.read, tcp.read de socketRead). true = ya copio el trozo en buf[off..] e hizo
// ForceEarlyReturnInt (el gancho no sigue). false = lectura real.
bool ivnetOnReadEntry(jvmtiEnv*, JNIEnv*, jthread, uint64_t objId, jbyteArray buf, jint off, jint len, jobject conn = nullptr);
// Entrada de un metodo ALPN de un socket Conscrypt. variant = metodo: 0 setSSLParameters(SSLParameters),
// 1 setApplicationProtocols(String[]), 2 setAlpnProtocols(byte[]). Quita "h2" si un patron puede coincidir con el host.
void ivnetOnAlpnEntry(jvmtiEnv*, JNIEnv*, jthread, jobject socket, int variant);

// --- Hilo servidor (despachador de intervencion) ---
// Capacidad can_force_early_return obtenida (agent.cpp, tras AddCapabilities). Sin ella IV_NET_RULE_SET responde 2.
void ivnetSetCanForceReturn(bool on);
// IV_NET_RULE_SET: status de REPLY_STATUS (0 ok, 2 sin can_force_early_return, 5 tope, 6 respuesta invalida) y mensaje.
uint8_t ivnetRuleSet(const IvCmd& cmd, std::string& msg);
// IV_NET_RULE_CLEAR: false si no existe (status 3).
bool ivnetRuleClear(uint16_t id);
// Deshacer todo / desconexion: reglas y conexiones fuera; una respuesta a medias vuelve a lecturas reales.
void ivnetClearAll();
// JavaVM para soltar las weak refs desde el hilo servidor (clear/clear-all); sin el, se sueltan en el siguiente gancho.
void ivnetSetVm(JavaVM* vm);
size_t ivnetRuleCount();
bool ivnetAlpnDegrading();   // hay reglas: el gancho ALPN puede degradar

}  // namespace insp

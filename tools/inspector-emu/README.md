# insp-emu — emulador faulting para cripto/KDF inline

Rompe cripto **inline** (KDF, derivaciones de clave, descifrados) que no se puede capturar en vivo:
perf es asíncrono (no detiene el hilo) y ptrace/inyección disparan el anti-tamper. `insp-emu`
corre la función exacta del binario en **Unicorn, en el PC**, instrucción por instrucción, sirviendo
la memoria **viva** del proceso por el `native-read` del App Inspector. Es el "single-step ranger-safe"
que on-device no existe.

## Cómo funciona
- Carga la `.so` con las direcciones de **Ghidra** (`BASE=0x100000` → `addr_emu == addr_ghidra`).
- Stubea libc (`malloc`/`memcpy`/`getrandom`/…) con un RNG **determinista** (shared computable offline).
- **Faulting**: cualquier dirección `>= dev_lo` (`0x4000000000`) se lee EN VIVO del pid con
  `inspector raw <pkg> native-read 0xADDR 4096 --pid N` (cache de páginas). Así la función corre
  contra el `conn` real y sus pointees sin reconstruirlos.
- Hooks por dirección Ghidra: inyectar un valor conocido (p. ej. el `shared` de un X25519), volcar
  un buffer / `std::string`, forzar un retorno, saltar una función.

### IMPORTANTE: funciones que usan objetos C++ vivos → cargar a la BASE DEL DEVICE
`BASE=0x100000` solo sirve para funciones **autocontenidas** (p. ej. `crypto_scalarmult` del smoke
test). Una función que **deref­erencia un objeto vivo con vtable o punteros a función** (p. ej. el
handler de la WS que recibe el `conn`) NO funciona a `0x100000`: el `conn` vivo contiene punteros del
**device** (vtable en `base_device + off`, p. ej. `0x7af4cf70d8`), que no caen en la imagen cargada en
`0x100000` → el dispatch virtual falla y la función se va por una rama temprana (verificado: retornaba
`x0=0` tras pocas instrucciones).
**Fix:** cargar la `.so` a la **base real del device** (de `inspector_modules`), p. ej.
`FaultEmu(so, pid, base=0x7af4436000, ...)`. Entonces `addr_emu == addr_device`, los punteros vivos
(vtables, GOT) resuelven dentro de la imagen del emu, y todo lo que NO es la `.so` (heap, `conn`) lo
sigue sirviendo el faulting. Con base del device, **todas** las direcciones que pasas a `call`/`hook`
son del device: `addr_device = base_device + (addr_ghidra - 0x100000)`.

## Requisitos
`pip install unicorn pyelftools pynacl` · Node (para el CLI del inspector) · un pid vivo del proceso
(para el faulting) · la `.so` (con las mismas direcciones que tu Ghidra).

## Uso rápido (CLI)
```bash
python insp_emu.py --so ./example/libranger-jni.so --pid 16282 --serial <serial> \
  --pkg com.example.app3 --init-array 0x8c87b0:83 \
  --enter 0x5930f4 --arg 0x7b98210b90 --arg 0 --arg 0x7b98300000 \
  --dump 0x73cf38:x1@x2 --string 0x796d64:x0
```
- `--enter` = función a correr (dir Ghidra). `--arg` = args (hex; un puntero del proceso vivo va como
  su dirección del **device**, p. ej. el `conn`).
- `--dump GHIDRA:reg@lenreg` = en esa dir, vuelca lo apuntado por `reg`, largo en `lenreg` (o `:N` fijo).
- `--string GHIDRA:reg` = vuelca el `std::string` apuntado por `reg` (+ su MD5).
- `--init-array ADDR:COUNT` = corre los ctors de `.init_array` antes (pueblan switchdata/globals).

## Uso como librería (lo potente)
```python
from insp_emu import FaultEmu
from unicorn.arm64_const import *
e = FaultEmu("libranger-jni.so", pid=16282, serial="<serial>", pkg="com.example.app3")
e.run_init_array(0x8c87b0, 83)
# forzar un shared conocido a la salida de scalarmult y saltar la función:
e.hook(0x79a0b0, lambda em: (em.write(em.reg(UC_ARM64_REG_X0), SHARED), em.ret(em.reg(UC_ARM64_REG_X0))))
# volcar el preimage del MD5 inline:
e.hook(0x73cf38, lambda em: print("md5upd", em.read(em.reg(UC_ARM64_REG_X1), em.reg(UC_ARM64_REG_X2) & 0xffff).hex()))
e.call(0x5930f4, conn_device_addr, 0, frame_addr)   # conn_addr = dir del DEVICE (>= dev_lo)
```
`FaultEmu`: `hook(ghidra_addr, cb)`, `reg/setreg`, `read/write/read_u64`, `read_stdstring(p)`,
`ret(x0)`, `do_malloc(sz)`, `call(ghidra_addr, *args)`, `run_init_array(ia, count)`,
`invalidate_cache()`, `stats`.

## Validación
`python test_insp_emu.py` — device-free: carga libranger, corre `crypto_scalarmult` y lo compara
con pynacl (valida loader + relocs + stubs + call). Exit 0 = OK.

## Caso de referencia
Cerrar la fórmula `frame_key = MD5(shared ++ field2)` del handler 3004 (`FUN_005930f4`): inyectar un
`shared` conocido en `0x79a0b0`, correr el handler sobre el `conn` vivo (faulting) y volcar el preimage
del MD5 inline. Ver la guía de red nativa (https://lordmacu.github.io/app-inspector/guias/red-nativa/) y la memoria del proyecto.

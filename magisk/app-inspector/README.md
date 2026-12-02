# Módulo Magisk — App Inspector

Prepara un teléfono real con Magisk para inspeccionar apps sin debilitar el sistema:

- **`service.sh`** arranca `inspectord` en cada boot (tras `sys.boot_completed` y con el Inspector instalado) y lo
  relanza si muere. Log en `/data/local/tmp/inspectord/log`.
- **`sepolicy.rule`** agrega las reglas SELinux mínimas (un tipo propio `inspector_file`); **nunca** `setenforce 0`.
  Es un punto de partida que se ajusta con el sondeo del dispositivo (ver `docs/notes/2026-12-01-redmi-magisk-selinux.md`).
- **`post-fs-data.sh`** fija `ro.debuggable=1` **antes del arranque** (mecanismo REAL: AMS cachea `Build.IS_DEBUGGABLE`
  en el boot), **solo si existe el archivo `debuggable` del módulo**. Muchos dispositivos ya lo traen en 1 y no hace
  falta: no se crea esa bandera salvo que el sondeo lo exija. El toggle transitorio del daemon durante el attach es
  solo un fallback best-effort para un dispositivo nuevo con el global en 0 (puede no funcionar en builds `user`).

Zygote con JVMTI (`persist.dalvik.vm.extra-opts=-Xplugin:libopenjdkjvmti.so`) no lo pone este módulo: lo deja el
módulo `debuggable-enabler`/`system.prop` del dispositivo o se agrega aparte. El camino sigiloso del daemon asume que
el Zygote ya trae JVMTI precargado.

## Construir e instalar

```powershell
tools\build-magisk-module.ps1          # -> build\magisk\app-inspector.zip
```

Instalar en un dispositivo **nuevo** (con permiso del dueño; reinicia el teléfono):

- App Magisk → Módulos → Instalar desde almacenamiento → `app-inspector.zip`, o
- `magisk --install-module app-inspector.zip` (como root) y reiniciar.

**Idempotente:** si el dispositivo ya trae `ro.debuggable=1` y el Zygote con JVMTI, no hace falta reinstalar ni
reiniciar; el daemon sigiloso funciona tal cual. Solo se instala el módulo cuando esos prerrequisitos faltan.

## Revertir

Desactivar el módulo en la app Magisk (o borrar `/data/adb/modules/app-inspector`) y reiniciar: el teléfono queda
como estaba (las reglas SELinux del módulo se retiran y `ro.debuggable` vuelve a su valor de fábrica).

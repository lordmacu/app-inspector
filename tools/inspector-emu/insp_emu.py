#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""insp-emu — emulador FAULTING para romper cripto/KDF inline sin dispositivo.

Carga una .so nativa (p. ej. libranger-jni.so) en Unicorn con las direcciones de
Ghidra (BASE=0x100000 → addr_emu == addr_ghidra), stubea libc, y sirve CUALQUIER
dirección del rango del device (>= dev_lo) leyéndola EN VIVO del pid con el
`native-read` del App Inspector (cache de páginas). Así una función del binario
corre contra el estado REAL del proceso (su `conn`, su heap) sin reconstruirlo, y
se puede inyectar un valor conocido (p. ej. el `shared` de un X25519) y leer el
resultado (p. ej. el preimage/clave de un KDF inline) de forma DETERMINISTA — sin
la carrera de µs que impide capturarlo en vivo con perf (que es asíncrono).

Es la herramienta para cripto INLINE: lo que un single-step ranger-safe no puede
hacer on-device (perf no detiene el hilo; ptrace/inyección disparan el anti-tamper),
el emulador sí lo hace en el PC, instrucción por instrucción, sobre memoria viva.

USO COMO LIBRERÍA (lo normal):
    from insp_emu import FaultEmu
    e = FaultEmu("./example/libranger-jni.so", pid=16282, serial="<serial>",
                 pkg="com.example.app3")
    # correr los 83 ctors de .init_array (pueblan switchdata/globals):
    e.run_init_array(0x8c87b0, 83)
    # hook: forzar un shared conocido en la salida de scalarmult y saltar la función
    def on_scalarmult(e):
        out = e.reg(UC_ARM64_REG_X0); e.write(out, SHARED); e.ret(out)
    e.hook(0x79a0b0, on_scalarmult)
    # hook: volcar el input de md5upd
    e.hook(0x73cf38, lambda e: print("md5upd", e.read(e.reg(UC_ARM64_REG_X1), e.reg(UC_ARM64_REG_X2) & 0xffff).hex()))
    e.call(0x5930f4, conn_device_addr, 0, frame_addr)   # conn_addr es la dir del DEVICE (>= dev_lo)

USO COMO CLI (caso simple: correr una función y volcar hooks):
    python insp_emu.py --so libranger-jni.so --pid 16282 --serial <serial> \
        --pkg com.example.app3 --enter 0x5930f4 --arg 0x7b98210b90 --arg 0 --arg 0x... \
        --dump 0x73cf38:x1@x2 --string 0x796d64:x0 --init-array 0x8c87b0:83

Direcciones: SIEMPRE las de Ghidra (base 0x100000). Un arg que sea un puntero del
proceso vivo (p. ej. `conn`) va como su dirección del DEVICE (>= dev_lo); sus
pointees los sirve el puente faulting en vivo.
"""
import struct, hashlib, json, subprocess, os, sys, argparse
try:
    from unicorn import *
    from unicorn.arm64_const import *
    from elftools.elf.elffile import ELFFile
except ImportError as e:
    sys.stderr.write("faltan deps: pip install unicorn pyelftools  (%s)\n" % e); raise

PAGE = 0x1000
_ad = lambda x, a=PAGE: x & ~(a - 1)
_au = lambda x, a=PAGE: (x + a - 1) & ~(a - 1)


class FaultEmu:
    def __init__(self, so, pid, base=0x100000, serial=None, pkg=None, cli=None,
                 dev_lo=0x4000000000, rng_seed=None, verbose=False):
        self.SO = so; self.PID = str(pid); self.BASE = base
        self.SERIAL = serial; self.PKG = pkg; self.DEV_LO = dev_lo; self.verbose = verbose
        self.CLI = cli or os.environ.get("INSPECTOR_CLI",
            os.path.join(os.path.dirname(__file__), "..", "inspector-cli", "bin", "inspector.js"))
        self._pagecache = {}; self.stats = {"fetch": 0, "miss": 0}
        self._hooks = {}                      # addr_emu -> callback(self)
        self._rng_seed = rng_seed if rng_seed is not None else bytes(range(32))
        self.import_log = set(); self.badptr = []
        self._load()

    # ---- carga del ELF (segmentos, relocs, stubs de imports) -------------------
    def _load(self):
        elf = ELFFile(open(self.SO, "rb"))
        segs = [(s['p_vaddr'], s.data(), s['p_memsz']) for s in elf.iter_segments() if s['p_type'] == 'PT_LOAD']
        lo = min(self.BASE + _ad(v) for v, _, _ in segs)
        hi = max(self.BASE + _au(v + m) for v, _, m in segs)
        mu = Uc(UC_ARCH_ARM64, UC_MODE_ARM); mu.mem_map(_ad(lo), _au(hi - lo + PAGE))
        for v, d, m in segs: mu.mem_write(self.BASE + v, d)
        self.STACK, self.STACK_SZ = 0x7000000, 0x400000
        self.HEAP,  self.HEAP_SZ  = 0x8000000, 0x2000000
        self.STUBS, self.STUB_SZ  = 0xA000000, 0x100000
        for b, s in ((self.STACK, self.STACK_SZ), (self.HEAP, self.HEAP_SZ), (self.STUBS, self.STUB_SZ)):
            mu.mem_map(b, s)
        self.mu = mu; self._heap_ptr = self.HEAP + 0x1000
        # relocs: RELATIVE → base+addend; otras con símbolo → stub por import
        dynsym = elf.get_section_by_name('.dynsym'); self._stubmap = {}
        def add_stub(n):
            a = self.STUBS + 0x100 * (len(self._stubmap) + 1); self._stubmap[a] = n; return a
        for sn in ('.rela.dyn', '.rela.plt'):
            sec = elf.get_section_by_name(sn)
            if not sec: continue
            for r in sec.iter_relocations():
                t = r['r_info_type']; off = r['r_offset']; add = r['r_addend']
                if t == 1027:                                     # R_AARCH64_RELATIVE
                    mu.mem_write(self.BASE + off, struct.pack("<Q", self.BASE + add))
                elif t in (1025, 1026, 257):                      # GLOB_DAT / JUMP_SLOT / ABS64
                    sym = dynsym.get_symbol(r['r_info_sym'])
                    if sym.name: mu.mem_write(self.BASE + off, struct.pack("<Q", add_stub(sym.name)))
        self._RET = 0xdead0000
        mu.hook_add(UC_HOOK_CODE, self._hook_code)
        mu.hook_add(UC_HOOK_MEM_READ_UNMAPPED | UC_HOOK_MEM_WRITE_UNMAPPED | UC_HOOK_MEM_FETCH_UNMAPPED,
                    self._on_unmapped)
        try: mu.reg_write(UC_ARM64_REG_TPIDR_EL0, self.HEAP + 0x1000000)
        except Exception: pass

    # ---- puente de memoria EN VIVO (faulting) ----------------------------------
    def fetch_page(self, addr):
        pa = addr & ~(PAGE - 1)
        if pa in self._pagecache: return self._pagecache[pa]
        self.stats["fetch"] += 1
        cmd = ["node", self.CLI]
        if self.SERIAL: cmd += ["--serial", self.SERIAL]
        cmd += ["raw", self.PKG, "native-read", "0x%x" % pa, str(PAGE), "--pid", self.PID]
        try:
            out = subprocess.run(cmd, capture_output=True, text=True, timeout=30).stdout.strip()
            data = bytes.fromhex(json.loads(out)["hex"].replace(" ", ""))
            if len(data) != PAGE: data = (data + b"\0" * PAGE)[:PAGE]
        except Exception:
            self.stats["miss"] += 1; data = b"\0" * PAGE
        self._pagecache[pa] = data; return data

    def invalidate_cache(self):
        self._pagecache.clear()

    # ---- malloc / RNG ----------------------------------------------------------
    def do_malloc(self, sz):
        p = self._heap_ptr; self._heap_ptr = (p + (sz & 0xffffffff) + 15) & ~15; return p

    def _rng_bytes(self, n):
        out = bytearray(); i = 0
        while len(out) < n: out += bytes((b ^ i) & 0xff for b in self._rng_seed); i += 1
        return bytes(out[:n])

    # ---- stubs de libc ---------------------------------------------------------
    def _stub_handler(self, nm, x0, x1, x2, x3):
        mu = self.mu; ret = 0
        if nm in ("malloc", "_Znwm", "_Znam"): ret = self.do_malloc(x0)
        elif nm == "calloc":
            ret = self.do_malloc(x0 * x1); mu.mem_write(ret, b"\0" * ((x0 * x1) & 0xffffffff))
        elif nm in ("memcpy", "memmove"):
            n = x2 & 0xffffffff
            if 0 < n < 0x100000:
                try: mu.mem_write(x0, bytes(mu.mem_read(x1, n)))
                except Exception: self.badptr.append(("memcpy", x0, x1, n))
            ret = x0
        elif nm == "memset":
            n = x2 & 0xffffffff
            if 0 < n < 0x100000:
                try: mu.mem_write(x0, bytes([x1 & 0xff]) * n)
                except Exception: self.badptr.append(("memset", x0, x1, n))
            ret = x0
        elif nm == "strlen":
            s = 0
            while s < 0x10000 and mu.mem_read(x0 + s, 1) != b"\0": s += 1
            ret = s
        elif nm in ("getrandom",):
            n = x1 & 0xffffffff
            if 0 < n < 0x10000: mu.mem_write(x0, self._rng_bytes(n)); ret = n
        elif nm in ("arc4random_buf",):
            n = x1 & 0xffffffff
            if 0 < n < 0x10000: mu.mem_write(x0, self._rng_bytes(n))
        elif nm in ("arc4random", "rand", "random"): ret = 0x61626364
        elif nm in ("__stack_chk_fail", "abort"): raise RuntimeError("stub abort: %s" % nm)
        else: self.import_log.add(nm)
        return ret

    def _hook_code(self, uc, addr, size, ud):
        # import stubs
        if self.STUBS <= addr < self.STUBS + self.STUB_SZ:
            nm = self._stubmap.get(addr, "?slot_%#x" % addr)
            r = self._stub_handler(nm, uc.reg_read(UC_ARM64_REG_X0), uc.reg_read(UC_ARM64_REG_X1),
                                   uc.reg_read(UC_ARM64_REG_X2), uc.reg_read(UC_ARM64_REG_X3))
            uc.reg_write(UC_ARM64_REG_X0, r); uc.reg_write(UC_ARM64_REG_PC, uc.reg_read(UC_ARM64_REG_LR)); return
        # hooks de usuario
        cb = self._hooks.get(addr)
        if cb: cb(self)
        # cualquier salto por debajo de BASE que no sea un stub ni el RET: devolver 0
        if addr < self.BASE and addr != self._RET:
            uc.reg_write(UC_ARM64_REG_X0, 0); uc.reg_write(UC_ARM64_REG_PC, uc.reg_read(UC_ARM64_REG_LR))

    def _on_unmapped(self, uc, access, address, size, value, ud):
        try:
            if address >= self.DEV_LO:                     # device → servir en vivo
                uc.mem_map(address & ~(PAGE - 1), PAGE)
                uc.mem_write(address & ~(PAGE - 1), self.fetch_page(address))
            else:                                          # rango emu → página cero
                uc.mem_map(_ad(address), 0x4000)
            return True
        except Exception:
            return False

    # ---- API de hooks / registros / memoria ------------------------------------
    def hook(self, ghidra_addr, cb):
        """Registra cb(self) para cuando el PC llegue a ghidra_addr (addr_emu == ghidra)."""
        self._hooks[ghidra_addr] = cb

    def reg(self, r): return self.mu.reg_read(r)
    def setreg(self, r, v): self.mu.reg_write(r, v)

    def read(self, addr, n):
        try: return bytes(self.mu.mem_read(addr, n))
        except Exception: return b""

    def read_u64(self, addr):
        d = self.read(addr, 8); return struct.unpack("<Q", d)[0] if len(d) == 8 else 0

    def write(self, addr, data): self.mu.mem_write(addr, data)

    def read_stdstring(self, p):
        """libc++ std::string en p → bytes (maneja SSO y long)."""
        h = self.read(p, 24)
        if len(h) < 24: return b""
        cap, size, ptr = struct.unpack("<QQQ", h)
        if cap & 1: return self.read(ptr & 0xffffffffff, min(size, 4096))   # long
        return h[1:1 + (h[0] >> 1)]                                          # SSO

    def ret(self, x0=0):
        """Desde un hook: salta la función actual devolviendo x0 (va al LR)."""
        self.mu.reg_write(UC_ARM64_REG_X0, x0 & 0xffffffffffffffff)
        self.mu.reg_write(UC_ARM64_REG_PC, self.mu.reg_read(UC_ARM64_REG_LR))

    def run_init_array(self, ghidra_ia, count, maxcount=2_000_000):
        """Corre los ctors de .init_array (ghidra_ia = dir del array) — pueblan switchdata/globals."""
        for i in range(count):
            p = self.read_u64(self.BASE + (ghidra_ia - self.BASE) + 8 * i) if ghidra_ia >= self.BASE \
                else self.read_u64(ghidra_ia + 8 * i)
            if p >= self.BASE:
                try: self.call_raw(p, maxcount=maxcount)
                except Exception: pass

    def call(self, ghidra_addr, *args, maxcount=200_000_000, timeout=30_000_000):
        return self.call_raw(ghidra_addr, *args, maxcount=maxcount, timeout=timeout)

    def call_raw(self, addr, *args, maxcount=200_000_000, timeout=30_000_000):
        mu = self.mu
        for i, a in enumerate(args[:8]): mu.reg_write(UC_ARM64_REG_X0 + i, a & 0xffffffffffffffff)
        mu.reg_write(UC_ARM64_REG_SP, self.STACK + self.STACK_SZ - 0x4000)
        mu.reg_write(UC_ARM64_REG_LR, self._RET)
        mu.emu_start(addr, self._RET, timeout=timeout, count=maxcount)
        return mu.reg_read(UC_ARM64_REG_X0)


# ---- CLI --------------------------------------------------------------------
_REGMAP = {("x%d" % i): (UC_ARM64_REG_X0 + i) for i in range(31)}

def _reg_const(name):
    return _REGMAP.get(name.lower())

def _main():
    ap = argparse.ArgumentParser(description="insp-emu: emulador faulting (cripto inline)")
    ap.add_argument("--so", required=True, help="ruta a la .so (addrs = Ghidra)")
    ap.add_argument("--pid", required=True, help="pid vivo del proceso (fuente del faulting)")
    ap.add_argument("--serial", help="serial adb del device")
    ap.add_argument("--pkg", required=True, help="paquete de la app")
    ap.add_argument("--base", default="0x100000", help="base de carga (default 0x100000 = Ghidra)")
    ap.add_argument("--dev-lo", default="0x4000000000", help=">= esto = dir del device (faulting)")
    ap.add_argument("--enter", required=True, help="dir Ghidra de la función a correr (hex)")
    ap.add_argument("--arg", action="append", default=[], help="arg (hex); repetible, hasta 8")
    ap.add_argument("--init-array", help="GHIDRA_ADDR:COUNT — corre los ctors de .init_array antes")
    ap.add_argument("--dump", action="append", default=[],
                    help="GHIDRA_ADDR:reg[@lenreg|:len] — en esa dir, vuelca memoria apuntada por reg (len de otro reg con @, o fijo con :N; default 64)")
    ap.add_argument("--string", action="append", default=[],
                    help="GHIDRA_ADDR:reg — en esa dir, vuelca el std::string apuntado por reg")
    ap.add_argument("--max-insn", type=int, default=200_000_000)
    a = ap.parse_args()

    e = FaultEmu(a.so, a.pid, base=int(a.base, 16), serial=a.serial, pkg=a.pkg,
                 dev_lo=int(a.dev_lo, 16))

    def add_dump(spec):
        addr_s, rest = spec.split(":", 1)
        addr = int(addr_s, 16)
        if "@" in rest:
            reg_s, lenreg_s = rest.split("@"); ln_reg = _reg_const(lenreg_s); fixed = None
        elif ":" in rest:
            reg_s, ln_s = rest.split(":"); fixed = int(ln_s); ln_reg = None
        else:
            reg_s = rest; fixed = 64; ln_reg = None
        rc = _reg_const(reg_s)
        def cb(emu):
            ptr = emu.reg(rc); n = fixed if fixed is not None else (emu.reg(ln_reg) & 0xffff)
            print("DUMP @%#x %s=%#x len=%d: %s" % (addr, reg_s, ptr, n, emu.read(ptr, min(n, 4096)).hex()))
        e.hook(addr, cb)

    def add_string(spec):
        addr_s, reg_s = spec.split(":", 1); addr = int(addr_s, 16); rc = _reg_const(reg_s)
        def cb(emu):
            s = emu.read_stdstring(emu.reg(rc))
            print("STR  @%#x %s: len=%d %r md5=%s" % (addr, reg_s, len(s), s[:96], hashlib.md5(s).hexdigest()))
        e.hook(addr, cb)

    for s in a.dump: add_dump(s)
    for s in a.string: add_string(s)
    if a.init_array:
        ia, cnt = a.init_array.split(":"); e.run_init_array(int(ia, 16), int(cnt))

    args = [int(x, 16) for x in a.arg]
    try:
        r = e.call(int(a.enter, 16), *args, maxcount=a.max_insn)
        print("RET x0=%#x" % r)
    except UcError as ex:
        print("UcError:", ex)
    print("fetch=%d miss=%d" % (e.stats["fetch"], e.stats["miss"]))
    if e.import_log: print("imports no-stubeados:", sorted(e.import_log)[:30])


if __name__ == "__main__":
    _main()

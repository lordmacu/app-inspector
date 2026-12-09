# -*- coding: utf-8 -*-
# Smoke test DEVICE-FREE de insp_emu: carga libranger-jni.so y corre crypto_scalarmult (X25519)
# en el emulador, comparando con pynacl. Valida loader + relocs + stubs + call sin necesitar device
# (scalarmult solo toca el heap del emulador, no dispara el puente faulting).
#   Requiere: unicorn, pyelftools, pynacl y la .so en SO (abajo o env LIBRANGER).
#   Correr:  python test_insp_emu.py   (exit 0 = OK)
import os, sys, hashlib
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from insp_emu import FaultEmu
from unicorn.arm64_const import UC_ARM64_REG_X1, UC_ARM64_REG_X2
import nacl.bindings as nb

SO = os.environ.get("LIBRANGER", "./example/libranger-jni.so")
SCALARMULT_GHIDRA = 0x79a0b0   # crypto_scalarmult(out=x0, scalar=x1, point=x2) en libranger

def test_scalarmult():
    if not os.path.exists(SO):
        print("SKIP: no está %s" % SO); return True
    e = FaultEmu(SO, pid="0", pkg="test")      # pid dummy: scalarmult no toca memoria del device
    # scalar y point conocidos (clampados como X25519)
    ks = bytearray(hashlib.sha256(b"insp-emu-smoke").digest()); ks[0] &= 248; ks[31] &= 127; ks[31] |= 64; ks = bytes(ks)
    pt = nb.crypto_scalarmult_base(bytes([9] * 32))
    out = e.do_malloc(64); ksb = e.do_malloc(64); ptb = e.do_malloc(64)
    e.write(ksb, ks); e.write(ptb, pt)
    e.call(SCALARMULT_GHIDRA, out, ksb, ptb, maxcount=5_000_000)
    got = e.read(out, 32)
    want = nb.crypto_scalarmult(ks, pt)
    ok = got == want
    print("scalarmult emu =", got.hex())
    print("scalarmult ref =", want.hex())
    print("MATCH" if ok else "MISMATCH")
    return ok

if __name__ == "__main__":
    ok = True
    try:
        ok = test_scalarmult()
    except Exception as ex:
        import traceback; traceback.print_exc(); ok = False
    print("\n== insp_emu smoke:", "PASS ==" if ok else "FAIL ==")
    sys.exit(0 if ok else 1)

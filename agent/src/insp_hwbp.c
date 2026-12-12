// insp_hwbp: pone un HW breakpoint (perf_event_open) sobre los hilos de otro proceso y vuelca registros.
// Agentless: lo lanza el daemon root; NO usa ptrace (no toca TracerPid del objetivo).
// perf NO detiene el hilo → deref/ret son best-effort (se lee la memoria poco después del hit).
// Uso: insp_hwbp <pid> <addrHex> <x|w|rw> <count 1..64> <timeoutMs> <len 1|2|4|8> <derefHex|-> <ret 0|1> <follow 0|1> <outfile|-> <stop 0|1> [<filterHex|->] [<chainHex|->]
//   derefHex = hex(UTF-8) de "reg:off:len[,reg:off:len]" (reg x0..x30/sp/pc; off hex con signo; len 1..256)
//   ret=1    = en el hit de entrada guarda los registros de ENTRADA y persigue el retorno (LR); emite el sample
//              al retornar con x[] = registros de RETORNO (x0 = valor devuelto) pero el deref usa los registros
//              de la ENTRADA (así vuelca el buffer de salida ya relleno, p. ej. SSL_read: x1=buf, len=w0)
//   follow=1 = re-escanea /proc/<pid>/task cada ~40ms y arma el bp sobre tids nuevos (caza threads que nacen tras armar)
//   outfile  = "-" síncrono a stdout; ruta = modo desatendido (fork, el padre imprime {"watch":pid} y sale)
//   filterHex (B, opcional) = hex(UTF-8) de "pred[,pred]" AND-eadas; solo cuenta/emite el hit si TODAS pasan.
//              pred = "<src>:<cmp>:<hexval>". src = registro (x0..x30/sp/pc) o "dK" (bytes del K-ésimo deref).
//              cmp registro: eq ne lt le gt ge (u64) o mask ((reg&val)!=0). cmp deref: pre (prefijo) o has (contiene).
//              hexval: número hex (registro) o bytes hex (deref). Sirve para hookear funciones calientes y filtrar
//              al contexto de interés (p. ej. "x2:eq:20" = len==32; "d0:pre:<shared hex>").
//   chainHex (A, opcional) = hex(UTF-8) de "reg:off:chase:off2:wtype:wlen:oneshot". Al PRIMER hit base que pasa el
//              filtro, calcula target = chase? *(reg+off)+off2 : reg+off, y ARMA ahí un watchpoint (wtype w|rw|x,
//              wlen 1|2|4|8) sobre todos los tids (+follow); sus hits (el PC que escribe) se emiten con "chain":true.
//              oneshot=1 desarma los bp base tras armar. Encuentra en vivo QUIÉN escribe un buffer cuya dirección
//              se conoce recién en runtime (p. ej. la cola de un KDF inline: bp en scalarmult → watch conn+0x2e0).
// Salida stdout (una línea JSON por evento):
//   {"opened":k,"of":n,"errno":e}
//   {"chainarm":"0x..","tid":N}
//   {"tid":N,"pc":"0x..","sp":"0x..",["ret":true,]["chain":true,"watch":"0x..",]"x":[...][,"deref":[{"at":"0x..","hex":".."}]]}
//   {"done":true,"hits":H,"timedout":b,"stopped":b,"alive":b}
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>
#include <errno.h>
#include <dirent.h>
#include <unistd.h>
#include <poll.h>
#include <time.h>
#include <signal.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/uio.h>
#include <sys/syscall.h>
#include <linux/perf_event.h>
#include <linux/hw_breakpoint.h>

#define MAXT 1024
static int fds[MAXT]; static void* rings[MAXT]; static int isret[MAXT]; static int ischain[MAXT];
static unsigned long long retaddr[MAXT]; static int rettid[MAXT]; static int btid[MAXT]; static int nt;
#define NENT 8  // entradas pendientes por ranura de retorno: cada RET toma la mas reciente con time < su time
static unsigned long long entryreg[MAXT][NENT][33]; static unsigned long long entrytime[MAXT][NENT]; static int nentry[MAXT];
static long PS;
static int g_pid, mode_ret, g_blen, g_bptype, g_firsterr, g_follow, g_stackdepth;
static int g_ret_bank_full;  // ret: no se pudo armar un bp de retorno por falta de ranura HW (función con muchos call-sites)
static unsigned long long g_addr;

#if defined(__aarch64__)
  #define NREG 33            // x0..x30, sp(31), pc(32)
  #define REG_SP 31
  #define REG_PC 32
  #define REG_FP 29          // x29
  #define XCOUNT 31
#elif defined(__x86_64__)
  #define NREG 16            // AX..R15 incl. SP(7) e IP(8)
  #define REG_FP 6           // BP (orden perf: AX BX CX DX SI DI BP SP IP)
  #define REG_SP 7
  #define REG_PC 8
  #define XCOUNT 16
#else
  #error "arch no soportada"
#endif

// chase=1: en reg+off hay un PUNTERO (8B); se lee len bytes desde *ptr+off2 (chase de std::string en un tiro).
typedef struct { int reg; long long off; int len; int chase; long long off2; } Deref;
static Deref derefs[16]; static int nderef;
static volatile int g_stop, g_stopped;   // freeze-on-hit: SIGSTOP al proceso en el primer hit contado (ranger-safe, no ptrace)
static void freeze_target(void) { if (g_stop && !g_stopped) { g_stopped = 1; kill(g_pid, SIGSTOP); } }

// ---- B: filtro condicional ----------------------------------------------------
enum { CMP_EQ, CMP_NE, CMP_LT, CMP_LE, CMP_GT, CMP_GE, CMP_MASK, CMP_PRE, CMP_HAS };
typedef struct { int isderef; int src; int derefidx; int cmp; unsigned long long val;
                 unsigned char pre[64]; int prelen; } Filter;
static Filter filters[8]; static int nfilter;

// ---- A: chain (arma un watchpoint en una dirección calculada al pegar) ---------
static int g_chain, g_chain_reg, g_chain_chase, g_chain_wtype, g_chain_wlen, g_chain_oneshot;
static long long g_chain_off, g_chain_off2;
static int g_chain_active, g_need_chain_arm;
static unsigned long long g_chain_addr;

static void cleanup(void) {
    for (int i = 0; i < nt; i++) {
        if (fds[i] > 0) { ioctl(fds[i], PERF_EVENT_IOC_DISABLE, 0); close(fds[i]); fds[i] = -1; }
    }
}
// Salida anormal (senal/backstop): si congelamos al objetivo, lo reanuda. En salida normal se queda congelado a proposito (stopped:true; se reanuda con phwbp-resume).
static void on_sig(int s) { (void)s; cleanup(); if (g_stopped) kill(g_pid, SIGCONT); _exit(0); }

static int bp_len(int len) {
    switch (len) { case 1: return HW_BREAKPOINT_LEN_1; case 2: return HW_BREAKPOINT_LEN_2;
                   case 8: return HW_BREAKPOINT_LEN_8; default: return HW_BREAKPOINT_LEN_4; }
}

static int perf_open(int tid, unsigned long long addr, int bptype, int blen) {
    struct perf_event_attr a; memset(&a, 0, sizeof a);
    a.type = PERF_TYPE_BREAKPOINT; a.size = sizeof a;
    a.bp_type = bptype; a.bp_addr = addr; a.bp_len = blen;
    a.sample_period = 1;
    a.sample_type = PERF_SAMPLE_IP | PERF_SAMPLE_TID | PERF_SAMPLE_TIME | PERF_SAMPLE_REGS_USER;
    a.sample_regs_user = ((1ULL << NREG) - 1);
    a.disabled = 1; a.exclude_kernel = 1; a.exclude_hv = 1; a.wakeup_events = 1;
    return syscall(__NR_perf_event_open, &a, tid, -1, -1, PERF_FLAG_FD_CLOEXEC);
}

static int readmem(int pid, unsigned long long addr, void* out, int len) {
    struct iovec loc = { out, (size_t)len }, rem = { (void*)(uintptr_t)addr, (size_t)len };
    return (int)syscall(__NR_process_vm_readv, pid, &loc, 1, &rem, 1, 0);
}

static unsigned long long get_lr(int pid, unsigned long long* r);

// Pila nativa best-effort por frame-pointer (arm64 x29/x30; x86_64 rbp/[rsp]): out[0]=lr (llamador directo), luego la
// cadena de fp ([fp]=fp anterior, [fp+8]=retorno guardado; mismo layout en ambas arch). perf no detiene el hilo, asi que
// lr/fp pueden estar ya cambiados (prologo corrido): se dedup direcciones iguales. Para si el fp no crece o un lr es 0.
// Devuelve cuantos marcos escribio (<= max). r tiene NREG registros: solo se indexa con REG_FP (x86_64 = 16, no 29/30).
static int unwind_fp(unsigned long long* r, unsigned long long* out, int max) {
    if (max > 64) max = 64;
    // UVA: quita los bits PAC/TBI de un retorno firmado (ARMv8.3+); < 64 KiB no es código (página nula): el marco ya lo
    // pisó otra llamada (perf no detiene el hilo; visto en el Redmi: "0x4" tras el llamador real) -> se corta ahí.
    #define UVA(a) ((a) & 0x0000FFFFFFFFFFFFull)
    int n = 0; unsigned long long fp = r[REG_FP], lr = UVA(get_lr(g_pid, r)), prev = 0;
    if (lr >= 0x10000) { out[n++] = lr; prev = lr; }
    for (int i = 0; i < 128 && n < max && fp; i++) {
        unsigned long long f[2] = {0, 0};  // [0]=fp anterior, [1]=lr guardado
        if (readmem(g_pid, fp, f, 16) != 16) break;
        if (f[0] <= fp) break;             // el fp debe crecer hacia direcciones mayores
        unsigned long long ra = UVA(f[1]);
        if (ra < 0x10000) break;
#if defined(__aarch64__)
        if (ra & 3) break;  // A64: toda instrucción va alineada a 4; un "retorno" desalineado es basura (visto: ...a92 en marcos de ART)
#endif
        if (ra != prev) { out[n++] = ra; prev = ra; }
        fp = f[0];
    }
    #undef UVA
    return n;
}

static int alive(int pid) { char p[48]; snprintf(p, sizeof p, "/proc/%d", pid); return access(p, F_OK) == 0; }

static int regidx(const char* s) {
    if (!strcmp(s, "sp")) return REG_SP;
    if (!strcmp(s, "pc")) return REG_PC;
    if (s[0] == 'x') { int n = atoi(s + 1); if (n >= 0 && n < XCOUNT) return n; }
    return -1;
}
// parse "reg:off:len,reg:off:len" (modifica buf). Ignora specs malformadas.
// chase: "reg:off:8@off2:len2" = en reg+off hay un puntero; lee len2 bytes desde *ptr+off2.
static void parse_derefs(char* buf) {
    char* save1; char* tok = strtok_r(buf, ",", &save1);
    while (tok && nderef < 16) {
        char* at = strchr(tok, '@'); char* chase = 0;
        if (at) { *at = 0; chase = at + 1; }
        char* save2; char* reg = strtok_r(tok, ":", &save2);
        char* so = strtok_r(0, ":", &save2); char* sl = strtok_r(0, ":", &save2);
        if (reg && so && sl) {
            int ri = regidx(reg); int ln = (int)strtol(sl, 0, 0);
            if (ri >= 0 && ln >= 1 && ln <= 256) {
                derefs[nderef].reg = ri; derefs[nderef].off = strtoll(so, 0, 16);
                derefs[nderef].len = ln; derefs[nderef].chase = 0; derefs[nderef].off2 = 0;
                if (chase) {
                    char* save3; char* so2 = strtok_r(chase, ":", &save3); char* sl2 = strtok_r(0, ":", &save3);
                    if (so2 && sl2) {
                        int ln2 = (int)strtol(sl2, 0, 0);
                        if (ln2 >= 1 && ln2 <= 256) { derefs[nderef].chase = 1; derefs[nderef].off2 = strtoll(so2, 0, 16); derefs[nderef].len = ln2; }
                    }
                }
                nderef++;
            }
        }
        tok = strtok_r(0, ",", &save1);
    }
}
// decodifica hex(UTF-8) in-place a texto ascii; devuelve longitud, -1 si inválido
static int unhex(const char* h, char* out, int cap) {
    int n = (int)strlen(h); if (n % 2) return -1; n /= 2; if (n >= cap) return -1;
    for (int i = 0; i < n; i++) { unsigned v; if (sscanf(h + i * 2, "%2x", &v) != 1) return -1; out[i] = (char)v; }
    out[n] = 0; return n;
}

static int cmpcode(const char* s) {
    if (!strcmp(s, "eq")) return CMP_EQ;   if (!strcmp(s, "ne")) return CMP_NE;
    if (!strcmp(s, "lt")) return CMP_LT;   if (!strcmp(s, "le")) return CMP_LE;
    if (!strcmp(s, "gt")) return CMP_GT;   if (!strcmp(s, "ge")) return CMP_GE;
    if (!strcmp(s, "mask")) return CMP_MASK; if (!strcmp(s, "pre")) return CMP_PRE;
    if (!strcmp(s, "has")) return CMP_HAS; return -1;
}
// parse "src:cmp:hexval[,src:cmp:hexval]" (modifica buf).
static void parse_filter(char* buf) {
    char* s1; char* tok = strtok_r(buf, ",", &s1);
    while (tok && nfilter < 8) {
        char* s2; char* src = strtok_r(tok, ":", &s2);
        char* cmp = strtok_r(0, ":", &s2); char* val = strtok_r(0, ":", &s2);
        if (src && cmp && val) {
            int cc = cmpcode(cmp);
            if (cc >= 0) {
                Filter* f = &filters[nfilter]; int ok = 1;
                if (src[0] == 'd' && isdigit((unsigned char)src[1])) { f->isderef = 1; f->derefidx = atoi(src + 1); }
                else { int ri = regidx(src); if (ri < 0) ok = 0; else { f->isderef = 0; f->src = ri; } }
                if (ok) {
                    f->cmp = cc;
                    if (cc == CMP_PRE || cc == CMP_HAS) {
                        int n = (int)strlen(val) / 2; if (n > 64) n = 64;
                        for (int i = 0; i < n; i++) { unsigned v; if (sscanf(val + i * 2, "%2x", &v) == 1) f->pre[i] = (unsigned char)v; }
                        f->prelen = n;
                    } else { f->val = strtoull(val, 0, 16); }
                    nfilter++;
                }
            }
        }
        tok = strtok_r(0, ",", &s1);
    }
}
// parse "reg:off:chase:off2:wtype:wlen:oneshot" (modifica buf).
static void parse_chain(char* buf) {
    char* s; char* reg = strtok_r(buf, ":", &s); char* off = strtok_r(0, ":", &s);
    char* chase = strtok_r(0, ":", &s); char* off2 = strtok_r(0, ":", &s);
    char* wt = strtok_r(0, ":", &s); char* wl = strtok_r(0, ":", &s); char* os = strtok_r(0, ":", &s);
    if (!(reg && off && chase && off2 && wt && wl && os)) return;
    int ri = regidx(reg); if (ri < 0) return;
    g_chain_reg = ri; g_chain_off = strtoll(off, 0, 16); g_chain_chase = atoi(chase);
    g_chain_off2 = strtoll(off2, 0, 16);
    g_chain_wtype = !strcmp(wt, "rw") ? (HW_BREAKPOINT_R | HW_BREAKPOINT_W)
                  : !strcmp(wt, "x") ? HW_BREAKPOINT_X : HW_BREAKPOINT_W;
    g_chain_wlen = bp_len(atoi(wl)); g_chain_oneshot = atoi(os); g_chain = 1;
}

static unsigned long long get_lr(int pid, unsigned long long* r) {
#if defined(__aarch64__)
    (void)pid; return r[30];
#else
    unsigned long long lr = 0; readmem(pid, r[REG_SP], &lr, 8); return lr;  // x86_64: retorno en [rsp]
#endif
}

// lee el k-ésimo deref usando los registros dr; out >= 256 bytes. Devuelve bytes leídos; *at_out = dirección final.
static int read_deref(int k, unsigned long long* dr, unsigned char* out, unsigned long long* at_out) {
    unsigned long long base = dr[derefs[k].reg] + (unsigned long long)derefs[k].off;
    unsigned long long readat = base;
    if (derefs[k].chase) {
        unsigned long long ptr = 0;
        readat = (readmem(g_pid, base, &ptr, 8) == 8) ? ptr + (unsigned long long)derefs[k].off2 : 0;
    }
    int got = readat ? readmem(g_pid, readat, out, derefs[k].len) : 0;
    if (at_out) *at_out = readat;
    return got < 0 ? 0 : got;
}

// B: ¿el sample pasa TODOS los filtros? (sin filtros → sí)
static int filter_pass(unsigned long long* r) {
    for (int i = 0; i < nfilter; i++) {
        Filter* f = &filters[i];
        if (f->isderef) {
            if (f->derefidx >= nderef) return 0;
            unsigned char b[256]; int got = read_deref(f->derefidx, r, b, 0);
            if (f->cmp == CMP_PRE) { if (got < f->prelen || memcmp(b, f->pre, f->prelen) != 0) return 0; }
            else if (f->cmp == CMP_HAS) {
                int found = 0; for (int j = 0; j + f->prelen <= got; j++) if (!memcmp(b + j, f->pre, f->prelen)) { found = 1; break; }
                if (!found) return 0;
            } else return 0;
        } else {
            unsigned long long v = r[f->src];
            switch (f->cmp) {
                case CMP_EQ: if (!(v == f->val)) return 0; break;
                case CMP_NE: if (!(v != f->val)) return 0; break;
                case CMP_LT: if (!(v <  f->val)) return 0; break;
                case CMP_LE: if (!(v <= f->val)) return 0; break;
                case CMP_GT: if (!(v >  f->val)) return 0; break;
                case CMP_GE: if (!(v >= f->val)) return 0; break;
                case CMP_MASK: if (!((v & f->val) != 0)) return 0; break;
                default: return 0;
            }
        }
    }
    return 1;
}

// r = registros a reportar en x[] (en ret, los de retorno: x0 = valor devuelto);
// dr = registros para el deref (en ret, los de ENTRADA guardados: así el buffer de salida ya está relleno).
static void emit_sample(unsigned int tid, unsigned long long* r, int ret, unsigned long long* dr, int chain) {
    printf("{\"tid\":%u,\"pc\":\"0x%llx\",\"sp\":\"0x%llx\"", tid, r[REG_PC], r[REG_SP]);
    if (ret) printf(",\"ret\":true");
    if (chain) printf(",\"chain\":true,\"watch\":\"0x%llx\"", g_chain_addr);
    printf(",\"x\":[");
    for (int i = 0; i < XCOUNT; i++) printf("%s\"0x%llx\"", i ? "," : "", r[i]);
    printf("]");
    if (nderef) {
        printf(",\"deref\":[");
        for (int k = 0; k < nderef; k++) {
            unsigned char b[256]; unsigned long long readat = 0;
            int got = read_deref(k, dr, b, &readat);
            printf("%s{\"at\":\"0x%llx\",\"hex\":\"", k ? "," : "", readat);
            for (int j = 0; j < got; j++) printf("%02x", b[j]);
            printf("\"}");
        }
        printf("]");
    }
    if (g_stackdepth > 0) {
        unsigned long long st[64]; int ns = unwind_fp(r, st, g_stackdepth);
        printf(",\"stack\":[");
        for (int i = 0; i < ns; i++) printf("%s\"0x%llx\"", i ? "," : "", st[i]);
        printf("]");
    }
    printf("}\n");
}

static int alloc_slot(void) {
    for (int i = 0; i < nt; i++) if (fds[i] <= 0) return i;   // reusa una ranura liberada
    return nt < MAXT ? nt++ : -1;
}

// Arma un bp base (isret=0, ischain=0) sobre [tid] en la dirección objetivo. Devuelve 0 si ya estaba o no se pudo.
static int arm_base(int tid) {
    for (int i = 0; i < nt; i++) if (fds[i] > 0 && !isret[i] && !ischain[i] && btid[i] == tid) return 0;  // ya armado
    int slot = alloc_slot(); if (slot < 0) return 0;
    int fd = perf_open(tid, g_addr, g_bptype, g_blen);
    if (fd < 0) { if (!g_firsterr) g_firsterr = errno; return 0; }
    void* rg = mmap(0, PS * 2, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (rg == MAP_FAILED) { if (!g_firsterr) g_firsterr = errno; close(fd); return 0; }
    ioctl(fd, PERF_EVENT_IOC_RESET, 0); ioctl(fd, PERF_EVENT_IOC_ENABLE, 0);
    fds[slot] = fd; rings[slot] = rg; isret[slot] = 0; ischain[slot] = 0; btid[slot] = tid; rettid[slot] = 0; retaddr[slot] = 0;
    return 1;
}

// A: arma el watchpoint de la cadena (en g_chain_addr) sobre [tid]. Devuelve 0 si ya estaba o no se pudo.
static int arm_chain(int tid) {
    for (int i = 0; i < nt; i++) if (fds[i] > 0 && ischain[i] && btid[i] == tid) return 0;  // ya armado
    int slot = alloc_slot(); if (slot < 0) return 0;
    int fd = perf_open(tid, g_chain_addr, g_chain_wtype, g_chain_wlen);
    if (fd < 0) { if (!g_firsterr) g_firsterr = errno; return 0; }
    void* rg = mmap(0, PS * 2, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (rg == MAP_FAILED) { close(fd); return 0; }
    ioctl(fd, PERF_EVENT_IOC_RESET, 0); ioctl(fd, PERF_EVENT_IOC_ENABLE, 0);
    fds[slot] = fd; rings[slot] = rg; isret[slot] = 0; ischain[slot] = 1; btid[slot] = tid; rettid[slot] = 0; retaddr[slot] = 0;
    return 1;
}

// A: tras el primer trigger, desarma (si oneshot) los bp base y arma el watch en todos los tids vivos.
static void arm_chain_all(int pid) {
    if (g_chain_oneshot) {
        for (int i = 0; i < nt; i++) if (fds[i] > 0 && !ischain[i]) {
            ioctl(fds[i], PERF_EVENT_IOC_DISABLE, 0); munmap(rings[i], PS * 2); close(fds[i]); fds[i] = -1;
        }
    }
    char td[48]; snprintf(td, sizeof td, "/proc/%d/task", pid);
    DIR* d = opendir(td); if (!d) return; struct dirent* e;
    while ((e = readdir(d))) { int t = atoi(e->d_name); if (t > 0) arm_chain(t); }
    closedir(d);
}

static void push_entry(int slot, unsigned long long t, unsigned long long* r) {
    if (nentry[slot] == NENT) {  // lleno: descarta la mas vieja
        memmove(entryreg[slot][0], entryreg[slot][1], sizeof(entryreg[slot][0]) * (NENT - 1));
        memmove(&entrytime[slot][0], &entrytime[slot][1], sizeof(entrytime[slot][0]) * (NENT - 1));
        nentry[slot]--;
    }
    memcpy(entryreg[slot][nentry[slot]], r, sizeof(unsigned long long) * NREG);
    entrytime[slot][nentry[slot]++] = t;
}
// Toma (y quita) la entrada mas reciente con time < t, copiando sus regs a out; 0 si no hay.
static int take_entry(int slot, unsigned long long t, unsigned long long* out) {
    for (int i = nentry[slot]; i-- > 0;) if (entrytime[slot][i] < t) {
        memcpy(out, entryreg[slot][i], sizeof(unsigned long long) * NREG);
        for (int j = i; j + 1 < nentry[slot]; j++) { memcpy(entryreg[slot][j], entryreg[slot][j + 1], sizeof(entryreg[slot][j])); entrytime[slot][j] = entrytime[slot][j + 1]; }
        nentry[slot]--; return 1;
    }
    return 0;
}

static void open_ret_bp(int tid, unsigned long long lr, unsigned long long* entry_r, unsigned long long etime) {
    if (!lr) return;
    for (int i = 0; i < nt; i++) if (fds[i] > 0 && isret[i] && rettid[i] == tid && retaddr[i] == lr) {
        push_entry(i, etime, entry_r); return;  // dedupe: apila otra entrada pendiente
    }
    int slot = alloc_slot(); if (slot < 0) { g_ret_bank_full = 1; return; }  // banco HW lleno: este retorno no se arma → faltarán samples
    int fd = perf_open(tid, lr, HW_BREAKPOINT_X, g_blen);
    if (fd < 0) { g_ret_bank_full = 1; return; }  // perf_open falló (ENOSPC = banco de breakpoints HW lleno): faltarán samples de retorno
    void* rg = mmap(0, PS * 2, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (rg == MAP_FAILED) { close(fd); return; }
    ioctl(fd, PERF_EVENT_IOC_RESET, 0); ioctl(fd, PERF_EVENT_IOC_ENABLE, 0);
    fds[slot] = fd; rings[slot] = rg; isret[slot] = 1; ischain[slot] = 0; rettid[slot] = tid; retaddr[slot] = lr; btid[slot] = tid;
    nentry[slot] = 0; push_entry(slot, etime, entry_r);  // guarda la foto de entrada para el deref al retornar
}

// --follow-threads: perf es por-tid, así que re-arma el bp (base o chain) sobre los tids nuevos y libera los muertos.
static void rescan(int pid) {
    char td[48]; snprintf(td, sizeof td, "/proc/%d/task", pid);
    DIR* d = opendir(td); if (!d) return;
    int cur[MAXT], nc = 0; struct dirent* e;
    while ((e = readdir(d)) && nc < MAXT) { int t = atoi(e->d_name); if (t > 0) cur[nc++] = t; }
    closedir(d);
    for (int i = 0; i < nt; i++) {                 // libera las ranuras de tids que murieron
        if (fds[i] <= 0) continue;
        int found = 0; for (int j = 0; j < nc; j++) if (cur[j] == btid[i]) { found = 1; break; }
        if (!found) { ioctl(fds[i], PERF_EVENT_IOC_DISABLE, 0); munmap(rings[i], PS * 2); close(fds[i]); fds[i] = -1; }
    }
    for (int j = 0; j < nc; j++) { if (g_chain_active) arm_chain(cur[j]); else arm_base(cur[j]); }  // arma los nuevos
}

// Procesa los PERF_RECORD_SAMPLE del ring idx. Para tras 'need' hits contables.
// headSnap: leer solo hasta esa marca (rings de RET, ver el bucle principal); NULL = hasta el head actual.
static void drain(int idx, int need, int* hits, const unsigned long long* headSnap) {
    void* ring = rings[idx];
    struct perf_event_mmap_page* m = (struct perf_event_mmap_page*)ring;
    unsigned long long head = headSnap ? *headSnap : m->data_head; __sync_synchronize();
    char* base = (char*)ring + (m->data_offset ? m->data_offset : (unsigned long long)PS);
    unsigned long long size = m->data_size ? m->data_size : (unsigned long long)PS;
    unsigned long long off = m->data_tail;
    static unsigned long long rec_[64]; char* rec = (char*)rec_;  // 512 B alineados a 8 (sample ~304 B)
    if (head - off > size) off = head;  // el kernel piso datos sin leer: se descarta
    while (off < head && *hits < need) {
        // Copia el registro (cabecera + cuerpo) con indice modular: puede cruzar el final del ring de datos.
        struct perf_event_header hd;
        for (unsigned i = 0; i < sizeof hd; i++) ((char*)&hd)[i] = base[(off + i) % size];
        if (hd.size < sizeof hd || hd.size > head - off) break;
        if (hd.size > sizeof rec_) { off += hd.size; continue; }
        for (unsigned i = 0; i < hd.size; i++) rec[i] = base[(off + i) % size];
        struct perf_event_header* h = (struct perf_event_header*)rec;
        if (h->type == PERF_RECORD_SAMPLE) {
            char* p = (char*)h + sizeof(*h);
            unsigned long long ip; memcpy(&ip, p, 8); p += 8; (void)ip;
            unsigned int tid; memcpy(&tid, p + 4, 4); p += 8;
            unsigned long long stime; memcpy(&stime, p, 8); p += 8;
            unsigned long long abi; memcpy(&abi, p, 8); p += 8; (void)abi;
            unsigned long long r[NREG]; memcpy(r, p, sizeof r);
            if (mode_ret && !isret[idx] && !ischain[idx]) {
                open_ret_bp((int)tid, get_lr(g_pid, r), r, stime);   // hit de entrada: guarda regs + arma el retorno, no cuenta
            } else if (isret[idx]) {
                unsigned long long er[NREG];
                if (take_entry(idx, stime, er)) {              // sin entrada previa: no inventar
                    freeze_target();
                    emit_sample(tid, r, 1, er, 0);             // deref con los regs de ENTRADA (buffer de salida relleno)
                    (*hits)++;
                }
            } else if (ischain[idx]) {                         // A: hit del watchpoint = el PC que escribe
                freeze_target();
                emit_sample(tid, r, 0, r, 1);
                (*hits)++;
            } else if (g_chain) {                              // bp base con cadena: dispara el armado, no cuenta
                if (!g_chain_active && filter_pass(r)) {
                    unsigned long long basev = r[g_chain_reg] + (unsigned long long)g_chain_off;
                    unsigned long long tgt = basev;
                    if (g_chain_chase) { unsigned long long pp = 0; tgt = (readmem(g_pid, basev, &pp, 8) == 8) ? pp + (unsigned long long)g_chain_off2 : 0; }
                    if (tgt) { g_chain_addr = tgt; g_chain_active = 1; g_need_chain_arm = 1;
                               printf("{\"chainarm\":\"0x%llx\",\"tid\":%u}\n", tgt, tid); }
                }
            } else {                                           // bp base normal (con/ sin filtro)
                if (filter_pass(r)) {
                    freeze_target();
                    emit_sample(tid, r, 0, r, 0);
                    (*hits)++;
                }
            }
        }
        off += h->size;
    }
    m->data_tail = head; __sync_synchronize();
}

int main(int argc, char** argv) {
    if (argc < 12 || argc > 15) { fprintf(stderr, "uso: %s <pid> <addrHex> <x|w|rw> <count> <timeoutMs> <len> <derefHex|-> <ret 0|1> <follow 0|1> <outfile|-> <stop 0|1> [<filterHex|->] [<chainHex|->] [<stackDepth 0..64>]\n", argv[0]); return 2; }
    int pid = atoi(argv[1]); g_pid = pid;
    g_addr = strtoull(argv[2], 0, 16);
    g_bptype = !strcmp(argv[3], "w") ? HW_BREAKPOINT_W
             : !strcmp(argv[3], "rw") ? (HW_BREAKPOINT_R | HW_BREAKPOINT_W) : HW_BREAKPOINT_X;
    int count = atoi(argv[4]); if (count < 1 || count > 64) return 2;
    int timeoutMs = atoi(argv[5]); if (timeoutMs < 1 || timeoutMs > 600000) return 2;
    g_blen = bp_len(atoi(argv[6]));
    if (strcmp(argv[7], "-")) { char raw[1024]; if (unhex(argv[7], raw, sizeof raw) >= 0) parse_derefs(raw); }
    mode_ret = !strcmp(argv[8], "1");
    g_follow = !strcmp(argv[9], "1");
    const char* outfile = argv[10];
    g_stop = !strcmp(argv[11], "1");
    const char* filterHex = argc > 12 ? argv[12] : "-";
    const char* chainHex  = argc > 13 ? argv[13] : "-";
    g_stackdepth = argc > 14 ? atoi(argv[14]) : 0;
    if (g_stackdepth < 0) g_stackdepth = 0; if (g_stackdepth > 64) g_stackdepth = 64;
    if (strcmp(filterHex, "-")) { char raw[1024]; if (unhex(filterHex, raw, sizeof raw) >= 0) parse_filter(raw); }
    if (strcmp(chainHex, "-"))  { char raw[256];  if (unhex(chainHex,  raw, sizeof raw) >= 0) parse_chain(raw); }

    if (strcmp(outfile, "-")) {                     // modo desatendido: desacoplar del daemon
        pid_t c = fork();
        if (c < 0) { perror("fork"); return 1; }
        if (c > 0) { printf("{\"watch\":%d}\n", c); return 0; }
        setsid(); signal(SIGHUP, SIG_IGN);
        if (!freopen(outfile, "w", stdout)) _exit(1);
        freopen("/dev/null", "w", stderr);  // suelta el pipe del daemon (redirectErrorStream): readText() ve EOF YA,
                                            // si no, el hijo detach retiene fd2 todo el timeout y el watch corre síncrono (cap de ~15s)
    }

    PS = sysconf(_SC_PAGESIZE);
    setvbuf(stdout, 0, _IOLBF, 0);
    atexit(cleanup);
    signal(SIGTERM, on_sig); signal(SIGINT, on_sig); signal(SIGSEGV, on_sig); signal(SIGALRM, on_sig);

    char td[48]; snprintf(td, sizeof td, "/proc/%d/task", pid);
    DIR* d = opendir(td); if (!d) { fprintf(stderr, "sin /proc/%d/task\n", pid); return 1; }
    struct dirent* e; int ntids = 0;
    while ((e = readdir(d)) && nt < MAXT) {
        int tid = atoi(e->d_name); if (tid <= 0) continue; ntids++;
        arm_base(tid);
    }
    closedir(d);
    int opened = 0; for (int i = 0; i < nt; i++) if (fds[i] > 0) opened++;
    printf("{\"opened\":%d,\"of\":%d,\"errno\":%d}\n", opened, ntids, g_firsterr);
    if (opened == 0 && !g_follow) { printf("{\"done\":true,\"hits\":0,\"timedout\":false,\"stopped\":false,\"alive\":%s}\n", alive(pid) ? "true" : "false"); return 0; }

    struct timespec t0; clock_gettime(CLOCK_MONOTONIC, &t0);
    struct timespec lastscan = t0;
    alarm((unsigned)((timeoutMs + 999) / 1000) + 2);  // backstop duro
    int hits = 0, timedout = 0;
    while (hits < count) {
        struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
        long elapsed = (now.tv_sec - t0.tv_sec) * 1000 + (now.tv_nsec - t0.tv_nsec) / 1000000;
        long left = timeoutMs - elapsed;
        if (left <= 0) { timedout = 1; break; }
        if (g_follow) {
            long since = (now.tv_sec - lastscan.tv_sec) * 1000 + (now.tv_nsec - lastscan.tv_nsec) / 1000000;
            if (since >= 40) { rescan(pid); lastscan = now; }
        }
        long cap = g_follow ? 40 : 200;
        struct pollfd pf[MAXT]; int map[MAXT], np = 0;
        for (int i = 0; i < nt; i++) if (fds[i] > 0) { pf[np].fd = fds[i]; pf[np].events = POLLIN; map[np] = i; np++; }
        int r = poll(pf, np, (int)(left < cap ? left : cap));
        if (r < 0) break;
        if (r == 0) { if (g_need_chain_arm) { arm_chain_all(pid); g_need_chain_arm = 0; } continue; }
        if (mode_ret) {
            // Captura-en-retorno: una RET leída antes que la entrada de su misma llamada se tiraba y dejaba esa entrada vieja en
            // la cola; otra RET luego la tomaba (largo de una llamada con el BUFFER de otra). Se marca hasta dónde leer cada
            // ring de RET, se vacían TODAS las entradas (aunque poll no las haya despertado) y recién ahí los RET hasta la marca.
            // Los rings de RET que abra esa pasada (open_ret_bp) no tienen marca: se leen en la vuelta siguiente.
            unsigned long long snap[MAXT]; int snapped[MAXT] = {0}; int nt0 = nt;
            for (int i = 0; i < nt0; i++) if (fds[i] > 0 && isret[i]) { snap[i] = ((struct perf_event_mmap_page*)rings[i])->data_head; snapped[i] = 1; }
            __sync_synchronize();
            for (int i = 0; i < nt0 && hits < count; i++) if (fds[i] > 0 && !isret[i]) drain(i, count, &hits, NULL);
            for (int i = 0; i < nt0 && hits < count; i++) if (fds[i] > 0 && isret[i] && snapped[i]) drain(i, count, &hits, &snap[i]);
        } else {
            for (int p = 0; p < np && hits < count; p++) if (pf[p].revents & POLLIN) drain(map[p], count, &hits, NULL);
        }
        if (g_need_chain_arm) { arm_chain_all(pid); g_need_chain_arm = 0; }  // A: arma el watch tras el trigger
    }
    cleanup();  // congela antes de reportar
    printf("{\"done\":true,\"hits\":%d,\"timedout\":%s,\"stopped\":%s,\"alive\":%s%s}\n", hits, timedout ? "true" : "false", g_stopped ? "true" : "false", alive(pid) ? "true" : "false", g_ret_bank_full ? ",\"retBankFull\":true" : "");
    return 0;
}

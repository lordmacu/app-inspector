// insp_pcap: captura tráfico a un archivo .pcap desde el daemon root (AF_PACKET).
// Filtra por puerto (tcp/udp) y host (IPv4) para sincronizar frames con una clave capturada por hwbp.
// Uso: insp_pcap <iface|any> <port 0=todos> <hostHex|-> <seconds 1..120> <maxPkts 1..4000> <outfile>
//   hostHex = hex(UTF-8) de una IPv4 "a.b.c.d". Guarda el paquete completo (snaplen 65536).
// stdout al terminar: "packets=N"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <signal.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <arpa/inet.h>
#include <net/if.h>
#include <linux/if_packet.h>
#include <linux/if_ether.h>

static volatile int stop_now = 0;
static void on_alarm(int s) { (void)s; stop_now = 1; }

int main(int argc, char** argv) {
    if (argc != 7) { fprintf(stderr, "uso: %s <iface|any> <port> <hostHex|-> <seconds> <maxPkts> <outfile>\n", argv[0]); return 2; }
    int ifidx = strcmp(argv[1], "any") ? (int)if_nametoindex(argv[1]) : 0;
    if (strcmp(argv[1], "any") && ifidx == 0) { fprintf(stderr, "iface desconocida: %s\n", argv[1]); return 2; }
    int port = atoi(argv[2]); if (port < 0 || port > 65535) return 2;
    unsigned filter_ip = 0;                 // 0 = sin filtro de host
    if (strcmp(argv[3], "-")) {
        char ipd[64]; int n = (int)strlen(argv[3]); if (n % 2 || n / 2 >= (int)sizeof ipd) return 2;
        for (int i = 0; i < n / 2; i++) { unsigned v; if (sscanf(argv[3] + i * 2, "%2x", &v) != 1) return 2; ipd[i] = (char)v; }
        ipd[n / 2] = 0; struct in_addr a; if (!inet_aton(ipd, &a)) { fprintf(stderr, "host inválido\n"); return 2; }
        filter_ip = a.s_addr;
    }
    int seconds = atoi(argv[4]); if (seconds < 1 || seconds > 120) return 2;
    int maxpkts = atoi(argv[5]); if (maxpkts < 1 || maxpkts > 4000) return 2;
    FILE* out = fopen(argv[6], "wb"); if (!out) { perror("fopen"); return 1; }

    int s = socket(AF_PACKET, SOCK_RAW, htons(ETH_P_ALL));
    if (s < 0) { perror("socket"); return 1; }
    if (ifidx) {
        struct sockaddr_ll sll; memset(&sll, 0, sizeof sll);
        sll.sll_family = AF_PACKET; sll.sll_protocol = htons(ETH_P_ALL); sll.sll_ifindex = ifidx;
        if (bind(s, (struct sockaddr*)&sll, sizeof sll) < 0) { perror("bind"); return 1; }
    }
    struct timeval rt = { 0, 200000 }; setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &rt, sizeof rt);

    unsigned gh[6] = { 0xa1b2c3d4, 0x00040002, 0, 0, 65536, 1 };  // pcap global header, LINKTYPE_ETHERNET
    fwrite(gh, sizeof gh, 1, out);

    signal(SIGALRM, on_alarm); signal(SIGTERM, on_alarm); signal(SIGINT, on_alarm);
    alarm((unsigned)seconds);
    unsigned char buf[65536]; int pkts = 0;
    while (!stop_now && pkts < maxpkts) {
        int len = recv(s, buf, sizeof buf, 0);
        if (len <= 0) continue;                       // timeout de 200ms o error → revisa stop_now
        if (port || filter_ip) {                      // con filtro: solo IPv4 tcp/udp
            if (len < 14 + 20) continue;
            if (buf[12] != 0x08 || buf[13] != 0x00) continue;        // ethertype IPv4
            const unsigned char* ip = buf + 14; int ihl = (ip[0] & 0x0f) * 4; if (ihl < 20) continue;
            int proto = ip[9];
            if (filter_ip) { unsigned src, dst; memcpy(&src, ip + 12, 4); memcpy(&dst, ip + 16, 4);
                             if (src != filter_ip && dst != filter_ip) continue; }
            if (port) { if (proto != 6 && proto != 17) continue;
                        if (len < 14 + ihl + 4) continue;
                        const unsigned char* l4 = ip + ihl;
                        int sp = (l4[0] << 8) | l4[1], dp = (l4[2] << 8) | l4[3];
                        if (sp != port && dp != port) continue; }
        }
        struct timeval tv; gettimeofday(&tv, 0);
        unsigned ph[4] = { (unsigned)tv.tv_sec, (unsigned)tv.tv_usec, (unsigned)len, (unsigned)len };
        fwrite(ph, sizeof ph, 1, out); fwrite(buf, 1, len, out); pkts++;
    }
    fclose(out);
    printf("packets=%d\n", pkts);
    return 0;
}

// Tries a vsock connection to every port in a range of one context ID and prints what answered.
// Usage: vscan CID FIRST LAST. Also prints this guest's own context ID.
#include <errno.h>
#include <fcntl.h>
#include <linux/vm_sockets.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    unsigned cid = strtoul(argv[1], 0, 10), first = strtoul(argv[2], 0, 10), last = strtoul(argv[3], 0, 10);
    unsigned local = 0;
    int device = open("/dev/vsock", O_RDONLY);
    if (device >= 0 && ioctl(device, IOCTL_VM_SOCKETS_GET_LOCAL_CID, &local) == 0) printf("local %u\n", local);
    else printf("local unknown errno %d\n", errno);
    if (device >= 0) close(device);
    static unsigned counts[256];
    unsigned open_ports = 0;
    for (unsigned port = first; port <= last && port >= first; port++) {
        int s = socket(AF_VSOCK, SOCK_STREAM, 0);
        if (s < 0) {
            perror("socket");
            return 3;
        }
        struct timeval timeout = {1, 0};
        if (setsockopt(s, AF_VSOCK, SO_VM_SOCKETS_CONNECT_TIMEOUT_OLD, &timeout, sizeof timeout) ||
            setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof timeout)) {
            perror("setsockopt");
            close(s);
            return 4;
        }
        struct sockaddr_vm target = {.svm_family = AF_VSOCK, .svm_cid = cid, .svm_port = port};
        if (connect(s, (struct sockaddr *)&target, sizeof target) == 0) {
            char byte;
            ssize_t got = read(s, &byte, 1);
            printf("open %u read %zd errno %d\n", port, got, got < 0 ? errno : 0);
            open_ports++;
        } else {
            counts[errno & 0xFF]++;
        }
        close(s);
    }
    for (int e = 0; e < 256; e++)
        if (counts[e]) printf("errno %d %s count %u\n", e, strerror(e), counts[e]);
    printf("cid %u ports %u-%u open %u\n", cid, first, last, open_ports);
    return 0;
}

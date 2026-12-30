// PID 1 of the gate guest. It connects one vsock stream to the owner, hands it to the JVM probe as
// standard input and output, and powers the guest off when the probe exits.
#include <errno.h>
#include <fcntl.h>
#include <linux/vm_sockets.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/reboot.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define PORT 5000

static void say(const char *text) {
    int console = open("/dev/console", O_WRONLY | O_NOCTTY | O_CLOEXEC);
    if (console >= 0) {
        (void)!write(console, text, strlen(text));
        close(console);
    }
}

static void off(void) {
    sync();
    reboot(RB_POWER_OFF);
    for (;;) pause();
}

int main(void) {
    mount("dev", "/dev", "devtmpfs", MS_NOSUID | MS_NOEXEC, "mode=0755");
    mount("proc", "/proc", "proc", MS_NOSUID | MS_NODEV | MS_NOEXEC, 0);
    mount("sysfs", "/sys", "sysfs", MS_NOSUID | MS_NODEV | MS_NOEXEC, 0);
    mount("tmpfs", "/tmp", "tmpfs", MS_NOSUID | MS_NODEV, "size=32m,mode=1777");
    sethostname("guest", 5);

    int stream = -1;
    for (int attempt = 0; attempt < 200 && stream < 0; attempt++) {
        stream = socket(AF_VSOCK, SOCK_STREAM, 0);
        struct sockaddr_vm host = {.svm_family = AF_VSOCK, .svm_cid = VMADDR_CID_HOST, .svm_port = PORT};
        if (stream >= 0 && connect(stream, (struct sockaddr *)&host, sizeof host) != 0) {
            close(stream);
            stream = -1;
            struct timespec wait = {0, 5 * 1000 * 1000};
            nanosleep(&wait, 0);
        }
    }
    if (stream < 0) {
        say("init: no vsock connection\n");
        off();
    }

    pid_t probe = fork();
    if (probe == 0) {
        dup2(stream, 0);
        dup2(stream, 1);
        int quiet = open("/dev/null", O_WRONLY);
        dup2(quiet, 2);
        close(stream);
        close(quiet);
        char *argv[] = {"/opt/jre/bin/java", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData",
                        "-Xshare:auto", "-Xmx64m", "-Xss512k", "-cp", "/opt/probe", "Probe", 0};
        char *envp[] = {"PATH=/bin", "HOME=/tmp", 0};
        execve(argv[0], argv, envp);
        _exit(127);
    }
    close(stream);
    for (;;) {
        int status;
        pid_t ended = wait(&status);
        if (ended == probe || (ended < 0 && errno == ECHILD)) break;
    }
    off();
}

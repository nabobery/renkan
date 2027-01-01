// A test helper app that LaunchServices starts, so it is its own responsible process. It starts the owner as an
// ordinary child with pipes, reports both PIDs, and closes the owner's input once the stop file appears.
// Arguments: owner kernel root scratch events report stop [control]
// With a control file it first opens that file itself and reports the errno, so a TCC check on the app is seen apart
// from one on the VZ service.
#include <errno.h>
#include <fcntl.h>
#include <spawn.h>
#include <stdio.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

int main(int argc, char **argv) {
    if (argc != 8 && argc != 9) return 64;
    int control = 0;
    if (argc == 9) {
        int fd = open(argv[8], O_RDONLY | O_CLOEXEC);
        control = fd < 0 ? errno : 0;
        if (fd >= 0) close(fd);
    }
    int input[2], output[2];
    if (pipe(input) || pipe(output)) return 71;
    int events = open(argv[5], O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (events < 0) return 73;
    posix_spawn_file_actions_t actions;
    posix_spawn_file_actions_init(&actions);
    posix_spawn_file_actions_adddup2(&actions, input[0], 0);
    posix_spawn_file_actions_adddup2(&actions, output[1], 1);
    posix_spawn_file_actions_adddup2(&actions, events, 2);
    // The owner must hold no end of its own pipes beyond its standard streams, or closing its input never reaches it.
    int ends[] = {input[0], input[1], output[0], output[1]};
    for (int i = 0; i < 4; i++) {
        if (ends[i] > 2) posix_spawn_file_actions_addclose(&actions, ends[i]);
    }
    char *arguments[] = {argv[1], "--kernel", argv[2], "--root", argv[3], "--scratch", argv[4], NULL};
    char *empty[] = {NULL};
    pid_t owner;
    if (posix_spawn(&owner, argv[1], &actions, NULL, arguments, empty)) return 71;
    close(input[0]);
    close(output[1]);
    FILE *report = fopen(argv[6], "w");
    if (!report) return 73;
    fprintf(report, "{\"host\": %d, \"owner\": %d, \"controlErrno\": %d}\n", getpid(), owner, control);
    fclose(report);
    for (int waited = 0; access(argv[7], F_OK) != 0 && waited < 3000; waited++) usleep(10000);
    close(input[1]);
    int status = 0;
    waitpid(owner, &status, 0);
    report = fopen(argv[6], "a");
    if (report) {
        fprintf(report, "{\"ownerStatus\": %d}\n", status);
        fclose(report);
    }
    return 0;
}

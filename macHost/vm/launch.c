#include <dlfcn.h>
#include <spawn.h>
#include <unistd.h>

extern char **environ;

int main(int argc, char **argv) {
    posix_spawnattr_t attr;
    int (*disclaim)(posix_spawnattr_t *, int) = dlsym(RTLD_DEFAULT, "responsibility_spawnattrs_setdisclaim");
    if (argc < 2 || !disclaim || posix_spawnattr_init(&attr) ||
        posix_spawnattr_setflags(&attr, POSIX_SPAWN_SETEXEC) || disclaim(&attr, 1)) return 64;
    return posix_spawn(NULL, argv[1], NULL, &attr, argv + 1, environ);
}

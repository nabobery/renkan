#import <AppKit/AppKit.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <xpc/xpc.h>

extern OSStatus readSyntheticItem(NSString *, const char *);
extern int sandbox_check(pid_t, const char *, int, ...);
extern int csops(pid_t, unsigned, void *, size_t);

static void emit(NSDictionary *event) {
    NSData *json = [NSJSONSerialization dataWithJSONObject:event options:0 error:nil];
    fwrite(json.bytes, 1, json.length, stdout);
    putchar('\n');
    fflush(stdout);
}

#ifdef WITH_JVM
static dispatch_semaphore_t entered;
static xpc_object_t blocked;
#endif

static xpc_connection_t connectService(const char *requirement) {
    NSString *name = [NSBundle.mainBundle.bundleIdentifier stringByAppendingString:@".worker"];
    xpc_connection_t peer = xpc_connection_create(name.UTF8String, NULL);
    if (xpc_connection_set_peer_code_signing_requirement(peer, requirement)) exit(2);
    xpc_connection_set_event_handler(peer, ^(xpc_object_t event) {
#ifdef WITH_JVM
        if (xpc_get_type(event) == XPC_TYPE_DICTIONARY && xpc_dictionary_get_bool(event, "entered")) {
            blocked = event;
            dispatch_semaphore_signal(entered);
        }
#endif
    });
    xpc_connection_activate(peer);
    return peer;
}

static xpc_object_t sendRequest(xpc_connection_t peer, xpc_object_t message) {
    xpc_object_t reply = xpc_connection_send_message_with_reply_sync(peer, message);
    if (xpc_get_type(reply) != XPC_TYPE_DICTIONARY) {
        fprintf(stderr, "XPC failure: %s\n", xpc_dictionary_get_string(reply, XPC_ERROR_KEY_DESCRIPTION));
        exit(2);
    }
    pid_t pid = xpc_connection_get_pid(peer);
    if (pid <= 1 || pid != xpc_dictionary_get_int64(reply, "pid")) exit(2);
    return reply;
}

#ifdef WITH_JVM
static void lifecycle(NSString *mode, const char *requirement, xpc_connection_t peer,
                      pid_t pid, xpc_object_t start) {
    if ([mode isEqual:@"restart"]) {
        xpc_connection_t other = connectService(requirement);
        xpc_object_t second = sendRequest(other, xpc_dictionary_create_empty());
        BOOL refused = xpc_connection_get_pid(other) == pid && xpc_dictionary_get_bool(second, "refused");
        xpc_connection_cancel(other);
        BOOL replay = xpc_dictionary_get_bool(sendRequest(peer, start), "refused");
        if (xpc_connection_get_pid(peer) != pid || kill(pid, SIGKILL)) exit(2);
        for (int i = 0; i < 200 && !kill(pid, 0); ++i) usleep(10000);
        if (!kill(pid, 0) || errno != ESRCH) exit(2);
        xpc_connection_t fresh = connectService(requirement);
        xpc_object_t stale = sendRequest(fresh, start);
        emit(@{@"second": @(refused), @"replay": @(replay), @"newPID": @(xpc_connection_get_pid(fresh)),
               @"stale": @(xpc_dictionary_get_bool(stale, "refused"))});
        xpc_connection_cancel(fresh);
    } else if ([mode isEqual:@"timeout"] || [mode isEqual:@"death"] ||
               [mode isEqual:@"watch"] || [mode hasPrefix:@"group"]) {
        xpc_object_t request = xpc_dictionary_create_empty();
        xpc_dictionary_set_bool(request, "hang", true);
        xpc_connection_send_message_with_reply(peer, request, NULL, ^(xpc_object_t response) {
            if (xpc_get_type(response) == XPC_TYPE_DICTIONARY) _exit(3);
        });
        if (dispatch_semaphore_wait(entered, dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC))) exit(2);
        if (xpc_connection_get_pid(peer) != pid || xpc_dictionary_get_int64(blocked, "pid") != pid) exit(2);
        pid_t child = xpc_dictionary_get_int64(blocked, "child");
        emit(@{@"child": @(child), @"error": @(xpc_dictionary_get_int64(blocked, "childError")),
               @"live": @(child > 1 && !kill(child, 0))});
        if ([mode hasPrefix:@"group"]) {
            if (getchar() != 'G') exit(2);
            if ([mode isEqual:@"groupCancel"]) {
                if (getchar() != 'D') exit(2);
                return;
            }
        }
        if (![mode isEqual:@"timeout"]) kill(getpid(), SIGKILL);
        if (xpc_connection_get_pid(peer) != pid || kill(pid, SIGKILL)) exit(2);
    } else if ([mode isEqual:@"seed"] || [mode isEqual:@"boards"] || [mode isEqual:@"headlessSeed"]) {
        if (xpc_connection_get_pid(peer) != pid || kill(pid, SIGKILL)) exit(2);
    }
}
#endif

int main(int argc, const char **argv) {
    @autoreleasepool {
        if (argc != 8) return 2;
        alarm(15);
#ifdef WITH_JVM
        entered = dispatch_semaphore_create(0);
#endif
        NSString *mode = @(argv[4]);
        NSRunningApplication *finder = nil;
        if ([mode isEqual:@"switch"]) {
            NSString *known = [@(argv[5]) stringByAppendingString:@"known"];
            [[NSPasteboard pasteboardWithName:known] releaseGlobally];
        }
        if ([mode isEqual:@"headless"]) {
            finder = [NSRunningApplication runningApplicationsWithBundleIdentifier:@"com.apple.finder"].firstObject;
        }
        xpc_connection_t peer = connectService(argv[1]);
        int fd = open(argv[2], O_RDONLY | O_NOFOLLOW);
        struct stat file;
        if (fd < 0 || fstat(fd, &file)) return 2;
        char buf[64] = {};
        ssize_t n = read(fd, buf, sizeof(buf));
        BOOL match = n == (ssize_t)strlen(argv[3]) && !memcmp(buf, argv[3], n);
        NSPasteboard *paste = nil;
        OSStatus item = -1;
        if ([mode isEqual:@"controls"]) {
            [NSApplication.sharedApplication setActivationPolicy:NSApplicationActivationPolicyProhibited];
            [NSApp finishLaunching];
            NSString *root = [@(argv[2]) stringByDeletingLastPathComponent];
            item = readSyntheticItem([root stringByAppendingPathComponent:@"test.keychain-db"], argv[5]);
        }
        if ([mode isEqual:@"controls"] || [mode isEqual:@"headless"]) {
            paste = [NSPasteboard pasteboardWithName:@(argv[5])];
            [paste clearContents];
            if (![paste setString:@"synthetic" forType:NSPasteboardTypeString] ||
                ![[paste stringForType:NSPasteboardTypeString] isEqual:@"synthetic"]) return 2;
        }
        xpc_object_t request = xpc_dictionary_create_empty();
        if (finder && !finder.terminated) xpc_dictionary_set_int64(request, "finder", finder.processIdentifier);
        xpc_dictionary_set_string(request, "file", argv[2]);
        xpc_dictionary_set_string(request, "mode", argv[4]);
        xpc_dictionary_set_string(request, "token", argv[5]);
        xpc_dictionary_set_int64(request, "device", file.st_dev);
        xpc_dictionary_set_uint64(request, "inode", file.st_ino);
        xpc_dictionary_set_int64(request, "tcp", atoi(argv[6]));
        xpc_dictionary_set_int64(request, "udp", atoi(argv[7]));
        xpc_object_t reply = sendRequest(peer, request);
        if (![mode isEqual:@"headless"]) [paste releaseGlobally];
        pid_t pid = xpc_connection_get_pid(peer);
        unsigned flags = 0;
        if (csops(pid, 0, &flags, sizeof(flags))) return 2;
        size_t length;
        const void *bytes = xpc_dictionary_get_data(reply, "checks", &length);
        if (!bytes) return 2;
        NSData *data = [NSData dataWithBytes:bytes length:length];
        NSDictionary *checks = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
        int64_t error = xpc_dictionary_get_int64(reply, "error");
        int sandbox = sandbox_check(pid, NULL, 0);
        int parent = sandbox_check(getpid(), NULL, 0);
        emit(@{@"finder": @(finder && !finder.terminated ? finder.processIdentifier : 0), @"pid": @(pid),
               @"flags": @(flags), @"sandbox": @(sandbox), @"checks": checks, @"parentItem": @(item),
               @"parent": @(parent), @"read": @(match), @"error": @(error)});
        close(fd);
#ifdef WITH_JVM
        if (match && parent == 0 && sandbox == 1 && (flags & 0x10000) &&
            (error == EPERM || error == EACCES)) {
            const char *challenge = xpc_dictionary_get_string(reply, "challenge");
            if (!challenge) return 2;
            xpc_object_t start = xpc_dictionary_create_empty();
            xpc_dictionary_set_bool(start, "start", true);
            xpc_dictionary_set_string(start, "challenge", challenge);
            xpc_dictionary_set_bool(start, "sourceB", [mode isEqual:@"B"] || [mode isEqual:@"switch"]
                                    || [mode isEqual:@"headlessSwitch"]);
            xpc_object_t java = sendRequest(peer, start);
            if (pid != xpc_connection_get_pid(peer) || xpc_dictionary_get_bool(java, "refused")) return 2;
            if ([mode isEqual:@"headless"]) [paste releaseGlobally];
            if ([mode isEqual:@"headlessSwitch"]) {
                [[NSPasteboard pasteboardWithName:@(argv[5])] releaseGlobally];
            }
            emit(@{@"headless": @(xpc_dictionary_get_bool(java, "headless")),
                   @"appKitClass": @(xpc_dictionary_get_bool(java, "appKitClass")),
                   @"marker": @(xpc_dictionary_get_bool(java, "marker")),
                   @"boardCount": @(xpc_dictionary_get_int64(java, "boardCount")),
                   @"boardStatus": @(xpc_dictionary_get_int64(java, "boardStatus")),
                   @"startupNs": @(xpc_dictionary_get_uint64(java, "startupNs")),
                   @"message": @(xpc_dictionary_get_string(java, "message") ?: ""),
                   @"loadError": @(xpc_dictionary_get_string(java, "loadError") ?: ""),
                   @"status": @(xpc_dictionary_get_int64(java, "status"))});
            if (xpc_dictionary_get_uint64(java, "startupNs")) lifecycle(mode, argv[1], peer, pid, start);
        }
#endif
        xpc_connection_cancel(peer);
    }
    return 0;
}

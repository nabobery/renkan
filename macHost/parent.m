#import <Foundation/Foundation.h>
#include <fcntl.h>
#include <xpc/xpc.h>

extern int sandbox_check(pid_t, const char *, int, ...);
extern int csops(pid_t, unsigned, void *, size_t);

static void emit(NSDictionary *event) {
    NSData *json = [NSJSONSerialization dataWithJSONObject:event options:0 error:nil];
    fwrite(json.bytes, 1, json.length, stdout);
    putchar('\n');
    fflush(stdout);
}

static xpc_object_t sendRequest(xpc_connection_t peer, xpc_object_t message) {
    xpc_object_t reply = xpc_connection_send_message_with_reply_sync(peer, message);
    if (xpc_get_type(reply) != XPC_TYPE_DICTIONARY) {
        fprintf(stderr, "XPC failure: %s\n", xpc_dictionary_get_string(reply, XPC_ERROR_KEY_DESCRIPTION));
        exit(2);
    }
    return reply;
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        if (argc != 4) return 2;
        alarm(15);
        NSString *name = [NSBundle.mainBundle.bundleIdentifier stringByAppendingString:@".worker"];
        xpc_connection_t peer = xpc_connection_create(name.UTF8String, NULL);
        if (xpc_connection_set_peer_code_signing_requirement(peer, argv[1])) return 2;
        xpc_connection_set_event_handler(peer, ^(xpc_object_t event) {});
        xpc_connection_activate(peer);

        int fd = open(argv[2], O_RDONLY | O_NOFOLLOW);
        char buf[64] = {};
        ssize_t n = read(fd, buf, sizeof(buf));
        BOOL match = n == (ssize_t)strlen(argv[3]) && !memcmp(buf, argv[3], n);
        xpc_object_t request = xpc_dictionary_create_empty();
        xpc_dictionary_set_string(request, "file", argv[2]);
        xpc_object_t reply = sendRequest(peer, request);
        pid_t pid = xpc_connection_get_pid(peer);
        if (pid <= 1 || pid != xpc_dictionary_get_int64(reply, "pid")) return 2;
        unsigned flags = 0;
        if (csops(pid, 0, &flags, sizeof(flags))) return 2;
        emit(@{@"pid": @(pid), @"flags": @(flags), @"sandbox": @(sandbox_check(pid, NULL, 0)),
               @"parent": @(sandbox_check(getpid(), NULL, 0)), @"read": @(match),
               @"error": @(xpc_dictionary_get_int64(reply, "error"))});
        close(fd);
#ifdef WITH_JVM
        int64_t error = xpc_dictionary_get_int64(reply, "error");
        if (match && sandbox_check(getpid(), NULL, 0) == 0 && sandbox_check(pid, NULL, 0) == 1 &&
            (flags & 0x10000) && (error == EPERM || error == EACCES)) {
            const char *challenge = xpc_dictionary_get_string(reply, "challenge");
            if (!challenge) return 2;
            xpc_object_t start = xpc_dictionary_create_empty();
            xpc_dictionary_set_bool(start, "start", true);
            xpc_dictionary_set_string(start, "challenge", challenge);
            xpc_object_t java = sendRequest(peer, start);
            if (pid != xpc_connection_get_pid(peer) || xpc_dictionary_get_bool(java, "refused")) return 2;
            emit(@{@"startupNs": @(xpc_dictionary_get_uint64(java, "startupNs")),
                   @"message": @(xpc_dictionary_get_string(java, "message") ?: ""),
                   @"loadError": @(xpc_dictionary_get_string(java, "loadError") ?: ""),
                   @"status": @(xpc_dictionary_get_int64(java, "status"))});
        }
#endif
        xpc_connection_cancel(peer);
    }
    return 0;
}

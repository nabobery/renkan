#import <Foundation/Foundation.h>
#include <fcntl.h>
#include <xpc/xpc.h>

#ifdef WITH_JVM
#include <stdatomic.h>
extern void startJVM(xpc_object_t reply);
static atomic_bool claimed;
#endif

static void acceptPeer(xpc_connection_t peer) {
    if (xpc_connection_set_peer_code_signing_requirement(peer, "identifier \"" PARENT_ID "\"")) {
        _exit(2);
    }
#ifdef WITH_JVM
    __block NSUUID *challenge;
    __block BOOL admitted = NO;
#endif
    xpc_connection_set_event_handler(peer, ^(xpc_object_t message) {
#ifdef WITH_JVM
        if (xpc_get_type(message) == XPC_TYPE_ERROR && !admitted) return;
#endif
        if (xpc_get_type(message) == XPC_TYPE_ERROR) _exit(0);
        xpc_object_t reply = xpc_dictionary_create_reply(message);
        if (!reply) _exit(2);
#ifdef WITH_JVM
        if (xpc_dictionary_get_bool(message, "start")) {
            const char *token = xpc_dictionary_get_string(message, "challenge");
            if (challenge && token && !strcmp(challenge.UUIDString.UTF8String, token)) {
                challenge = nil;
                @autoreleasepool {
                    startJVM(reply);
                }
            } else {
                xpc_dictionary_set_bool(reply, "refused", true);
            }
            xpc_connection_send_message(peer, reply);
            return;
        }
        if (atomic_exchange(&claimed, true)) {
            xpc_dictionary_set_bool(reply, "refused", true);
            xpc_connection_send_message(peer, reply);
            return;
        }
        admitted = YES;
        challenge = NSUUID.UUID;
        xpc_dictionary_set_string(reply, "challenge", challenge.UUIDString.UTF8String);
#endif
        const char *path = xpc_dictionary_get_string(message, "file");
        if (!path) _exit(2);
        int fd = open(path, O_RDONLY | O_NOFOLLOW);
        xpc_dictionary_set_int64(reply, "error", fd < 0 ? errno : 0);
        if (fd >= 0) close(fd);
        xpc_dictionary_set_int64(reply, "pid", getpid());
        xpc_connection_send_message(peer, reply);
    });
    xpc_connection_activate(peer);
}

int main(void) {
    alarm(20);
    xpc_main(acceptPeer);
}

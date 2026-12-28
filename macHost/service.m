#import <Foundation/Foundation.h>
#include <fcntl.h>
#include <stdatomic.h>
#include <xpc/xpc.h>

#ifdef CANDIDATES
extern void candidates(xpc_connection_t, xpc_object_t, xpc_object_t);
#else
extern void controls(xpc_object_t, xpc_object_t);
#endif
#ifdef HEADLESS
extern void checkHeadlessBoard(NSString *, bool, xpc_object_t);
#endif
#ifdef WITH_JVM
extern void startJVM(xpc_object_t reply, bool sourceB);
extern void hangJVM(xpc_connection_t peer);
#endif
static atomic_bool claimed;

static void acceptPeer(xpc_connection_t peer) {
    if (xpc_connection_set_peer_code_signing_requirement(peer, "identifier \"" PARENT_ID "\"")) {
        _exit(2);
    }
#ifdef HEADLESS
    __block NSString *boardName;
    __block bool seed;
#endif
    __block NSUUID *challenge;
    __block BOOL admitted = NO;
    xpc_connection_set_event_handler(peer, ^(xpc_object_t message) {
        if (xpc_get_type(message) == XPC_TYPE_ERROR) {
            if (admitted || !atomic_load(&claimed)) _exit(0);
            return;
        }
        xpc_object_t reply = xpc_dictionary_create_reply(message);
        if (!reply) _exit(2);
        xpc_dictionary_set_int64(reply, "pid", getpid());
        if (xpc_dictionary_get_bool(message, "hang") && admitted && !challenge) {
#ifdef WITH_JVM
            hangJVM(peer);
#endif
            _exit(3);
        } else if (xpc_dictionary_get_bool(message, "start")) {
            const char *token = xpc_dictionary_get_string(message, "challenge");
            if (challenge && token && !strcmp(challenge.UUIDString.UTF8String, token)) {
                challenge = nil;
#ifdef WITH_JVM
                @autoreleasepool {
                    startJVM(reply, xpc_dictionary_get_bool(message, "sourceB"));
#ifdef HEADLESS
                    if (boardName) checkHeadlessBoard(boardName, seed, reply);
#endif
                }
#endif
            } else {
                xpc_dictionary_set_bool(reply, "refused", true);
            }
        } else if (atomic_exchange(&claimed, true)) {
            xpc_dictionary_set_bool(reply, "refused", true);
        } else {
            admitted = YES;
            challenge = NSUUID.UUID;
            xpc_dictionary_set_string(reply, "challenge", challenge.UUIDString.UTF8String);
            const char *path = xpc_dictionary_get_string(message, "file");
            if (!path || !xpc_dictionary_get_string(message, "token") ||
                !xpc_dictionary_get_string(message, "mode")) _exit(2);
            int fd = open(path, O_RDONLY | O_NOFOLLOW);
            xpc_dictionary_set_int64(reply, "error", fd < 0 ? errno : 0);
            if (fd >= 0) close(fd);
            @autoreleasepool {
#ifdef HEADLESS
                NSString *mode = @(xpc_dictionary_get_string(message, "mode"));
                if ([mode hasPrefix:@"headless"]) {
                    seed = [mode isEqual:@"headlessSeed"];
                    boardName = @(xpc_dictionary_get_string(message, "token"));
                }
#endif
#ifdef CANDIDATES
                candidates(peer, message, reply);
#else
                controls(message, reply);
#endif
            }
        }
        xpc_connection_send_message(peer, reply);
    });
    xpc_connection_activate(peer);
}

int main(void) {
    alarm(20);
    xpc_main(acceptPeer);
}

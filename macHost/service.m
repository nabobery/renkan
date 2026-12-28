#import <Foundation/Foundation.h>
#include <fcntl.h>
#include <xpc/xpc.h>

static void acceptPeer(xpc_connection_t peer) {
    if (xpc_connection_set_peer_code_signing_requirement(peer, "identifier \"" PARENT_ID "\"")) {
        _exit(2);
    }
    xpc_connection_set_event_handler(peer, ^(xpc_object_t message) {
        if (xpc_get_type(message) == XPC_TYPE_ERROR) _exit(0);
        xpc_object_t reply = xpc_dictionary_create_reply(message);
        const char *path = xpc_dictionary_get_string(message, "file");
        if (!reply || !path) _exit(2);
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

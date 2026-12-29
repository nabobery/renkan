#import <Foundation/Foundation.h>
#import <ApplicationServices/ApplicationServices.h>
#include <fcntl.h>
#include <spawn.h>
#include <sys/event.h>
#include <sys/wait.h>
#include <xpc/xpc.h>

#ifdef HEADLESS
void checkHeadlessBoard(NSString *name, bool seed, xpc_object_t reply) {
    xpc_dictionary_set_bool(reply, "appKitClass", NSClassFromString(@"NSPasteboard") != Nil);
    static PasteboardRef heldUntilExit;
    PasteboardRef board = NULL;
    PasteboardItemID item = NULL;
    CFDataRef value = NULL;
    NSData *marker = [@"synthetic" dataUsingEncoding:NSUTF8StringEncoding];
    OSStatus status = PasteboardCreate((__bridge CFStringRef)name, &board);
    if (!status && seed) status = PasteboardClear(board);
    if (!status && seed) {
        PasteboardSynchronize(board);
        status = PasteboardPutItemFlavor(board, (PasteboardItemID)1, CFSTR("public.utf8-plain-text"),
                                         (__bridge CFDataRef)marker, kPasteboardFlavorNoFlags);
    }
    ItemCount count = 0;
    if (!status) {
        PasteboardSynchronize(board);
        status = PasteboardGetItemCount(board, &count);
    }
    if (!status && count) status = PasteboardGetItemIdentifier(board, 1, &item);
    if (!status && count) status = PasteboardCopyItemFlavorData(board, item, CFSTR("public.utf8-plain-text"), &value);
    xpc_dictionary_set_int64(reply, "boardCount", count);
    xpc_dictionary_set_int64(reply, "boardStatus", status);
    xpc_dictionary_set_bool(reply, "marker", value && [marker isEqualToData:(__bridge NSData *)value]);
    if (value) CFRelease(value);
    if (heldUntilExit) CFRelease(heldUntilExit);
    heldUntilExit = seed ? board : NULL;
    if (!seed && board) CFRelease(board);
}
#else
#import <AppKit/AppKit.h>

static void boards(NSString *name, BOOL seed, NSMutableDictionary *out) {
    if (@available(macOS 15.4, *)) {
        out[@"generalPolicy"] = @(NSPasteboard.generalPasteboard.accessBehavior);
    }
    for (NSString *suffix in @[@"known", @"other"]) {
        NSPasteboard *board = [NSPasteboard pasteboardWithName:[name stringByAppendingString:suffix]];
        if (@available(macOS 15.4, *)) out[@"namedPolicy"] = @(board.accessBehavior);
        if (seed) {
            [board clearContents];
            [board setString:@"source A" forType:NSPasteboardTypeString];
        }
        out[suffix] = @([[board stringForType:NSPasteboardTypeString] isEqual:@"source A"]);
        if (!seed) [board releaseGlobally];
    }
}
#endif

static int watchExit(pid_t parent) {
    int queue = kqueue();
    if (queue < 0) return errno;
    struct kevent registration;
    EV_SET(&registration, parent, EVFILT_PROC, EV_ADD | EV_ONESHOT, NOTE_EXIT, 0, NULL);
    if (kevent(queue, &registration, 1, NULL, 0, NULL) < 0) {
        int error = errno;
        close(queue);
        return error;
    }
    NSString *home = NSHomeDirectory();
    if (![home hasSuffix:@"/Library/Containers/" PARENT_ID ".worker/Data"]) {
        close(queue);
        return EINVAL;
    }
    NSString *path = [home stringByAppendingPathComponent:@"note-exit"];
    int proof = open(path.fileSystemRepresentation, O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW, 0600);
    if (proof < 0) {
        int error = errno;
        close(queue);
        return error;
    }
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        struct kevent event;
        int n;
        do {
            n = kevent(queue, NULL, 0, &event, 1, NULL);
        } while (n < 0 && errno == EINTR);
        if (n == 1 && event.ident == (uintptr_t)parent && (event.fflags & NOTE_EXIT)) {
            _exit(write(proof, "1", 1) == 1 ? 0 : 2);
        }
        close(proof);
        close(queue);
    });
    return 0;
}

static OSStatus preflight(DescType type, const void *data, Size size) {
    AEAddressDesc address;
    OSStatus status = AECreateDesc(type, data, size, &address);
    if (status) return status;
    status = AEDeterminePermissionToAutomateTarget(&address, typeWildCard, typeWildCard, false);
    AEDisposeDesc(&address);
    return status;
}

static int spawnTest(void) {
    pid_t pid;
    char *args[] = {"/usr/bin/true", NULL};
    char *env[] = {NULL};
    int error = posix_spawn(&pid, args[0], NULL, NULL, args, env);
    if (error) return error;
    int status;
    return waitpid(pid, &status, 0) == pid && WIFEXITED(status) && !WEXITSTATUS(status) ? 0 : -1;
}

void candidates(xpc_connection_t peer, xpc_object_t message, xpc_object_t reply) {
    NSString *mode = @(xpc_dictionary_get_string(message, "mode"));
    NSMutableDictionary *out = [NSMutableDictionary dictionary];
#ifndef HEADLESS
    if ([mode isEqual:@"boards"] || [mode isEqual:@"switch"]) {
        boards(@(xpc_dictionary_get_string(message, "token")), [mode isEqual:@"boards"], out);
    }
#endif
    if ([mode isEqual:@"watch"]) {
        out[@"watchError"] = @(watchExit(xpc_connection_get_pid(peer)));
    } else if ([mode hasPrefix:@"group"]) {
        int rc = getpgrp() == getpid() ? 0 : setpgid(0, 0);
        out[@"groupError"] = @(rc == 0 ? 0 : errno);
        out[@"group"] = @(getpgrp());
    } else if ([mode isEqual:@"headless"]) {
        out[@"spawnError"] = @(spawnTest());
        pid_t target = xpc_dictionary_get_int64(message, "finder");
        if (target > 1) {
            out[@"applePID"] = @(preflight(typeKernelProcessID, &target, sizeof(target)));
            const char *bundle = "com.apple.finder";
            out[@"appleBundle"] = @(preflight(typeApplicationBundleID, bundle, strlen(bundle)));
        }
    }
    NSData *data = [NSJSONSerialization dataWithJSONObject:out options:0 error:nil];
    xpc_dictionary_set_data(reply, "checks", data.bytes, data.length);
}

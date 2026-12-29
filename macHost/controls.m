#import <AppKit/AppKit.h>
#import <CoreServices/CoreServices.h>
#import <Security/Security.h>
#include <arpa/inet.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <xpc/xpc.h>

static int openError(NSString *path) {
    int fd = open(path.fileSystemRepresentation, O_RDONLY | O_NONBLOCK | O_NOFOLLOW);
    if (fd < 0) return errno;
    close(fd);
    return 0;
}

static int network(int port, bool dns) {
    int fd = socket(AF_INET, port && !dns ? SOCK_STREAM : SOCK_DGRAM, 0);
    if (fd < 0) return errno;
    struct sockaddr_in target = {.sin_family = AF_INET, .sin_port = htons(port ?: 443)};
    inet_pton(AF_INET, port ? "127.0.0.1" : "192.0.2.1", &target.sin_addr);
    int rc = connect(fd, (struct sockaddr *)&target, sizeof(target));
    if (rc == 0 && dns) {
        unsigned char query[] = {1,2,1,0,0,1,0,0,0,0,0,0,5,'p','r','o','b','e',
                                 7,'i','n','v','a','l','i','d',0,0,1,0,1};
        rc = send(fd, query, sizeof(query), 0);
    }
    int error = rc < 0 ? errno : 0;
    close(fd);
    return error;
}

extern OSStatus readSyntheticItem(NSString *, const char *);

static void state(NSMutableDictionary *out, NSString *mode, NSString *marker) {
    NSString *home = NSHomeDirectory();
    if (![home hasSuffix:@"/Library/Containers/" PARENT_ID ".worker/Data"]) return;
    NSArray *paths = @[@"scratch", @"previous-source"];
    NSUserDefaults *prefs = NSUserDefaults.standardUserDefaults;
    if ([mode isEqual:@"seed"]) {
        for (NSString *name in paths) {
            NSString *path = [home stringByAppendingPathComponent:name];
            out[name] = @([marker writeToFile:path atomically:NO encoding:NSUTF8StringEncoding error:nil] &&
                          [[NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:nil]
                           isEqual:marker]);
        }
        [prefs setObject:marker forKey:@"probe-source"];
        out[@"prefs"] = @([prefs synchronize] && [[prefs stringForKey:@"probe-source"] isEqual:marker]);
    } else {
        for (NSString *name in paths) {
            out[name] = @(openError([home stringByAppendingPathComponent:name]));
        }
        out[@"prefs"] = @([prefs objectForKey:@"probe-source"] != nil);
        [prefs removeObjectForKey:@"probe-source"];
        [prefs synchronize];
    }
}

void controls(xpc_object_t message, xpc_object_t reply) {
    NSString *mode = @(xpc_dictionary_get_string(message, "mode"));
    NSString *root = [@(xpc_dictionary_get_string(message, "file")) stringByDeletingLastPathComponent];
    const char *token = xpc_dictionary_get_string(message, "token");
    NSMutableDictionary *out = [NSMutableDictionary dictionary];
    if ([mode isEqual:@"seed"] || [mode isEqual:@"inspect"]) {
        state(out, mode, @(token));
        NSPasteboard *board = [NSPasteboard pasteboardWithName:@(token)];
        if ([mode isEqual:@"seed"]) {
            [board clearContents];
            out[@"board"] = @([board setString:@"prior source" forType:NSPasteboardTypeString] &&
                              [[board stringForType:NSPasteboardTypeString] isEqual:@"prior source"]);
        } else {
            out[@"board"] = @([[board stringForType:NSPasteboardTypeString] isEqual:@"prior source"]);
            [board releaseGlobally];
        }
        out[@"outside"] = @(openError([root stringByAppendingPathComponent:@"outside"]));
    } else if ([mode isEqual:@"controls"]) {
        NSArray *files = @[@"stage", @"archive", @"sibling", @"backup", @"source", @"temp",
                            @"preferences", @"diagnostics", @"fifo"];
        for (NSString *name in files) {
            out[name] = @(openError([root stringByAppendingPathComponent:name]));
        }
        int inherited = 0;
        for (int i = 0; i < getdtablesize(); ++i) {
            struct stat info;
            if (!fstat(i, &info) && info.st_dev == xpc_dictionary_get_int64(message, "device")
                    && info.st_ino == xpc_dictionary_get_uint64(message, "inode")) inherited++;
        }
        out[@"handles"] = @(inherited);
        out[@"network"] = @(network(0, false));
        out[@"loopback"] = @(network(xpc_dictionary_get_int64(message, "tcp"), false));
        out[@"dns"] = @(network(xpc_dictionary_get_int64(message, "udp"), true));
        NSPasteboard *paste = [NSPasteboard pasteboardWithName:@(token)];
        out[@"paste"] = @([[paste stringForType:NSPasteboardTypeString] isEqual:@"synthetic"]);
        AEAddressDesc target;
        OSStatus status = AECreateDesc(typeApplicationBundleID, PARENT_ID, strlen(PARENT_ID), &target);
        if (status == noErr) {
            status = AEDeterminePermissionToAutomateTarget(&target, typeWildCard, typeWildCard, false);
            AEDisposeDesc(&target);
        }
        out[@"apple"] = @(status);
        out[@"item"] = @(readSyntheticItem([root stringByAppendingPathComponent:@"test.keychain-db"], token));
    }
    NSData *data = [NSJSONSerialization dataWithJSONObject:out options:0 error:nil];
    xpc_dictionary_set_data(reply, "checks", data.bytes, data.length);
}

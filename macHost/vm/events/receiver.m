// Test receiver for Apple Events. It records each event it accepts, with the sender's PID, to LOG_PATH.
#import <Cocoa/Cocoa.h>

@interface Receiver : NSObject <NSApplicationDelegate>
@end

@implementation Receiver
- (void)applicationWillFinishLaunching:(NSNotification *)notification {
    NSAppleEventManager *manager = [NSAppleEventManager sharedAppleEventManager];
    [manager setEventHandler:self andSelector:@selector(record:reply:) forEventClass:'RnkP' andEventID:'ping'];
    [manager setEventHandler:self andSelector:@selector(record:reply:) forEventClass:kCoreEventClass andEventID:kAEOpenDocuments];
}

- (void)applicationDidFinishLaunching:(NSNotification *)notification {
    [[NSFileManager defaultManager] createFileAtPath:@LOG_PATH contents:nil attributes:nil];
}

- (void)record:(NSAppleEventDescriptor *)event reply:(NSAppleEventDescriptor *)reply {
    NSAppleEventDescriptor *sender = [event attributeDescriptorForKeyword:keySenderPIDAttr];
    NSAppleEventDescriptor *direct = [event paramDescriptorForKeyword:keyDirectObject];
    NSString *line = [NSString stringWithFormat:@"%@ %@ sender=%d direct=%@\n",
        NSFileTypeForHFSTypeCode(event.eventClass), NSFileTypeForHFSTypeCode(event.eventID),
        sender ? sender.int32Value : -1, direct.stringValue ?: [direct coerceToDescriptorType:typeFileURL].stringValue ?: @"-"];
    NSFileHandle *log = [NSFileHandle fileHandleForWritingAtPath:@LOG_PATH];
    if (!log) {
        [[NSFileManager defaultManager] createFileAtPath:@LOG_PATH contents:nil attributes:nil];
        log = [NSFileHandle fileHandleForWritingAtPath:@LOG_PATH];
    }
    [log seekToEndOfFile];
    [log writeData:[line dataUsingEncoding:NSUTF8StringEncoding]];
    [log closeFile];
    [reply setParamDescriptor:[NSAppleEventDescriptor descriptorWithString:@"received"] forKeyword:keyDirectObject];
}
@end

int main(void) {
    @autoreleasepool {
        NSApplication *app = [NSApplication sharedApplication];
        Receiver *receiver = [Receiver new];
        app.delegate = receiver;
        [app run];
    }
    return 0;
}

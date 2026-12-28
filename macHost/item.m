#import <Foundation/Foundation.h>
#import <Security/Security.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
OSStatus readSyntheticItem(NSString *path, const char *account) {
    SecKeychainRef chain = NULL;
    OSStatus status = SecKeychainSetUserInteractionAllowed(false);
    if (status == noErr) status = SecKeychainOpen(path.fileSystemRepresentation, &chain);
    if (status == noErr && chain) {
        UInt32 length = 0;
        void *data = NULL;
        status = SecKeychainFindGenericPassword(chain, 5, "probe", (UInt32)strlen(account),
                                                account, &length, &data, NULL);
        if (data) SecKeychainItemFreeContent(NULL, data);
    }
    if (chain) CFRelease(chain);
    return status;
}
#pragma clang diagnostic pop

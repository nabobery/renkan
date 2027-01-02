// An ordinary host process sending one Apple Event to a bundle ID. It asks for permission without prompting
// and sends only when no prompt would be needed. Prints the permission status, then the send status.
#include <CoreServices/CoreServices.h>
#include <stdio.h>
#include <string.h>

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    AEAddressDesc target;
    AECreateDesc(typeApplicationBundleID, argv[1], strlen(argv[1]), &target);
    OSStatus permission = AEDeterminePermissionToAutomateTarget(&target, 'RnkP', 'ping', false);
    printf("permission %d\n", (int)permission);
    if (permission != noErr) return 1;
    AppleEvent event, reply = {typeNull, NULL};
    AECreateAppleEvent('RnkP', 'ping', &target, kAutoGenerateReturnID, kAnyTransactionID, &event);
    AEPutParamPtr(&event, keyDirectObject, typeUTF8Text, "host", 4);
    OSStatus sent = AESendMessage(&event, &reply, kAEWaitReply | kAENeverInteract, 300);
    char answer[64] = {0};
    Size size = 0;
    DescType type;
    AEGetParamPtr(&reply, keyDirectObject, typeUTF8Text, &type, answer, sizeof answer - 1, &size);
    printf("sent %d reply %s\n", (int)sent, answer);
    return sent == noErr ? 0 : 1;
}

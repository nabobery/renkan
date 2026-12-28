#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <jni.h>
#include <time.h>
#include <xpc/xpc.h>

void startJVM(xpc_object_t reply) {
    NSString *resources = NSBundle.mainBundle.resourcePath;
    NSString *home = [resources stringByAppendingPathComponent:@"runtime"];
    NSString *library = [home stringByAppendingPathComponent:@"lib/server/libjvm.dylib"];
    uint64_t start = clock_gettime_nsec_np(CLOCK_MONOTONIC);
    void *handle = dlopen(library.fileSystemRepresentation, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        xpc_dictionary_set_string(reply, "loadError", dlerror());
        return;
    }
    __typeof__(&JNI_CreateJavaVM) create = dlsym(handle, "JNI_CreateJavaVM");
    if (!create) {
        xpc_dictionary_set_string(reply, "loadError", dlerror());
        return;
    }
    NSString *classes = [@"-Djava.class.path=" stringByAppendingString:resources];
    JavaVMOption options[] = {
        {(char *)classes.UTF8String, NULL},
        {"-XX:+DisableAttachMechanism", NULL},
        {"-XX:-UsePerfData", NULL},
        {"-XX:-CreateCoredumpOnCrash", NULL},
        {"-XX:ErrorFile=/dev/null", NULL},
    };
    JavaVMInitArgs args = {JNI_VERSION_21, sizeof(options) / sizeof(*options), options, JNI_FALSE};
    JavaVM *vm;
    JNIEnv *env;
    jint status = create(&vm, (void **)&env, &args);
    xpc_dictionary_set_int64(reply, "status", status);
    if (status != JNI_OK) return;
    xpc_dictionary_set_uint64(reply, "startupNs", clock_gettime_nsec_np(CLOCK_MONOTONIC) - start);
    jclass probe = (*env)->FindClass(env, "Probe");
    if (!probe) return;
    jmethodID run = (*env)->GetStaticMethodID(env, probe, "run", "(Ljava/lang/String;)Ljava/lang/String;");
    if (!run) return;
    unichar chars[PATH_MAX];
    if (home.length >= PATH_MAX) return;
    [home getCharacters:chars range:NSMakeRange(0, home.length)];
    jstring path = (*env)->NewString(env, chars, (jsize)home.length);
    if (!path) return;
    jstring message = (*env)->CallStaticObjectMethod(env, probe, run, path);
    if ((*env)->ExceptionCheck(env) || !message) return;
    const char *text = (*env)->GetStringUTFChars(env, message, NULL);
    if (text) {
        xpc_dictionary_set_string(reply, "message", text);
        (*env)->ReleaseStringUTFChars(env, message, text);
    }
}

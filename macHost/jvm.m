#import <Foundation/Foundation.h>
#include <dlfcn.h>
#include <jni.h>
#include <time.h>
#include <xpc/xpc.h>

static JavaVM *vm;
static xpc_connection_t waitingPeer;

static void entered(JNIEnv *env, jclass probe) {
    pid_t child = fork();
    if (!child) {
        alarm(15);
        for (;;) pause();
    }
    int error = child < 0 ? errno : 0;
    xpc_object_t event = xpc_dictionary_create_empty();
    xpc_dictionary_set_bool(event, "entered", true);
    xpc_dictionary_set_int64(event, "pid", getpid());
    xpc_dictionary_set_int64(event, "childError", error);
    xpc_dictionary_set_int64(event, "child", child);
    xpc_connection_send_message(waitingPeer, event);
}

void hangJVM(xpc_connection_t peer) {
    JNIEnv *env;
    if (!vm || (*vm)->AttachCurrentThread(vm, (void **)&env, NULL) != JNI_OK) return;
    jclass probe = (*env)->FindClass(env, "Probe");
    JNINativeMethod native = {"entered", "()V", (void *)entered};
    if (!probe || (*env)->RegisterNatives(env, probe, &native, 1)) return;
    jmethodID hang = (*env)->GetStaticMethodID(env, probe, "hang", "()V");
    if (!hang) return;
    waitingPeer = peer;
    (*env)->CallStaticVoidMethod(env, probe, hang);
}

void startJVM(xpc_object_t reply, bool sourceB) {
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
#ifdef HEADLESS
        {"-Djava.awt.headless=true", NULL},
#endif
        {"-XX:+DisableAttachMechanism", NULL},
        {"-XX:-UsePerfData", NULL},
        {"-XX:-CreateCoredumpOnCrash", NULL},
        {"-XX:ErrorFile=/dev/null", NULL},
    };
    JavaVMInitArgs args = {JNI_VERSION_21, sizeof(options) / sizeof(*options), options, JNI_FALSE};
    JNIEnv *env;
    jint status = create(&vm, (void **)&env, &args);
    xpc_dictionary_set_int64(reply, "status", status);
    if (status != JNI_OK) return;
    xpc_dictionary_set_uint64(reply, "startupNs", clock_gettime_nsec_np(CLOCK_MONOTONIC) - start);
    jclass probe = (*env)->FindClass(env, "Probe");
    if (!probe) return;
#ifdef HEADLESS
    jmethodID headless = (*env)->GetStaticMethodID(env, probe, "headless", "()Z");
    if (!headless) return;
    jboolean verified = (*env)->CallStaticBooleanMethod(env, probe, headless);
    if ((*env)->ExceptionCheck(env)) return;
    xpc_dictionary_set_bool(reply, "headless", verified);
#endif
    jmethodID run = (*env)->GetStaticMethodID(env, probe, "run", "(Ljava/lang/String;Z)Ljava/lang/String;");
    if (!run) return;
    unichar chars[PATH_MAX];
    if (home.length >= PATH_MAX) return;
    [home getCharacters:chars range:NSMakeRange(0, home.length)];
    jstring path = (*env)->NewString(env, chars, (jsize)home.length);
    if (!path) return;
    jstring message = (*env)->CallStaticObjectMethod(env, probe, run, path, (jboolean)sourceB);
    if ((*env)->ExceptionCheck(env) || !message) return;
    const char *text = (*env)->GetStringUTFChars(env, message, NULL);
    if (text) {
        xpc_dictionary_set_string(reply, "message", text);
        (*env)->ReleaseStringUTFChars(env, message, text);
    }
}

#include <jni.h>
#include <dlfcn.h>
#include <unistd.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#define LOG_TAG "WslCore"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef jint (*create_jvm_fn)(JavaVM **, void **, void *);

/**
 * 自研 JVM 宿主：通过 JNI_CreateJavaVM 在进程内拉起内置 JRE 的 libjvm.so，
 * 随后反射调用游戏主类的 main(String[])，阻塞到 JVM 退出。
 *
 * 参数约定与 java 命令行一致：
 *   [0] 固定为 "java"，其后是 JVM 选项（含 -cp <classpath>），
 *   再往后是主类名与游戏参数。
 */
JNIEXPORT jint JNICALL
Java_com_oracle_dalvik_VMLauncher_launchJVM0(JNIEnv *env, jclass clazz, jobjectArray argsArray) {
    if (argsArray == NULL) return -1;
    jsize n = (*env)->GetArrayLength(env, argsArray);
    if (n <= 1) return -1;

    char **argv = (char **) calloc((size_t) n, sizeof(char *));
    if (argv == NULL) return -1;
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring) (*env)->GetObjectArrayElement(env, argsArray, i);
        const char *utf = s == NULL ? "" : (*env)->GetStringUTFChars(env, s, NULL);
        argv[i] = strdup(utf == NULL ? "" : utf);
        if (utf != NULL) (*env)->ReleaseStringUTFChars(env, s, utf);
        if (s != NULL) (*env)->DeleteLocalRef(env, s);
    }

    int cap = (int) n + 8;
    JavaVMOption *opts = (JavaVMOption *) calloc((size_t) cap, sizeof(JavaVMOption));
    int optc = 0;
    int mainIdx = -1;

    for (int i = 1; i < n; i++) {
        const char *a = argv[i];
        if (strcmp(a, "-cp") == 0 || strcmp(a, "-classpath") == 0 || strcmp(a, "--class-path") == 0) {
            if (i + 1 < n && optc < cap) {
                size_t len = strlen(argv[i + 1]) + 24;
                char *opt = (char *) malloc(len);
                if (opt != NULL) {
                    snprintf(opt, len, "-Djava.class.path=%s", argv[i + 1]);
                    opts[optc++].optionString = opt;
                }
                i++;
            }
            continue;
        }
        if (a[0] == '-') {
            if (optc < cap) opts[optc++].optionString = strdup(a);
            continue;
        }
        mainIdx = i;
        break;
    }

    void *lib = dlopen("libjvm.so", RTLD_NOW | RTLD_GLOBAL);
    create_jvm_fn create = NULL;
    if (lib != NULL) create = (create_jvm_fn) dlsym(lib, "JNI_CreateJavaVM");
    if (create == NULL) create = (create_jvm_fn) dlsym(RTLD_DEFAULT, "JNI_CreateJavaVM");
    if (create == NULL) {
        LOGE("JNI_CreateJavaVM not found (libjvm.so 未加载？)");
        return -2;
    }

    JavaVMInitArgs vmArgs;
    vmArgs.version = JNI_VERSION_1_6;
    vmArgs.nOptions = optc;
    vmArgs.options = opts;
    vmArgs.ignoreUnrecognized = JNI_FALSE;

    JavaVM *vm = NULL;
    JNIEnv *jenv = NULL;
    jint rc = create(&vm, (void **) &jenv, &vmArgs);
    if (rc != JNI_OK || vm == NULL || jenv == NULL) {
        LOGE("JNI_CreateJavaVM failed: %d", (int) rc);
        return -3;
    }
    LOGI("JVM created, mainIdx=%d", mainIdx);

    if (mainIdx > 0 && mainIdx < n) {
        size_t clen = strlen(argv[mainIdx]) + 1;
        char *className = (char *) malloc(clen);
        if (className != NULL) {
            strcpy(className, argv[mainIdx]);
            for (char *p = className; *p != '\0'; p++) {
                if (*p == '.') *p = '/';
            }
            jclass mainClass = (*jenv)->FindClass(jenv, className);
            if (mainClass == NULL) {
                (*jenv)->ExceptionDescribe(jenv);
                (*jenv)->ExceptionClear(jenv);
                LOGE("main class not found: %s", className);
            } else {
                jmethodID mainMethod = (*jenv)->GetStaticMethodID(jenv, mainClass, "main", "([Ljava/lang/String;)V");
                if (mainMethod == NULL) {
                    (*jenv)->ExceptionDescribe(jenv);
                    (*jenv)->ExceptionClear(jenv);
                    LOGE("main(String[]) not found");
                } else {
                    int argc = (int) n - mainIdx - 1;
                    jclass stringClass = (*jenv)->FindClass(jenv, "java/lang/String");
                    jobjectArray jargs = (*jenv)->NewObjectArray(jenv, argc, stringClass, NULL);
                    for (int k = 0; k < argc; k++) {
                        jstring js = (*jenv)->NewStringUTF(jenv, argv[mainIdx + 1 + k]);
                        (*jenv)->SetObjectArrayElement(jenv, jargs, k, js);
                        (*jenv)->DeleteLocalRef(jenv, js);
                    }
                    (*jenv)->CallStaticVoidMethod(jenv, mainClass, mainMethod, jargs);
                    if ((*jenv)->ExceptionCheck(jenv)) {
                        (*jenv)->ExceptionDescribe(jenv);
                        (*jenv)->ExceptionClear(jenv);
                    }
                }
            }
            free(className);
        }
    }

    jint exitCode = 0;
    if (vm != NULL) exitCode = (*vm)->DestroyJavaVM(vm);
    LOGI("JVM destroyed, exit=%d", (int) exitCode);
    return exitCode;
}

// ── JREUtils 基础桥（自研实现，替代 pojavexec 的同类导出） ──

JNIEXPORT jint JNICALL
Java_net_kdt_pojavlaunch_utils_JREUtils_chdir(JNIEnv *env, jclass clazz, jstring path) {
    if (path == NULL) return -1;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return -1;
    int r = chdir(p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return r;
}

JNIEXPORT jboolean JNICALL
Java_net_kdt_pojavlaunch_utils_JREUtils_dlopen(JNIEnv *env, jclass clazz, jstring path) {
    if (path == NULL) return JNI_FALSE;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return JNI_FALSE;
    void *h = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
    if (h == NULL) {
        const char *err = dlerror();
        LOGE("dlopen failed: %s (%s)", p, err == NULL ? "?" : err);
    }
    (*env)->ReleaseStringUTFChars(env, path, p);
    return h == NULL ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_net_kdt_pojavlaunch_utils_JREUtils_setLdLibraryPath(JNIEnv *env, jclass clazz, jstring path) {
    if (path == NULL) return;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return;
    setenv("LD_LIBRARY_PATH", p, 1);
    (*env)->ReleaseStringUTFChars(env, path, p);
}

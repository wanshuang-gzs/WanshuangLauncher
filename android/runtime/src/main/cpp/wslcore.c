#include <jni.h>
#include <dlfcn.h>
#include <unistd.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>
#include <android/native_window_jni.h>

#define LOG_TAG "wanshuang"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef jint (*create_jvm_fn)(JavaVM **, void **, void *);

// ── 游戏侧 CallbackBridge 的安全实现 ──
//
// libpojavexec.so 里的 nativeSetGrabbing / nativeClipboard 是「Attach → 回调 ART 侧 Java →
// Detach」结构：Detach 发生在 JNI 调用栈内部，debuggable 包开启 CheckJNI 时会直接 abort
// （进入世界锁定鼠标的那一刻崩溃）。这里用同样的功能覆盖它们，只 Attach、不 Detach。
//
// 游戏的 LWJGL 用的是 lwjgl-glfw-classes.jar 里的同名类（HotSpot 类加载器），它的 native 方法
// 按符号名解析到 libpojavexec.so；所以除了在 JNI_OnLoad 里覆盖 ART 侧的类，还必须在 JVM 建好之后
// 用 HotSpot 的 env 对游戏侧的类 RegisterNatives，才能真正生效。

static JavaVM *gArtVm = NULL;
static jclass gBridgeClass = NULL; // ART 侧 org/lwjgl/glfw/CallbackBridge（全局引用）
static jmethodID gOnGrabState = NULL;
static jmethodID gAccessClipboard = NULL;

static JNIEnv *art_env(void) {
    if (gArtVm == NULL) return NULL;
    JNIEnv *env = NULL;
    if ((*gArtVm)->GetEnv(gArtVm, (void **) &env, JNI_VERSION_1_6) == JNI_OK) return env;
    // 线程保持挂载：JVM 线程会反复回调，detach 反而是崩溃的根源
    if ((*gArtVm)->AttachCurrentThread(gArtVm, &env, NULL) == JNI_OK) return env;
    return NULL;
}

/** 标准 UTF-8（游戏传来的字节）→ ART 侧 String；不依赖结尾的 NUL，也不怕增补平面字符。 */
static jstring utf8_to_string(JNIEnv *env, const char *src, size_t len) {
    if (src == NULL || len == 0) return (*env)->NewStringUTF(env, "");
    jchar *buf = (jchar *) malloc(sizeof(jchar) * (len + 1));
    if (buf == NULL) return NULL;
    size_t n = 0;
    size_t i = 0;
    while (i < len) {
        unsigned char c = (unsigned char) src[i];
        unsigned int cp;
        if (c < 0x80) {
            cp = c;
            i += 1;
        } else if ((c & 0xE0) == 0xC0 && i + 1 < len) {
            cp = ((c & 0x1Fu) << 6) | ((unsigned char) src[i + 1] & 0x3Fu);
            i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < len) {
            cp = ((c & 0x0Fu) << 12) | (((unsigned char) src[i + 1] & 0x3Fu) << 6)
                 | ((unsigned char) src[i + 2] & 0x3Fu);
            i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < len) {
            cp = ((c & 0x07u) << 18) | (((unsigned char) src[i + 1] & 0x3Fu) << 12)
                 | (((unsigned char) src[i + 2] & 0x3Fu) << 6) | ((unsigned char) src[i + 3] & 0x3Fu);
            i += 4;
        } else {
            cp = 0xFFFD;
            i += 1;
        }
        if (cp >= 0x10000) {
            cp -= 0x10000;
            buf[n++] = (jchar) (0xD800 + (cp >> 10));
            buf[n++] = (jchar) (0xDC00 + (cp & 0x3FF));
        } else {
            buf[n++] = (jchar) cp;
        }
    }
    jstring s = (*env)->NewString(env, buf, (jsize) n);
    free(buf);
    return s;
}

static void JNICALL wsl_native_set_grabbing(JNIEnv *env, jclass clazz, jboolean grab) {
    (void) env;
    (void) clazz;
    JNIEnv *aenv = art_env();
    if (aenv == NULL || gBridgeClass == NULL || gOnGrabState == NULL) return;
    (*aenv)->CallStaticVoidMethod(aenv, gBridgeClass, gOnGrabState, grab);
    if ((*aenv)->ExceptionCheck(aenv)) (*aenv)->ExceptionClear(aenv);
}

/** action：2000 = 写入安卓剪贴板（copy 为 UTF-8 字节），2001 = 读取安卓剪贴板。 */
static jstring JNICALL wsl_native_clipboard(JNIEnv *env, jclass clazz, jint action, jbyteArray copy) {
    (void) clazz;
    JNIEnv *aenv = art_env();
    if (aenv == NULL || gBridgeClass == NULL || gAccessClipboard == NULL) return NULL;

    jstring artIn = NULL;
    if (copy != NULL) {
        jsize len = (*env)->GetArrayLength(env, copy);
        jbyte *bytes = (*env)->GetByteArrayElements(env, copy, NULL);
        if (bytes != NULL) {
            artIn = utf8_to_string(aenv, (const char *) bytes, (size_t) len);
            (*env)->ReleaseByteArrayElements(env, copy, bytes, JNI_ABORT);
        }
    }

    jstring artOut = (jstring) (*aenv)->CallStaticObjectMethod(aenv, gBridgeClass, gAccessClipboard,
                                                              action, artIn);
    if ((*aenv)->ExceptionCheck(aenv)) {
        (*aenv)->ExceptionClear(aenv);
        artOut = NULL;
    }
    if (artIn != NULL) (*aenv)->DeleteLocalRef(aenv, artIn);

    jstring result = NULL;
    if (artOut != NULL) {
        const char *utf = (*aenv)->GetStringUTFChars(aenv, artOut, NULL);
        if (utf != NULL) {
            result = (*env)->NewStringUTF(env, utf);
            (*aenv)->ReleaseStringUTFChars(aenv, artOut, utf);
        }
        (*aenv)->DeleteLocalRef(aenv, artOut);
    }
    return result;
}

static const JNINativeMethod gBridgeMethods[] = {
        {"nativeSetGrabbing", "(Z)V", (void *) wsl_native_set_grabbing},
        {"nativeClipboard",   "(I[B)Ljava/lang/String;", (void *) wsl_native_clipboard},
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    gArtVm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK || env == NULL) {
        return JNI_VERSION_1_6;
    }
    jclass local = (*env)->FindClass(env, "org/lwjgl/glfw/CallbackBridge");
    if (local == NULL) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        LOGE("ART CallbackBridge not found");
        return JNI_VERSION_1_6;
    }
    gBridgeClass = (jclass) (*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    gOnGrabState = (*env)->GetStaticMethodID(env, gBridgeClass, "onGrabStateChanged", "(Z)V");
    gAccessClipboard = (*env)->GetStaticMethodID(env, gBridgeClass, "accessAndroidClipboard",
                                                 "(ILjava/lang/String;)Ljava/lang/String;");
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    // ART 侧的同名 native 也换成安全实现（游戏进程里没人直接调，但留个保险）
    (*env)->RegisterNatives(env, gBridgeClass, gBridgeMethods,
                            (jint) (sizeof(gBridgeMethods) / sizeof(gBridgeMethods[0])));
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    return JNI_VERSION_1_6;
}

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
    // pojavexec 可能后加载并把 ART 侧的同名 native 换回去，这里再覆盖一次
    if (gBridgeClass != NULL) {
        (*env)->RegisterNatives(env, gBridgeClass, gBridgeMethods,
                                (jint) (sizeof(gBridgeMethods) / sizeof(gBridgeMethods[0])));
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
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

    // 覆盖游戏侧（HotSpot 类加载器）的 CallbackBridge native，避免 pojavexec 的 detach 崩溃。
    // 必须在调用 main 之前完成：GLFW 初始化时就会用到这个类。
    {
        jclass gameBridge = (*jenv)->FindClass(jenv, "org/lwjgl/glfw/CallbackBridge");
        if (gameBridge != NULL) {
            jint rr = (*jenv)->RegisterNatives(jenv, gameBridge, gBridgeMethods,
                                               (jint) (sizeof(gBridgeMethods) / sizeof(gBridgeMethods[0])));
            if ((*jenv)->ExceptionCheck(jenv)) (*jenv)->ExceptionClear(jenv);
            LOGI("game CallbackBridge natives overridden: %d", (int) rr);
            (*jenv)->DeleteLocalRef(jenv, gameBridge);
        } else {
            if ((*jenv)->ExceptionCheck(jenv)) (*jenv)->ExceptionClear(jenv);
            LOGE("game CallbackBridge not found, grab/clipboard fix NOT applied");
        }
    }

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

JNIEXPORT jint JNICALL
Java_com_wanshuang_runtime_SurfaceResizer_setGeometry(JNIEnv *env, jclass clazz, jobject surface, jint width, jint height) {
    (void) clazz;
    if (surface == NULL || width <= 0 || height <= 0) return -1;
    ANativeWindow *win = ANativeWindow_fromSurface(env, surface);
    if (win == NULL) return -2;
    // WINDOW_FORMAT_RGBA_8888 = 1（与 EGL 窗口表面常用的 32 位格式一致）
    int32_t r = ANativeWindow_setBuffersGeometry(win, (int32_t) width, (int32_t) height, 1);
    ANativeWindow_release(win);
    LOGI("SurfaceResizer setGeometry %dx%d -> %d", (int) width, (int) height, (int) r);
    return (jint) r;
}

JNIEXPORT void JNICALL
Java_net_kdt_pojavlaunch_utils_JREUtils_setLdLibraryPath(JNIEnv *env, jclass clazz, jstring path) {
    if (path == NULL) return;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return;
    setenv("LD_LIBRARY_PATH", p, 1);
    (*env)->ReleaseStringUTFChars(env, path, p);
}

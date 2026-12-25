#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <android/log.h>

#define LOG_TAG "core_tun2socks"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Объявляем точки входа движка hev-socks5-tunnel (привязываются к твоей версии исходников) */
extern int hev_socks5_tunnel_main_from_args(int argc, char **argv);
extern void hev_socks5_tunnel_quit(void);

typedef struct {
    JavaVM *jvm;
    jobject protect_callback_global; /* kotlin.jvm.functions.Function1 */
    jmethodID invoke_mid;
    jclass boolean_cls;
    jmethodID boolean_value_mid;
    int tun_fd;
    int mtu;
    char socks_host[64];
    int socks_port;
    bool drop_quic;
    pthread_t thread;
    bool thread_started;
} bridge_ctx_t;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static bridge_ctx_t *g_ctx = NULL;

/* Вызывай эту функцию из пропатченного/обёрнутого сокет-слоя движка перед connect() */
bool core_protect_socket(int sock_fd) {
    pthread_mutex_lock(&g_lock);
    bridge_ctx_t *ctx = g_ctx;
    if (!ctx || !ctx->jvm || !ctx->protect_callback_global) {
        pthread_mutex_unlock(&g_lock);
        return false;
    }

    JavaVM *jvm = ctx->jvm;
    jobject cb = ctx->protect_callback_global;
    jmethodID invoke_mid = ctx->invoke_mid;
    jclass bool_cls = ctx->boolean_cls;
    jmethodID bool_val_mid = ctx->boolean_value_mid;
    pthread_mutex_unlock(&g_lock);

    JNIEnv *env = NULL;
    bool attached = false;
    jint env_status = (*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6);
    if (env_status == JNI_EDETACHED) {
        if ((*jvm)->AttachCurrentThread(jvm, &env, NULL) != JNI_OK) {
            LOGE("AttachCurrentThread failed");
            return false;
        }
        attached = true;
    } else if (env_status != JNI_OK) {
        LOGE("GetEnv failed: %d", env_status);
        return false;
    }

    bool ok = false;
    jclass integer_cls = (*env)->FindClass(env, "java/lang/Integer");
    jmethodID value_of_mid = integer_cls
                             ? (*env)->GetStaticMethodID(env, integer_cls, "valueOf", "(I)Ljava/lang/Integer;")
                             : NULL;

    if (value_of_mid) {
        jobject boxed_fd = (*env)->CallStaticObjectMethod(env, integer_cls, value_of_mid, (jint)sock_fd);
        if (!(*env)->ExceptionCheck(env) && boxed_fd) {
            jobject res = (*env)->CallObjectMethod(env, cb, invoke_mid, boxed_fd);
            if (!(*env)->ExceptionCheck(env) && res && (*env)->IsInstanceOf(env, res, bool_cls)) {
                ok = ((*env)->CallBooleanMethod(env, res, bool_val_mid) == JNI_TRUE);
            }
            if (res) (*env)->DeleteLocalRef(env, res);
            (*env)->DeleteLocalRef(env, boxed_fd);
        }
    }

    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        ok = false;
    }
    if (integer_cls) (*env)->DeleteLocalRef(env, integer_cls);

    if (attached) {
        (*jvm)->DetachCurrentThread(jvm);
    }
    return ok;
}

static void *tunnel_thread_entry(void *arg) {
    bridge_ctx_t *ctx = (bridge_ctx_t *)arg;

    char fd_buf[16];
    char mtu_buf[16];
    char port_buf[16];
    snprintf(fd_buf, sizeof(fd_buf), "%d", ctx->tun_fd);
    snprintf(mtu_buf, sizeof(mtu_buf), "%d", ctx->mtu);
    snprintf(port_buf, sizeof(port_buf), "%d", ctx->socks_port);

    /* Аргументы подстраиваются под конфигуратор твоей версии hev-socks5-tunnel */
    char *argv[] = {
            "hev-socks5-tunnel",
            "--tun-fd", fd_buf,
            "--mtu", mtu_buf,
            "--socks-addr", ctx->socks_host,
            "--socks-port", port_buf,
            NULL
    };
    int argc = (int)(sizeof(argv) / sizeof(argv[0])) - 1;

    LOGI("Starting hev-socks5-tunnel fd=%d mtu=%d socks=%s:%d",
         ctx->tun_fd, ctx->mtu, ctx->socks_host, ctx->socks_port);

    int rc = hev_socks5_tunnel_main_from_args(argc, argv);
    LOGI("hev-socks5-tunnel exited with code %d", rc);

    if (ctx->tun_fd >= 0) {
        close(ctx->tun_fd);
        ctx->tun_fd = -1;
    }
    return NULL;
}

static void cleanup_ctx_locked(JNIEnv *env, bridge_ctx_t *ctx) {
    if (!ctx) return;
    if (ctx->protect_callback_global && env) {
        (*env)->DeleteGlobalRef(env, ctx->protect_callback_global);
        ctx->protect_callback_global = NULL;
    }
    if (ctx->boolean_cls && env) {
        (*env)->DeleteGlobalRef(env, ctx->boolean_cls);
        ctx->boolean_cls = NULL;
    }
    free(ctx);
}

JNIEXPORT void JNICALL
Java_com_example_appexp_1dart_vpn_NativeTunBridge_nativeStart(
        JNIEnv *env,
jclass clazz,
        jint tun_fd,
jint mtu,
        jstring socks_host,
jint socks_port,
        jboolean drop_quic,
jobject protect_callback
) {
(void)clazz;
if (tun_fd < 0 || !protect_callback) {
LOGE("Invalid arguments to nativeStart");
return;
}

JavaVM *jvm = NULL;
if ((*env)->GetJavaVM(env, &jvm) != JNI_OK || !jvm) {
LOGE("GetJavaVM failed");
return;
}

jclass fn_cls = (*env)->FindClass(env, "kotlin/jvm/functions/Function1");
jmethodID invoke_mid = fn_cls
                       ? (*env)->GetMethodID(env, fn_cls, "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;")
                       : NULL;

jclass bool_local = (*env)->FindClass(env, "java/lang/Boolean");
jmethodID bool_val_mid = bool_local
                         ? (*env)->GetMethodID(env, bool_local, "booleanValue", "()Z")
                         : NULL;

if (!invoke_mid || !bool_local || !bool_val_mid) {
LOGE("Failed to resolve Kotlin Function1/Boolean JNI methods");
if (fn_cls) (*env)->DeleteLocalRef(env, fn_cls);
if (bool_local) (*env)->DeleteLocalRef(env, bool_local);
return;
}

bridge_ctx_t *ctx = (bridge_ctx_t *)calloc(1, sizeof(bridge_ctx_t));
if (!ctx) return;

ctx->jvm = jvm;
ctx->protect_callback_global = (*env)->NewGlobalRef(env, protect_callback);
ctx->boolean_cls = (jclass)(*env)->NewGlobalRef(env, bool_local);
ctx->invoke_mid = invoke_mid;
ctx->boolean_value_mid = bool_val_mid;
ctx->tun_fd = tun_fd;
ctx->mtu = mtu;
ctx->socks_port = socks_port;
ctx->drop_quic = (drop_quic == JNI_TRUE);

const char *host_chars = socks_host ? (*env)->GetStringUTFChars(env, socks_host, NULL) : NULL;
snprintf(ctx->socks_host, sizeof(ctx->socks_host), "%s", host_chars ? host_chars : "127.0.0.1");
if (host_chars) (*env)->ReleaseStringUTFChars(env, socks_host, host_chars);

if (fn_cls) (*env)->DeleteLocalRef(env, fn_cls);
(*env)->DeleteLocalRef(env, bool_local);

pthread_mutex_lock(&g_lock);
if (g_ctx != NULL) {
LOGE("NativeTunBridge already running; call nativeStop first");
pthread_mutex_unlock(&g_lock);
cleanup_ctx_locked(env, ctx);
return;
}
g_ctx = ctx;
pthread_mutex_unlock(&g_lock);

if (pthread_create(&ctx->thread, NULL, tunnel_thread_entry, ctx) != 0) {
LOGE("pthread_create failed");
pthread_mutex_lock(&g_lock);
g_ctx = NULL;
pthread_mutex_unlock(&g_lock);
cleanup_ctx_locked(env, ctx);
return;
}
ctx->thread_started = true;
}

JNIEXPORT void JNICALL
Java_com_example_appexp_1dart_vpn_NativeTunBridge_nativeStop(
        JNIEnv *env,
jclass clazz
) {
(void)clazz;
pthread_mutex_lock(&g_lock);
bridge_ctx_t *ctx = g_ctx;
g_ctx = NULL;
pthread_mutex_unlock(&g_lock);

if (!ctx) return;

hev_socks5_tunnel_quit();
if (ctx->thread_started) {
pthread_join(ctx->thread, NULL);
}
cleanup_ctx_locked(env, ctx);
}
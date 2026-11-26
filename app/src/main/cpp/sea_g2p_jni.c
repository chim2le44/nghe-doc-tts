#include <jni.h>
#include <stdint.h>
#include "sea_g2p.h"

typedef char *(*sea_g2p_handle_fn)(const sea_g2p *, const char *, int);

static void throw_runtime(JNIEnv *env, const char *message) {
    if ((*env)->ExceptionCheck(env)) {
        return;
    }
    jclass ex_cls = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (ex_cls != NULL) {
        (*env)->ThrowNew(env, ex_cls, message);
        (*env)->DeleteLocalRef(env, ex_cls);
    }
}

static jstring to_jstring_and_free(JNIEnv *env, char *c_str, const char *fallback) {
    if (c_str == NULL) {
        const char *err = sea_g2p_last_error();
        throw_runtime(env, (err != NULL && err[0] != '\0') ? err : fallback);
        return NULL;
    }
    jstring result = (*env)->NewStringUTF(env, c_str);
    sea_g2p_string_free(c_str);
    return result;
}

static jstring call_with_handle(
    JNIEnv *env,
    jlong handle,
    jstring text,
    jboolean punc_norm,
    sea_g2p_handle_fn fn,
    const char *fallback
) {
    if (handle == 0) {
        throw_runtime(env, "Invalid sea-g2p handle");
        return NULL;
    }
    if (text == NULL) {
        throw_runtime(env, "Input text must not be null");
        return NULL;
    }
    const char *c_text = (*env)->GetStringUTFChars(env, text, NULL);
    if (c_text == NULL) {
        return NULL;
    }
    char *out = fn((const sea_g2p *)(intptr_t)handle, c_text, punc_norm ? 1 : 0);
    (*env)->ReleaseStringUTFChars(env, text, c_text);
    return to_jstring_and_free(env, out, fallback);
}

JNIEXPORT jint JNICALL
Java_com_local_ttsreader_tts_SeaG2pNative_nativeAbiVersion(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jint)sea_g2p_abi_version();
}

JNIEXPORT jlong JNICALL
Java_com_local_ttsreader_tts_SeaG2pNative_nativeOpen(JNIEnv *env, jobject thiz, jstring dict_path) {
    (void)thiz;
    if (sea_g2p_abi_version() != SEA_G2P_ABI_VERSION) {
        throw_runtime(env, "Incompatible sea-g2p ABI version");
        return 0;
    }
    if (dict_path == NULL) {
        throw_runtime(env, "Dictionary path must not be null");
        return 0;
    }
    const char *c_path = (*env)->GetStringUTFChars(env, dict_path, NULL);
    if (c_path == NULL) {
        return 0;
    }
    sea_g2p *handle = sea_g2p_open(c_path);
    (*env)->ReleaseStringUTFChars(env, dict_path, c_path);
    if (handle == NULL) {
        const char *err = sea_g2p_last_error();
        throw_runtime(env, (err != NULL && err[0] != '\0') ? err : "sea_g2p_open failed");
        return 0;
    }
    return (jlong)(intptr_t)handle;
}

JNIEXPORT void JNICALL
Java_com_local_ttsreader_tts_SeaG2pNative_nativeClose(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    if (handle != 0) {
        sea_g2p_close((sea_g2p *)(intptr_t)handle);
    }
}

JNIEXPORT jstring JNICALL
Java_com_local_ttsreader_tts_SeaG2pNative_nativeNormalize(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring text,
    jboolean punc_norm
) {
    (void)thiz;
    return call_with_handle(env, handle, text, punc_norm, sea_g2p_normalize, "sea_g2p_normalize failed");
}

JNIEXPORT jstring JNICALL
Java_com_local_ttsreader_tts_SeaG2pNative_nativePhonemize(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring text,
    jboolean punc_norm
) {
    (void)thiz;
    return call_with_handle(env, handle, text, punc_norm, sea_g2p_phonemize, "sea_g2p_phonemize failed");
}

JNIEXPORT jstring JNICALL
Java_com_local_ttsreader_tts_SeaG2pNative_nativePuncNorm(JNIEnv *env, jobject thiz, jstring text) {
    (void)thiz;
    if (text == NULL) {
        throw_runtime(env, "Input text must not be null");
        return NULL;
    }
    const char *c_text = (*env)->GetStringUTFChars(env, text, NULL);
    if (c_text == NULL) {
        return NULL;
    }
    char *out = sea_g2p_punc_norm(c_text);
    (*env)->ReleaseStringUTFChars(env, text, c_text);
    return to_jstring_and_free(env, out, "sea_g2p_punc_norm failed");
}

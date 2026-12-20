/* JNI bridge for tinyasr (https://github.com/dkaraush/tinyasr, GPLv-3.0).
 *
 * Built by CMake as libtinyasr_jni.so against the prebuilt static library that
 * scripts/build_tinyasr_android.sh installs under tinyasr/lib/<abi>/. Kotlin
 * entry point: app.gyrolet.mpvrx.repository.tinyasr.TinyAsrNative.
 *
 * Returned tinyasr JSON strings are owned by the tinyasr object and stay valid
 * only until its next call, so every result is copied into a Java byte[]
 * (UTF-8) immediately.
 */
#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "tinyasr.h"

static void throw_runtime(JNIEnv *env, const char *message) {
  jclass cls = (*env)->FindClass(env, "java/lang/RuntimeException");
  if (cls != NULL) {
    (*env)->ThrowNew(env, cls, message != NULL ? message : "tinyasr native error");
  }
}

/* Copies a UTF-8 JSON string owned by tinyasr into a fresh Java byte[]. */
static jbyteArray to_byte_array(JNIEnv *env, const char *json) {
  if (json == NULL) return NULL;
  jsize len = (jsize)strlen(json);
  jbyteArray out = (*env)->NewByteArray(env, len);
  if (out != NULL) {
    (*env)->SetByteArrayRegion(env, out, 0, len, (const jbyte *)json);
  }
  return out;
}

/* Pins the calling thread to the fastest CPU cluster and returns how many
 * cores it has (0: unknown, nothing pinned). Ported from the tinyasr header's
 * Android guidance so the library's worker threads inherit the affinity. */
static jint pin_to_big_cores(void) {
  int cap[CPU_SETSIZE];
  int n = 0, max = 0, big = 0;
  for (; n < CPU_SETSIZE; n++) {
    char path[64];
    snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
    FILE *f = fopen(path, "r");
    if (f == NULL) break;
    if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
    fclose(f);
    if (cap[n] > max) max = cap[n];
  }
  cpu_set_t set;
  CPU_ZERO(&set);
  for (int i = 0; i < n; i++) {
    if (max > 0 && cap[i] * 10 >= max * 9) {
      CPU_SET(i, &set);
      big++;
    }
  }
  if (big > 0) sched_setaffinity(0, sizeof set, &set);
  return big;
}

JNIEXPORT jint JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_version(JNIEnv *env, jobject self) {
  (void)env;
  (void)self;
  return (jint)tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_load(JNIEnv *env, jobject self,
                                                             jstring asr_path, jstring vad_path) {
  (void)self;
  if (asr_path == NULL || vad_path == NULL) {
    throw_runtime(env, "tinyasr model paths are required");
    return 0;
  }
  const char *asr = (*env)->GetStringUTFChars(env, asr_path, NULL);
  const char *vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
  char err[512] = {0};
  tinyasr_models *models = tinyasr_load_file(asr, vad, err, sizeof err);
  (*env)->ReleaseStringUTFChars(env, asr_path, asr);
  (*env)->ReleaseStringUTFChars(env, vad_path, vad);
  if (models == NULL) {
    throw_runtime(env, err[0] != '\0' ? err : "tinyasr_load_file failed");
    return 0;
  }
  return (jlong)(intptr_t)models;
}

JNIEXPORT void JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_free(JNIEnv *env, jobject self,
                                                             jlong models) {
  (void)env;
  (void)self;
  tinyasr_free((tinyasr_models *)(intptr_t)models);
}

JNIEXPORT jint JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_pinCurrentThread(JNIEnv *env,
                                                                        jobject self) {
  (void)env;
  (void)self;
  return (jint)pin_to_big_cores();
}

JNIEXPORT void JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_setThreads(JNIEnv *env, jobject self,
                                                                   jlong models, jint threads) {
  (void)env;
  (void)self;
  tinyasr_set_threads((tinyasr_models *)(intptr_t)models, (uint32_t)(threads < 0 ? 0 : threads));
}

JNIEXPORT jlong JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_sessionNew(JNIEnv *env, jobject self,
                                                                   jlong models, jstring langs,
                                                                   jstring start_lang, jint beam,
                                                                   jboolean low_cpu) {
  (void)self;
  const char *langs_c = NULL;
  const char *start_c = NULL;
  if (langs != NULL) langs_c = (*env)->GetStringUTFChars(env, langs, NULL);
  if (start_lang != NULL) start_c = (*env)->GetStringUTFChars(env, start_lang, NULL);
  tinyasr_session *session =
      tinyasr_session_new((tinyasr_models *)(intptr_t)models, langs_c, start_c, NULL,
                          (uint32_t)beam, low_cpu == JNI_TRUE ? 1 : 0);
  if (langs != NULL) (*env)->ReleaseStringUTFChars(env, langs, langs_c);
  if (start_lang != NULL) (*env)->ReleaseStringUTFChars(env, start_lang, start_c);
  if (session == NULL) {
    throw_runtime(env, "tinyasr_session_new failed");
    return 0;
  }
  return (jlong)(intptr_t)session;
}

JNIEXPORT jbyteArray JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_sessionPush(JNIEnv *env, jobject self,
                                                                    jlong session,
                                                                    jfloatArray pcm) {
  (void)self;
  if (pcm == NULL) {
    throw_runtime(env, "pcm buffer is required");
    return NULL;
  }
  jsize n = (*env)->GetArrayLength(env, (jarray)pcm);
  jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
  const char *json = tinyasr_session_push((tinyasr_session *)(intptr_t)session, samples, (size_t)n);
  (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);
  if (json == NULL) {
    throw_runtime(env, "tinyasr_session_push failed");
    return NULL;
  }
  return to_byte_array(env, json);
}

JNIEXPORT jbyteArray JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_sessionFinish(JNIEnv *env, jobject self,
                                                                      jlong session) {
  (void)self;
  const char *json = tinyasr_session_finish((tinyasr_session *)(intptr_t)session);
  if (json == NULL) {
    throw_runtime(env, "tinyasr_session_finish failed");
    return NULL;
  }
  return to_byte_array(env, json);
}

JNIEXPORT void JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_sessionFree(JNIEnv *env, jobject self,
                                                                    jlong session) {
  (void)env;
  (void)self;
  tinyasr_session_free((tinyasr_session *)(intptr_t)session);
}

JNIEXPORT jlong JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_fileNew(JNIEnv *env, jobject self,
                                                                jlong models, jstring langs,
                                                                jint beam) {
  (void)self;
  const char *langs_c = NULL;
  if (langs != NULL) langs_c = (*env)->GetStringUTFChars(env, langs, NULL);
  tinyasr_file *file =
      tinyasr_file_new((tinyasr_models *)(intptr_t)models, langs_c, (uint32_t)beam);
  if (langs != NULL) (*env)->ReleaseStringUTFChars(env, langs, langs_c);
  if (file == NULL) {
    throw_runtime(env, "tinyasr_file_new failed");
    return 0;
  }
  return (jlong)(intptr_t)file;
}

JNIEXPORT void JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_filePush(JNIEnv *env, jobject self,
                                                                 jlong file, jfloatArray pcm) {
  (void)self;
  if (pcm == NULL) {
    throw_runtime(env, "pcm buffer is required");
    return;
  }
  jsize n = (*env)->GetArrayLength(env, (jarray)pcm);
  jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
  tinyasr_file_push((tinyasr_file *)(intptr_t)file, samples, (size_t)n);
  (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);
}

JNIEXPORT jbyteArray JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_fileNext(JNIEnv *env, jobject self,
                                                                 jlong file) {
  (void)self;
  const char *json = tinyasr_file_next((tinyasr_file *)(intptr_t)file);
  return to_byte_array(env, json);
}

JNIEXPORT void JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_fileFinish(JNIEnv *env, jobject self,
                                                                   jlong file) {
  (void)env;
  (void)self;
  tinyasr_file_finish((tinyasr_file *)(intptr_t)file);
}

JNIEXPORT void JNICALL
Java_app_gyrolet_mpvrx_repository_tinyasr_TinyAsrNative_fileFree(JNIEnv *env, jobject self,
                                                                 jlong file) {
  (void)env;
  (void)self;
  tinyasr_file_free((tinyasr_file *)(intptr_t)file);
}

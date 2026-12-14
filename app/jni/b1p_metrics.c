// SPDX-License-Identifier: GPL-3.0-or-later
#include <jni.h>
#include <stdlib.h>

#include "../../kernel/diagnostics/b1p_shared.h"

JNIEXPORT jboolean JNICALL Java_dev_idroid_panel_B1NativeMetrics_create(
    JNIEnv* env, jclass cls, jstring file, jlong msb, jlong lsb) {
  (void)cls;
  const char* path = (*env)->GetStringUTFChars(env, file, NULL);
  if (!path) return JNI_FALSE;
  int result = b1p_create(path, (uint64_t)msb, (uint64_t)lsb);
  (*env)->ReleaseStringUTFChars(env, file, path);
  return result ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_dev_idroid_panel_B1NativeMetrics_read(
    JNIEnv* env, jclass cls, jstring file, jlong msb, jlong lsb, jbyteArray bytes, jboolean inventory) {
  (void)cls;
  const char* path = (*env)->GetStringUTFChars(env, file, NULL);
  if (!path) return 0;
  jsize size = (*env)->GetArrayLength(env, bytes);
  const size_t expected = inventory ? b1p_inventory_size() : b1p_snapshot_size();
  void* dst = (size_t)size == expected ? malloc(expected) : NULL;
  int result = 0;
  if (dst) {
    result = inventory ? b1p_read_inventory(path, (uint64_t)msb, (uint64_t)lsb, dst, (size_t)size)
                       : b1p_read(path, (uint64_t)msb, (uint64_t)lsb, dst, (size_t)size);
    if (result > 0) (*env)->SetByteArrayRegion(env, bytes, 0, size, dst);
    free(dst);
  }
  (*env)->ReleaseStringUTFChars(env, file, path);
  return result;
}

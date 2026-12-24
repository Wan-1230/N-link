/*
 * nlink_jni.c — JNI 薄壳：只做字符串转换，逻辑全在 nlink_jpegtran.c 的 nlink_jpeg_crop()。
 */

#include <jni.h>
#include <stddef.h>
#include "nlink_jpegtran.h"

JNIEXPORT jint JNICALL
Java_com_nikonlink_app_camera_gallery_export_LosslessCrop_nativeCrop(
    JNIEnv *env, jobject thiz,
    jstring jSrcPath, jstring jDstPath,
    jint x, jint y, jint w, jint h, jint rotate)
{
  const char *src_path;
  const char *dst_path;
  int result;

  (void)thiz;
  if (jSrcPath == NULL || jDstPath == NULL) return NL_E_ARGS;

  src_path = (*env)->GetStringUTFChars(env, jSrcPath, NULL);
  if (src_path == NULL) return NL_E_ARGS;
  dst_path = (*env)->GetStringUTFChars(env, jDstPath, NULL);
  if (dst_path == NULL) {
    (*env)->ReleaseStringUTFChars(env, jSrcPath, src_path);
    return NL_E_ARGS;
  }

  result = nlink_jpeg_crop(src_path, dst_path, (int)x, (int)y, (int)w, (int)h, (int)rotate);

  (*env)->ReleaseStringUTFChars(env, jSrcPath, src_path);
  (*env)->ReleaseStringUTFChars(env, jDstPath, dst_path);
  return (jint)result;
}

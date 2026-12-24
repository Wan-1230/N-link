#ifndef NLINK_JPEGTRAN_H
#define NLINK_JPEGTRAN_H

/* FR-62 无损 JPEG 裁剪 / 90° 整倍数转置：返回值约定（0 = 成功，负数按阶段分区） */
#define NL_OK 0
#define NL_E_ARGS -1
#define NL_E_OPEN_SRC -2
#define NL_E_READ_HEADER -3
#define NL_E_NOT_PERFECT -4
#define NL_E_OPEN_DST -5
#define NL_E_JPEG -6

/*
 * 纯 C 核心（无 Android/JNI 依赖，可在 host 单测里直接用）。
 * x/y/w/h 为**变换后**图像的像素坐标（transupp 语义）；须 16 像素对齐。
 * rotate 取 0 / 90 / 180 / 270。
 */
int nlink_jpeg_crop(const char *src_path, const char *dst_path,
                    int x, int y, int w, int h, int rotate);

#endif /* NLINK_JPEGTRAN_H */

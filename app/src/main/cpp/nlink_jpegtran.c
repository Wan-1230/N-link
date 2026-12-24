/*
 * nlink_jpegtran.c — FR-62 无损 JPEG 裁剪 / 90° 转置：JNI 入口 + 纯 C 核心。
 *
 * 核心是 nlink_jpeg_crop()：把 DCT 系数按 jpegtran 语义裁剪（+ 可选 90/180/270° 转置），
 * 再把同一份系数写回新文件。不做解码、不做重编码 —— 量化表、Huffman 表、
 * EXIF / ICC / XMP 等附加段全部原样保留（Huffman 表我们显式从源拷贝，
 * 因为 libjpeg 的 jpeg_copy_critical_parameters 不复制它，默认会换回标准表）。
 *
 * 线程安全：每次调用创建自己的 jpeg_decompress_struct / jpeg_compress_struct，
 * 无共享状态；错误路径用 setjmp/longjmp 兜住 libjpeg 的 error_exit（默认会 exit()）。
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <setjmp.h>

#include "jpeglib.h"
#include "transupp.h"
#include "nlink_jpegtran.h"

typedef struct {
  struct jpeg_error_mgr pub;
  jmp_buf jump;
} nl_error_mgr;

static void nl_error_exit(j_common_ptr cinfo)
{
  nl_error_mgr *err = (nl_error_mgr *)cinfo->err;
  longjmp(err->jump, 1);
}

/*
 * 把源文件的 Huffman 表原样复制到目标结构。
 *
 * jpeg_copy_critical_parameters() 只复制量化表与帧头参数，Huffman 表留给默认值 ——
 * 结果是无损裁剪后 DHT 段变了（像素其实没变，但「SOF0 量化表与 Huffman 表一致」
 * 这条验收就过不了）。显式深拷贝后，DHT 与源文件一致。
 */
static void nl_copy_huff_tables(j_decompress_ptr srcinfo, j_compress_ptr dstinfo)
{
  int i;
  for (i = 0; i < NUM_HUFF_TBLS; i++) {
    if (srcinfo->dc_huff_tbl_ptrs[i] != NULL) {
      if (dstinfo->dc_huff_tbl_ptrs[i] == NULL)
        dstinfo->dc_huff_tbl_ptrs[i] = jpeg_alloc_huff_table((j_common_ptr)dstinfo);
      memcpy(dstinfo->dc_huff_tbl_ptrs[i], srcinfo->dc_huff_tbl_ptrs[i], sizeof(JHUFF_TBL));
      dstinfo->dc_huff_tbl_ptrs[i]->sent_table = FALSE;
    }
    if (srcinfo->ac_huff_tbl_ptrs[i] != NULL) {
      if (dstinfo->ac_huff_tbl_ptrs[i] == NULL)
        dstinfo->ac_huff_tbl_ptrs[i] = jpeg_alloc_huff_table((j_common_ptr)dstinfo);
      memcpy(dstinfo->ac_huff_tbl_ptrs[i], srcinfo->ac_huff_tbl_ptrs[i], sizeof(JHUFF_TBL));
      dstinfo->ac_huff_tbl_ptrs[i]->sent_table = FALSE;
    }
  }
}

int nlink_jpeg_crop(const char *src_path, const char *dst_path,
                    int x, int y, int w, int h, int rotate)
{
  FILE *volatile fp_in = NULL;
  FILE *volatile fp_out = NULL;
  struct jpeg_decompress_struct srcinfo;
  struct jpeg_compress_struct dstinfo;
  nl_error_mgr jerr;
  jpeg_transform_info xf;
  jvirt_barray_ptr *src_coef = NULL;
  jvirt_barray_ptr *dst_coef = NULL;
  volatile int result = NL_E_JPEG;
  volatile int started_src = 0;
  volatile int started_dst = 0;

  memset(&srcinfo, 0, sizeof(srcinfo));
  memset(&dstinfo, 0, sizeof(dstinfo));
  memset(&xf, 0, sizeof(xf));
  memset(&jerr, 0, sizeof(jerr));

  if (src_path == NULL || dst_path == NULL) return NL_E_ARGS;
  if (w <= 0 || h <= 0 || x < 0 || y < 0) return NL_E_ARGS;
  if (rotate != 0 && rotate != 90 && rotate != 180 && rotate != 270) return NL_E_ARGS;

  fp_in = fopen(src_path, "rb");
  if (fp_in == NULL) { result = NL_E_OPEN_SRC; goto done; }

  /* 两个结构共用一个 error_mgr：libjpeg 的 error_exit 只能跳到同一个 setjmp 点 */
  srcinfo.err = jpeg_std_error(&jerr.pub);
  jerr.pub.error_exit = nl_error_exit;
  dstinfo.err = &jerr.pub;

  if (setjmp(jerr.jump) != 0) {
    result = NL_E_JPEG;
    goto cleanup;
  }

  jpeg_create_decompress(&srcinfo);
  started_src = 1;
  jpeg_create_compress(&dstinfo);
  started_dst = 1;

  jpeg_stdio_src(&srcinfo, fp_in);
  /* EXIF / ICC / XMP 等附加段全量保留（与 jpegtran -copy all 同义） */
  jcopy_markers_setup(&srcinfo, JCOPYOPT_ALL);

  if (jpeg_read_header(&srcinfo, TRUE) != JPEG_HEADER_OK) {
    result = NL_E_READ_HEADER;
    goto cleanup;
  }

  /* 变换参数：裁剪坐标相对于**变换后**的图像（transupp 语义，与 jpegtran 一致） */
  switch (rotate) {
    case 90:  xf.transform = JXFORM_ROT_90; break;
    case 180: xf.transform = JXFORM_ROT_180; break;
    case 270: xf.transform = JXFORM_ROT_270; break;
    default:  xf.transform = JXFORM_NONE; break;
  }
  xf.perfect = TRUE;   /* 有 partial iMCU 就失败，绝不悄悄留一条错位边 */
  xf.trim = FALSE;
  xf.crop = TRUE;
  xf.crop_xoffset_set = JCROP_POS;
  xf.crop_yoffset_set = JCROP_POS;
  xf.crop_width_set = JCROP_POS;
  xf.crop_height_set = JCROP_POS;
  xf.crop_xoffset = (JDIMENSION)x;
  xf.crop_yoffset = (JDIMENSION)y;
  xf.crop_width = (JDIMENSION)w;
  xf.crop_height = (JDIMENSION)h;

  if (!jtransform_request_workspace(&srcinfo, &xf)) {
    result = NL_E_NOT_PERFECT;
    goto cleanup;
  }

  src_coef = jpeg_read_coefficients(&srcinfo);
  if (src_coef == NULL) { result = NL_E_JPEG; goto cleanup; }

  jpeg_copy_critical_parameters(&srcinfo, &dstinfo);
  nl_copy_huff_tables(&srcinfo, &dstinfo);

  dst_coef = jtransform_adjust_parameters(&srcinfo, &dstinfo, src_coef, &xf);
  if (dst_coef == NULL) { result = NL_E_JPEG; goto cleanup; }

  fp_out = fopen(dst_path, "wb");
  if (fp_out == NULL) { result = NL_E_OPEN_DST; goto cleanup; }

  jpeg_stdio_dest(&dstinfo, fp_out);
  jpeg_write_coefficients(&dstinfo, dst_coef);
  /* 附加段写在 SOI 之后、SOS 之前：与 jpegtran 同一位置 */
  jcopy_markers_execute(&srcinfo, &dstinfo, JCOPYOPT_ALL);
  jtransform_execute_transform(&srcinfo, &dstinfo, src_coef, &xf);

  jpeg_finish_compress(&dstinfo);
  jpeg_finish_decompress(&srcinfo);
  result = NL_OK;

cleanup:
  if (fp_out != NULL) { fclose(fp_out); fp_out = NULL; }
  if (started_dst) jpeg_destroy_compress(&dstinfo);
  if (started_src) jpeg_destroy_decompress(&srcinfo);
  if (result != NL_OK && dst_path != NULL) {
    /* 失败时不要把半截输出留给调用方当成功文件用 */
    remove(dst_path);
  }

done:
  if (fp_in != NULL) fclose(fp_in);
  return result;
}

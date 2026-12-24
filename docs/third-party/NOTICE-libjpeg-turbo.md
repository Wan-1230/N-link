# NOTICE: libjpeg-turbo 3.2.2

- 引入日期：2026-12-25
- 引入原因：PRD v4.1 **FR-62 无损 JPEG 裁剪 / 直线校正** —— 需要 DCT 系数域的
  `jpegtran` 语义（裁剪 + 90° 整数倍转置，不动量化表 / Huffman 表 / 附加段）
- 许可：**IJG License + Modified (3-clause) BSD**（OSI 许可，PRD §1.2 允许）
- 来源：`https://github.com/libjpeg-turbo/libjpeg-turbo`（经 gitee 镜像 `mirrors/libjpeg-turbo` 获取，版本 3.2.2）
- 本地路径：`app/src/main/cpp/libjpeg-turbo/`（仅 `src/` + 许可文件；不含测试/文档/SIMD）
- 许可文本（随包分发）：
  - `app/src/main/assets/licenses/libjpeg-turbo-LICENSE.md`
  - `app/src/main/assets/licenses/libjpeg-turbo-IJG-LICENSE.txt`
- 使用方式：**原样编译**（未改动 libjpeg-turbo 任何源码），只通过 `src/transupp.c`
  的 `jtransform_*` 与 libjpeg 公共 API 调用；自写 JNI 壳在
  `app/src/main/cpp/nlink_jpegtran.c` + `nlink_jni.c`。
- 额外说明：
  - 仅编 `arm64-v8a` 与 `x86_64` 两个 ABI；关闭 SIMD（Android 上无 nasm），
    静态全内置进 `libnlink_jpeg.so`（不引入外部 `.so` 依赖）
  - 未启用 `turbojpeg` API（不需要它的 PNG/BMP/PPM 编解码）
  - 体积：`lib/arm64-v8a/libnlink_jpeg.so` ≈ 488KB，`lib/x86_64/libnlink_jpeg.so` ≈ 652KB

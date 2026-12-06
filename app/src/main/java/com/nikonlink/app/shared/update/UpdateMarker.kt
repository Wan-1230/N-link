package com.nikonlink.app.shared.update

/**
 * Release body 里的可选更新标记（PRD BK-25）。
 *
 * 发版流程不写这些标记时，[sha256] / [forceUpdate] 都返回空值，更新行为与 v3.4.5 完全一致。
 * 写了的收益：
 * - `SHA-256: <64 hex>`：弹窗给出校验值，用户下载后可自行核对，防镜像替换；
 * - `force_update: true`：弹窗不可取消、隐藏「稍后」，用于必须升级的兼容性断裂版本。
 *
 * 只解析、不下载、不校验本地 APK —— 分发仍走网盘/Release，不引入应用内安装。
 */
object UpdateMarker {

    /** 允许 `SHA-256:` / `sha256=` / `校验和：` 三种写法，值必须是 64 位十六进制。 */
    private val SHA = Regex("""(?i)(?:sha-?256|校验和)\s*[:：=]\s*([a-f0-9]{64})""")

    /** 允许 `force_update=true` / `强制更新：是` / `force-update: 1`。 */
    private val FORCE = Regex("""(?i)(?:force[_-]?update|强制更新)\s*[:：=]\s*(true|yes|1|是)""")

    fun sha256(body: String?): String? =
        body?.let { SHA.find(it)?.groupValues?.getOrNull(1)?.lowercase() }

    fun forceUpdate(body: String?): Boolean =
        body?.let { FORCE.containsMatchIn(it) } ?: false
}

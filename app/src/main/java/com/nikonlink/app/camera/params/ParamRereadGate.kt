package com.nikonlink.app.camera.params

/**
 * 监看期间参数重读的节流判定（PRD v4.1 FR-71，ADR-001 方案 B）。
 *
 * **为什么单独抽出来**：这条逻辑决定了「取帧会不会被参数读取挤掉」，
 * 而它同时又绝不能把参数显示饿死（用户转拨盘后看不到变化同样是 bug）。
 * 两个方向都会出错，所以判定必须是可单测的纯函数，而不是散在
 * `refreshFromDeviceEvent()` 里的两个 `if`。
 *
 * 纯 JVM：只有时间戳算术，没有 Android / 协程依赖。
 */
object ParamRereadGate {

    /**
     * 是否允许这次事件驱动的重读通过。
     *
     * 三种情形：
     * 1. **没在监看** → 一律放行（旧行为，逐位一致）；
     * 2. **在监看且距上次重读不足 [minGapMs]** → 丢弃（保取帧）；
     * 3. **在监看且已过间隔** → 放行（参数该更新了）。
     *
     * @param liveViewRunning 监看是否 RUNNING
     * @param nowMs 当前时间（调用方传 `System.currentTimeMillis()`，便于测试）
     * @param lastRereadAtMs 上次事件驱动重读的时间戳；0 = 从未重读过
     * @param minGapMs 监看期间的最小间隔
     */
    fun allow(
        liveViewRunning: Boolean,
        nowMs: Long,
        lastRereadAtMs: Long,
        minGapMs: Long = CameraParameterManager.LV_PARAM_REREAD_MIN_GAP_MS
    ): Boolean {
        if (!liveViewRunning) return true
        if (lastRereadAtMs <= 0L) return true
        // 时钟回拨（NTP 校时、用户改时间）时 nowMs 可能小于 lastRereadAtMs。
        // 这时把间隔算成负数会永远 > minGap 而放行一次 —— 反而是安全的兜底：
        // 宁可多读一次，也不要因为时钟异常把参数永久冻住。
        val elapsed = nowMs - lastRereadAtMs
        if (elapsed < 0L) return true
        return elapsed >= minGapMs
    }
}

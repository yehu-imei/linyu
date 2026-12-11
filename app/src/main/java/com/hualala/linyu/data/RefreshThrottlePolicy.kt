package com.hualala.linyu.data

/**
 * 页面切换与前后台恢复时的请求节流策略。
 *
 * 目标：消除底部 `AnimatedContent` 切页导致的重复请求风暴与在途取消重发，
 * 同时保证下拉刷新、用水结束、代扣完成、从外部应用（如充值页）切回前台、以及账号切换时
 * 始终获取最新数据，绝不触碰开关水状态机本身。
 */
internal object RefreshThrottlePolicy {
    const val BILLS_TTL_MS = 45_000L
    const val BALANCE_TTL_MS = 30_000L
    const val UNPAID_TTL_MS = 15_000L
    const val FOREGROUND_REFRESH_MIN_AWAY_MS = 2_000L

    fun shouldSkipFetch(
        force: Boolean,
        inFlight: Boolean,
        ownerMatches: Boolean,
        lastSuccessAtMs: Long,
        nowMs: Long,
        ttlMs: Long
    ): Boolean {
        if (force || !ownerMatches) return false
        if (inFlight) return true
        if (lastSuccessAtMs <= 0L || ttlMs <= 0L) return false
        val age = nowMs - lastSuccessAtMs
        return age in 0 until ttlMs
    }

    fun shouldSkipSessionOnce(
        force: Boolean,
        inFlight: Boolean,
        ownerMatches: Boolean,
        loadedInSession: Boolean,
        hasError: Boolean = false
    ): Boolean {
        if (force || !ownerMatches || hasError) return false
        return inFlight || loadedInSession
    }

    fun shouldAutoStartScan(
        canScan: Boolean,
        isScanning: Boolean,
        hasCompletedScanInSession: Boolean
    ): Boolean = canScan && !isScanning && !hasCompletedScanInSession

    fun shouldRefreshOnForeground(
        backgroundedAtMs: Long,
        nowMs: Long,
        minAwayMs: Long = FOREGROUND_REFRESH_MIN_AWAY_MS
    ): Boolean {
        if (backgroundedAtMs <= 0L) return false
        val away = nowMs - backgroundedAtMs
        return away < 0L || away >= minAwayMs
    }
}

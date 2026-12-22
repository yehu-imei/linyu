package com.hualala.linyu.data

import com.hualala.linyu.api.ProjectAuthException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal data class CloudOpenConfirmed(
    val orderNo: String,
    val autoDisconSec: Int
)

/**
 * 云端开阀受理（downRate 成功）后的确认轮询与兜底核对。
 *
 * - App 内开阀（[overallDeadlineMs] 为 null）：从 downRate 返回后独立起算 [budgetMs]，
 *   避免 downRate 自身偶发慢响应（如 5 秒）吃光预算导致只查 1 轮就误判未确认（Issue #28）。
 * - 桌面小组件/磁贴（[overallDeadlineMs] 非 null）：仍遵守广播 `goAsync()` 总截止时间。
 * - 轮询耗尽后若仍在预算内，再通过 [fallbackQueryUsing] 兜底查一次进行中订单。
 */
internal object CloudOpenConfirmation {
    suspend fun confirm(
        budgetMs: Long,
        overallDeadlineMs: Long? = null,
        maxAttempts: Int = 12,
        clock: () -> Long = System::currentTimeMillis,
        pause: suspend () -> Unit = { delay(700L) },
        pollDownRateResult: suspend () -> CloudOpenConfirmed?,
        fallbackQueryUsing: suspend () -> CloudOpenConfirmed? = { null }
    ): CloudOpenConfirmed? {
        val pollDeadline = overallDeadlineMs ?: (clock() + budgetMs)
        for (attempt in 0 until maxAttempts) {
            if (attempt > 0 && clock() >= pollDeadline) break
            pause()
            val confirmed = try {
                pollDownRateResult()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProjectAuthException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (confirmed != null) return confirmed
        }
        if (overallDeadlineMs != null && clock() >= pollDeadline) return null
        return try {
            fallbackQueryUsing()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProjectAuthException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

package com.hualala.linyu.data

import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.api.ProjectAuthContext
import com.hualala.linyu.api.queryUnpaidBillsSafe
import com.hualala.linyu.api.requestDeductSafe
import com.hualala.linyu.model.DeviceInfo
import com.hualala.linyu.model.UnpaidBill
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.utils.PrefsHelper
import com.hualala.linyu.utils.UserFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * 进程级代扣协调器：让 App 钱包页手动补扣、App 内开阀自动代扣、桌面小组件开阀自动代扣
 * 共享同一把互斥锁与同一套防重核验流程，杜绝跨组件并发双扣。
 */
internal object AutoDeductCoordinator {
    const val BUSY_MESSAGE = "正在处理另一笔代扣，请稍候"

    sealed interface DeductOutcome {
        data class Ok(val consumeDate: String) : DeductOutcome
        data class Failed(val consumeDate: String, val reason: String?) : DeductOutcome
        data class Unknown(val consumeDate: String) : DeductOutcome
    }

    sealed interface PreOpenCheck {
        /** 无需补扣或已完成自动补扣，允许继续开阀；[notice] 非空时提示已自动结清 */
        data class Proceed(val notice: String? = null, val refreshedUnpaid: List<UnpaidBill>? = null) : PreOpenCheck
        /** 自动补扣被拒、未确认或互斥繁忙，阻止本次开阀 */
        data class Blocked(val message: String, val refreshedUnpaid: List<UnpaidBill>? = null) : PreOpenCheck
    }

    private val lock = Any()
    private val _deductingConsumeDate = MutableStateFlow<String?>(null)
    val deductingConsumeDate: StateFlow<String?> = _deductingConsumeDate.asStateFlow()

    fun tryAcquire(consumeDate: String): Boolean = synchronized(lock) {
        if (_deductingConsumeDate.value != null) return false
        _deductingConsumeDate.value = consumeDate
        true
    }

    fun updateActiveDate(consumeDate: String) = synchronized(lock) {
        if (_deductingConsumeDate.value != null) {
            _deductingConsumeDate.value = consumeDate
        }
    }

    fun release() = synchronized(lock) {
        _deductingConsumeDate.value = null
    }

    suspend fun fetchUnpaid(session: ProjectAuthContext = NetworkModule.session()): List<UnpaidBill>? = try {
        val resp = NetworkModule.apiService.queryUnpaidBillsSafe(session.fields())
        if (resp.success) resp.data ?: emptyList() else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun deductOnce(
        consumeDate: String,
        session: ProjectAuthContext = NetworkModule.session()
    ): DeductOutcome = try {
        val resp = NetworkModule.apiService.requestDeductSafe(consumeDate, session.fields())
        if (resp.success) {
            PrefsHelper.clearSettledAutoDeductByDate(session.owner, consumeDate)
            DeductOutcome.Ok(consumeDate)
        } else {
            DeductOutcome.Failed(consumeDate, resp.displayMessage)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        DeductOutcome.Unknown(consumeDate)
    }

    /**
     * 主动开水前核对当前账户的未支付水费账单（含昨日遗留账单、使用码账单及蓝牙无订单号账单），
     * 满足安全校验时自动逐笔代扣结清并复查服务端无欠费后放行开阀。
     */
    suspend fun runBeforeOpen(
        device: DeviceInfo?,
        snCode: String,
        onProgress: (String?) -> Unit = {}
    ): PreOpenCheck {
        val session = NetworkModule.session()
        if (session.loginCode.isBlank() ||
            !InstalledPlugins.isInstalled(InstalledPlugins.AUTO_DEDUCT) ||
            ActiveOrderRepository.all().isNotEmpty()
        ) {
            return PreOpenCheck.Proceed()
        }
        PrefsHelper.ensureInstalledAutoDeductInitialized(session.owner)
        if (!PrefsHelper.isAutoDeductEnabled(session.owner)) {
            return PreOpenCheck.Proceed()
        }

        // 代扣接口按登录默认项目工作；跨项目设备直接放行开水。
        val deviceAccount = try {
            ProjectAuthRepository.forDevice(snCode, device)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return if (session == NetworkModule.session()) PreOpenCheck.Proceed()
            else PreOpenCheck.Blocked("登录状态已变化，请重试")
        }
        if (session != NetworkModule.session()) return PreOpenCheck.Blocked("登录状态已变化，请重试")
        if (deviceAccount != session) return PreOpenCheck.Proceed()

        if (!tryAcquire("")) {
            return PreOpenCheck.Blocked(BUSY_MESSAGE)
        }
        try {
            val unpaid = fetchUnpaid(session)
                ?: return if (session == NetworkModule.session()) PreOpenCheck.Proceed()
                else PreOpenCheck.Blocked("登录状态已变化，请重试")
            if (session != NetworkModule.session()) return PreOpenCheck.Blocked("登录状态已变化，请重试")

            val unpaidDateSet = unpaid.mapNotNull { it.consumeDate?.trim()?.takeIf(String::isNotEmpty) }.toSet()
            PrefsHelper.retainAttemptedAutoDeductDates(session.owner, unpaidDateSet)
            // 旧版单槽 lastAutoDeductOrder 不区分「余额不足明确失败」与「网络未知」，会把充值前的失败永久锁成 attempted=true；
            // 现已统一迁移到按日期精准追踪的 attemptedAutoDeductDates，清理旧单槽避免误拦充值后的正常代扣。
            PrefsHelper.clearAllAutoDeductOrders(session.owner)
            if (unpaid.isEmpty()) {
                return PreOpenCheck.Proceed(refreshedUnpaid = unpaid)
            }
            if (!InstalledPlugins.isInstalled(InstalledPlugins.AUTO_DEDUCT) ||
                !PrefsHelper.isAutoDeductEnabled(session.owner)
            ) {
                return PreOpenCheck.Proceed(refreshedUnpaid = unpaid)
            }

            val attemptedDates = PrefsHelper.attemptedAutoDeductDates(session.owner)
            val plan = AutoDeductBillPolicy.plan(unpaid, attemptedDates)
            val datesToDeduct = when (plan) {
                is AutoDeductBillPolicy.Plan.NothingToDeduct -> return PreOpenCheck.Proceed(refreshedUnpaid = unpaid)
                is AutoDeductBillPolicy.Plan.Blocked -> return PreOpenCheck.Blocked(plan.reason, refreshedUnpaid = unpaid)
                is AutoDeductBillPolicy.Plan.Ready -> plan.consumeDates
            }

            onProgress("正在自动结清未支付账单…")
            AppLogger.i("自动代扣：检测到 ${datesToDeduct.size} 笔未支付账单，开始开水前自动结清")
            for (consumeDate in datesToDeduct) {
                ProjectAuthRepository.requireCurrent(session)
                if (session != NetworkModule.session()) return PreOpenCheck.Blocked("登录状态已变化，请重试")
                if (!InstalledPlugins.isInstalled(InstalledPlugins.AUTO_DEDUCT) ||
                    !PrefsHelper.isAutoDeductEnabled(session.owner)
                ) {
                    return PreOpenCheck.Proceed(refreshedUnpaid = unpaid)
                }
                val claimed = withContext(Dispatchers.IO) {
                    ActiveOrderRepository.all().isEmpty() &&
                        PrefsHelper.claimAutoDeductDate(session.owner, consumeDate)
                }
                if (!claimed) {
                    return PreOpenCheck.Blocked("未支付账单状态已变化，请核对后重试", refreshedUnpaid = unpaid)
                }
                updateActiveDate(consumeDate)
                when (val result = deductOnce(consumeDate, session)) {
                    is DeductOutcome.Ok -> Unit
                    is DeductOutcome.Failed -> {
                        // 服务端明确返回失败（未扣款），释放本次日期占用，方便用户充值后再次点击自动补扣
                        withContext(Dispatchers.IO) {
                            PrefsHelper.unclaimAutoDeductDate(session.owner, consumeDate)
                        }
                        val refreshed = fetchUnpaid(session)
                        val cleanReason = UserFeedback.message(result.reason, "自动代扣失败，请到账单页处理")
                        AppLogger.w("自动代扣被拒（$consumeDate）：${result.reason ?: ""}")
                        return PreOpenCheck.Blocked(cleanReason, refreshedUnpaid = refreshed ?: unpaid)
                    }
                    is DeductOutcome.Unknown -> {
                        // 网络超时/中断：请求可能已到服务端，保留已持久化的 attempted 标记，重查服务端定夺
                        val refreshed = fetchUnpaid(session)
                        if (session != NetworkModule.session()) return PreOpenCheck.Blocked("登录状态已变化，请重试")
                        if (refreshed != null) {
                            val remainDates = refreshed.mapNotNull { it.consumeDate?.trim()?.takeIf(String::isNotEmpty) }.toSet()
                            PrefsHelper.retainAttemptedAutoDeductDates(session.owner, remainDates)
                            if (refreshed.isEmpty()) {
                                PrefsHelper.clearAllAutoDeductOrders(session.owner)
                                return PreOpenCheck.Proceed(notice = "已经自动结清未支付订单", refreshedUnpaid = refreshed)
                            }
                        }
                        return PreOpenCheck.Blocked("自动代扣结果未确认，请到账单页核对上一笔账单", refreshedUnpaid = refreshed)
                    }
                }
            }

            val refreshed = fetchUnpaid(session)
            if (session != NetworkModule.session()) return PreOpenCheck.Blocked("登录状态已变化，请重试")
            if (refreshed != null) {
                val remainDates = refreshed.mapNotNull { it.consumeDate?.trim()?.takeIf(String::isNotEmpty) }.toSet()
                PrefsHelper.retainAttemptedAutoDeductDates(session.owner, remainDates)
                if (refreshed.isEmpty()) {
                    PrefsHelper.clearAllAutoDeductOrders(session.owner)
                    val tip = if (datesToDeduct.size == 1) "已经自动结清上一笔订单"
                    else "已经自动结清 ${datesToDeduct.size} 笔未支付订单"
                    AppLogger.i("自动代扣成功，继续开阀")
                    return PreOpenCheck.Proceed(notice = tip, refreshedUnpaid = refreshed)
                }
                if (datesToDeduct.any { it !in remainDates }) {
                    return PreOpenCheck.Blocked("部分未结清账单仍待处理，请到账单页核对", refreshedUnpaid = refreshed)
                }
            }
            return PreOpenCheck.Blocked("自动代扣结果未确认，请到账单页核对上一笔账单", refreshedUnpaid = refreshed)
        } finally {
            onProgress(null)
            release()
        }
    }
}

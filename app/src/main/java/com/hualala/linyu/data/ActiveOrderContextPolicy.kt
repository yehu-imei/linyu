package com.hualala.linyu.data

import com.hualala.linyu.api.ProjectAuthContext
import com.hualala.linyu.model.ActiveOrder

/**
 * 活跃订单落盘时要写的账户上下文：设备所属项目/账户 + 登录账户标识。
 *
 * 这三项是换账号后区分「谁的订单」的唯一依据：`ProjectAuthRepository.forDevice`
 * 靠 `authOwner` 拦住其他账户操作，界面靠它判断订单归属。写成 null 的订单
 * 对任何账号都「不设防」——换账号后仍能看到、甚至操作上一账号的订单。
 */
internal data class ActiveOrderStamp(
    val projectId: String?,
    val accountId: String?,
    val authOwner: String?
)

/**
 * 决定一条活跃订单落盘时写什么上下文。
 *
 * 调用方在开阀/恢复前已经用 `forDevice` 解析出设备账户（可能跨项目、需要刷新
 * 账户映射），那份结果必须原样落盘，不能在这里用更弱的 `knownContext`
 * （只看本地缓存的设备档案，饮水机无 projectId、设备不在缓存、账户映射缺失时
 * 都返回 null）重新推导——推导失败就会把已解析的上下文写成 null。
 *
 * [owner] 是登录账户标识（`userId:默认项目:默认账户`），与设备账户 [context]
 * 不是一回事：跨项目设备两者项目不同，但 userId 必须一致，对不上说明传参
 * 不是同一次登录解析的，整对丢弃、回退到本地已知上下文。
 *
 * 项目/账户实在无从得知时仍要写 [sessionOwner]：至少把订单绑回当前账户，
 * 换账号后不会被当成无主订单放行。
 */
internal fun resolveActiveOrderStamp(
    context: ProjectAuthContext?,
    owner: String?,
    knownContext: ProjectAuthContext?,
    sessionOwner: String?
): ActiveOrderStamp {
    val pairConsistent = context == null || owner == null ||
        owner.substringBefore(':') == context.userId
    val resolvedContext = if (pairConsistent) context ?: knownContext else knownContext
    return ActiveOrderStamp(
        projectId = resolvedContext?.projectId,
        accountId = resolvedContext?.accountId,
        authOwner = (if (pairConsistent) owner else null) ?: sessionOwner
    )
}

/**
 * 把新解析的上下文合并进已有活跃订单。
 *
 * 已有订单明确属于其他账户时返回 null 表示**不要动它**：以前这里无条件覆盖
 * `authOwner`，等于把上一账号的订单过户给当前账号。
 */
internal fun mergeActiveOrderStamp(
    old: ActiveOrder,
    orderNo: String,
    stamp: ActiveOrderStamp
): ActiveOrder? {
    if (old.authOwner != null && stamp.authOwner != null && old.authOwner != stamp.authOwner) {
        return null
    }
    return old.copy(
        orderNo = orderNo.ifEmpty { old.orderNo },
        projectId = stamp.projectId ?: old.projectId,
        accountId = stamp.accountId ?: old.accountId,
        authOwner = stamp.authOwner ?: old.authOwner
    )
}

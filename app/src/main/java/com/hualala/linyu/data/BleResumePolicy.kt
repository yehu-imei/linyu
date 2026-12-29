package com.hualala.linyu.data

import com.hualala.linyu.model.ActiveOrder
import com.hualala.linyu.model.BaseResponse
import com.hualala.linyu.model.OrderStatus

/**
 * 蓝牙「恢复用水」的归属判据。
 *
 * 设备 state=1 只说明**有人**在用水，不说明是本地这条订单。本地活跃订单可能是
 * 上一账号留下的、项目/账户对不上的，或者早就结束、现在出水的是室友的新订单。
 * 直接按本地记录恢复，等于把别人的会话接管过来：进入使用页后点停止，会关掉
 * 对方的阀，结算还会按本地这条旧订单走。
 *
 * 所以恢复前必须同时满足：
 * 1. 本地订单明确属于当前登录账户（`authOwner` 对得上；为空的老数据无法证明
 *    归属，不走「点开始自动恢复」这条路，用户仍可从活跃订单卡片显式恢复）；
 * 2. 本地订单记录的项目/账户（有记录时）与本次解析出的设备账户一致；
 * 3. 服务端没有明确反证——`queryUsing` 明确回「他人使用中」，或明确回一个
 *    属于当前账户但与本地不同的订单号，都说明本地这条已经不是设备上那条。
 *
 * 服务端无反证时仍按本地记录恢复：部分项目对蓝牙表 `queryUsing` 永远回
 * `data=null`，要求服务端确认会让真正自己的订单也恢复不了、关不了阀。
 */
internal fun localBleOrderBelongsTo(
    order: ActiveOrder?,
    snCode: String,
    owner: String,
    projectId: String,
    accountId: String
): Boolean {
    if (order == null || order.snCode != snCode) return false
    if (order.authOwner == null || order.authOwner != owner) return false
    if (order.projectId != null && order.projectId != projectId) return false
    if (order.accountId != null && order.accountId != accountId) return false
    return true
}

/**
 * 服务端响应是否明确证明「设备上现在跑的不是本地这条订单」。
 *
 * 查询失败（[server] 为 null）、响应是别的设备的、或服务端没给出占用信息时
 * 都不算反证——蓝牙表在部分项目下本来就查不到订单，见 [localBleOrderBelongsTo]。
 */
internal fun bleServerContradictsResume(
    snCode: String,
    localOrderNo: String,
    server: BaseResponse<OrderStatus>?
): Boolean {
    if (server == null) return false
    val responseSn = server.data?.snCode
    if (!responseSn.isNullOrBlank() && !responseSn.equals(snCode, ignoreCase = true)) return false
    if (server.deviceInUse == true && server.data?.isOwner == false) return true
    val confirmedOrderNo = server.ownedOrderNo(snCode)
    return confirmedOrderNo != null && localOrderNo.isNotBlank() && confirmedOrderNo != localOrderNo
}

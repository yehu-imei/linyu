package com.hualala.linyu.data

import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.api.getVerificationCodeSafe
import com.hualala.linyu.api.loginSafe
import com.hualala.linyu.api.registerAndLoginSafe
import com.hualala.linyu.model.BaseResponse
import com.hualala.linyu.model.LoginData
import com.hualala.linyu.utils.MD5Utils
import com.hualala.linyu.utils.PrefsHelper
import com.hualala.linyu.utils.SignUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object AuthRepository {
    suspend fun login(phone: String, passwordRaw: String): Result<LoginData> {
        return try {
            val encryptedPassword = MD5Utils.encryptPassword(passwordRaw)
            val response = NetworkModule.apiService.loginSafe(
                telephone = phone,
                password = encryptedPassword
            )
            completeLogin(response, phone)
        } catch (e: CancellationException) {
            // 取消不是登录失败：吞掉它会让已取消的协程继续跑完后面的持久化，
            // 用户明明退出了登录页，登录态却被写了进去。
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 发短信验证码。
     *
     * `typeId` 是验证码的用途，官方按这个值决定发什么模板、校验时怎么比对：
     * - `3` = 登录 / 注册（默认，不需要登录态）
     * - `5` = 更换手机号 —— **号要填「新」手机号**，不是当前绑定的那个。
     *   抓包实测：换号时 `telephone=新号&typeId=5`，旧号只出现在认证参数里
     *   （`telPhone`）。发到旧号用户根本收不到，会一直提示验证码错误。
     */
    suspend fun sendSmsCode(phone: String, typeId: Int = 3): Result<Unit> {
        return try {
            // secret 按手机号动态计算（官方算法），所有人可用
            val secret = SignUtils.smsSecret(phone)
            val resp = NetworkModule.apiService.getVerificationCodeSafe(phone, secret, typeId)
            if (resp.success) Result.success(Unit)
            else Result.failure(Exception(resp.displayMessage ?: "发送失败"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { Result.failure(e) }
    }

    suspend fun smsLogin(phone: String, smsCode: String): Result<LoginData> {
        return try {
            val response = NetworkModule.apiService.registerAndLoginSafe(phone, smsCode)
            completeLogin(response, phone)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { Result.failure(e) }
    }

    /**
     * 登录成功后的落盘。密码登录和短信登录共用这一份，避免两条路径一处修了
     * 取消处理、另一处漏掉。
     *
     * 顺序不能换：[ProjectAuthRepository.refreshAccounts] 校验的是已持久化的
     * 登录态，所以必须先 saveAuth 再 refresh。但持久化之前要先 [ensureActive]——
     * 请求发出去之后用户取消（退出登录页/切账号），响应回来时协程已取消，
     * 这时绝不能把登录态写进去。refresh 阶段被取消则登录态已经落盘，
     * 那是服务端确实登录成功了，保留即可，取消照样向上抛。
     */
    private suspend fun completeLogin(
        response: BaseResponse<LoginData>,
        phone: String
    ): Result<LoginData> {
        val data = response.data
        val account = data?.userAccount
        val loginCode = data?.loginCode?.takeIf { it.isNotBlank() }
        val userId = data?.userId?.takeIf { it > 0 }
        val accountId = account?.accountId?.takeIf { it > 0 }
        val projectId = account?.projectId?.takeIf { it > 0 }
        if (!response.success || data == null || loginCode == null ||
            userId == null || accountId == null || projectId == null
        ) {
            // success=true 但字段缺失（Gson 把没下发的字段塞成 null/0）同样算失败，
            // 不能拿 "null"/"0" 当登录态存下去。
            return Result.failure(
                Exception(
                    if (response.success) "登录响应不完整，请重试"
                    else response.displayMessage ?: "登录失败"
                )
            )
        }
        currentCoroutineContext().ensureActive()
        NetworkModule.updateAuth(
            loginCode = loginCode,
            userId = userId.toString(),
            accountId = accountId.toString(),
            projectId = projectId.toString(),
            telephone = phone
        )
        // 持久化
        PrefsHelper.saveAuth(
            loginCode, userId.toString(),
            accountId.toString(),
            projectId.toString(), phone,
            account?.name
        )
        ProjectAuthRepository.refreshAccounts()
        return Result.success(data)
    }
}

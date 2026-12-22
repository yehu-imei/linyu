package com.hualala.linyu.api

import com.google.gson.JsonParser
import com.hualala.linyu.utils.AppLogger
import com.hualala.linyu.utils.PrefsHelper
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

object NetworkModule {
    @Volatile private var auth = ProjectAuthContext("", "", "", "", "")
    fun session(): ProjectAuthContext = auth

    /** 从 SharedPreferences 恢复登录态 */
    fun restoreFromPrefs(): Boolean {
        updateAuth(PrefsHelper.loginCode, PrefsHelper.userId, PrefsHelper.accountId,
            PrefsHelper.projectId, PrefsHelper.telephone)
        return auth.loginCode.isNotEmpty()
    }

    fun updateAuth(
        loginCode: String,
        userId: String,
        accountId: String,
        projectId: String,
        telephone: String
    ) {
        auth = ProjectAuthContext(loginCode, userId, accountId, projectId, telephone)
    }

    fun authFields(): Map<String, String> = auth.fields()

    /**
     * 官方 v3 API 固定要求的配置请求头。
     *
     * 参考 Funnyass_school（能正常结算）的 `ApiClient.headers()`：每个请求都带
     * `Config-Project`（= projectId）与 `Config-Keys`。我们此前完全没带，
     * 蓝牙结算（upload）因此报 226「加密校验失败」。
     */
    private val authInterceptor = Interceptor { chain ->
        val session = auth
        val request = authenticateProjectRequest(chain.request(), session)
        val response = chain.proceed(request)
        // 换账号期间返回的旧响应不能继续更新本地订单和账单。
        if (session.loginCode != auth.loginCode) {
            response.close()
            throw ProjectAuthException("登录状态已变化，请重试")
        }
        response
    }

    /**
     * 应用内日志拦截器：仅记录诊断所需的单行摘要与失败原因（对齐 iOS ApiClient），
     * 不打印原始请求体/响应体（避免把姓名、学号、历史账单、学校坐标等无关个人信息塞进日志），
     * 同时静默过滤 25 秒一次的钱包心跳成功轮询与正常的协程取消。
     */
    private val appLogInterceptor = Interceptor { chain ->
        val req = chain.request()
        val path = req.url.encodedPath
        val proj = req.header("Config-Project") ?: "-"
        val start = System.currentTimeMillis()
        try {
            val resp = chain.proceed(req)
            val took = System.currentTimeMillis() - start
            val peeked = runCatching { resp.peekBody(2048).string() }.getOrDefault("")
            var bizSuccess: Boolean? = null
            var bizCode: Int? = null
            var bizMsg: String? = null
            if (peeked.startsWith("{")) {
                runCatching {
                    val obj = JsonParser.parseString(peeked).asJsonObject
                    bizSuccess = obj.get("success")?.takeIf { !it.isJsonNull }?.asBoolean
                    bizCode = obj.get("errorCode")?.takeIf { !it.isJsonNull }?.asInt
                    bizMsg = (obj.get("errorMessage")?.takeIf { !it.isJsonNull }?.asString
                        ?: obj.get("msg")?.takeIf { !it.isJsonNull }?.asString)?.take(80)
                }
            }
            // 25s 挤号心跳（GET /account/wallet）正常成功时不刷屏，仅失败或异常时记录
            val isQuietWalletPoll = path == "/account/wallet" && resp.code == 200 && bizSuccess == true
            if (!isQuietWalletPoll) {
                if (resp.isSuccessful && bizSuccess != false) {
                    val codeSuffix = bizCode?.takeIf { it != 0 }?.let { " errorCode=$it" }.orEmpty()
                    AppLogger.i("HTTP ${resp.code} ${req.method} $path (${took}ms) project=$proj$codeSuffix")
                } else {
                    val detail = listOfNotNull(
                        bizCode?.let { "errorCode=$it" },
                        bizMsg?.takeIf { it.isNotBlank() }?.let { "msg=$it" }
                    ).joinToString(" ")
                    AppLogger.w(
                        "HTTP ${resp.code} ${req.method} $path (${took}ms) project=$proj" +
                            if (detail.isNotEmpty()) " [$detail]" else ""
                    )
                }
            }
            resp
        } catch (e: Exception) {
            val took = System.currentTimeMillis() - start
            val canceled = chain.call().isCanceled() ||
                e.message?.equals("Canceled", ignoreCase = true) == true ||
                e.message?.contains("Socket closed", ignoreCase = true) == true
            if (!canceled) {
                AppLogger.w("HTTP FAIL ${req.method} $path (${took}ms): ${e.javaClass.simpleName}: ${e.message ?: ""}")
            }
            throw e
        }
    }

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(authInterceptor)
        .addInterceptor(appLogInterceptor)
        .build()

    val apiService: QzxyService = Retrofit.Builder()
        .baseUrl(QzxyService.BASE_URL)
        .client(okHttpClient)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(QzxyService::class.java)
}

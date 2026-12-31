package com.hualala.linyu.utils

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.hualala.linyu.api.NetworkModule
import com.hualala.linyu.api.ProjectAuthContext
import com.hualala.linyu.data.AutoDeductOrder
import com.hualala.linyu.data.ManualBalance
import com.hualala.linyu.data.PendingSettlement
import com.hualala.linyu.data.PendingBleOpen
import com.hualala.linyu.data.BillHistoryCache
import com.hualala.linyu.data.ConsumptionCachePolicy
import com.hualala.linyu.data.PluginRepository
import com.hualala.linyu.data.UseCodeQuota
import com.hualala.linyu.data.shouldPreserveForRecovery
import com.hualala.linyu.model.ActiveOrder
import com.hualala.linyu.model.BillItem
import org.json.JSONObject

object PrefsHelper {
    /** 加密存储的文件名 */
    private const val FILE_ENCRYPTED = "linyu_prefs"

    /**
     * 降级用的明文文件名。
     *
     * ⚠️ **必须和加密那份不同名**。以前两者都叫 `linyu_prefs`，于是：
     * - 加密初始化失败退回明文时，写的是**同名文件**，上层完全无感知
     * - 更要命的是反过来——某次加密又初始化成功了，它会去读**同一份明文文件**，
     *   发现格式不对（不是加密格式）后要么抛异常、要么当成空文件，
     *   用户看到的是「登录态莫名其妙没了」
     *
     * 分开之后两种情况各自独立：加密能用了就读加密那份（哪怕它是空的、
     * 需要重新登录），明文那份就静静躺在那儿不再被碰。
     *
     * ⚠️ **升级影响**：极少数设备上（老版本曾降级过）`linyu_prefs` 里其实是**明文**。
     * 这次改动之后，`EncryptedSharedPreferences` 会去解它、解不开，于是落到新的空文件上，
     * 那台设备会**要求重新登录一次**。
     *
     * 这是**有意不做迁移**的：那份数据本来就是明文躺在一个「看起来已加密」的文件里，
     * 把它原样抄进新的明文文件只会让这个状态延长。宁可让用户重登一次。
     */
    private const val FILE_PLAIN = "linyu_prefs_plain"
    private const val SAVED_PASSWORD_LOGIN = "savedPasswordLogin"

    @Volatile private lateinit var prefs: SharedPreferences
    @Volatile private var encryptedPrefs: SharedPreferences? = null

    /** 本次运行是否退到了明文存储。给「我的 → 关于」之类的诊断位置留的观察口 */
    @Volatile var usingPlaintextFallback: Boolean = false
        private set

    private val gson = Gson()

    /** 是否已经 init 过。小组件可能在没有 Activity 的新进程里被唤起，需要一个幂等的判断 */
    val isInitialized: Boolean get() = ::prefs.isInitialized

    internal val storageIdentity: Any? get() = if (isInitialized) prefs else null

    fun init(context: Context) {
        PluginRepository.initialize(context)
        val encrypted = try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                FILE_ENCRYPTED,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // 加密初始化失败（设备不支持 / keystore 损坏）不能崩，否则 App 直接起不来。
            // 但也不能像以前那样**悄悄**退回一个同名明文文件——那是「看起来在加密、其实没有」，
            // 而且下次加密恢复后会读到格式不对的同名文件。
            null
        }

        encryptedPrefs = encrypted
        if (encrypted != null) {
            prefs = encrypted
            usingPlaintextFallback = false
        } else {
            prefs = context.getSharedPreferences(FILE_PLAIN, Context.MODE_PRIVATE)
            usingPlaintextFallback = true
            // 日志脱敏只认手机号之类，这里只写一句「发生了降级」，不带任何凭证
            AppLogger.w("加密存储初始化失败，本次运行使用明文存储（$FILE_PLAIN）")
        }
    }

    // ── Auth ──
    internal class SavedPasswordLogin(val phone: String, val password: String)

    internal fun loadSavedPasswordLogin(): SavedPasswordLogin? {
        val secure = encryptedPrefs ?: return null
        return try { readSavedPasswordLogin(secure) } catch (_: Exception) { null }
    }

    internal fun savePasswordLogin(phone: String, password: String): Boolean {
        val secure = encryptedPrefs ?: return false
        if (phone.length != 11 || password.isEmpty()) return false
        return try {
            val entry = JSONObject().put("phone", phone).put("password", password)
            secure.edit().putString(SAVED_PASSWORD_LOGIN, entry.toString()).commit()
        } catch (_: Exception) {
            false
        }
    }

    internal fun clearSavedPasswordLogin(phone: String): Boolean {
        val secure = encryptedPrefs ?: return false
        return try {
            if (readSavedPasswordLogin(secure)?.phone != phone) true
            else secure.edit().remove(SAVED_PASSWORD_LOGIN).commit()
        } catch (_: Exception) {
            false
        }
    }

    private fun readSavedPasswordLogin(secure: SharedPreferences): SavedPasswordLogin? {
        val entry = JSONObject(secure.getString(SAVED_PASSWORD_LOGIN, null) ?: return null)
        val phone = entry.getString("phone")
        val password = entry.getString("password")
        return if (phone.length == 11 && password.isNotEmpty()) SavedPasswordLogin(phone, password) else null
    }

    var loginCode: String get() = prefs.getString("loginCode", "") ?: ""; set(v) = prefs.edit().putString("loginCode", v).apply()
    var userId: String get() = prefs.getString("userId", "") ?: ""; set(v) = prefs.edit().putString("userId", v).apply()
    var accountId: String get() = prefs.getString("accountId", "") ?: ""; set(v) = prefs.edit().putString("accountId", v).apply()
    var projectId: String get() = prefs.getString("projectId", "") ?: ""; set(v) = prefs.edit().putString("projectId", v).apply()
    var telephone: String get() = prefs.getString("telephone", "") ?: ""; set(v) = prefs.edit().putString("telephone", v).apply()
    var userName: String get() = prefs.getString("userName", "") ?: ""; set(v) = prefs.edit().putString("userName", v).apply()

    /**
     * 学号（`/account/info` 的 idCardNumber）。
     *
     * 登录响应里其实也有（`userAccount.idCardNumber`），但我们的模型以前没解析，
     * 所以老用户的 Prefs 里是空的——拉一次 /account/info 就会补上。
     */
    var userStudentId: String get() = prefs.getString("userStudentId", "") ?: ""
        set(v) = prefs.edit().putString("userStudentId", v).apply()

    /**
     * 一卡通**真实余额**（`/settlement/campus/userInfo` 的 amount）。
     *
     * 空串 = 拿不到，两种情况：学生没签约免密支付、或者压根还没拉过。
     * 这时界面回退到「初始余额 − 账单消费」的本地估算。
     */
    var campusBalance: String get() = prefs.getString("campusBalance", "") ?: ""
        set(v) = prefs.edit().putString("campusBalance", v).apply()

    var campusBalanceTime: Long get() = prefs.getLong("campusBalanceTime", 0L)
        set(v) = prefs.edit().putLong("campusBalanceTime", v).apply()

    /**
     * 趣智校园**钱包**余额（`/account/wallet` 的 `money`，单位已是元）。
     *
     * ⚠️ 这不是一卡通，是趣智校园自己的账户余额。两者是两个不同的东西：
     *
     * | 接口 | 含义 | 什么情况下拿得到 |
     * |---|---|---|
     * | `/settlement/campus/userInfo` | **一卡通**（校园卡） | 学校接入了校园卡免密支付 |
     * | `/account/wallet` | **趣智校园钱包** | 几乎所有学校都有 |
     *
     * 之前只认一卡通，于是「没接一卡通的学校」（如某工商职业学院，该接口返回
     * `errorCode 12「无效支付配置」`）会一路回退到**用户手填的估算值**——
     * 而钱包余额明明就在手边：它每 25 秒被挤号心跳拉一次，只是数字从来没被用过。
     *
     * 现在作为一卡通拿不到时的第二来源，见 [com.hualala.linyu.data.BalanceEstimator]。
     */
    var walletBalance: String get() = prefs.getString("walletBalance", "") ?: ""
        set(v) = prefs.edit().putString("walletBalance", v).apply()
    var schoolName: String get() = prefs.getString("schoolName", "") ?: ""; set(v) = prefs.edit().putString("schoolName", v).apply()
    val isLoggedIn: Boolean get() = loginCode.isNotEmpty()
    var projectRoutingJson: String get() = prefs.getString("projectRoutingJson", "") ?: ""
        set(value) = prefs.edit().putString("projectRoutingJson", value).apply()
    fun saveAuth(lc: String, uid: String, aid: String, pid: String, phone: String, name: String?) {
        if (userId != uid || accountId != aid || projectId != pid) {
            projectRoutingJson = ""
            com.hualala.linyu.data.ProjectAuthRepository.clear()
        }
        prefs.edit().putString("loginCode", lc).putString("userId", uid)
            .putString("accountId", aid).putString("projectId", pid)
            .putString("telephone", phone).putString("userName", name ?: "").apply()
    }
    fun clear(preserveActiveRecovery: Boolean = false) {
        com.hualala.linyu.api.NetworkModule.updateAuth("", "", "", "", "")
        com.hualala.linyu.data.ProjectAuthRepository.clear()
        try {
            // 注意：EncryptedSharedPreferences 的 edit().clear() 有已知崩溃 bug
            // （内部遍历解密所有 key，遇无法解密的 key 抛 SecurityException）。
            // 改用逐个 remove() 静态 key，每个 remove 只处理单个 key，不会触发全部遍历。
            val editor = prefs.edit()
            editor.remove("loginCode").remove("userId").remove("accountId")
                .remove("projectId").remove("telephone").remove("userName")
                .remove("boundRoom")
                .remove("lastConsumeMoney").remove("lastConsumeTime")
                .remove("widgetNearbyJson").remove("widgetBillJson")
                .remove("widgetNearbyTime").remove("widgetBillTime")
                .remove("pendingSettlements").remove("projectRoutingJson")
                // 占用状态是跟设备走的，换账号后不适用
                .remove("occupiedSnCode")
                // 学号和余额是账号数据，换账号必须清掉，否则会显示上一任的
                .remove("userStudentId").remove("campusBalance").remove("campusBalanceTime")
                .remove("walletBalance")
                // 学校名是上一任账号的项目名，不清的话换学校登录后、
                // 新项目名拉回来之前（甚至拉不到时）一直显示旧学校
                .remove("schoolName")
                .remove("manualBalance").remove("manualBalanceTime")
            prefs.all.keys
                .filter {
                    it.startsWith("consume_") ||
                        it.startsWith("consumeTime_") ||
                        it.startsWith("billCache_") ||
                        (!preserveActiveRecovery && shouldPreserveForRecovery(it))
                }
                .forEach { editor.remove(it) }
            editor.apply()
        } catch (_: Exception) {
            // 兜底：即使加密存储清理异常也不崩溃，登录态由内存态管理
        }
    }

    // ── Last device ──
    var lastDeviceName: String get() = prefs.getString("lastDeviceName", "") ?: ""; set(v) = prefs.edit().putString("lastDeviceName", v).apply()

    /**
     * 上次使用设备的**原始**设备名（`DeviceInfo.deviceName`），只用来做寝室筛选。
     *
     * ⚠️ 不能拿 [lastDeviceName] 去筛寝室。[lastDeviceName] 存的是
     * `DeviceInfo.displayName`，也就是 [com.hualala.linyu.model.DeviceInfo.formatDeviceName]
     * 处理过的**显示名**——它会把 `-3层-` 里的楼层去掉、把结尾的「洗手台」换成「房」。
     *
     * 而寝室键是从**原始名**取出来的（`龙川北苑-3号楼南-3层-320`）。两边算出来的键
     * 一个带楼层一个不带，永远不相等：绑定寝室后小组件会一直显示「请先选择设备」，
     * 哪怕这台设备就在绑定的寝室里。实测就是这么挂的。
     *
     * 老用户没有这个字段（空串），调用方回退到 [lastDeviceName]——用老的短绑定值
     * （`320房`）时靠 `endsWith` 兜底仍然能匹配上。
     */
    var lastDeviceRawName: String get() = prefs.getString("lastDeviceRawName", "") ?: ""; set(v) = prefs.edit().putString("lastDeviceRawName", v).apply()

    var lastDeviceMac: String get() = prefs.getString("lastDeviceMac", "") ?: ""; set(v) = prefs.edit().putString("lastDeviceMac", v).apply()
    var lastDeviceSnCode: String get() = prefs.getString("lastDeviceSnCode", "") ?: ""; set(v) = prefs.edit().putString("lastDeviceSnCode", v).apply()
    var lastDeviceEmoji: String get() = prefs.getString("lastDeviceEmoji", "🚿") ?: "🚿"; set(v) = prefs.edit().putString("lastDeviceEmoji", v).apply()

    // ── 绑定的寝室（设备筛选关键词） ──
    internal var boundRoom: String
        get() = prefs.getString("boundRoom", "") ?: ""
        set(v) = prefs.edit().putString("boundRoom", v).apply()

    internal val roomBindingManifest: String?
        get() = prefs.getString("roomBindingManifest", null)

    internal var installedPluginOrder: String
        get() = prefs.getString("installedPluginOrder", "").orEmpty()
        set(value) = prefs.edit().putString("installedPluginOrder", value).apply()

    // An absent preference uses the bundled version. An empty value remembers deletion.
    internal fun featurePluginManifest(id: String): String? = prefs.getString("featurePlugin.$id", null)

    internal fun setFeaturePluginManifest(id: String, manifest: String) {
        prefs.edit().putString("featurePlugin.$id", manifest).apply()
    }

    internal fun updateRoomBindingManifest(manifest: String) {
        // 缺少保存值时使用内置版本，空值记录用户卸载。
        val editor = prefs.edit().putString("roomBindingManifest", manifest)
        if (manifest.isEmpty()) editor.remove("boundRoom")
        editor.apply()
    }

    // ── 已确认需要蓝牙开阀的设备 ──
    //
    // 服务端**不提供**任何能区分"云端表 / 蓝牙表"的字段：
    //   · `smallTypeId` —— 两校的 4G 表也都是 1，无区分能力
    //   · `isBle`       —— 服务端压根不返回
    // 参考项目也没做这个判断（它本身就是纯蓝牙客户端）。
    //
    // 所以只能**让用户来告诉 App**：云端开阀返回 306 时问一句，
    // 用户选"是"就把 snCode 记在这里，以后直接走蓝牙。
    //
    // ⚠️ 记的是 **snCode** 而不是设备名或 MAC：
    //   · 设备名会变（各校命名不同），MAC 有虚拟/真实之分（见 DeviceInfo.realMac）
    //   · snCode 是开阀接口真正用的标识，最稳
    private fun bleDevicesKey() = "bleDevices"

    /** 该设备是否已被用户确认需要蓝牙开阀 */
    fun isBleDevice(snCode: String): Boolean {
        if (snCode.isEmpty()) return false
        val raw = prefs.getString(bleDevicesKey(), "") ?: ""
        if (raw.isEmpty()) return false
        return raw.split(',').any { it == snCode }
    }

    /** 记住「这台需要蓝牙」（用户确认后、或蓝牙开阀成功后调用） */
    fun markBleDevice(snCode: String) {
        if (snCode.isEmpty()) return
        val cur = (prefs.getString(bleDevicesKey(), "") ?: "")
            .split(',').filter { it.isNotEmpty() }.toMutableSet()
        if (cur.add(snCode)) {
            prefs.edit().putString(bleDevicesKey(), cur.joinToString(",")).apply()
            AppLogger.i("已记住蓝牙设备：$snCode")
        }
    }

    /**
     * 撤销「这台需要蓝牙」的标记。
     *
     * 用在**确定猜错**的时候：蓝牙连上了但找不到 FF00/FF01/FF02 服务，
     * 说明这台设备根本没有水控协议——不是蓝牙表。自动撤销，
     * 免得以后每次都白试一遍蓝牙。
     */
    fun unmarkBleDevice(snCode: String) {
        if (snCode.isEmpty()) return
        val cur = (prefs.getString(bleDevicesKey(), "") ?: "")
            .split(',').filter { it.isNotEmpty() }.toMutableSet()
        if (cur.remove(snCode)) {
            prefs.edit().putString(bleDevicesKey(), cur.joinToString(",")).apply()
            AppLogger.i("已撤销蓝牙设备标记（找不到水控服务）：$snCode")
        }
    }

    /** 记住某台蓝牙水表上次实际连上的空口连接 MAC（供无扫描记录场景优先使用） */
    fun bleConnectMac(snCode: String): String? =
        if (snCode.isEmpty()) null else prefs.getString("bleConnectMac_$snCode", null)?.takeIf { it.isNotBlank() }

    fun saveBleConnectMac(snCode: String, mac: String) {
        if (snCode.isEmpty()) return
        val norm = com.hualala.linyu.data.MacFormat.normalize(mac) ?: return
        val key = "bleConnectMac_$snCode"
        if (prefs.getString(key, null) != norm) {
            prefs.edit().putString(key, norm).apply()
        }
    }

    fun clearBleConnectMac(snCode: String) {
        if (snCode.isNotEmpty()) prefs.edit().remove("bleConnectMac_$snCode").apply()
    }

    // ── 「我的」页面卡片顺序 / 已隐藏卡片（逗号分隔的枚举名） ──
    var userCardOrder: String get() = prefs.getString("userCardOrder", "") ?: ""; set(v) = prefs.edit().putString("userCardOrder", v).apply()
    var userHiddenCards: String get() = prefs.getString("userHiddenCards", "") ?: ""; set(v) = prefs.edit().putString("userHiddenCards", v).apply()
    var userProfileCardOrder: String get() = prefs.getString("userProfileCardOrder", "") ?: ""; set(v) = prefs.edit().putString("userProfileCardOrder", v).apply()
    var userProfileHiddenCards: String get() = prefs.getString("userProfileHiddenCards", "") ?: ""; set(v) = prefs.edit().putString("userProfileHiddenCards", v).apply()
    var userSettingsCardOrder: String get() = prefs.getString("userSettingsCardOrder", "") ?: ""; set(v) = prefs.edit().putString("userSettingsCardOrder", v).apply()
    var userSettingsHiddenCards: String get() = prefs.getString("userSettingsHiddenCards", "") ?: ""; set(v) = prefs.edit().putString("userSettingsHiddenCards", v).apply()

    val userFeatureCardOrder: String? get() = prefs.getString("userFeatureCardOrder", null)

    fun saveUserCardLayout(
        profileOrder: String,
        settingsOrder: String,
        featureOrder: String,
        profileHidden: String,
        settingsHidden: String
    ) {
        prefs.edit()
            .putString("userProfileCardOrder", profileOrder)
            .putString("userSettingsCardOrder", settingsOrder)
            .putString("userFeatureCardOrder", featureOrder)
            .putString("userProfileHiddenCards", profileHidden)
            .putString("userSettingsHiddenCards", settingsHidden)
            .apply()
    }

    internal fun homeDeviceLayoutJson(owner: String): String =
        prefs.getString("homeDeviceLayout_$owner", "").orEmpty()

    internal fun saveHomeDeviceLayoutJson(owner: String, value: String) {
        prefs.edit().putString("homeDeviceLayout_$owner", value).apply()
    }

    // ── 自定义背景：两套独立配置（scope = home / shower），与深浅模式完全无关 ──
    fun bgGetBool(scope: String, name: String, def: Boolean) = prefs.getBoolean("bg_${scope}_$name", def)
    fun bgPutBool(scope: String, name: String, v: Boolean) = prefs.edit().putBoolean("bg_${scope}_$name", v).apply()
    fun bgGetFloat(scope: String, name: String, def: Float) = prefs.getFloat("bg_${scope}_$name", def)
    fun bgPutFloat(scope: String, name: String, v: Float) = prefs.edit().putFloat("bg_${scope}_$name", v).apply()
    fun bgGetInt(scope: String, name: String, def: Int) = prefs.getInt("bg_${scope}_$name", def)
    fun bgPutInt(scope: String, name: String, v: Int) = prefs.edit().putInt("bg_${scope}_$name", v).apply()

    internal fun clearBackgroundOptions() {
        prefs.edit().apply {
            remove("backgroundScope")
            for (scope in listOf(BackgroundManager.SCOPE_HOME, BackgroundManager.SCOPE_SHOWER)) {
                for (name in listOf("enabled", "opacity", "blur", "brightness", "themeColor")) {
                    remove("bg_${scope}_$name")
                }
            }
        }.apply()
    }

    // ── Active orders list ──
    //
    // ⚠️ 这三个都加了 [@Synchronized]：活跃订单会被 UI、前台服务、桌面小组件
    // 三处的后台协程同时读写，而调用方普遍是「读出来 → 改 → 写回去」的模式。
    // 没有锁时，A 加设备 1、B 加设备 2，两者基于同一份旧列表各自写回，
    // 后写的会整份覆盖先写的——直接丢一条订单。
    //
    // 这只是**缓解**，不是完整解：锁的粒度是单次 get / 单次 save，
    // 「读-改-写」这三步作为一个整体仍然不是原子的。真正的解法是
    // 收口成一个 `ActiveOrderRepository`，用 `Mutex` 串行化并提供
    // `update { old -> new }` 形式的原子操作。在那之前，加锁能消掉
    // 最常见的一类竞态，而且成本只有几个注解。
    @Synchronized
    fun getActiveOrders(): MutableList<ActiveOrder> {
        val json = prefs.getString("activeOrders", "[]") ?: "[]"
        return try {
            val array = JsonParser().parse(json).asJsonArray
            val result = mutableListOf<ActiveOrder>()
            for (item in array) {
                result.add(gson.fromJson(item, ActiveOrder::class.java))
            }
            result
        } catch (_: Exception) { mutableListOf() }
    }

    @Synchronized
    fun saveActiveOrders(orders: List<ActiveOrder>) {
        prefs.edit().putString("activeOrders", gson.toJson(orders)).apply()
    }

    @Synchronized
    fun clearActiveOrders() = prefs.edit().remove("activeOrders").apply()

    /**
     * 蓝牙会话（JSON 字符串）。**小组件服务与 App 共用**——蓝牙关阀/结算要靠会话里的
     * mac / randomNumber / protocolType，而小组件是另一个进程入口，读不到 ViewModel 内存。
     */
    var bleSessionJson: String get() = prefs.getString("bleSessionJson", "") ?: ""
        set(v) = prefs.edit().putString("bleSessionJson", v).apply()

    private fun pendingBleOpenKey(owner: String, sn: String) = "pendingBleOpen_${owner}_$sn"

    @Synchronized internal fun pendingBleOpen(owner: String, sn: String): PendingBleOpen? =
        prefs.getString(pendingBleOpenKey(owner, sn), null)?.let {
            gson.fromJson(it, PendingBleOpen::class.java)
        }

    @Synchronized internal fun savePendingBleOpen(item: PendingBleOpen): Boolean {
        val owner = item.session.authOwner ?: return false
        return prefs.edit().putString(pendingBleOpenKey(owner, item.session.snCode), gson.toJson(item)).commit()
    }

    @Synchronized internal fun clearPendingBleOpen(item: PendingBleOpen) {
        val owner = item.session.authOwner ?: return
        if (pendingBleOpen(owner, item.session.snCode) == item) {
            prefs.edit().remove(pendingBleOpenKey(owner, item.session.snCode)).apply()
        }
    }

    /**
     * 通知里「结束使用」按钮的 `PendingIntent` requestCode（按 snCode **稳定分配**）。
     *
     * ⚠️ 不能用 `snCode.hashCode()`：两台设备的哈希一旦碰撞，它们的按钮会共享同一个
     * PendingIntent，**点 A 的按钮可能停了 B 的设备**。这里按 snCode 递增分配并存进
     * Prefs —— 既保证不同设备不撞，又保证重启后数值不变（否则旧通知的按钮会失效）。
     */
    @Synchronized
    fun notifyRequestCode(snCode: String): Int {
        val key = "notifyReqCode_$snCode"
        val existing = prefs.getInt(key, -1)
        if (existing > 0) return existing
        val next = prefs.getInt("notifyReqCodeNext", 7101)
        prefs.edit().putInt(key, next).putInt("notifyReqCodeNext", next + 1).apply()
        return next
    }

    @Synchronized
    fun getPendingSettlements(): MutableList<PendingSettlement> {
        val json = prefs.getString("pendingSettlements", "[]") ?: "[]"
        return try {
            JsonParser().parse(json).asJsonArray.mapTo(mutableListOf()) {
                gson.fromJson(it, PendingSettlement::class.java)
            }
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun savePendingSettlements(items: List<PendingSettlement>) {
        prefs.edit().putString("pendingSettlements", gson.toJson(items)).apply()
    }

    @Synchronized
    fun recordPendingSettlement(item: PendingSettlement) {
        val items = getPendingSettlements().filterNot { it.snCode == item.snCode } + item
        savePendingSettlements(items)
    }

    @Synchronized
    fun clearPendingSettlement(snCode: String) {
        savePendingSettlements(getPendingSettlements().filterNot { it.snCode == snCode })
    }

    fun getCachedBills(accountKey: String): List<BillItem> =
        BillHistoryCache.decode(prefs.getString(BillHistoryCache.keyFor(accountKey), "") ?: "")

    fun saveCachedBills(accountKey: String, bills: List<BillItem>) {
        prefs.edit().putString(BillHistoryCache.keyFor(accountKey), BillHistoryCache.encode(bills)).apply()
    }

    var themeMode: String
        get() = prefs.getString("themeMode", "LIGHT") ?: "LIGHT"
        set(value) = prefs.edit().putString("themeMode", value).apply()

    /**
     * 下载更新包时是否走国内镜像（Gitee）。
     *
     * 默认开。大陆实测 GitHub 的 Release 附件约 100 KB/s，Gitee 约 2 MB/s，差近 20 倍。
     * 但 Gitee 那边的仓库不如 GitHub 稳（审核、限流都可能让地址失效），
     * 所以留个开关，镜像下不动时用户能切回 GitHub。
     */
    var useMirrorDownload: Boolean get() = prefs.getBoolean("useMirrorDownload", true)
        set(v) = prefs.edit().putBoolean("useMirrorDownload", v).apply()

    // ── 通知开关（「我的」页面的通知卡片）──
    // 三个独立开关。关掉「使用中通知」只是不挂那条常驻通知，
    // 后台监控照常跑——自动关停和结束通知不受影响。

    /**
     * 通知总开关。
     *
     * 关掉后**一条通知都不发**，包括前台服务那条必须挂的——
     * 服务会先挂上再立刻摘掉（Android 不允许前台服务没有通知）。
     * 代价是服务降级成普通后台服务，更容易被系统回收。
     */
    var notifyEnabled: Boolean get() = prefs.getBoolean("notifyEnabled", true)
        set(v) = prefs.edit().putBoolean("notifyEnabled", v).apply()

    /** 用水期间在通知栏常驻一条，显示已用时间 */
    var notifyInUse: Boolean get() = prefs.getBoolean("notifyInUse", true)
        set(v) = prefs.edit().putBoolean("notifyInUse", v).apply()

    /** 用水结束时通知（手动停止） */
    var notifyFinished: Boolean get() = prefs.getBoolean("notifyFinished", true)
        set(v) = prefs.edit().putBoolean("notifyFinished", v).apply()

    /** 设备超时自动关停时通知 */
    var notifyAutoClose: Boolean get() = prefs.getBoolean("notifyAutoClose", true)
        set(v) = prefs.edit().putBoolean("notifyAutoClose", v).apply()

    /**
     * 「横幅提醒」——开阀失败、设备被占用、超时自动关停要从屏幕顶上弹出来。
     *
     * 靠**两条渠道二选一**实现（HIGH / DEFAULT），而不是改渠道优先级：
     * 系统禁止 App 修改已存在渠道的 importance，改不动。见 `Notifier.alertChannel`。
     */
    var notifyAlert: Boolean get() = prefs.getBoolean("notifyAlert", true)
        set(v) = prefs.edit().putBoolean("notifyAlert", v).apply()

    internal val hasLegacyNotificationRestrictions: Boolean
        get() = !notifyInUse || !notifyFinished || !notifyAutoClose || !notifyAlert

    /** Only after the user chooses to restore app-level options. System channels stay untouched. */
    internal fun restoreLegacyNotificationOptions() {
        prefs.edit().remove("notifyInUse").remove("notifyFinished")
            .remove("notifyAutoClose").remove("notifyAlert").apply()
    }

    private const val LEGACY_AUTO_DEDUCT_OWNER = "autoDeductOwner"
    private const val AUTO_DEDUCT_OWNERS = "autoDeductOwnersJson"
    private const val AUTO_DEDUCT_CONFIGURED = "autoDeductConfigured"
    private const val LEGACY_AUTO_DEDUCT_ORDER = "lastAutoDeductOrder"
    private const val AUTO_DEDUCT_ORDERS = "autoDeductOrdersJson"
    private const val AUTO_DEDUCT_ATTEMPTED_DATES = "autoDeductAttemptedDatesJson"

    private data class OwnerAttemptedDates(
        val owner: String,
        val dates: List<String>
    )

    @Synchronized private fun readAutoDeductOwners(): Set<String> {
        val current = prefs.getString(AUTO_DEDUCT_OWNERS, null)?.let { raw ->
            runCatching { gson.fromJson(raw, Array<String>::class.java)?.filter { it.isNotBlank() }?.toSet() }.getOrNull()
        }
        if (current != null) return current
        val legacy = prefs.getString(LEGACY_AUTO_DEDUCT_OWNER, "").orEmpty()
        return if (legacy.isNotBlank()) setOf(legacy) else emptySet()
    }

    @Synchronized internal fun isAutoDeductConfigured(): Boolean =
        prefs.getBoolean(AUTO_DEDUCT_CONFIGURED, false) ||
            prefs.contains(AUTO_DEDUCT_OWNERS) ||
            prefs.contains(LEGACY_AUTO_DEDUCT_OWNER)

    /**
     * 兼容已安装「自动代扣」插件但尚未写入过开关记录的场景（例如从旧测试包覆盖升级）：
     * 首次为当前登录账号开启一次并落盘 configured 标记，此后用户手动关闭或切换其他账号均严格按账号记录生效。
     */
    @Synchronized internal fun ensureInstalledAutoDeductInitialized(owner: String) {
        if (owner.isBlank()) return
        if (!com.hualala.linyu.data.InstalledPlugins.isInstalled(com.hualala.linyu.data.InstalledPlugins.AUTO_DEDUCT)) return
        if (isAutoDeductConfigured()) return
        setAutoDeductEnabled(owner, true)
    }

    @Synchronized internal fun isAutoDeductEnabled(owner: String): Boolean =
        owner.isNotBlank() && owner in readAutoDeductOwners()

    @Synchronized internal fun setAutoDeductEnabled(owner: String, enabled: Boolean) {
        if (owner.isBlank()) return
        val updated = readAutoDeductOwners().let { if (enabled) it + owner else it - owner }
        val editor = prefs.edit()
            .remove(LEGACY_AUTO_DEDUCT_OWNER)
            .putBoolean(AUTO_DEDUCT_CONFIGURED, true)
        if (updated.isEmpty()) editor.remove(AUTO_DEDUCT_OWNERS)
        else editor.putString(AUTO_DEDUCT_OWNERS, gson.toJson(updated.toTypedArray()))
        editor.apply()
    }

    @Synchronized internal fun clearAutoDeductConsent() {
        prefs.edit()
            .remove(LEGACY_AUTO_DEDUCT_OWNER)
            .remove(AUTO_DEDUCT_OWNERS)
            .remove(AUTO_DEDUCT_CONFIGURED)
            .apply()
    }

    @Synchronized private fun readAutoDeductOrders(): Map<String, AutoDeductOrder> {
        prefs.getString(AUTO_DEDUCT_ORDERS, null)?.let { raw ->
            runCatching {
                gson.fromJson(raw, Array<AutoDeductOrder>::class.java)
                    ?.filter { it.owner.isNotBlank() }
                    ?.associateBy { it.owner }
            }.getOrNull()?.let { return it }
        }
        val legacy = prefs.getString(LEGACY_AUTO_DEDUCT_ORDER, null)?.let { raw ->
            runCatching { gson.fromJson(raw, AutoDeductOrder::class.java) }.getOrNull()
        }?.takeIf { it.owner.isNotBlank() }
        return if (legacy != null) mapOf(legacy.owner to legacy) else emptyMap()
    }

    @Synchronized internal fun lastAutoDeductOrder(owner: String = com.hualala.linyu.api.NetworkModule.session().owner): AutoDeductOrder? {
        val all = readAutoDeductOrders()
        return if (owner.isNotBlank()) all[owner] else all.values.singleOrNull()
    }

    @Synchronized internal fun rememberAutoDeductOrder(owner: String, orderNo: String) {
        if (owner.isBlank()) return
        val all = readAutoDeductOrders()
        val previous = all[owner]
        if (previous != null && previous.orderNo == orderNo) return
        val updated = all + (owner to AutoDeductOrder(owner, orderNo))
        prefs.edit()
            .remove(LEGACY_AUTO_DEDUCT_ORDER)
            .putString(AUTO_DEDUCT_ORDERS, gson.toJson(updated.values.toTypedArray()))
            .apply()
    }

    @Synchronized internal fun claimAutoDeductOrder(order: AutoDeductOrder): Boolean {
        val all = readAutoDeductOrders()
        if (all[order.owner] != order || order.attempted || !isAutoDeductEnabled(order.owner)) return false
        val updated = all + (order.owner to order.copy(attempted = true))
        // 先同步落盘这次尝试（由调用方放在 IO 调度器执行），进程退出或扣款回执丢失后也不会自动再扣一遍。
        return prefs.edit()
            .remove(LEGACY_AUTO_DEDUCT_ORDER)
            .putString(AUTO_DEDUCT_ORDERS, gson.toJson(updated.values.toTypedArray()))
            .commit()
    }

    @Synchronized internal fun clearAutoDeductOrder(owner: String, orderNo: String) {
        if (owner.isBlank()) return
        val all = readAutoDeductOrders()
        val existing = all[owner] ?: return
        if (existing.orderNo != orderNo) return
        val updated = all - owner
        val editor = prefs.edit().remove(LEGACY_AUTO_DEDUCT_ORDER)
        if (updated.isEmpty()) editor.remove(AUTO_DEDUCT_ORDERS)
        else editor.putString(AUTO_DEDUCT_ORDERS, gson.toJson(updated.values.toTypedArray()))
        editor.apply()
    }

    @Synchronized internal fun clearAllAutoDeductOrders(owner: String) {
        if (owner.isBlank()) return
        val all = readAutoDeductOrders()
        if (owner !in all) return
        val updated = all - owner
        val editor = prefs.edit().remove(LEGACY_AUTO_DEDUCT_ORDER)
        if (updated.isEmpty()) editor.remove(AUTO_DEDUCT_ORDERS)
        else editor.putString(AUTO_DEDUCT_ORDERS, gson.toJson(updated.values.toTypedArray()))
        editor.apply()
    }

    @Synchronized private fun readAttemptedAutoDeductMap(): Map<String, Set<String>> {
        val raw = prefs.getString(AUTO_DEDUCT_ATTEMPTED_DATES, null) ?: return emptyMap()
        return runCatching {
            gson.fromJson(raw, Array<OwnerAttemptedDates>::class.java)
                ?.filter { it.owner.isNotBlank() }
                ?.associate { it.owner to it.dates.map(String::trim).filter(String::isNotEmpty).toSet() }
                ?.filterValues { it.isNotEmpty() }
        }.getOrNull() ?: emptyMap()
    }

    private fun serializeAttemptedMap(map: Map<String, Set<String>>): String =
        gson.toJson(map.entries.filter { it.key.isNotBlank() && it.value.isNotEmpty() }
            .map { OwnerAttemptedDates(it.key, it.value.sorted()) }
            .toTypedArray())

    @Synchronized internal fun attemptedAutoDeductDates(owner: String): Set<String> =
        if (owner.isBlank()) emptySet() else readAttemptedAutoDeductMap()[owner].orEmpty()

    @Synchronized internal fun claimAutoDeductDate(owner: String, consumeDate: String): Boolean {
        val normalized = consumeDate.trim()
        if (owner.isBlank() || normalized.isEmpty() || !isAutoDeductEnabled(owner)) return false
        val map = readAttemptedAutoDeductMap()
        val current = map[owner].orEmpty()
        if (normalized in current) return false
        val updated = map + (owner to (current + normalized))
        // 发代扣请求前先同步落盘，断网超时或进程退出后绝不自动二次扣款。
        return prefs.edit()
            .putString(AUTO_DEDUCT_ATTEMPTED_DATES, serializeAttemptedMap(updated))
            .commit()
    }

    @Synchronized internal fun unclaimAutoDeductDate(owner: String, consumeDate: String) {
        val normalized = consumeDate.trim()
        if (owner.isBlank() || normalized.isEmpty()) return
        val map = readAttemptedAutoDeductMap()
        val current = map[owner] ?: return
        if (normalized !in current) return
        val nextSet = current - normalized
        val updated = if (nextSet.isEmpty()) map - owner else map + (owner to nextSet)
        val editor = prefs.edit()
        if (updated.isEmpty()) editor.remove(AUTO_DEDUCT_ATTEMPTED_DATES)
        else editor.putString(AUTO_DEDUCT_ATTEMPTED_DATES, serializeAttemptedMap(updated))
        editor.commit()
    }

    @Synchronized internal fun retainAttemptedAutoDeductDates(owner: String, stillUnpaidDates: Set<String>) {
        if (owner.isBlank()) return
        val map = readAttemptedAutoDeductMap()
        val current = map[owner] ?: return
        val normalizedUnpaid = stillUnpaidDates.map(String::trim).toSet()
        val retained = current.intersect(normalizedUnpaid)
        if (retained == current) return
        val updated = if (retained.isEmpty()) map - owner else map + (owner to retained)
        val editor = prefs.edit()
        if (updated.isEmpty()) editor.remove(AUTO_DEDUCT_ATTEMPTED_DATES)
        else editor.putString(AUTO_DEDUCT_ATTEMPTED_DATES, serializeAttemptedMap(updated))
        editor.apply()
    }

    @Synchronized internal fun clearSettledAutoDeductByDate(owner: String, consumeDate: String) {
        if (owner.isBlank() || consumeDate.isBlank()) return
        unclaimAutoDeductDate(owner, consumeDate)
    }

    /** 仅在使用页前台显示期间保持屏幕常亮，默认关闭。 */
    var keepScreenOnDuringUse: Boolean get() = prefs.getBoolean("keepScreenOnDuringUse", false)
        set(v) = prefs.edit().putBoolean("keepScreenOnDuringUse", v).apply()

    /**
     * 「消费趋势」卡片（钱包页那张统计图）是否显示。
     *
     * 开关放在「设置 → 消费趋势」卡片里，控制 [com.hualala.linyu.ui.SpendingTrendCard]
     * 在钱包页的显隐。默认开启，跟历史行为保持一致。
     */
    var trendEnabled: Boolean get() = prefs.getBoolean("trendEnabled", true)
        set(v) = prefs.edit().putBoolean("trendEnabled", v).apply()

    /**
     * 消费趋势卡片的**视图状态**（跨会话保留）。
     *
     * ⚠️ 这三个原来用 `remember` 存在 Composable 里，退出「我的」页再进来就复位成
     * 「7 天 / 折线 / 折叠」——用户每次都要重新点一遍。存进 Prefs 就能记住上次的选择。
     */
    var trendRange: String get() = prefs.getString("trendRange", "LAST_7_DAYS") ?: "LAST_7_DAYS"
        set(v) = prefs.edit().putString("trendRange", v).apply()

    var trendChartType: String get() = prefs.getString("trendChartType", "LINE") ?: "LINE"
        set(v) = prefs.edit().putString("trendChartType", v).apply()

    var trendCollapsed: Boolean get() = prefs.getBoolean("trendCollapsed", true)
        set(v) = prefs.edit().putBoolean("trendCollapsed", v).apply()

    /**
     * 背景装扮页上次在看的范围（`home` / `shower`）。
     * 同样是「退出重进就复位」的浏览偏好，存起来省得每次重新点。
     */
    var backgroundScope: String get() = prefs.getString("backgroundScope", "home") ?: "home"
        set(v) = prefs.edit().putString("backgroundScope", v).apply()

    /**
     * 「占用中」标记的有效期。
     *
     * 3 分钟是用户定的。**这不是推导出来的数**——理论上界应该是设备的自动关停窗口
     * （对方不可能用超过那个时长），但那个值是从服务端读的 `autoDisConTime`，
     * 代码里没有兜底、也没有实测样本，所以只能按经验取。
     *
     * 取值理由：徽章**不禁用按钮**（占用中仍然点得动，服务端才是最终裁判），
     * 所以「设短」只是标签早消失一会儿，用户点一下就知道了；
     * 而「设长」会让人看到「占用中」干脆不去点——那个代价更大。**宁可短。**
     */
    private const val OCCUPIED_TTL_MS = 3 * 60 * 1000L

    /**
     * 已知「被他人占用」的设备 snCode；空串表示当前没有。
     *
     * 小组件上点开始、发现设备正被别人用着时写入，徽章随之变成「占用中」。
     *
     * ⚠️ 小组件渲染是纯本地同步的，发不了网络请求，所以它**没法自己知道
     * 设备什么时候空出来**。以前只靠「用户下次点」这个时机刷新，导致
     * 用户从此不再点小组件的话，桌面会**永远**挂着「占用中」。现在有两条出路：
     *
     * 1. App 侧查到设备空了会调 [clearOccupied]（见 `MainViewModel.refreshDeviceStatus`）
     * 2. 兜底：超过 [OCCUPIED_TTL_MS] 自动失效（见 [occupiedFor]）
     */
    var occupiedSnCode: String get() = prefs.getString("occupiedSnCode", "") ?: ""
        set(v) = prefs.edit()
            .putString("occupiedSnCode", v)
            .putLong("occupiedAtMs", System.currentTimeMillis())
            .apply()

    /**
     * 这台设备**现在**是不是还该显示「占用中」。
     *
     * 除了 snCode 对得上，还要求标记没过期——过期时**顺手把陈旧标记清掉并记一条日志**
     * （只记一次，因为清完再进来 snCode 就是空串了）。
     * 那条日志是给以后调这个 3 分钟用的：真实数据比再猜一轮靠谱。
     */
    fun occupiedFor(snCode: String): Boolean {
        if (snCode.isEmpty()) return false
        if (prefs.getString("occupiedSnCode", "") != snCode) return false
        val at = prefs.getLong("occupiedAtMs", 0L)
        if (at > 0L && System.currentTimeMillis() - at <= OCCUPIED_TTL_MS) return true
        clearOccupied()
        AppLogger.i("「占用中」标记超过 ${OCCUPIED_TTL_MS / 60000} 分钟，自动失效")
        return false
    }

    /** 清掉「占用中」标记。App 查到设备已空闲、或小组件开阀成功时调用 */
    fun clearOccupied() {
        if (prefs.getString("occupiedSnCode", "")!!.isEmpty()) return
        prefs.edit().remove("occupiedSnCode").remove("occupiedAtMs").apply()
    }

    // ── 小组件开阀「结果未知」记录 ──
    //
    // downRate 一旦发出、确认却没跑完（慢网 / 进程被杀），本地必须留一条
    // 「这台设备可能已经开了一单」的持久记录，卡片显示「点此刷新」走对账，
    // 而不是回到空闲让用户再点一次重复下单。以前这条记录只存在内存 map 里，
    // 广播超时进程被回收就丢了——恰好是最需要它的场景。
    //
    // 写入时机在 downRate 发出**之前**（write-ahead），且用 commit() 同步落盘：
    // 进程在请求飞行途中被杀，记录也已经在盘上了。明确结果
    // （Opened / Resumed / Failed / InUseByOthers）回来后由调用方清除。

    private fun widgetOpenRecoveryKey(snCode: String, owner: String) =
        "widgetOpenRecovery.$owner.$snCode"

    /** 同步落盘一条开阀尝试记录；返回是否写成功。 */
    fun saveWidgetOpenRecovery(snCode: String, owner: String, attemptedAtMs: Long): Boolean {
        if (snCode.isBlank() || owner.isBlank() || attemptedAtMs <= 0L) return false
        return prefs.edit()
            .putLong(widgetOpenRecoveryKey(snCode, owner), attemptedAtMs)
            .commit()
    }

    /** 这台设备在这个账户下未对账的开阀尝试时间；没有返回 0。 */
    fun widgetOpenRecoveryAt(snCode: String, owner: String): Long {
        if (snCode.isBlank() || owner.isBlank()) return 0L
        return prefs.getLong(widgetOpenRecoveryKey(snCode, owner), 0L)
    }

    fun clearWidgetOpenRecovery(snCode: String, owner: String) {
        if (snCode.isBlank() || owner.isBlank()) return
        prefs.edit().remove(widgetOpenRecoveryKey(snCode, owner)).apply()
    }

    internal fun manualBalance(): ManualBalance? {
        val account = NetworkModule.session()
        if (account.loginCode.isBlank()) return null
        val key = ManualBalance.key(account.owner) ?: return null
        return prefs.getString(key, null)?.let(ManualBalance::decode)
    }

    internal fun saveManualBalance(account: ProjectAuthContext, value: String): Boolean {
        if (account.loginCode.isBlank() || NetworkModule.session() != account) return false
        val key = ManualBalance.key(account.owner) ?: return false
        val record = if (value.isBlank()) null else ManualBalance.create(value, System.currentTimeMillis()) ?: return false
        val editor = prefs.edit().remove("manualBalance").remove("manualBalanceTime")
        if (record == null) editor.remove(key) else editor.putString(key, record.encode())
        editor.apply()
        return true
    }

    /**
     * 上次使用设备的预扣金额。
     * 小组件开阀时拿不到 DeviceInfo（它只有 snCode），而预扣金额只存在于设备信息里，
     * 所以单独存一份——否则小组件开阀后卡片上的预扣永远是 ¥0.00。
     */
    var lastDeviceWithholdMoney: Float get() = prefs.getFloat("lastDeviceWithholdMoney", 0f)
        set(v) = prefs.edit().putFloat("lastDeviceWithholdMoney", v).apply()

    /** 上次使用设备的类型名（热水器 / 洗手台 / 饮水机），小组件副标题用 */
    var lastDeviceTypeName: String get() = prefs.getString("lastDeviceTypeName", "") ?: ""
        set(v) = prefs.edit().putString("lastDeviceTypeName", v).apply()

    // ── 小组件离线快照 ──
    // 小组件自己扫不了蓝牙、拉不了账单，所以由 App 在干活时把结果存下来，
    // 小组件的「附近设备 / 账单」两页读这里，并显示同步时间避免被当成实时数据。

    var widgetNearbyJson: String get() = prefs.getString("widgetNearbyJson", "") ?: ""
        set(v) = prefs.edit().putString("widgetNearbyJson", v).apply()

    var widgetNearbyTime: Long get() = prefs.getLong("widgetNearbyTime", 0L)
        set(v) = prefs.edit().putLong("widgetNearbyTime", v).apply()

    var widgetBillJson: String get() = prefs.getString("widgetBillJson", "") ?: ""
        set(v) = prefs.edit().putString("widgetBillJson", v).apply()

    var widgetBillTime: Long get() = prefs.getLong("widgetBillTime", 0L)
        set(v) = prefs.edit().putLong("widgetBillTime", v).apply()

    // 2x4 小组件的当前 tab（每个 widget id 各一份，用 "tab_<id>" 作 key）
    fun widgetTab(id: Int): Int = prefs.getInt("widgetTab_$id", 0)
    fun setWidgetTab(id: Int, tab: Int) { prefs.edit().putInt("widgetTab_$id", tab).apply() }

    /** 该 widget 是否还在桌面上；被删掉时清掉它的 tab 记录 */
    fun clearWidgetTab(id: Int) { prefs.edit().remove("widgetTab_$id").apply() }

    // ── 上次消费 ──
    // 持久化下来给桌面小组件显示用：小组件不能为了一个数字去轮询账单接口，
    // 所以由 App（结算成功、或拉到账单列表时）写入，小组件只读。

    /** 上次消费时间戳（毫秒），0 表示还没有记录 */
    var lastConsumeTime: Long get() = prefs.getLong("lastConsumeTime", 0L); set(v) = prefs.edit().putLong("lastConsumeTime", v).apply()

    /**
     * 某台设备的「上次消费」金额，0 表示还没有记录。
     *
     * 原先只有一个全局值，结果在小组件上用「选用」换到另一台设备之后，
     * 卡片会顶着新设备的名字显示上一台的消费金额。改成按 snCode 分开存，
     * key 是「前缀 + snCode」，和 startedAt_ / autoDiscon_ 同一个套路。
     */
    fun lastConsumeFor(snCode: String): Float =
        if (snCode.isEmpty()) 0f else prefs.getFloat("consume_$snCode", 0f)

    fun lastConsumeTimeFor(snCode: String): Long = prefs.getLong("consumeTime_$snCode", 0L)

    /** 与 iOS 一样，旧账单不能覆盖刚完成的结算；零消费保留原值。 */
    @Synchronized
    fun recordConsume(snCode: String, amount: Double, atMs: Long = System.currentTimeMillis()) {
        if (snCode.isEmpty() || !ConsumptionCachePolicy.shouldUpdate(amount, atMs, lastConsumeTimeFor(snCode))) return
        prefs.edit()
            .putFloat("consume_$snCode", amount.toFloat())
            .putLong("consumeTime_$snCode", atMs)
            .putLong("lastConsumeTime", maxOf(lastConsumeTime, atMs))
            .apply()
    }

    // 退出后保留当日额度，重新登录不能重新获得已耗尽的次数；不同账户不会共享额度。
    fun useCodeOwner(): String = if (accountId.isBlank() || projectId.isBlank()) "" else "$projectId:$accountId"

    fun useCodeQuota(owner: String = useCodeOwner()): UseCodeQuota? = runCatching {
        if (owner.isEmpty()) null else gson.fromJson(prefs.getString("useCodeQuota_$owner", ""), UseCodeQuota::class.java)
    }.getOrNull()

    fun saveUseCodeQuota(owner: String, quota: UseCodeQuota) {
        if (owner.isNotEmpty()) prefs.edit().putString("useCodeQuota_$owner", gson.toJson(quota)).apply()
    }

    // ── Per-device timer ──
    fun getStartedAt(snCode: String): Long = prefs.getLong("startedAt_$snCode", 0L)
    fun setStartedAt(snCode: String, v: Long) = prefs.edit().putLong("startedAt_$snCode", v).apply()

    // ── 自动关停倒计时（以毫秒时间戳持久化，App 重启后可恢复） ──
    private fun autoDisconKey(snCode: String) = "autoDiscon_$snCode"

    /** 剩余秒数，依据持久化的截止时间戳计算；无记录返回 0 */
    fun getAutoDisconRemain(snCode: String): Int {
        val deadline = prefs.getLong(autoDisconKey(snCode), 0L)
        if (deadline <= 0L) return 0
        val remain = ((deadline - System.currentTimeMillis()) / 1000).toInt()
        return if (remain > 0) remain else 0
    }

    /** 设置剩余秒数，转换为截止时间戳保存 */
    fun setAutoDisconRemain(snCode: String, seconds: Int) {
        if (seconds <= 0) {
            prefs.edit().remove(autoDisconKey(snCode)).apply()
        } else {
            prefs.edit().putLong(autoDisconKey(snCode), System.currentTimeMillis() + seconds * 1000L).apply()
        }
    }

    fun clearAutoDiscon(snCode: String) = prefs.edit().remove(autoDisconKey(snCode)).apply()
}

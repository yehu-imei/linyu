package com.hualala.linyu.utils

import android.content.Context
import org.eclipse.paho.android.service.MqttAndroidClient
import org.eclipse.paho.client.mqttv3.*

/**
 * MQTT 连接管理（下发率/关阀指令/用水数据三条 topic）。
 *
 * ## 状态机与代次令牌
 *
 * Paho 的 connect 是异步的，回调可能在 disconnect 之后才迟到。以前这里
 * 没有 connecting 状态也没有代次：disconnect 后迟到的 onSuccess 照样把
 * isConnected 置 true 并订阅旧账号的 topic（连接「复活」）；连接中重复
 * connect 还会新建客户端覆盖字段，旧客户端没人 disconnect/close 就泄漏了。
 *
 * 现在每次 connect/disconnect 都递增 [generation]，回调先比对自己那一代
 * 是否还是当前代、客户端是否还是当前客户端，不是就只收尾自己、绝不改
 * 状态/订阅/通知上层。disconnect 与换号重连都会 close 并置空旧客户端。
 */
class MqttManager(
    private val context: Context,
    private val onMessageReceived: (String) -> Unit,
    private val onConnected: (() -> Unit)? = null
) {
    private val lock = Any()
    private val serverUri = "tcp://47.107.37.60:1883"

    private var mqttClient: MqttAndroidClient? = null
    private var generation = 0L
    private var connecting = false
    private var isConnected = false
    private var activePhone: String? = null

    val connected: Boolean get() = synchronized(lock) { isConnected }

    fun connect(phone: String) {
        val gen: Long
        val staleClient: MqttAndroidClient?
        synchronized(lock) {
            if (activePhone == phone && isConnected) {
                // 已连着这个号：直接通知，不重复建客户端
                gen = -1L
                staleClient = null
            } else if (activePhone == phone && connecting) {
                // 正在连这个号：等那次回调，别再建一个把旧的泄漏掉
                return
            } else {
                gen = ++generation
                connecting = true
                isConnected = false
                activePhone = phone
                staleClient = mqttClient
                mqttClient = null
            }
        }
        if (gen < 0L) {
            onConnected?.invoke()
            return
        }
        // 换号/重连时先收掉旧客户端（在锁外，Paho 的 disconnect 可能阻塞）
        closeQuietly(staleClient)

        // 构造 / setCallback / connect 全纳入 try：以前构造在 try 外、
        // catch 只认 MqttException，运行时异常会让 connecting/activePhone
        // 永久卡住，这个号再也连不上。
        var client: MqttAndroidClient? = null
        try {
            val created = MqttAndroidClient(context, serverUri, MqttClient.generateClientId())
            client = created
            val superseded = synchronized(lock) {
                if (gen != generation) true else {
                    mqttClient = created
                    false
                }
            }
            if (superseded) {
                // 建客户端期间已被 disconnect/新一轮 connect 取代
                closeQuietly(created)
                return
            }

            val options = MqttConnectOptions().apply {
                isAutomaticReconnect = false
                isCleanSession = true
                connectionTimeout = 5
                keepAliveInterval = 10
            }

            // 回调先于 connect 注册，免得连接刚建立就丢 connectionLost/消息
            created.setCallback(object : MqttCallback {
                override fun connectionLost(cause: Throwable?) {
                    synchronized(lock) {
                        if (gen == generation && mqttClient === created) {
                            isConnected = false
                            connecting = false
                        }
                    }
                }

                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    // 旧代次（旧账号 topic）的迟到消息不能喂给当前会话
                    val current = synchronized(lock) {
                        gen == generation && mqttClient === created
                    }
                    if (current) message?.let { onMessageReceived(String(it.payload)) }
                }

                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })

            created.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {
                    val current = synchronized(lock) {
                        if (gen == generation && mqttClient === created) {
                            connecting = false
                            isConnected = true
                            true
                        } else false
                    }
                    if (!current) {
                        // disconnect/换号之后迟到的成功：只收尾自己，
                        // 不订阅、不置状态、不通知上层
                        closeQuietly(created)
                        return
                    }
                    subscribe(created, "app_downRate_$phone")
                    subscribe(created, "app_shutdownOrder_$phone")
                    subscribe(created, "app_uploadData_$phone")
                    // 订阅期间若已被 disconnect/取代，不再通知上层「已连上」
                    if (synchronized(lock) { gen == generation && mqttClient === created }) {
                        onConnected?.invoke()
                    }
                }

                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    val current = synchronized(lock) {
                        if (gen == generation && mqttClient === created) {
                            connecting = false
                            isConnected = false
                            activePhone = null
                            mqttClient = null
                            true
                        } else false
                    }
                    closeQuietly(created)
                    // 迟到的失败不能把新一轮连接的状态清掉，也不能误报「已就绪」
                    if (current) onConnected?.invoke() // still proceed — HTTP polling fallback
                }
            })
        } catch (e: Exception) {
            val current = synchronized(lock) {
                if (gen == generation && mqttClient === client) {
                    connecting = false
                    isConnected = false
                    activePhone = null
                    mqttClient = null
                    true
                } else false
            }
            closeQuietly(client)
            if (current) onConnected?.invoke()
        }
    }

    private fun subscribe(client: MqttAndroidClient, topic: String) {
        try { client.subscribe(topic, 0) } catch (_: MqttException) {}
    }

    fun disconnect() {
        val client: MqttAndroidClient?
        synchronized(lock) {
            // 先递增代次作废所有在途回调，再收客户端
            generation++
            connecting = false
            isConnected = false
            activePhone = null
            client = mqttClient
            mqttClient = null
        }
        closeQuietly(client)
    }

    private fun closeQuietly(client: MqttAndroidClient?) {
        if (client == null) return
        // 连接中/未连接时 Paho 的 disconnect 会抛 MqttException，吞掉继续 close
        try { client.disconnect() } catch (_: Exception) {}
        try { client.close() } catch (_: Exception) {}
    }
}

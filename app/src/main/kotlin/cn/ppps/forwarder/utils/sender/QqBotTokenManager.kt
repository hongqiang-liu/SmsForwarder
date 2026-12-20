package cn.ppps.forwarder.utils.sender

import android.os.Handler
import android.os.Looper
import cn.ppps.forwarder.entity.setting.QqBotSetting
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.SharedPreference
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * QQ 机器人 access_token 按需刷新管理器
 *
 * 官方规则（https://bot.q.qq.com/wiki/develop/api-v2/dev-prepare/access-token.html）：
 * 1. access_token 默认有效期 7200 秒；
 * 2. 有效期内重复获取返回同一个 token，不会刷新有效期；
 * 3. 仅在过期前 60 秒内再次获取才会返回新 token，旧 token 在这 60 秒内仍有效。
 *
 * 因此无需定时刷新，按需获取即可：
 * - 缓存 token 及其过期时间（SharedPreference，进程重启后可复用）；
 * - 当距离过期不足 [REFRESH_BUFFER_MS] 时重新获取（位于官方 60 秒窗口内）；
 * - 同一机器人并发请求合并为一次获取（single-flight）；
 * - 发送接口返回 40011027 时由调用方清除缓存并重试一次。
 */
@Suppress("DEPRECATION")
object QqBotTokenManager {
    private const val TAG = "QqBotTokenManager"
    private const val TOKEN_URL = "https://api.bot.qq.com/app/getAppAccessToken"
    private const val PREF_TOKEN_PREFIX = "qqbot_access_token_"
    private const val PREF_EXPIRE_PREFIX = "qqbot_token_expire_at_"
    private const val REFRESH_BUFFER_MS = 30_000L // 在过期前 30 秒刷新（官方仅在最后 60 秒发放新 token）
    private const val DEFAULT_EXPIRES_IN = 7200L
    private const val HTTP_TIMEOUT_SECONDS = 30L

    private val JSON_MEDIA_TYPE: MediaType = MediaType.parse("application/json; charset=utf-8")!!

    interface TokenCallback {
        fun onSuccess(token: String)
        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    // key: 缓存 key（由 appId + appSecret 摘要生成），value: 正在等待 token 的回调列表
    private val pending = HashMap<String, MutableList<TokenCallback>>()

    /**
     * 获取可用 token，回调保证在主线程执行。
     */
    fun getToken(setting: QqBotSetting, callback: TokenCallback) {
        val key = cacheKey(setting)
        val cached = readCachedToken(key)
        if (!cached.isNullOrEmpty()) {
            mainHandler.post { callback.onSuccess(cached) }
            return
        }

        var needFetch = false
        synchronized(pending) {
            // 双重检查：可能刚刚有其他请求完成刷新
            val cachedNow = readCachedToken(key)
            if (!cachedNow.isNullOrEmpty()) {
                mainHandler.post { callback.onSuccess(cachedNow) }
                return
            }
            val waiting = pending[key]
            if (waiting != null) {
                waiting.add(callback)
            } else {
                pending[key] = mutableListOf(callback)
                needFetch = true
            }
        }
        if (needFetch) {
            fetchToken(setting, key)
        }
    }

    /**
     * 让缓存失效（例如发送接口返回 40011027：AccessToken 无效或过期）
     */
    fun invalidate(setting: QqBotSetting) {
        val key = cacheKey(setting)
        writeCachedToken(key, "", 0L)
    }

    private fun cacheKey(setting: QqBotSetting): String {
        val raw = setting.appId.trim() + ":" + setting.appSecret.trim()
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format("%02x", it.toInt() and 0xff) }
    }

    private fun readCachedToken(key: String): String? {
        var token: String by SharedPreference(PREF_TOKEN_PREFIX + key, "")
        var expireAt: Long by SharedPreference(PREF_EXPIRE_PREFIX + key, 0L)
        if (token.isEmpty() || expireAt <= 0L) {
            return null
        }
        if (System.currentTimeMillis() >= expireAt - REFRESH_BUFFER_MS) {
            return null
        }
        return token
    }

    private fun writeCachedToken(key: String, token: String, expireAt: Long) {
        var storedToken: String by SharedPreference(PREF_TOKEN_PREFIX + key, "")
        var storedExpireAt: Long by SharedPreference(PREF_EXPIRE_PREFIX + key, 0L)
        storedToken = token
        storedExpireAt = expireAt
    }

    private fun fetchToken(setting: QqBotSetting, key: String) {
        val bodyMap = mapOf(
            "appId" to setting.appId.trim(),
            "clientSecret" to setting.appSecret.trim()
        )
        val requestBody = RequestBody.create(JSON_MEDIA_TYPE, Gson().toJson(bodyMap))
        val request = Request.Builder()
            .url(TOKEN_URL)
            .post(requestBody)
            .build()

        // 注意：此处不接入 LoggingInterceptor，避免 clientSecret 被写入转发日志
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e(TAG, "getAppAccessToken onFailure: ${e.message}")
                dispatchError(key, "获取 access_token 失败：${e.message ?: e.javaClass.simpleName}")
            }

            override fun onResponse(call: Call, response: Response) {
                val raw = try {
                    response.body()?.string().orEmpty()
                } catch (e: Exception) {
                    ""
                } finally {
                    response.close()
                }
                Log.i(TAG, "getAppAccessToken httpCode=${response.code()}")

                if (!response.isSuccessful) {
                    dispatchError(key, "获取 access_token 失败：HTTP ${response.code()} ${extractErrorMessage(raw)}")
                    return
                }

                try {
                    val json = JsonParser.parseString(raw).asJsonObject
                    val token = jsonString(json, "access_token")
                    if (token.isEmpty()) {
                        val code = jsonString(json, "code")
                        val message = jsonString(json, "message")
                        dispatchError(key, "获取 access_token 失败：code=$code, message=$message")
                        return
                    }
                    val expiresIn = jsonString(json, "expires_in").toLongOrNull()
                        ?.takeIf { it > 0L } ?: DEFAULT_EXPIRES_IN
                    val expireAt = System.currentTimeMillis() + expiresIn * 1000L
                    writeCachedToken(key, token, expireAt)
                    Log.i(TAG, "access_token 获取成功，有效期 ${expiresIn}s")
                    dispatchSuccess(key, token)
                } catch (e: Exception) {
                    Log.e(TAG, "parse token response error: ${e.message}")
                    dispatchError(key, "解析 access_token 响应失败：${extractErrorMessage(raw)}")
                }
            }
        })
    }

    private fun dispatchSuccess(key: String, token: String) {
        val callbacks = synchronized(pending) { pending.remove(key) } ?: return
        mainHandler.post {
            callbacks.forEach { cb ->
                runCatching { cb.onSuccess(token) }
                    .onFailure { Log.e(TAG, "onSuccess callback error: ${it.message}") }
            }
        }
    }

    private fun dispatchError(key: String, message: String) {
        val callbacks = synchronized(pending) { pending.remove(key) } ?: return
        mainHandler.post {
            callbacks.forEach { cb ->
                runCatching { cb.onError(message) }
                    .onFailure { Log.e(TAG, "onError callback error: ${it.message}") }
            }
        }
    }

    private fun jsonString(json: JsonObject, key: String): String {
        val element = json.get(key) ?: return ""
        if (element.isJsonNull) return ""
        return try {
            element.asString
        } catch (e: Exception) {
            element.toString()
        }
    }

    private fun extractErrorMessage(raw: String): String {
        if (raw.isBlank()) return ""
        return try {
            val json = JsonParser.parseString(raw).asJsonObject
            val code = jsonString(json, "code").ifEmpty { jsonString(json, "err_code") }
            val message = jsonString(json, "message").ifEmpty { jsonString(json, "msg") }
            if (code.isNotEmpty() || message.isNotEmpty()) {
                "code=$code, message=$message"
            } else {
                raw.take(300)
            }
        } catch (e: Exception) {
            raw.take(300)
        }
    }
}

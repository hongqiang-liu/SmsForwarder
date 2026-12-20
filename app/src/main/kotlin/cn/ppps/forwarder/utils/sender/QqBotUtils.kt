package cn.ppps.forwarder.utils.sender

import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import cn.ppps.forwarder.database.entity.Rule
import cn.ppps.forwarder.entity.MsgInfo
import cn.ppps.forwarder.entity.setting.QqBotSetting
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.SendUtils
import cn.ppps.forwarder.utils.SettingUtils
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
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * QQ 机器人（API v2）发送通道
 *
 * 发送接口：
 * - 单聊：POST https://api.bot.qq.com/v2/users/{user_openid}/messages
 * - 群聊：POST https://api.bot.qq.com/v2/groups/{group_openid}/messages
 * 鉴权头：Authorization: QQBot {access_token}
 *
 * 注意：短信转发属于机器人主动消息，需要在 QQ 侧开启“允许主动发消息”
 * （单聊）或“机器人主动在群聊内发言”（群聊），否则返回 40034035 / 40034105。
 */
@Suppress("DEPRECATION")
class QqBotUtils private constructor() {
    companion object {
        private val TAG: String = QqBotUtils::class.java.simpleName
        private const val BASE_URL = "https://api.bot.qq.com"
        private const val TOKEN_INVALID_CODE = "40011027"
        private const val HTTP_TIMEOUT_SECONDS = 30L

        private val JSON_MEDIA_TYPE: MediaType = MediaType.parse("application/json; charset=utf-8")!!
        private val mainHandler = Handler(Looper.getMainLooper())

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        }

        fun sendMsg(
            setting: QqBotSetting,
            msgInfo: MsgInfo,
            rule: Rule? = null,
            senderIndex: Int = 0,
            logId: Long = 0L,
            msgId: Long = 0L
        ) {
            sendMsg(setting, msgInfo, rule, senderIndex, logId, msgId, false)
        }

        private fun sendMsg(
            setting: QqBotSetting,
            msgInfo: MsgInfo,
            rule: Rule? = null,
            senderIndex: Int = 0,
            logId: Long = 0L,
            msgId: Long = 0L,
            retried: Boolean
        ) {
            QqBotTokenManager.getToken(setting, object : QqBotTokenManager.TokenCallback {
                override fun onSuccess(token: String) {
                    sendTextMsg(setting, msgInfo, rule, senderIndex, logId, msgId, token, retried)
                }

                override fun onError(message: String) {
                    SendUtils.updateLogs(logId, 0, message)
                    SendUtils.senderLogic(0, msgInfo, rule, senderIndex, msgId)
                }
            })
        }

        private fun sendTextMsg(
            setting: QqBotSetting,
            msgInfo: MsgInfo,
            rule: Rule?,
            senderIndex: Int,
            logId: Long,
            msgId: Long,
            token: String,
            retried: Boolean
        ) {
            val content: String = if (rule != null) {
                msgInfo.getContentForSend(rule.smsTemplate, rule.regexReplace, rule.title)
            } else {
                msgInfo.getContentForSend(SettingUtils.smsTemplate)
            }

            val title: String = if (!TextUtils.isEmpty(setting.titleTemplate)) {
                if (rule != null) {
                    msgInfo.getTitleForSend(setting.titleTemplate, rule.regexReplace, rule.title)
                } else {
                    msgInfo.getTitleForSend(setting.titleTemplate)
                }
            } else {
                ""
            }
            val text = if (title.isNotBlank()) "$title\n$content" else content

            val targetType = if (setting.targetType == "group") "groups" else "users"
            val encodedTargetId = URLEncoder.encode(setting.targetId.trim(), "UTF-8").replace("+", "%20")
            val requestUrl = "$BASE_URL/v2/$targetType/$encodedTargetId/messages"
            Log.i(TAG, "requestUrl:$requestUrl")

            val bodyMap: MutableMap<String, Any> = mutableMapOf()
            bodyMap["msg_type"] = 0 // 纯文本
            bodyMap["content"] = text
            val requestMsg = Gson().toJson(bodyMap)
            Log.i(TAG, "requestMsg:$requestMsg")

            val request = Request.Builder()
                .url(requestUrl)
                .header("Authorization", "QQBot $token")
                .post(RequestBody.create(JSON_MEDIA_TYPE, requestMsg))
                .build()

            // 注意：此处不接入 LoggingInterceptor，避免 Authorization 中的 token 被写入日志
            httpClient.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Log.e(TAG, "sendMessage onFailure: ${e.message}")
                    deliverFailure(
                        "请求失败：${e.message ?: e.javaClass.simpleName}",
                        msgInfo, rule, senderIndex, logId, msgId
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    val raw = try {
                        response.body()?.string().orEmpty()
                    } catch (e: Exception) {
                        ""
                    } finally {
                        response.close()
                    }
                    val httpCode = response.code()
                    val errCode = parseErrorCode(raw)
                    Log.i(TAG, "sendMessage httpCode=$httpCode errCode=$errCode")

                    when {
                        httpCode in 200..299 && errCode == null -> {
                            deliverSuccess(raw, msgInfo, rule, senderIndex, logId, msgId)
                        }

                        errCode == TOKEN_INVALID_CODE && !retried -> {
                            Log.i(TAG, "access_token 失效（$TOKEN_INVALID_CODE），刷新后重试一次")
                            QqBotTokenManager.invalidate(setting)
                            mainHandler.post {
                                sendMsg(setting, msgInfo, rule, senderIndex, logId, msgId, true)
                            }
                        }

                        else -> {
                            val errMessage = if (raw.isNotBlank()) raw else "HTTP $httpCode"
                            deliverFailure(errMessage, msgInfo, rule, senderIndex, logId, msgId)
                        }
                    }
                }
            })
        }

        private fun deliverSuccess(
            response: String,
            msgInfo: MsgInfo,
            rule: Rule?,
            senderIndex: Int,
            logId: Long,
            msgId: Long
        ) {
            mainHandler.post {
                SendUtils.updateLogs(logId, 2, response)
                SendUtils.senderLogic(2, msgInfo, rule, senderIndex, msgId)
            }
        }

        private fun deliverFailure(
            message: String,
            msgInfo: MsgInfo,
            rule: Rule?,
            senderIndex: Int,
            logId: Long,
            msgId: Long
        ) {
            mainHandler.post {
                SendUtils.updateLogs(logId, 0, message)
                SendUtils.senderLogic(0, msgInfo, rule, senderIndex, msgId)
            }
        }

        /**
         * 解析业务错误码；成功响应返回 null。
         * 兼容响应中的 err_code / code 字段（成功时 code=0 也视为无错误）。
         */
        private fun parseErrorCode(raw: String): String? {
            if (raw.isBlank()) return null
            return try {
                val json = JsonParser.parseString(raw).asJsonObject
                val code = jsonString(json, "err_code").ifEmpty { jsonString(json, "code") }
                if (code.isEmpty() || code == "0") null else code
            } catch (e: Exception) {
                null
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
    }
}

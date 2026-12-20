package cn.ppps.forwarder.entity.setting

import cn.ppps.forwarder.R
import java.io.Serializable

data class QqBotSetting(
    val appId: String = "",
    val appSecret: String = "",
    val targetType: String = "user", // user=单聊(user_openid) group=群聊(group_openid)
    val targetId: String = "",
    val titleTemplate: String = "",
) : Serializable {

    fun getTargetTypeCheckId(): Int {
        return if (targetType == "group") {
            R.id.rb_qq_target_group
        } else {
            R.id.rb_qq_target_user
        }
    }

    data class ImportConfig(
        var appId: String = "",
        var appSecret: String = "",
        var targetType: String? = null,
        var targetId: String = "",
        var titleTemplate: String? = null,
        var name: String? = null,
    )

    companion object {
        private val KEY_REGEX = Regex(
            "(?i)\\b(appId|appSecret|clientSecret|secret|targetId|openid|user_openid|group_openid|targetType|type|scene|titleTemplate|title|name)\\s*="
        )
        private val INLINE_KV_REGEX = Regex("(?i)([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*([^\\s&;,]+)")

        /**
         * 解析快速导入文本，支持：
         *   appId=xxx
         *   appSecret=xxx
         *   targetId=xxx
         * 也支持单行空格/换行符字面量 \n 分隔，以及可选 targetType / titleTemplate / name。
         * 兼容别名：clientSecret/secret、user_openid/group_openid、title 等。
         */
        fun parseImportConfig(text: String): ImportConfig {
            val cfg = ImportConfig()
            val normalized = text
                .replace("\\r\\n", "\n")
                .replace("\\n", "\n")
                .replace("\r\n", "\n")
                .replace('\r', '\n')

            for (rawLine in normalized.split('\n')) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue

                val assignments: List<Pair<String, String>> = if (KEY_REGEX.findAll(line).count() > 1) {
                    INLINE_KV_REGEX.findAll(line).map {
                        it.groupValues[1] to it.groupValues[2]
                    }.toList()
                } else {
                    val idx = line.indexOf('=')
                    if (idx <= 0) emptyList()
                    else listOf(line.substring(0, idx).trim() to line.substring(idx + 1).trim())
                }

                for ((rawKey, rawValue) in assignments) {
                    val value = rawValue.trim().trim('"', '\'')
                    if (value.isEmpty()) continue
                    when (rawKey.lowercase()) {
                        "appid" -> cfg.appId = value
                        "appsecret", "clientsecret", "secret" -> cfg.appSecret = value
                        "targetid", "openid" -> cfg.targetId = value
                        "user_openid" -> {
                            cfg.targetId = value
                            if (cfg.targetType == null) cfg.targetType = "user"
                        }
                        "group_openid" -> {
                            cfg.targetId = value
                            if (cfg.targetType == null) cfg.targetType = "group"
                        }
                        "targettype", "type", "scene" -> cfg.targetType = normalizeTargetType(value)
                        "titletemplate", "title" -> cfg.titleTemplate = value
                        "name" -> cfg.name = value
                    }
                }
            }
            return cfg
        }

        private fun normalizeTargetType(value: String): String? {
            return when (value.trim().lowercase()) {
                "user", "single", "c2c", "friend", "单聊" -> "user"
                "group", "群聊" -> "group"
                else -> null
            }
        }
    }
}

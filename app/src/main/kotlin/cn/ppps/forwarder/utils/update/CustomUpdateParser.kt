package cn.ppps.forwarder.utils.update

import android.os.Build
import cn.ppps.forwarder.utils.SettingUtils
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.xuexiang.xupdate.XUpdate
import com.xuexiang.xupdate.entity.UpdateEntity
import com.xuexiang.xupdate.proxy.impl.AbstractUpdateParser
import com.xuexiang.xupdate.utils.UpdateUtils

/**
 * 解析当前仓库 GitHub Releases API 返回的 JSON，转换为 XUpdate 的 UpdateEntity。
 *
 * 数据来源：https://api.github.com/repos/hongqiang-liu/SmsForwarder/releases
 * - 默认跳过 draft 和 prerelease；开启“预览体验计划”时包含 prerelease
 * - 从 Release 附件中选择与设备 ABI 匹配的 release APK（无匹配时优先 universal）
 * - 从 APK 文件名 SmsF_<versionName>_<versionCode>_<abi>_release.apk 中提取版本号比较；
 *   文件名不符合规则时退化为比较 tag_name 与当前 versionName
 */
@Suppress("unused")
class CustomUpdateParser : AbstractUpdateParser() {

    @Throws(Exception::class)
    override fun parseJson(json: String): UpdateEntity {
        if (json.isBlank()) {
            throw Exception("版本更新返回内容为空")
        }

        val root = JsonParser.parseString(json)
        val releases: List<JsonObject> = when {
            root.isJsonArray -> root.asJsonArray.filter { it.isJsonObject }.map { it.asJsonObject }
            root.isJsonObject -> {
                val obj = root.asJsonObject
                val message = obj.str("message")
                if (message.isNotEmpty() && !obj.has("assets")) {
                    throw Exception("GitHub API 错误：$message")
                }
                listOf(obj)
            }
            else -> emptyList()
        }

        val joinPreview = SettingUtils.joinPreviewProgram
        val selected = releases.firstOrNull { release ->
            if (release.bool("draft")) return@firstOrNull false
            if (!joinPreview && release.bool("prerelease")) return@firstOrNull false
            findApkAsset(release) != null
        } ?: return UpdateEntity().setHasUpdate(false)

        val asset = findApkAsset(selected)!!
        val assetName = asset.str("name")
        val match = APK_NAME_REGEX.find(assetName)
        val releaseVersionCode = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
        val tagName = selected.str("tag_name").ifEmpty { selected.str("name") }
        val versionName = tagName.trim()
            .removePrefix("v")
            .removePrefix("V")
            .ifBlank { match?.groupValues?.getOrNull(1) ?: assetName }

        val context = XUpdate.getContext()
        val currentVersionCode = UpdateUtils.getVersionCode(context)
        val currentVersionName = UpdateUtils.getVersionName(context)
        val hasUpdate = if (releaseVersionCode > 0 && currentVersionCode > 0) {
            releaseVersionCode % 100000 > currentVersionCode % 100000
        } else {
            compareVersionNames(versionName, currentVersionName) > 0
        }

        val content = selected.str("body").ifBlank { selected.str("name") }
        return UpdateEntity()
            .setHasUpdate(hasUpdate)
            .setVersionCode(releaseVersionCode)
            .setVersionName(versionName)
            .setUpdateContent(content)
            .setDownloadUrl(asset.str("browser_download_url"))
            .setSize(asset.str("size").toLongOrNull() ?: 0L)
    }

    private fun findApkAsset(release: JsonObject): JsonObject? {
        val assetsEl: JsonElement = release.get("assets") ?: return null
        if (!assetsEl.isJsonArray) return null
        val apks = assetsEl.asJsonArray
            .filter { it.isJsonObject }
            .map { it.asJsonObject }
            .filter { it.str("name").endsWith(".apk", ignoreCase = true) }
        if (apks.isEmpty()) return null

        // 优先正式 release 包，避免下载到 debug 包
        val releaseApks = apks.filter { it.str("name").contains("release", ignoreCase = true) }
        val pool = if (releaseApks.isNotEmpty()) releaseApks else apks

        val abis: List<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Build.SUPPORTED_ABIS.toList()
        } else {
            @Suppress("DEPRECATION")
            listOf(Build.CPU_ABI, Build.CPU_ABI2).filter { it.isNotBlank() }
        }
        for (abi in abis) {
            pool.firstOrNull { it.str("name").contains("_${abi}_", ignoreCase = true) }?.let { return it }
        }
        pool.firstOrNull { it.str("name").contains("_universal_", ignoreCase = true) }?.let { return it }
        return pool.first()
    }

    private fun compareVersionNames(a: String, b: String): Int {
        val pa = a.split(".").mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }
        val pb = b.split(".").mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }
        val len = maxOf(pa.size, pb.size)
        for (i in 0 until len) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    private fun JsonObject.str(key: String): String {
        val element: JsonElement = get(key) ?: return ""
        if (element.isJsonNull) return ""
        return try {
            element.asString
        } catch (e: Exception) {
            element.toString()
        }
    }

    private fun JsonObject.bool(key: String): Boolean {
        val element: JsonElement = get(key) ?: return false
        if (element.isJsonNull) return false
        return try {
            element.asBoolean
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        private val APK_NAME_REGEX =
            Regex("^SmsF_(.+?)_(\\d+)_([^_]+)_(?:release|debug)\\.apk$", RegexOption.IGNORE_CASE)
    }
}

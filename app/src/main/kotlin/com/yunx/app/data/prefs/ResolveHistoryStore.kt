package com.yunx.app.data.prefs

import android.content.Context
import com.yunx.app.data.network.ShareLinkParser
import com.yunx.app.util.AppStrings
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * 一条「解析历史」：只存用户自己粘进输入框的原始文本、时间与识别出的平台。
 *
 * ★ 不落任何文件列表 / 直链 / 账号信息：历史记录是「找回刚才粘过的东西」，
 *   不是下载档案；把直链存下来既有过期问题，也会把用户看过的内容名留在一个不加密的
 *   SharedPreferences 里。
 */
data class ResolveHistoryEntry(
    val text: String,
    val atMs: Long,
    /** 识别出的平台名（网盘取 ShareLinkParser 的显示名，其它取域名）；识别不出时为空串 */
    val platform: String
)

/**
 * 解析页的历史记录（最近粘贴过的链接）。
 *
 * 单独一个 SharedPreferences 文件，而不是塞进 [SettingsRepository]：
 * 「清空历史」这种操作会整组删键，混进 yunx_settings 容易误伤设置项；
 * 另外历史是高频小写入，与用户手动改设置的节奏完全不同。
 */
object ResolveHistoryStore {

    private const val PREFS = "yunx_resolve_history"
    private const val KEY_ENTRIES = "entries"
    private const val KEY = "text"
    private const val KEY_AT = "at"
    private const val KEY_PLATFORM = "platform"

    /** 最多留 50 条：再多也不会有用户去翻，反而拖慢打开速度 */
    const val LIMIT = 50

    /** 单条上限：防止有人把整篇文章粘进来把 prefs 撑大（只留开头，够认出来是哪条） */
    private const val MAX_TEXT = 2000

    private val urlRegex = Regex("""https?://[^\s]+""")

    /** 读全部历史（新的在前）。存储损坏时返回空列表，不抛给界面 */
    fun load(context: Context): List<ResolveHistoryEntry> {
        val raw = prefs(context).getString(KEY_ENTRIES, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val text = item.optString(KEY).trim()
                    if (text.isEmpty()) continue
                    add(
                        ResolveHistoryEntry(
                            text = text,
                            atMs = item.optLong(KEY_AT),
                            platform = item.optString(KEY_PLATFORM)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 记一条：去掉首尾空白、超长截断，相同文本先删再插到最前（最近一次粘的排最上）。
     * 返回写入后的完整列表，界面直接拿去刷新，省一次 [load]。
     */
    fun record(context: Context, text: String): List<ResolveHistoryEntry> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return load(context)
        val entry = ResolveHistoryEntry(
            text = trimmed.take(MAX_TEXT),
            atMs = System.currentTimeMillis(),
            platform = platformLabel(trimmed)
        )
        val next = buildList {
            add(entry)
            load(context).forEach { old -> if (old.text != entry.text) add(old) }
        }.take(LIMIT)
        save(context, next)
        return next
    }

    /** 删一条（按文本匹配） */
    fun remove(context: Context, text: String): List<ResolveHistoryEntry> {
        val next = load(context).filterNot { it.text == text }
        save(context, next)
        return next
    }

    /** 清空 */
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_ENTRIES).apply()
    }

    private fun save(context: Context, entries: List<ResolveHistoryEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put(KEY, entry.text)
                    .put(KEY_AT, entry.atMs)
                    .put(KEY_PLATFORM, entry.platform)
            )
        }
        prefs(context).edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 平台名：网盘分享能解析出平台时用它的本地化显示名；
     * 其余（视频平台、GitHub、无法识别）退回域名 —— 域名不依赖翻译，也不会因为新增平台而漏掉。
     */
    private fun platformLabel(text: String): String {
        ShareLinkParser.parse(text)?.let { parsed ->
            return runCatching { AppStrings.get(parsed.platform.displayNameRes) }.getOrDefault("")
        }
        val url = urlRegex.find(text)?.value ?: return ""
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        return host.removePrefix("www.")
    }
}

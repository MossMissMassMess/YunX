/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.yunx.app.data.download

import android.util.Log
import com.yunx.app.R
import com.yunx.app.data.network.HttpClients
import com.yunx.app.util.AppStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.util.IdentityHashMap
import kotlin.coroutines.coroutineContext

/**
 * HLS 加密内容不可处理的确定性失败：DRM、不支持的加密方式、取不到密钥、密钥长度非法、解密失败。
 * 继承 [IllegalStateException]：上层任务失败时会把 message 直接作为失败原因展示给用户，
 * 所以这里的 message 必须是用户可读文案；[DownloadManager] 的外层重试逻辑对这类错误不再重试。
 */
internal class HlsDownloadException(message: String) : IllegalStateException(message)

/** Bounded HLS downloader that never forwards credentials across origins. */
object HlsDownloader {
    private const val TAG = "YunX-HLS"
    private const val MAX_REDIRECTS = 5
    private const val MAX_PLAYLIST_BYTES = 1024 * 1024L
    private const val MAX_SEGMENTS = 20_000
    private const val MAX_SEGMENT_BYTES = 512L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 100L * 1024 * 1024 * 1024
    private const val MAX_KEY_BYTES = 4096L
    private const val COPY_BUFFER_SIZE = 64 * 1024

    // Redirects are handled here so a cross-origin hop cannot inherit Cookie/Authorization.
    private val client get() = HttpClients.apiClient().newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun download(
        url: String,
        headers: Map<String, String>,
        destFile: File,
        onBytes: suspend (Long) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val credentialOrigin = HlsRequestPolicy.initialUrl(url) ?: run {
            Log.w(TAG, "拒绝非 HTTPS 或无效的 HLS 地址")
            return@withContext false
        }

        val outcome = runCatching {
            val master = fetchText(credentialOrigin, credentialOrigin, headers) ?: return@runCatching false
            val mediaUrl = resolveMediaPlaylist(master.finalUrl, master.text) ?: return@runCatching false
            val media = if (mediaUrl == master.finalUrl) master
            else fetchText(mediaUrl, credentialOrigin, headers) ?: return@runCatching false

            val playlist = HlsPlaylistParser.parse(media.text)
            if (playlist.segments.isEmpty()) return@runCatching false
            if (playlist.segments.size > MAX_SEGMENTS) {
                Log.w(TAG, "HLS 分片数量超过限制")
                return@runCatching false
            }
            val init = playlist.init
            val initKey = init?.key

            // ★ 先校验全部密钥并把密钥取回，再开始写 destFile：
            //   任何加密描述有问题（DRM / SAMPLE-AES / 无 URI / 缺 IV / 403）都在写第一个字节前失败，
            //   不会留下半截文件，也不会让用户白等一整段。
            if (initKey != null) {
                validateKey(initKey)
                // 加密 fMP4：init 段也要解，但它不是按分片序号排列的单元，缺省 IV 无从推导，
                // 按 M3U8Quicker 的 encryptedFmp4ExtXMapRequiresAnExplicitIv 同样直接报错（不能用序号猜）。
                if (initKey.iv == null) {
                    throw HlsDownloadException(AppStrings.get(R.string.ed_hls_encrypted_map_needs_iv))
                }
            }
            val keys = IdentityHashMap<HlsKeyInfo, ByteArray>()
            for (segment in playlist.segments) {
                val key = segment.key ?: continue
                if (keys.containsKey(key)) continue
                validateKey(key)
                keys[key] = fetchKeyBytes(key, media.finalUrl, credentialOrigin, headers)
            }
            if (initKey != null && !keys.containsKey(initKey)) {
                validateKey(initKey)
                keys[initKey] = fetchKeyBytes(initKey, media.finalUrl, credentialOrigin, headers)
            }

            val initUri = init?.let { entry ->
                HlsRequestPolicy.resolve(media.finalUrl, entry.uri)
                    ?: throw IllegalArgumentException(AppStrings.get(R.string.ed_hls_segment_url_invalid))
            }
            val segmentUrls = playlist.segments.map { entry ->
                HlsRequestPolicy.resolve(media.finalUrl, entry.uri)
                    ?: throw IllegalArgumentException(AppStrings.get(R.string.ed_hls_segment_url_invalid))
            }

            destFile.parentFile?.mkdirs()
            FileOutputStream(destFile, false).use { out ->
                var total = 0L
                if (initUri != null) {
                    // 初始化段一旦加密，必须用 KEY 里的显式 IV 解密（上面已确保存在）
                    val wrote = fetchTo(
                        initUri, credentialOrigin, headers, out, MAX_SEGMENT_BYTES,
                        initKey?.let { keys[it] }, initKey?.iv, init?.range
                    ) { bytes ->
                        total = checkedTotal(total, bytes)
                        onBytes(bytes)
                    } ?: return@runCatching false
                    if (wrote <= 0) return@runCatching false
                }
                segmentUrls.forEachIndexed { index, segmentUrl ->
                    val segment = playlist.segments[index]
                    val key = segment.key
                    val iv = when {
                        key == null -> null
                        key.iv != null -> key.iv
                        else -> HlsCrypto.sequenceIv(playlist.mediaSequence, index)
                    }
                    val wrote = fetchTo(
                        segmentUrl, credentialOrigin, headers, out, MAX_SEGMENT_BYTES,
                        key?.let { keys[it] }, iv, segment.range
                    ) { bytes ->
                        total = checkedTotal(total, bytes)
                        onBytes(bytes)
                    } ?: return@runCatching false
                    if (wrote <= 0) return@runCatching false
                    if (index % 10 == 0) Log.d(TAG, "HLS 分片 ${index + 1}/${segmentUrls.size}")
                }
                Log.d(TAG, "HLS 下载完成 segments=${segmentUrls.size} size=$total")
            }
            true
        }

        val error = outcome.exceptionOrNull()
        if (error is HlsDownloadException) {
            destFile.delete()
            throw error
        }
        error?.let { Log.e(TAG, "HLS 下载失败: ${it.message}") }
        val success = outcome.getOrDefault(false)
        if (!success) destFile.delete()
        success
    }

    // ---- HLS 加密：校验、取密钥、默认 IV、流式 AES-CBC 解密 ----

    /** 在写任何下载文件之前先校验加密描述；DRM / 不支持的方式直接抛给用户看。 */
    private fun validateKey(key: HlsKeyInfo) {
        when (HlsCrypto.classify(key.method, key.keyFormat)) {
            HlsKeyMethod.DRM -> {
                // 产品决策：DRM 内容不尝试绕过，文案固定（日志写死原文）
                Log.w(TAG, "该内容使用 DRM 保护，无法下载")
                throw HlsDownloadException(AppStrings.get(R.string.ed_hls_drm_protected))
            }
            HlsKeyMethod.UNSUPPORTED -> throw HlsDownloadException(
                AppStrings.get(R.string.ed_hls_key_method_unsupported, key.method.ifBlank { "?" })
            )
            HlsKeyMethod.NONE, HlsKeyMethod.AES_128, HlsKeyMethod.AES_192, HlsKeyMethod.AES_256 -> Unit
        }
        if (key.ivMalformed) throw HlsDownloadException(AppStrings.get(R.string.ed_hls_iv_invalid))
    }

    private suspend fun fetchKeyBytes(
        key: HlsKeyInfo,
        playlistUrl: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>
    ): ByteArray {
        val rawUri = key.uri
        if (rawUri.isNullOrBlank()) {
            throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_missing_uri))
        }
        // URI 是相对路径时，基准是媒体播放列表的 finalUrl（不是用户输入的原始 URL）
        val keyUrl = HlsRequestPolicy.resolve(playlistUrl, rawUri)
            ?: throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_uri_invalid))
        val bytes = fetchKey(keyUrl, credentialOrigin, headers)
        if (bytes.size != 16 && bytes.size != 24 && bytes.size != 32) {
            throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_length_invalid, bytes.size))
        }
        return bytes
    }

    /**
     * 取 key 字节。每个请求都经 [requestFor] → [HlsRequestPolicy.headersFor]：
     * key 在第三方域名时不会带 Cookie/Authorization/Referer（沿用安全边界，不改策略）。
     */
    private suspend fun fetchKey(
        startUrl: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>
    ): ByteArray {
        var current = startUrl
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            val result = executeCancellable(requestFor(current, credentialOrigin, headers)) { response ->
                redirectTarget(response, current)?.let { return@executeCancellable it to null }
                if (!response.isSuccessful) {
                    throw HlsDownloadException(
                        AppStrings.get(R.string.ed_hls_key_http_failed, response.code)
                    )
                }
                val body = response.body
                    ?: throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_fetch_failed))
                null to readBoundedBytes(body.byteStream(), body.contentLength(), MAX_KEY_BYTES)
            } ?: throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_fetch_failed))
            val redirect = result.first
            if (redirect == null) return result.second
                ?: throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_fetch_failed))
            if (redirectCount >= MAX_REDIRECTS) return@repeat
            current = redirect
        }
        throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_fetch_failed))
    }

    private fun readBoundedBytes(input: InputStream, declaredLength: Long, maxBytes: Long): ByteArray {
        if (declaredLength > maxBytes) {
            throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_too_large))
        }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        input.use {
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (output.size().toLong() + count > maxBytes) {
                    throw HlsDownloadException(AppStrings.get(R.string.ed_hls_key_too_large))
                }
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    /** [copyDecrypted] 的产出：明文长度与读入的密文长度（BYTERANGE 校验要用到密文字节数）。 */
    private data class DecryptedChunk(val plainBytes: Long, val cipherBytes: Long)

    /**
     * 流式 AES-CBC（PKCS#7 填充）解密：读密文 → Cipher.update/doFinal → 写明文。
     * 每个分片是独立的加密单元（各自带 padding），因此每片新建一个 Cipher，
     * 读完后必须 doFinal()（处理末块并校验填充；填充不对会抛 BadPaddingException）。
     */
    private suspend fun copyDecrypted(
        input: InputStream,
        output: OutputStream,
        key: ByteArray,
        iv: ByteArray,
        maxBytes: Long,
        onBytes: suspend (Long) -> Unit
    ): DecryptedChunk {
        val cipher = try {
            HlsCrypto.newDecryptCipher(key, iv)
        } catch (e: GeneralSecurityException) {
            throw HlsDownloadException(AppStrings.get(R.string.ed_hls_decrypt_failed))
        }
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var cipherBytes = 0L
        var plainBytes = 0L
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                cipherBytes += count
                if (cipherBytes > maxBytes) {
                    throw IllegalStateException(AppStrings.get(R.string.ed_hls_segment_too_large))
                }
                onBytes(count.toLong())
                val plain = cipher.update(buffer, 0, count)
                if (plain != null && plain.isNotEmpty()) {
                    output.write(plain)
                    plainBytes += plain.size
                }
            }
            val tail = cipher.doFinal()
            if (tail != null && tail.isNotEmpty()) {
                output.write(tail)
                plainBytes += tail.size
            }
        } catch (e: GeneralSecurityException) {
            // 解密失败（填充错误等）：用户可读提示 + 上层不自动重试（重试结果一样）
            throw HlsDownloadException(AppStrings.get(R.string.ed_hls_decrypt_failed))
        }
        return DecryptedChunk(plainBytes, cipherBytes)
    }

    private data class FetchedText(val finalUrl: HttpUrl, val text: String)

    private suspend fun fetchText(
        startUrl: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>
    ): FetchedText? {
        var current = startUrl
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            val result = executeCancellable(requestFor(current, credentialOrigin, headers)) { response ->
                redirectTarget(response, current)?.let { return@executeCancellable it to null }
                if (!response.isSuccessful) return@executeCancellable null
                val body = response.body ?: return@executeCancellable null
                null to readBoundedText(body.byteStream(), body.contentLength())
            } ?: return null
            val redirect = result.first
            if (redirect == null) return FetchedText(current, result.second ?: return null)
            if (redirectCount >= MAX_REDIRECTS) return null
            current = redirect
        }
        return null
    }

    private suspend fun fetchTo(
        startUrl: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>,
        output: OutputStream,
        maxBytes: Long,
        key: ByteArray? = null,
        iv: ByteArray? = null,
        range: HlsByteRange? = null,
        onBytes: suspend (Long) -> Unit
    ): Long? {
        var current = startUrl
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            val result = executeCancellable(requestFor(current, credentialOrigin, headers, range)) { response ->
                redirectTarget(response, current)?.let { return@executeCancellable it to null }
                if (range != null) {
                    // BYTERANGE 只接受 206 + 与请求完全一致的 Content-Range。
                    // 服务器忽略 Range 回 200（整个文件）时绝不能当分片写进去——那会静默把成片拼坏。
                    if (response.code == 200) {
                        throw HlsDownloadException(AppStrings.get(R.string.ed_hls_range_ignored))
                    }
                    if (response.code != 206) return@executeCancellable null
                    if (!HttpRangePolicy.matches(response.header("Content-Range"), range.start, range.endInclusive)) {
                        throw HlsDownloadException(AppStrings.get(R.string.ed_hls_range_mismatch))
                    }
                } else if (!response.isSuccessful) {
                    return@executeCancellable null
                }
                val body = response.body ?: return@executeCancellable null
                if (body.contentLength() > maxBytes) throw IllegalStateException(AppStrings.get(R.string.ed_hls_segment_too_large))
                if (range != null && body.contentLength() >= 0L && body.contentLength() != range.length) {
                    throw HlsDownloadException(AppStrings.get(R.string.ed_hls_range_mismatch))
                }
                val written = body.byteStream().use { input ->
                    if (key != null && iv != null) {
                        val decrypted = copyDecrypted(input, output, key, iv, maxBytes, onBytes)
                        if (range != null && decrypted.cipherBytes != range.length) {
                            throw HlsDownloadException(AppStrings.get(R.string.ed_hls_range_mismatch))
                        }
                        decrypted.plainBytes
                    } else {
                        var plain = 0L
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            plain += count
                            if (plain > maxBytes) throw IllegalStateException(AppStrings.get(R.string.ed_hls_segment_too_large))
                            output.write(buffer, 0, count)
                            onBytes(count.toLong())
                        }
                        if (range != null && plain != range.length) {
                            throw HlsDownloadException(AppStrings.get(R.string.ed_hls_range_mismatch))
                        }
                        plain
                    }
                }
                null to written
            } ?: return null
            val redirect = result.first
            if (redirect == null) return result.second
            if (redirectCount >= MAX_REDIRECTS) return null
            current = redirect
        }
        return null
    }

    private fun requestFor(
        target: HttpUrl,
        credentialOrigin: HttpUrl,
        headers: Map<String, String>,
        range: HlsByteRange? = null
    ): Request = Request.Builder()
        .url(target)
        .apply {
            HlsRequestPolicy.headersFor(target, credentialOrigin, headers)
                .forEach { (name, value) -> header(name, value) }
            if (range != null) header("Range", "bytes=${range.start}-${range.endInclusive}")
        }
        .get()
        .build()

    private fun redirectTarget(response: Response, current: HttpUrl): HttpUrl? {
        if (response.code !in 300..399) return null
        val location = response.header("Location") ?: return null
        return HlsRequestPolicy.resolve(current, location)
            ?: throw IllegalArgumentException(AppStrings.get(R.string.ed_hls_redirect_insecure))
    }

    private suspend fun <T> executeCancellable(request: Request, block: suspend (Response) -> T): T {
        val call = client.newCall(request)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
        val response = call.execute()
        return try {
            block(response)
        } finally {
            response.close()
            cancelHandle?.dispose()
        }
    }

    private fun readBoundedText(input: java.io.InputStream, declaredLength: Long): String {
        if (declaredLength > MAX_PLAYLIST_BYTES) throw IllegalStateException(AppStrings.get(R.string.ed_hls_playlist_too_large))
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        input.use {
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (output.size().toLong() + count > MAX_PLAYLIST_BYTES) {
                    throw IllegalStateException(AppStrings.get(R.string.ed_hls_playlist_too_large))
                }
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun checkedTotal(current: Long, added: Long): Long {
        val total = Math.addExact(current, added)
        if (total > MAX_TOTAL_BYTES) throw IllegalStateException(AppStrings.get(R.string.ed_hls_total_too_large))
        return total
    }

    private fun resolveMediaPlaylist(playlistUrl: HttpUrl, text: String): HttpUrl? {
        val lines = text.lineSequence().toList()
        for (index in lines.indices) {
            if (lines[index].startsWith("#EXT-X-STREAM-INF")) {
                val next = lines.getOrNull(index + 1)?.trim() ?: continue
                if (next.isNotBlank() && !next.startsWith("#")) {
                    return HlsRequestPolicy.resolve(playlistUrl, next)
                }
            }
        }
        return playlistUrl
    }
}

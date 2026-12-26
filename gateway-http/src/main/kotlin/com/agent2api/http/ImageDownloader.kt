package com.agent2api.http

import com.agent2api.core.GatewayError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

/** 参考图外链下载器：把 `images[].image_url` 里的 http(s) 链接下载成字节。 */
fun interface ImageFetcher {
    suspend fun fetch(url: String): ByteArray
}

/**
 * 参考图外链的安全下载器（对齐源 `api/image_output.rs::download`）。
 *
 * 规则：只用无凭证、不走系统代理、不跟随 OkHttp 重定向、不存 Cookie 的专用客户端；每一跳都校验
 * 协议/凭证、自己解析 DNS 并要求全部地址是公网地址后把 DNS 固定在已校验的地址上；最多 4 次跳转，
 * 正文最多 32 MiB。失败统一抛 502 `image_generation_error`（上层参考图入口会改写成 400）。
 */
class SafeImageDownloader(
    private val resolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
    private val addressAllowed: (InetAddress) -> Boolean = ::isPublicAddress,
    private val maxBytes: Int = MAX_DOWNLOAD_BYTES,
    private val connectTimeoutMillis: Long = 30_000,
    private val readTimeoutMillis: Long = 60_000,
) : ImageFetcher {

    override suspend fun fetch(url: String): ByteArray = withContext(Dispatchers.IO) {
        var current = url
        for (hop in 0..MAX_REDIRECTS) {
            val target = parseTarget(current)
            val addresses = resolveAddresses(target)
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .proxy(Proxy.NO_PROXY)
                .cookieJar(CookieJar.NO_COOKIES)
                .retryOnConnectionFailure(false)
                .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = addresses
                })
                .build()
            val request = Request.Builder().url(target.toString()).get().build()
            val response = try {
                client.newCall(request).execute()
            } catch (_: IOException) {
                throw failure("下载上游生成图片失败（未携带账号凭证）")
            }
            try {
                if (response.code in 300..399) {
                    val location = response.header("Location")
                        ?: throw failure("图片下载跳转缺少 Location")
                    if (hop == MAX_REDIRECTS) throw failure("生成图片下载跳转次数超限")
                    current = try {
                        URI(current).resolve(location).toString()
                    } catch (_: Exception) {
                        throw failure("图片下载跳转地址无效")
                    }
                } else if (response.code !in 200..299) {
                    throw failure("下载生成图片失败（HTTP ${response.code}）")
                } else {
                    val declared = response.header("Content-Length")?.trim()?.toLongOrNull()
                    if (declared != null && declared > maxBytes) throw tooLarge()
                    val source = response.body?.byteStream()
                    if (source == null) return@withContext ByteArray(0)
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = try {
                            source.read(buffer)
                        } catch (_: IOException) {
                            throw failure("生成图片下载中断")
                        }
                        if (read < 0) break
                        if (out.size().toLong() + read > maxBytes) throw tooLarge()
                        out.write(buffer, 0, read)
                    }
                    return@withContext out.toByteArray()
                }
            } finally {
                runCatching { response.close() }
            }
        }
        throw failure("生成图片下载跳转次数超限")
    }

    private fun parseTarget(link: String): URI {
        val uri = try {
            URI(link)
        } catch (_: Exception) {
            throw failure("上游返回了无效图片链接")
        }
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || !uri.userInfo.isNullOrEmpty()) {
            throw failure("上游图片链接的协议或凭证不符合安全要求")
        }
        if (uri.host.isNullOrBlank()) throw failure("上游图片链接缺少主机")
        return uri
    }

    private fun resolveAddresses(uri: URI): List<InetAddress> {
        val host = uri.host ?: throw failure("上游图片链接缺少主机")
        val bare = host.removePrefix("[").removeSuffix("]")
        val addresses = try {
            if (isIpLiteral(bare)) listOf(InetAddress.getByName(bare)) else resolver(host)
        } catch (_: IOException) {
            throw failure("无法解析上游图片下载主机")
        }
        if (addresses.isEmpty()) throw failure("无法解析上游图片下载主机")
        if (addresses.any { !addressAllowed(it) }) throw failure("拒绝从本机或内网地址下载上游图片")
        return addresses
    }

    private fun tooLarge(): GatewayError =
        failure("生成图片超过 ${formatLimit(maxBytes)} 下载上限")

    private fun failure(message: String): GatewayError =
        GatewayError(502, message, code = "image_generation_error")

    companion object {
        const val MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024
        private const val MAX_REDIRECTS = 4
    }
}

internal fun formatLimit(bytes: Int): String =
    if (bytes % (1024 * 1024) == 0) "${bytes / (1024 * 1024)} MiB" else "$bytes 字节"

internal fun isIpLiteral(host: String): Boolean =
    host.contains(':') || Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)

/** 公网地址判定（源 `image_output.rs::is_public_address`）：非公网一律拒绝。 */
fun isPublicAddress(address: InetAddress): Boolean {
    val bytes = address.address
    if (bytes.size == 4) return isPublicV4(
        bytes[0].toInt() and 0xff, bytes[1].toInt() and 0xff, bytes[2].toInt() and 0xff, bytes[3].toInt() and 0xff,
    )
    if (bytes.size == 16) {
        val mapped = (0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xff) == 0xff && (bytes[11].toInt() and 0xff) == 0xff
        if (mapped) {
            return isPublicV4(
                bytes[12].toInt() and 0xff, bytes[13].toInt() and 0xff,
                bytes[14].toInt() and 0xff, bytes[15].toInt() and 0xff,
            )
        }
        val first = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
        if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isMulticastAddress) return false
        if ((first and 0xfe00) == 0xfc00) return false
        if ((first and 0xffc0) == 0xfe80) return false
        if (first == 0x2001 && ((bytes[2].toInt() and 0xff) shl 8 or (bytes[3].toInt() and 0xff)) == 0x0db8) return false
        return (first and 0xe000) == 0x2000
    }
    return false
}

private fun isPublicV4(a: Int, b: Int, c: Int, d: Int): Boolean {
    if (a == 0 || a >= 224) return false
    if (a == 10) return false
    if (a == 127) return false
    if (a == 169 && b == 254) return false
    if (a == 172 && b in 16..31) return false
    if (a == 192 && b == 168) return false
    if (a == 100 && b in 64..127) return false
    if (a == 198 && (b == 18 || b == 19)) return false
    if (a == 192 && b == 0 && c == 2) return false
    if (a == 198 && b == 51 && c == 100) return false
    if (a == 203 && b == 0 && c == 113) return false
    if (a == 255 && b == 255 && c == 255 && d == 255) return false
    return true
}

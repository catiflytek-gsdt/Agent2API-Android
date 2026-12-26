package com.agent2api.http

/** multipart/form-data 的极简解析结果：只保留表单字段名、文件名、内容类型与原始字节。 */
internal class MultipartBody(val parts: List<Part>) {

    class Part(val name: String, val filename: String?, val contentType: String?, val bytes: ByteArray) {
        val isFile: Boolean get() = filename != null || contentType != null
    }

    companion object {
        /** 从 `Content-Type: multipart/form-data; boundary=xxx` 里取 boundary。 */
        fun boundaryOf(contentType: String): String? {
            val marker = "boundary="
            val index = contentType.lowercase().indexOf(marker)
            if (index < 0) return null
            var value = contentType.substring(index + marker.length).trim()
            if (value.startsWith("\"")) value = value.trim('"')
            return value.takeIf { it.isNotEmpty() && it.length <= 200 }
        }

        /**
         * 解析 multipart 体。
         *
         * 用 Latin-1 把字节一一映射成字符再按分隔符切片，保证二进制内容不被重新编码；
         * 切回字节时同样使用 Latin-1。
         */
        fun parse(body: ByteArray, boundary: String): MultipartBody {
            val text = String(body, Charsets.ISO_8859_1)
            val delimiter = "--$boundary"
            val parts = ArrayList<Part>()
            var cursor = text.indexOf(delimiter)
            while (cursor >= 0) {
                var start = cursor + delimiter.length
                if (text.startsWith("--", start)) break
                if (text.startsWith("\r\n", start)) start += 2
                val next = text.indexOf("\r\n$delimiter", start)
                val end = if (next < 0) text.length else next
                if (end > start) {
                    val chunk = text.substring(start, end)
                    val split = chunk.indexOf("\r\n\r\n")
                    if (split >= 0) {
                        val headers = chunk.substring(0, split)
                        val content = chunk.substring(split + 4)
                        val name = headerParam(headers, "name") ?: ""
                        parts += Part(
                            name = name,
                            filename = headerParam(headers, "filename"),
                            contentType = headerLine(headers, "content-type"),
                            bytes = content.toByteArray(Charsets.ISO_8859_1),
                        )
                    }
                }
                if (next < 0) break
                cursor = next + 2
            }
            return MultipartBody(parts)
        }

        private fun headerLine(headers: String, key: String): String? = headers
            .lineSequence()
            .firstOrNull { it.lowercase().startsWith("$key:") }
            ?.substringAfter(':')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        private fun headerParam(headers: String, param: String): String? {
            // 客户端有的带引号（name="x"），有的省略（name=x），两种都要认。
            Regex("(?:^|;)\\s*$param=\"([^\"]*)\"").find(headers)?.let { return it.groupValues[1] }
            return Regex("(?:^|;)\\s*$param=([^;\\s]*)").find(headers)?.groupValues?.get(1)
        }
    }
}

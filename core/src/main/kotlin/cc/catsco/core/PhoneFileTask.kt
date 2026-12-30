package cc.catsco.core

import java.io.InputStream

/** Owner-confirmed text exchange only. Paths from an assistant are display names, never local paths. */
data class PhoneFileTask(val id: String, val agent: String, val file: String, val expires: Long, val text: String?) {
    companion object {
        const val MAX_BYTES = 65536

        fun parse(
            owner: String, phone: String, values: Map<String, String>, path: String, content: String?, now: Long,
        ): PhoneFileTask? {
            val user = "usr" + owner.removePrefix("usr")
            if (!user.matches(Regex("usr[1-9][0-9]*")) || phone.isBlank()) return null
            val id = values["request_id"]?.takeIf { it.isNotBlank() } ?: return null
            val agent = values["agent_id"]?.takeIf { it.isNotBlank() } ?: return null
            val expiry = values["expires_at"]?.toLongOrNull() ?: return null
            if (expiry <= now || values["type"] != "request" ||
                values["owner_user_id"] != user || values["actor_user_id"] != user ||
                values["device_id"] != phone || values["device_installation_id"] != phone ||
                values["grant_id"].isNullOrBlank() || !values["share_id"].isNullOrEmpty() ||
                values["topic_type"] !in setOf("p2p", "group") || values["topic_id"].isNullOrBlank()) return null
            val text = when (values["operation"]) {
                "read_file" -> null
                "write_file" -> content?.takeIf { it.length <= MAX_BYTES && it.toByteArray().size <= MAX_BYTES && '\u0000' !in it } ?: return null
                else -> return null
            }
            val name = path.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[\\p{Cc}\\p{Cf}]"), "").trim().take(90).ifBlank { "小巴笔记.txt" }
            val safe = if (name.substringAfterLast('.', "").lowercase() in setOf("txt", "md", "json", "csv")) name else "$name.txt"
            return PhoneFileTask(id, agent, safe, expiry, text)
        }

        fun readText(input: InputStream): String {
            val data = ByteArray(MAX_BYTES + 1)
            var n = 0
            while (n < data.size) {
                val size = input.read(data, n, data.size - n)
                if (size < 0) break
                require(size > 0)
                n += size
            }
            require(n <= MAX_BYTES)
            return data.decodeToString(0, n, throwOnInvalidSequence = true).also { require('\u0000' !in it) }
        }
    }
}

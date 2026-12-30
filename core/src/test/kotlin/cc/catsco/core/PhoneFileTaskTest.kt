package cc.catsco.core

import org.junit.Assert.*
import org.junit.Test

class PhoneFileTaskTest {
    private val envelope = mapOf(
        "request_id" to "r1", "type" to "request", "agent_id" to "usr42", "expires_at" to "2000",
        "owner_user_id" to "usr7", "actor_user_id" to "usr7", "device_id" to "phone", "device_installation_id" to "phone",
        "topic_id" to "grp_12", "topic_type" to "group", "operation" to "write_file", "grant_id" to "grant",
    )
    private fun task(vararg fields: Pair<String,String>, text: String? = "hello") =
        PhoneFileTask.parse("7","phone",envelope + fields, "../../run.exe",text,1000)

    @Test fun separateOwnersAndRejectExpiredOrShared() {
        listOf("owner_user_id" to "usr8", "actor_user_id" to "usr8", "device_id" to "other",
            "device_installation_id" to "other", "grant_id" to "", "expires_at" to "999",
            "share_id" to "s", "operation" to "execute_shell").forEach { assertNull(task(it)) }
    }
    @Test fun readOrDownloadWithCleanDisplayName() {
        assertEquals("run.exe.txt", task()?.file)
        assertEquals("hello", task()?.text)
        assertNull(task("operation" to "read_file")!!.text)
        assertNull(task(text = "猫".repeat(22000)))
        assertNull(task(text = null))
    }
    @Test fun checkActualBytesNotDeclaredLength() {
        assertEquals("日记", PhoneFileTask.readText("日记".byteInputStream()))
        assertEquals(65536, PhoneFileTask.readText("a".repeat(65536).byteInputStream()).length)
        assertThrows(IllegalArgumentException::class.java) { PhoneFileTask.readText("a".repeat(65537).byteInputStream()) }
        assertThrows(IllegalArgumentException::class.java) { PhoneFileTask.readText(byteArrayOf(0).inputStream()) }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) { PhoneFileTask.readText(byteArrayOf(-1).inputStream()) }
    }
}

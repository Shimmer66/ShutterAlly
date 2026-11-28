package dev.aicamera.core

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PayloadRefTest {
    @Test fun `fingerprint validation accepts exactly 64 lowercase ASCII hex characters`() {
        for(hash in listOf("0".repeat(64),"f".repeat(64),"0123456789abcdef".repeat(4))) {
            assertEquals(hash,PayloadRef("photo",hash,0).sha256)
        }
        for(hash in listOf("", "a".repeat(63),"a".repeat(65),"A".repeat(64),"g".repeat(64),
            "a".repeat(63)+"\n","a".repeat(63)+"６","a".repeat(63)+" ")) {
            assertThrows(IllegalArgumentException::class.java) { PayloadRef("photo",hash,0) }
            val encoded=Json.encodeToString(hash)
            assertThrows(IllegalArgumentException::class.java) {
                Json.decodeFromString<PayloadRef>("{\"key\":\"photo\",\"sha256\":$encoded,\"size\":0}")
            }
        }
        assertThrows(IllegalArgumentException::class.java) { PayloadRef(" ","a".repeat(64),0) }
        assertThrows(IllegalArgumentException::class.java) { PayloadRef("photo","a".repeat(64),-1) }
    }
}

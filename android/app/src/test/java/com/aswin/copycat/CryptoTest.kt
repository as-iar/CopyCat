package com.aswin.copycat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CryptoTest {
    private val c = Crypto("0f".repeat(32))

    @Test fun opensWhatTheMacSealed() { // vector produced by CryptoKit AES.GCM.seal(...).combined
        assertEquals("""{"t":"clip","v":"héllo 📋"}""", c.open("h78K/j0UDdMf5IcY94gSXBlf6IlKeRoVREXXGb48RqoBtaBM+iS3hiomZwAOYbZ8jmQurbQZ2f+0Kw=="))
    }

    @Test fun roundTrip() = assertEquals("hi", c.open(c.seal("hi")))

    @Test fun wrongKeyFails() {
        assertThrows(javax.crypto.AEADBadTagException::class.java) { Crypto("1f".repeat(32)).open(c.seal("hi")) }
    }
}

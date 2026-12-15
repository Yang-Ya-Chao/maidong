package com.local.ktv

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class IgebaDownloadRecoveryTest {
    @Test fun emptyAddressRequiresOneOrderBeforeRetry() {
        var notified = false
        val address = resolveDownloadAddress({ notified = true }, { fail() }) {
            if (!notified) throw MissingSongAddress()
            "ok"
        }
        assertEquals("ok", address)
    }

    @Test fun staleSessionResyncsAfterLogin() {
        val events = mutableListOf<String>()
        val result = resolveDownloadAddress({ events.add("order") }, { events.add("login") }) {
            events.add("address")
            if (events.size < 6) throw MissingSongAddress()
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf("address", "order", "address", "login", "order", "address"), events)
    }

    @Test fun emptyAddressStopsAfterOneLogin() {
        var attempts = 0
        try {
            resolveDownloadAddress<String>({}, {}) {
                attempts++
                throw MissingSongAddress()
            }
        } catch (_: MissingSongAddress) {
            assertEquals(3, attempts)
            return
        }
        fail()
    }

    @Test fun ordinaryErrorsDoNotSyncQueue() {
        try {
            resolveDownloadAddress({ fail() }, { fail() }) { throw IOException("拒绝") }
        } catch (error: IOException) {
            assertEquals("拒绝", error.message)
        }
    }

    @Test fun preserveQueueAndConcurrentDownloads() {
        assertEquals(listOf("01", "01", "2", "3", "4"),
            downloadOrders(listOf("01", "01", "bad"), listOf("2", "01", "3"), "4"))
    }
    @Test fun expiredUrlsRefreshTwiceThenReloginOnceAndStop() {
        val events = mutableListOf<String>()
        val recovery = IgebaDownloadRecovery({ events.add("order") },
            { events.add("address") }, { events.add("login") })
        repeat(3) { assertTrue(recovery.recover(403, "URL Expired")) }
        repeat(10) { assertFalse(recovery.recover(403, "URL Expired")) }
        assertEquals(listOf("order", "address", "address", "login", "order", "address"), events)
    }

    @Test fun unrelatedErrorsNeverTriggerLoginOrConsumeRecovery() {
        var logins = 0
        var addresses = 0
        val recovery = IgebaDownloadRecovery({}, { addresses++ }, { logins++ })
        for (error in listOf(403 to "Forbidden", 401 to "expired", 429 to "expired", 500 to "expired")) {
            assertFalse(recovery.recover(error.first, error.second))
        }
        assertEquals(0, logins)
        assertEquals(0, addresses)
        assertTrue(recovery.recover(403, "expired"))
        assertEquals(1, addresses)
        assertEquals(0, logins)
    }

    @Test fun failedReloginNeverFetchesAnotherAddressOrLoops() {
        var logins = 0
        var addresses = 0
        val recovery = IgebaDownloadRecovery({}, { addresses++ }, {
            logins++
            throw IOException("登录失败")
        })
        repeat(2) { assertTrue(recovery.recover(403, "expired")) }
        assertThrows(IOException::class.java) { recovery.recover(403, "expired") }
        assertFalse(recovery.recover(403, "expired"))
        assertEquals(1, logins)
        assertEquals(2, addresses)
    }
}

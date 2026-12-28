package eu.kanade.tachiyomi.data.sync

import com.google.api.client.http.HttpHeaders
import com.google.api.client.http.HttpResponseException
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class SyncRetryTest {

    @Test
    fun `a lost connection is tried again, also when it is wrapped`() {
        isWorthRetrying(UnknownHostException(), isOnline = true, previousAttempts = 0) shouldBe true
        isWorthRetrying(SocketTimeoutException(), isOnline = true, previousAttempts = 0) shouldBe true
        isWorthRetrying(Exception("refresh", ConnectException()), isOnline = true, previousAttempts = 0) shouldBe true
    }

    @Test
    fun `a server that stays away is given up, but not a missing network`() {
        isWorthRetrying(ConnectException(), isOnline = true, previousAttempts = 5) shouldBe false
        isWorthRetrying(IOException("unexpected end of stream"), isOnline = false, previousAttempts = 50) shouldBe true
    }

    @Test
    fun `an answer of the server is not tried again`() {
        val refused = HttpResponseException.Builder(401, "Unauthorized", HttpHeaders()).build()
        isWorthRetrying(refused, isOnline = true, previousAttempts = 0) shouldBe false
        isWorthRetrying(Exception("refresh", refused), isOnline = false, previousAttempts = 0) shouldBe false
        isWorthRetrying(IOException("not signed in"), isOnline = true, previousAttempts = 0) shouldBe false
    }
}

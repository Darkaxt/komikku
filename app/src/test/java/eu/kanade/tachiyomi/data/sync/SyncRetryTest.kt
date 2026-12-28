package eu.kanade.tachiyomi.data.sync

import com.google.api.client.http.HttpHeaders
import com.google.api.client.http.HttpResponseException
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.zip.ZipException

class SyncRetryTest {

    @Test
    fun `a lost connection is tried again, also when it is wrapped`() {
        isWorthRetrying(UnknownHostException(), isOnline = true, failedConnections = 0) shouldBe true
        isWorthRetrying(SocketTimeoutException(), isOnline = true, failedConnections = 0) shouldBe true
        isWorthRetrying(Exception("refresh", ConnectException()), isOnline = true, failedConnections = 0) shouldBe true
    }

    @Test
    fun `a server that stays away is given up, but not a missing network`() {
        isWorthRetrying(ConnectException(), isOnline = true, failedConnections = 5) shouldBe false
        isWorthRetrying(IOException("unexpected end of stream"), isOnline = false, failedConnections = 50) shouldBe true
    }

    @Test
    fun `an answer of the server is not tried again`() {
        val refused = HttpResponseException.Builder(401, "Unauthorized", HttpHeaders()).build()
        isWorthRetrying(refused, isOnline = true, failedConnections = 0) shouldBe false
        isWorthRetrying(Exception("refresh", refused), isOnline = false, failedConnections = 0) shouldBe false
    }

    @Test
    fun `a download that breaks off is tried again, a damaged one or one that can't start isn't`() {
        val cut = IOException("Connection closed prematurely: bytesRead = 10, Content-Length = 20")
        isWorthRetrying(cut, isOnline = true, failedConnections = 4) shouldBe true
        isWorthRetrying(EOFException(), isOnline = true, failedConnections = 0) shouldBe true
        isWorthRetrying(ZipException("Not in GZIP format"), isOnline = true, failedConnections = 0) shouldBe false
        isWorthRetrying(IllegalStateException("not signed in"), isOnline = false, failedConnections = 0) shouldBe false
    }

    @Test
    fun `failed connections count for their own sync only`() {
        val id = UUID.randomUUID()
        failedConnectionsOf(id, "$id:4") shouldBe 4
        failedConnectionsOf(id, "${UUID.randomUUID()}:4") shouldBe 0
        failedConnectionsOf(id, "") shouldBe 0
    }
}

package com.avoqado.pos.core.data.network

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:99a60f18:D1: sólo «no conectó» prueba que la petición no salió; un tiempo agotado pudo llegar al SERVIDOR. */
class PeticionNuncaSalioTest {
    @Test
    fun `sin DNS o sin nadie escuchando, no salio`() {
        assertTrue(peticionNuncaSalio(UnknownHostException("api.avoqado.io")))
        assertTrue(peticionNuncaSalio(ConnectException("refused")))
    }

    @Test
    fun `un tiempo agotado pudo llegar`() {
        assertFalse(peticionNuncaSalio(SocketTimeoutException("timeout")))
    }

    @Test
    fun `un ConnectException tras otro intento de OkHttp pudo llegar`() {
        val e = ConnectException("refused").apply { addSuppressed(SocketTimeoutException("primer intento")) }
        assertFalse(peticionNuncaSalio(e))
    }
}

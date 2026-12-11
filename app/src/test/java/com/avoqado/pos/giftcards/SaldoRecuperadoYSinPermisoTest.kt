package com.avoqado.pos.giftcards

import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.giftcards.data.*
import com.avoqado.pos.giftcards.domain.SolicitudDeTarjeta
import com.avoqado.pos.giftcards.domain.TextosDeTarjetas
import com.avoqado.pos.giftcards.presentation.avisoDeSaldoSinConfirmar
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * hz:655766e6:D1: (1) el aviso «Cobro con saldo recuperado» vivía sólo en memoria: si la app moría o entraba otra cajera antes de
 * verlo, nadie decía que sí se cobró. (2) Una sesión sin `giftCards:redeem` recibe 403 al revisar el cobro y la franja de Cobrar no
 * decía por qué la duda no se resolvía.
 */
class SaldoRecuperadoYSinPermisoTest {
    private val fake = SolicitudesDeTarjetaTest.Preferencias().apply {
        values["venueId"] = "a"; values["userId"] = "A"; values["accessToken"] = "fixture-con-sesion"
    }
    private val storage = fake.almacen()
    private val store = SolicitudesDeTarjetaStore(storage)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
    }
    private val repo = mockk<GiftCardsRepository>()
    private val dao = mockk<com.avoqado.pos.core.data.local.database.PendingPaymentDao>().also {
        coEvery { it.forVenue(any()) } returns emptyList()
    }
    private val coordinador = CobroConSaldoCoordinator(repo, store, storage, CobrosLocalesDeLaCuenta(dao, storage, store))
    private fun resolutor() = ResolutorDeSolicitudesDeTarjeta(repo, store, storage, red, coordinador)
    private fun enDuda(llave: String = "red") = SolicitudDeTarjeta(tipo = "GIFT_CARD_REDEEM", llave = llave, venueId = "a",
        creadaEn = 1, orderId = "o", deMostrador = true, cuerpo = """{"amount":80.0,"tip":0.0}""", mandado = true)
    private val cobro = CobroConSaldo("p", "o", "n", 80.0, 0.0, listOf(Redimido("g", "1234", 80.0, 20.0)), 0.0, "PAID", null, null)
    private fun prohibido() = Respuesta.Rechazo(FalloDeTarjeta(403, "FORBIDDEN", null, null, null))

    @Test fun elAvisoSobreviveAQueLaAppSeCierre() = runBlocking {
        assertTrue(store.guardar(enDuda()))
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.Ok(cobro)
        resolutor().resolverAhora()
        assertTrue("El cobro ya salió del disco", store.delNegocio("a").isEmpty())
        val despuesDeReabrir = resolutor()
        assertEquals(listOf("p"), despuesDeReabrir.recuperados.value.map { it.paymentId })
        assertEquals("1234", despuesDeReabrir.recuperados.value.single().redeemed.single().last4)
    }

    @Test fun entendidoLoBorraDelDisco() = runBlocking {
        assertTrue(store.guardar(enDuda()))
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.Ok(cobro)
        val vm = resolutor(); vm.resolverAhora()
        vm.visto("p")
        assertTrue(vm.recuperados.value.isEmpty())
        assertTrue(resolutor().recuperados.value.isEmpty())
    }

    @Test fun otraCajeraDeLaMismaSucursalLoVe() = runBlocking {
        assertTrue(store.guardar(enDuda()))
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.Ok(cobro)
        val vm = resolutor(); vm.resolverAhora()
        storage.userId = "B"; vm.onSessionChanged(true)
        assertEquals(1, vm.recuperados.value.size)
        assertEquals("B" to "a", vm.sesion.value)
    }

    /** Codex r3 de hz:6855eadb:D1: B entra por «Cambiar usuario» mientras el POS revisa el cobro que dejó A. */
    @Test fun laRespuestaQueLlegaYaConOtraCajeraNoSePierde() = runBlocking {
        assertTrue(store.guardar(enDuda()))
        val vm = resolutor()
        coEvery { repo.recuperarCobro("a", "red") } coAnswers {
            storage.userId = "B"; vm.onSessionChanged(true)
            Respuesta.Ok(cobro)
        }
        vm.resolverAhora()
        assertEquals(listOf("p"), vm.recuperados.value.map { it.paymentId })
    }

    @Test fun otraSucursalNoLoVeYAlRegresarSigueAhi() = runBlocking {
        assertTrue(store.guardar(enDuda()))
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.Ok(cobro)
        val vm = resolutor(); vm.resolverAhora()
        storage.venueId = "b"; vm.onSessionChanged(true)
        assertTrue(vm.recuperados.value.isEmpty())
        storage.venueId = "a"; vm.onSessionChanged(true)
        assertEquals(1, vm.recuperados.value.size)
    }

    @Test fun elMismoCobroNoSeGuardaDosVeces() = runBlocking {
        coEvery { repo.recuperarCobro("a", any()) } returns Respuesta.Ok(cobro)
        assertTrue(store.guardar(enDuda("uno")))
        val vm = resolutor(); vm.resolverAhora()
        assertTrue(store.guardar(enDuda("dos"))); vm.resolverAhora()
        assertEquals(1, resolutor().recuperados.value.size)
    }

    @Test fun sinPermisoLaFranjaLoDiceYSeQuitaAlResolverse() = runBlocking {
        assertTrue(store.guardar(enDuda()))
        coEvery { repo.recuperarCobro("a", "red") } returns prohibido()
        assertEquals(DesenlaceDeCobro.Incierto, coordinador.resolver("red"))
        assertTrue(coordinador.sinPermisoParaRevisar("a", "A"))
        assertFalse("Otra cajera no hereda el aviso", coordinador.sinPermisoParaRevisar("a", "B"))
        assertFalse(coordinador.sinPermisoParaRevisar("b", "A"))
        coEvery { repo.recuperarCobro("a", "red") } returns Respuesta.SinRespuesta
        coordinador.resolver("red")
        assertFalse(coordinador.sinPermisoParaRevisar("a", "A"))
    }

    @Test fun elTextoDeLaFranjaSinPermiso() {
        val filas = listOf(enDuda())
        val normal = avisoDeSaldoSinConfirmar(filas, "a")!!
        assertEquals(normal + " " + TextosDeTarjetas.SALDO_SIN_PERMISO_PARA_REVISAR,
            avisoDeSaldoSinConfirmar(filas, "a", sinPermiso = true))
        assertNull(avisoDeSaldoSinConfirmar(emptyList(), "a", sinPermiso = true))
        assertTrue(TextosDeTarjetas.SALDO_SIN_PERMISO_PARA_REVISAR.contains("permiso de tarjetas de regalo"))
    }
}

package com.avoqado.pos.auth.data

import com.avoqado.pos.bloqueo.ParaElRelevo
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.dactilar.AlmacenEnMemoria
import com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator
import com.avoqado.pos.payment.PrefsEnMemoria
import com.avoqado.pos.payment.data.OrderRepository
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.PayLaterRow
import com.avoqado.pos.payment.data.PayLaterRow.Estado
import com.avoqado.pos.payment.data.PaymentSyncService
import com.avoqado.pos.payment.data.detalleDePagarDespues
import com.avoqado.pos.payment.data.quienHizoPagarDespues
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.settings.paraElRelevo
import com.avoqado.pos.timeclock.data.MemoriaDelChecador
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:5e806e4b:D10 · Una cuenta de «Pagar después» sube con la sesión y los permisos de quien la hizo, esté quien esté en la caja. La cola real y
 * la cadena real; el SERVIDOR de juguete anota de quién es la llave con que llega cada petición.
 */
class PagarDespuesConSuSesionTest : CajaConVariasSesiones() {

    private val disco = PrefsEnMemoria()
    private val copias = PrefsEnMemoria()
    private val conRed = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns MutableStateFlow(true)
        every { isServerReachable } returns MutableStateFlow(true)
    }
    private val carritos by lazy { SavedCartsRepository(copias.context) }

    private fun cola() = PayLaterQueue(disco.context, OrderRepository(almacen, cliente), almacen, carritos, conRed)
        .apply { io = Dispatchers.Unconfined }

    /** Lo que guarda el toque: [de] es quien tenía la sesión (null = una fila de una versión anterior). */
    private fun fila(id: String, de: String?, creada: Long = 1L, conVenta: Boolean = false) = PayLaterRow(
        id = "pay-later:$id", venueId = "v1", staffId = "staff-mesera", customerId = "cli-1", customerName = "Lupita",
        totalEsperadoCents = 10_000, cuerpo = """{"externalId":"pay-later:$id","isOfflineReplay":true}""", creadaEn = creada, estado = Estado.PENDIENTE,
        venta = if (conVenta) SavedCart(id = "copia-$id", name = "Lupita", items = emptyList(), venueId = "v1") else null,
        operadorId = de?.let { "staff-$it" }, operadorNombre = de,
    )

    private val crear = "/mobile/venues/v1/orders"

    private fun lasCrea() {
        servidor.respuesta = { _, _, _ ->
            MockResponse().setResponseCode(201).setHeader("Content-Type", "application/json").setHeader("X-Correlation-ID", "cid")
                .setBody("""{"success":true,"order":{"id":"ord-1","total":100.0}}""")
        }
    }

    private fun sinPermiso() {
        servidor.respuesta = { ruta, _, _ ->
            if (ruta.endsWith("/release")) json(200, """{"success":true,"released":true}""")
            else json(403, """{"message":"Permission 'orders:create' required"}""")
        }
    }

    private fun json(code: Int, cuerpo: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
        .setHeader("X-Correlation-ID", "cid").setBody(cuerpo)

    @Test fun `P1 la que dejo Ana sube con la sesion de Ana aunque este Beto, y la de Beto con la suya`() = runBlocking {
        lasCrea()
        val q = cola()
        q.guardar(fila("ana", "ana"))
        entraSinRed("beto")
        q.guardar(fila("beto", "beto", creada = 2))
        servidor.vence("ana")
        q.drenar()
        assertEquals(listOf("$crear ana", "$crear beto"), servidor.atendidas.toList())
        assertTrue("No queda nada por subir", q.filas.value.isEmpty())
    }

    @Test fun `P1 si el SERVIDOR la rechaza, se cierra su llave con la misma sesion con que se intento`() = runBlocking {
        val q = cola()
        q.guardar(fila("ana", "ana", conVenta = true))
        entraSinRed("beto")
        servidor.respuesta = { ruta, _, _ ->
            if (ruta.endsWith("/release")) json(200, """{"success":true,"released":true}""") else json(409, """{"message":"El producto ya no existe"}""")
        }
        q.drenar()
        assertEquals(listOf("$crear ana", "$crear/by-external-id/pay-later:ana/release ana"), servidor.atendidas.toList())
        val espera = q.filas.value.single()
        assertEquals("A la vista, con su motivo y quién la hizo", listOf(Estado.RECUPERAR, "El producto ya no existe", "La hizo ana"),
            listOf(espera.estado, espera.motivo, quienHizoPagarDespues(espera)))
        assertEquals("Cuenta en «Operaciones por revisar»", 1, q.porRevisar.first())
        assertTrue("No en los carritos de Beto, donde nadie se enteraría", carritos.savedCarts.value.isEmpty())
        q.mantenimientoLocal()
        assertEquals(1, q.filas.value.size)

        // Vuelve Ana: pasa sola a sus «Carritos guardados», una sola vez y con su motivo.
        assertTrue(almacen.entrarSinRed(almacen.generacion, persona("ana"), "credencial-ana", null))
        q.alCambiarLaSesion()
        assertEquals("El producto ya no existe", carritos.savedCarts.value.single().motivoPagarDespues)
        assertTrue(q.filas.value.isEmpty())
    }

    @Test fun `el gerente la pasa a carritos guardados sin esperar a Ana, y el no ya no le habla a el`() = runBlocking {
        val q = cola()
        q.guardar(fila("ana", "ana", conVenta = true))
        entraSinRed("beto")
        sinPermiso()
        q.drenar()
        val leFalta = "Falta el permiso «abrir una cuenta»."
        assertEquals(leFalta, detalleDePagarDespues(q.filas.value.single()))
        assertEquals(true, q.pasarACarritosGuardados("pay-later:ana"))
        assertEquals(leFalta, carritos.savedCarts.value.single().motivoPagarDespues)
        assertTrue(q.filas.value.isEmpty())
    }

    @Test fun `si la subio otra persona, el no no culpa a quien la hizo ni le abre una ventana a quien esta trabajando`() = runBlocking {
        val q = cola()
        entraSinRed("beto")
        q.guardar(fila("beto", "beto", conVenta = true))
        entraSinRed("carla")
        servidor.credencialesMalas += "beto"   // ya no hay sesión de Beto: sale con la de Carla (founder, 21-nov)
        sinPermiso()
        q.drenar()
        val espera = q.filas.value.single()
        assertEquals(listOf("Falta el permiso «abrir una cuenta».", "La hizo beto"), listOf(detalleDePagarDespues(espera), quienHizoPagarDespues(espera)))
        assertTrue("Va de fondo", crear in servidor.deFondo)
    }

    @Test fun `la que rechazan con su duena en la pantalla pasa a sus carritos, como antes, y su no si se ve`() = runBlocking {
        val q = cola()
        q.guardar(fila("ana", "ana", conVenta = true))
        sinPermiso()
        q.drenar()
        assertEquals("No tienes permiso para hacer esto. Pídele a un administrador que te active «abrir una cuenta».",
            carritos.savedCarts.value.single().motivoPagarDespues)
        assertTrue(servidor.deFondo.isEmpty())
    }

    @Test fun `P1 lo de Ana no detiene lo de Beto - su sesion no se puede renovar ahora`() = runBlocking {
        lasCrea()
        val q = cola()
        q.guardar(fila("ana-1", "ana"))
        q.guardar(fila("ana-2", "ana", creada = 2))
        entraSinRed("beto")
        q.guardar(fila("beto", "beto", creada = 3))
        val sello = almacen.generacion
        pedir("/beto-abre", sello)   // la de Beto ya está abierta: la suya no depende de la de Ana
        servidor.atendidas.clear()
        servidor.vence("ana")
        servidor.tropiezaCon += "ana"
        q.drenar()
        assertEquals("La de Beto sube en esa misma pasada", listOf("$crear beto"), servidor.atendidas.toList())
        assertEquals(listOf("pay-later:ana-1", "pay-later:ana-2"), q.filas.value.map { it.id })

        servidor.tropiezaCon.clear()
        hora += 60_000
        servidor.atendidas.clear()
        q.drenar()
        assertEquals(listOf("$crear ana", "$crear ana"), servidor.atendidas.toList())
        assertTrue(q.filas.value.isEmpty())
    }

    @Test fun `P1 a Ana le cambiaron el PIN - la sube quien esta, en la misma pasada y una sola vez`() = runBlocking {
        lasCrea()
        val q = cola()
        entraSinRed("beto")
        q.guardar(fila("beto", "beto"))
        entraSinRed("carla")
        servidor.credencialesMalas += "beto"
        q.drenar()
        assertEquals(listOf("$crear carla"), servidor.atendidas.toList())
        assertTrue(q.filas.value.isEmpty())
    }

    @Test fun `sin internet la pasada se corta y nada se pierde`() = runBlocking {
        val q = cola()
        q.guardar(fila("ana", "ana"))
        entraSinRed("beto")
        q.guardar(fila("beto", "beto", creada = 2))
        hayRed = false
        q.drenar()
        assertEquals(listOf(Estado.PENDIENTE, Estado.PENDIENTE), q.filas.value.map { it.estado })
        assertTrue(servidor.atendidas.isEmpty())
    }

    @Test fun `una fila de una version anterior sube como hoy, con la sesion de quien esta`() = runBlocking {
        lasCrea()
        val q = cola()
        q.guardar(fila("vieja", de = null))
        assertFalse(q.faltaSubirDe("staff-ana"))
        entraSinRed("beto")
        q.drenar()
        assertEquals(listOf("$crear beto"), servidor.atendidas.toList())
    }

    @Test fun `la respuesta se perdio y entro Beto - se reenvia con la misma llave y la sesion de Ana`() = runBlocking {
        // Una petición buena antes: si la PRIMERA de una conexión se corta, OkHttp prueba la otra dirección de «localhost» (::1), donde nadie escucha.
        pedir("/ana-antes")
        servidor.atendidas.clear()
        val llaves = mutableListOf<String>()
        var pierde = true
        servidor.respuesta = { _, _, cuerpo ->
            llaves += Regex(""""externalId":"([^"]+)"""").find(cuerpo)!!.groupValues[1]
            json(201, """{"success":true,"order":{"id":"ord-1","total":100.0}}""").also { if (pierde) it.socketPolicy = SocketPolicy.DISCONNECT_AFTER_REQUEST }
        }
        val q = cola()
        q.guardar(fila("ana", "ana"))
        q.drenar()
        assertEquals("Sigue por subir", 1, q.filas.value.size)
        entraSinRed("beto")
        pierde = false
        q.drenar()
        assertEquals(listOf("pay-later:ana", "pay-later:ana"), llaves)
        assertEquals(listOf("$crear ana", "$crear ana"), servidor.atendidas.toList())
        assertTrue(q.filas.value.isEmpty())
    }

    @Test fun `reintentar en la cuarentena sale con la sesion de quien lo autoriza`() = runBlocking {
        lasCrea()
        val q = cola()
        q.guardar(fila("ana", "ana").copy(estado = Estado.RECHAZADA))
        entraSinRed("beto")
        q.reintentar("pay-later:ana")
        assertEquals(listOf("$crear beto"), servidor.atendidas.toList())
    }

    @Test fun `P1 reintentar termina con la sesion de quien lo toco aunque entre otra persona a la mitad`() = runBlocking {
        val q = cola()
        q.guardar(fila("ana", "ana", conVenta = true).copy(estado = Estado.RECHAZADA))
        entraSinRed("beto")
        sinPermiso()
        val llega = retener(crear)
        val reintento = async(Dispatchers.IO) { q.reintentar("pay-later:ana") }
        esperar(llega)
        entraSinRed("carla")
        soltar(crear)
        reintento.await()
        assertEquals(listOf("$crear beto", "$crear/by-external-id/pay-later:ana/release beto"), servidor.atendidas.toList())
        assertEquals("Falta el permiso «abrir una cuenta».", detalleDePagarDespues(q.filas.value.single()))
    }

    @Test fun `P1 reintentar es de quien lo toco aunque entre otra persona antes de leer la fila`() = runBlocking {
        lasCrea()
        val q = cola()
        q.guardar(fila("ana", "ana").copy(estado = Estado.RECHAZADA))
        entraSinRed("beto")
        val discoLento = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        q.io = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { discoLento += block }
        }
        val reintento = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { q.reintentar("pay-later:ana") }
        entraSinRed("carla")
        q.io = Dispatchers.IO
        discoLento.remove().run()
        reintento.await()
        assertEquals(listOf("$crear beto"), servidor.atendidas.toList())
    }

    @Test fun `antes de soltar su sesion intenta subir lo suyo, y el plazo no retiene ni cancela`() = runBlocking {
        lasCrea()
        val q = cola().apply { io = Dispatchers.IO }
        q.guardar(fila("ana", "ana"))
        val inicio = System.nanoTime()
        q.vaciarAntesDeSoltar("staff-beto", plazoMs = 5_000)
        assertTrue("Lo de otra persona no se espera", servidor.atendidas.isEmpty())

        val llega = retener(crear)
        q.vaciarAntesDeSoltar("staff-ana", plazoMs = 300)
        assertTrue("Sale aunque el SERVIDOR no conteste", System.nanoTime() - inicio < 4_000_000_000)
        esperar(llega)
        soltar(crear)
        withTimeout(10_000) { q.filas.first { it.isEmpty() } }
        assertEquals("La que iba en camino terminó, una sola vez", listOf("$crear ana"), servidor.atendidas.toList())
    }

    @Test fun `P1 la que ya iba en camino al cerrar sesion espera su respuesta aunque la cola se detenga`() = runBlocking {
        lasCrea()
        val q = cola().apply { io = Dispatchers.IO }
        q.guardar(fila("ana", "ana"))
        val llega = retener(crear)
        q.start()
        esperar(llega)
        q.vaciarAntesDeSoltar("staff-ana", plazoMs = 200)
        q.stop()
        val salida = async(Dispatchers.IO) { q.vaciarAntesDeSoltar("staff-ana", plazoMs = 10_000) }
        delay(100)
        assertFalse("La que va en camino se espera", salida.isCompleted)
        soltar(crear)
        salida.await()
        assertTrue("La respuesta quedó anotada", q.filas.value.isEmpty())
        assertEquals(listOf("$crear ana"), servidor.atendidas.toList())
    }

    @Test fun `P1 lo de quien se va no hace fila detras de lo de otra persona`() = runBlocking {
        lasCrea()
        val q = cola().apply { io = Dispatchers.IO }
        q.guardar(fila("ana-1", "ana"))
        q.guardar(fila("ana-2", "ana", creada = 2))
        entraSinRed("beto")
        q.guardar(fila("beto", "beto", creada = 3))
        val llega = retener(crear)
        val pasada = async(Dispatchers.IO) { q.drenar() }
        esperar(llega)
        val laDeAna = soloEsaEspera(crear)
        q.vaciarAntesDeSoltar("staff-beto", plazoMs = 10_000)
        assertEquals("Subió la de Beto y la de Ana sigue esperando", listOf("pay-later:ana-1", "pay-later:ana-2"), q.filas.value.map { it.id })
        laDeAna.countDown()
        pasada.await()
        assertTrue(q.filas.value.isEmpty())
        assertEquals("Cada una, una sola vez", listOf("$crear ana", "$crear ana", "$crear beto"), servidor.atendidas.sorted())
    }

    @Test fun `lo de quien entra despues no espera al siguiente tic aunque la pasada anterior siga en camino`() = runBlocking {
        lasCrea()
        val q = cola().apply { io = Dispatchers.IO }
        q.guardar(fila("ana", "ana"))
        val llega = retener(crear)
        q.start()
        esperar(llega)
        q.stop()
        entraSinRed("beto")
        q.guardar(fila("beto", "beto", creada = 2))
        q.start()
        soltar(crear)
        withTimeout(10_000) { q.filas.first { it.isEmpty() } }
        q.stop()
        assertEquals(listOf("$crear ana", "$crear beto"), servidor.atendidas.sorted())
    }

    @Test fun `sin internet la caja lo intenta y no espera el plazo`() = runBlocking {
        val q = cola().apply { io = Dispatchers.IO }
        q.guardar(fila("ana", "ana"))
        hayRed = false
        val inicio = System.nanoTime()
        q.vaciarAntesDeSoltar("staff-ana", plazoMs = 30_000)
        assertTrue(System.nanoTime() - inicio < 10_000_000_000)
        assertEquals(listOf(Estado.PENDIENTE, 1), q.filas.value.single().let { listOf(it.estado, it.intentos) })
    }

    @Test fun `mientras le falte subir una cuenta, la sesion de Ana se conserva`() = runBlocking {
        val q = cola()
        val sinNada = mockk<PaymentSyncService> { coEvery { sinEnviarParaElRelevo() } returns 0; coEvery { enCaminoParaElRelevo() } returns 0 }
        val mesas = mockk<SyncOutbox> { coEvery { sinEnviarCount(any()) } returns 0; coEvery { enCaminoCount(any()) } returns 0 }
        val merma = mockk<WasteSyncCoordinator> { coEvery { faltaSubirDe(any()) } returns false }
        val memoria = MemoriaDelChecador(AlmacenEnMemoria()).apply { recordarAcceso("v1", "2468", persona("beto"), "sv-beto:1", "credencial-beto", epoca()) }
        suspend fun relevo() = paraElRelevo(sinNada, mesas, almacen, null, merma, memoria, null, q)
        assertEquals("No dejó nada", ParaElRelevo(), relevo())

        q.guardar(fila("ana", "ana"))
        assertEquals(listOf(true, false), listOf("ana", "beto").map { q.faltaSubirDe("staff-$it") })
        assertTrue("Al reabrir la app también", cola().faltaSubirDe("staff-ana"))
        assertEquals("Es lo único que dejó y conserva su sesión", ParaElRelevo(conservar = true), relevo())

        q.cambiar("pay-later:ana") { it.copy(estado = Estado.RECHAZADA) }
        assertFalse("Lo rechazado espera a una persona, no a su sesión", q.faltaSubirDe("staff-ana"))
    }
}

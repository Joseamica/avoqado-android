package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.tables.domain.CAMBIO_EN_CAMINO
import com.avoqado.pos.tables.domain.DESCUENTO_EN_CAMINO
import com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import com.avoqado.pos.tables.presentation.esperarHasta
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:dcc82294:D6: con el SERVIDOR sin contestar, el MESERO mueve, asigna, junta, divide por puesto, cancela, da cortesía o descuento, o cambia
 * los datos de la cuenta, y sale por «Mesas» en la barra. El envío termina igual; si falla por red queda en la cola, una vez; el plano dice
 * qué pasó; y lo que la pantalla ya cerrada iba a hacer después (regresar al plano, soltar la cuenta) no corre.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SalirDeLaMesaTest {
    private val venue = "venue-d6"
    private val sinRespuesta = java.net.SocketTimeoutException("sin respuesta")

    private inner class Mundo {
        val api = mockk<ApiService>()
        val sesion = TableSession()
        val encolados = mutableListOf<Pair<String, JsonObject>>()
        val enCola = mutableListOf<FilaDeLaOrden>()
        val disco: SecureStorage = coloresDeMesaEnMemoria()
        /** Cuántas peticiones salieron, y qué contesta el SERVIDOR a todas. */
        var peticiones = 0
        var contesta: suspend () -> Unit = {}
        private suspend fun atiende() { peticiones++; contesta() }
        /** Lo que pasa mientras se lee la cola, y en cuanto una fila quedó escrita (con su id). */
        var alLeerLaCola: () -> Unit = {}
        var alEncolar: (String) -> Unit = {}

        private val outbox = mockk<SyncOutbox>(relaxed = true).also { o ->
            every { o.deviceId } returns "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
            coEvery { o.trabajoEnCamino(any(), any()) } returns false
            coEvery { o.separacionEnCamino(any(), any()) } returns false
            coEvery { o.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
            coEvery { o.filasSinResolverDeLaOrden(any(), any()) } answers { alLeerLaCola(); enCola.toList() }
            coEvery { o.anotarHechoEnLinea(any(), any(), any()) } returns Unit
            coEvery { o.enqueue(venue, any(), any(), any()) } answers { encolados += secondArg<String>() to thirdArg<JsonObject>(); alEncolar(arg(3)); arg(3) }
        }
        val repo = TableServiceRepository(
            api, PayloadCache(mockk<CachedPayloadDao>(relaxed = true).also { dao -> coEvery { dao.get(any()) } returns null }), outbox, sesion, mockk(relaxed = true),
            TableRoundDraftStore(kotlin.io.path.createTempDirectory("salir-de-la-mesa").toFile()), disco,
        )

        /** Lo que quedó por leer, y se quita: así cada paso de la prueba ve sólo lo suyo. */
        fun avisos(): List<Pair<String, AvisosDeMesa.Tipo>> = sesion.avisos.lista.value.also(sesion.avisos::quitar).map { it.texto to it.tipo }

        init {
            val ok = SimpleSuccessResponse(success = true)
            coEvery { api.moveOrder(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.assignOrder(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.compWholeOrder(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.applyManualOrderDiscount(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.splitOrderBySeat(venue, any()) } coAnswers { atiende(); ok }
            coEvery { api.mergeOrders(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.cancelOrder(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.updateOrderDetails(venue, any(), any()) } coAnswers { atiende(); OrderDetailsResponse() }
        }
    }

    private class Accion(val intent: String, val siNo: String, val enCamino: String = CAMBIO_EN_CAMINO,
        val toca: suspend (TableServiceRepository, String, String) -> Result<Any>)

    private fun manual() = DescuentoManualDeMesa("PERCENTAGE", 10.0, "", java.util.UUID.randomUUID().toString())
    private val mover = Accion("MOVE_ORDER", "No se pudo mover la cuenta") { r, v, o -> r.moveOrder(v, o, "mesa-9") }
    private val asignar = Accion("ASSIGN_ORDER", "No se pudo asignar la cuenta") { r, v, o -> r.assignOrder(v, o, "ana") }
    private val nombre = Accion("UPDATE_DETAILS", "No se pudo actualizar la cuenta") { r, v, o -> r.updateOrderDetails(v, o, OrderDetailsRequest(name = "Lupita")) }
    private val dividir = Accion("SPLIT_BY_SEAT", "No se pudo dividir por puesto") { r, v, o -> r.splitOrderBySeat(v, o, listOf(1, 2)) }
    private val juntar = Accion("MERGE_ORDERS", "No se pudo fusionar") { r, v, o -> r.mergeOrders(v, o, "orden-2") }
    private val conIdPropio = listOf(mover, asignar, nombre, dividir,
        Accion("COMP_ORDER", "No se pudo dar la cortesía") { r, v, o -> r.compWholeOrder(v, o, "Cumpleaños") },
        Accion("APPLY_DISCOUNT", "No se pudo aplicar el descuento", DESCUENTO_EN_CAMINO) { r, v, o ->
            r.applyManualOrderDiscount(v, o, manual(), null, encolarSinRed = true, provisional = false) })
    private val todas = conIdPropio + juntar +
        Accion("CANCEL_ORDER", "No se pudo cancelar la cuenta") { r, v, o -> r.cancelOrder(v, o, "Se fueron") }

    /**
     * Toca [accion] con el SERVIDOR colgado, sale de la mesa y entonces el SERVIDOR hace [despues]. ¿Corrió lo que seguía en la pantalla?
     * Juntar y cancelar leen antes el disco en otro hilo: se espera de verdad. Y el SERVIDOR se suelta pase lo que pase: el envío ya no se
     * deja cancelar, y una prueba que falla a la mitad se quedaría esperándolo.
     */
    private fun TestScope.tocaYSale(m: Mundo, accion: Accion, enElAire: suspend () -> Unit = {}, porMesas: Boolean = true, despues: () -> Unit): Boolean {
        val colgado = CompletableDeferred<Unit>()
        var siguio = false
        val antes = m.peticiones
        m.contesta = { colgado.await(); despues() }
        try {
            val pantalla = launch { accion.toca(m.repo, venue, "orden-1"); siguio = true }
            esperarHasta("${accion.intent}: salir") { m.peticiones == antes + 1 }
            if (porMesas) pantalla.cancel() // «Mesas», en la barra de abajo
            val mientras = launch { enElAire() }
            esperarHasta("${accion.intent}: lo de mientras") { mientras.isCompleted }
            assertFalse("${accion.intent}: el envío sigue", pantalla.isCompleted)
            colgado.complete(Unit)
            esperarHasta("${accion.intent}: terminar") { pantalla.isCompleted }
        } finally { colgado.complete(Unit) }
        return siguio
    }

    private val enLaCola = listOf(SE_APLICARA_AL_SINCRONIZAR to AvisosDeMesa.Tipo.EN_LA_COLA)
    private val noSeSabe = listOf(NO_SE_PUDO_CONFIRMAR to AvisosDeMesa.Tipo.NEUTRAL)
    private fun Accion.dijoQueNo(motivo: String) = listOf("$siNo: $motivo" to AvisosDeMesa.Tipo.RECHAZO)

    @Test fun `sale con el SERVIDOR colgado - queda en la cola una vez, se avisa y la pantalla cerrada no sigue`() = runTest {
        for (a in todas) {
            val m = Mundo()
            assertFalse("${a.intent}: la pantalla cerrada no sigue", tocaYSale(m, a) { throw sinRespuesta })
            assertEquals(a.intent, listOf(a.intent), m.encolados.map { it.first })
            val aviso = m.sesion.avisos.lista.value.single()
            assertEquals(a.intent, venue to "orden-1", aviso.venueId to aviso.orderId)
            assertEquals(a.intent, enLaCola, m.avisos())
        }
    }

    @Test fun `sale y el SERVIDOR si lo hizo - nada en la cola, nada que avisar y la pantalla cerrada no sigue`() = runTest {
        for (a in todas) {
            val m = Mundo()
            assertFalse(a.intent, tocaYSale(m, a) {})
            assertTrue(a.intent, m.encolados.isEmpty())
            assertTrue(a.intent, m.avisos().isEmpty())
        }
    }

    @Test fun `sale y el SERVIDOR dice que no - no se encola y se avisa que y por que`() = runTest {
        for (a in todas) {
            val m = Mundo()
            assertFalse(a.intent, tocaYSale(m, a) { throw http(400, "La cuenta ya está pagada") })
            assertTrue(a.intent, m.encolados.isEmpty())
            assertEquals(a.dijoQueNo("La cuenta ya está pagada"), m.avisos())
        }
    }

    @Test fun `vuelve y toca otra vez con lo primero en el aire - no manda otro, y al resolverse ya puede`() = runTest {
        for (a in todas) {
            val m = Mundo()
            var segundo: Result<Any>? = null
            tocaYSale(m, a, enElAire = { segundo = a.toca(m.repo, venue, "orden-1") }) { throw sinRespuesta }
            assertEquals(a.intent, a.enCamino, segundo!!.exceptionOrNull()?.message)
            assertEquals("${a.intent}: una petición", 1, m.peticiones)
            assertEquals("${a.intent}: una fila", 1, m.encolados.size)
            m.contesta = {}
            assertTrue(a.intent, a.toca(m.repo, venue, "orden-1").isSuccess)
        }
    }

    @Test fun `entra otra persona mientras espera - no se guarda a su nombre y se avisa`() = runTest {
        for (a in todas) {
            val m = Mundo()
            m.sesion.sincronizarContexto("ana", venue)
            tocaYSale(m, a, enElAire = { m.sesion.sincronizarContexto("beto", venue) }) { throw sinRespuesta }
            assertTrue(a.intent, m.encolados.isEmpty())
            assertEquals(a.intent, noSeSabe, m.avisos()) // sin respuesta: quizá sí lo hizo
        }
    }

    /** Auditoría r2 #1: al entrar otra persona se rehace la navegación, pero la mesa vieja sigue viva sin que nadie la vea: su aviso se perdía. */
    @Test fun `entra otra persona sin pasar por Mesas - queda dicho lo que paso`() = runTest {
        for (a in todas) {
            val m = Mundo()
            m.sesion.sincronizarContexto("ana", venue)
            assertTrue(a.intent, tocaYSale(m, a, enElAire = { m.sesion.sincronizarContexto("beto", venue) }, porMesas = false) { throw sinRespuesta })
            assertTrue(a.intent, m.encolados.isEmpty())
            assertEquals(a.intent, noSeSabe, m.avisos())

            m.sesion.sincronizarContexto("ana", venue)
            tocaYSale(m, a, enElAire = { m.sesion.sincronizarContexto("beto", venue) }, porMesas = false) { throw http(400, "La cuenta ya está pagada") }
            assertEquals(a.dijoQueNo("La cuenta ya está pagada"), m.avisos())
        }
    }

    /** Auditoría r3 #1 y #2: con la mesa abierta también se deja; se quita cuando ella lo termina de enseñar (`AvisoAlSalirDeLaMesaTest`). */
    @Test fun `con la mesa abierta tambien se deja, por si nadie lo alcanza a leer`() = runTest {
        for (a in todas) {
            val m = Mundo()
            assertTrue(a.intent, tocaYSale(m, a, porMesas = false) { throw sinRespuesta })
            assertEquals(a.intent, enLaCola, m.avisos())
        }
    }

    /** Auditoría r5 #3: lo que se guarda se arma leyendo el disco, y la fila lleva a quien esté al escribirla. */
    @Test fun `entra otra persona mientras se arma lo que se guarda - no se guarda a su nombre`() = runTest {
        val m = Mundo()
        m.sesion.sincronizarContexto("ana", venue)
        val cortesia = Accion("COMP_ORDER", "") { r, v, o -> r.compWholeOrder(v, o, "Cumpleaños", listOf("i1")) }
        tocaYSale(m, cortesia) { m.alLeerLaCola = { m.sesion.sincronizarContexto("beto", venue) }; throw sinRespuesta }
        assertTrue(m.encolados.isEmpty())
        assertEquals(noSeSabe, m.avisos())
    }

    /** Al entrar otra persona se guarda primero su nombre, que es el que lleva la fila; la sesión de mesas se entera un instante después. */
    @Test fun `ya se guardó el nombre de otra persona y Mesas todavía no se entera - tampoco se guarda`() = runTest {
        for (a in todas) {
            val m = Mundo()
            m.sesion.sincronizarContexto("ana", venue)
            every { m.disco.userId } returns "ana"
            tocaYSale(m, a) { every { m.disco.userId } returns "beto"; throw sinRespuesta }
            assertTrue(a.intent, m.encolados.isEmpty())
            assertEquals(a.intent, noSeSabe, m.avisos())
        }
    }

    /** Auditoría r5 #5: encolar despierta el envío; con la red de vuelta, la fila sube antes de que exista su aviso. */
    @Test fun `sube en cuanto se guarda - no queda dicho que falta`() = runTest {
        for (a in todas) {
            val m = Mundo()
            m.alEncolar = m.sesion.avisos::seResolvio
            tocaYSale(m, a) { throw sinRespuesta }
            assertEquals(a.intent, 1, m.encolados.size)
            assertTrue(a.intent, m.avisos().isEmpty())
        }
    }

    @Test fun `cambia la sucursal mientras espera - ni se guarda ni se avisa en la otra`() = runTest {
        for (a in todas) {
            val m = Mundo()
            m.sesion.sincronizarContexto("ana", venue)
            tocaYSale(m, a, enElAire = { m.sesion.sincronizarContexto("ana", "otra") }) { throw sinRespuesta }
            assertTrue(a.intent, m.encolados.isEmpty())
            assertEquals("${a.intent}: es de la suya, y sólo ahí se dice", venue, m.sesion.avisos.lista.value.single().venueId)
        }
    }

    @Test fun `abierta sin red, y su apertura sube mientras espera - va con el id local que conoce la cola`() = runTest {
        for (a in conIdPropio) {
            val m = Mundo()
            m.sesion.start(TableSession.Active("t1", "5", "Patio", "orden-1", "orden-1", 1, 0, TableSession.Mode.ORDERING, isProvisional = true, localOrderId = "orden-1"))
            tocaYSale(m, a, enElAire = {
                m.sesion.promoteProvisional("orden-1", "o-real", "ORD-1", 2)
                m.sesion.estacionar(venue, m.sesion.current()!!)
            }) { throw sinRespuesta }
            val payload = m.encolados.single().second
            assertEquals(a.intent, "orden-1", payload["localOrderId"]?.jsonPrimitive?.content)
            assertNull(a.intent, payload["orderId"])
        }
    }

    // Sin esto, el viejo de la cola subiría después y ganaría: la cuenta terminaría en la mesa de antes.
    @Test fun `con otro igual esperando en la cola, el nuevo va detras aunque haya red`() = runTest {
        for (a in listOf(mover, asignar, nombre)) {
            val m = Mundo()
            m.enCola += FilaDeLaOrden("viejo", a.intent, "PENDING", null)
            assertTrue(a.intent, a.toca(m.repo, venue, "orden-1").isSuccess)
            assertEquals("${a.intent}: no se adelanta", 0, m.peticiones)
            assertEquals(listOf(a.intent), m.encolados.map { it.first })
            // Uno rechazado ya no va a subir: no estorba.
            m.enCola[0] = FilaDeLaOrden("viejo", a.intent, "REJECTED", null)
            a.toca(m.repo, venue, "orden-1")
            assertEquals(a.intent, 1, m.peticiones)
        }
    }

    @Test fun `con la red lenta, el nombre y en seguida los comensales salen los dos`() = runTest {
        val m = Mundo()
        val lenta = CompletableDeferred<Unit>()
        m.contesta = { lenta.await() }
        val resultados = mutableListOf<Boolean>()
        for (cambio in listOf(OrderDetailsRequest(name = "Lupita", notes = ""), OrderDetailsRequest(covers = 4), OrderDetailsRequest(covers = 5)))
            launch { resultados += m.repo.updateOrderDetails(venue, "orden-1", cambio).isSuccess }
        runCurrent()
        val salieron = m.peticiones
        lenta.complete(Unit); advanceUntilIdle()
        assertEquals("los comensales dos veces no", 2, salieron)
        assertEquals(listOf(false, true, true), resultados)
    }

    @Test fun `sale a medio juntar o dividir - la propina de toda la cuenta se olvida igual`() = runTest {
        for (a in listOf(juntar, dividir)) {
            val m = Mundo()
            tocaYSale(m, a) {}
            verify(exactly = 1) { m.disco.olvidarPropinaSinCobrar(venue, "orden-1") }
        }
    }

    @Test fun `con la pantalla abierta todo sigue como antes`() = runTest {
        for (a in todas) {
            val m = Mundo()
            m.contesta = { throw sinRespuesta }
            assertTrue(a.intent, a.toca(m.repo, venue, "orden-1").isSuccess)
            m.contesta = { throw http(400, "No") }
            m.encolados.clear()
            assertTrue(a.intent, a.toca(m.repo, venue, "orden-1").isFailure)
            assertTrue(a.intent, m.encolados.isEmpty())
        }
    }

    @Test fun `el aviso dice de que mesa es`() = runTest {
        val m = Mundo()
        coEvery { m.api.getTables(venue) } returns TablesResponse(data = listOf(DiningTable(id = "t5", number = "5", openOrders = listOf(OpenCheckSummary("orden-1")))))
        m.repo.refresh(venue).getOrThrow()
        tocaYSale(m, mover) { throw sinRespuesta }
        assertEquals("Mesa 5: $SE_APLICARA_AL_SINCRONIZAR", m.avisos().single().first)
        tocaYSale(m, mover) { throw http(400, "Esa mesa está ocupada") }
        assertEquals("Mesa 5: No se pudo mover la cuenta: Esa mesa está ocupada", m.avisos().single().first)
    }

    @Test fun `dos avisos antes de volver al plano - se leen los dos, y el repetido una vez`() {
        val m = Mundo()
        val plano = LectorDeAvisos(m.sesion.avisos)
        m.repo.avisarAlPlano("Mesa 5: movida"); m.repo.avisarAlPlano("Otra"); m.repo.avisarAlPlano("Otra")
        val falta = plano.pendiente { true }!!
        assertEquals("Mesa 5: movida\nOtra", falta.texto)
        plano.seDice(falta.avisos); plano.seLeyo()
        assertNull(plano.pendiente { true })
    }

    private fun http(codigo: Int, mensaje: String) =
        retrofit2.HttpException(retrofit2.Response.error<Any>(codigo, """{"message":"$mensaje"}""".toResponseBody()))
}

package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.FilaDeLaOrden
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.tables.domain.ENTRO_OTRA_PERSONA
import com.avoqado.pos.tables.domain.CAMBIO_EN_CAMINO
import com.avoqado.pos.tables.domain.CARGO_EN_CAMINO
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
        var alBuscarSuSeparacion: () -> Unit = {}
        val canjes = mutableListOf<RedeemPointsRequest>()

        private val outbox = mockk<SyncOutbox>(relaxed = true).also { o ->
            every { o.deviceId } returns "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
            coEvery { o.trabajoEnCamino(any(), any()) } returns false
            coEvery { o.separacionEnCamino(any(), any()) } answers { alBuscarSuSeparacion(); false }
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
            coEvery { api.compOrderItem(venue, any(), any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.voidOrderItem(venue, any(), any(), any()) } coAnswers { atiende(); VoidItemResponse() }
            coEvery { api.removeOrderDiscount(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.removeServiceCharge(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.applyOrderCoupon(venue, any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.redeemLoyaltyPoints(venue, any(), any()) } coAnswers { canjes += thirdArg<RedeemPointsRequest>(); atiende(); RedeemPointsResponse(data = RedeemPointsData(100, 10.0)) }
            coEvery { api.compWholeOrderEsperando(venue, any(), any(), any()) } coAnswers { atiende(); ok }
            coEvery { api.applyServiceCharge(venue, any(), any(), any(), any()) } coAnswers { atiende(); ok }
        }
    }

    private class Accion(val intent: String, val siNo: String, val enCamino: String = CAMBIO_EN_CAMINO,
        val toca: suspend (TableServiceRepository, String, String) -> Result<Any?>)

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

    /** hz:4df35876:D1: lo que va SÓLO en línea a propósito: nunca queda en la cola, pero el envío termina y se dice qué pasó. */
    private val soloEnLinea = listOf(
        Accion("cortesía de un producto", "No se pudo dar de cortesía") { r, v, o -> r.compItem(v, o, "i1", "Cumpleaños") },
        Accion("cancelar un producto", "No se pudo cancelar el producto") { r, v, o -> r.voidItemDeLaMesa(v, o, "i1", "Error de entrada") },
        Accion("quitar un descuento", "No se pudo quitar el descuento") { r, v, o -> r.removeOrderDiscount(v, o, "od1") },
        Accion("quitar un cobro por servicio", "No se pudo quitar el cobro") { r, v, o -> r.removeServiceCharge(v, o, "sc1") },
        Accion("cupón", "No se pudo aplicar el cupón") { r, v, o -> r.applyOrderCoupon(v, o, "CUMPLE20") },
        Accion("puntos", "No se pudo canjear los puntos") { r, v, o -> r.redeemLoyaltyPointsDeLaMesa(v, o, "lupita", 100, 10.0) },
        Accion("cortesía de la cuenta con PIN", "No se pudo dar la cortesía") { r, v, o -> r.cortesiaEnLinea(v, o, "Cumpleaños", 3, 45_000, "tok", 1) },
        Accion("cobro por servicio con PIN", "No se pudo aplicar el cobro", CARGO_EN_CAMINO) { r, v, o -> r.cargoEnLinea(v, o, "sc1", 4_500, "tok", 1) },
    )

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
            var segundo: Result<Any?>? = null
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

    // MARK: - Lo que va sólo en línea (hz:4df35876:D1)

    @Test fun `solo en linea - sale y no hay respuesta - no se encola, y se avisa que no se sabe`() = runTest {
        for (a in soloEnLinea) {
            val m = Mundo()
            assertFalse("${a.intent}: la pantalla cerrada no sigue", tocaYSale(m, a) { throw sinRespuesta })
            assertTrue(a.intent, m.encolados.isEmpty())
            val aviso = m.sesion.avisos.lista.value.single()
            assertEquals(a.intent, venue to "orden-1", aviso.venueId to aviso.orderId)
            assertEquals(a.intent, noSeSabe, m.avisos())
        }
    }

    @Test fun `solo en linea - sale y el SERVIDOR dice que no - se avisa que y por que`() = runTest {
        for (a in soloEnLinea) {
            val m = Mundo()
            assertFalse(a.intent, tocaYSale(m, a) { throw http(400, "La cuenta ya está pagada") })
            assertTrue(a.intent, m.encolados.isEmpty())
            assertEquals(a.dijoQueNo("La cuenta ya está pagada"), m.avisos())
        }
    }

    @Test fun `solo en linea - sale y el SERVIDOR si lo hizo - nada que avisar`() = runTest {
        for (a in soloEnLinea) {
            val m = Mundo()
            assertFalse(a.intent, tocaYSale(m, a) {})
            assertTrue(a.intent, m.avisos().isEmpty())
        }
    }

    @Test fun `solo en linea - vuelve y toca otra vez con lo primero en el aire - no manda otro, y al resolverse ya puede`() = runTest {
        for (a in soloEnLinea) {
            val m = Mundo()
            var segundo: Result<Any?>? = null
            tocaYSale(m, a, enElAire = { segundo = a.toca(m.repo, venue, "orden-1") }) { throw sinRespuesta }
            assertEquals(a.intent, a.enCamino, segundo!!.exceptionOrNull()?.message)
            assertEquals("${a.intent}: una petición", 1, m.peticiones)
            m.contesta = {}
            assertTrue(a.intent, a.toca(m.repo, venue, "orden-1").isSuccess)
        }
    }

    @Test fun `solo en linea - entra otra persona mientras espera - queda dicho lo que paso`() = runTest {
        for (a in soloEnLinea) for (porMesas in listOf(true, false)) {
            val m = Mundo()
            m.sesion.sincronizarContexto("ana", venue)
            tocaYSale(m, a, enElAire = { m.sesion.sincronizarContexto("beto", venue) }, porMesas = porMesas) { throw sinRespuesta }
            assertTrue(a.intent, m.encolados.isEmpty())
            assertEquals(a.intent, noSeSabe, m.avisos())
        }
    }

    /** Codex r2 #2: el envío ya no se corta al salir. Si entra otra persona antes de que salga, se iría con la sesión de ella. */
    @Test fun `solo en linea - entra otra persona antes de que salga la peticion - no se manda a su nombre`() = runTest {
        for (a in soloEnLinea.dropLast(2)) { // las dos con PIN ya llevan el sello de quien tocó
            val m = Mundo()
            m.sesion.sincronizarContexto("ana", venue)
            m.alBuscarSuSeparacion = { m.sesion.sincronizarContexto("beto", venue) }
            assertTrue(a.intent, a.toca(m.repo, venue, "orden-1").isFailure)
            assertEquals(a.intent, 0, m.peticiones)
            assertEquals(a.dijoQueNo(ENTRO_OTRA_PERSONA), m.avisos())
        }
    }

    /**
     * Codex r2 #1: el canje entró, se perdió la respuesta y el MESERO, con la cuenta ya releída, toca «Canjear» otra vez. Sale el MISMO canje con su
     * llave: el SERVIDOR contesta cómo quedó el primero y no gasta más puntos.
     */
    @Test fun `puntos - sin respuesta, el siguiente toque pregunta por ese canje y no hace otro`() = runTest {
        suspend fun Mundo.canjea(puntos: Int, version: Int) = repo.redeemLoyaltyPointsDeLaMesa(venue, "orden-1", "lupita", puntos, puntos / 100.0, version)
        val intermediario: () -> Unit = { throw http(429, "Too many requests") }
        for (seFue in listOf<() -> Unit>({ throw sinRespuesta }, { throw http(500, "Error") }, intermediario)) {
            val m = Mundo()
            m.contesta = { seFue() }
            assertTrue(m.canjea(500, 3).isFailure)
            assertTrue(m.canjea(200, 4).isFailure) // sigue sin saberse
            m.contesta = { throw http(403, "Sin permiso") } // la puerta no dice nada del primero
            assertTrue(m.canjea(200, 4).isFailure)
            m.contesta = {}
            assertTrue(m.canjea(200, 4).isSuccess)
            assertEquals("cuatro veces el mismo", 1, m.canjes.toSet().size)
            assertEquals(500 to 3, m.canjes.first().let { it.points to it.expectedVersion })
            assertTrue(m.canjea(200, 4).isSuccess) // ya se supo: éste es otro
            assertEquals(200 to 4, m.canjes.last().let { it.points to it.expectedVersion })
            assertEquals(2, m.canjes.map { it.httpOperation!!.id }.toSet().size)
        }
    }

    @Test fun `puntos - lo que ya se sabe, lo de otra persona o una recompensa quitada no se repite`() = runTest {
        suspend fun Mundo.canjea(clienta: String = "lupita") = repo.redeemLoyaltyPointsDeLaMesa(venue, "orden-1", clienta, 500, 5.0, 3)
        val conRecibo = retrofit2.HttpException(retrofit2.Response.error<Any>(409, """{"message":"La cuenta cambió","code":"LOYALTY_OFFER_CHANGED","httpOperation":{"outcome":"REJECTED"}}""".toResponseBody()))
        for ((que, entre) in listOf<Pair<String, suspend (Mundo) -> Unit>>(
            "el SERVIDOR dijo que no" to { m -> m.contesta = { throw conRecibo }; m.canjea() },
            "entró otra persona" to { m -> m.contesta = { throw sinRespuesta }; m.canjea(); m.sesion.sincronizarContexto("beto", venue) },
            "se quitó la recompensa" to { m -> m.contesta = { throw sinRespuesta }; m.canjea(); m.contesta = {}; m.repo.removeOrderDiscount(venue, "orden-1", "od1") },
            "era de otra clienta" to { m -> m.contesta = { throw sinRespuesta }; m.canjea("ana") },
            "sin permiso y nada pendiente" to { m -> m.contesta = { throw http(403, "Sin permiso") }; m.canjea() },
        )) {
            val m = Mundo()
            m.sesion.sincronizarContexto("ana", venue)
            entre(m)
            m.contesta = {}
            assertTrue(que, m.canjea().isSuccess)
            assertEquals(que, 2, m.canjes.map { it.httpOperation!!.id }.toSet().size)
        }
    }

    /** Regalarlo y cancelarlo a la vez no tiene sentido, y el segundo se mandaría sobre una cuenta que ya no es la que se ve. */
    @Test fun `el mismo producto no se regala y se cancela a la vez, dos distintos si`() = runTest {
        val m = Mundo()
        val (regalar, cancelar) = soloEnLinea
        var otro: Result<Any?>? = null
        tocaYSale(m, regalar, enElAire = { otro = cancelar.toca(m.repo, venue, "orden-1") }) {}
        assertEquals(CAMBIO_EN_CAMINO, otro!!.exceptionOrNull()?.message)
        assertEquals(1, m.peticiones)
        val lento = CompletableDeferred<Unit>()
        m.contesta = { lento.await() }
        val dos = listOf("i1", "i2").map { launch { m.repo.compItem(venue, "orden-1", it, "Cumpleaños") } }
        runCurrent()
        val salieron = m.peticiones
        lento.complete(Unit); advanceUntilIdle()
        assertEquals(3, salieron)
        assertTrue(dos.all { it.isCompleted })
    }

    /** Pedidos tiene su propio tope (15 s) y dice lo suyo en su pantalla: ni se le alarga la espera ni deja avisos en el plano de Mesas. */
    @Test fun `Pedidos cancela un producto o canjea - al cortarse se corta, y el plano no dice nada`() = runTest {
        for ((que, toca) in listOf<Pair<String, suspend (TableServiceRepository) -> Any?>>(
            "cancelar" to { r -> r.voidItem(venue, "orden-1", "i1", "Error", 4) },
            "canjear" to { r -> r.redeemLoyaltyPoints(venue, "orden-1", "lupita", 100, 10.0, 4, java.util.UUID.randomUUID().toString()) })) {
            val m = Mundo()
            val colgado = CompletableDeferred<Unit>()
            m.contesta = { colgado.await() }
            try {
                val pantalla = launch { toca(m.repo) }
                runCurrent()
                assertEquals(que, 1, m.peticiones)
                pantalla.cancel(); runCurrent()
                assertTrue("$que: se corta", pantalla.isCompleted)
            } finally { colgado.complete(Unit) }
            m.contesta = { throw sinRespuesta }
            toca(m.repo)
            assertTrue(que, m.avisos().isEmpty())
        }
    }

    private fun http(codigo: Int, mensaje: String) =
        retrofit2.HttpException(retrofit2.Response.error<Any>(codigo, """{"message":"$mensaje"}""".toResponseBody()))
}

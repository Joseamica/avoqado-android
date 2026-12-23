package com.avoqado.pos.printing.data

import com.avoqado.pos.core.data.lan.ClienteDeComandas
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsComandaItem
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.lan.LanPeer
import com.avoqado.pos.core.data.lan.RachaSinAcuse
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** La caja guarda ANTES de empujar, empuja en paralelo y sólo borra lo acusado (etapa 3 del KDS, 3.5, D5/D7). */
class EntregaPorWifiTest {

    private val pantallaBarra = LanPeer("cpad", "10.0.0.5", 9000, kdsStations = setOf("st_barra"))
    private val rachaDeLaCaja = RachaSinAcuse()
    private val transporte = mockk<TransporteLan> {
        every { deviceId } returns "tablet-1"
        every { racha } returns rachaDeLaCaja
        every { peers } returns MutableStateFlow(listOf(pantallaBarra))
        every { pantallasDe("st_barra") } returns listOf(pantallaBarra)
        every { pantallasDe("st_postres") } returns emptyList()
        every { refrescarPeers() } returns false // sin servicios conocidos: nada que re-resolver
    }
    private val dao = mockk<EntregasKdsPendientesDao>(relaxed = true)
    private val cliente = mockk<ClienteDeComandas>()
    private val entrega = EntregaPorWifi(transporte, dao, cliente)

    private fun mensaje(station: String) = KdsComanda(
        venueId = "venue-1", deviceId = "tablet-1", sourceKey = "sale:ext-1:$station", stationId = station,
        orderNumber = "1234", orderType = "En tienda", createdAtMillis = 1, items = emptyList(),
    )
    private val trabajo = TrabajoPendiente(
        planes = emptyList(), config = PrintConfig(), orderNumber = "1234", orderType = "En tienda",
        serverName = null, comboNames = emptyMap(), venueId = "venue-1", orderId = null,
    )

    @Test
    fun `P1 la entrega se guarda ANTES de empujar y la acusada se borra`() = runTest {
        val guardada = slot<EntregaKdsPendienteEntity>()
        coEvery { dao.guardar(capture(guardada)) } returns Unit
        coEvery { cliente.entregar(pantallaBarra, any(), any()) } returns true

        val acusadas = entrega.entregar(listOf(EntregaKds(mensaje("st_barra"), trabajo)), ahora = 42L)

        assertEquals(setOf("st_barra"), acusadas)
        coVerifyOrder {
            dao.guardar(any())
            cliente.entregar(pantallaBarra, any(), any())
            dao.borrar("sale:ext-1:st_barra|")
        }
        assertEquals("sale:ext-1:st_barra|", guardada.captured.entregaId)
        assertEquals("sale:ext-1:st_barra", guardada.captured.sourceKey)
        assertEquals("venue-1", guardada.captured.venueId)
        assertEquals(42L, guardada.captured.creadaEnMillis)
    }

    /** 3.5, D11: cada entrega cuenta en la racha — por ESTACIÓN; tres seguidas sin acuse la dejan «sin alcance». */
    @Test
    fun `P1 cada entrega alimenta la racha - tres sin acuse dejan la estacion sin alcance y un acuse la limpia`() = runTest {
        coEvery { cliente.entregar(pantallaBarra, any(), any()) } returns false
        val ambas = listOf(EntregaKds(mensaje("st_barra"), trabajo), EntregaKds(mensaje("st_postres"), trabajo))

        repeat(2) { entrega.entregar(ambas) }
        assertEquals(emptySet<String>(), rachaDeLaCaja.sinAlcance.value)
        entrega.entregar(ambas)
        assertEquals(setOf("st_barra", "st_postres"), rachaDeLaCaja.sinAlcance.value)

        coEvery { cliente.entregar(pantallaBarra, any(), any()) } returns true
        entrega.entregar(ambas)
        assertEquals(setOf("st_postres"), rachaDeLaCaja.sinAlcance.value)
    }

    @Test
    fun `sin acuse la fila se queda (la borra el despachador cuando el papel ya salio)`() = runTest {
        coEvery { cliente.entregar(any(), any(), any()) } returns false
        assertEquals(emptySet<String>(), entrega.entregar(listOf(EntregaKds(mensaje("st_barra"), trabajo))))
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    @Test
    fun `impresora mas pantalla (sin trabajo de respaldo) se empuja pero no se guarda`() = runTest {
        coEvery { cliente.entregar(any(), any(), any()) } returns true
        assertEquals(setOf("st_barra"), entrega.entregar(listOf(EntregaKds(mensaje("st_barra"), trabajoDeRespaldo = null))))
        coVerify(exactly = 0) { dao.guardar(any()) }
    }

    @Test
    fun `P1 sin ningun servicio conocido no se espera nada - sin acuse al instante`() = runTest {
        val acusadas = entrega.entregar(listOf(EntregaKds(mensaje("st_postres"), trabajo)))
        assertEquals(emptySet<String>(), acusadas)
        assertEquals("sin nadie a quien preguntar no se espera", 0L, currentTime)
        coVerify(exactly = 0) { cliente.entregar(any(), any(), any()) }
    }

    /**
     * QA D1 (29-sep): la caja conocía la pantalla desde ANTES de que abriera su Tablero, y NSD no avisa el `kds=` nuevo.
     * Sin pantalla para la estación, la entrega pide re-resolver lo conocido y espera a que aparezca; lo esperado sale del
     * presupuesto del envío (1.5 s en total, D5). Tiempo real: el presupuesto se mide con el reloj de verdad.
     */
    @Test
    fun `P1 sin pantalla para la estacion re-resuelve y entrega si la pantalla aparece dentro de la espera`() = runBlocking {
        val prueba = this
        val peers = MutableStateFlow(emptyList<LanPeer>())
        every { transporte.peers } returns peers
        every { transporte.pantallasDe("st_barra") } answers { peers.value.filter { "st_barra" in it.kdsStations } }
        every { transporte.refrescarPeers() } answers {
            prueba.launch { delay(300); peers.value = listOf(pantallaBarra) } // el re-resolve trae el TXT nuevo
            true
        }
        val presupuesto = slot<Long>()
        coEvery { cliente.entregar(pantallaBarra, any(), capture(presupuesto)) } returns true

        assertEquals(setOf("st_barra"), entrega.entregar(listOf(EntregaKds(mensaje("st_barra"), trabajo))))
        assertTrue(
            "lo esperado sale del presupuesto del envio: ${presupuesto.captured}",
            presupuesto.captured <= ClienteDeComandas.PRESUPUESTO_MS - 300,
        )
    }

    /**
     * M4 (revisión del QA D1): si re-resolver ya se comió el presupuesto entero (el monitor del transporte tardó más de 1.5 s),
     * el envío no recibe un plazo ≤ 0 — `soTimeout = 0` es infinito — sino 1 ms.
     */
    @Test
    fun `P1 M4 si el refresco ya gasto todo el presupuesto el envio recibe al menos 1 ms`() = runBlocking {
        var resuelto = false
        every { transporte.pantallasDe("st_barra") } answers { if (resuelto) listOf(pantallaBarra) else emptyList() }
        every { transporte.refrescarPeers() } answers { Thread.sleep(ClienteDeComandas.PRESUPUESTO_MS + 100); resuelto = true; true }
        val presupuesto = slot<Long>()
        coEvery { cliente.entregar(pantallaBarra, any(), capture(presupuesto)) } returns true

        assertTrue(entrega.empujar(mensaje("st_barra")))

        assertEquals(1L, presupuesto.captured)
    }

    /** Si ni así aparece, se rinde al segundo: la espera más el envío nunca pasan de 1.5 s (ahí sale el papel). */
    @Test
    fun `P1 si la pantalla no aparece se rinde al segundo, dentro del presupuesto`() = runTest {
        every { transporte.refrescarPeers() } returns true

        val acusadas = entrega.entregar(listOf(EntregaKds(mensaje("st_postres"), trabajo)))

        assertEquals(emptySet<String>(), acusadas)
        assertEquals(EntregaPorWifi.ESPERA_AL_REFRESCAR_MS, currentTime)
        assertTrue(EntregaPorWifi.ESPERA_AL_REFRESCAR_MS < ClienteDeComandas.PRESUPUESTO_MS)
        verify(exactly = 1) { transporte.refrescarPeers() }
        coVerify(exactly = 0) { cliente.entregar(any(), any(), any()) }
    }

    @Test
    fun `varias pantallas de la misma estacion - basta UN acuse, y van en paralelo`() = runTest {
        val otra = LanPeer("ipad", "10.0.0.6", 9001, kdsStations = setOf("st_barra"))
        every { transporte.pantallasDe("st_barra") } returns listOf(pantallaBarra, otra)
        // La PRIMERA pantalla espera a que la SEGUNDA conteste: una implementación secuencial se cuelga (y `runTest` la
        // corta en rojo); sólo en paralelo se abre la puerta.
        val puerta = CompletableDeferred<Unit>()
        coEvery { cliente.entregar(pantallaBarra, any(), any()) } coAnswers { puerta.await(); false }
        coEvery { cliente.entregar(otra, any(), any()) } coAnswers { puerta.complete(Unit); true }

        assertEquals(setOf("st_barra"), entrega.entregar(listOf(EntregaKds(mensaje("st_barra"), trabajo))))
    }

    // MARK: - hz:74e85c6b:D2: papel y pantalla son dos obligaciones

    /**
     * Lo que la ronda guardó por adelantado no se escribe otra vez: si entre tanto cancelaron la cuenta, su copia ya no está, y el
     * segundo guardado (`REPLACE`) la revivía (Codex plan r1 #3). Lo que no se pudo guardar antes, sí.
     */
    @Test
    fun `P1 guardar dice cuales quedaron en disco y entregar no reescribe las que ya estaban`() = runTest {
        val barra = EntregaKds(mensaje("st_barra"), trabajo)
        val postres = EntregaKds(mensaje("st_postres"), trabajo)
        val escritas = mutableListOf<String>()
        var discoLleno = true
        coEvery { dao.guardar(any()) } coAnswers {
            val fila = firstArg<EntregaKdsPendienteEntity>()
            if (discoLleno && fila.stationId == "st_postres") throw IllegalStateException("disco lleno")
            escritas += fila.stationId
        }
        coEvery { cliente.entregar(any(), any(), any()) } returns false

        val enDisco = entrega.guardar(listOf(barra, postres, EntregaKds(mensaje("st_cocina"), null)))
        assertEquals(setOf("sale:ext-1:st_barra|"), enDisco)
        discoLleno = false
        entrega.entregar(listOf(barra, postres), yaGuardadas = enDisco)

        assertEquals("Barra una vez, Postres en el segundo intento", listOf("st_barra", "st_postres"), escritas)
    }

    private val planDeBarra = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
    private fun porProducto(m: KdsComanda) = m.copy(preparationVersion = 1)

    /** El papel que sale después (la libreta, «Volver a imprimir») deja lo mismo que el que sale en vivo. */
    @Test
    fun `P1 cerrarPorPapel deja sin papel la de por producto y borra la de un solo Listo`() = runTest {
        fun fila(id: String, m: KdsComanda) = EntregaKdsPendienteEntity(
            entregaId = id, sourceKey = m.sourceKey, venueId = "venue-1", stationId = "st_barra", mensajeJson = KdsLanProtocol.encode(m),
            trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(planes = listOf(planDeBarra))), creadaEnMillis = 1,
        )
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("v0", mensaje("st_barra")), fila("v1", porProducto(mensaje("st_barra"))))

        assertEquals(listOf("v0", "v1"), entrega.cerrarPorPapel("venue-1", "1234", listOf(planDeBarra)).map { it.entregaId })

        coVerify(exactly = 1) { dao.borrar("v0") }
        coVerify(exactly = 1) { dao.borrar(any()) }
        coVerify(exactly = 1) { dao.soltarConTrabajo("v1", match { Json.decodeFromString(TrabajoPendiente.serializer(), it).planes.isEmpty() }, any()) }

        coEvery { dao.soltarConTrabajo(any(), any(), any()) } throws IllegalStateException("disco lleno")
        assertEquals(
            "hz:nube0000:na45839e: la hoja ya salió aunque la base no lo deje anotar",
            listOf("v0", "v1"), entrega.cerrarPorPapel("venue-1", "1234", listOf(planDeBarra)).map { it.entregaId },
        )
    }

    /** Sólo las guardadas tienen fila: la de impresora + pantalla (sin trabajo de respaldo) nunca se escribió. */
    @Test
    fun `cerrar borra las filas de ese despacho`() = runTest {
        entrega.cerrar(listOf(EntregaKds(mensaje("st_barra"), trabajo), EntregaKds(mensaje("st_postres"), null)))
        coVerify(exactly = 1) { dao.borrar("sale:ext-1:st_barra|") }
        coVerify(exactly = 1) { dao.borrar(any()) }
    }

    @Test
    fun `entregaId es el folio mas los renglones del plan, ordenados`() {
        val plan = TicketPlan(
            "st_cocina", false,
            listOf(ConsolidatedLine("Taco", 2, emptyList(), null, listOf("oi_3", "oi_1")), ConsolidatedLine("Sopa", 1, emptyList(), null, listOf("oi_2"))),
        )
        val e = EntregaKds(mensaje("st_cocina").copy(sourceKey = "round:r1:st_cocina"), trabajo.copy(planes = listOf(plan)))
        assertEquals("round:r1:st_cocina|oi_1,oi_2,oi_3", e.entregaId)
        assertEquals(null, EntregaKds(mensaje("st_cocina"), trabajoDeRespaldo = null).entregaId)
    }

    /** N1: dos cursos de una ronda van al MISMO folio; cada uno es su propia entrega y su propia fila. */
    @Test
    fun `P1 dos cursos de la misma ronda se guardan como DOS entregas`() = runTest {
        coEvery { cliente.entregar(any(), any(), any()) } returns false
        val guardadas = mutableListOf<EntregaKdsPendienteEntity>()
        coEvery { dao.guardar(capture(guardadas)) } returns Unit
        fun curso(oi: String) = EntregaKds(
            mensaje("st_barra").copy(sourceKey = "round:r1:st_barra"),
            trabajo.copy(planes = listOf(TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf(oi)))))),
        )

        entrega.entregar(listOf(curso("oi_1")))
        entrega.entregar(listOf(curso("oi_2")))

        assertEquals(listOf("round:r1:st_barra|oi_1", "round:r1:st_barra|oi_2"), guardadas.map { it.entregaId })
        assertEquals(listOf("round:r1:st_barra", "round:r1:st_barra"), guardadas.map { it.sourceKey })
    }

    /** N2: el despacho vivo suelta la fila cuyo papel no salió; sólo las guardadas (con trabajo de respaldo). */
    @Test
    fun `soltar pone la hora en las entregas guardadas`() = runTest {
        entrega.soltar(listOf(EntregaKds(mensaje("st_barra"), trabajo), EntregaKds(mensaje("st_postres"), null)), ahora = 99L)
        coVerify(exactly = 1) { dao.soltar("sale:ext-1:st_barra|", 99L) }
        coVerify(exactly = 1) { dao.soltar(any(), any()) }
    }

    /**
     * D28: la hoja ya salió por la libreta. Sólo pierde su papel la fila de esa orden y esa estación cuyos renglones salieron
     * TODOS; las demás no se tocan. Y queda en memoria para el replay.
     */
    @Test
    fun `P1 D28 quitarPapel deja sin papel solo las filas cuyos renglones salieron todos en su estacion`() = runTest {
        fun plan(station: String, vararg ids: String) = TicketPlan(station, false, ids.map { ConsolidatedLine("Café", 1, emptyList(), null, listOf(it)) })
        fun fila(id: String, orden: String, plan: TicketPlan) = EntregaKdsPendienteEntity(
            entregaId = id, sourceKey = "sale:ext-1:${plan.stationId}", venueId = "venue-1", stationId = plan.stationId!!, mensajeJson = "{}",
            trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(orderNumber = orden, planes = listOf(plan))),
            creadaEnMillis = 1,
        )
        val salio = trabajo.copy(planes = listOf(plan("st_barra", "oi_2")))
        val aMedias = trabajo.copy(planes = listOf(plan("st_barra", "oi_2", "oi_5")))
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila("salio", "1234", plan("st_barra", "oi_2")),
            fila("a-medias", "1234", plan("st_barra", "oi_2", "oi_5")),
            fila("otra-orden", "9999", plan("st_barra", "oi_2")),
            fila("otra-estacion", "1234", plan("st_postres", "oi_2")),
        )
        val trabajoJson = slot<String>()
        coEvery { dao.soltarConTrabajo("salio", capture(trabajoJson), any()) } returns 1

        assertEquals(false, entrega.quitarPapel("venue-1", "1234", listOf(plan("st_barra", "oi_2"))))

        coVerify(exactly = 1) { dao.soltarConTrabajo(any(), any(), any()) }
        assertEquals(trabajo, Json.decodeFromString(TrabajoPendiente.serializer(), trabajoJson.captured))
        assertTrue(entrega.papelYaSalio(salio))
        assertEquals(false, entrega.papelYaSalio(aMedias))
    }

    /** hz:ffa5d034:D2 (Codex r4 #2): se pregunta por la fila de ese papel exacto. Si la base no deja leer, no hay quien lo rescate. */
    @Test
    fun `P1 tieneFila solo si la base trae ese mismo papel`() = runTest {
        val plan = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
        coEvery { dao.delVenue("venue-1") } returns listOf(
            EntregaKdsPendienteEntity(
                entregaId = "e", sourceKey = "sale:ext-1:st_barra", venueId = "venue-1", stationId = "st_barra", mensajeJson = "{}",
                trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(orderNumber = "1234", planes = listOf(plan))), creadaEnMillis = 1,
            ),
        )
        assertTrue(entrega.tieneFila("venue-1", "1234", plan))
        assertEquals(false, entrega.tieneFila("venue-1", "9999", plan))
        assertEquals(false, entrega.tieneFila("venue-1", "1234", plan.copy(stationId = "st_cocina")))
        coEvery { dao.delVenue("venue-1") } throws IllegalStateException("disco ocupado")
        assertEquals(false, entrega.tieneFila("venue-1", "1234", plan))
    }

    private fun hoja(estacion: String, vararg ids: String) = TicketPlan(estacion, false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, ids.toList())))
    /** Barra y Postres son «sólo pantalla»: su hoja es de respaldo. Mixta tiene impresora y pantalla: su hoja es propia. */
    private val estaciones = PrintConfig(stations = listOf(
        StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true), StationInfo(id = "st_postres", name = "Postres", hasKitchenDisplay = true),
        StationInfo(id = "st_mixta", name = "Mixta", printerId = "pr_1", hasKitchenDisplay = true),
    ))
    private fun filaDe(plan: TicketPlan, mensajeJson: String) = EntregaKdsPendienteEntity(
        entregaId = "round:r:${plan.stationId}|${plan.lines.flatMap { it.orderItemIds }}", sourceKey = "round:r:${plan.stationId}", venueId = "venue-1",
        stationId = plan.stationId!!, mensajeJson = mensajeJson,
        trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(planes = listOf(plan), config = estaciones)), creadaEnMillis = 1,
    )

    /** hz:74e85c6b:D2: la hoja de respaldo que se va a imprimir sobra si su pantalla ya recibió TODOS sus renglones, de esa misma orden. */
    @Test
    fun `P1 yaEnSuPantalla solo si su pantalla recibio todos los renglones de esa hoja`() = runTest {
        val tabla = EntregasEnMemoria()
        listOf(
            filaDe(hoja("st_barra", "oi_1"), ""), filaDe(hoja("st_barra", "oi_2"), ""), filaDe(hoja("st_barra", "oi_3"), "{}"), filaDe(hoja("st_postres", "oi_4"), ""),
            filaDe(hoja("st_mixta", "oi_5"), ""),
        ).forEach { tabla.guardar(it) }
        val entrega = EntregaPorWifi(transporte, tabla, cliente)
        suspend fun ya(plan: TicketPlan, orden: String = "1234") = entrega.yaEnSuPantalla("venue-1", orden, plan)

        assertEquals(true, ya(hoja("st_barra", "oi_1", "oi_2")))
        assertEquals("todavía no recibe uno", false, ya(hoja("st_barra", "oi_1", "oi_3")))
        assertEquals("la recibió otra estación", false, ya(hoja("st_barra", "oi_4")))
        assertEquals("es de otra orden", false, ya(hoja("st_barra", "oi_1"), orden = "9999"))
        assertEquals("su hoja no era de respaldo: se debe aunque su pantalla la tenga", false, ya(hoja("st_mixta", "oi_5")))
        assertEquals("sin renglones no hay con qué comparar", false, ya(hoja("st_barra")))
        tabla.fallaDelVenue = true
        assertEquals("sin poder leer no se sabe", null, ya(hoja("st_barra", "oi_1")))
    }

    /** Codex código r2 #6: alguien puede estar por imprimir esa hoja. La propia, en cambio, sí termina: ya salió y su pantalla la tiene. */
    @Test
    fun `P1 decidir el papel no borra la prueba de que su pantalla la tiene`() = runTest {
        val respaldo = hoja("st_barra", "oi_1")
        val propia = hoja("st_mixta", "oi_5")
        coEvery { dao.delVenue("venue-1") } returns listOf(filaDe(respaldo, ""), filaDe(propia, ""))

        entrega.quitarPapel("venue-1", "1234", listOf(respaldo, propia))
        entrega.cerrarPorPapel("venue-1", "1234", listOf(respaldo))

        coVerify(exactly = 1) { dao.borrar(any()) }
        coVerify(exactly = 1) { dao.borrar(filaDe(propia, "").entregaId) }
        coVerify(exactly = 0) { dao.soltarConTrabajo(any(), any(), any()) }
    }

    /** Codex código r2 #5: si la app se cerraba entre escribirla y borrarla, la comanda de una ronda ya descartada llegaba a la cocina. */
    @Test
    fun `P1 la copia de una ronda ya resuelta no se escribe, ni si la resuelven mientras se escribe`() = runTest {
        val cola = mockk<SyncOutbox> { every { seDioPorResuelta(any()) } returns true }
        val conCola = EntregaPorWifi(transporte, dao, cliente, cola)
        assertEquals(emptySet<String>(), conCola.guardar(listOf(EntregaKds(mensaje("st_barra"), trabajo))))
        coVerify(exactly = 0) { dao.guardar(any()) }

        every { cola.seDioPorResuelta(any()) } returnsMany listOf(false, true)
        assertEquals(emptySet<String>(), conCola.guardar(listOf(EntregaKds(mensaje("st_barra"), trabajo))))
        coVerifyOrder { dao.guardar(any()); dao.borrarDeLaRonda("venue-1", "sale:ext-1:st_barra") } // la que su pantalla ya tenga se queda
    }

    /** Codex código r1 #9: una de un solo «Listo» no se parte. Si no cabe en una línea ninguna pantalla la va a recibir, y nadie lo promete. */
    @Test
    fun `P1 leLlegaSola solo si su copia espera a su pantalla y cabe por el WiFi`() = runTest {
        val plan = hoja("st_barra", "oi_1")
        fun copia(version: Int, notas: Int) = KdsLanProtocol.encode(mensaje("st_barra").copy(
            preparationVersion = version, items = List(2) { KdsComandaItem("$it", "Café", 1, notes = "x".repeat(notas)) },
        ))
        suspend fun llega(mensajeJson: String): Boolean {
            coEvery { dao.delVenue("venue-1") } returns listOf(filaDe(plan, mensajeJson))
            return entrega.leLlegaSola("venue-1", "1234", plan)
        }

        assertEquals(true, llega(copia(version = 0, notas = 10)))
        assertEquals("entera no cabe", false, llega(copia(version = 0, notas = 40_000)))
        assertEquals("por producto sí se parte", true, llega(copia(version = 1, notas = 40_000)))
        assertEquals("ya la tiene: no la espera nadie", false, llega(""))
        assertEquals("ilegible", false, llega("{roto"))
        assertEquals("no es de esta orden", false, entrega.leLlegaSola("venue-1", "9999", plan))
        coEvery { dao.delVenue("venue-1") } throws IllegalStateException("disco ocupado")
        assertEquals(false, entrega.leLlegaSola("venue-1", "1234", plan))
    }

    /** Ya la tiene su pantalla: no hay quien espere esa fila. */
    @Test
    fun `P1 la que ya tiene su pantalla no cuenta como pendiente de ella`() = runTest {
        val plan = hoja("st_barra", "oi_2")
        coEvery { dao.delVenue("venue-1") } returns listOf(filaDe(plan, ""))
        assertEquals(false, entrega.tieneFila("venue-1", "1234", plan))
    }

    /** hz:74e85c6b:D2: como las nombra el aviso, por folio y estación; deban papel o no, y sin las que su pantalla ya tiene. */
    @Test
    fun `P1 esperanSuPantalla dice folio y estacion de lo que su pantalla no ha recibido`() = runTest {
        val config = PrintConfig(stations = listOf(StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true), StationInfo(id = "st_postres", name = "Postres", hasKitchenDisplay = true)))
        fun fila(plan: TicketPlan, mensajeJson: String, orden: String, conPapel: Boolean) = filaDe(plan, mensajeJson).copy(
            trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(orderNumber = orden, planes = if (conPapel) listOf(plan) else emptyList(), config = config)),
        )
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila(hoja("st_barra", "oi_1"), "{}", "1234", conPapel = false),
            fila(hoja("st_postres", "oi_2"), "{}", "1234", conPapel = true),
            fila(hoja("st_barra", "oi_3"), "", "77", conPapel = true),
            fila(hoja("st_barra", "oi_4"), "{}", "88", conPapel = false).copy(trabajoJson = "{roto"),
        )
        assertEquals(setOf("1234" to "Barra", "1234" to "Postres"), entrega.esperanSuPantalla("venue-1"))
        coEvery { dao.delVenue("venue-1") } throws IllegalStateException("disco ocupado")
        assertEquals("sin poder leer no se sabe", null, entrega.esperanSuPantalla("venue-1"))
    }

    /** D28 (Codex código r1 #1): si la base no deja escribir (o leer), lo que salió queda en memoria para el replay. */
    @Test
    fun `P1 D28 si la base tropieza al quitar el papel lo cubre la memoria y dice que tropezo`() = runTest {
        val salio = trabajo.copy(planes = listOf(TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))))
        coEvery { dao.delVenue("venue-1") } throws IllegalStateException("disco ocupado")

        assertEquals(true, entrega.quitarPapel("venue-1", "1234", salio.planes))

        assertTrue(entrega.papelYaSalio(salio))
        assertEquals(false, entrega.papelYaSalio(salio.copy(orderNumber = "9999")))
    }

    /** D28 (Codex código r2 #7): la memoria guarda a lo más [EntregaPorWifi.TOPE_DE_PAPELES]; con el tope lleno sale la más vieja. */
    @Test
    fun `P1 D28 la memoria de lo que salio tiene tope y suelta lo mas viejo`() = runTest {
        coEvery { dao.delVenue("venue-1") } throws IllegalStateException("disco ocupado") // así cada una se anota en memoria
        fun deLaOrden(n: Int) = trabajo.copy(orderNumber = "ORD-$n", planes = listOf(TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_$n"))))))

        for (n in 0..EntregaPorWifi.TOPE_DE_PAPELES) entrega.quitarPapel("venue-1", "ORD-$n", deLaOrden(n).planes)

        assertEquals("la más vieja ya salió de la memoria", false, entrega.papelYaSalio(deLaOrden(0)))
        assertTrue(entrega.papelYaSalio(deLaOrden(1)))
        assertTrue(entrega.papelYaSalio(deLaOrden(EntregaPorWifi.TOPE_DE_PAPELES)))
    }

    /** D28: el papel que sale después («Volver a imprimir», la libreta, «Ya la canté») no toca una fila que ya no lleva papel. */
    @Test
    fun `cerrarPorPapel no toca una fila sin papel`() = runTest {
        val planBarra = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
        coEvery { dao.delVenue("venue-1") } returns listOf(
            EntregaKdsPendienteEntity(
                entregaId = "sale:ext-1:st_barra|oi_2", sourceKey = "sale:ext-1:st_barra", venueId = "venue-1", stationId = "st_barra",
                mensajeJson = "{}", trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo), creadaEnMillis = 1,
            ),
        )

        entrega.cerrarPorPapel("venue-1", "1234", listOf(planBarra))

        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /** Ronda 1 (I2): el papel de respaldo que sale DESPUÉS («Volver a imprimir», el reloj de la libreta) cierra SU fila. */
    @Test
    fun `cerrarPorPapel borra solo las filas de esos planes y de esa orden`() = runTest {
        val planBarra = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
        val otraRonda = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_9"))))
        fun fila(folio: String, orden: String, plan: TicketPlan) = EntregaKdsPendienteEntity(
            entregaId = "$folio|${plan.lines.flatMap { it.orderItemIds }.joinToString(",")}",
            sourceKey = folio, venueId = "venue-1", stationId = "st_barra", mensajeJson = "{}",
            trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(orderNumber = orden, planes = listOf(plan))),
            creadaEnMillis = 1,
        )
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila("round:r1:st_barra", "1234", planBarra),
            fila("round:r2:st_barra", "1234", otraRonda),
            fila("sale:otra:st_barra", "9999", planBarra),
            fila("sale:rota:st_barra", "1234", planBarra).copy(trabajoJson = "{roto"),
        )

        entrega.cerrarPorPapel("venue-1", "1234", listOf(planBarra))

        coVerify(exactly = 1) { dao.borrar("round:r1:st_barra|oi_2") }
        coVerify(exactly = 1) { dao.borrar(any()) }
    }
}

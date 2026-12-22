package com.avoqado.pos.printing.data

import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsComandaItem
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.lan.RachaSinAcuse
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Al abrir la app: las entregas de menos de 10 min se reintentan UNA vez por WiFi; el resto sale en papel y se marca (D7).
 * Las filas de estas pruebas traen `creadaEnMillis` chicos (< al reloj real con que nace `replay`): pasan la guarda del
 * despacho vivo sin decir nada; la prueba de la guarda pasa `arranqueDelProceso` explícito.
 */
class ReplayDeEntregasKdsTest {

    /**
     * nab17320 y D28: antes de imprimir, el replay RELEE la fila (`porId`). Por omisión está igual que al empezar la pasada: la
     * misma que devuelve `delVenue` (las pruebas no la cambian por fuera).
     */
    private val dao = mockk<EntregasKdsPendientesDao>(relaxed = true) {
        coEvery { porId(any()) } coAnswers { val id = firstArg<String>(); delVenue("venue-1").firstOrNull { it.entregaId == id } }
    }
    /** D28: por omisión ninguna hoja salió por la libreta en este proceso (`papelYaSalio`); las pruebas que lo necesitan lo re-stubbean. */
    private val entregaPorWifi = mockk<EntregaPorWifi> { every { papelYaSalio(any()) } returns false }
    /**
     * Estricto: el replay refresca la config POR SU CUENTA (`refrescarConfig`, para revalidar la sucursal antes y después)
     * y le pide a `reintentar` que NO refresque otra vez (`refrescar = false`): una llamada con `true` no tiene respuesta.
     */
    private val despachador = mockk<ComandaDispatcher> {
        coEvery { refrescarConfig(any()) } just Runs
        coEvery { canceladasDe(any()) } returns emptySet()
    }
    private val cola = mockk<SyncOutbox>(relaxed = true)
    /** La libreta arranca vacía; las pruebas que la necesitan ocupada la re-stubbean. */
    private val pendientes = mockk<ComandasPendientesStore>(relaxed = true) {
        every { pendiente } returns MutableStateFlow<EstadoDeComanda.NoSalio?>(null)
        every { this@mockk.pendientes } returns MutableStateFlow<List<EstadoDeComanda.NoSalio>>(emptyList())
    }
    /** La sucursal vigente (I1 de la revisión de la Task 7): las pruebas que la cambian a media pasada la re-stubbean. */
    private var sucursalVigente = "venue-1"
    private val secureStorage = mockk<SecureStorage>(relaxed = true) { every { venueId } answers { sucursalVigente } }
    /** M1 de la revisión de la Task 10: la racha real de `RachaSinAcuse` — el replay debe limpiarla al acusar. */
    private val rachaDeLaCaja = RachaSinAcuse()
    private val transporte = mockk<TransporteLan> { every { racha } returns rachaDeLaCaja }
    private val replay = ReplayDeEntregasKds(dao, entregaPorWifi, despachador, cola, pendientes, secureStorage, transporte)

    /** Una fila normal trae su plan de papel (D28: una fila SIN planes ya no se imprime: su hoja salió por otro lado). */
    private val trabajo = TrabajoPendiente(
        planes = listOf(TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_9"))))),
        config = PrintConfig(), orderNumber = "1234", orderType = "En tienda",
        serverName = null, comboNames = emptyMap(), venueId = "venue-1", orderId = null,
    )

    /** Su `entregaId` es `"<folio>|"`, fijo (las pruebas lo nombran así). */
    private fun fila(folio: String, creada: Long, soltada: Long? = null) = EntregaKdsPendienteEntity(
        entregaId = "$folio|", sourceKey = folio, venueId = "venue-1", stationId = "st_barra",
        mensajeJson = KdsLanProtocol.encode(
            KdsComanda(venueId = "venue-1", deviceId = "tablet-1", sourceKey = folio, stationId = "st_barra", orderNumber = "1234", orderType = "En tienda", createdAtMillis = creada, items = emptyList()),
        ),
        trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo),
        creadaEnMillis = creada,
        soltadaEnMillis = soltada,
    )

    @Test
    fun `P1 al abrir una entrega reciente se reintenta por WiFi y una vieja sale en papel y se marca`() = runTest {
        val ahora = 1_000_000L
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:reciente:st_barra", ahora - 5 * 60_000), fila("sale:vieja:st_barra", ahora - 20 * 60_000))
        coEvery { entregaPorWifi.empujar(match { it.sourceKey == "sale:reciente:st_barra" }, any()) } returns true
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio
        val marca = slot<JsonObject>()
        coEvery { cola.enqueue("venue-1", "KDS_TICKET_MARK", capture(marca), any(), false) } returns "m-1"

        replay.reproducirAlAbrir("venue-1", ahora)

        coVerify(exactly = 1) { entregaPorWifi.empujar(any(), ReplayDeEntregasKds.ESPERA_PANTALLAS_MS) }
        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        assertEquals("sale:vieja:st_barra", marca.captured["sourceKey"]!!.jsonPrimitive.content)
        assertEquals("FALLBACK_PRINTED", marca.captured["action"]!!.jsonPrimitive.content)
        assertEquals("1234", marca.captured["label"]!!.jsonPrimitive.content)
        coVerify(exactly = 1) { dao.borrar("sale:reciente:st_barra|") }
        coVerify(exactly = 1) { dao.borrar("sale:vieja:st_barra|") }
    }

    @Test
    fun `una reciente que NO acusa tambien sale en papel`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:reciente:st_barra", 1_000))
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 2_000)

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 1) { cola.enqueue("venue-1", "KDS_TICKET_MARK", any(), any(), false) }
    }

    /**
     * Codex 3.6 (#1): los tiempos de una ronda comparten folio y el servidor esconde el folio ENTERO con la marca. Una fila
     * suelta no sabe si su folio tenía otros tiempos (uno ya en la pantalla, sin papel): sale en papel SIN marca. `sale:`
     * sigue marcando (prueba de arriba).
     */
    @Test
    fun `P1 una fila de ronda sale en papel SIN marca - no sabe si su folio tenia otros tiempos`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("round:rk:st_barra", 1_000))
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 2_000)

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { dao.borrar("round:rk:st_barra|") }
    }

    /** M1 de la revisión de la Task 10: un acuse del replay limpia la racha de esa estación — no espera a la siguiente venta. */
    @Test
    fun `P1 un acuse del replay limpia la racha de la estacion`() = runTest {
        repeat(3) { rachaDeLaCaja.registrar(setOf("st_barra"), emptySet()) }
        assertEquals(setOf("st_barra"), rachaDeLaCaja.sinAlcance.value)
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:reciente:st_barra", 1_000))
        coEvery { entregaPorWifi.empujar(any(), any()) } returns true

        replay.reproducirAlAbrir("venue-1", ahora = 2_000)

        assertEquals(emptySet<String>(), rachaDeLaCaja.sinAlcance.value)
    }

    /** M1: el replay NO cuenta un fallo — sólo limpia con el acuse. Sin esto, el replay duplicaría el conteo del envío en vivo. */
    @Test
    fun `una entrega del replay que NO acusa no cuenta como fallo de la racha`() = runTest {
        rachaDeLaCaja.registrar(setOf("st_barra"), emptySet())
        rachaDeLaCaja.registrar(setOf("st_barra"), emptySet())
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:reciente:st_barra", 1_000))
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 2_000)

        assertEquals(emptySet<String>(), rachaDeLaCaja.sinAlcance.value)
        rachaDeLaCaja.registrar(setOf("st_barra"), emptySet())
        assertEquals("si el replay hubiera contado el fallo, esta ya habría llegado a 3", setOf("st_barra"), rachaDeLaCaja.sinAlcance.value)
    }

    /**
     * Ronda 1 (I2/M4): sin papel no se marca y la fila SE QUEDA — la borra el papel cuando por fin sale
     * (`ComandaDispatcher.reintentar` → `cerrarPorPapel`). El trabajo va a la libreta, cuyo reloj insiste.
     */
    @Test
    fun `P1 si el papel NO salio no se marca - va a la libreta y la fila SE QUEDA hasta que el papel salga`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))
        val noSalio = EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", trabajo)
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns noSalio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { pendientes.guardar(noSalio, any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /** M4: la libreta es de UNA ranura; si ya guarda otra comanda no se pisa (perdería su reintento). La fila espera. */
    @Test
    fun `con la libreta ocupada por otra comanda no se pisa - la fila se queda para la proxima apertura`() = runTest {
        every { pendientes.pendientes } returns
            MutableStateFlow(listOf(EstadoDeComanda.NoSalio(listOf("Cocina"), "offline", "7777", trabajo.copy(orderNumber = "7777"))))
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", trabajo)

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { pendientes.guardar(any(), any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /** hz:4268d38a:D2 (Codex r2 #2): el aviso de una estación sin impresora no tiene reintento que pisar: no le quita su aviso a ésta. */
    @Test
    fun `un aviso sin nada que reimprimir no ocupa la libreta`() = runTest {
        val sinNada = EstadoDeComanda.NoSalio(listOf("Barra"), "sin impresora", "7777")
        every { pendientes.pendiente } returns MutableStateFlow(sinNada)
        every { pendientes.pendientes } returns MutableStateFlow(listOf(sinNada))
        val noSalio = EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", trabajo)
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns noSalio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 1) { pendientes.guardar(noSalio, any()) }
    }

    /** La misma [fila], de una comanda con preparación por producto. */
    private fun EntregaKdsPendienteEntity.porProducto() =
        copy(mensajeJson = KdsLanProtocol.encode(KdsLanProtocol.decodeComanda(mensajeJson)!!.copy(preparationVersion = 1)))
    private fun sinPlanes(trabajoJson: String) = Json.decodeFromString(TrabajoPendiente.serializer(), trabajoJson).planes.isEmpty()

    /** Sin ninguna impresora no hay papel que reintentar, pero su pantalla todavía no la recibe: se queda para ella (hz:74e85c6b:D2). */
    @Test
    fun `P1 una estacion sin impresora se queda sin papel, esperando a su pantalla`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0), fila("sale:producto:st_barra", 0).porProducto())
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.NoSalio(listOf("Barra"), "sin impresora", "1234", trabajo = null)

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
        for (folio in listOf("sale:vieja:st_barra|", "sale:producto:st_barra|")) coVerify(exactly = 1) { dao.soltarConTrabajo(folio, match(::sinPlanes), any()) }
    }

    /** Su papel salió: la de por producto se queda para su pantalla, sin papel. */
    @Test
    fun `P1 la hoja de una comanda por producto salio y su copia sigue, sin papel, para su pantalla`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("round:rk:st_barra", 0).porProducto())
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { dao.borrar(any()) }
        coVerify(exactly = 1) { dao.soltarConTrabajo("round:rk:st_barra|", match(::sinPlanes), any()) }
    }

    /** Salió pero la base no dejó anotarlo: el siguiente tic sólo reintenta anotarlo, como con la que se borra. */
    @Test
    fun `P1 por producto, si la base no deja quitar el papel que ya salio no se imprime otra vez`() = runTest {
        val laFila = fila("round:rk:st_barra", 0).porProducto()
        var enTabla = laFila
        coEvery { dao.delVenue("venue-1") } answers { listOf(enTabla) }
        coEvery { dao.porId(any()) } answers { enTabla }
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio
        var intentos = 0
        coEvery { dao.soltarConTrabajo("round:rk:st_barra|", any(), any()) } coAnswers {
            if (++intentos <= 2) throw IllegalStateException("disco lleno")
            enTabla = enTabla.copy(trabajoJson = secondArg()); 1
        }

        repeat(4) { tic -> replay.reproducirAlAbrir("venue-1", ahora = (20L + tic) * 60_000) }

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        assertEquals(3, intentos)
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    @Test
    fun `una fila ilegible se descarta sin tumbar el resto`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0).copy(trabajoJson = "{roto"))
        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 1) { dao.borrar("sale:vieja:st_barra|") }
    }

    /** La fila de un despacho EN CURSO de este proceso (creada después de nacer el replay) no se toca: la cierra su `finally`. */
    @Test
    fun `P1 una fila de un despacho vivo de este proceso no se toca - ni se empuja ni se reimprime ni se borra`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:viva:st_barra", 5_000), fila("sale:muerta:st_barra", 3_000))
        coEvery { entregaPorWifi.empujar(any(), any()) } returns true

        replay.reproducirAlAbrir("venue-1", ahora = 6_000, arranqueDelProceso = 4_000)

        coVerify(exactly = 1) { entregaPorWifi.empujar(match { it.sourceKey == "sale:muerta:st_barra" }, any()) }
        coVerify(exactly = 0) { entregaPorWifi.empujar(match { it.sourceKey == "sale:viva:st_barra" }, any()) }
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar("sale:viva:st_barra|") }
        coVerify(exactly = 1) { dao.borrar("sale:muerta:st_barra|") }
    }

    /**
     * I1 + N2: una fila que truena (AIDL de la impresora, la base) no tumba la app ni frena a las demás; se queda en disco
     * y el SIGUIENTE tic la vuelve a intentar (la vigencia de 8 h le pone fin).
     */
    @Test
    fun `P1 una fila que truena no tumba la app ni a las demas, y el siguiente tic la vuelve a intentar`() = runTest {
        coEvery { dao.delVenue("venue-1") } returnsMany listOf(
            listOf(fila("sale:rota:st_barra", 0), fila("sale:buena:st_barra", 0)),
            listOf(fila("sale:rota:st_barra", 0)),
        )
        // La relectura no puede gastar las respuestas de `delVenue`: lee las dos filas tal cual.
        coEvery { dao.porId(any()) } coAnswers {
            val id = firstArg<String>()
            listOf(fila("sale:rota:st_barra", 0), fila("sale:buena:st_barra", 0)).firstOrNull { it.entregaId == id }
        }
        var llamadas = 0
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } coAnswers {
            llamadas++
            if (llamadas == 1) throw RuntimeException("AIDL no conectó") else EstadoDeComanda.Salio
        }

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)
        coVerify(exactly = 0) { dao.borrar("sale:rota:st_barra|") }
        coVerify(exactly = 1) { dao.borrar("sale:buena:st_barra|") }

        replay.reproducirAlAbrir("venue-1", ahora = 21 * 60_000)
        coVerify(exactly = 3) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 1) { dao.borrar("sale:rota:st_barra|") }
        coVerify(exactly = 2) { cola.enqueue("venue-1", "KDS_TICKET_MARK", any(), any(), false) }
    }

    /** N2: una fila de ESTE proceso que su despacho SOLTÓ (el papel no salió) la toma el replay; una viva, no. */
    @Test
    fun `P1 una fila soltada por un despacho de este proceso se retoma, y una viva no`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:viva:st_barra", 5_000), fila("sale:suelta:st_barra", 5_000, soltada = 5_500))
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 6_000, arranqueDelProceso = 4_000)

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 1) { dao.borrar("sale:suelta:st_barra|") }
        coVerify(exactly = 0) { dao.borrar("sale:viva:st_barra|") }
    }

    /**
     * N2: la impresora se cae y regresa SIN reabrir la app — el reloj (una pasada al arrancar y otra cada minuto) saca el
     * papel. La libreta está ocupada por otra comanda, así que el replay insiste por su cuenta. `iniciar` dos veces no
     * crea dos relojes. Sin `advanceUntilIdle`: el reloj es un lazo sin fin.
     */
    @Test
    fun `P1 impresora caida y de vuelta en el mismo proceso - el papel sale en el siguiente tic sin reabrir`() = runTest {
        val ahora = System.currentTimeMillis()
        every { pendientes.pendientes } returns
            MutableStateFlow(listOf(EstadoDeComanda.NoSalio(listOf("Cocina"), "offline", "7777", trabajo.copy(orderNumber = "7777"))))
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:suelta:st_barra", ahora, soltada = ahora))
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returnsMany listOf(
            EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", trabajo),
            EstadoDeComanda.Salio,
        )

        replay.iniciar(backgroundScope, "venue-1")
        replay.iniciar(backgroundScope, "venue-1")
        runCurrent()
        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }

        advanceTimeBy(ReplayDeEntregasKds.INTERVALO_MS + 1)
        runCurrent()
        coVerify(exactly = 2) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 1) { cola.enqueue("venue-1", "KDS_TICKET_MARK", any(), any(), false) }
        coVerify(exactly = 1) { dao.borrar("sale:suelta:st_barra|") }

        replay.detener()
        advanceTimeBy(ReplayDeEntregasKds.INTERVALO_MS + 1)
        runCurrent()
        coVerify(exactly = 2) { despachador.reintentar(any(), any(), false, canceladas = any()) }
    }

    @Test
    fun `si la base no se deja leer el replay no lanza`() = runTest {
        coEvery { dao.delVenue("venue-1") } throws IllegalStateException("disco lleno")
        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
    }

    /** I4: la comanda de ayer ya se resolvió; imprimirla sola en la cocina manda comida que nadie pidió (vigencia de la libreta). */
    @Test
    fun `P1 una entrega de mas de 8 h no se imprime ni se empuja - se borra, tambien la de por producto`() = runTest {
        val ahora = 10L * 60 * 60 * 1_000
        val hace9h = ahora - 9L * 60 * 60 * 1_000
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:ayer:st_barra", hace9h), fila("round:ayer:st_barra", hace9h).porProducto())

        replay.reproducirAlAbrir("venue-1", ahora = ahora)

        coVerify(exactly = 1) { dao.borrar("round:ayer:st_barra|") }

        coVerify(exactly = 0) { entregaPorWifi.empujar(any(), any()) }
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { dao.borrar("sale:ayer:st_barra|") }
    }

    /** I2: si la libreta ya tiene ESE papel (mismo venue, folio y plan), su reloj lo imprime: el replay no lo duplica. */
    @Test
    fun `P1 si la libreta ya tiene ese papel el replay no lo imprime otra vez - la fila espera`() = runTest {
        val plan = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
        val conPlan = trabajo.copy(planes = listOf(plan))
        every { pendientes.pendiente } returns MutableStateFlow(EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", conPlan))
        every { pendientes.pendientes } returns MutableStateFlow(listOf(EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", conPlan)))
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila("sale:vieja:st_barra", 0).copy(trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), conPlan)),
        )

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /**
     * D28: la fila de una estación con impresora propia se suelta SIN papel (la libreta es la única dueña de su hoja). Aunque
     * la libreta ya no la tenga (salió o se cantó) y la pantalla no conteste, el replay no la imprime: sólo espera a la pantalla.
     */
    @Test
    fun `P1 D28 una fila de preparacion soltada sin papel no se imprime aunque la libreta ya no la tenga`() = runTest {
        val folio = "sale:d28:st_barra"
        val mensaje = KdsComanda(
            venueId = "venue-1", deviceId = "tablet-1", sourceKey = folio, stationId = "st_barra", orderNumber = "1234",
            orderType = "En tienda", createdAtMillis = 0, items = listOf(KdsComandaItem(id = "oi_2", productName = "Café", quantity = 1)),
            preparationVersion = 1,
        )
        // Planes vacíos: así queda la fila cuando su hoja ya salió por la libreta.
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila(folio, 0, soltada = 5).copy(
                mensajeJson = KdsLanProtocol.encode(mensaje),
                trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(planes = emptyList())),
            ),
        )
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 1) { entregaPorWifi.empujar(any(), ReplayDeEntregasKds.ESPERA_PANTALLAS_MS) }
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /**
     * D28: la pasada leyó la fila con su papel al empezar; mientras procesaba otras, la libreta imprimió esa hoja (y la soltó).
     * Justo antes de imprimir, el replay pregunta otra vez y ya no la saca.
     */
    @Test
    fun `P1 D28 si la hoja salio por la libreta mientras la pasada avanzaba, el replay no la imprime`() = runTest {
        val plan = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_2"))))
        val conPlan = trabajo.copy(planes = listOf(plan))
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila("sale:vieja:st_barra", 0).copy(trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), conPlan)),
        )
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        every { entregaPorWifi.papelYaSalio(any()) } returnsMany listOf(false, true)

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /** Codex r5 #1, con la relectura de D28: si la base no deja releer la fila, esta pasada no la imprime ni la borra. */
    @Test
    fun `P1 si la base no deja releer la fila, esta pasada no la imprime y el siguiente tic insiste`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))
        coEvery { dao.porId(any()) } throws IllegalStateException("disco ocupado")
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    // MARK: - Ronda 3 (I1 de la revisión de la Task 7): la sucursal se revalida en CADA fila

    /**
     * El dueño abre en la sucursal A y cambia a B mientras la pasada de A sigue: la fila siguiente de A se SUSPENDE (ni se
     * imprime en la LAN de B, ni se refresca la config de impresión con la de A, ni se borra). La pasada termina; A la
     * retoma cuando vuelva a ser la vigente.
     */
    @Test
    fun `P1 si la sucursal cambia a media pasada la fila siguiente se suspende - ni se imprime ni se borra`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:uno:st_barra", 0), fila("sale:dos:st_barra", 0))
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } coAnswers {
            sucursalVigente = "venue-2"
            EstadoDeComanda.Salio
        }

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 1) { dao.borrar("sale:uno:st_barra|") }
        coVerify(exactly = 0) { dao.borrar("sale:dos:st_barra|") }
        coVerify(exactly = 1) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /** El cambio cae mientras se espera a la pantalla (hasta 3 s): tampoco se reimprime con la config de la otra sucursal. */
    @Test
    fun `P1 si la sucursal cambia mientras se espera a la pantalla no se reimprime`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:reciente:st_barra", 1_000))
        coEvery { entregaPorWifi.empujar(any(), any()) } coAnswers {
            sucursalVigente = "venue-2"
            false
        }

        replay.reproducirAlAbrir("venue-1", ahora = 2_000)

        coVerify(exactly = 0) { despachador.refrescarConfig(any()) }
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    @Test
    fun `una pasada de una sucursal que ya no es la vigente no toca nada`() = runTest {
        sucursalVigente = "venue-2"
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.refrescarConfig(any()) }
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { entregaPorWifi.empujar(any(), any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    // MARK: - Paridad con la ronda 1 de la Task 7 de iOS

    /**
     * El refresco de la config (hasta 1.5 s de tope) también da tiempo a un cambio de sucursal. Se revalida DESPUÉS: si ya
     * no es la vigente, no se reimprime (la config en memoria podría ser ya la de la otra sucursal y el papel saldría en su
     * cocina), no se marca y la fila se queda suspendida. Y el refresco es de la sucursal de la fila, la vigente al pedirlo.
     */
    @Test
    fun `P1 si la sucursal cambia mientras se refresca la config no se reimprime - la fila queda suspendida`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:uno:st_barra", 0), fila("sale:dos:st_barra", 0))
        coEvery { despachador.refrescarConfig("venue-1") } coAnswers { sucursalVigente = "venue-2" }

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 1) { despachador.refrescarConfig("venue-1") }
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /**
     * El papel SALIÓ pero la fila no se pudo borrar (disco): con el reloj de 60 s sería un papel repetido por minuto
     * durante 8 h. El replay recuerda que ya salió: el siguiente tic sólo reintenta BORRARLA — ni reimprime ni remarca.
     */
    @Test
    fun `P1 un papel que salio pero cuya fila no se pudo borrar no se reimprime en el siguiente tic`() = runTest {
        val laFila = listOf(fila("sale:vieja:st_barra", 0))
        coEvery { dao.delVenue("venue-1") } returnsMany listOf(laFila, laFila, laFila, emptyList())
        coEvery { dao.porId(any()) } returns laFila.single() // la relectura no gasta las respuestas de `delVenue`
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio
        var borrados = 0
        coEvery { dao.borrar("sale:vieja:st_barra|") } coAnswers {
            if (++borrados <= 2) throw IllegalStateException("disco lleno")
            1
        }

        repeat(4) { tic -> replay.reproducirAlAbrir("venue-1", ahora = (20L + tic) * 60_000) }

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 1) { cola.enqueue("venue-1", "KDS_TICKET_MARK", any(), any(), false) }
        coVerify(exactly = 3) { dao.borrar("sale:vieja:st_barra|") }
    }

    // MARK: - nab17320: «Ya la canté» a media pasada

    /**
     * nab17320 (tarjeta de la nube, 17-nov): la pasada lee sus filas AL EMPEZAR. Mientras empuja la fila B (hasta 3 s), la
     * cajera toca «Ya la canté» sobre la comanda A: la libreta la suelta y `cerrarPorPapel` borra su fila. La pasada sigue
     * con su copia vieja de A: `laLibretaLoTiene(A)` ya da falso y la manda a `reintentar` — sale el papel de una comanda
     * que la cocina ya tiene cantada. Una fila que ya no está en la tabla no se imprime.
     */
    @Test
    fun `P1 una comanda cantada con Ya la cante mientras la pasada procesa otra fila no se imprime`() = runTest {
        val plan = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_a"))))
        val trabajoA = trabajo.copy(orderNumber = "A-1", planes = listOf(plan))
        val enLibreta = MutableStateFlow(listOf(EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "A-1", trabajoA)))
        every { pendientes.pendiente } returns MutableStateFlow(enLibreta.value.first())
        every { pendientes.pendientes } returns enLibreta
        val filaA = fila("sale:a:st_barra", 0).copy(
            entregaId = "sale:a:st_barra|oi_a",
            trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajoA),
        )
        val filaB = fila("sale:b:st_barra", 0)
        val enTabla = mutableListOf(filaB, filaA)
        coEvery { dao.delVenue("venue-1") } coAnswers { enTabla.toList() }
        coEvery { dao.borrar(any()) } coAnswers { if (enTabla.removeAll { it.entregaId == firstArg<String>() }) 1 else 0 }
        coEvery { dao.porId(any()) } coAnswers { enTabla.firstOrNull { it.entregaId == firstArg<String>() } }
        // La fila B es reciente: se empuja a la pantalla. En esos segundos la cajera canta A: la libreta la suelta y su
        // fila se borra (lo que hacen `yaLaCante` y `cerrarPorPapel`).
        coEvery { entregaPorWifi.empujar(match { it.sourceKey == "sale:b:st_barra" }, any()) } coAnswers {
            enLibreta.value = emptyList()
            enTabla.removeAll { it.entregaId == filaA.entregaId }
            true
        }
        coEvery { entregaPorWifi.empujar(match { it.sourceKey == "sale:a:st_barra" }, any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 60_000)

        coVerify(exactly = 0) { despachador.reintentar(match { it.orderNumber == "A-1" }, any(), any(), canceladas = any()) }
    }

    /**
     * nab17320, el hueco: «Ya la canté» suelta la libreta al instante, pero el borrado de la fila corre en otro hilo. Si la pasada
     * llega en ese hueco, la libreta ya no la tiene y la fila todavía existe: tampoco se imprime mientras su cierre siga en curso.
     */
    @Test
    fun `P1 una comanda cuyo Ya la cante sigue borrando su fila no se imprime`() = runTest {
        val plan = TicketPlan("st_barra", false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, listOf("oi_a"))))
        val trabajoA = trabajo.copy(orderNumber = "A-1", planes = listOf(plan))
        every { pendientes.seEstaCerrando(match { it.orderNumber == "A-1" }) } returns true
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila("sale:a:st_barra", 0).copy(trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajoA)),
        )
        coEvery { entregaPorWifi.empujar(any(), any()) } returns false
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 60_000)

        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) } // la borra el cierre de «Ya la canté», no el replay
    }

    /** Codex r2 (R1): la consulta nueva a la tabla es una espera; si en ella cambia la sucursal, no se imprime con la config de la otra. */
    @Test
    fun `P1 si la sucursal cambia mientras se revisa la tabla no se reimprime`() = runTest {
        val vieja = fila("sale:vieja:st_barra", 0)
        coEvery { dao.delVenue("venue-1") } returns listOf(vieja)
        coEvery { dao.porId(any()) } coAnswers { sucursalVigente = "venue-2"; vieja }
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /**
     * Codex r4: revisar e imprimir se hace con el TURNO que también toma el borrado de «Ya la canté» ([CandadoDeCierres]): mientras
     * el replay imprime, el cierre no puede borrar la fila ni quitar su marca en medio.
     */
    @Test
    fun `P1 el replay revisa e imprime con el turno que comparte con Ya la cante`() = runTest {
        val candado = CandadoDeCierres()
        val conTurno = ReplayDeEntregasKds(dao, entregaPorWifi, despachador, cola, pendientes, secureStorage, transporte, candado)
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))
        var turnoTomadoAlImprimir: Boolean? = null
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } coAnswers {
            turnoTomadoAlImprimir = candado.turno.isLocked
            EstadoDeComanda.Salio
        }

        conTurno.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        assertEquals(true, turnoTomadoAlImprimir)
        assertEquals(false, candado.turno.isLocked)
    }
}

package com.avoqado.pos.printing.data

import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsComandaItem
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.verify
import kotlinx.coroutines.delay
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
 * El papel de las entregas que quedaron en disco (D7) y el reloj que comparte con [PantallasAlDia] (hz:74e85c6b:D2: primero se le ofrece
 * a la pantalla y después sale en papel lo que nadie recibió; lo de ofrecer se prueba en `PantallasAlDiaTest`).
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
    private val pantallas = mockk<PantallasAlDia>(relaxed = true)
    private val replay = ReplayDeEntregasKds(dao, entregaPorWifi, despachador, cola, pendientes, secureStorage, pantallas)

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
    fun `P1 al abrir, lo que quedo sin salir sale en papel y se marca, reciente o de hace rato`() = runTest {
        val ahora = 1_000_000L
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", ahora - 20 * 60_000), fila("sale:reciente:st_barra", ahora - 5 * 60_000))
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio
        val marcas = mutableListOf<JsonObject>()
        coEvery { cola.enqueue("venue-1", "KDS_TICKET_MARK", capture(marcas), any(), false) } returns "m-1"

        replay.reproducirAlAbrir("venue-1", ahora)

        coVerify(exactly = 2) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        assertEquals(listOf("sale:vieja:st_barra", "sale:reciente:st_barra"), marcas.map { it["sourceKey"]!!.jsonPrimitive.content })
        assertEquals(setOf("FALLBACK_PRINTED" to "1234"), marcas.map { it["action"]!!.jsonPrimitive.content to it["label"]!!.jsonPrimitive.content }.toSet())
        coVerify(exactly = 1) { dao.borrar("sale:reciente:st_barra|") }
        coVerify(exactly = 1) { dao.borrar("sale:vieja:st_barra|") }
    }

    /**
     * Codex 3.6 (#1): los tiempos de una ronda comparten folio y el servidor esconde el folio ENTERO con la marca. Una fila
     * suelta no sabe si su folio tenía otros tiempos (uno ya en la pantalla, sin papel): sale en papel SIN marca. `sale:`
     * sigue marcando (prueba de arriba).
     */
    @Test
    fun `P1 una fila de ronda sale en papel SIN marca - no sabe si su folio tenia otros tiempos`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("round:rk:st_barra", 1_000))
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 2_000)

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { dao.borrar("round:rk:st_barra|") }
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
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.NoSalio(listOf("Barra"), "sin impresora", "1234", trabajo = null)

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
        for (folio in listOf("sale:vieja:st_barra|", "sale:producto:st_barra|")) coVerify(exactly = 1) { dao.soltarConTrabajo(folio, match(::sinPlanes), any()) }
    }

    /** Su papel salió: la de por producto se queda para su pantalla, sin papel. hz:nube0000:na45839e: su aviso ya lo dio `reintentar`. */
    @Test
    fun `P1 la hoja de una comanda por producto salio y su copia sigue, sin papel, para su pantalla`() = runTest {
        val folios = listOf("round:rk:st_barra", "sale:ext-1:st_barra")
        coEvery { dao.delVenue("venue-1") } returns folios.map { fila(it, 0).porProducto() }
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { dao.borrar(any()) }
        for (folio in folios) coVerify(exactly = 1) { dao.soltarConTrabajo("$folio|", match(::sinPlanes), any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
    }

    /** Salió pero la base no dejó anotarlo: el siguiente tic sólo reintenta anotarlo, como con la que se borra. */
    @Test
    fun `P1 por producto, si la base no deja quitar el papel que ya salio no se imprime otra vez`() = runTest {
        val laFila = fila("round:rk:st_barra", 0).porProducto()
        var enTabla = laFila
        coEvery { dao.delVenue("venue-1") } answers { listOf(enTabla) }
        coEvery { dao.porId(any()) } answers { enTabla }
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

    /** hz:74e85c6b:D2: su pantalla ya la recibió ([PantallasAlDia] le quita el mensaje) y su hoja se debía. */
    private fun EntregaKdsPendienteEntity.yaEnSuPantalla(config: PrintConfig) =
        copy(mensajeJson = "", trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(config = config)))

    /**
     * La hoja de respaldo ya no hace falta, y la fila se queda: si la libreta también la debe, es la prueba con la que la suelta. La de una
     * estación con impresora propia sale siempre: ahí el papel no depende de la pantalla.
     */
    @Test
    fun `P1 la que ya tiene su pantalla no saca hoja de respaldo, y la de una estacion con impresora si`() = runTest {
        val soloPantalla = PrintConfig(stations = listOf(StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true)))
        val conImpresora = PrintConfig(stations = listOf(StationInfo(id = "st_barra", name = "Barra", printerId = "pr_1", hasKitchenDisplay = true)))
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila("sale:respaldo:st_barra", 0).yaEnSuPantalla(soloPantalla), fila("sale:propia:st_barra", 0).yaEnSuPantalla(conImpresora),
        )
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 1) { despachador.reintentar(match { it.config == conImpresora }, any(), any(), canceladas = any()) }
        coVerify(exactly = 1) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 1) { dao.borrar("sale:propia:st_barra|") }
        coVerify(exactly = 0) { dao.borrar("sale:respaldo:st_barra|") }
    }

    /**
     * Codex código r2 #6: la prueba de que su pantalla la tiene dura lo mismo que su hoja. No se borra antes aunque la hayan cantado, y a las 8 h
     * se va aunque su despacho nunca la haya soltado, salvo que la libreta todavía deba esa hoja (la pudo apuntar horas después).
     */
    @Test
    fun `P1 la prueba de que su pantalla la tiene se queda 8 horas, ni mas ni menos`() = runTest {
        val soloPantalla = PrintConfig(stations = listOf(StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true)))
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:respaldo:st_barra", 0).yaEnSuPantalla(soloPantalla))
        every { entregaPorWifi.papelYaSalio(any()) } returns true
        val ochoHoras = 8L * 60 * 60 * 1_000

        replay.reproducirAlAbrir("venue-1", ahora = ochoHoras, arranqueDelProceso = 1)
        replay.reproducirAlAbrir("venue-1", ahora = ochoHoras, arranqueDelProceso = 0)
        val laDebe = MutableStateFlow(listOf(EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", trabajo)))
        every { pendientes.pendientes } returns laDebe
        replay.reproducirAlAbrir("venue-1", ahora = ochoHoras + 1, arranqueDelProceso = 0)
        coVerify(exactly = 0) { dao.borrar(any()) }
        laDebe.value = emptyList()
        replay.reproducirAlAbrir("venue-1", ahora = ochoHoras + 1, arranqueDelProceso = 0)
        coVerify(exactly = 1) { dao.borrar("sale:respaldo:st_barra|") }
    }

    /** La pantalla la recibe justo cuando esta pasada va a imprimirla: con lo RELEÍDO, la hoja ya no sale. */
    @Test
    fun `P1 si su pantalla la recibe a media pasada la hoja de respaldo ya no sale`() = runTest {
        val soloPantalla = PrintConfig(stations = listOf(StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true)))
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))
        coEvery { dao.porId(any()) } returns fila("sale:vieja:st_barra", 0).yaEnSuPantalla(soloPantalla)

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /** Codex código r1 #7: refrescar las impresoras tarda hasta 1.5 s. Lo que la pantalla recibe en ese rato ya no sale en papel ni se marca. */
    @Test
    fun `P1 si su pantalla la recibe mientras se refresca la config la hoja de respaldo ya no sale ni se marca`() = runTest {
        val vieja = fila("sale:vieja:st_barra", 0)
        val yaLaTiene = vieja.yaEnSuPantalla(PrintConfig(stations = listOf(StationInfo(id = "st_barra", name = "Barra", hasKitchenDisplay = true))))
        coEvery { dao.delVenue("venue-1") } returns listOf(vieja)
        var actual = vieja
        coEvery { dao.porId(any()) } coAnswers { actual }
        coEvery { despachador.refrescarConfig("venue-1") } coAnswers { actual = yaLaTiene }
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
        coVerify(exactly = 0) { cola.enqueue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }
    }

    /** El papel salió y la pantalla la recibió casi a la vez: cada quien anotó lo suyo y ya no falta nada. */
    @Test
    fun `la que ya no debe papel ni espera a su pantalla se borra`() = runTest {
        val sinPapel = Json.encodeToString(TrabajoPendiente.serializer(), trabajo.copy(planes = emptyList()))
        coEvery { dao.delVenue("venue-1") } returns listOf(
            fila("round:lista:st_barra", 0).copy(mensajeJson = "", trabajoJson = sinPapel), fila("round:espera:st_barra", 0).copy(trabajoJson = sinPapel),
        )
        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)
        coVerify(exactly = 1) { dao.borrar("round:lista:st_barra|") }
        coVerify(exactly = 0) { dao.borrar("round:espera:st_barra|") }
    }

    /**
     * hz:74e85c6b:D2: UN reloj. Cada 10 s se le ofrece a las pantallas (con la que se acaba de prender, la cocina no espera un
     * minuto) y cada minuto, después de ofrecer, sale en papel lo que sigue sin salir.
     */
    @Test
    fun `P1 el reloj ofrece a las pantallas cada 10 segundos y cada minuto, despues, saca el papel`() = runTest {
        val pasos = mutableListOf<String>()
        coEvery { pantallas.pasada("venue-1", any(), any()) } coAnswers { pasos += "pantallas" }
        coEvery { dao.delVenue("venue-1") } coAnswers { pasos += "papel"; emptyList() }

        replay.iniciar(backgroundScope, "venue-1")
        runCurrent()
        assertEquals(listOf("pantallas", "papel"), pasos)
        advanceTimeBy(50_001); runCurrent()
        assertEquals(listOf("pantallas", "papel") + List(5) { "pantallas" }, pasos)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf("pantallas", "papel"), pasos.drop(7))
    }

    /** Codex código r1 #6: varias hojas contra impresoras apagadas tardan minutos. La pantalla que se prende en ese rato no las espera. */
    @Test
    fun `P1 una vuelta del papel que tarda no detiene a las pantallas ni se encima con otra`() = runTest {
        val pasos = mutableListOf<String>()
        coEvery { pantallas.pasada("venue-1", any(), any()) } coAnswers { pasos += "pantallas" }
        coEvery { dao.delVenue("venue-1") } coAnswers { pasos += "papel"; delay(150_000); emptyList() }

        replay.iniciar(backgroundScope, "venue-1")
        advanceTimeBy(130_001); runCurrent()

        assertEquals("cada 10 s: 14 veces", 14, pasos.count { it == "pantallas" })
        assertEquals("sigue en la misma vuelta", 1, pasos.count { it == "papel" })
        replay.detener()
        advanceTimeBy(600_000); runCurrent()
        assertEquals(15, pasos.size)
    }

    @Test
    fun `P1 si ofrecer a las pantallas truena el papel sale igual`() = runTest {
        coEvery { pantallas.pasada(any(), any(), any()) } throws IllegalStateException("base ocupada")
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", System.currentTimeMillis() - 60_000))
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.iniciar(backgroundScope, "venue-1")
        runCurrent()

        coVerify(exactly = 1) { dao.borrar("sale:vieja:st_barra|") }
    }

    private fun aviso(folio: String, vararg estaciones: String, causa: String = ReintentoDeComanda.CAUSA_SU_PANTALLA, conHoja: TrabajoPendiente? = null) =
        EstadoDeComanda.NoSalio(estaciones.toList(), causa, folio, conHoja)

    /**
     * hz:74e85c6b:D2: «En cuanto la prendan, la comanda le llega sola». Ya le llegó: su aviso se quita sin que nadie la cante, en cada tic.
     * Se quedan el que todavía espera a una de sus pantallas, el de otra causa y el que tiene hoja que imprimir.
     */
    @Test
    fun `P1 el aviso de una comanda que ya llego a su pantalla se quita solo`() = runTest {
        val yaLlego = aviso("1234", "Barra")
        every { pendientes.pendientes } returns MutableStateFlow(listOf(
            aviso("77", "Barra", "Postres"), yaLlego, aviso("88", "Barra", causa = ReintentoDeComanda.CAUSA_SIN_IMPRESORA), aviso("99", "Barra", conHoja = trabajo),
        ))
        coEvery { entregaPorWifi.esperanSuPantalla("venue-1") } returns setOf("77" to "Postres")

        replay.iniciar(backgroundScope, "venue-1")
        runCurrent()

        coVerify(exactly = 1) { pantallas.pasada(any(), any(), any()) }
        verify(exactly = 1) { pendientes.yaLaCante(yaLlego) }
        verify(exactly = 1) { pendientes.yaLaCante(any()) }
    }

    /** El que se pone mientras se lee la base puede no estar en lo leído: espera al siguiente tic. Sin poder leer, o en otra sucursal, ninguno. */
    @Test
    fun `P1 solo se quita el aviso que ya estaba antes de leer, y ninguno si no se sabe`() = runTest {
        val yaLlego = aviso("1234", "Barra")
        val avisos = MutableStateFlow(listOf(yaLlego))
        every { pendientes.pendientes } returns avisos

        coEvery { entregaPorWifi.esperanSuPantalla("venue-1") } returns null
        replay.quitarAvisosQueYaLlegaron("venue-1")
        coEvery { entregaPorWifi.esperanSuPantalla("venue-1") } coAnswers { sucursalVigente = "venue-2"; emptySet() }
        replay.quitarAvisosQueYaLlegaron("venue-1")
        verify(exactly = 0) { pendientes.yaLaCante(any()) }

        sucursalVigente = "venue-1"
        coEvery { entregaPorWifi.esperanSuPantalla("venue-1") } coAnswers { avisos.value += aviso("77", "Barra"); emptySet() }
        replay.quitarAvisosQueYaLlegaron("venue-1")
        verify(exactly = 1) { pendientes.yaLaCante(yaLlego) }
        verify(exactly = 1) { pendientes.yaLaCante(any()) }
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
    fun `P1 una fila de un despacho vivo de este proceso no se toca - ni se reimprime ni se borra`() = runTest {
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:viva:st_barra", 5_000), fila("sale:muerta:st_barra", 3_000))

        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returns EstadoDeComanda.Salio

        replay.reproducirAlAbrir("venue-1", ahora = 6_000, arranqueDelProceso = 4_000)

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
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
        val unMinuto = ReplayDeEntregasKds.TICS_POR_PAPEL * ReplayDeEntregasKds.INTERVALO_MS
        val ahora = System.currentTimeMillis()
        every { pendientes.pendientes } returns
            MutableStateFlow(listOf(EstadoDeComanda.NoSalio(listOf("Cocina"), "offline", "7777", trabajo.copy(orderNumber = "7777"))))
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:suelta:st_barra", ahora, soltada = ahora))
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } returnsMany listOf(
            EstadoDeComanda.NoSalio(listOf("Barra"), "offline", "1234", trabajo),
            EstadoDeComanda.Salio,
        )

        replay.iniciar(backgroundScope, "venue-1")
        replay.iniciar(backgroundScope, "venue-1")
        runCurrent()
        coVerify(exactly = 1) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 0) { dao.borrar(any()) }

        advanceTimeBy(unMinuto + 1)
        runCurrent()
        coVerify(exactly = 2) { despachador.reintentar(any(), any(), false, canceladas = any()) }
        coVerify(exactly = 1) { cola.enqueue("venue-1", "KDS_TICKET_MARK", any(), any(), false) }
        coVerify(exactly = 1) { dao.borrar("sale:suelta:st_barra|") }

        replay.detener()
        advanceTimeBy(unMinuto + 1)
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
    fun `P1 una entrega de mas de 8 h no se imprime - se borra, tambien la de por producto`() = runTest {
        val ahora = 10L * 60 * 60 * 1_000
        val hace9h = ahora - 9L * 60 * 60 * 1_000
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:ayer:st_barra", hace9h), fila("round:ayer:st_barra", hace9h).porProducto())

        replay.reproducirAlAbrir("venue-1", ahora = ahora)

        coVerify(exactly = 1) { dao.borrar("round:ayer:st_barra|") }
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

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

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

    @Test
    fun `una pasada de una sucursal que ya no es la vigente no toca nada`() = runTest {
        sucursalVigente = "venue-2"
        coEvery { dao.delVenue("venue-1") } returns listOf(fila("sale:vieja:st_barra", 0))

        replay.reproducirAlAbrir("venue-1", ahora = 20 * 60_000)

        coVerify(exactly = 0) { despachador.refrescarConfig(any()) }
        coVerify(exactly = 0) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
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
     * nab17320 (tarjeta de la nube, 17-nov): la pasada lee sus filas AL EMPEZAR. Mientras imprime la fila B, la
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
        // En los segundos que tarda en salir B la cajera canta A: la libreta la suelta y su fila se borra (lo que hacen `yaLaCante` y
        // `cerrarPorPapel`).
        coEvery { despachador.reintentar(any(), any(), false, canceladas = any()) } coAnswers {
            enLibreta.value = emptyList()
            enTabla.removeAll { it.entregaId == filaA.entregaId }
            EstadoDeComanda.Salio
        }

        replay.reproducirAlAbrir("venue-1", ahora = 60_000)

        coVerify(exactly = 1) { despachador.reintentar(any(), any(), any(), canceladas = any()) }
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
        val conTurno = ReplayDeEntregasKds(dao, entregaPorWifi, despachador, cola, pendientes, secureStorage, pantallas, candado)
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

package com.avoqado.pos.printing.data

import com.avoqado.pos.core.data.lan.ClienteDeComandas
import com.avoqado.pos.core.data.lan.KdsComanda
import com.avoqado.pos.core.data.lan.KdsComandaItem
import com.avoqado.pos.core.data.lan.KdsLanProtocol
import com.avoqado.pos.core.data.lan.LanPeer
import com.avoqado.pos.core.data.lan.RachaSinAcuse
import com.avoqado.pos.core.data.lan.RespuestaDePantalla
import com.avoqado.pos.core.data.lan.RespuestaDePantalla.ACUSE
import com.avoqado.pos.core.data.lan.RespuestaDePantalla.RECHAZO
import com.avoqado.pos.core.data.lan.RespuestaDePantalla.SILENCIO
import com.avoqado.pos.core.data.lan.TransporteLan
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.kds.data.ComandaTardia
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.data.PreparationDeliveryService
import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.enSuPantalla
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationPeerProgress
import com.avoqado.pos.printing.routing.ConsolidatedLine
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.StationInfo
import com.avoqado.pos.printing.routing.TicketPlan
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:74e85c6b:D2: la caja le manda sola a la pantalla de cocina lo que no recibió (se prendió tarde, se cayó el WiFi, se cerró la caja).
 * La tabla de entregas es la de verdad en memoria; [contesta] es la red: lo que responde cada pantalla.
 */
class PantallasAlDiaTest {
    private companion object {
        const val MIN = 60_000L
        const val AHORA = 1_000 * MIN
    }

    private val tabla = EntregasEnMemoria()
    private val barra = LanPeer("barra", "10.0.0.5", 9000, kdsStations = setOf("st_barra"))
    private val postres = LanPeer("postres", "10.0.0.6", 9000, kdsStations = setOf("st_postres"))
    private val conectadas = MutableStateFlow(listOf(barra))
    private val rachaDeLaCaja = RachaSinAcuse()
    private val transporte = mockk<TransporteLan> {
        every { peers } returns conectadas
        every { pantallasDe(any()) } answers { val estacion = firstArg<String>(); conectadas.value.filter { estacion in it.kdsStations } }
        every { refrescarPeers() } returns true
        every { racha } returns rachaDeLaCaja
    }
    private var sucursal = "venue-1"
    private val sesion = mockk<SecureStorage>(relaxed = true) { every { venueId } answers { sucursal } }

    /** Lo que les llegó, en orden: «pantalla folio», o «avance». */
    private val llegadas = mutableListOf<String>()
    private val mensajes = mutableListOf<KdsComanda>()
    private var contesta: suspend (LanPeer, KdsComanda) -> RespuestaDePantalla = { _, _ -> ACUSE }
    private var contestaAlAvance: String? = "{}"
    private val cliente = mockk<ClienteDeComandas> {
        coEvery { ofrecer(any(), any(), any()) } coAnswers {
            val peer = firstArg<LanPeer>()
            val mensaje = secondArg<KdsComanda>()
            llegadas += "${peer.deviceId} ${mensaje.sourceKey}"
            mensajes += mensaje
            contesta(peer, mensaje)
        }
        coEvery { enviar(any(), any(), any()) } coAnswers { llegadas += "avance"; contestaAlAvance }
    }
    private val preparacion = mockk<KitchenPreparationRepository> { coEvery { paraPantalla(any()) } answers { ComandaTardia(firstArg()) } }
    private val avances = mockk<PreparationDeliveryService>(relaxed = true)
    private val cola = mockk<SyncOutbox> { coEvery { sigueEnPie(any(), any()) } returns true }
    private val cuentas = mockk<com.avoqado.pos.tables.data.TableServiceRepository> { coEvery { notaDeHoy(any(), any(), any()) } returns null }
    private val alDia = PantallasAlDia(tabla, transporte, cliente, preparacion, avances, cola, sesion, cuentas)

    /** Una copia que su pantalla no recibió. [soltada] = su despacho ya terminó. [debeHoja] = además no ha salido en papel. */
    private fun guarda(folio: String, haceMin: Long, estacion: String = "st_barra", soltada: Boolean = true, debeHoja: Boolean = false,
        items: List<KdsComandaItem> = listOf(KdsComandaItem("oi_$folio", "Café", 1)), porProducto: Boolean = true, impresora: String? = null) {
        val creada = AHORA - haceMin * MIN
        val hoja = TicketPlan(estacion, false, listOf(ConsolidatedLine("Café", 1, emptyList(), null, items.map { it.id })))
        val config = PrintConfig(stations = listOf(StationInfo(estacion, estacion, printerId = impresora, hasKitchenDisplay = true)))
        tabla.filas[folio] = EntregaKdsPendienteEntity(
            entregaId = folio, sourceKey = folio, venueId = "venue-1", stationId = estacion,
            mensajeJson = KdsLanProtocol.encode(KdsComanda(venueId = "venue-1", deviceId = "caja", sourceKey = folio, stationId = estacion,
                orderNumber = "24", orderType = "Mesa 3", orderId = "orden", createdAtMillis = creada, items = items, preparationVersion = if (porProducto) 1 else 0)),
            trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), TrabajoPendiente(planes = listOf(hoja).filter { debeHoja },
                config = config, orderNumber = "24", orderType = "Mesa 3", serverName = null, comboNames = emptyMap(), venueId = "venue-1", orderId = "orden")),
            creadaEnMillis = creada, soltadaEnMillis = creada.takeIf { soltada },
        )
    }
    /** hz:15ec4b14:D25 (Codex, código r1): la pantalla que se prende tarde enseña la alergia de ahora, no la de cuando se mandó. */
    @Test
    fun `D25 la comanda que llega tarde trae la nota de ahora`() = runTest {
        val cuenta = com.avoqado.pos.core.domain.printing.CuentaDeLaNota("orden", hasta = 3)
        for ((hoy, dice) in listOf(null to "sin leche", com.avoqado.pos.core.domain.printing.NotaDeHoy("sin nuez") to "sin nuez", com.avoqado.pos.core.domain.printing.NotaDeHoy(null) to null)) {
            guarda("a", haceMin = 2)
            tabla.filas["a"] = tabla.filas.getValue("a").let { fila ->
                fila.copy(mensajeJson = KdsLanProtocol.encode(KdsLanProtocol.decodeComanda(fila.mensajeJson)!!.copy(notaDeLaCuenta = "sin leche")),
                    trabajoJson = Json.encodeToString(TrabajoPendiente.serializer(), Json.decodeFromString(TrabajoPendiente.serializer(), fila.trabajoJson!!).copy(cuenta = cuenta)))
            }
            coEvery { cuentas.notaDeHoy("venue-1", cuenta, any()) } returns hoy
            pasa()
            assertEquals(dice, mensajes.last().notaDeLaCuenta)
        }
        assertEquals(3, mensajes.size)
    }

    private suspend fun pasa(arranque: Long = 0L, ahora: Long = AHORA) = alDia.pasada("venue-1", arranque, ahora)

    @Test
    fun `P1 la pantalla que aparece recibe lo que le falta, de lo mas viejo a lo mas nuevo, con cuanto hace que se mando`() = runTest {
        guarda("nueva", haceMin = 2)
        guarda("vieja", haceMin = 30)

        pasa()

        assertEquals(listOf("barra vieja", "barra nueva"), llegadas)
        assertEquals(listOf(30 * MIN, 2 * MIN), mensajes.map { it.haceMillis })
        assertTrue("recibidas: ya no se deben", tabla.filas.isEmpty())
    }

    /**
     * Recién mandada la empuja su propio despacho, que luego puede insistir casi un minuto con una impresora apagada (Codex código r1 #6): a
     * los 15 s se le ofrece aunque siga en curso. Si la app se cerró a medias, al abrir ya nadie la empuja y no espera.
     */
    @Test
    fun `P1 la que sigue en su despacho se ofrece a los 15 segundos y la que dejo a medias un cierre de la app al abrir`() = runTest {
        guarda("a", haceMin = 0, soltada = false)
        pasa(arranque = AHORA - MIN, ahora = AHORA + 14_999)
        assertEquals(emptyList<String>(), llegadas)
        pasa(arranque = AHORA - MIN, ahora = AHORA + 15_000)
        assertEquals(listOf("barra a"), llegadas)

        guarda("b", haceMin = 0, soltada = false)
        pasa(arranque = AHORA + 1_000, ahora = AHORA + 2_000)
        assertEquals(listOf("barra a", "barra b"), llegadas)
    }

    /** Su fila es la prueba para la libreta de que esa hoja ya no hace falta; borrarla la imprimiría. */
    @Test
    fun `P1 si todavia debia su hoja, queda anotado que su pantalla ya la tiene y no se vuelve a mandar`() = runTest {
        guarda("a", haceMin = 1, debeHoja = true)
        val antes = tabla.filas.getValue("a")

        repeat(2) { pasa() }

        assertEquals(listOf("barra a"), llegadas)
        assertTrue(tabla.filas.getValue("a").enSuPantalla)
        assertEquals("lo demás de la fila no cambia", antes, tabla.filas.getValue("a").copy(mensajeJson = antes.mensajeJson))
    }

    /**
     * Codex código r4 #1: el SERVIDOR rechazó la ronda y el gerente la marca resuelta justo mientras su pantalla contesta. Ya la tiene: sin la
     * prueba, al volver la impresora saldría su hoja de respaldo. La de una estación con impresora propia no revive.
     */
    @Test
    fun `P1 si descartan la ronda mientras su pantalla contesta, queda solo la prueba de que ya la tiene`() = runTest {
        guarda("descartada", haceMin = 3, debeHoja = true); guarda("otra", haceMin = 2, debeHoja = true)
        guarda("con impresora", haceMin = 3, estacion = "st_postres", debeHoja = true, impresora = "imp")
        conectadas.value = listOf(barra, postres)
        val antes = tabla.filas.toMap()
        contesta = { _, m -> if (m.sourceKey == "otra") RECHAZO else ACUSE.also { tabla.borrarDeLaRonda("venue-1", m.sourceKey) } }

        pasa()

        assertEquals(mapOf("descartada" to antes.getValue("descartada").copy(mensajeJson = ""), "otra" to antes["otra"]), tabla.filas.toMap())
        assertEquals("es la que calla su hoja", listOf("descartada"), tabla.filas.values.filter { it.respaldoQueSobra() != null }.map { it.entregaId })
    }

    /** Con la pantalla apagada cada pasada gasta un intento, no uno por comanda; y como empieza en la que sigue, ninguna estorba a las demás. */
    @Test
    fun `P1 un silencio termina con esa estacion y la siguiente pasada empieza en la que sigue`() = runTest {
        for ((i, folio) in listOf("a", "b", "c").withIndex()) guarda(folio, haceMin = 10L - i)
        contesta = { _, _ -> SILENCIO }

        repeat(4) { pasa() }

        assertEquals(listOf("barra a", "barra b", "barra c", "barra a"), llegadas)
        assertEquals(3, tabla.filas.size)
    }

    @Test
    fun `P1 un rechazo no detiene a las que siguen y una estacion muda no detiene a la otra`() = runTest {
        conectadas.value = listOf(barra, postres)
        guarda("a", haceMin = 9); guarda("b", haceMin = 8)
        guarda("c", haceMin = 7, estacion = "st_postres"); guarda("d", haceMin = 6, estacion = "st_postres")
        contesta = { _, m -> if (m.stationId == "st_postres") SILENCIO else if (m.sourceKey == "a") RECHAZO else ACUSE }

        pasa()

        assertEquals(setOf("barra a", "barra b", "postres c"), llegadas.toSet())
        assertEquals(setOf("a", "c", "d"), tabla.filas.keys.toSet())
    }

    /** La cancelación hecha sin red todavía puede acabar rechazada: se vuelve a preguntar en cada pasada. */
    @Test
    fun `P1 lo cancelado no se manda y su copia se queda por si la cancelacion no procede`() = runTest {
        guarda("a", haceMin = 1)
        coEvery { cola.sigueEnPie("venue-1", any()) } returns false
        pasa()
        assertEquals(emptyList<String>(), llegadas)
        assertEquals(setOf("a"), tabla.filas.keys.toSet())

        coEvery { cola.sigueEnPie("venue-1", any()) } returns true
        pasa()
        assertEquals(listOf("barra a"), llegadas)
    }

    @Test
    fun `P1 si ya no queda nada de ella en la cuenta no se manda`() = runTest {
        guarda("a", haceMin = 1)
        coEvery { preparacion.paraPantalla(any()) } returns null
        pasa()
        assertEquals(emptyList<String>(), llegadas)
        assertEquals(setOf("a"), tabla.filas.keys.toSet())
    }

    /** Codex plan r2 #1: descartan la ronda (se borran sus copias) justo mientras la caja la está armando. */
    @Test
    fun `P1 si su copia se borra mientras se arma no se manda`() = runTest {
        guarda("a", haceMin = 1); guarda("b", haceMin = 1)
        coEvery { cola.sigueEnPie("venue-1", match { it.sourceKey == "a" }) } coAnswers { tabla.filas.remove("a"); true }
        coEvery { preparacion.paraPantalla(match { it.sourceKey == "b" }) } coAnswers { tabla.filas.remove("b"); ComandaTardia(firstArg()) }
        pasa()
        assertEquals(emptyList<String>(), llegadas)
    }

    @Test
    fun `P1 si cambian de sucursal a media pasada no se manda lo demas`() = runTest {
        guarda("a", haceMin = 2); guarda("b", haceMin = 1)
        contesta = { _, _ -> sucursal = "venue-2"; ACUSE }
        pasa()
        assertEquals(listOf("barra a"), llegadas)
        assertEquals(setOf("b"), tabla.filas.keys.toSet())
    }

    @Test
    fun `P1 los avances de otros aparatos van antes que su comanda, y un no a un avance no la detiene`() = runTest {
        guarda("a", haceMin = 2)
        val avance = PreparationPeerProgress(venueId = "venue-1", deviceId = "otra", staffId = "mesero", deliveryId = "x:0", intentId = "x",
            action = PreparationAction.RELEASE, quantity = 1, items = emptyList())
        coEvery { preparacion.paraPantalla(any()) } answers { ComandaTardia(firstArg(), listOf(avance, avance.copy(deliveryId = "y:0"))) }
        pasa()
        assertEquals(listOf("avance", "avance", "barra a"), llegadas)

        guarda("b", haceMin = 1)
        llegadas.clear()
        contestaAlAvance = null
        pasa()
        assertEquals("sin respuesta: la comanda espera a la siguiente pasada", listOf("avance"), llegadas)
        assertEquals(setOf("b"), tabla.filas.keys.toSet())
    }

    /** Dos líneas de 40 KB. Con la primera nada más, la cocina vería media comanda creyendo que es toda. */
    @Test
    fun `P1 la que no cabe en una linea va en partes y cuenta como recibida solo con todas`() = runTest {
        guarda("a", haceMin = 1, items = (1..4).map { KdsComandaItem("$it", "Café", 1, notes = "x".repeat(20_000)) })
        contesta = { _, m -> if (m.items.first().id == "3") RECHAZO else ACUSE }
        pasa()
        assertEquals(listOf(listOf("1", "2"), listOf("3", "4")), mensajes.map { m -> m.items.map { it.id } })
        assertEquals(setOf("a"), tabla.filas.keys.toSet())

        mensajes.clear()
        contesta = { _, _ -> RECHAZO }
        pasa()
        assertEquals("la segunda espera el sí de la primera", listOf(listOf("1", "2")), mensajes.map { m -> m.items.map { it.id } })

        contesta = { _, _ -> ACUSE }
        pasa()
        assertTrue(tabla.filas.isEmpty())
    }

    /** El lector de la pantalla la cortaría sin contestar, y ese silencio dejaría sin su turno a las demás de la estación. */
    @Test
    fun `P1 una venta de un solo Listo que no cabe por el WiFi no se manda ni detiene a las que siguen`() = runTest {
        guarda("enorme", haceMin = 9, items = listOf(KdsComandaItem("1", "Café", 1, notes = "x".repeat(70_000))), porProducto = false)
        guarda("b", haceMin = 8)
        contesta = { _, m -> if (m.sourceKey == "enorme") SILENCIO else ACUSE }
        pasa()
        assertEquals(listOf("barra b"), llegadas)
        assertEquals(setOf("enorme"), tabla.filas.keys.toSet())
    }

    @Test
    fun `P1 lo de hace mas de 8 horas no se manda y con el reloj adelantado viaja como recien mandada`() = runTest {
        guarda("de ayer", haceMin = 8 * 60 + 1)
        guarda("del futuro", haceMin = -5)
        pasa()
        assertEquals(listOf("barra del futuro"), llegadas)
        assertEquals(0L, mensajes.single().haceMillis)
    }

    @Test
    fun `P1 solo se buscan pantallas cuando a una comanda le falta la suya, una vez por pasada`() = runTest {
        pasa()
        guarda("a", haceMin = 1)
        contesta = { _, _ -> SILENCIO }
        pasa()
        verify(exactly = 0) { transporte.refrescarPeers() }

        guarda("c", haceMin = 1, estacion = "st_postres"); guarda("d", haceMin = 1, estacion = "st_hornos")
        pasa()
        verify(exactly = 1) { transporte.refrescarPeers() }
    }

    /**
     * Android no avisa que una pantalla ya conocida abrió su Tablero: hay que volver a preguntarle, y contesta en un par de segundos. Se le
     * manda en ESA pasada: esperando a la siguiente, la cocina veía su Tablero vacío hasta 22 s (medido en Windows, 22-dic).
     */
    @Test
    fun `P1 se espera un momento a que aparezca la pantalla y se le manda en la misma pasada`() = runTest {
        guarda("a", haceMin = 1)
        conectadas.value = emptyList()
        pasa()
        assertEquals("no apareció: se rinde a los 3 s", 3_000L, currentTime)
        assertEquals(emptyList<String>(), llegadas)
        verify(exactly = 0) { avances.wake(any()) }

        every { transporte.refrescarPeers() } answers { launch { delay(2_000); conectadas.value = listOf(barra) }; true }
        pasa()
        assertEquals(5_000L, currentTime)
        assertEquals(listOf("barra a"), llegadas)
    }

    /** Una estación sin pantalla no gasta su turno: cuando aparece, empieza por la más vieja. Y lo que la caja liberó sale con ella. */
    @Test
    fun `P1 una estacion sin pantalla no detiene a la otra ni pierde su lugar, y los avances propios se despiertan una vez`() = runTest {
        guarda("a", haceMin = 3)
        guarda("c", haceMin = 2, estacion = "st_postres"); guarda("d", haceMin = 1, estacion = "st_postres")
        pasa()
        assertEquals(listOf("barra a"), llegadas)
        verify(exactly = 1) { avances.wake("venue-1") }

        conectadas.value = listOf(barra, postres)
        pasa()
        assertEquals(listOf("barra a", "postres c", "postres d"), llegadas)
    }

    /** El papel comparte reloj con esto: una fila larga no lo puede retener. */
    @Test
    fun `P1 con muchas la pasada se corta a los 8 segundos y la siguiente sigue donde se quedo`() = runTest {
        for ((i, folio) in listOf("a", "b", "c", "d", "e").withIndex()) guarda(folio, haceMin = 10L - i)
        var segundos = 0L
        alDia.nanoTime = { segundos * 1_000_000_000L }
        contesta = { _, _ -> segundos += 3; RECHAZO }
        pasa()
        assertEquals(listOf("barra a", "barra b", "barra c"), llegadas)
        pasa()
        assertEquals(listOf("barra a", "barra b", "barra c", "barra d", "barra e", "barra a"), llegadas)
    }

    @Test
    fun `P1 una que truena o que no se puede leer no detiene a las demas`() = runTest {
        guarda("rota", haceMin = 9); guarda("truena", haceMin = 8); guarda("buena", haceMin = 7)
        tabla.filas["rota"] = tabla.filas.getValue("rota").copy(mensajeJson = "{roto")
        coEvery { preparacion.paraPantalla(match { it.sourceKey == "truena" }) } throws IllegalStateException("base ocupada")
        pasa()
        assertEquals(listOf("barra buena"), llegadas)
        assertEquals(setOf("rota", "truena"), tabla.filas.keys.toSet())
    }

    @Test
    fun `con dos pantallas en la estacion basta que una la reciba`() = runTest {
        conectadas.value = listOf(barra, barra.copy(deviceId = "barra-2"))
        contesta = { peer, _ -> if (peer.deviceId == "barra") SILENCIO else ACUSE }
        guarda("a", haceMin = 1)
        pasa()
        assertEquals(setOf("barra a", "barra-2 a"), llegadas.toSet())
        assertTrue(tabla.filas.isEmpty())
    }

    /** La banda «La pantalla de Barra no se alcanza por el WiFi» se apaga con el primer sí; estos intentos nunca la prenden. */
    @Test
    fun `P1 el acuse limpia la racha de la estacion y un silencio no cuenta como falla`() = runTest {
        repeat(2) { rachaDeLaCaja.registrar(setOf("st_barra"), emptySet()) }
        guarda("a", haceMin = 1)
        contesta = { _, _ -> SILENCIO }
        pasa()
        assertEquals(emptySet<String>(), rachaDeLaCaja.sinAlcance.value)

        rachaDeLaCaja.registrar(setOf("st_barra"), emptySet())
        assertEquals(setOf("st_barra"), rachaDeLaCaja.sinAlcance.value)
        contesta = { _, _ -> ACUSE }
        pasa()
        assertEquals(emptySet<String>(), rachaDeLaCaja.sinAlcance.value)
    }
}

package com.avoqado.pos.kds.presentation

import android.content.Context
import android.content.SharedPreferences
import android.media.RingtoneManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.kds.data.KDSRepository
import com.avoqado.pos.kds.data.KdsHttpException
import com.avoqado.pos.kds.data.KdsPrefs
import com.avoqado.pos.kds.data.KdsTicketsLocalesStore
import com.avoqado.pos.kds.data.ReceptorDeComandas
import com.avoqado.pos.kds.domain.CanalReparto
import com.avoqado.pos.kds.domain.AccionDeCocina
import com.avoqado.pos.kds.domain.AvisoDeCocina
import com.avoqado.pos.kds.domain.EstadoRepartidor
import com.avoqado.pos.kds.domain.KDSOrder
import com.avoqado.pos.kds.domain.KDSOrderItem
import com.avoqado.pos.kds.domain.KDSOrderStatus
import com.avoqado.pos.kds.domain.KdsTicketLocal
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts as Conteos
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.Repartidor
import com.avoqado.pos.kds.domain.RetiroRespuesta
import com.avoqado.pos.kds.domain.TextosDeCocina
import com.avoqado.pos.kds.domain.TextosDeReparto
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.printing.routing.StationInfo
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.Runs
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import javax.inject.Provider

/**
 * La pantalla de cocina E (spec 2026-09-27 §4 «Tablet» y §7). El ViewModel NO sondea en `init`: la pantalla llama
 * `mientrasSeVe()`; aquí se llama `refrescar()` a mano, así que no hay bucle que colgar `runTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KDSViewModelTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val repo = mockk<KDSRepository>(relaxed = true)
    private val printConfig = mockk<PrintConfigRepository>(relaxed = true)
    private val prefs = mockk<KdsPrefs>(relaxed = true)
    private val roleManager = mockk<RoleManager>()
    private val planManager = mockk<PlanManager>()
    private val receptorActivo = MutableStateFlow(false)
    private val receptor = mockk<ReceptorDeComandas>(relaxed = true) { every { activo } returns receptorActivo }
    private val locales = MutableStateFlow<List<KdsTicketLocal>>(emptyList())
    private val ticketsLocales = mockk<KdsTicketsLocalesStore>(relaxed = true) {
        every { deLaEstacion(any(), any()) } returns locales
        // Como Room: lo que se escribe vuelve a emitir el flujo de la estación.
        coEvery { retirarPendientes(any()) } answers {
            val folios = firstArg<Collection<String>>()
            locales.value = locales.value.filterNot { it.listaEnMillis == null && it.sourceKey in folios }
        }
        coEvery { quitarLista(any()) } answers {
            val folio = firstArg<String>()
            locales.value = locales.value.map { if (it.sourceKey == folio) it.copy(listaEnMillis = null) else it }
        }
    }
    private val acuses = MutableSharedFlow<SyncAck>()
    private val cola = mockk<SyncOutbox>(relaxed = true) { every { acks } returns acuses }

    private fun local(folio: String, recibida: Long, lista: Long? = null) = KdsTicketLocal(
        sourceKey = folio, venueId = "v1", stationId = "st-barra", orderNumber = "77", orderType = "Mesa 8",
        items = listOf(KDSOrderItem("l-1", "Café", 2)), recibidaEnMillis = recibida, listaEnMillis = lista,
    )

    private val barra = StationInfo(id = "st-barra", name = "Barra", hasKitchenDisplay = true)
    private var config = PrintConfig(stations = listOf(barra), version = "v1")

    private fun comanda(id: String, creada: Long, needsAcceptance: Boolean = false, needsPrint: Boolean = false, sourceKey: String? = "sale:$id:st-barra") =
        KDSOrder(
            id = id, orderId = "o-$id", orderNumber = id, orderType = "En tienda",
            needsAcceptance = needsAcceptance, needsPrint = needsPrint,
            items = listOf(KDSOrderItem(id = "i-$id", productName = "Taco", quantity = 1)),
            createdAt = creada, status = KDSOrderStatus.NEW, sourceKey = sourceKey, printStationId = "st-barra",
        )

    /**
     * @param kdsPrefs `prefs` (el doble) salvo en las pruebas de la foto del tablero, que usan un [prefsEnDisco] REAL.
     * @param lectura lo que contesta el servidor a la lectura del tablero.
     */
    private suspend fun armar(
        guardada: String? = "st-barra",
        comandas: List<KDSOrder> = listOf(comanda("k1", 1_000), comanda("k2", 2_000)),
        kdsPrefs: KdsPrefs = prefs,
        lectura: Result<List<KDSOrder>> = Result.success(comandas),
        preparacion: com.avoqado.pos.kds.data.KitchenPreparationRepository? = null,
        entrega: com.avoqado.pos.kds.data.PreparationDeliveryService? = null,
    ): KDSViewModel {
        every { repo.venueIdActual() } returns "v1"
        every { printConfig.getCurrentConfig() } answers { config }
        every { prefs.estacion("v1") } returns guardada
        every { prefs.sonido } returns true
        every { prefs.letraGrande } returns false
        every { prefs.foto(any(), any(), any()) } returns null
        every { roleManager.role } returns "MANAGER"
        every { roleManager.canManagePrinters } returns true
        every { planManager.hasFeature("KITCHEN_DISPLAY") } returns true
        every { planManager.requiredTierLabel("KITCHEN_DISPLAY") } returns "Pro"
        coEvery { repo.fetchOrders(any()) } returns lectura
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers {
            repo.fetchOrders(firstArg()).map { KDSRepository.BoardPage(it) }
        }
        coEvery { repo.fetchDeliveryChannels() } returns Result.success(emptyList())
        return KDSViewModel(
            repo, mockk(relaxed = true), mockk(relaxed = true), printConfig, Provider { cola },
            kdsPrefs, roleManager, planManager, mockk(relaxed = true),
            receptor, ticketsLocales, preparationRepository = preparacion, preparationDelivery = entrega,
        ).also { it.refrescar() }
    }

    /** Codex 3.6 (#2): un `KdsPrefs` REAL sobre un disco en memoria (patrón de `KdsPrefsTest`): sobrevive al ViewModel. */
    private fun prefsEnDisco(estacion: String = "st-barra"): KdsPrefs {
        val guardado = mutableMapOf<String, Any?>()
        val editor = mockk<SharedPreferences.Editor>()
        val sp = mockk<SharedPreferences>()
        every { sp.getString(any(), any()) } answers { guardado[firstArg<String>()] as String? ?: secondArg<String?>() }
        every { sp.getBoolean(any(), any()) } answers { guardado[firstArg<String>()] as Boolean? ?: secondArg<Boolean>() }
        every { sp.edit() } returns editor
        every { editor.putString(any(), any()) } answers { guardado[firstArg<String>()] = secondArg<String?>(); editor }
        every { editor.apply() } just Runs
        val context = mockk<Context> { every { getSharedPreferences("avoqado_kds", Context.MODE_PRIVATE) } returns sp }
        return KdsPrefs(context).also { it.guardarEstacion("v1", estacion) }
    }

    private val sinInternet = Result.failure<List<KDSOrder>>(IOException("sin internet"))

    @Test fun `board pagination keeps server total and the last good page when the next request fails`() = runTest {
        val vm = armar(comandas = listOf(comanda("first", 1)))
        coEvery { repo.fetchBoardPage("st-barra", 0, any(), any()) } returns Result.success(
            KDSRepository.BoardPage(listOf(comanda("first", 1)), total = 205, nextOffset = 100))
        vm.refrescar()
        assertEquals(205, vm.boardPaging.value.total)
        assertEquals(100, vm.boardPaging.value.nextOffset)
        coEvery { repo.fetchBoardPage("st-barra", 100, any(), any()) } returns Result.failure(IOException("sin internet"))
        vm.nextBoardPage(); runCurrent()
        assertEquals(0, vm.boardPaging.value.offset)
        assertEquals(listOf("first"), vm.comandas.value.map { it.id })
        coEvery { repo.fetchBoardPage("st-barra", 100, any(), any()) } returns Result.success(
            KDSRepository.BoardPage(listOf(comanda("second", 2)), total = 205, nextOffset = 200))
        vm.nextBoardPage(); runCurrent()
        assertEquals(100, vm.boardPaging.value.offset)
        assertEquals(200, vm.boardPaging.value.nextOffset)
        assertEquals(listOf("second"), vm.comandas.value.map { it.id })
        vm.previousBoardPage(); runCurrent()
        assertEquals(0, vm.boardPaging.value.offset)
        assertEquals(205, vm.boardPaging.value.total)
        assertEquals(listOf("first"), vm.comandas.value.map { it.id })
    }

    @Test
    fun `P1 abrir la pantalla nunca la prende`() = runTest {
        config = PrintConfig(stations = listOf(barra.copy(hasKitchenDisplay = false)), version = "v1")
        val vm = armar()
        assertTrue(vm.vista.value is VistaDeCocina.SinPantalla)
        coVerify(exactly = 0) { repo.setKitchenDisplay(any(), any()) }
    }

    @Test
    fun `P1 la estacion guardada que ya no existe regresa al selector y lo dice`() = runTest {
        val vm = armar(guardada = "st-borrada")
        val vista = vm.vista.value as VistaDeCocina.ElegirEstacion
        assertTrue(vista.laGuardadaYaNoExiste)
        assertEquals(listOf("st-barra"), vista.estaciones.map { it.id })
        coVerify(exactly = 0) { repo.fetchOrders(any()) }
    }

    @Test
    fun `elegir una estacion la guarda en el aparato y trae SUS comandas`() = runTest {
        val vm = armar(guardada = null)
        vm.elegirEstacion("st-barra")
        verify { prefs.guardarEstacion("v1", "st-barra") }
        coVerify { repo.fetchOrders("st-barra") }
        assertEquals(listOf("k1", "k2"), vm.comandas.value.map { it.id })
    }

    @Test
    fun `P1 LISTO sin red SIN folio (Uber) regresa la comanda a su lugar y lo dice sin rojo`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.bumpOrder("k1") } coAnswers { puerta.await(); Result.failure(IOException("sin red")) }
        val vm = armar(comandas = listOf(comanda("k1", 1_000, sourceKey = null), comanda("k2", 2_000)))

        vm.listo("k1")
        assertEquals("optimista: se quita al instante", listOf("k2"), vm.comandas.value.map { it.id })
        puerta.complete(Unit)
        advanceUntilIdle()

        assertEquals("el servidor no se enteró: regresa a su lugar", listOf("k1", "k2"), vm.comandas.value.map { it.id })
        assertEquals(AvisoDeCocina(AccionDeCocina.LISTO.sinRed, esError = false), vm.avisos.value.firstOrNull())
        assertTrue(vm.sinConexion.value)
    }

    @Test
    fun `LISTO con red quita la comanda y no avisa nada`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        val vm = armar()
        vm.listo("k1")
        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })
        assertNull(vm.avisos.value.firstOrNull())
    }

    @Test
    fun `P1 marcar todas deja fuera el delivery que nadie ha aceptado`() = runTest {
        coEvery { repo.bumpBatch(any()) } returns Result.success(1)
        val vm = armar(comandas = listOf(comanda("k1", 1_000), comanda("k2", 2_000, needsAcceptance = true)))
        vm.marcarTodasListas()
        coVerify { repo.bumpBatch(listOf("k1")) }
    }

    @Test
    fun `sin red el tablero conserva lo que ya tenia y lo dice, y al volver se quita solo`() = runTest {
        val vm = armar()
        coEvery { repo.fetchOrders(any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar()
        assertEquals(listOf("k1", "k2"), vm.comandas.value.map { it.id })
        assertTrue(vm.sinConexion.value)

        coEvery { repo.fetchOrders(any()) } returns Result.success(emptyList())
        vm.refrescar()
        assertFalse(vm.sinConexion.value)
    }

    @Test
    fun `P1 sin red y sin config guardada lo dice en vez de decir que no hay estaciones`() = runTest {
        config = PrintConfig() // version "" = este aparato nunca vio la config
        val vm = armar(guardada = "st-barra")
        val vista = vm.vista.value as VistaDeCocina.ElegirEstacion
        assertTrue(vm.sinConexion.value)
        assertFalse("sin config no se afirma que la estación desapareció", vista.laGuardadaYaNoExiste)
    }

    @Test
    fun `P2 prender con doble toque manda UNA sola peticion`() = runTest {
        config = PrintConfig(stations = listOf(barra.copy(hasKitchenDisplay = false)), version = "v1")
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.setKitchenDisplay("st-barra", true) } coAnswers { puerta.await(); Result.success(Unit) }
        val vm = armar()

        vm.cambiarPantalla(prender = true)
        vm.cambiarPantalla(prender = true)
        puerta.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.setKitchenDisplay(any(), any()) }
        assertEquals(TextosDeCocina.prendida("Barra"), vm.exito.value)
        assertFalse(vm.cambiandoPantalla.value)
    }

    @Test
    fun `P1 el rechazo de la puerta de lanzamiento se explica, no se pinta como error`() = runTest {
        config = PrintConfig(stations = listOf(barra.copy(hasKitchenDisplay = false)), version = "v1")
        coEvery { repo.setKitchenDisplay(any(), any()) } returns Result.failure(KdsHttpException(403, "KITCHEN_DISPLAY_NOT_RELEASED", "x"))
        val vm = armar()
        vm.cambiarPantalla(prender = true)
        assertEquals(AvisoDeCocina(TextosDeCocina.NO_LANZADA, esError = false), vm.avisos.value.firstOrNull())
        assertNull(vm.exito.value)
    }

    @Test
    fun `P1 recientes sin red no dice que no hubo nada`() = runTest {
        coEvery { repo.fetchRecientes("st-barra") } returns Result.failure(IOException("sin red"))
        val vm = armar()

        vm.abrirRecientes()

        assertTrue("no se toca lo que ya había, pero tampoco se afirma vacío", vm.recientes.value.isEmpty())
        assertEquals(AvisoDeCocina(AccionDeCocina.RECIENTES.sinRed, esError = false), vm.recientesNoLeidas.value)
    }

    @Test
    fun `recientes leer con exito limpia el aviso de fallo anterior`() = runTest {
        coEvery { repo.fetchRecientes("st-barra") } returns Result.failure(IOException("sin red"))
        val vm = armar()
        vm.abrirRecientes()
        assertTrue(vm.recientesNoLeidas.value != null)

        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(comanda("k9", 500)))
        vm.abrirRecientes()

        assertNull(vm.recientesNoLeidas.value)
        assertEquals(listOf("k9"), vm.recientes.value.map { it.id })
    }

    // QA del conjunto 2 (21-nov): con una sola tarjeta la cabecera seguía diciendo «1–2 de 2».
    @Test
    fun `la cabecera cuenta las tarjetas que se ven, no solo la ultima lectura del servidor`() {
        val leida = KDSViewModel.BoardPaging(offset = 0, total = 2, count = 2)
        assertEquals("1–1 de 1 comandas", rangoDeComandas(leida, 1)) // la cocina terminó una aquí (sin red)
        assertEquals("1–2 de 2 comandas", rangoDeComandas(KDSViewModel.BoardPaging(total = 1, count = 1), 2)) // llegó una por WiFi
        assertEquals("0–0 de 0 comandas", rangoDeComandas(leida, 0))
        assertEquals("101–150 de 205 comandas", rangoDeComandas(KDSViewModel.BoardPaging(offset = 100, total = 205, count = 50), 50))
    }

    // QA del conjunto (20-nov): al volver la red, «Recientes» se quedaba en «Sin conexión…» hasta cerrarla y abrirla otra vez.
    @Test
    fun `al primer sondeo bueno la hoja de Recientes abierta deja el Sin conexion y vuelve a leer`() = runTest {
        coEvery { repo.fetchRecientes("st-barra") } returns Result.failure(IOException("sin red"))
        val vm = armar()
        vm.abrirRecientes()
        advanceUntilIdle()
        assertEquals(AvisoDeCocina(AccionDeCocina.RECIENTES.sinRed, esError = false), vm.recientesNoLeidas.value)

        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(comanda("k9", 500)))
        vm.refrescar() // el sondeo del tablero ya contesta
        advanceUntilIdle()

        assertNull(vm.recientesNoLeidas.value)
        assertEquals(listOf("k9"), vm.recientes.value.map { it.id })
    }

    // QA del conjunto (20-nov): «Sin conexión. Se usa la capacidad confirmada…» se quedaba en la barra con la red de vuelta.
    @Test
    fun `al primer sondeo bueno ningun aviso de Sin conexion se queda en la barra y se reconfirman las capacidades`() = runTest {
        val preparacion = mockk<com.avoqado.pos.kds.data.KitchenPreparationRepository>(relaxed = true)
        every { preparacion.capabilities } returns kotlinx.coroutines.flow.MutableStateFlow(
            com.avoqado.pos.kds.domain.PreparationCapabilities(version = 1, enabled = true, kitchenDoneVersion = 1))
        coEvery { preparacion.merge(any(), any(), any()) } answers { secondArg() }
        coEvery { preparacion.pendingKeys(any(), any()) } returns emptySet()
        val avisoDelRepositorio = kotlinx.coroutines.flow.MutableStateFlow<String?>("Sin conexión. Se usa la capacidad confirmada en este aparato.")
        every { preparacion.notice } returns avisoDelRepositorio
        coEvery { preparacion.refreshCapabilities("v1") } answers { avisoDelRepositorio.value = null }
        val conTiempos = comanda("k5", 500).copy(preparationVersion = 1, items = listOf(KDSOrderItem(id = "i-k5", productName = "Pozole",
            quantity = 1, externalId = "sync:r:0", preparation = com.avoqado.pos.kds.domain.PreparationCounts(PENDING = 1))))
        every { repo.venueIdActual() } returns "v1"
        every { printConfig.getCurrentConfig() } answers { config }
        every { prefs.estacion("v1") } returns "st-barra"
        every { prefs.foto(any(), any(), any()) } returns null
        every { roleManager.role } returns "KITCHEN"
        every { roleManager.canManagePrinters } returns false
        every { planManager.hasFeature("KITCHEN_DISPLAY") } returns true
        every { planManager.requiredTierLabel("KITCHEN_DISPLAY") } returns "Pro"
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(conTiempos))
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { repo.fetchOrders(firstArg()).map { KDSRepository.BoardPage(it) } }
        coEvery { repo.fetchDeliveryChannels() } returns Result.success(emptyList())
        val vm = KDSViewModel(
            repo, mockk(relaxed = true), mockk(relaxed = true), printConfig, Provider { cola },
            prefs, roleManager, planManager, mockk(relaxed = true),
            receptor, ticketsLocales, preparationRepository = preparacion,
        )

        vm.refrescar()
        advanceUntilIdle()

        assertNull(vm.avisos.value.firstOrNull()) // la lectura del tablero fue buena: el «Sin conexión» viejo del repositorio no se pinta
        coVerify { preparacion.refreshCapabilities("v1") }

        // hz:f9598584:D4: sin red ya lo dice la franja de arriba; abajo no sale otra barra que tapa «Terminar comanda».
        coEvery { repo.fetchOrders(any()) } returns Result.failure(IOException("sin red"))
        avisoDelRepositorio.value = "Sin conexión: se usa lo último que se guardó en este aparato."
        vm.refrescar()
        advanceUntilIdle()
        assertTrue(vm.sinConexion.value)
        assertNull(vm.avisos.value.firstOrNull())

        // Lo demás que dice el repositorio sí se sigue leyendo sin red.
        val rechazo = "Una acción no fue aceptada. Actualiza y revisa el producto."
        avisoDelRepositorio.value = rechazo
        vm.refrescar()
        advanceUntilIdle()
        assertEquals(rechazo, vm.avisos.value.firstOrNull()?.texto)
    }

    @Test
    fun `D17 la comanda que la cocina termino sale del tablero y no vuelve a parpadear con la copia vieja`() = runTest {
        val preparacion = mockk<com.avoqado.pos.kds.data.KitchenPreparationRepository>(relaxed = true)
        every { preparacion.capabilities } returns kotlinx.coroutines.flow.MutableStateFlow(
            com.avoqado.pos.kds.domain.PreparationCapabilities(version = 1, enabled = true, kitchenDoneVersion = 1))
        coEvery { preparacion.merge(any(), any(), any()) } answers {
            secondArg<List<com.avoqado.pos.kds.domain.PreparationLine>>().map { it.copy(preparation = com.avoqado.pos.kds.domain.PreparationCounts(READY = 1)) }
        }
        coEvery { preparacion.pendingKeys(any(), any()) } returns emptySet()
        // Un mock relajado devuelve un objeto cualquiera como aviso: al leerlo como texto truena y la tablet cae a la copia del servidor.
        every { preparacion.notice } returns kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        // La foto (sin red) todavía la trae «Preparando»; la cocina ya la dejó Lista en este aparato.
        val conTiempos = comanda("k5", 500).copy(preparationVersion = 1, items = listOf(KDSOrderItem(id = "i-k5", productName = "Pozole",
            quantity = 1, externalId = "sync:r:0", preparation = com.avoqado.pos.kds.domain.PreparationCounts(PREPARING = 1))))
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(conTiempos, comanda("k1", 1_000)))
        every { repo.venueIdActual() } returns "v1"
        every { printConfig.getCurrentConfig() } answers { config }
        every { prefs.estacion("v1") } returns "st-barra"
        every { prefs.foto(any(), any(), any()) } returns null
        every { roleManager.role } returns "KITCHEN"
        every { roleManager.canManagePrinters } returns false
        every { planManager.hasFeature("KITCHEN_DISPLAY") } returns true
        every { planManager.requiredTierLabel("KITCHEN_DISPLAY") } returns "Pro"
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { repo.fetchOrders(firstArg()).map { KDSRepository.BoardPage(it) } }
        coEvery { repo.fetchDeliveryChannels() } returns Result.success(emptyList())
        val vm = KDSViewModel(
            repo, mockk(relaxed = true), mockk(relaxed = true), printConfig, Provider { cola },
            prefs, roleManager, planManager, mockk(relaxed = true),
            receptor, ticketsLocales, preparationRepository = preparacion,
        )
        // Desde la PRIMERA pintura (abrir la app sin red, Codex r5 #3) y en las siguientes (r4 D4): ni un instante con la copia vieja.
        val pinturas = mutableListOf<List<String>>()
        val vigia = backgroundScope.launch { vm.comandas.collect { pinturas.add(it.map { o -> o.id }) } }
        vm.refrescar()
        advanceUntilIdle()
        assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
        vm.refrescar()
        advanceUntilIdle()
        vigia.cancel()
        assertTrue(pinturas.none { "k5" in it })
    }

    @Test
    fun `D17 deshacer una comanda con tiempos manda la hora en que la cocina la termino`() = runTest {
        val conTiempos = comanda("k9", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_123)
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(conTiempos, comanda("k8", 400)))
        coEvery { repo.recall(any(), any()) } returns Result.success(Unit)
        val vm = armar()

        vm.abrirRecientes()
        vm.deshacer("k9")
        vm.abrirRecientes()
        vm.deshacer("k8")

        coVerify { repo.recall("k9", 1_700_000_000_123) }
        coVerify { repo.recall("k8", null) } // la de un solo Listo, como siempre
    }

    @Test
    fun `D17 si Deshacer no puede, el porque sale dentro de la hoja de Recientes`() = runTest {
        val conTiempos = comanda("k9", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_123)
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(conTiempos))
        coEvery { repo.recall(any(), any()) } returns Result.failure(
            KdsHttpException(409, "KDS_RECALL_NOTHING_READY", "Ya no queda nada listo en esta comanda: se entregó o se canceló."))
        val vm = armar()
        vm.abrirRecientes()
        vm.deshacer("k9")
        assertEquals("Ya no queda nada listo en esta comanda: se entregó o se canceló.", vm.avisoDeRecientes.value["k9"]?.texto)
        vm.abrirRecientes()
        assertTrue(vm.avisoDeRecientes.value.isEmpty()) // al volver a abrir, sin el aviso viejo
    }

    @Test
    fun `D17 la lectura de una hoja ya cerrada no pisa la de la hoja abierta`() = runTest {
        val conTiempos = comanda("k9", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_123)
        val primera = kotlinx.coroutines.CompletableDeferred<Result<List<KDSOrder>>>()
        coEvery { repo.fetchRecientes("st-barra") } coAnswers { primera.await() } andThen Result.success(listOf(conTiempos))
        val vm = armar()
        vm.abrirRecientes() // se queda leyendo
        vm.abrirRecientes() // la cerró y la volvió a abrir: esta sí lee
        assertEquals(listOf("k9"), vm.recientes.value.map { it.id })
        primera.complete(Result.failure(java.io.IOException("se cayó")))
        advanceUntilIdle()
        assertEquals(listOf("k9"), vm.recientes.value.map { it.id })
        assertNull(vm.recientesNoLeidas.value)
    }

    @Test
    fun `D17 un Deshacer a la vez - mientras va al servidor no se abre otra hoja ni se toca otro, y al confirmarse la hoja se cierra`() = runTest {
        val a1 = comanda("k1", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_001)
        val b1 = comanda("k2", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_002)
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(a1, b1))
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<Unit>>()
        coEvery { repo.recall(any(), any()) } coAnswers { respuesta.await() }
        val vm = armar()
        vm.abrirRecientes()
        vm.deshacer("k1")
        assertTrue(vm.deshaciendo.value)
        vm.deshacer("k2") // ignorado
        vm.cerrarRecientes()
        vm.abrirRecientes() // ignorado mientras va el Deshacer
        assertFalse(vm.recientesAbierta.value)
        respuesta.complete(Result.success(Unit))
        advanceUntilIdle()
        assertFalse(vm.deshaciendo.value)
        coVerify(exactly = 1) { repo.recall(any(), any()) }
    }

    @Test
    fun `D17 al confirmarse el Deshacer la hoja abierta se cierra`() = runTest {
        val a1 = comanda("k1", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_001)
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(a1))
        coEvery { repo.recall(any(), any()) } returns Result.success(Unit)
        val vm = armar()
        vm.abrirRecientes()
        assertTrue(vm.recientesAbierta.value)
        vm.deshacer("k1")
        assertFalse(vm.recientesAbierta.value)
    }

    @Test
    fun `D17 abrir Recientes arranca vacia y leyendo, sin filas de la apertura anterior`() = runTest {
        val cocina = comanda("k1", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_123)
        val lectura = kotlinx.coroutines.CompletableDeferred<Result<List<KDSOrder>>>()
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(cocina)) coAndThen { lectura.await() }
        val vm = armar()
        vm.abrirRecientes()
        assertEquals(listOf("k1"), vm.recientes.value.map { it.id })
        vm.abrirRecientes()
        assertEquals(emptyList<KDSOrder>(), vm.recientes.value)
        assertTrue(vm.recientesLeyendo.value)
    }

    @Test
    fun `D17 cerrar la hoja descarta su lectura tardia`() = runTest {
        val lectura = kotlinx.coroutines.CompletableDeferred<Result<List<KDSOrder>>>()
        coEvery { repo.fetchRecientes("st-barra") } coAnswers { lectura.await() }
        val vm = armar()
        vm.abrirRecientes() // se queda leyendo
        vm.cerrarRecientes()
        lectura.complete(Result.failure(java.io.IOException("se cayó")))
        advanceUntilIdle()
        assertNull(vm.recientesNoLeidas.value)
        assertFalse(vm.recientesLeyendo.value)
        assertNull(vm.avisos.value.firstOrNull())
    }

    @Test
    fun `D17 el porque de un Deshacer con la hoja ya cerrada va a la barra del tablero, no a una hoja nueva`() = runTest {
        val conTiempos = comanda("k9", 500).copy(preparationVersion = 1, completedAt = 1_700_000_000_123)
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(conTiempos))
        val respuesta = kotlinx.coroutines.CompletableDeferred<Result<Unit>>()
        coEvery { repo.recall(any(), any()) } coAnswers { respuesta.await() }
        val vm = armar()
        vm.abrirRecientes()
        vm.deshacer("k9")
        vm.cerrarRecientes()
        respuesta.complete(Result.failure(KdsHttpException(409, "KDS_RECALL_NOTHING_READY", "Ya no queda nada listo en esta comanda.")))
        advanceUntilIdle()
        assertTrue(vm.avisoDeRecientes.value.isEmpty())
        assertEquals("Ya no queda nada listo en esta comanda.", vm.avisos.value.firstOrNull()?.texto)
    }

    @Test
    fun `D17 Liberar sale en la cocina solo con el permiso de cocina del repositorio`() = runTest {
        val preparacion = mockk<com.avoqado.pos.kds.data.KitchenPreparationRepository>(relaxed = true)
        every { preparacion.capabilities } returns kotlinx.coroutines.flow.MutableStateFlow(com.avoqado.pos.kds.domain.PreparationCapabilities())
        every { repo.venueIdActual() } returns "v1"
        val vm = KDSViewModel(
            repo, mockk(relaxed = true), mockk(relaxed = true), printConfig, Provider { cola },
            prefs, roleManager, planManager, mockk(relaxed = true),
            receptor, ticketsLocales, preparationRepository = preparacion,
        )
        every { preparacion.canFromKitchen(com.avoqado.pos.kds.domain.PreparationAction.RELEASE) } returns false
        org.junit.Assert.assertFalse(vm.canPreparation(com.avoqado.pos.kds.domain.PreparationAction.RELEASE))
        every { preparacion.canFromKitchen(com.avoqado.pos.kds.domain.PreparationAction.RELEASE) } returns true
        assertTrue(vm.canPreparation(com.avoqado.pos.kds.domain.PreparationAction.RELEASE))
    }

    @Test
    fun `deshacer regresa la comanda a la cocina y la saca de Recientes`() = runTest {
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(comanda("k9", 500)))
        coEvery { repo.recall("k9") } returns Result.success(Unit)
        val vm = armar()

        vm.abrirRecientes()
        assertEquals(listOf("k9"), vm.recientes.value.map { it.id })
        vm.deshacer("k9")

        assertTrue(vm.recientes.value.isEmpty())
        coVerify(exactly = 2) { repo.fetchOrders("st-barra") } // la carga + la de después de deshacer
    }

    /**
     * La «Entrega» del POS se resolvió de RAÍZ en el servidor (`needsPrint` sólo para reparto de proveedor). Aquí se fija
     * que la tablet NO pone una guarda propia por folio: el día que Uber traiga folio, esa guarda dejaría de imprimirlo
     * en silencio.
     */
    @Test
    fun `P1 la cocina confia en needsPrint del servidor - reclama con o sin folio`() = runTest {
        armar(
            comandas = listOf(
                comanda("k1", 1_000, needsPrint = true, sourceKey = "sale:ext-1:st-barra"),
                comanda("k2", 2_000, needsPrint = true, sourceKey = null),
            ),
        )
        coVerify(exactly = 1) { repo.reclamarImpresion("k1", any()) }
        coVerify(exactly = 1) { repo.reclamarImpresion("k2", any()) }
    }

    /** Bloque 2: un Uber MANUAL sin aceptar no sale en papel desde la pantalla de cocina (sale al aceptarse). */
    @Test
    fun `la pantalla de cocina no imprime un pedido que falta aceptar`() = runTest {
        armar(comandas = listOf(comanda("k1", 1_000, needsAcceptance = true, needsPrint = true)))

        coVerify(exactly = 0) { repo.reclamarImpresion(any(), any()) }
    }

    @Test
    fun `P1 M3 reabrir la pantalla no suena por lo que llego mientras estuvo cerrada`() = runTest {
        mockkStatic(RingtoneManager::class)
        every { RingtoneManager.getDefaultUri(any()) } returns null
        every { RingtoneManager.getRingtone(any(), any()) } returns null
        try {
            // Primera apertura (armar() ya deja hasLoadedFromAPI=true y previousOrderIds={k1,k2}). El VM SIGUE VIVO
            // con «Más» cuando se cierra la pantalla — es la misma instancia la que se vuelve a abrir.
            val vm = armar()

            // Mientras la pantalla estuvo cerrada llegó k3 — sin el fix, hasLoadedFromAPI sigue en true y k3
            // sonaría como comanda nueva en cuanto se reabre.
            coEvery { repo.fetchOrders(any()) } returns Result.success(
                listOf(comanda("k1", 1_000), comanda("k2", 2_000), comanda("k3", 3_000)),
            )

            val job = launch { vm.mientrasSeVe() } // reabrir
            runCurrent()
            job.cancelAndJoin()

            assertEquals(listOf("k1", "k2", "k3"), vm.comandas.value.map { it.id })
            verify(exactly = 0) { RingtoneManager.getDefaultUri(any()) }
        } finally {
            unmockkStatic(RingtoneManager::class)
        }
    }

    @Test
    fun `P1 M4 un sondeo viejo no resucita una comanda que se acaba de marcar LISTO`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        val vm = armar() // k1, k2

        vm.listo("k1")
        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })

        // Un sondeo que arrancó ANTES del bump regresa con k1 todavía en la lista (dato viejo).
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000), comanda("k2", 2_000)))
        vm.refrescar()

        assertEquals("el sondeo viejo no resucita lo recién marcado", listOf("k2"), vm.comandas.value.map { it.id })

        // Como ya no está en el tablero, un segundo toque es un no-op — no manda otro bump ni pinta error rojo.
        vm.listo("k1")
        coVerify(exactly = 1) { repo.bumpOrder("k1") }
        assertNull(vm.avisos.value.firstOrNull())
    }

    @Test
    fun `M4 cuando el servidor deja de mandarla ya no hace falta esperar la ventana`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        val vm = armar() // k1, k2
        vm.listo("k1")

        // El siguiente sondeo ya no trae k1: el servidor la confirmó.
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k2", 2_000)))
        vm.refrescar()
        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })

        // Si "k1" reapareciera después (server-side genuinamente distinto), ya no está protegida por la ventana.
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000), comanda("k2", 2_000)))
        vm.refrescar()
        assertEquals(listOf("k1", "k2"), vm.comandas.value.map { it.id })
    }

    @Test
    fun `P1 Ronda 3 marcar todas protege el lote de un sondeo viejo`() = runTest {
        coEvery { repo.bumpBatch(any()) } returns Result.success(2)
        val vm = armar() // k1, k2

        vm.marcarTodasListas()
        assertEquals(emptyList<String>(), vm.comandas.value.map { it.id })

        // Un sondeo con dato viejo (arrancó antes del lote) sigue trayendo k1 y k2.
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000), comanda("k2", 2_000)))
        vm.refrescar()

        assertEquals("el sondeo viejo no resucita el lote recién marcado", emptyList<String>(), vm.comandas.value.map { it.id })
    }

    @Test
    fun `Ronda 3 marcar todas si el lote falla las suelta del blindaje al regresar`() = runTest {
        coEvery { repo.bumpBatch(any()) } returns Result.failure(IOException("sin red"))
        // Sin folio: prueba el blindaje M4, no D10 (con folio, sin red, se marcan BUMP y NO regresan).
        val vm = armar(comandas = listOf(comanda("k1", 1_000, sourceKey = null), comanda("k2", 2_000, sourceKey = null)))

        vm.marcarTodasListas()
        assertEquals(listOf("k1", "k2"), vm.comandas.value.map { it.id }) // regresan de inmediato (optimismo deshecho)

        // El servidor confirma que siguen pendientes de verdad — sin soltarlas del blindaje, este sondeo REAL
        // las escondería otra vez por hasta 15 s.
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000), comanda("k2", 2_000)))
        vm.refrescar()

        assertEquals("el fallo las soltó del blindaje: un sondeo real SÍ las repinta", listOf("k1", "k2"), vm.comandas.value.map { it.id })
    }

    @Test
    fun `P1 Ronda 4 LISTO seguido de deshacer inmediato no queda tapado por el blindaje`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        coEvery { repo.recall("k1") } returns Result.success(Unit)
        // fetchOrders sigue mockeado (default de armar()) para regresar siempre [k1, k2].
        val vm = armar()

        vm.listo("k1")
        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })

        vm.deshacer("k1")

        // deshacer() relee el tablero de inmediato: el servidor YA volvió a mandar k1 (recall exitoso), y sin
        // soltar el blindaje de M4 el filtro seguiría escondiéndola hasta 15 s.
        assertEquals("deshacer suelta el blindaje: la comanda se ve de inmediato", listOf("k1", "k2"), vm.comandas.value.map { it.id })
    }

    @Test
    fun `sonido y letra grande se guardan en el aparato`() = runTest {
        val vm = armar()
        vm.toggleSound()
        vm.toggleLargeFont()
        verify { prefs.sonido = false }
        verify { prefs.letraGrande = true }
        assertEquals(KDSSettings(soundEnabled = false, largeFontEnabled = true), vm.settings.value)
    }

    // MARK: - Etapa 3 del KDS (3.5): el WiFi del local

    @Test
    fun `P1 el receptor se activa con la estacion del tablero y se apaga al cerrar la pantalla`() = runTest {
        val vm = armar()
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        verify(atLeast = 1) { receptor.activar("v1", "st-barra") }
        job.cancelAndJoin()
        // En ORDEN: `armar()` ya lo apagó una vez (sin pantalla a la vista); lo que se prueba es que se apague DESPUÉS
        // de haberse activado, o sea al cerrar la pantalla.
        verifyOrder {
            receptor.activar("v1", "st-barra")
            receptor.desactivar()
        }
    }

    @Test
    fun `P1 LISTO sin red con folio encola BUMP y persiste la marca, sin regresar la comanda ni pintar error`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.failure(IOException("sin red"))
        val marca = slot<JsonObject>()
        coEvery { cola.enqueue("v1", "KDS_TICKET_MARK", capture(marca), any(), false, any()) } returns "m-1"
        val vm = armar()

        vm.listo("k1")
        advanceUntilIdle()

        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })
        assertNull(vm.avisos.value.firstOrNull())
        assertTrue(vm.sinConexion.value)
        coVerify(exactly = 1) { ticketsLocales.marcarLista(match { it.id == "k1" }, "v1", "st-barra", any()) }
        assertEquals("sale:k1:st-barra", marca.captured["sourceKey"]!!.jsonPrimitive.content)
        assertEquals("BUMP", marca.captured["action"]!!.jsonPrimitive.content)
        assertEquals("k1", marca.captured["label"]!!.jsonPrimitive.content)
        // Ronda 1: la marca durable PRIMERO; esconderla después. Al revés, un proceso muerto entre las dos la escondía
        // para siempre sin que el servidor se enterara.
        coVerifyOrder {
            cola.enqueue("v1", "KDS_TICKET_MARK", any(), any(), false, any())
            ticketsLocales.marcarLista(any(), "v1", "st-barra", any())
        }
    }

    /** hz:nube0000:na45839e: con el SERVIDOR colgado el «Listo» tarda 30 s en caer a la cola, y la cocina se vería 30 s más lenta. */
    @Test
    fun `P1 el LISTO que cae a la cola lleva la hora del toque, no la de cuando fallo la red`() = runTest {
        for (tocar in listOf<(KDSViewModel) -> Unit>({ it.listo("k1") }, { it.marcarTodasListas() })) {
            val colgado = CompletableDeferred<Unit>()
            coEvery { repo.bumpOrder(any()) } coAnswers { colgado.await(); Result.failure(IOException("timeout")) }
            coEvery { repo.bumpBatch(any()) } coAnswers { colgado.await(); Result.failure(IOException("timeout")) }
            val horas = mutableListOf<Long?>()
            coEvery { cola.enqueue("v1", "KDS_TICKET_MARK", any(), any(), false, captureNullable(horas)) } returns "m"
            val vm = armar()

            val antes = System.currentTimeMillis()
            tocar(vm)
            val despues = System.currentTimeMillis()
            while (System.currentTimeMillis() == despues) Thread.sleep(1)
            colgado.complete(Unit)
            advanceUntilIdle()

            assertTrue("$horas no es de $antes a $despues", horas.isNotEmpty() && horas.all { it != null && it in antes..despues })
        }
    }

    @Test
    fun `P1 si la marca BUMP no se pudo encolar la comanda NO se esconde para siempre`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.failure(IOException("sin red"))
        coEvery { cola.enqueue(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("disco lleno")
        val vm = armar()

        vm.listo("k1")
        advanceUntilIdle()

        coVerify(exactly = 0) { ticketsLocales.marcarLista(any(), any(), any(), any()) }
        // M1 (revisión T8): regresa a su lugar AHORA y se dice, en vez de desaparecer callada hasta la siguiente lectura.
        assertEquals(listOf("k1", "k2"), vm.comandas.value.map { it.id })
        assertEquals(AvisoDeCocina(AccionDeCocina.LISTO.generico, esError = true), vm.avisos.value.firstOrNull())
    }

    @Test
    fun `P1 una comanda que llego por WiFi se ve con id lan y su LISTO va por la cola aunque haya red`() = runTest {
        val vm = armar()
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("round:rk:st-barra", 3_000))
        runCurrent()

        assertEquals(listOf("k1", "k2", "lan:round:rk:st-barra"), vm.comandas.value.map { it.id })
        vm.listo("lan:round:rk:st-barra")
        // NUNCA `advanceUntilIdle()` con `mientrasSeVe()` vivo: su `while (true) { delay(10_000) }` gira sin fin en el
        // reloj virtual hasta el OOM (memoria `runtest-con-timer-infinito-gira-hasta-oom`). `listo` de una `lan:` corre en
        // `viewModelScope` (Main = Unconfined): con `runCurrent()` ya terminó.
        runCurrent()

        coVerify(exactly = 0) { repo.bumpOrder(any()) }
        coVerify(exactly = 1) { cola.enqueue("v1", "KDS_TICKET_MARK", any(), any(), false, any()) }
        coVerify(exactly = 1) { ticketsLocales.marcarLista(match { it.sourceKey == "round:rk:st-barra" }, "v1", "st-barra", any()) }
        job.cancelAndJoin()
    }

    @Test
    fun `P1 el servidor gana por folio y lo marcado sin red no resucita aunque el sondeo lo traiga`() = runTest {
        val vm = armar()
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("sale:k1:st-barra", 900), local("sale:k2:st-barra", 1_900, lista = 1_950))
        runCurrent()
        assertEquals("k1 gana sobre su copia local; k2 está LISTO sin red", listOf("k1"), vm.comandas.value.map { it.id })

        coEvery { repo.fetchOrders(any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar()
        assertEquals("sin red se conserva y se sigue mezclando", listOf("k1"), vm.comandas.value.map { it.id })
        job.cancelAndJoin()
    }

    @Test
    fun `marcar todas sin red encola una marca por comanda con folio y regresa las que no tienen`() = runTest {
        coEvery { repo.bumpBatch(any()) } returns Result.failure(IOException("sin red"))
        val marcas = mutableListOf<JsonObject>()
        coEvery { cola.enqueue("v1", "KDS_TICKET_MARK", capture(marcas), any(), false, any()) } returns "m"
        val vm = armar(comandas = listOf(comanda("k1", 1_000), comanda("u1", 2_000, sourceKey = null), comanda("k3", 3_000)))

        vm.marcarTodasListas()
        advanceUntilIdle()

        assertEquals(listOf("u1"), vm.comandas.value.map { it.id })
        // M5 (revisión T8): UNA marca por comanda con folio — dos, no una por lote.
        coVerify(exactly = 2) { cola.enqueue("v1", "KDS_TICKET_MARK", any(), any(), false, any()) }
        assertEquals(setOf("sale:k1:st-barra", "sale:k3:st-barra"), marcas.map { it["sourceKey"]!!.jsonPrimitive.content }.toSet())
        assertEquals(AvisoDeCocina(AccionDeCocina.MARCAR_TODAS.sinRed, esError = false), vm.avisos.value.firstOrNull())
    }

    @Test
    fun `recibiendo por WiFi refleja el receptor`() = runTest {
        val vm = armar()
        assertFalse(vm.recibiendoPorWifi.value)
        receptorActivo.value = true
        assertTrue(vm.recibiendoPorWifi.value)
    }

    // MARK: - Ronda 1: una comanda que llegó por WiFi no resucita, y «Deshacer» la regresa al instante

    /** Llega por el WiFi ANTES que la del servidor, y luego el servidor también la tiene (la operación normal en línea). */
    private suspend fun kotlinx.coroutines.test.TestScope.conCopiaDelWifiQueElServidorYaTiene(): KDSViewModel {
        val vm = armar(comandas = listOf(comanda("k2", 2_000)))
        backgroundScope.launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("sale:k1:st-barra", 900))
        runCurrent()
        assertEquals(listOf("lan:sale:k1:st-barra", "k2"), vm.comandas.value.map { it.id })
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000), comanda("k2", 2_000)))
        vm.refrescar()
        runCurrent()
        assertEquals("por folio gana el servidor", listOf("k1", "k2"), vm.comandas.value.map { it.id })
        return vm
    }

    @Test
    fun `P1 una comanda del WiFi marcada LISTO en linea no resucita como local`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        val vm = conCopiaDelWifiQueElServidorYaTiene()

        vm.listo("k1")
        runCurrent()
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k2", 2_000))) // el servidor la terminó
        vm.refrescar()
        runCurrent()

        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })
    }

    @Test
    fun `P1 una comanda del WiFi en marcar todas en linea no resucita como local`() = runTest {
        coEvery { repo.bumpBatch(any()) } returns Result.success(2)
        val vm = conCopiaDelWifiQueElServidorYaTiene()
        coEvery { repo.fetchOrders(any()) } returns Result.success(emptyList()) // la lectura de después del lote

        vm.marcarTodasListas()
        runCurrent()

        coVerify { repo.bumpBatch(listOf("k1", "k2")) }
        assertEquals(emptyList<String>(), vm.comandas.value.map { it.id })
    }

    @Test
    fun `P1 una comanda del WiFi que otra pantalla de la estacion marco LISTO no resucita aqui`() = runTest {
        val vm = conCopiaDelWifiQueElServidorYaTiene()

        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k2", 2_000))) // otra pantalla la terminó
        vm.refrescar()
        runCurrent()

        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })
    }

    @Test
    fun `P1 deshacer en linea quita la marca LISTO local y la comanda se ve al instante`() = runTest {
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(comanda("k9", 500)))
        coEvery { repo.recall("k9") } returns Result.success(Unit)
        val vm = armar()
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("sale:k9:st-barra", 500, lista = 600)) // se marcó LISTO sin red
        runCurrent()
        vm.abrirRecientes()
        runCurrent()

        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000), comanda("k2", 2_000), comanda("k9", 500)))
        vm.deshacer("k9")
        runCurrent()

        coVerify(exactly = 1) { ticketsLocales.quitarLista("sale:k9:st-barra") }
        assertEquals(listOf("k9", "k1", "k2"), vm.comandas.value.map { it.id })
        job.cancelAndJoin()
    }

    /**
     * I1 (revisión T8): el otro orden de llegada — el servidor la mandó PRIMERO (nada que retirar todavía), luego llegó
     * la copia del WiFi, y se terminó antes de la siguiente lectura. Un folio que el servidor devolvía y ya no devuelve
     * está terminado: su copia pendiente también sobra.
     */
    @Test
    fun `P1 I1 el servidor primero, luego la copia del WiFi, LISTO y una lectura sin ella - no resucita`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        val vm = armar() // el servidor ya manda k1 y k2; no hay copias locales
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("sale:k1:st-barra", 900)) // la copia del WiFi llega DESPUÉS de esa lectura
        runCurrent()
        assertEquals("por folio gana el servidor", listOf("k1", "k2"), vm.comandas.value.map { it.id })

        vm.listo("k1")
        runCurrent()
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k2", 2_000)))
        vm.refrescar()
        runCurrent()

        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })
        job.cancelAndJoin()
    }

    // MARK: - Codex 3.6 (#2): reabrir la pantalla sin internet no la deja sin las comandas pendientes

    /**
     * La cadena del hallazgo: la lectura buena retira la copia local de lo que el servidor devuelve (la caja ya borró su
     * entrega al acusar). Se cae el internet y la tablet se reinicia: el ViewModel (y el proceso) es nuevo y su lectura
     * falla. Sin la foto del aparato, k1 y k2 no estaban en ningún lado (ni papel ni pantalla) hasta que volviera el internet.
     */
    @Test
    fun `P1 reabrir sin internet conserva las comandas que el servidor ya habia devuelto`() = runTest {
        val disco = prefsEnDisco()
        val antes = armar(kdsPrefs = disco) // lectura buena: k1 y k2
        locales.value = listOf(local("sale:k1:st-barra", 900)) // la copia del WiFi de k1
        antes.refrescar()
        assertTrue("la lectura buena retira la copia local", locales.value.isEmpty())

        val despues = armar(kdsPrefs = disco, lectura = sinInternet) // tablet reiniciada, sin internet

        assertEquals(listOf("k1", "k2"), despues.comandas.value.map { it.id })
        assertTrue(despues.sinConexion.value)
    }

    @Test
    fun `P1 la foto de otra estacion o de mas de 12 h no se usa al abrir sin internet`() = runTest {
        config = PrintConfig(stations = listOf(barra, StationInfo(id = "st-cocina", name = "Cocina", hasKitchenDisplay = true)), version = "v1")
        val disco = prefsEnDisco()
        armar(kdsPrefs = disco) // foto de Barra: k1 y k2

        disco.guardarEstacion("v1", "st-cocina")
        val cocina = armar(kdsPrefs = disco, lectura = sinInternet)
        assertEquals("la foto de Barra no se pinta en Cocina", emptyList<String>(), cocina.comandas.value.map { it.id })

        disco.guardarEstacion("v1", "st-barra")
        disco.guardarFoto("v1", "st-barra", listOf(comanda("k1", 1_000)), tomadaEnMillis = System.currentTimeMillis() - 13 * 60 * 60 * 1_000L)
        val vieja = armar(kdsPrefs = disco, lectura = sinInternet)
        assertEquals("una foto de hace 13 h ya no es la cocina de hoy", emptyList<String>(), vieja.comandas.value.map { it.id })
    }

    /** Lo terminado EN LÍNEA no puede regresar de la foto al reabrir sin internet: la cocina lo volvería a preparar. */
    @Test
    fun `P1 lo marcado LISTO en linea no regresa de la foto al reabrir sin internet`() = runTest {
        val disco = prefsEnDisco()
        val antes = armar(kdsPrefs = disco)
        // D1 «B»: tras el 200 se relee el tablero y esa lectura (ya sin k1) es la foto.
        coEvery { repo.bumpOrder("k1") } coAnswers {
            coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k2", 2_000)))
            Result.success(null)
        }
        antes.listo("k1")
        runCurrent()

        val despues = armar(kdsPrefs = disco, lectura = sinInternet)

        assertEquals(listOf("k2"), despues.comandas.value.map { it.id })
    }

    private class PantallaDePrueba : LifecycleOwner {
        val registro = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registro
    }

    /**
     * I3 (revisión T8): con la app en segundo plano o la pantalla apagada NADIE ve el tablero — el receptor se apaga (sin
     * acuse ⇒ la caja imprime papel) y el sondeo para. Al volver, se reactiva con línea base nueva (M3).
     */
    @Test
    fun `P1 I3 en segundo plano el receptor se apaga y el sondeo para, y al volver se reactiva`() = runTest {
        val pantalla = PantallaDePrueba()
        pantalla.registro.currentState = Lifecycle.State.RESUMED
        val vm = armar() // 1ª lectura
        val job = launch { vm.mientrasEsteALaVista(pantalla) }
        runCurrent() // 2ª lectura: abrir
        verify(atLeast = 1) { receptor.activar("v1", "st-barra") }

        pantalla.registro.currentState = Lifecycle.State.CREATED // ON_STOP: botón de inicio, otra app o pantalla apagada
        runCurrent()
        verifyOrder {
            receptor.activar("v1", "st-barra")
            receptor.desactivar()
        }
        advanceTimeBy(60_000) // un minuto en segundo plano: ni una lectura más (con el sondeo vivo serían 6)
        coVerify(exactly = 2) { repo.fetchOrders(any()) }

        pantalla.registro.currentState = Lifecycle.State.STARTED // ON_START: vuelve a verse
        runCurrent()
        verifyOrder {
            receptor.activar("v1", "st-barra")
            receptor.desactivar()
            receptor.activar("v1", "st-barra")
        }
        job.cancelAndJoin()
    }

    /**
     * M2 (revisión T8): Room contesta DESPUÉS de la primera lectura del servidor. Lo que ya estaba guardado en el aparato
     * es parte de la línea base al reabrir, no «comanda nueva». El doble de siempre emite al instante y lo escondía.
     */
    @Test
    fun `P2 M2 reabrir no suena por lo que ya estaba guardado, y lo que llega despues si`() = runTest {
        mockkStatic(RingtoneManager::class)
        every { RingtoneManager.getDefaultUri(any()) } returns null
        every { RingtoneManager.getRingtone(any(), any()) } returns null
        try {
            val guardadas = MutableSharedFlow<List<KdsTicketLocal>>()
            every { ticketsLocales.deLaEstacion(any(), any()) } returns guardadas
            val vm = armar()
            val job = launch { vm.mientrasSeVe() }
            runCurrent() // la base del servidor ya está; Room todavía no contesta

            guardadas.emit(listOf(local("round:rk:st-barra", 3_000))) // la primera lectura de Room, tarde
            runCurrent()
            assertEquals(listOf("k1", "k2", "lan:round:rk:st-barra"), vm.comandas.value.map { it.id })
            verify(exactly = 0) { RingtoneManager.getDefaultUri(any()) }

            guardadas.emit(listOf(local("round:rk:st-barra", 3_000), local("round:nueva:st-barra", 4_000))) // ésta sí es nueva
            runCurrent()
            verify(exactly = 1) { RingtoneManager.getDefaultUri(any()) }
            job.cancelAndJoin()
        } finally {
            unmockkStatic(RingtoneManager::class)
        }
    }

    @Test
    fun `P2 la copia del servidor que reemplaza a la del WiFi no vuelve a sonar`() = runTest {
        mockkStatic(RingtoneManager::class)
        every { RingtoneManager.getDefaultUri(any()) } returns null
        every { RingtoneManager.getRingtone(any(), any()) } returns null
        try {
            val vm = armar()
            val job = launch { vm.mientrasSeVe() }
            runCurrent()
            locales.value = listOf(local("sale:k3:st-barra", 3_000)) // llega por el WiFi: suena
            runCurrent()
            assertEquals(listOf("k1", "k2", "lan:sale:k3:st-barra"), vm.comandas.value.map { it.id })

            // El servidor ya la tiene: cambia de id (`lan:` → k3) pero es la MISMA comanda — no suena otra vez.
            coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000), comanda("k2", 2_000), comanda("k3", 3_000)))
            vm.refrescar()

            assertEquals(listOf("k1", "k2", "k3"), vm.comandas.value.map { it.id })
            verify(exactly = 1) { RingtoneManager.getDefaultUri(any()) }
            job.cancelAndJoin()
        } finally {
            unmockkStatic(RingtoneManager::class)
        }
    }

    @Test
    fun `P2 abierta sin internet, lo que llega por el WiFi suena`() = runTest {
        mockkStatic(RingtoneManager::class)
        every { RingtoneManager.getDefaultUri(any()) } returns null
        every { RingtoneManager.getRingtone(any(), any()) } returns null
        try {
            val vm = armar()
            coEvery { repo.fetchOrders(any()) } returns Result.failure(IOException("sin red"))
            val job = launch { vm.mientrasSeVe() } // se abre SIN internet: la base es lo que ya se veía
            runCurrent()
            verify(exactly = 0) { RingtoneManager.getDefaultUri(any()) }

            locales.value = listOf(local("round:rk:st-barra", 3_000))
            runCurrent()

            assertEquals(listOf("k1", "k2", "lan:round:rk:st-barra"), vm.comandas.value.map { it.id })
            verify(exactly = 1) { RingtoneManager.getDefaultUri(any()) }
            job.cancelAndJoin()
        } finally {
            unmockkStatic(RingtoneManager::class)
        }
    }

    // MARK: - hz:74e85c6b:D2: las comandas que llegan tarde por el WiFi

    private fun tarde(folio: String, recibida: Long) = local(folio, recibida).let { it.copy(items = it.items.map { i -> i.copy(tardia = true) }) }

    /** La pantalla abierta y sondeando; [prueba] recibe cuántas veces ha sonado. */
    private suspend fun kotlinx.coroutines.test.TestScope.conLaPantallaAbierta(vm: KDSViewModel, prueba: suspend (sonidos: () -> Int) -> Unit) {
        var sonidos = 0
        mockkStatic(RingtoneManager::class)
        every { RingtoneManager.getDefaultUri(any()) } answers { sonidos++; null }
        every { RingtoneManager.getRingtone(any(), any()) } returns null
        val job = launch { vm.mientrasSeVe() }
        try {
            runCurrent()
            assertEquals("abrir no suena", 0, sonidos)
            prueba { sonidos }
        } finally {
            job.cancelAndJoin()
            unmockkStatic(RingtoneManager::class)
        }
    }

    /** hz:15ec4b14:D25: quien ya leyó la tarjeta no la vuelve a mirar. Sólo suena si hay algo nuevo que leer. */
    @Test
    fun `hz15ec4b14 D25 la nota que cambia en una comanda a la vista suena una vez y se pinta, y quitarla no suena`() = runTest {
        val vm = armar()
        suspend fun llega(nota: String?) {
            coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000).copy(nota = nota), comanda("k2", 2_000)))
            vm.refrescar()
        }
        fun nota() = vm.comandas.value.first { it.id == "k1" }.nota
        conLaPantallaAbierta(vm) { sonidos ->
            llega("sin nuez"); assertEquals("sin nuez", nota()); assertEquals(1, sonidos())
            llega("sin nuez"); assertEquals("la misma no vuelve a sonar", 1, sonidos())
            llega("sin nuez ni cacahuate"); assertEquals("sin nuez ni cacahuate", nota()); assertEquals(2, sonidos())
            llega(null); assertNull(nota()); assertEquals(2, sonidos())
        }
    }

    @Test
    fun `P2 de varias atrasadas juntas suena la primera, y otra vez pasados 10 s`() = runTest {
        val vm = armar(lectura = sinInternet)
        conLaPantallaAbierta(vm) { sonidos ->
            locales.value = listOf(tarde("round:a:st-barra", 1_000)); runCurrent()
            assertEquals(1, sonidos())
            locales.value += tarde("round:b:st-barra", 2_000); runCurrent()
            advanceTimeBy(5_000)
            locales.value += tarde("round:c:st-barra", 3_000); runCurrent()
            assertEquals("llegan con la primera", 1, sonidos())
            advanceTimeBy(6_000)
            locales.value += tarde("round:d:st-barra", 4_000); runCurrent()
            assertEquals(2, sonidos())
            assertEquals("la más vieja primero", listOf("a", "b", "c", "d").map { "lan:round:$it:st-barra" }, vm.comandas.value.map { it.id })
        }
    }

    @Test
    fun `P1 una comanda en vivo suena aunque una atrasada acabe de sonar, y la misma dos veces suena una`() = runTest {
        val vm = armar(lectura = sinInternet)
        conLaPantallaAbierta(vm) { sonidos ->
            locales.value = listOf(tarde("round:a:st-barra", 1_000)); runCurrent()
            locales.value += local("round:viva:st-barra", 5_000); runCurrent()
            assertEquals(2, sonidos())
            // Se perdió el acuse y la caja la manda otra vez: es la misma tarjeta.
            locales.value = locales.value.map { it.copy(recibidaEnMillis = it.recibidaEnMillis - 1) }; runCurrent()
            assertEquals(2, sonidos())
        }
    }

    /** Con el SERVIDOR mudo la primera lectura tarda hasta 30 s en fallar, y las atrasadas llegan antes: se oían hasta la siguiente. */
    @Test
    fun `P1 con el SERVIDOR mudo desde que se abrio, lo que llega por el WiFi suena y lo guardado no`() = runTest {
        val vm = armar(lectura = sinInternet)
        val muda = CompletableDeferred<Unit>()
        coEvery { repo.fetchOrders(any()) } coAnswers { muda.await(); Result.failure(IOException("sin respuesta")) }
        every { prefs.foto("v1", "st-barra", any()) } returns listOf(comanda("k9", 500))
        vm.elegirEstacion("st-barra")
        locales.value = listOf(tarde("round:guardada:st-barra", 1_000))
        conLaPantallaAbierta(vm) { sonidos ->
            locales.value += tarde("round:nueva:st-barra", 2_000); runCurrent()
            assertEquals(1, sonidos())
            muda.complete(Unit); runCurrent()
            assertEquals(listOf("k9", "lan:round:guardada:st-barra", "lan:round:nueva:st-barra"), vm.comandas.value.map { it.id })
            assertEquals("la foto del aparato no es comanda nueva", 1, sonidos())
        }
    }

    @Test
    fun `P1 al volver internet la atrasada conserva su hora y su letrero, y la foto se guarda sin marcas`() = runTest {
        val vm = armar(lectura = sinInternet)
        conLaPantallaAbierta(vm) { sonidos ->
            locales.value = listOf(tarde("sale:k3:st-barra", 3_000)); runCurrent()
            coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k3", 90_000)))
            repeat(2) { // la segunda lectura ya no tiene la copia del WiFi en el disco
                vm.refrescar(); runCurrent()
                val tarjeta = vm.comandas.value.single()
                assertEquals("k3", tarjeta.id)
                assertEquals(3_000L, tarjeta.createdAt)
                assertTrue(com.avoqado.pos.kds.domain.llegoTarde(tarjeta))
            }
            assertEquals(1, sonidos())
            verify { prefs.guardarFoto("v1", "st-barra", listOf(comanda("k3", 90_000)), any()) }
        }
    }

    /** Le llegó por internet y el WiFi falló: para esta pantalla no llegó tarde. */
    @Test
    fun `P1 la que ya estaba en el tablero por internet no suena ni pinta el letrero`() = runTest {
        val vm = armar()
        conLaPantallaAbierta(vm) { sonidos ->
            locales.value = listOf(tarde("sale:k1:st-barra", 900)); runCurrent()
            vm.refrescar(); runCurrent()
            assertEquals(0, sonidos())
            val k1 = vm.comandas.value.first { it.id == "k1" }
            assertEquals(1_000L, k1.createdAt)
            assertFalse(com.avoqado.pos.kds.domain.llegoTarde(k1))
        }
    }

    @Test
    fun `P1 una venta de un solo Listo ya terminada con internet no revive por el WiFi, y Deshacer la deja volver`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        coEvery { repo.bumpBatch(any()) } returns Result.success(1)
        coEvery { repo.fetchRecientes("st-barra") } returns Result.success(listOf(comanda("k1", 1_000)))
        coEvery { repo.recall("k1", any()) } returns Result.success(Unit)
        val vm = armar()
        conLaPantallaAbierta(vm) { sonidos ->
            coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k2", 2_000)))
            vm.listo("k1"); runCurrent()
            coEvery { repo.fetchOrders(any()) } returns Result.success(emptyList())
            vm.marcarTodasListas(); runCurrent()
            coEvery { repo.fetchOrders(any()) } returns sinInternet

            locales.value = listOf(tarde("sale:k1:st-barra", 900), tarde("sale:k2:st-barra", 1_900)); runCurrent()
            assertEquals(emptyList<String>(), vm.comandas.value.map { it.id })
            assertEquals(0, sonidos())

            vm.abrirRecientes(); runCurrent()
            vm.deshacer("k1"); runCurrent()
            assertEquals(listOf("lan:sale:k1:st-barra"), vm.comandas.value.map { it.id })
        }
    }

    /** Si otra pantalla la deshizo, el SERVIDOR la vuelve a mandar: ya no está terminada, y su copia del WiFi tampoco se esconde. */
    @Test
    fun `una terminada con internet que el SERVIDOR vuelve a mandar deja de estar terminada`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        val vm = armar()
        conLaPantallaAbierta(vm) {
            coEvery { repo.fetchOrders(any()) } returns Result.success(emptyList())
            vm.listo("k1"); runCurrent()
            coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000)))
            vm.refrescar(); runCurrent()
            assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
            coEvery { repo.fetchOrders(any()) } returns Result.success(emptyList())
            vm.refrescar(); runCurrent()
            coEvery { repo.fetchOrders(any()) } returns sinInternet
            locales.value = listOf(tarde("sale:k1:st-barra", 900)); runCurrent()
            assertEquals(listOf("lan:sale:k1:st-barra"), vm.comandas.value.map { it.id })
        }
    }

    @Test
    fun `la cantidad de la tarjeta es la de su linea`() = runTest {
        val tres = conTiempos(filas = 1).let { it.copy(items = it.items.map { i -> i.copy(quantity = 3) }) }
        coEvery { preparacion.merge(any(), any(), any()) } answers {
            secondArg<List<com.avoqado.pos.kds.domain.PreparationLine>>().map { it.copy(quantity = 2, preparation = com.avoqado.pos.kds.domain.PreparationCounts(PENDING = 2)) }
        }
        val vm = armar(comandas = listOf(tres), preparacion = preparacion)
        advanceUntilIdle()
        assertEquals(2, vm.comandas.value.single().items.single().quantity)
    }

    // MARK: - Revisión final de la rama (3.5): M1, M3 y M4

    /**
     * M1: un tablero puede mostrar una comanda del servidor de OTRA estación. Su fila sombra (el LISTO sin red) se guardaba
     * con la estación de la comanda, pero el tablero sólo lee las filas de SU estación: la comanda regresaba hasta que el
     * servidor procesara el BUMP. La sombra va con la estación del TABLERO; el BUMP sigue llevando la de la comanda.
     */
    @Test
    fun `P1 el LISTO sin red de una comanda de OTRA estacion la esconde en este tablero`() = runTest {
        // Como Room: cada tablero lee sólo las filas de SU estación, y la sombra se guarda con la estación que se le pasa.
        every { ticketsLocales.deLaEstacion(any(), any()) } answers {
            val estacion = secondArg<String>()
            locales.map { filas -> filas.filter { it.stationId == estacion } }
        }
        coEvery { ticketsLocales.marcarLista(any(), any(), any(), any()) } answers {
            val orden = firstArg<KDSOrder>()
            locales.value = locales.value +
                KdsTicketLocal(orden.sourceKey!!, secondArg(), thirdArg(), orden.orderNumber, orden.orderType, orden.items, 5_000, 5_000)
        }
        coEvery { repo.bumpOrder("k1") } returns Result.failure(IOException("sin red"))
        val marca = slot<JsonObject>()
        coEvery { cola.enqueue("v1", "KDS_TICKET_MARK", capture(marca), any(), false, any()) } returns "m-1"
        val deCocina = comanda("k1", 1_000, sourceKey = "sale:k1:st-cocina").copy(printStationId = "st-cocina")
        val vm = armar(comandas = listOf(deCocina, comanda("k2", 2_000)))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()

        vm.listo("k1")
        runCurrent()
        coEvery { repo.fetchOrders(any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar() // sin red se conserva lo del servidor y se vuelve a mezclar con lo local
        runCurrent()

        assertEquals("la sombra LISTA la esconde en ESTE tablero", listOf("k2"), vm.comandas.value.map { it.id })
        assertEquals("el BUMP sigue llevando la estación de la comanda", "st-cocina", marca.captured["stationId"]!!.jsonPrimitive.content)
        job.cancelAndJoin()
    }

    /**
     * M3: LISTO sobre una comanda del WiFi la quita al instante, pero hasta que el disco avisa, su fila sigue PENDIENTE en
     * memoria: un sondeo en ese hueco la hacía reaparecer un instante. Queda protegida como un bump en vuelo.
     */
    @Test
    fun `P2 M3 LISTO sobre una comanda del WiFi no parpadea si un sondeo cae antes de que el disco avise`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { cola.enqueue(any(), any(), any(), any(), any(), any()) } coAnswers { puerta.await(); "m-1" }
        val vm = armar()
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("round:rk:st-barra", 3_000))
        runCurrent()

        vm.listo("lan:round:rk:st-barra")
        runCurrent()
        coEvery { repo.fetchOrders(any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar() // un sondeo cae mientras la marca todavía se guarda
        runCurrent()

        assertEquals(listOf("k1", "k2"), vm.comandas.value.map { it.id })
        puerta.complete(Unit)
        runCurrent()
        job.cancelAndJoin()
    }

    /** M3, la otra cara: si la marca no se pudo encolar, la comanda del WiFi regresa y la protección no la vuelve a esconder. */
    @Test
    fun `P1 M3 si la marca de una comanda del WiFi no se encola regresa y un sondeo no la vuelve a esconder`() = runTest {
        coEvery { cola.enqueue(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("disco lleno")
        val vm = armar()
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("round:rk:st-barra", 3_000))
        runCurrent()

        vm.listo("lan:round:rk:st-barra")
        runCurrent()
        coEvery { repo.fetchOrders(any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar()
        runCurrent()

        assertEquals(listOf("k1", "k2", "lan:round:rk:st-barra"), vm.comandas.value.map { it.id })
        job.cancelAndJoin()
    }

    /**
     * M4 (paridad con iOS, m2 de la T9): si la observación de lo guardado se cae, el receptor se APAGA (sin acuse, la caja
     * saca papel) en vez de tumbar la app; la siguiente sincronización la recrea y lo vuelve a prender.
     */
    @Test
    fun `P1 M4 si la observacion local falla se apaga el receptor sin tumbar la app y la siguiente lectura lo recupera`() = runTest {
        var encendido = false
        every { receptor.activar(any(), any()) } answers { encendido = true }
        every { receptor.desactivar() } answers { encendido = false }
        var rota = true
        every { ticketsLocales.deLaEstacion(any(), any()) } answers {
            if (rota) flow<List<KdsTicketLocal>> { throw IllegalStateException("base rota") } else locales
        }
        val vm = armar()
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        assertFalse("sin observación viva no se acusa: el receptor queda apagado", encendido)

        rota = false
        locales.value = listOf(local("round:rk:st-barra", 3_000))
        vm.refrescar() // la siguiente lectura la recrea
        runCurrent()

        assertTrue("la observación volvió: el receptor también", encendido)
        assertEquals(listOf("k1", "k2", "lan:round:rk:st-barra"), vm.comandas.value.map { it.id })
        job.cancelAndJoin()
    }

    // MARK: - Codex 3.6 (#6 y #7)

    /**
     * #6: la lectura del tablero puede quedarse colgada hasta 30 s con el internet caído y el WiFi vivo, y no se cancela
     * a medias. Antes el receptor seguía acusando todo ese tiempo con el tablero oculto (la caja no imprimía y nadie lo
     * veía). Ahora `ON_STOP` lo apaga en el acto, y el final tardío de esa apertura no apaga la siguiente. Espejo de iOS m1.
     */
    @Test
    fun `P2 al ocultar el tablero el receptor se apaga en el acto aunque la lectura siga colgada`() = runTest {
        val pantalla = PantallaDePrueba()
        pantalla.registro.currentState = Lifecycle.State.RESUMED
        val vm = armar()
        coEvery { repo.fetchOrders(any()) } coAnswers {
            withContext(NonCancellable) { delay(30_000) }
            Result.success(emptyList())
        }
        val job = launch { vm.mientrasEsteALaVista(pantalla) }
        runCurrent()
        verify(atLeast = 1) { receptor.activar("v1", "st-barra") }
        clearMocks(receptor, answers = false)

        pantalla.registro.currentState = Lifecycle.State.CREATED // ON_STOP con la lectura colgada
        runCurrent()
        verify(exactly = 1) { receptor.desactivar() }

        pantalla.registro.currentState = Lifecycle.State.STARTED // vuelve a verse
        runCurrent()
        advanceTimeBy(31_000) // termina la lectura de la apertura vieja: su final no apaga la nueva
        runCurrent()
        verifyOrder {
            receptor.desactivar()
            receptor.activar("v1", "st-barra")
        }
        verify(exactly = 1) { receptor.desactivar() }
        job.cancelAndJoin()
    }

    /**
     * #7: la lectura de la estación anterior que contesta DESPUÉS de elegir otra no pinta sus comandas bajo el encabezado
     * nuevo (ni retira copias locales por ella). La cocina podía marcar LISTO lo que «no era suyo».
     */
    @Test
    fun `P2 una lectura atrasada de la estacion anterior no pisa el tablero de la nueva`() = runTest {
        val cocina = StationInfo(id = "st-cocina", name = "Cocina", hasKitchenDisplay = true)
        config = PrintConfig(stations = listOf(barra, cocina), version = "v1")
        val vm = armar()
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.fetchOrders("st-barra") } coAnswers { puerta.await(); Result.success(listOf(comanda("vieja", 3_000))) }
        coEvery { repo.fetchOrders("st-cocina") } returns
            Result.success(listOf(comanda("c1", 4_000, sourceKey = "sale:c1:st-cocina")))
        val enVuelo = launch { vm.refrescar() }
        runCurrent()

        vm.elegirEstacion("st-cocina")
        runCurrent()
        puerta.complete(Unit)
        enVuelo.join()

        assertEquals(listOf("c1"), vm.comandas.value.map { it.id })
        coVerify(exactly = 0) { ticketsLocales.retirarPendientes(match { "sale:vieja:st-barra" in it }) }
    }

    /** hz:6ee38407:D2 regla D: otra pantalla terminó la comanda; esta sólo tenía su copia del WiFi y el servidor ya no la manda. */
    @Test
    fun `D2 la copia del WiFi de un folio que el servidor ya cerro sale del tablero y del disco`() = runTest {
        val vm = armar(comandas = listOf(comanda("k2", 2_000)))
        backgroundScope.launch { vm.mientrasSeVe() }
        runCurrent()
        locales.value = listOf(local("round:r1:st-barra", 900), local("round:r2:st-barra", 950))
        runCurrent()
        assertEquals(listOf("lan:round:r1:st-barra", "lan:round:r2:st-barra", "k2"), vm.comandas.value.map { it.id })

        coEvery { repo.fetchBoardPage("st-barra", 0, any(), any()) } returns Result.success(
            KDSRepository.BoardPage(listOf(comanda("k2", 2_000)), cerradasRecientes = listOf("round:r1:st-barra")))
        vm.refrescar()
        runCurrent()

        assertEquals(listOf("lan:round:r2:st-barra", "k2"), vm.comandas.value.map { it.id })
        coVerify { ticketsLocales.retirarPendientes(match { "round:r1:st-barra" in it && "round:r2:st-barra" !in it }) }
        // hz:6ee38407:D4: la vuelta del sondeo pregunta por las dos copias que el SERVIDOR no le devolvió.
        coVerify { repo.fetchBoardPage("st-barra", 0, true, listOf("round:r1:st-barra", "round:r2:st-barra")) }
    }

    /** hz:6ee38407:D4 (Codex r1 #3): al abrir, la primera lectura de la estación ya pregunta por las copias guardadas. */
    @Test
    fun `D4 la primera lectura de la estacion pregunta por las copias del WiFi que ya guarda`() = runTest {
        locales.value = listOf(local("round:viejo:st-barra", 900))
        val vm = armar(comandas = listOf(comanda("k2", 2_000)))
        backgroundScope.launch { vm.mientrasSeVe() }
        runCurrent()
        coVerify { repo.fetchBoardPage("st-barra", 0, true, listOf("round:viejo:st-barra")) }
    }

    /** hz:6ee38407:D4 (Codex r2 #2): lo guardado llega DESPUÉS de la primera lectura: una lectura más pregunta por esas copias. */
    @Test
    fun `D4 si las copias guardadas llegan tarde se lee otra vez preguntando por ellas`() = runTest {
        val guardadas = MutableSharedFlow<List<KdsTicketLocal>>()
        every { ticketsLocales.deLaEstacion(any(), any()) } returns guardadas
        val vm = armar(comandas = listOf(comanda("k2", 2_000)))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        coVerify(exactly = 0) { repo.fetchBoardPage("st-barra", 0, true, listOf("round:tarde:st-barra")) }

        guardadas.emit(listOf(local("round:tarde:st-barra", 900)))
        runCurrent()
        coVerify(exactly = 1) { repo.fetchBoardPage("st-barra", 0, true, listOf("round:tarde:st-barra")) }
        job.cancelAndJoin()
    }

    /** hz:6ee38407:D4 (Codex r2 #2): elegir la estación a mano también pregunta por sus copias en la primera lectura. */
    @Test
    fun `D4 al elegir la estacion a mano la primera lectura pide los cierres y pregunta por las copias`() = runTest {
        config = PrintConfig(stations = listOf(barra, StationInfo(id = "st-cocina", name = "Cocina", hasKitchenDisplay = true)), version = "v1")
        val vm = armar(comandas = listOf(comanda("k2", 2_000)))
        backgroundScope.launch { vm.mientrasSeVe() } // sólo con la pantalla abierta se observan las copias guardadas
        runCurrent()
        locales.value = listOf(local("round:viejo:st-cocina", 900).copy(stationId = "st-cocina"))
        vm.elegirEstacion("st-cocina")
        runCurrent()
        coVerify { repo.fetchBoardPage("st-cocina", 0, true, listOf("round:viejo:st-cocina")) }
    }

    // MARK: - D14 (Flautas, 20-nov): la ventana minimizada de WINDOWS

    /**
     * En WINDOWS minimizar no baja el ciclo de vida (`RaizDeEscritorio` sigue RESUMED): sin esto el tablero minimizado seguía
     * leyendo cada 10 s (el SERVIDOR lo daba por conectado) y acusando por WiFi sin nadie mirando. Minimizada = el mismo
     * «oculto» que `ON_STOP`; al restaurar lee en el acto, con línea base nueva.
     */
    @Test
    fun `P1 D14 con la ventana minimizada el tablero no lee ni acusa, y al restaurar lee en el acto`() = runTest {
        val pantalla = PantallaDePrueba()
        pantalla.registro.currentState = Lifecycle.State.RESUMED
        val ventana = MutableStateFlow(true)
        val vm = armar() // 1ª lectura
        val job = launch { vm.mientrasEsteALaVista(pantalla, ventana) }
        runCurrent() // 2ª lectura: abrir
        verify(atLeast = 1) { receptor.activar("v1", "st-barra") }

        ventana.value = false // minimizada; el ciclo de vida sigue RESUMED
        runCurrent()
        verifyOrder {
            receptor.activar("v1", "st-barra")
            receptor.desactivar()
        }
        advanceTimeBy(60_000) // un minuto minimizada: ni una lectura más (con el sondeo vivo serían 6)
        coVerify(exactly = 2) { repo.fetchOrders(any()) }

        ventana.value = true // restaurada
        runCurrent() // sin esperar los 10 s del sondeo
        coVerify(exactly = 3) { repo.fetchOrders(any()) }
        verifyOrder {
            receptor.activar("v1", "st-barra")
            receptor.desactivar()
            receptor.activar("v1", "st-barra")
        }
        job.cancelAndJoin()
    }

    /**
     * Como #6 con `ON_STOP`/`ON_START`: minimizar con la lectura colgada apaga el receptor YA, y restaurar NO abre hasta que
     * la apertura vieja termina de desenrollarse (lo mismo que hace ANDROID al volver del fondo).
     */
    @Test
    fun `P2 D14 minimizar con la lectura colgada apaga en el acto y restaurar abre hasta que la vieja termina`() = runTest {
        val pantalla = PantallaDePrueba()
        pantalla.registro.currentState = Lifecycle.State.RESUMED
        val ventana = MutableStateFlow(true)
        val vm = armar()
        coEvery { repo.fetchOrders(any()) } coAnswers {
            withContext(NonCancellable) { delay(30_000) }
            Result.success(emptyList())
        }
        val job = launch { vm.mientrasEsteALaVista(pantalla, ventana) }
        runCurrent()
        clearMocks(receptor, answers = false)

        ventana.value = false // minimizada con la lectura colgada
        runCurrent()
        verify(exactly = 1) { receptor.desactivar() }

        ventana.value = true // restaurada antes de que termine la lectura vieja
        runCurrent()
        verify(exactly = 0) { receptor.activar(any(), any()) } // todavía no abre: espera a la vieja
        coVerify(exactly = 2) { repo.fetchOrders(any()) } // armar y la colgada; ningún GET nuevo

        advanceTimeBy(31_000) // termina la lectura vieja: ahora sí abre la nueva
        runCurrent()
        verifyOrder {
            receptor.desactivar()
            receptor.activar("v1", "st-barra")
        }
        coVerify(exactly = 3) { repo.fetchOrders(any()) }
        verify(exactly = 1) { receptor.desactivar() } // el final de la vieja no apaga la nueva
        job.cancelAndJoin()
    }

    // MARK: - D14: dentro de una apertura las lecturas no se arbitran (como `origin/develop`)

    /**
     * Codex r3 #5: el tablero no arbitra entre lecturas (igual que `origin/develop`): la relectura buena de una acción (rechazar
     * un pedido) publica aunque un sondeo que arrancó después falle primero. Guarda ese comportamiento.
     */
    @Test
    fun `P2 D14 la relectura buena de una accion publica aunque un sondeo posterior falle antes`() = runTest {
        val vm = armar()
        coEvery { repo.denyDeliveryOrder(any(), any(), any()) } returns Result.success(Unit)
        val puerta = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { repo.fetchOrders(any()) } coAnswers {
            if (lecturas++ == 0) {
                puerta.await()
                Result.success(listOf(comanda("k2", 2_000))) // el servidor ya no manda k1
            } else {
                Result.failure(IOException("sin red"))
            }
        }
        vm.denyDeliveryOrder("k1") // su relectura se queda en vuelo
        runCurrent()
        vm.refrescar() // el sondeo arranca después y falla primero
        puerta.complete(Unit)
        runCurrent()
        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })
    }

    // MARK: - hz:6ee38407:D2 «Terminar comanda» (sólo con internet; nunca por la cola)

    private val terminarDe = "k7"
    private fun conTiempos(id: String = terminarDe, filas: Int = 2) = comanda(id, 500).copy(preparationVersion = 1, orderType = "Mesa 3",
        items = (0 until filas).map { i -> KDSOrderItem(id = "i-$id-$i", productName = "Plato $i", quantity = 1, externalId = "sync:r:$i",
            preparation = com.avoqado.pos.kds.domain.PreparationCounts(PENDING = 1), preparationRevision = 3) })

    /** Lo que contesta el SERVIDOR: cada fila Lista con su revisión nueva (la 4). */
    private fun terminadas(comanda: KDSOrder) = comanda.items.map {
        com.avoqado.pos.kds.domain.PreparationLineaDelServidor(it.id, com.avoqado.pos.kds.domain.PreparationCounts(READY = 1), 4)
    }

    private val guardadasDeTerminar = mutableListOf<Pair<List<com.avoqado.pos.kds.domain.PreparationLine>, Boolean>>()
    private val preparacion = mockk<com.avoqado.pos.kds.data.KitchenPreparationRepository>(relaxed = true).also {
        every { it.capabilities } returns MutableStateFlow(com.avoqado.pos.kds.domain.PreparationCapabilities(
            version = 1, enabled = true, kitchenDoneVersion = 1, finishVersion = 1))
        every { it.notice } returns MutableStateFlow<String?>(null)
        coEvery { it.merge(any(), any(), any()) } answers {
            secondArg<List<com.avoqado.pos.kds.domain.PreparationLine>>().also { filas ->
                // Las de «Terminar» (revisión 4), no las de las lecturas del tablero.
                if (filas.all { f -> f.preparationRevision == 4 }) guardadasDeTerminar.add(filas to thirdArg<Boolean>())
            }
        }
        coEvery { it.pendingKeys(any(), any()) } returns emptySet()
        coEvery { it.apartarParaTerminar(any(), any()) } returns true
        coEvery { it.act(any(), any(), any(), any(), any(), any(), any(), any()) } returns emptyList()
    }

    private suspend fun armarTerminar(c: KDSOrder = conTiempos()): KDSViewModel {
        return armar(comandas = listOf(c, comanda("k1", 1_000)), preparacion = preparacion)
    }

    @Test fun `D2 regla C al confirmar se vuelve a preguntar al repositorio y con un avance pendiente no se llama`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        // Lo pintado no lo sabe todavía (el avance se acaba de guardar): el repositorio sí.
        coEvery { preparacion.apartarParaTerminar("v1", any()) } returns false

        vm.terminarComanda(c)
        advanceUntilIdle()

        coVerify(exactly = 0) { repo.terminar(any(), any()) }
        assertEquals("Espera a que se sincronice", vm.avisos.value.firstOrNull()?.texto)
        assertTrue(terminarDe !in vm.terminando.value)
    }

    @Test fun `D2 regla C con un avance de esa comanda guardandose no se llama`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        val puerta = CompletableDeferred<Unit>()
        coEvery { preparacion.act(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { puerta.await(); emptyList() }

        vm.progress(terminarDe, c.items[0], com.avoqado.pos.kds.domain.PreparationAction.START, 1, null, null)
        runCurrent()
        vm.terminarComanda(c)
        runCurrent()

        coVerify(exactly = 0) { repo.terminar(any(), any()) }
        assertEquals("Espera a que se sincronice", vm.avisos.value.firstOrNull()?.texto)
        puerta.complete(Unit)
        advanceUntilIdle()
    }

    @Test fun `D2 mientras Terminar va al SERVIDOR no se guardan avances de esa comanda y otro toque no hace nada`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        val respuesta = CompletableDeferred<com.avoqado.pos.kds.data.TerminarRespuesta>()
        coEvery { repo.terminar(terminarDe, any()) } coAnswers { respuesta.await() }

        vm.terminarComanda(c)
        runCurrent()
        assertTrue(terminarDe in vm.terminando.value)
        vm.terminarComanda(c)
        vm.progress(terminarDe, c.items[0], com.avoqado.pos.kds.domain.PreparationAction.START, 1, null, null)
        runCurrent()

        coVerify(exactly = 1) { repo.terminar(terminarDe, listOf(
            com.avoqado.pos.kds.data.FilaVista("i-k7-0", 3), com.avoqado.pos.kds.data.FilaVista("i-k7-1", 3))) }
        coVerify(exactly = 0) { preparacion.act(any(), any(), any(), any(), any(), any(), any(), any()) }

        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(comanda("k1", 1_000))))
        respuesta.complete(com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(c)))
        advanceUntilIdle()
        assertTrue(terminarDe !in vm.terminando.value)
    }

    @Test fun `D28 Enterado manda tambien las filas canceladas, quita la tarjeta y no dice Comanda terminada`() = runTest {
        val base = conTiempos()
        val c = base.copy(cancelNotice = true, items = base.items.mapIndexed { i, it -> it.copy(
            removedAt = if (i == 0) "2026-12-31T12:00:00.000Z" else null,
            preparation = com.avoqado.pos.kds.domain.PreparationCounts(CANCELLED = it.quantity)) })
        val vm = armarTerminar(c)
        advanceUntilIdle()
        assertTrue("se queda en la pantalla", vm.comandas.value.any { it.id == terminarDe })
        coEvery { repo.terminar(terminarDe, any()) } returns com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), emptyList())
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(comanda("k1", 1_000))))

        vm.terminarComanda(c)
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.terminar(terminarDe, c.items.map { com.avoqado.pos.kds.data.FilaVista(it.id, it.preparationRevision) }) }
        assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
        assertNull(vm.exito.value)
    }

    @Test fun `D2 exito con 101 filas - se guardan en lotes de 100, se relee y dice Comanda terminada`() = runTest {
        val c = conTiempos(filas = 101)
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(c))
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(comanda("k1", 1_000))))

        vm.terminarComanda(c)
        advanceUntilIdle()

        assertTrue("como línea base", guardadasDeTerminar.all { it.second })
        val lotes = guardadasDeTerminar.map { it.first }
        assertEquals(listOf(100, 1), lotes.map { it.size })
        // Regla E: conservan folio, renglón externo y estación de la fila conocida; sólo cambian conteo y revisión.
        assertEquals(c.sourceKey, lotes[1].single().sourceKey)
        assertEquals("sync:r:100", lotes[1].single().externalId)
        assertEquals(com.avoqado.pos.kds.domain.PreparationCounts(READY = 1), lotes[1].single().preparation)
        coVerify(exactly = 1) { repo.terminar(any(), any()) }
        assertEquals("Comanda terminada", vm.exito.value)
        assertNull(vm.avisos.value.firstOrNull())
        assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
    }

    /** hz:128dcac1:D1 «B», hueco 1: la foto es lo que dijo el SERVIDOR; un «Listo» en vuelo (que luego falla) no la resta. */
    @Test
    fun `D1 B un Listo en vuelo no sale de la foto - si falla y la app muere, al reabrir sin red sigue`() = runTest {
        val disco = prefsEnDisco()
        val vm = armar(kdsPrefs = disco)
        runCurrent()
        val puerta = CompletableDeferred<Result<KDSOrder?>>()
        coEvery { repo.bumpOrder("k1") } coAnswers { puerta.await() }
        vm.listo("k1")
        runCurrent()
        vm.refrescar() // un sondeo con el «Listo» todavía en vuelo: el SERVIDOR todavía la manda
        runCurrent()

        val reabierta = armar(kdsPrefs = disco, lectura = sinInternet)
        assertEquals(listOf("k1", "k2"), reabierta.comandas.value.map { it.id })
        puerta.complete(Result.failure(IOException("se cayó")))
        advanceUntilIdle()
    }

    /**
     * Codex código r6 #4 con D1 «B»: las filas se guardan antes de decir «Comanda terminada»; la foto no la toca el botón: la deja al
     * día la relectura que sigue al 200 (el SERVIDOR ya no la manda).
     */
    @Test fun `D2 r6 4 las filas se guardan antes de decir Comanda terminada y la relectura deja la foto al dia`() = runTest {
        val disco = prefsEnDisco()
        val c = conTiempos()
        val vm = armar(comandas = listOf(c, comanda("k1", 1_000)), kdsPrefs = disco, preparacion = preparacion)
        advanceUntilIdle()
        val guardando = CompletableDeferred<Unit>()
        coEvery { preparacion.merge("v1", match { filas -> filas.all { it.preparationRevision == 4 } }, true) } coAnswers {
            guardando.await(); secondArg()
        }
        coEvery { repo.terminar(terminarDe, any()) } coAnswers {
            coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(comanda("k1", 1_000)))
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(c))
        }

        vm.terminarComanda(c)
        runCurrent()
        assertNull("todavía no se anuncia: las filas se están guardando", vm.exito.value)

        guardando.complete(Unit)
        advanceUntilIdle()
        assertEquals("Comanda terminada", vm.exito.value)
        val reabierta = armar(kdsPrefs = disco, lectura = sinInternet)
        assertTrue("tras la relectura, al reabrir sin red no regresa", reabierta.comandas.value.none { it.id == terminarDe })
    }

    @Test fun `D2 tras el 200 si fallan la cache y la relectura igual dice Comanda terminada y relee despues`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(c))
        coEvery { preparacion.merge("v1", match { filas -> filas.all { it.preparationRevision == 4 } }, true) } throws IllegalStateException("disco lleno")
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.failure(IOException("se fue la red"))

        vm.terminarComanda(c)
        advanceUntilIdle()

        assertEquals("Comanda terminada", vm.exito.value)
        assertTrue("la comanda no se sigue viendo", vm.comandas.value.none { it.id == terminarDe })

        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(comanda("k1", 1_000))))
        vm.refrescar()
        advanceUntilIdle()
        assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
        coVerify(exactly = 1) { repo.terminar(any(), any()) }
    }

    @Test fun `D2 regla F varias estaciones - dice que la caja tiene que liberar y relee sin decir terminada`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        val lecturas = mutableListOf<Int>()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } answers { lecturas.add(0); Result.success(KDSRepository.BoardPage(listOf(c))) }
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(false, listOf("Flan", "Pastel"), terminadas(c))

        vm.terminarComanda(c)
        advanceUntilIdle()

        assertEquals("La caja todavía tiene que liberar: Flan, Pastel", vm.avisos.value.firstOrNull()?.texto)
        assertNull(vm.exito.value)
        assertTrue("relee el tablero", lecturas.isNotEmpty())
    }

    @Test fun `D2 terminada false sin nombres relee y no dice terminada`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        val lecturas = mutableListOf<Int>()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } answers { lecturas.add(0); Result.success(KDSRepository.BoardPage(listOf(c))) }
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(false, emptyList(), terminadas(c))

        vm.terminarComanda(c)
        advanceUntilIdle()

        assertTrue(vm.exito.value != "Comanda terminada")
        assertTrue("relee el tablero", lecturas.isNotEmpty())
        assertTrue(vm.comandas.value.any { it.id == terminarDe })
    }

    @Test fun `D2 regla G sin respuesta - no se pudo confirmar, relee al volver la red y nunca reenvia solo`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.terminar(terminarDe, any()) } returns com.avoqado.pos.kds.data.TerminarRespuesta.Incierto
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))

        vm.terminarComanda(c)
        advanceUntilIdle()

        assertEquals("No se pudo confirmar. Revisa el tablero cuando vuelva la red.", vm.avisos.value.firstOrNull()?.texto)
        assertFalse(vm.avisos.value.first().esError)
        assertNull(vm.exito.value)
        assertTrue("sigue a la vista: no se afirma que se terminó", vm.comandas.value.any { it.id == terminarDe })

        // Vuelve la red: el SERVIDOR sí la había terminado y la lectura dice la verdad.
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(comanda("k1", 1_000))))
        vm.refrescar()
        advanceUntilIdle()
        vm.refrescar()
        advanceUntilIdle()
        assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
        coVerify(exactly = 1) { repo.terminar(any(), any()) }
    }

    @Test fun `D2 un no del SERVIDOR dice su mensaje y KDS_FINISH_STALE relee`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        val lecturas = mutableListOf<Int>()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } answers { lecturas.add(0); Result.success(KDSRepository.BoardPage(listOf(c))) }
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Rechazado("otro texto del servidor", "KDS_FINISH_STALE")

        vm.terminarComanda(c)
        advanceUntilIdle()
        assertEquals("La comanda cambió. Revisa el tablero.", vm.avisos.value.firstOrNull()?.texto)
        assertTrue("relee el tablero", lecturas.isNotEmpty())

        lecturas.clear(); vm.cerrarAviso() // si no, se leen los dos
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Rechazado("Tu rol no permite marcar listo", "FORBIDDEN")
        vm.terminarComanda(c)
        advanceUntilIdle()
        assertEquals("Tu rol no permite marcar listo", vm.avisos.value.firstOrNull()?.texto)
        assertNull(vm.exito.value)
    }

    @Test fun `D2 sin red no se llama - el dialogo pudo quedarse abierto al caerse la red`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.failure(IOException("sin red"))
        vm.refrescar()
        advanceUntilIdle()

        vm.terminarComanda(c)
        advanceUntilIdle()

        coVerify(exactly = 0) { repo.terminar(any(), any()) }
        assertEquals("Sin conexión: márcala producto por producto o espera a que regrese la red", vm.avisos.value.firstOrNull()?.texto)
    }

    // MARK: - hz:6ee38407:D2 arreglos de la auditoría de Codex del código r1 (#5, #6, #7, #9)

    @Test fun `D2 numero 5 el dialogo manda las revisiones que vio al abrirse, no las de la ultima lectura`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        val alAbrir = vm.comandas.value.first { it.id == terminarDe }
        // Con el diálogo abierto, otra cocina la terminó y la deshizo: el sondeo ya trae revisiones nuevas.
        val regresada = c.copy(items = c.items.map { it.copy(preparationRevision = 7) })
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(regresada, comanda("k1", 1_000))))
        vm.refrescar()
        advanceUntilIdle()
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Rechazado("La comanda cambió. Revisa el tablero.", "KDS_FINISH_STALE")

        vm.terminarComanda(alAbrir)
        advanceUntilIdle()

        coVerify(exactly = 1) { repo.terminar(terminarDe, listOf(
            com.avoqado.pos.kds.data.FilaVista("i-k7-0", 3), com.avoqado.pos.kds.data.FilaVista("i-k7-1", 3))) }
        assertEquals("La comanda cambió. Revisa el tablero.", vm.avisos.value.firstOrNull()?.texto)
    }

    @Test fun `D2 numero 5 si la comanda ya no esta en el tablero no se manda y se dice`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(comanda("k1", 1_000))))
        vm.refrescar()
        advanceUntilIdle()

        vm.terminarComanda(c)
        advanceUntilIdle()

        coVerify(exactly = 0) { repo.terminar(any(), any()) }
        assertEquals("La comanda cambió. Revisa el tablero.", vm.avisos.value.firstOrNull()?.texto)
    }

    @Test fun `D2 numero 6 el apartado vive en el repositorio compartido y se suelta al terminar`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(c))

        vm.terminarComanda(c)
        advanceUntilIdle()

        coVerifyOrder {
            preparacion.apartarParaTerminar("v1", match { filas -> filas.map { it.id } == listOf("i-k7-0", "i-k7-1") })
            repo.terminar(terminarDe, any())
            preparacion.soltarTerminar(match { filas -> filas.map { it.id } == listOf("i-k7-0", "i-k7-1") })
        }
    }

    @Test fun `D2 numero 9 No se pudo confirmar suelta en seguida los avances y relee en segundo plano`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.terminar(terminarDe, any()) } returns com.avoqado.pos.kds.data.TerminarRespuesta.Incierto
        // El SERVIDOR sigue mudo: la relectura se queda colgada (hasta 30 s en un aparato).
        val colgada = CompletableDeferred<Result<KDSRepository.BoardPage>>()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { colgada.await() }

        vm.terminarComanda(c)
        runCurrent()

        assertEquals("No se pudo confirmar. Revisa el tablero cuando vuelva la red.", vm.avisos.value.firstOrNull()?.texto)
        assertTrue("el botón ya no trabaja", terminarDe !in vm.terminando.value)
        coVerify(exactly = 1) { preparacion.soltarTerminar(any()) }
        vm.progress(terminarDe, c.items[0], com.avoqado.pos.kds.domain.PreparationAction.START, 1, null, null)
        runCurrent()
        coVerify(exactly = 1) { preparacion.act(any(), any(), any(), any(), any(), any(), any(), any()) }

        colgada.complete(Result.failure(IOException("sin red")))
        advanceUntilIdle()
        coVerify(exactly = 1) { repo.terminar(any(), any()) }
    }

    @Test fun `D2 numero 7 cada vuelta del sondeo pide los cerrados aunque la pantalla este en la pagina 2, y cambiar de pagina no`() = runTest {
        val vm = armar(comandas = listOf(comanda("first", 1)))
        coEvery { repo.fetchBoardPage("st-barra", 0, any(), any()) } returns Result.success(
            KDSRepository.BoardPage(listOf(comanda("first", 1)), total = 205, nextOffset = 100))
        coEvery { repo.fetchBoardPage("st-barra", 100, any(), any()) } returns Result.success(
            KDSRepository.BoardPage(listOf(comanda("second", 2)), total = 205, nextOffset = null))
        vm.refrescar()
        vm.nextBoardPage(); runCurrent()
        assertEquals(100, vm.boardPaging.value.offset)
        coVerify(exactly = 1) { repo.fetchBoardPage("st-barra", 100, false, any()) }

        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        advanceTimeBy(10_001); runCurrent()
        job.cancelAndJoin()

        // La apertura y una vuelta del sondeo: las dos en la página 2 y las dos con los cerrados.
        coVerify(exactly = 2) { repo.fetchBoardPage("st-barra", 100, true, any()) }
        coVerify(exactly = 1) { repo.fetchBoardPage("st-barra", 100, false, any()) }
    }

    @Test fun `D2 N6 un Deshacer de otra pantalla que llega en la primera relectura no queda escondido por la proteccion`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(c))
        // Una lectura que salió antes del 200 todavía la trae como estaba (revisión 3): la protección la sigue escondiendo.
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(c, comanda("k1", 1_000))))

        vm.terminarComanda(c)
        advanceUntilIdle()
        assertTrue("lectura vieja: sigue escondida", vm.comandas.value.none { it.id == terminarDe })

        // Otra pantalla la deshizo: regresa con una revisión más nueva que la que dio «Terminar» (la 4).
        val regresada = c.copy(items = c.items.map { it.copy(preparation = com.avoqado.pos.kds.domain.PreparationCounts(PREPARING = 1), preparationRevision = 5) })
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(regresada, comanda("k1", 1_000))))
        vm.refrescar()
        advanceUntilIdle()

        assertTrue("el Deshacer de la otra pantalla se ve", vm.comandas.value.any { it.id == terminarDe })
    }

    @Test fun `D2 R3-4 una proyeccion anterior al 200 que termina despues no vuelve a pintar la comanda terminada`() = runTest {
        val c = conTiempos()
        val vm = armarTerminar(c)
        advanceUntilIdle()
        // Un sondeo arma su proyección con la comanda viva y se queda esperando los pendientes del disco.
        val disco = CompletableDeferred<Unit>()
        coEvery { preparacion.pendingKeys(any(), any()) } coAnswers { disco.await(); emptySet() }
        vm.refrescar()
        runCurrent()
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(c))
        // Tras el 200 se cae la red: la relectura se queda colgada.
        val colgada = CompletableDeferred<Result<KDSRepository.BoardPage>>()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { colgada.await() }

        vm.terminarComanda(c)
        runCurrent()
        assertEquals("Comanda terminada", vm.exito.value)
        disco.complete(Unit)
        runCurrent()

        assertTrue("la proyección vieja no la regresa", vm.comandas.value.none { it.id == terminarDe })
        colgada.complete(Result.failure(IOException("sin red")))
        advanceUntilIdle()
    }

    /** R3-5: los folios cerrados se borran del disco por folio, aunque la copia del WiFi todavía no haya salido del disco. */
    @Test fun `D2 R3-5 el folio cerrado se borra del disco aunque la copia del WiFi cargue despues de la lectura`() = runTest {
        val retirados = mutableSetOf<String>()
        coEvery { ticketsLocales.retirarPendientes(any()) } answers {
            val folios = firstArg<Collection<String>>()
            retirados += folios
            locales.value = locales.value.filterNot { it.listaEnMillis == null && it.sourceKey in folios }
        }
        val vm = armar(comandas = listOf(comanda("k2", 2_000)))
        coEvery { repo.fetchBoardPage("st-barra", 0, any(), any()) } returns Result.success(
            KDSRepository.BoardPage(listOf(comanda("k2", 2_000)), cerradasRecientes = listOf("round:r1:st-barra")))
        // El disco todavía no entrega las copias del WiFi cuando llega la lectura con los folios cerrados.
        backgroundScope.launch { vm.mientrasSeVe() }
        runCurrent()
        assertTrue("se borra por folio, sin esperar a la copia en memoria", "round:r1:st-barra" in retirados)

        // Ahora el disco entrega lo que quedó en él (Room ya no tiene la del folio cerrado).
        locales.value = listOf(local("round:r1:st-barra", 900), local("round:r2:st-barra", 950)).filterNot { it.sourceKey in retirados }
        runCurrent()
        assertEquals(listOf("lan:round:r2:st-barra", "k2"), vm.comandas.value.map { it.id })
    }

    /** Codex código r4 #4: al confirmarse A, la tarjeta de B (con un «Preparando» guardado aquí y sin subir) no regresa a «Pendiente». */
    @Test fun `D2 r4 numero 4 terminar A no repinta B con los datos del servidor`() = runTest {
        val a = conTiempos()
        val b = conTiempos("k8")
        val deB = { filas: List<com.avoqado.pos.kds.domain.PreparationLine> -> filas.filter { it.id.startsWith("i-k8") } }
        coEvery { preparacion.merge(any(), any(), any()) } answers {
            secondArg<List<com.avoqado.pos.kds.domain.PreparationLine>>().map { f ->
                if (f.id.startsWith("i-k8")) f.copy(preparation = com.avoqado.pos.kds.domain.PreparationCounts(PREPARING = 1)) else f }
        }
        coEvery { preparacion.pendingKeys(any(), any()) } answers { deB(secondArg()).map { it.stableKey }.toSet() }
        val vm = armar(comandas = listOf(a, b), preparacion = preparacion)
        advanceUntilIdle()
        fun estadoDeB() = vm.comandas.value.first { it.id == "k8" }.items.first().preparation
        assertEquals(com.avoqado.pos.kds.domain.PreparationCounts(PREPARING = 1), estadoDeB())

        // El disco tarda en contestar y, tras el 200, se cae la red.
        val disco = CompletableDeferred<Unit>()
        coEvery { preparacion.pendingKeys(any(), any()) } coAnswers { disco.await(); deB(secondArg()).map { it.stableKey }.toSet() }
        coEvery { repo.terminar(terminarDe, any()) } returns
            com.avoqado.pos.kds.data.TerminarRespuesta.Confirmado(true, emptyList(), terminadas(a))
        val colgada = CompletableDeferred<Result<KDSRepository.BoardPage>>()
        coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { colgada.await() }

        vm.terminarComanda(a)
        runCurrent()

        assertTrue(vm.comandas.value.none { it.id == terminarDe })
        assertEquals("B conserva su Preparando", com.avoqado.pos.kds.domain.PreparationCounts(PREPARING = 1), estadoDeB())
        disco.complete(Unit)
        colgada.complete(Result.failure(IOException("sin red")))
        advanceUntilIdle()
    }

    // MARK: - hz:74e85c6b:D2 P6: «Terminar comanda» sin internet, sólo en lo que llegó tarde

    private val folioTarde = "round:t:st-barra"
    private val avances = mutableListOf<String>()

    /** Sin internet, con una comanda que llegó tarde por el WiFi; los avances mueven de verdad los conteos de cada producto. */
    private suspend fun conUnaTardia(vararg conteos: Conteos, entrega: com.avoqado.pos.kds.data.PreparationDeliveryService? = null): KDSViewModel {
        val lineas = mutableMapOf<String, PreparationLine>()
        coEvery { preparacion.merge(any(), any(), any()) } answers {
            secondArg<List<PreparationLine>>().map { lineas.getOrPut(it.stableKey) { it } }
        }
        coEvery { preparacion.act(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers { avanza(lineas, invocation.args) }
        val renglones = conteos.mapIndexed { i, c -> KDSOrderItem("r$i", "Plato $i", listOf(c.HELD, c.PENDING, c.PREPARING, c.READY).sum(),
            externalId = "sync:t:$i", preparation = c, tardia = true,
            serviceCourse = com.avoqado.pos.pos.data.model.ServiceCourseSnapshot("immediate", "Inmediato", "IMMEDIATE", 1)) }
        val vm = armar(lectura = sinInternet, preparacion = preparacion, entrega = entrega)
        locales.value = listOf(local(folioTarde, 1_000).copy(items = renglones))
        return vm
    }

    /**
     * Codex código r1 #8: su cancelación llegó por el WiFi antes que la comanda. Qué falta de verdad se sabe al leer lo guardado aquí: antes de
     * eso la cocina no la oye ni la ve un instante. La que sí falta suena UNA vez, al aparecer.
     */
    @Test fun `P1 una que llega tarde suena y aparece hasta saber que le falta, y la ya terminada nunca`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1))
        val primera = locales.value.single()
        locales.value = emptyList()
        val vistas = mutableListOf<List<String>>()
        val mira = launch { vm.comandas.collect { v -> vistas += v.map { it.id } } }
        conLaPantallaAbierta(vm) { sonidos ->
            val lee = CompletableDeferred<Unit>()
            var estado = Conteos(CANCELLED = 1)
            coEvery { preparacion.merge(any(), any(), any()) } coAnswers {
                lee.await(); secondArg<List<PreparationLine>>().map { it.copy(preparation = estado, preparationRevision = 1) }
            }
            locales.value = listOf(primera); runCurrent()
            assertEquals("todavía no se sabe", 0, sonidos())
            lee.complete(Unit); runCurrent()
            assertEquals("ya estaba cancelada", 0, sonidos())
            assertEquals("ni un instante", emptyList<String>(), vistas.flatten())

            estado = Conteos(PENDING = 1)
            locales.value += primera.copy(sourceKey = "round:u:st-barra"); runCurrent()
            assertTrue("lan:round:u:st-barra" in vm.comandas.value.map { it.id })
            assertEquals(1, sonidos())
            vm.refrescar(); runCurrent()
            assertEquals("la misma no suena otra vez", 1, sonidos())
        }
        mira.cancelAndJoin()
    }

    /** Codex código r2 #9: aquí ya se sabe que uno se canceló. Cada vez que algo se mueve se vuelve a leer, y mientras la tarjeta no regresa a dos. */
    @Test fun `P1 la que ya se ve no regresa a lo que dice la caja mientras se vuelve a leer`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 2))
        val llega = locales.value.single()
        locales.value = emptyList()
        val conUnoCancelado = Conteos(PENDING = 1, CANCELLED = 1)
        var lee = CompletableDeferred(Unit)
        coEvery { preparacion.merge(any(), any(), any()) } coAnswers {
            lee.await(); secondArg<List<PreparationLine>>().map { it.copy(preparation = conUnoCancelado, preparationRevision = 1) }
        }
        val vistos = mutableListOf<Conteos?>()
        val mira = launch { vm.comandas.collect { v -> vistos += v.flatMap { it.items }.map { it.preparation } } }
        conLaPantallaAbierta(vm) {
            locales.value = listOf(llega); runCurrent()
            lee = CompletableDeferred()
            // Le llega otro tiempo a la misma comanda.
            locales.value = listOf(llega.copy(items = llega.items + llega.items.single().copy(id = "r9", externalId = "sync:t:9"))); runCurrent()
            lee.complete(Unit); runCurrent()
            assertEquals(2, vm.comandas.value.single().items.size)
            assertEquals("ni un instante", setOf<Conteos?>(conUnoCancelado), vistos.toSet())
        }
        mira.cancelAndJoin()
    }

    /** Codex código r2 #1: a la caja se le contesta «ya lo enseño» cuando lo de aquí ya está pintado, no al empezar a leerlo. */
    @Test fun `P1 no dice que ensena un producto hasta pintarlo con lo que se sabe de el`() = runTest {
        val ensena = mutableListOf<Set<String>>()
        val entrega = mockk<com.avoqado.pos.kds.data.PreparationDeliveryService>(relaxed = true) {
            every { changes } returns MutableSharedFlow(); every { notice } returns MutableStateFlow(null)
            every { setDisplayedKeys(any(), any()) } answers { ensena += secondArg<Set<String>>() }
        }
        val vm = conUnaTardia(Conteos(PENDING = 1), entrega = entrega)
        val llega = locales.value
        locales.value = emptyList()
        conLaPantallaAbierta(vm) {
            val lee = CompletableDeferred<Unit>()
            coEvery { preparacion.merge(any(), any(), any()) } coAnswers { lee.await(); secondArg() }
            locales.value = llega; runCurrent()
            assertTrue(ensena.toString(), ensena.all { it.isEmpty() })
            lee.complete(Unit); runCurrent()
            assertEquals(1, ensena.last().size)
        }
    }

    /** hz:fb02e3e1:D8: «Pendiente de sincronizar» se quita al contestar el SERVIDOR la marca, no hasta el sondeo de 10 s. */
    @Test fun `D8 al confirmarse una marca el tablero se relee en ese momento`() = runTest {
        val entrega = mockk<com.avoqado.pos.kds.data.PreparationDeliveryService>(relaxed = true) {
            every { changes } returns MutableSharedFlow(); every { notice } returns MutableStateFlow(null)
        }
        val vm = armar(entrega = entrega)
        conLaPantallaAbierta(vm) {
            suspend fun lecturasTras(vararg contesta: SyncAck): Int {
                var lecturas = 0
                coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { lecturas++; Result.success(KDSRepository.BoardPage(emptyList())) }
                contesta.forEach { acuses.emit(it) }
                advanceTimeBy(200)
                return lecturas
            }
            fun marca(status: String) = SyncAck("m1", status, tipo = SyncIntentTypes.KDS_ITEM_PROGRESS)
            assertEquals("dos marcas seguidas, una lectura", 1, lecturasTras(marca("ACKED"), marca("ACKED")))
            assertEquals("rechazada: el tablero dice lo que hay", 1, lecturasTras(marca("REJECTED")))
            assertEquals("sigue en la cola", 0, lecturasTras(marca("RETRY")))
            // Una lectura lenta en curso no detiene a quien confirma: la cola sigue mandando.
            val lenta = CompletableDeferred<Unit>()
            coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { lenta.await(); Result.success(KDSRepository.BoardPage(emptyList())) }
            var confirmadas = 0
            launch { repeat(100) { acuses.emit(marca("ACKED")); confirmadas++; delay(200) } }
            advanceTimeBy(25_000)
            assertEquals(100, confirmadas)
            lenta.complete(Unit); runCurrent()
            assertEquals("no es de la cocina", 0, lecturasTras(SyncAck("v1", "ACKED", tipo = SyncIntentTypes.PAY_CASH)))
        }
        clearMocks(repo, answers = false, recordedCalls = true)
        acuses.emit(SyncAck("m2", "ACKED", tipo = SyncIntentTypes.KDS_ITEM_PROGRESS))
        advanceTimeBy(200)
        coVerify(exactly = 0) { repo.fetchBoardPage(any(), any(), any(), any()) } // con la pantalla cerrada no lee
    }

    /** hz:fb02e3e1:D8 (auditoría r1 H1): MESERO toca «Liberar» en la caja; la confirmación le llega a ella, no a esta pantalla. */
    @Test fun `D8 la marca de otro aparato que llega por el WiFi tambien se relee si sigue pendiente`() = runTest {
        val porWifi = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val entrega = mockk<com.avoqado.pos.kds.data.PreparationDeliveryService>(relaxed = true) {
            every { changes } returns porWifi; every { notice } returns MutableStateFlow(null)
        }
        val vm = conUnaTardia(Conteos(PENDING = 1), entrega = entrega)
        conLaPantallaAbierta(vm) {
            var lecturas = 0
            coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { lecturas++; Result.success(KDSRepository.BoardPage(emptyList())) }
            var pendientes = true
            coEvery { preparacion.pendingKeys(any(), any()) } answers { if (pendientes) secondArg<List<PreparationLine>>().map { it.stableKey }.toSet() else emptySet() }
            porWifi.emit("v1"); advanceTimeBy(900)
            assertTrue(vm.comandas.value.single().items.single().pendingPreparation)
            assertEquals("el SERVIDOR todavía puede no tenerla", 0, lecturas)
            pendientes = false; advanceTimeBy(300)
            assertEquals(1, lecturas)
            assertFalse(vm.comandas.value.single().items.single().pendingPreparation)
            // Ya no hay nada pendiente a la vista: un avance más no cuesta otra lectura.
            porWifi.emit("v1"); advanceTimeBy(1_500)
            assertEquals(1, lecturas)
            // Una lectura lenta en curso no detiene a quien avisa: los avisos son también los del repintado y «Servicio y entregas».
            pendientes = true; porWifi.emit("v1"); advanceTimeBy(300)
            val lenta = CompletableDeferred<Unit>()
            coEvery { repo.fetchBoardPage(any(), any(), any(), any()) } coAnswers { lenta.await(); Result.success(KDSRepository.BoardPage(emptyList())) }
            var avisados = 0
            launch { repeat(10) { porWifi.emit("v1"); avisados++; delay(1_200) } }
            advanceTimeBy(15_000)
            assertEquals(10, avisados)
            lenta.complete(Unit); runCurrent()
        }
    }

    /** Mientras se lee lo guardado, otra actualización la vuelve a pintar en silencio: no se come el sonido de la que acaba de llegar. */
    @Test fun `P1 una actualizacion silenciosa no se come el sonido de la que llego tarde`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1))
        val llega = locales.value
        locales.value = emptyList()
        conLaPantallaAbierta(vm) { sonidos ->
            val lee = CompletableDeferred<Unit>()
            coEvery { preparacion.merge(any(), any(), any()) } coAnswers { lee.await(); secondArg() }
            locales.value = llega; runCurrent()
            vm.refrescar(); runCurrent()
            assertEquals(0, sonidos())
            lee.complete(Unit); runCurrent()
            assertEquals(1, sonidos())
        }
    }

    /** Venía terminada y aquí la reabrieron antes de que llegara: manda lo de aquí, así que aparece y suena. */
    @Test fun `P1 la que llega tarde terminada pero reabierta aqui aparece y suena`() = runTest {
        val vm = conUnaTardia(Conteos(READY = 1))
        val llega = locales.value
        locales.value = emptyList()
        conLaPantallaAbierta(vm) { sonidos ->
            coEvery { preparacion.merge(any(), any(), any()) } answers {
                secondArg<List<PreparationLine>>().map { it.copy(preparation = Conteos(PENDING = 1), preparationRevision = 2) }
            }
            locales.value = llega; runCurrent()
            assertEquals(listOf("lan:$folioTarde"), vm.comandas.value.map { it.id })
            assertEquals(1, sonidos())
        }
    }

    /** Codex código r3 #5: para la caja sigue «Lista» y aquí la reabrieron. Que llegue otra no la quita del tablero mientras se lee lo guardado. */
    @Test fun `P1 la reabierta aqui no desaparece mientras se lee otra que llega`() = runTest {
        val vm = conUnaTardia(Conteos(READY = 1))
        val llega = locales.value.single()
        locales.value = emptyList()
        var lee = CompletableDeferred(Unit)
        coEvery { preparacion.merge(any(), any(), any()) } coAnswers {
            lee.await(); secondArg<List<PreparationLine>>().map { it.copy(preparation = Conteos(PENDING = 1), preparationRevision = 2) }
        }
        conLaPantallaAbierta(vm) {
            locales.value = listOf(llega); runCurrent()
            lee = CompletableDeferred()
            locales.value = listOf(llega, llega.copy(sourceKey = "round:u:st-barra")); runCurrent()
            assertEquals("la otra todavía se está leyendo", listOf("lan:$folioTarde"), vm.comandas.value.map { it.id })
            lee.complete(Unit); runCurrent()
            assertEquals(2, vm.comandas.value.size)
        }
    }

    /** Sin poder leer lo guardado, la cocina ve lo que hay y lo oye: nunca menos que hoy. */
    @Test fun `P1 si no se puede leer lo guardado la que llego tarde se ve y suena`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1))
        val llega = locales.value
        locales.value = emptyList()
        conLaPantallaAbierta(vm) { sonidos ->
            coEvery { preparacion.merge(any(), any(), any()) } throws IllegalStateException("disco ocupado")
            locales.value = llega; runCurrent()
            assertEquals(listOf("lan:$folioTarde"), vm.comandas.value.map { it.id })
            assertEquals(1, sonidos())
        }
    }

    private fun avanza(lineas: MutableMap<String, PreparationLine>, args: List<Any?>): List<PreparationLine> {
        val fila = (args[1] as List<*>).single() as PreparationLine
        val accion = args[2] as PreparationAction
        val cantidad = args[3] as Int
        check(lineas[fila.stableKey]!!.preparationRevision == fila.preparationRevision) { "Este producto cambió. Actualiza su estado." }
        assertEquals("sin la hoja de la caja y con el permiso de la cocina", listOf(false, true), listOf(args[6], args[7]))
        avances += "${fila.productName} ${accion.name} $cantidad"
        val nueva = fila.copy(preparation = fila.preparation.move(accion, cantidad), preparationRevision = fila.preparationRevision + 1)
        lineas[fila.stableKey] = nueva
        return listOf(nueva)
    }

    @Test fun `P1 termina producto por producto lo que falta y no toca lo que espera su tiempo`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 2), Conteos(PREPARING = 1), Conteos(HELD = 1, PENDING = 1, PREPARING = 1), Conteos(READY = 1), Conteos(HELD = 2))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        val tarjeta = vm.comandas.value.single()
        assertEquals("lan:$folioTarde", tarjeta.id)

        vm.terminarComanda(tarjeta)
        runCurrent()

        assertEquals(listOf("Plato 0 START 2", "Plato 0 READY 2", "Plato 1 READY 1", "Plato 2 START 1", "Plato 2 READY 2"), avances)
        coVerify(exactly = 0) { repo.terminar(any(), any()) }
        assertEquals("Listo. Quedan 3 en espera de liberar.", vm.exito.value)
        assertNull(vm.avisos.value.firstOrNull())
        assertEquals(listOf(0, 0, 1, 0, 2), vm.comandas.value.single().items.map { it.preparation!!.unfinished })
        assertTrue(vm.terminando.value.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun `P1 sin nada en espera la tarjeta que llego tarde se va del tablero`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1), Conteos(PREPARING = 1))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        vm.terminarComanda(vm.comandas.value.single())
        runCurrent()
        assertEquals("Comanda terminada", vm.exito.value)
        assertEquals(emptyList<String>(), vm.comandas.value.map { it.id })
        job.cancelAndJoin()
    }

    @Test fun `P1 si se corta a la mitad lo hecho queda, se dice por que y el boton sigue`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1), Conteos(PENDING = 1))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        coEvery { preparacion.act(any(), match { it.single().productName == "Plato 1" }, any(), any(), any(), any(), any(), any()) } throws
            IllegalStateException("Hay 20 acciones de este producto por sincronizar. Conecta antes de continuar.")
        vm.terminarComanda(vm.comandas.value.single())
        runCurrent()
        assertEquals("Hay 20 acciones de este producto por sincronizar. Conecta antes de continuar.", vm.avisos.value.firstOrNull()?.texto)
        assertNull(vm.exito.value)
        val quedo = vm.comandas.value.single()
        assertEquals(listOf(0, 1), quedo.items.map { it.preparation!!.unfinished })
        assertEquals(com.avoqado.pos.kds.domain.BotonTerminar.HABILITADO, com.avoqado.pos.kds.domain.botonTerminar(quedo,
            com.avoqado.pos.kds.domain.PreparationCapabilities(version = 1, enabled = true), puedeMarcarListo = true, sinConexion = true))
        assertTrue(vm.terminando.value.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun `P1 dos toques seguidos terminan una vez, y mientras no se guarda otro avance de esa tarjeta`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        val puerta = CompletableDeferred<Unit>()
        coEvery { preparacion.act(any(), any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            avances += thirdArg<PreparationAction>().name; puerta.await(); throw IllegalStateException("fin") }
        val tarjeta = vm.comandas.value.single()
        vm.terminarComanda(tarjeta)
        vm.terminarComanda(tarjeta)
        vm.progress(tarjeta.id, tarjeta.items.single(), PreparationAction.READY, 1, null, null)
        runCurrent()
        assertEquals("sólo el primero de «Terminar»", listOf("START"), avances)
        puerta.complete(Unit); runCurrent()
        job.cancelAndJoin()
    }

    /** La red volvió (la tarjeta ya es la del SERVIDOR) y se fue otra vez: sigue diciendo «Llegó tarde» y se termina igual. */
    @Test fun `P1 sin internet tambien termina la que llego tarde cuando su tarjeta ya es la del SERVIDOR`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1), Conteos(HELD = 1))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(vm.comandas.value.single().copy(id = "k5")))
        vm.refrescar(); runCurrent()
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.refrescar(); runCurrent()
        val tarjeta = vm.comandas.value.single()
        assertEquals("k5", tarjeta.id)
        assertTrue(vm.sinConexion.value)

        vm.terminarComanda(tarjeta); runCurrent()

        assertEquals(listOf("Plato 0 START 1", "Plato 0 READY 1"), avances)
        coVerify(exactly = 0) { repo.terminar(any(), any()) }
        assertEquals("Listo. Queda 1 en espera de liberar.", vm.exito.value)
        job.cancelAndJoin()
    }

    /** Volvió internet con el diálogo abierto: la tarjeta ya es la del SERVIDOR. */
    @Test fun `si al confirmar la tarjeta ya es la del SERVIDOR no se aplica encima y se dice`() = runTest {
        val vm = conUnaTardia(Conteos(PENDING = 1))
        val job = launch { vm.mientrasSeVe() }
        runCurrent()
        val delDialogo = vm.comandas.value.single()
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(delDialogo.copy(id = "k5")))
        vm.refrescar(); runCurrent()
        vm.terminarComanda(delDialogo); runCurrent()
        assertEquals("La comanda cambió. Revisa el tablero.", vm.avisos.value.firstOrNull()?.texto)
        assertEquals(emptyList<String>(), avances)
        job.cancelAndJoin()
    }

    // MARK: - Pedido de reparto: «Repartidor» y «No tengo este producto»

    private fun deUber(item: KDSOrderItem = KDSOrderItem(id = "i-k1", productName = "Papas", quantity = 1, canReportOutOfStock = true)) =
        comanda("k1", 1_000, sourceKey = null).copy(items = listOf(item), impresionReparto = com.avoqado.pos.kds.domain.ImpresionReparto("UBER_EATS"))
    private val quitada = deUber(KDSOrderItem(id = "i-k1", productName = "RETIRADO · Papas", quantity = 1, removedAt = "2026-12-29T18:00:00.000Z"))

    @Test fun `repartidor - pregunta, enseña lo que contesto y se puede volver a preguntar`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.repartidor("k1") } coAnswers { puerta.await(); EstadoRepartidor.SinAsignar }
        val vm = armar(comandas = listOf(deUber()))
        assertNull(vm.repartidor.value)
        vm.verRepartidor(deUber()); runCurrent()
        assertEquals(EstadoRepartidor.Preguntando, vm.repartidor.value?.second)
        puerta.complete(Unit); runCurrent()
        assertEquals(EstadoRepartidor.SinAsignar, vm.repartidor.value?.second)
        coEvery { repo.repartidor("k1") } returns EstadoRepartidor.Asignado(Repartidor("Juan"))
        vm.verRepartidor(deUber()); runCurrent()
        assertEquals("k1" to EstadoRepartidor.Asignado(Repartidor("Juan")), vm.repartidor.value?.let { it.first.id to it.second })
    }

    @Test fun `P1 repartidor - la respuesta tardia no reabre lo cerrado ni pinta el de otro pedido`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.repartidor("k1") } coAnswers { puerta.await(); EstadoRepartidor.Asignado(Repartidor("Juan")) }
        coEvery { repo.repartidor("k2") } returns EstadoRepartidor.Asignado(Repartidor("Ana"))
        val vm = armar(comandas = listOf(deUber(), comanda("k2", 2_000)))
        vm.verRepartidor(deUber()); runCurrent()
        vm.cerrarRepartidor()
        assertNull(vm.repartidor.value)
        vm.verRepartidor(comanda("k2", 2_000)); runCurrent()
        puerta.complete(Unit); runCurrent()
        assertEquals("k2" to EstadoRepartidor.Asignado(Repartidor("Ana")), vm.repartidor.value?.let { it.first.id to it.second })
    }

    @Test fun `P1 no tengo - doble toque manda UN solo aviso y el renglon lo dice hasta saber`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.noTengo("k1", "i-k1", null) } coAnswers { puerta.await(); RetiroRespuesta.EnCurso("PENDING", 1, 9_000) }
        val vm = armar(comandas = listOf(deUber()))
        vm.noTengo("k1", "i-k1"); vm.noTengo("k1", "i-k1"); runCurrent()
        assertEquals(setOf("i-k1"), vm.avisando.value)
        // La relectura trae el estado nuevo ANTES de soltar el renglón: el botón no reaparece un instante.
        var alReleer: Set<String>? = null
        coEvery { repo.fetchOrders(any()) } coAnswers { alReleer = vm.avisando.value; Result.success(listOf(deUber(deUber().items.single().copy(canReportOutOfStock = false, lineActionState = "PENDING")))) }
        puerta.complete(Unit); advanceUntilIdle()
        assertEquals(setOf("i-k1"), alReleer)
        assertEquals(emptySet<String>(), vm.avisando.value)
        assertEquals("PENDING", vm.comandas.value.single().items.single().lineActionState)
        coVerify(exactly = 1) { repo.noTengo(any(), any(), any()) }
        assertNull("no se celebra lo que no consta", vm.exito.value)
    }

    @Test fun `no tengo - retirado se ve aunque la relectura falle`() = runTest {
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Retirado(quitada.items.single())
        val vm = armar(comandas = listOf(deUber(), comanda("k2", 2_000)))
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        assertEquals("Retirado · Uber Eats avisó al cliente", vm.exito.value)
        assertEquals("2026-12-29T18:00:00.000Z", vm.comandas.value.first { it.id == "k1" }.items.single().removedAt)
        assertEquals(listOf("k1", "k2"), vm.comandas.value.map { it.id })
    }

    @Test fun `P1 no tengo - sin respuesta no dice Retirado, suelta el renglon y relee`() = runTest {
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Incierto
        val vm = armar(comandas = listOf(deUber()))
        var alReleer: Set<String>? = null
        coEvery { repo.fetchOrders(any()) } coAnswers { alReleer = vm.avisando.value; Result.success(listOf(deUber())) }
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        assertNull(vm.exito.value)
        assertEquals(AvisoDeCocina("#k1 · 1x Papas. No se pudo confirmar. La comanda dirá si se quitó.", esError = false), vm.avisos.value.firstOrNull())
        assertEquals("con el SERVIDOR mudo la relectura tarda: el renglón no se queda «Avisando»", emptySet<String>(), alReleer)
    }

    @Test fun `no tengo - los no se dicen con su texto, y dicen de que pedido y que producto`() = runTest {
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Rechazado("Espera: se está marcando listo.")
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        assertEquals(AvisoDeCocina("#k1 · 1x Papas. Espera: se está marcando listo.", esError = true), vm.avisos.value.firstOrNull())
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.NoAceptado(yaEstabaListo = false)
        vm.cerrarAviso(); vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        assertEquals("#k1 · 1x Papas. Uber Eats no aceptó quitarlo. Contacta al cliente o cancela el pedido.", vm.avisos.value.firstOrNull()?.texto)
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.NoAceptado(yaEstabaListo = true)
        vm.cerrarAviso(); vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        assertEquals("#k1 · 1x Papas. El pedido ya se marcó listo: Uber Eats ya no deja quitar productos.", vm.avisos.value.firstOrNull()?.texto)
    }

    @Test fun `reintentar manda el intento que vio la persona, no el que haya llegado despues`() = runTest {
        val enDuda = deUber().items.single().copy(canReportOutOfStock = false, lineActionState = "UNCERTAIN", lineActionAttempts = 2, canRetryAt = 0)
        coEvery { repo.noTengo(any(), any(), any()) } returns RetiroRespuesta.EnCurso("UNCERTAIN", 3, 9_000)
        val vm = armar(comandas = listOf(deUber(enDuda.copy(lineActionAttempts = 3))))
        vm.noTengo("k1", "i-k1", intentoVisto = 2); advanceUntilIdle()
        coVerify(exactly = 1) { repo.noTengo("k1", "i-k1", 2) }
    }

    @Test fun `P1 no tengo - sin conexion no llama ni guarda nada, y lo dice`() = runTest {
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.refrescar()
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        coVerify(exactly = 0) { repo.noTengo(any(), any(), any()) }
        assertEquals(AvisoDeCocina("Sin conexión: Uber Eats tiene que enterarse ahora. Inténtalo cuando regrese la red.", esError = false), vm.avisos.value.firstOrNull())
        assertEquals(emptySet<String>(), vm.avisando.value)
    }

    @Test fun `P1 no tengo - si la comanda se fue del tablero no se manda nada`() = runTest {
        val vm = armar(comandas = listOf(comanda("k2", 2_000)))
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        coVerify(exactly = 0) { repo.noTengo(any(), any(), any()) }
        assertEquals(TextosDeCocina.TERMINAR_CAMBIO, vm.avisos.value.firstOrNull()?.texto)
    }

    @Test fun `P1 no tengo - en curso se ve en el renglon aunque la relectura falle, y ya no se ofrece`() = runTest {
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.EnCurso("UNCERTAIN", 1, 9_000)
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        val renglon = vm.comandas.value.single().items.single()
        assertEquals(listOf<Any?>(false, "UNCERTAIN", 1, 9_000L), renglon.run { listOf(canReportOutOfStock, lineActionState, lineActionAttempts, canRetryAt) })
        assertNull(vm.exito.value)
    }

    /** Codex plan r1 #2: con red lenta un sondeo que salió ANTES del retiro llega después y volvía a pintar el producto como disponible. */
    @Test fun `P1 no tengo - una lectura que salio antes no deshace lo que ya se ve ni la foto del aparato`() = runTest {
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Retirado(quitada.items.single())
        val disco = prefsEnDisco()
        val vm = armar(comandas = listOf(deUber()), kdsPrefs = disco)
        val puerta = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { repo.fetchOrders(any()) } coAnswers {
            if (lecturas++ == 0) { puerta.await(); Result.success(listOf(deUber())) } else Result.success(listOf(quitada))
        }
        val vieja = launch { vm.refrescar() } // el sondeo sale antes del toque y tarda
        runCurrent()
        vm.noTengo("k1", "i-k1"); runCurrent()
        assertEquals("2026-12-29T18:00:00.000Z", vm.comandas.value.single().items.single().removedAt)
        puerta.complete(Unit); vieja.join(); advanceUntilIdle()
        assertEquals("2026-12-29T18:00:00.000Z", vm.comandas.value.single().items.single().removedAt)
        assertEquals("2026-12-29T18:00:00.000Z", disco.foto("v1", "st-barra").orEmpty().single().items.single().removedAt)
    }

    // MARK: - Codex, código r1 (29-dic)

    private val papasYAgua = deUber().let { it.copy(items = it.items + KDSOrderItem(id = "i-agua", productName = "Agua", quantity = 1, canReportOutOfStock = true)) }
    private fun KDSViewModel.renglon(id: String) = comandas.value.single { it.id == "k1" }.items.single { it.id == id }

    /** r1 #2: el aviso se cierra y la relectura tarda; en ese rato «Listo» no advertía y el producto se volvía a ofrecer. */
    @Test fun `P1 no tengo - sin respuesta el renglon queda en duda hasta que una lectura diga como quedo`() = runTest {
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Incierto
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.avisando.value)
        assertEquals(false to "UNCERTAIN", vm.renglon("i-k1").run { canReportOutOfStock to lineActionState })
        assertEquals("sin hora no se inventa «Reintentar»", null, vm.renglon("i-k1").canRetryAt)
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(deUber()))
        vm.refrescar()
        assertEquals("el SERVIDOR nunca lo recibió: se puede volver a pedir", true to null, vm.renglon("i-k1").run { canReportOutOfStock to lineActionState })
    }

    @Test fun `no tengo - si nunca salio del aparato lo dice y no deja nada en duda`() = runTest {
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.NoSalio
        val vm = armar(comandas = listOf(deUber()))
        vm.noTengo("k1", "i-k1"); advanceUntilIdle()
        assertEquals(AvisoDeCocina("Sin conexión: Uber Eats tiene que enterarse ahora. Inténtalo cuando regrese la red.", esError = false), vm.avisos.value.firstOrNull())
        assertEquals(true to null, vm.renglon("i-k1").run { canReportOutOfStock to lineActionState })
    }

    /** r1 #4: la respuesta de las papas llega después que la del agua y traía el agua como estaba antes. */
    @Test fun `P1 no tengo - la respuesta tardia de un producto no deshace la de otro`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.noTengo("k1", "i-k1", null) } coAnswers { puerta.await(); RetiroRespuesta.Retirado(quitada.items.single()) }
        coEvery { repo.noTengo("k1", "i-agua", null) } returns RetiroRespuesta.EnCurso("PENDING", 1, 9_000)
        val vm = armar(comandas = listOf(papasYAgua))
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.noTengo("k1", "i-k1"); runCurrent()
        vm.noTengo("k1", "i-agua"); runCurrent()
        puerta.complete(Unit); advanceUntilIdle()
        assertEquals("PENDING", vm.renglon("i-agua").lineActionState)
        assertEquals("2026-12-29T18:00:00.000Z", vm.renglon("i-k1").removedAt)
    }

    /** r1 #5: se marcó lista con el retiro en camino y el cierre falló; regresaba la copia de antes del retiro. */
    @Test fun `P1 listo que falla regresa la comanda como esta ahora, no como estaba al tocar`() = runTest {
        val retiro = CompletableDeferred<Unit>(); val cierre = CompletableDeferred<Unit>()
        coEvery { repo.noTengo("k1", "i-k1", null) } coAnswers { retiro.await(); RetiroRespuesta.EnCurso("UNCERTAIN", 1, 9_000) }
        coEvery { repo.bumpOrder("k1") } coAnswers { cierre.await(); Result.failure(IOException("timeout")) }
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.noTengo("k1", "i-k1"); runCurrent()
        vm.listo("k1"); runCurrent()
        retiro.complete(Unit); runCurrent()
        cierre.complete(Unit); advanceUntilIdle()
        assertEquals("UNCERTAIN", vm.renglon("i-k1").lineActionState)
    }

    /** r1 #6: descartar la lectura entera se comía el único aviso de que otra pantalla terminó un folio que aquí sólo está por el WiFi. */
    @Test fun `P1 una respuesta de reparto no se come los folios que cerro otra pantalla`() = runTest {
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Retirado(quitada.items.single())
        val vm = armar(comandas = listOf(deUber()))
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.fetchBoardPage(any(), any(), true, any()) } coAnswers {
            puerta.await(); Result.success(KDSRepository.BoardPage(listOf(deUber()), cerradasRecientes = listOf("round:r1:st-barra")))
        }
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(quitada)) // la relectura rápida, que no pregunta por folios
        val sondeo = launch { vm.refrescar() }
        runCurrent()
        vm.noTengo("k1", "i-k1"); runCurrent()
        puerta.complete(Unit); sondeo.join(); advanceUntilIdle()
        coVerify { ticketsLocales.retirarPendientes(match { "round:r1:st-barra" in it }) }
        assertEquals("y aun así no deshace lo retirado", "2026-12-29T18:00:00.000Z", vm.renglon("i-k1").removedAt)
    }

    /** r1 #3: dos pantallas. Ésta no sabía del retiro; la respuesta de «Listo» lo trae. */
    @Test fun `P1 listo - si otra pantalla dejo un producto en duda se dice, y una sola vez`() = runTest {
        val enDuda = deUber(deUber().items.single().copy(canReportOutOfStock = false, lineActionState = "UNCERTAIN"))
        coEvery { repo.bumpOrder("k1") } returns Result.success(enDuda)
        val vm = armar(comandas = listOf(deUber()))
        vm.listo("k1"); advanceUntilIdle()
        assertEquals(AvisoDeCocina("#k1 · Uber Eats no ha confirmado si quitó 1x Papas. Si hace falta reintentarlo, regresa la comanda desde «Recientes».", esError = false), vm.avisos.value.firstOrNull())
        // Si ya se veía en duda, la pantalla preguntó antes: no se repite.
        val otra = armar(comandas = listOf(enDuda))
        otra.listo("k1", advertidos = setOf("i-k1")); advanceUntilIdle()
        assertNull(otra.avisos.value.firstOrNull())
    }

    @Test fun `P1 marcar todas - las de Uber van de una en una para saber si quedo algo en duda`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        coEvery { repo.bumpBatch(any()) } returns Result.success(1)
        val vm = armar(comandas = listOf(deUber(), comanda("k2", 2_000)))
        vm.marcarTodasListas(); advanceUntilIdle()
        coVerify(exactly = 1) { repo.bumpOrder("k1") }
        coVerify(exactly = 1) { repo.bumpBatch(listOf("k2")) }
    }

    /** Ronda de dirección (29-dic): la lectura que venía atrasada borraba «Esperando…», y «Marcar todas» cerraba la comanda sin advertir. */
    @Test fun `P1 marcar todas - una lectura atrasada no le quita la duda a la comanda, y se queda`() = runTest {
        val enDuda = deUber().let { it.copy(items = it.items.map { i -> i.copy(canReportOutOfStock = false, lineActionState = "PENDING", lineActionAttempts = 1) }) }
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.EnCurso("PENDING", 1, null)
        coEvery { repo.bumpOrder(any()) } returns Result.success(null)
        val vm = armar(comandas = listOf(deUber()))
        val puerta = CompletableDeferred<Unit>()
        var lecturas = 0
        coEvery { repo.fetchOrders(any()) } coAnswers {
            if (lecturas++ == 0) { puerta.await(); Result.success(listOf(deUber())) } else Result.success(listOf(enDuda))
        }
        val vieja = launch { vm.refrescar() }
        runCurrent()
        vm.noTengo("k1", "i-k1"); runCurrent() // contesta, relee y suelta el renglón: la vieja sigue en camino
        puerta.complete(Unit); vieja.join(); runCurrent()
        vm.marcarTodasListas(); runCurrent()
        coVerify(exactly = 0) { repo.bumpOrder(any()) }
        assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
    }

    // MARK: - D4 «Me saturé»

    @Test fun `P1 me sature - si falla dice de que app, sin el texto en ingles, y se vuelve a leer como quedo`() = runTest {
        val uber = CanalReparto(id = "u", proveedor = "UBER_EATS", pausado = false, pausadoHasta = null)
        val rappi = uber.copy(id = "r", proveedor = "RAPPI")
        val vm = armar()
        coEvery { repo.fetchDeliveryChannels() } returns Result.success(listOf(uber, rappi))
        coEvery { repo.snoozeDelivery("u", 60) } returns Result.success(Unit)
        vm.pausarReparto(uber, 60); advanceUntilIdle() // así se leen los renglones
        coEvery { repo.snoozeDelivery("r", 20) } returns Result.failure(java.net.UnknownHostException("Unable to resolve host"))
        coEvery { repo.snoozeDelivery("u", 20) } returns Result.failure(com.avoqado.pos.kds.data.KdsHttpException(409, null, "El canal cambió."))
        coEvery { repo.reanudarDelivery("r") } returns Result.failure(java.net.SocketTimeoutException("timeout"))
        vm.pausarReparto(rappi, 20); advanceUntilIdle()
        vm.pausarReparto(uber, 20); advanceUntilIdle()
        // Sin respuesta no se sabe si quedó: lo dice el renglón, que se vuelve a leer.
        coEvery { repo.fetchDeliveryChannels() } returns Result.success(listOf(uber, rappi.copy(pausado = true)))
        vm.reanudarReparto(rappi); advanceUntilIdle()
        assertEquals(listOf(
            "Sin conexión: Rappi tiene que enterarse ahora. Inténtalo cuando regrese la red.",
            "Uber Eats. El canal cambió.",
            "Rappi. No se pudo confirmar. Con internet, su renglón dirá si está recibiendo pedidos.",
        ), vm.avisos.value.map { it.texto })
        assertEquals(listOf(false, true), vm.canalesReparto.value.map { it.pausado })
    }

    /** r8 #1: la pausa falla, su lectura se queda en camino, y al reintentar sí se pausa: la vieja volvía a decir «recibiendo pedidos». */
    @Test fun `P1 me sature - la lectura de un intento que fallo no tapa la pausa que si funciono`() = runTest {
        val uber = CanalReparto(id = "u", proveedor = "UBER_EATS", pausado = false, pausadoHasta = null, estado = "ACTIVE")
        val enPausa = uber.copy(pausado = true, estado = "PAUSED")
        val vieja = CompletableDeferred<Unit>()
        val vm = armar()
        coEvery { repo.snoozeDelivery("u", 20) } returnsMany listOf(Result.failure(IOException("502")), Result.success(Unit))
        coEvery { repo.fetchDeliveryChannels() } coAnswers { vieja.await(); Result.success(listOf(uber)) }
        vm.pausarReparto(uber, 20); runCurrent()
        coEvery { repo.fetchDeliveryChannels() } returns Result.success(listOf(enPausa))
        vm.pausarReparto(uber, 20); runCurrent()
        vieja.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(enPausa), vm.canalesReparto.value)
    }

    /** r6 #3 y r7 #1: la lectura buena tarda y otra más nueva falla: la buena se tiraba. */
    @Test fun `P1 me sature - una lectura que falla no tira la que si contesto`() = runTest {
        val rappi = CanalReparto(id = "r", proveedor = "RAPPI", pausado = false, pausadoHasta = null, estado = "ACTIVE")
        val buena = CompletableDeferred<Unit>()
        val vm = armar()
        coEvery { repo.reanudarDelivery("r") } returns Result.success(Unit)
        coEvery { repo.snoozeDelivery("u", 20) } returns Result.success(Unit)
        coEvery { repo.fetchDeliveryChannels() } coAnswers { buena.await(); Result.success(listOf(rappi)) }
        vm.reanudarReparto(rappi); runCurrent()
        coEvery { repo.fetchDeliveryChannels() } returns sinInternet.map { emptyList() }
        vm.pausarReparto(rappi.copy(id = "u", proveedor = "UBER_EATS"), 20); runCurrent()
        buena.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(rappi), vm.canalesReparto.value)
    }

    /** r5 #6: uno que se dio de baja o que nunca terminó de conectarse no recibe pedidos. */
    @Test fun `P1 me sature - lo que no esta conectado no sale`() = runTest {
        val rappi = CanalReparto(id = "r", proveedor = "RAPPI", pausado = false, pausadoHasta = null, estado = "ACTIVE")
        val vm = armar()
        coEvery { repo.fetchDeliveryChannels() } returns Result.success(listOf(rappi, rappi.copy(id = "u", estado = "PENDING")))
        coEvery { repo.reanudarDelivery("r") } returns Result.success(Unit)
        vm.reanudarReparto(rappi); advanceUntilIdle()
        assertEquals(listOf(rappi), vm.canalesReparto.value)
    }

    /** r5 #4 y #5: la sesión que no se pudo renovar no salió de la tablet, y el nombre de la app es el de la ventana aunque la lista se vacíe. */
    @Test fun `P1 me sature - sin poder renovar la sesion dice sin conexion y de que app`() = runTest {
        val uber = CanalReparto(id = "u", proveedor = "UBER_EATS", pausado = false, pausadoHasta = null)
        val vm = armar() // la lista de canales está vacía
        coEvery { repo.snoozeDelivery("u", 20) } returns Result.failure(com.avoqado.pos.core.data.network.SesionSinRenovar("red:UnknownHostException"))
        vm.pausarReparto(uber, 20); advanceUntilIdle()
        coEvery { repo.snoozeDelivery("u", 20) } returns Result.failure(IllegalStateException("Sin sesión o sin sucursal"))
        vm.pausarReparto(uber, 20); advanceUntilIdle()
        assertEquals(listOf("Sin conexión: Uber Eats tiene que enterarse ahora. Inténtalo cuando regrese la red.", "Uber Eats. Sin sesión o sin sucursal"),
            vm.avisos.value.map { it.texto })
    }

    // MARK: - D1 «Cancelar pedido»

    private val cancelable = deUber().copy(orderId = "o1", canCancelDelivery = true)

    @Test fun `P1 cancelar - doble toque manda uno solo y sale del tablero aunque la relectura falle`() = runTest {
        val puerta = CompletableDeferred<Unit>()
        coEvery { repo.denyDeliveryOrder("o1", "TOO_BUSY", true) } coAnswers { puerta.await(); Result.success(Unit) }
        val vm = armar(comandas = listOf(cancelable, comanda("k2", 2_000)))
        val vieja = CompletableDeferred<Unit>()
        coEvery { repo.fetchOrders(any()) } coAnswers { vieja.await(); Result.success(listOf(cancelable, comanda("k2", 2_000))) }
        val sondeo = launch { vm.refrescar() } // salió antes de cancelar y la trae todavía
        runCurrent()
        vm.cancelarPedido("k1", "TOO_BUSY"); vm.cancelarPedido("k1", "TOO_BUSY"); runCurrent()
        assertEquals(setOf("k1"), vm.avisando.value)
        assertEquals("sin optimismo", listOf("k1", "k2"), vm.comandas.value.map { it.id })
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        puerta.complete(Unit); runCurrent()
        assertEquals("Pedido #k1 cancelado", vm.exito.value)
        assertEquals(listOf("k2"), vm.comandas.value.map { it.id })
        vieja.complete(Unit); sondeo.join(); advanceUntilIdle()
        assertEquals("una lectura vieja no la regresa", listOf("k2"), vm.comandas.value.map { it.id })
        assertEquals(emptySet<String>(), vm.avisando.value)
        coVerify(exactly = 1) { repo.denyDeliveryOrder(any(), any(), any()) }
    }

    @Test fun `P1 cancelar - sin respuesta no dice cancelado, y un no se dice con su texto`() = runTest {
        val vm = armar(comandas = listOf(cancelable))
        coEvery { repo.denyDeliveryOrder("o1", "OTHER", true) } returns Result.failure(Exception(TextosDeReparto.PEDIDO_SIN_CONFIRMAR))
        var alReleer: Set<String>? = null
        coEvery { repo.fetchOrders(any()) } coAnswers { alReleer = vm.avisando.value; Result.success(listOf(cancelable)) }
        vm.cancelarPedido("k1", "OTHER"); advanceUntilIdle()
        assertNull(vm.exito.value)
        assertEquals(AvisoDeCocina("#k1. ${TextosDeReparto.PEDIDO_SIN_CONFIRMAR}", esError = false), vm.avisos.value.firstOrNull())
        assertEquals("no se queda «Cancelando…» mientras relee", emptySet<String>(), alReleer)
        assertEquals(listOf("k1"), vm.comandas.value.map { it.id })
        coEvery { repo.denyDeliveryOrder("o1", "OTHER", true) } returns Result.failure(com.avoqado.pos.kds.data.KdsHttpException(409, "DELIVERY_OP_IN_PROGRESS", "Espera: se está marcando listo el pedido."))
        vm.cerrarAviso(); vm.cancelarPedido("k1", "OTHER"); advanceUntilIdle()
        assertEquals(AvisoDeCocina("#k1. Espera: se está marcando listo el pedido.", esError = true), vm.avisos.value.firstOrNull())
    }

    @Test fun `P1 cancelar - sin conexion, o si la comanda ya se fue, no manda nada`() = runTest {
        val vm = armar(comandas = listOf(cancelable))
        vm.cancelarPedido("otra", "OTHER"); advanceUntilIdle()
        assertEquals(TextosDeCocina.TERMINAR_CAMBIO, vm.avisos.value.firstOrNull()?.texto)
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.cerrarAviso(); vm.refrescar()
        vm.cancelarPedido("k1", "OTHER"); advanceUntilIdle()
        assertEquals("Sin conexión: Uber Eats tiene que enterarse ahora. Inténtalo cuando regrese la red.", vm.avisos.value.firstOrNull()?.texto)
        coVerify(exactly = 0) { repo.denyDeliveryOrder(any(), any(), any()) }
    }

    /** r6 #4: la sesión no se pudo renovar, y la relectura de en seguida sí contesta: se llevaba el aviso antes de que lo leyeran. */
    @Test fun `P1 cancelar pedido que no salio - el aviso se queda hasta que lo leen aunque vuelva la red`() = runTest {
        coEvery { repo.denyDeliveryOrder("o1", "OTHER", true) } returns Result.failure(Exception(TextosDeReparto.PEDIDO_SIN_CONEXION))
        val vm = armar(comandas = listOf(cancelable))
        vm.cancelarPedido("k1", "OTHER"); advanceUntilIdle()
        vm.refrescar(); advanceUntilIdle()
        assertEquals("#${cancelable.orderNumber}. ${TextosDeReparto.PEDIDO_SIN_CONEXION}", vm.avisos.value.single().texto)
    }

    // MARK: - Codex, código r2 (29-dic)

    private fun enDuda(id: String) = deUber(deUber().items.single().copy(canReportOutOfStock = false, lineActionState = "UNCERTAIN")).copy(id = id, orderNumber = id)

    /** r2 #3: con red lenta, la relectura de un «Listo» llega después que la de otro posterior y regresaba una comanda ya hecha. */
    @Test fun `P1 una lectura que salio antes que la que ya se ve no regresa una comanda terminada`() = runTest {
        val lote = CompletableDeferred<Unit>(); val vieja = CompletableDeferred<Unit>()
        coEvery { repo.bumpOrder("k1") } returns Result.success(null)
        coEvery { repo.bumpBatch(any()) } coAnswers { lote.await(); Result.success(1) }
        val vm = armar(comandas = listOf(deUber(), comanda("k2", 2_000)))
        var lecturas = 0
        coEvery { repo.fetchOrders(any()) } coAnswers {
            if (lecturas++ == 0) { vieja.await(); Result.success(listOf(comanda("k2", 2_000))) } else Result.success(emptyList())
        }
        vm.marcarTodasListas(); runCurrent() // contesta la de Uber: su relectura sale con k2 todavía pendiente, y tarda
        lote.complete(Unit); runCurrent() // contesta el lote: su relectura ya no trae nada
        vieja.complete(Unit); advanceUntilIdle()
        assertEquals(emptyList<String>(), vm.comandas.value.map { it.id })
    }

    /** r5 #3: la lectura que ya venía en camino contesta bien después de que una acción no salió: no prueba que la red volvió. */
    @Test fun `P1 una lectura que ya venia en camino no borra el aviso de una accion que no salio`() = runTest {
        val vieja = CompletableDeferred<Unit>()
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchOrders(any()) } coAnswers { vieja.await(); Result.success(listOf(deUber())) }
        val sondeo = launch { vm.refrescar() }; runCurrent()
        coEvery { repo.bumpOrder("k1") } returns Result.failure(IOException("timeout"))
        vm.listo("k1"); runCurrent()
        vieja.complete(Unit); sondeo.join(); advanceUntilIdle()
        assertEquals(listOf(AccionDeCocina.LISTO.sinRed), vm.avisos.value.map { it.texto })
        assertEquals(true, vm.sinConexion.value)
        vm.refrescar(); advanceUntilIdle()
        assertEquals("una que salió después sí", emptyList<String>(), vm.avisos.value.map { it.texto })
        assertEquals(false, vm.sinConexion.value)
    }

    /** r1 #7: con dos lecturas en camino, la vieja que se rinde volvía a poner «Sin conexión» encima de la nueva, que sí contestó. */
    @Test fun `P1 una lectura vieja que falla no dice sin conexion si otra mas nueva ya contesto`() = runTest {
        val vieja = CompletableDeferred<Unit>()
        val vm = armar()
        var n = 0
        coEvery { repo.fetchOrders(any()) } coAnswers {
            if (n++ == 0) { vieja.await(); sinInternet } else Result.success(listOf(comanda("k1", 1_000)))
        }
        val primera = launch { vm.refrescar() }; runCurrent()
        vm.refrescar(); runCurrent()
        vieja.complete(Unit); primera.join(); advanceUntilIdle()
        assertEquals(false, vm.sinConexion.value)
    }

    /** r2 #4: los avisos comparten una sola barra y el último borraba al anterior. */
    @Test fun `P1 marcar todas - si dos pedidos quedaron en duda se leen los dos, aunque ademas falle el lote`() = runTest {
        coEvery { repo.bumpOrder("k1") } returns Result.success(enDuda("k1"))
        coEvery { repo.bumpOrder("k3") } returns Result.success(enDuda("k3"))
        coEvery { repo.bumpBatch(any()) } coAnswers { delay(100); Result.failure(com.avoqado.pos.kds.data.KdsHttpException(400, null, "No se pudo.")) }
        val vm = armar(comandas = listOf(deUber(), comanda("k2", 2_000), deUber().copy(id = "k3", orderNumber = "k3", createdAt = 3_000)))
        vm.marcarTodasListas(); advanceUntilIdle()
        val textos = vm.avisos.value.map { it.texto }
        assertEquals(textos.toString(), listOf(true, true, true), listOf("#k1 · Uber Eats no ha confirmado" in textos[0], "#k3 · Uber Eats no ha confirmado" in textos[1], textos[2] == "No se pudo."))
        vm.marcarTodasListas(); advanceUntilIdle()
        assertEquals("el mismo no se repite ni borra los demás", textos, vm.avisos.value.map { it.texto })
        // r3 #6: ni lo borra otra cosa de la cocina que falle después.
        coEvery { repo.acceptDeliveryOrder(any()) } returns Result.failure(Exception("El plazo venció."))
        val porAceptar = vm.comandas.value.first()
        vm.acceptDeliveryOrder(porAceptar.id); advanceUntilIdle()
        val vencio = "#${porAceptar.orderNumber}. El plazo venció."
        assertEquals(textos + vencio, vm.avisos.value.map { it.texto })
        // r4 #5: «Entendido» quita el que se leyó y nada más, aunque el toque se repita antes de que la pantalla cambie.
        val leido = vm.avisos.value.first()
        vm.cerrarAviso(leido); vm.cerrarAviso(leido)
        assertEquals(textos.drop(1) + vencio, vm.avisos.value.map { it.texto })
    }

    /** r4 #4: juntos en un solo texto, el de «Deshacer» y el de «Sin conexión» ya no se quitaban cuando les tocaba. */
    @Test fun `P1 al volver la red solo se quita el aviso de conexion, y al cambiar de estacion solo el de Deshacer`() = runTest {
        val cocina = StationInfo(id = "st-cocina", name = "Cocina", hasKitchenDisplay = true)
        config = PrintConfig(stations = listOf(barra, cocina), version = "v1")
        coEvery { repo.fetchRecientes(any()) } returns Result.success(listOf(comanda("k7", 500)))
        val vm = armar(comandas = listOf(comanda("k1", 1_000)))
        vm.comandaDelDialogoSeFue()
        coEvery { repo.recall(any(), any()) } returns Result.failure(IOException("timeout"))
        vm.abrirRecientes(); advanceUntilIdle()
        vm.deshacer("k7"); advanceUntilIdle()
        assertEquals(listOf(TextosDeCocina.TERMINAR_CAMBIO, AccionDeCocina.DESHACER.sinRed), vm.avisos.value.map { it.texto })
        vm.refrescar(); advanceUntilIdle()
        assertEquals(listOf(TextosDeCocina.TERMINAR_CAMBIO), vm.avisos.value.map { it.texto })
        coEvery { repo.recall(any(), any()) } returns Result.failure(com.avoqado.pos.kds.data.KdsHttpException(409, null, "Ya se entregó."))
        vm.abrirRecientes(); advanceUntilIdle()
        vm.deshacer("k7"); advanceUntilIdle()
        assertEquals(listOf(TextosDeCocina.TERMINAR_CAMBIO, "Ya se entregó."), vm.avisos.value.map { it.texto })
        vm.elegirEstacion(cocina.id); advanceUntilIdle()
        assertEquals(listOf(TextosDeCocina.TERMINAR_CAMBIO), vm.avisos.value.map { it.texto })
    }

    /** r2 #5: se marcó lista, el cliente la canceló mientras tanto y el «Listo» falló: regresaba la copia vieja. */
    @Test fun `P1 listo que falla no regresa un pedido que el SERVIDOR ya no manda`() = runTest {
        val cierre = CompletableDeferred<Unit>()
        coEvery { repo.bumpOrder("k1") } coAnswers { cierre.await(); Result.failure(IOException("timeout")) }
        val vm = armar(comandas = listOf(deUber()))
        vm.listo("k1"); runCurrent()
        coEvery { repo.fetchOrders(any()) } returns Result.success(emptyList())
        vm.refrescar(); runCurrent()
        cierre.complete(Unit); advanceUntilIdle()
        assertEquals(emptyList<String>(), vm.comandas.value.map { it.id })
        assertEquals("nunca en silencio: aquí no se sabe si se canceló o se recorrió de página",
            "#k1. No se pudo confirmar «Listo». Revisa el tablero y «Recientes».", vm.avisos.value.single().texto)
        vm.refrescar(); advanceUntilIdle()
        assertEquals("aquí ya no se ve: que vuelva la red no lo quita", 1, vm.avisos.value.size)
    }

    /** r3 #4: que no esté en ESTA página no quiere decir que ya no exista: el error se tiene que leer. */
    @Test fun `P1 listo que falla despues de cambiar de pagina se dice, y no se cuela en la pagina nueva`() = runTest {
        val cierre = CompletableDeferred<Unit>()
        coEvery { repo.bumpOrder("k1") } coAnswers { cierre.await(); Result.failure(com.avoqado.pos.kds.data.KdsHttpException(409, null, "No se pudo.")) }
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchBoardPage("st-barra", 0, any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(deUber()), total = 101, nextOffset = 100))
        vm.refrescar(); runCurrent()
        vm.listo("k1"); runCurrent()
        coEvery { repo.fetchBoardPage("st-barra", 100, any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(comanda("k9", 9_000)), total = 101))
        vm.nextBoardPage(); runCurrent()
        cierre.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("k9"), vm.comandas.value.map { it.id })
        assertEquals("#k1. No se pudo.", vm.avisos.value.firstOrNull()?.texto)
    }

    /** r4 #3: el orden inverso: ya se había pedido la página 2, pero todavía se veía la 1. */
    @Test fun `P1 listo que falla con la siguiente pagina en camino tambien se dice`() = runTest {
        val cierre = CompletableDeferred<Unit>(); val segunda = CompletableDeferred<Unit>()
        coEvery { repo.bumpOrder("k1") } coAnswers { cierre.await(); Result.failure(com.avoqado.pos.kds.data.KdsHttpException(409, null, "No se pudo.")) }
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchBoardPage("st-barra", 0, any(), any()) } returns Result.success(KDSRepository.BoardPage(listOf(deUber()), total = 101, nextOffset = 100))
        vm.refrescar(); runCurrent()
        coEvery { repo.fetchBoardPage("st-barra", 100, any(), any()) } coAnswers { segunda.await(); Result.success(KDSRepository.BoardPage(listOf(comanda("k9", 9_000)), total = 101)) }
        vm.nextBoardPage(); runCurrent()
        vm.listo("k1"); runCurrent()
        segunda.complete(Unit); runCurrent()
        cierre.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("k9"), vm.comandas.value.map { it.id })
        assertEquals("#k1. No se pudo.", vm.avisos.value.single().texto)
    }

    /** r3 #5 y r4 #6: se advirtió de las papas, y al confirmar el agua ya estaba en duda en el tablero sin que nadie la viera en el diálogo. */
    @Test fun `P1 listo - la advertencia de un producto no calla la de otro`() = runTest {
        val papas = deUber().items.single().copy(canReportOutOfStock = false, lineActionState = "UNCERTAIN")
        val agua = papas.copy(id = "i-agua", productName = "Agua")
        val conLosDos = deUber().copy(items = listOf(papas, agua))
        coEvery { repo.bumpOrder("k1") } returns Result.success(conLosDos)
        val vm = armar(comandas = listOf(conLosDos))
        vm.listo("k1", advertidos = setOf(papas.id)); advanceUntilIdle()
        val texto = vm.avisos.value.single().texto
        assertTrue(texto, "Agua" in texto && "Papas" !in texto)
    }

    /**
     * r3 #3 y r4 #2: la lectura salió antes de quitar un producto y llega BUENA después de que la nueva falló. Trae una comanda que aquí no está:
     * entra. Pero no deshace lo que ya confirmó el SERVIDOR ni quita «Sin conexión».
     */
    @Test fun `P1 una lectura vieja que llega buena trae lo nuevo sin deshacer lo confirmado ni quitar Sin conexion`() = runTest {
        val vieja = CompletableDeferred<Unit>()
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Retirado(quitada.items.single())
        val disco = prefsEnDisco()
        val vm = armar(comandas = listOf(deUber(), comanda("k2", 2_000)), kdsPrefs = disco)
        coEvery { repo.fetchOrders(any()) } coAnswers { vieja.await(); Result.success(listOf(deUber(), comanda("k9", 9_000))) }
        val sondeo = launch { vm.refrescar() }; runCurrent()
        coEvery { repo.fetchOrders(any()) } returns sinInternet
        vm.noTengo("k1", "i-k1"); runCurrent()
        assertEquals(true, vm.sinConexion.value)
        vieja.complete(Unit); sondeo.join(); advanceUntilIdle()
        assertEquals("la comanda nueva se ve", listOf("k1", "k9"), vm.comandas.value.map { it.id })
        assertEquals("2026-12-29T18:00:00.000Z", vm.renglon("i-k1").removedAt)
        assertEquals("la última pregunta falló", true, vm.sinConexion.value)
        assertEquals("y la foto guarda lo mismo", listOf("2026-12-29T18:00:00.000Z", null), disco.foto("v1", "st-barra").orEmpty().map { it.items.single().removedAt })
        coEvery { repo.fetchOrders(any()) } returns Result.success(listOf(deUber()))
        vm.refrescar(); advanceUntilIdle()
        assertEquals("una que salió después ya manda sola", null, vm.renglon("i-k1").removedAt)
        assertEquals(false, vm.sinConexion.value)
    }

    /** r2 #6: tras una respuesta perdida se puede volver a pedir; la relectura del primer intento soltaba al segundo a medio camino. */
    @Test fun `P1 la relectura de un intento sin respuesta no suelta al que ya va en camino`() = runTest {
        val relectura = CompletableDeferred<Unit>(); val segundo = CompletableDeferred<Unit>()
        coEvery { repo.denyDeliveryOrder("o1", "OTHER", true) } returns Result.failure(Exception(TextosDeReparto.PEDIDO_SIN_CONFIRMAR))
        val vm = armar(comandas = listOf(cancelable))
        coEvery { repo.fetchOrders(any()) } coAnswers { relectura.await(); Result.success(listOf(cancelable)) }
        vm.cancelarPedido("k1", "OTHER"); runCurrent()
        assertEquals(emptySet<String>(), vm.avisando.value)
        coEvery { repo.denyDeliveryOrder("o1", "OTHER", true) } coAnswers { segundo.await(); Result.success(Unit) }
        vm.cancelarPedido("k1", "OTHER"); runCurrent()
        relectura.complete(Unit); runCurrent()
        assertEquals("sigue «Cancelando…»", setOf("k1"), vm.avisando.value)
        segundo.complete(Unit); advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.avisando.value)
    }

    @Test fun `P1 no tengo - la relectura de un intento sin respuesta no suelta al que ya va en camino`() = runTest {
        val relectura = CompletableDeferred<Unit>(); val segundo = CompletableDeferred<Unit>()
        coEvery { repo.noTengo("k1", "i-k1", null) } returns RetiroRespuesta.Incierto
        val vm = armar(comandas = listOf(deUber()))
        coEvery { repo.fetchOrders(any()) } coAnswers { relectura.await(); Result.success(listOf(deUber())) }
        vm.noTengo("k1", "i-k1"); runCurrent()
        coEvery { repo.noTengo("k1", "i-k1", 1) } coAnswers { segundo.await(); RetiroRespuesta.EnCurso("PENDING", 2, 9_000) }
        vm.noTengo("k1", "i-k1", 1); runCurrent()
        relectura.complete(Unit); runCurrent()
        assertEquals(setOf("i-k1"), vm.avisando.value)
        segundo.complete(Unit); advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.avisando.value)
    }

    /** r2 #9: con los datos del repartidor abiertos, otra pantalla terminó el pedido: seguían a la vista. */
    @Test fun `P1 repartidor - si el pedido se va del tablero se cierra y se dice`() = runTest {
        coEvery { repo.repartidor("k1") } returns EstadoRepartidor.Asignado(Repartidor("Juan"))
        val vm = armar(comandas = listOf(deUber()))
        vm.verRepartidor(deUber()); runCurrent()
        vm.refrescar(); runCurrent()
        assertEquals("mientras siga, no se cierra", "k1", vm.repartidor.value?.first?.id)
        coEvery { repo.fetchOrders(any()) } returns Result.success(emptyList())
        vm.refrescar(); advanceUntilIdle()
        assertNull(vm.repartidor.value)
        assertEquals(TextosDeCocina.TERMINAR_CAMBIO, vm.avisos.value.firstOrNull()?.texto)
    }
}

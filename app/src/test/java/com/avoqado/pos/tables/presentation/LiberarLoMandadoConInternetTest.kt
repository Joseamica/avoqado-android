package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.network.ForbiddenInterceptor
import com.avoqado.pos.core.data.sync.SyncIntentTypes
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.kds.data.KitchenPreparationRepository
import com.avoqado.pos.kds.domain.PreparationAction
import com.avoqado.pos.kds.domain.PreparationCounts
import com.avoqado.pos.kds.domain.PreparationLine
import com.avoqado.pos.kds.domain.PreparationPage
import com.avoqado.pos.kds.domain.PreparationPageResponse
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.ServiceCoursesRepository
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * hz:9a3fa1e1:D1: una ronda mandada CON internet deja su tiempo retenido en el SERVIDOR. Si después se cae la red, la hoja de liberar
 * decía «No hay productos con seguimiento…»: nadie había guardado esos productos en el aparato. La mesa y la preparación son las
 * reales; sólo la red (un interceptor) y la tabla de Room (un mapa) son de mentira.
 */
class LiberarLoMandadoConInternetTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val tabla = ConcurrentHashMap<String, CachedPayloadEntity>()
    private val pedidas = CopyOnWriteArrayList<Request>()
    @Volatile private var sucursal = "venue-1"
    @Volatile private var generacion = 1L
    /** Lo que contesta el SERVIDOR a `kds/preparation`: código y cuerpo, o sin red. */
    @Volatile private var contesta: (Request) -> Pair<Int, String> = { throw IOException("sin red") }

    private val storage = mockk<SecureStorage>(relaxed = true).also {
        every { it.venueId } answers { sucursal }
        every { it.generacion } answers { generacion }
        every { it.userId } returns "mesero"
        every { it.accessToken } returns "sesion-de-prueba"
    }
    private val outbox = mockk<SyncOutbox>(relaxed = true).also {
        every { it.acks } returns MutableSharedFlow()
        every { it.pendingCount } returns MutableStateFlow(0)
    }
    private val dao = mockk<CachedPayloadDao>(relaxed = true).also {
        coEvery { it.get(any()) } answers { tabla[firstArg<String>()] }
        coEvery { it.upsert(any()) } answers { firstArg<CachedPayloadEntity>().let { fila -> tabla[fila.cacheKey] = fila } }
        coEvery { it.upsertAll(any()) } answers { firstArg<List<CachedPayloadEntity>>().forEach { fila -> tabla[fila.cacheKey] = fila } }
        coEvery { it.preparationSnapshots(any(), any()) } answers { secondArg<List<String>>().mapNotNull { llave -> tabla[llave] } }
    }
    private val client = OkHttpClient.Builder().addInterceptor { cadena ->
        val (codigo, cuerpo) = if ("/kds/preparation" in cadena.request().url.encodedPath) {
            pedidas += cadena.request()
            contesta(cadena.request())
        } else throw IOException("sin red")
        Response.Builder().request(cadena.request()).protocol(Protocol.HTTP_1_1).code(codigo).message("").body(cuerpo.toResponseBody()).build()
    }.build()
    private val preparacion = KitchenPreparationRepository(storage, client, dao,
        mockk<SyncIntentDao>(relaxed = true).also { coEvery { it.preparationStatuses(any(), any()) } returns emptyList() },
        outbox, mockk<RoleManager>(relaxed = true).also { every { it.hasVenuePermission(any()) } returns true })

    private fun admite(venue: String, si: Boolean = true) {
        tabla["preparation_capabilities:$venue"] = CachedPayloadEntity("preparation_capabilities:$venue", venue, """{"version":1,"enabled":$si}""", 1)
    }

    private val postres = ServiceCourseSnapshot("desserts", "Postres", "STANDARD", preparationVersion = 1)
    private fun renglon(n: Int, curso: ServiceCourseSnapshot? = postres) =
        OrderDetailItem(id = "item-$n", productId = "p$n", productName = "Postre $n", course = "Postres", serviceCourse = curso, externalId = "sync:r:$n")
    private fun retenido(n: Int) = PreparationLine(id = "linea-$n", orderId = "o1", orderItemId = "item-$n", externalId = "sync:r:$n",
        sourceKey = "round:r:cocina", stationId = "cocina", productName = "Postre $n", quantity = 1, serviceCourse = postres,
        preparation = PreparationCounts(HELD = 1))
    private fun pagina(filas: List<PreparationLine>, total: Int = filas.size, siguiente: String? = null) = 200 to Json.encodeToString(
        PreparationPageResponse.serializer(), PreparationPageResponse(PreparationPage(1, filas, total, siguiente != null, siguiente)))

    @Volatile private var cuenta = OrderDetail(id = "o1", orderNumber = "ORD-1", items = listOf(renglon(1), renglon(2)))

    private fun mesa(): TableOrderViewModel {
        val repository = mockk<TableServiceRepository>(relaxed = true)
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        coEvery { repository.getOrderDetail(any(), any()) } answers { Result.success(cuenta) }
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true)
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.sinRespuesta } returns MutableStateFlow(false)
        val sesion = TableSession()
        sesion.start(TableSession.Active(tableId = "t1", tableNumber = "5", areaName = null, orderId = "o1", orderNumber = "ORD-1",
            version = 3, totalCents = 0, mode = TableSession.Mode.ORDERING))
        return TableOrderViewModel(repository = repository, tableSession = sesion, printConfigRepository = mockk(relaxed = true),
            comandaPrinter = mockk(relaxed = true), printerService = mockk(relaxed = true), secureStorage = storage, syncOutbox = outbox,
            productsRepository = mockk(relaxed = true), connectivityMonitor = connectivity, timeEntryRepository = mockk(relaxed = true),
            comandaDispatcher = mockk(relaxed = true), comandasPendientesStore = mockk(relaxed = true),
            serviceCoursesRepository = ServiceCoursesRepository(storage, client, mockk(relaxed = true), preparacion))
    }

    private fun espera(que: String, listo: () -> Boolean) {
        val limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!listo()) { assertTrue(que, System.nanoTime() < limite); Thread.sleep(5) }
    }
    /** Da tiempo a una petición que NO debería salir. */
    private fun nadaMas(cuantas: Int) { Thread.sleep(300); assertEquals(cuantas, pedidas.size) }
    private fun guardada(orden: String = "o1", cursor: String = "") = tabla["preparation_page:venue-1:$orden:$cursor"]

    @Test fun `lo mandado con internet se libera despues sin internet`() = runBlocking {
        admite("venue-1")
        contesta = { pagina(listOf(retenido(1), retenido(2))) }
        mesa().loadCheck()
        espera("la mesa no guardó la preparación de su cuenta") { guardada() != null }

        contesta = { throw IOException("sin red") }
        val hoja = preparacion.page("venue-1", "o1") // lo que pide la hoja: sin red contesta con lo guardado
        assertEquals(listOf("Postre 1", "Postre 2"), hoja.items.map { it.productName })
        assertEquals(PreparationCounts(PENDING = 1), preparacion.act("venue-1", listOf(hoja.items[0]), PreparationAction.RELEASE, 1).single().preparation)
        coVerify(exactly = 1) { outbox.enqueue("venue-1", SyncIntentTypes.KDS_ITEM_PROGRESS, any(), any(), any(), any(), any(), any()) }
        assertNull("«Más › Servicio y entregas» no se llena con lo de una mesa", preparacion.savedPage("venue-1"))
    }

    @Test fun `releer la misma cuenta no vuelve a pedir, una ronda nueva si`() {
        admite("venue-1")
        contesta = { pagina(listOf(retenido(1), retenido(2))) }
        val vm = mesa()
        vm.loadCheck()
        espera("no se guardó") { guardada() != null }
        repeat(5) { vm.loadCheck() }
        nadaMas(1)
        cuenta = cuenta.copy(items = cuenta.items + renglon(3))
        contesta = { pagina(listOf(retenido(1), retenido(2), retenido(3))) }
        vm.loadCheck()
        espera("la ronda nueva no se guardó") { "linea-3" in guardada()!!.json }
        assertEquals(2, pedidas.size)
        assertEquals("un 403 no abre el PIN de gerente", "1", pedidas.last().header(ForbiddenInterceptor.BACKGROUND_HEADER))
    }

    @Test fun `una cuenta de mas de 50 productos se guarda entera`() {
        admite("venue-1")
        contesta = { if (it.url.queryParameter("cursor") == "linea-50") pagina((51..60).map(::retenido), 60) else pagina((1..50).map(::retenido), 60, "linea-50") }
        mesa().loadCheck()
        espera("faltó la segunda página") { guardada(cursor = "linea-50") != null }
        assertNotNull(guardada())
        nadaMas(2)
    }

    @Test fun `sin preparacion por producto no hay ninguna peticion`() {
        contesta = { pagina(emptyList()) }
        admite("venue-1", si = false)
        mesa().loadCheck()
        admite("venue-1")
        cuenta = cuenta.copy(items = listOf(renglon(1, postres.copy(preparationVersion = null)), renglon(2, null)))
        mesa().loadCheck()
        nadaMas(0)
    }

    @Test fun `un 403 no insiste y un corte se reintenta con la siguiente lectura, los dos sin aviso`() {
        admite("venue-1")
        val vm = mesa()
        contesta = { throw IOException("se cortó") }
        vm.loadCheck()
        espera("no pidió") { pedidas.size == 1 }
        nadaMas(1)
        assertNotNull("la mesa sigue con su cuenta", vm.check.value)
        contesta = { 403 to """{"error":"Forbidden"}""" }
        vm.loadCheck()
        espera("no reintentó tras el corte") { pedidas.size == 2 }
        nadaMas(2)
        repeat(3) { vm.loadCheck() }
        nadaMas(2)
        assertNull(preparacion.notice.value)
        assertNull(guardada())
    }

    @Test fun `al salir de la mesa se termina de guardar`() {
        admite("venue-1")
        val viaja = CountDownLatch(1); val llega = CountDownLatch(1)
        contesta = { viaja.countDown(); llega.await(5, TimeUnit.SECONDS); pagina(listOf(retenido(1), retenido(2))) }
        val vm = mesa()
        vm.loadCheck()
        assertTrue("no pidió", viaja.await(5, TimeUnit.SECONDS))
        vm.viewModelScope.cancel()
        llega.countDown()
        espera("salir de la mesa perdió la preparación") { guardada() != null }
    }

    @Test fun `si cambia la sucursal o la persona a media peticion no se guarda`() {
        for (cambio in listOf({ sucursal = "venue-2" }, { generacion++; Unit })) {
            sucursal = "venue-1"; pedidas.clear(); admite("venue-1")
            val viaja = CountDownLatch(1); val llega = CountDownLatch(1)
            contesta = { viaja.countDown(); llega.await(5, TimeUnit.SECONDS); pagina(listOf(retenido(1), retenido(2))) }
            mesa().loadCheck()
            assertTrue("no pidió", viaja.await(5, TimeUnit.SECONDS))
            cambio()
            llega.countDown()
            nadaMas(1)
            assertTrue(tabla.keys.none { it.startsWith("preparation_page:") || it.startsWith("preparation:") })
        }
    }

    @Test fun `lo guardado hace mas de 7 dias se limpia una vez por arranque, y sin estorbar`() = runBlocking {
        admite("venue-1")
        val pasos = CopyOnWriteArrayList<String>()
        coEvery { dao.avancesSinResolver() } returns listOf("""{"orderId":"o9","items":[{"id":"linea-9"},{"externalId":"sync:r:8"}]}""")
        coEvery { dao.purgarPreparacionVieja(any(), any()) } answers {
            assertEquals(listOf("linea-9", "sync:r:8"), secondArg<List<String>>())
            pasos += if (guardada() == null) "antes de guardar" else "después de guardar"
            assertEquals(7.0, (System.currentTimeMillis() - firstArg<Long>()) / 86_400_000.0, 0.01)
            throw IllegalStateException("disco ocupado")
        }
        assertEquals("sin red no se guardó nada nuevo", false, preparacion.guardarParaSinRed("venue-1", "o1"))
        assertEquals(emptyList<String>(), pasos)
        contesta = { pagina(listOf(retenido(1))) }
        repeat(3) { assertEquals(true, preparacion.guardarParaSinRed("venue-1", "o1")) }
        assertEquals(listOf("después de guardar"), pasos)
    }

    @Test fun `una cuenta cuyo guardado se borro por viejo se vuelve a guardar al abrirla con internet`() = runBlocking {
        admite("venue-1")
        contesta = { pagina(listOf(retenido(1), retenido(2))) }
        mesa().loadCheck()
        espera("no se guardó") { guardada() != null }
        tabla.keys.removeIf { it.startsWith("preparation:") || it.startsWith("preparation_page:") } // lo que hace la limpieza

        contesta = { throw IOException("sin red") }
        assertTrue("borrado y sin red: no hay qué enseñar", runCatching { preparacion.page("venue-1", "o1") }.isFailure)
        mesa().loadCheck()
        espera("no lo intentó") { pedidas.size == 3 }

        contesta = { pagina(listOf(retenido(1), retenido(2))) }
        mesa().loadCheck()
        espera("no se volvió a guardar") { guardada() != null }
        contesta = { throw IOException("sin red") }
        assertEquals(listOf("Postre 1", "Postre 2"), preparacion.page("venue-1", "o1").items.map { it.productName })
    }
}

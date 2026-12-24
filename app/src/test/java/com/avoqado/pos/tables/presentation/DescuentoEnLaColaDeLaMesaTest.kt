package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.core.data.sync.SyncOutbox
import com.avoqado.pos.core.data.sync.TrabajoSinResolver
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.printing.routing.PrintConfig
import com.avoqado.pos.printing.routing.PrintConfigRepository
import com.avoqado.pos.tables.data.Aplicado
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.TableRoundDraftStore
import com.avoqado.pos.tables.data.TableServiceRepository
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import com.avoqado.pos.tables.domain.botonDelDescuento
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * hz:a3cf9914:D15: mientras una cortesía (o un descuento de la lista) espera en la cola, su renglón en «Disponibles» dice «Se aplicará al
 * sincronizar» y no se vuelve a tocar. Sale de la cola guardada, así que sigue ahí si se cierra la app, y se suelta hasta que la cuenta ya se
 * releyó (o enseguida, si el SERVIDOR la rechazó).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DescuentoEnLaColaDeLaMesaTest {
    @get:Rule val main = MainDispatcherRule()
    private val repository = mockk<TableServiceRepository>(relaxed = true)
    private val outbox = mockk<SyncOutbox>(relaxed = true)
    private val session = TableSession()
    private val acks = MutableSharedFlow<SyncAck>(extraBufferCapacity = 4)
    /** La cola guardada: fila → (cuenta, descuento). */
    private val cola = linkedMapOf<String, Pair<String, String>>()

    private fun detalle(vararg renglones: String) = OrderDetail(id = "o1", orderNumber = "ORD-1", total = 100.0, version = 3,
        items = renglones.map { OrderDetailItem(id = it, productName = it, quantity = 1, unitPrice = 50.0, total = 50.0) })

    private fun vm(provisional: Boolean = false, orden: String = "o1"): TableOrderViewModel {
        every { repository.tables } returns MutableStateFlow(emptyList())
        every { repository.ownership } returns MutableStateFlow(TableServiceRepository.TableOwnership())
        every { outbox.acks } returns acks
        every { outbox.pendingCount } returns MutableStateFlow(0)
        coEvery { outbox.trabajoSinResolverDeLaOrden(any(), any()) } returns TrabajoSinResolver(0, 0, emptySet(), 0)
        coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } returns emptyList()
        coEvery { outbox.descuentosEnLaCola("v1", any()) } answers {
            cola.filterValues { it.first in secondArg<Set<String>>() }.mapValues { it.value.second }
        }
        val config = mockk<PrintConfigRepository>(relaxed = true)
        every { config.getCurrentConfig() } returns PrintConfig()
        val red = mockk<ConnectivityMonitor>(relaxed = true)
        every { red.isConnected } returns MutableStateFlow(true)
        every { red.sinRespuesta } returns MutableStateFlow(false)
        session.start(TableSession.Active("t1", "5", "Patio", orden, "ORD-1", 3, 10000, TableSession.Mode.ORDERING, isProvisional = provisional,
            localOrderId = orden.takeIf { provisional }))
        return TableOrderViewModel(repository, session, config, mockk(relaxed = true), mockk(relaxed = true),
            mockk<SecureStorage>(relaxed = true).also {
                every { it.venueId } returns "v1"
                every { it.venuePermissions } returns listOf("discounts:apply")
            }, outbox, mockk(relaxed = true), red, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            draftStore = TableRoundDraftStore(java.nio.file.Files.createTempDirectory("descuento-en-cola").toFile()))
    }

    private fun sinInternet() {
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } answers {
            cola["i${cola.size + 1}"] = secondArg<String>() to thirdArg()
            Result.success(Aplicado.AL_SINCRONIZAR)
        }
    }

    private fun acuse(id: String, estado: String, result: JsonObject? = buildJsonObject { put("orderId", "o1") }) = SyncAck(id, estado, result = result)
    private fun TableOrderViewModel.enCola() = descuentosEnLaCola.value?.values.orEmpty().toList()
    private fun prueba(vm: () -> TableOrderViewModel, cuerpo: suspend TestScope.(TableOrderViewModel) -> Unit) = runTest {
        val s = vm()
        try { cuerpo(s) } finally { s.viewModelScope.cancel() }
    }

    @Test fun `P1 dada sin internet - su renglon queda en la cola antes de soltar Aplicando, y los demas no`() = prueba(::vm) { s ->
        sinInternet(); s.loadCheck(); advanceUntilIdle()
        val relectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } coAnswers { relectura.await() } // SERVIDOR colgado: la relectura tarda
        s.applyDiscount("casa"); runCurrent()
        assertEquals("casa", s.botonEnCurso.value)
        assertEquals("se sabe desde antes de que la relectura se rinda", listOf("casa"), s.enCola())
        assertEquals(SE_APLICARA_AL_SINCRONIZAR, s.actionMessage.value)
        relectura.complete(Result.failure(IOException("colgado"))); advanceUntilIdle()
        assertEquals(null, s.botonEnCurso.value)
        assertEquals(listOf("casa"), s.enCola())
    }

    @Test fun `P1 con el disco lento - Aplicando no se suelta antes de que su renglon ya diga que espera`() = prueba(::vm) { s ->
        sinInternet(); s.loadCheck(); advanceUntilIdle()
        val disco = CompletableDeferred<Unit>()
        coEvery { outbox.descuentosEnLaCola("v1", any()) } coAnswers { disco.await(); cola.mapValues { it.value.second } }
        s.applyDiscount("casa"); runCurrent()
        assertEquals("soltarlo aquí deja «Aplicar» prendido y otro toque", "casa", s.botonEnCurso.value)
        disco.complete(Unit); advanceUntilIdle()
        assertEquals(null, s.botonEnCurso.value)
        assertEquals(listOf("casa"), s.enCola())
    }

    @Test fun `P1 se cerro la app con la cortesia en la cola - al reabrir la mesa sigue ahi, con y sin internet`() {
        for (hayRed in listOf(true, false)) {
            cola.clear(); cola["i1"] = "o1" to "casa"; cola["i2"] = "otra" to "d-de-otra-mesa"
            prueba(::vm) { s ->
                coEvery { repository.getOrderDetail(any(), any()) } returns if (hayRed) Result.success(detalle("r1")) else Result.failure(IOException("sin red"))
                s.loadCheck(); advanceUntilIdle()
                assertEquals("hayRed=$hayRed", listOf("casa"), s.enCola())
            }
        }
    }

    @Test fun `P1 el acuse la saca de la cola, pero el renglon se suelta hasta que la cuenta ya se releyo`() = prueba(::vm) { s ->
        cola["i1"] = "o1" to "casa"
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("r1"))
        s.loadCheck(); advanceUntilIdle(); assertEquals(listOf("casa"), s.enCola())
        val relectura = CompletableDeferred<Result<OrderDetail>>()
        coEvery { repository.getOrderDetail(any(), any()) } coAnswers { relectura.await() }
        cola.remove("i1"); acks.emit(acuse("i1", "ACKED")); runCurrent()
        assertEquals("la cuenta en pantalla todavía es la de antes", listOf("casa"), s.enCola())
        relectura.complete(Result.success(detalle("r1"))); advanceUntilIdle()
        assertEquals(emptyList<String>(), s.enCola())
    }

    @Test fun `el SERVIDOR la rechazo - se puede volver a dar enseguida, y la otra sigue esperando`() = prueba(::vm) { s ->
        cola["i1"] = "o1" to "casa"; cola["i2"] = "o1" to "d10"
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        s.loadCheck(); advanceUntilIdle(); assertEquals(listOf("casa", "d10"), s.enCola())
        cola.remove("i1"); acks.emit(acuse("i1", "REJECTED", result = null)); advanceUntilIdle()
        assertEquals(listOf("d10"), s.enCola())
    }

    @Test fun `mesa abierta sin internet - tambien, y lo que veia es la ronda que sigue en la cola`() = prueba({ vm(provisional = true, orden = "L-1") }) { s ->
        sinInternet()
        val vistos = mutableListOf<List<String>>()
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), capture(vistos)) } answers {
            cola["i1"] = secondArg<String>() to thirdArg(); Result.success(Aplicado.AL_SINCRONIZAR)
        }
        s.addProduct(Product(id = "p", name = "Agua", priceValue = 30.0)); s.sendRound(); advanceUntilIdle()
        s.applyDiscount("casa"); advanceUntilIdle()
        assertEquals(listOf("casa"), s.enCola())
        assertEquals(s.queued.value.map { it.externalId }, vistos.single())
        assertTrue(vistos.single().toString(), vistos.single().single().startsWith("sync:"))
    }

    @Test fun `P1 viajan los renglones que se veian al TOCAR, no los que llegaron mientras contestaba el SERVIDOR`() = prueba(::vm) { s ->
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("agua", "tacos"))
        val vistos = mutableListOf<List<String>>()
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), capture(vistos)) } returns Result.success(Aplicado.AL_SINCRONIZAR)
        s.loadCheck(); advanceUntilIdle()
        s.applyDiscount("casa")
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("agua", "tacos", "ronda-de-otra-caja"))
        s.loadCheck(); advanceUntilIdle()
        assertEquals(listOf(listOf("agua", "tacos")), vistos)
    }

    @Test fun `cambiar de mesa no arrastra lo de la anterior`() = prueba(::vm) { s ->
        cola["i1"] = "o1" to "casa"
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.failure(IOException("sin red"))
        s.loadCheck(); advanceUntilIdle(); assertEquals(listOf("casa"), s.enCola())
        session.start(session.current()!!.copy(orderId = "o2", tableId = "t2"))
        s.loadCheck(); advanceUntilIdle()
        assertEquals(emptyList<String>(), s.enCola())
    }

    /** El disco contesta cuando la prueba quiere, con lo que traía al EMPEZAR a leer. */
    private fun discoLento(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { disco ->
        coEvery { outbox.descuentosEnLaCola("v1", any()) } coAnswers {
            val leido = cola.filterValues { it.first in secondArg<Set<String>>() }.mapValues { it.value.second }
            disco.await(); leido
        }
    }

    // Codex r1 #2: la lectura vieja del disco volvía a poner lo que el SERVIDOR ya había rechazado, y el renglón se quedaba trabado.
    @Test fun `el rechazo llega con una lectura del disco en camino - no revive`() = prueba(::vm) { s ->
        cola["i1"] = "o1" to "casa"
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("r1"))
        val disco = discoLento()
        s.loadCheck(); runCurrent()
        cola.remove("i1"); acks.emit(acuse("i1", "REJECTED", result = null)); runCurrent()
        disco.complete(Unit); advanceUntilIdle()
        assertEquals(emptyList<String>(), s.enCola())
    }

    @Test fun `el acuse llega con una lectura del disco en camino - espera la relectura y se suelta`() = prueba(::vm) { s ->
        cola["i1"] = "o1" to "casa"
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("r1"))
        val disco = discoLento()
        s.loadCheck(); runCurrent()
        cola.remove("i1"); acks.emit(acuse("i1", "ACKED")); runCurrent()
        disco.complete(Unit); advanceUntilIdle()
        assertEquals(emptyList<String>(), s.enCola())
    }

    // Codex r1 #3: en una mesa abierta sin internet «Aplicando…» se soltaba antes de leer la cola.
    @Test fun `mesa abierta sin internet con el disco lento - Aplicando no se suelta antes`() = prueba({ vm(provisional = true, orden = "L-1") }) { s ->
        sinInternet(); s.loadCheck(); advanceUntilIdle()
        val disco = discoLento()
        s.applyDiscount("casa"); runCurrent()
        assertEquals("casa", s.botonEnCurso.value)
        disco.complete(Unit); advanceUntilIdle()
        assertEquals(null, s.botonEnCurso.value); assertEquals(listOf("casa"), s.enCola())
    }

    @Test fun `al abrir la mesa, mientras no se lee la cola no se puede tocar ninguno`() = prueba(::vm) { s ->
        cola["i1"] = "o1" to "casa"
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("r1"))
        val disco = discoLento()
        s.loadCheck(); runCurrent()
        assertEquals("la cuenta ya se ve; la cola, todavía no", null, s.descuentosEnLaCola.value)
        disco.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("casa"), s.enCola())
    }

    @Test fun `la cola no se puede leer - no traba la hoja, el envio la revisa otra vez`() = prueba(::vm) { s ->
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("r1"))
        coEvery { outbox.descuentosEnLaCola("v1", any()) } throws IOException("disco")
        s.loadCheck(); advanceUntilIdle()
        assertEquals(emptyMap<String, String>(), s.descuentosEnLaCola.value)
    }

    // Codex r1 #1: con «Pedir motivo», otra caja agregó un producto mientras el MESERO elegía el motivo.
    @Test fun `con motivo viajan los renglones del primer toque, no los que llegaron detras del dialogo`() = prueba(::vm) { s ->
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("agua", "tacos"))
        val vistos = mutableListOf<List<String>>()
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), capture(vistos)) } returns Result.success(Aplicado.AL_SINCRONIZAR)
        s.loadCheck(); advanceUntilIdle()
        val alTocar = s.renglonesALaVista()
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("agua", "tacos", "de-otra-caja"))
        s.loadCheck(); advanceUntilIdle()
        s.applyDiscount("casa", loQueVe = alTocar); advanceUntilIdle()
        assertEquals(listOf(listOf("agua", "tacos")), vistos)
    }

    // Auditoría r2 #1: la ronda que dice «Enviando…» ya la mandó el mesero; si se rinde, entra a la cola antes que la cortesía.
    @Test fun `con la ronda todavia Enviando, la cortesia tambien cubre esos renglones`() = prueba(::vm) { s ->
        coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("agua"))
        val colgado = CompletableDeferred<Unit>()
        val ronda = mutableListOf<List<com.avoqado.pos.tables.data.AddOrderItemRequest>>()
        coEvery { repository.addRound(any(), any(), capture(ronda), any()) } coAnswers { colgado.await(); Result.failure(IOException("colgado")) }
        val vistos = mutableListOf<List<String>>()
        coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), capture(vistos)) } returns Result.success(Aplicado.AL_SINCRONIZAR)
        s.loadCheck(); advanceUntilIdle()
        s.addProduct(Product(id = "tacos", name = "Tacos", priceValue = 50.0)); s.sendRound(); runCurrent()
        s.applyDiscount("casa"); runCurrent()
        assertEquals(listOf(listOf("agua") + ronda.first().map { it.externalId!! }), vistos.map { it.distinct() })
        assertTrue(ronda.first().isNotEmpty())
        colgado.complete(Unit); advanceUntilIdle()
    }

    // Auditoría r2 #3: el envío sobrevive a la pantalla (barra de abajo), pero la pantalla cerrada ya no toca la cuenta abierta.
    // hz:dcc82294:D4: también con «Aplicar» un cobro por servicio.
    @Test fun `una pantalla cerrada no relee la cuenta cuando termina su envio`() {
        val envios = listOf<Pair<String, (TableOrderViewModel) -> Unit>>("casa" to { it.applyDiscount("casa") }, "servicio:o1" to { it.applyServiceCharge("servicio") })
        for ((boton, tocar) in envios) prueba(::vm) { s ->
            coEvery { repository.getOrderDetail(any(), any()) } returns Result.success(detalle("agua"))
            s.loadCheck(); advanceUntilIdle()
            val colgado = CompletableDeferred<Unit>()
            val envio: suspend () -> Result<Aplicado> = {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { colgado.await() }; Result.success(Aplicado.AHORA)
            }
            coEvery { repository.applyOrderDiscount(any(), any(), any(), any(), any(), any()) } coAnswers { envio() }
            coEvery { repository.applyServiceCharge(any(), any(), any(), any()) } coAnswers { envio() }
            tocar(s); runCurrent()
            assertEquals(boton, s.botonEnCurso.value)
            s.viewModelScope.cancel()
            session.start(session.current()!!.copy(serviceChargeCents = 700)) // la pantalla nueva ya leyó su cargo por servicio
            colgado.complete(Unit); advanceUntilIdle()
            assertEquals(boton, 700, session.current()!!.serviceChargeCents)
        }
    }

    @Test fun `el boton dice que espera y no deja tocarlo, los demas si`() {
        assertEquals(SE_APLICARA_AL_SINCRONIZAR to false, botonDelDescuento("casa", setOf("casa"), null, false))
        assertEquals("Aplicar" to true, botonDelDescuento("d10", setOf("casa"), null, false))
        assertEquals("Aplicando…" to false, botonDelDescuento("casa", emptySet(), "casa", false))
        assertEquals("Aplicar" to false, botonDelDescuento("d10", emptySet(), "casa", false))
        assertEquals("sin leer la cola todavía", "Aplicar" to false, botonDelDescuento("casa", null, null, false))
        assertEquals("validando un cupón", "Aplicar" to false, botonDelDescuento("casa", emptySet(), null, true))
    }

    @Test fun `la hoja usa ese boton y guarda los renglones al tocar, antes del motivo`() {
        val pantalla = java.io.File("src/main/java/com/avoqado/pos/tables/presentation/TableOrderScreen.kt").readText()
        assertTrue(pantalla.contains("botonDelDescuento(d.id, enLaCola, enCurso, aplicandoCupon)"))
        assertTrue(pantalla.contains("descuentoDeMesaEsperandoMotivo = Triple(id, pide, viewModel.renglonesALaVista())"))
        assertTrue(pantalla.contains("viewModel.applyDiscount(id, pideAprobacion = pide, motivo = motivo, loQueVe = vistos)"))
    }
}

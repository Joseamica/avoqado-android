package com.avoqado.pos.core.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.local.database.CachedPayloadEntity
import com.avoqado.pos.core.data.local.database.SyncIntentDao
import com.avoqado.pos.core.data.local.database.SyncIntentEntity
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.util.ConnectivityMonitor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * na31f0d7 (tarjeta de la nube, 17-nov; ensayo B1 del 16-nov): la pantalla de cocina marca LISTO sin internet. Al volver la red,
 * la marca (`KDS_ITEM_PROGRESS`) sale, pero el SERVIDOR todavía no tiene la comanda que mandó la OTRA caja y contesta «reintenta»
 * (`PREPARATION_DEPENDENCY_PENDING`). La cola deja la marca pendiente y espera «el próximo disparador»: ya no hay reconexión ni
 * nada nuevo que encolar, así que el siguiente es el reloj de seguridad de 5 min. En el ensayo: LISTO en el servidor ~4 min tarde.
 *
 * Un «reintenta» del servidor es transitorio por definición: la cola vuelve a intentar sola en segundos, no en minutos.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SyncOutboxReintentoCortoTest {
    private val dao = mockk<SyncIntentDao>(relaxed = true)
    private val api = mockk<ApiService>(relaxed = true)
    init { vincularCallFixtureQ16(api) }
    private var marca = SyncIntentEntity("listo-1", "v1", "staff", 1, SyncIntentTypes.KDS_ITEM_PROGRESS, """{"externalId":"sync:r:0"}""", createdAt = 1)

    /** hz:fa9f0001:D3: el token sigue ligado a la sucursal anterior (cambio de sucursal cuya liga no salió). */
    private var porLigar = false

    private val connectivity = mockk<ConnectivityMonitor>()

    private fun subject(bandera: Boolean = true): SyncOutbox {
        every { connectivity.isConnected } returns MutableStateFlow(true)
        every { connectivity.isServerReachable } returns MutableStateFlow(bandera)
        coEvery { dao.pendingFifo("v1", any()) } answers { if (marca.status == "PENDING") listOf(marca) else emptyList() }
        val drawer = mockk<CashDrawerRepository>()
        coEvery { drawer.sincronizarCajonPrimero() } returns true
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns "d1"
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val storage = mockk<SecureStorage>(relaxed = true)
        every { storage.venueId } returns "v1"
        every { storage.isLoggedIn } returns true
        every { storage.sucursalPorLigar() } answers { porLigar }
        val cached = mockk<CachedPayloadDao>()
        coEvery { cached.get("preparation_capabilities:v1") } returns
            CachedPayloadEntity("preparation_capabilities:v1", "v1", """{"version":1,"enabled":true,"replayLaneVersion":1}""", 1)
        coEvery { dao.pendingFifoLane("v1", false, any()) } returns emptyList()
        coEvery { dao.pendingFifoLane("v1", true, any()) } answers { if (marca.status == "PENDING") listOf(marca) else emptyList() }
        coEvery { dao.resolve(any(), any(), any(), any(), any()) } answers { marca = marca.copy(status = arg(1)); Unit }
        return SyncOutbox(dao, api, connectivity, storage, drawer, context, cached).also {
            SyncOutbox::class.java.getDeclaredField("activeVenueId").apply { isAccessible = true }.set(it, "v1")
        }
    }

    @Test fun `P1 un reintenta del servidor sobre la marca LISTO se vuelve a intentar en menos de un minuto`() = runTest {
        val cola = subject()
        cola.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        coEvery { api.syncIntents("v1", any(), any()) } returnsMany listOf(
            SyncIntentsResponse(data = listOf(SyncAck("listo-1", "RETRY", "PREPARATION_DEPENDENCY_PENDING", "Falta la comanda"))),
            SyncIntentsResponse(data = listOf(SyncAck("listo-1", "ACKED"))),
        )
        try {
            cola.replayNow("v1") // vuelve la red: sale la marca y el servidor dice «reintenta»
            coVerify(exactly = 1) { api.syncIntents("v1", any(), any()) }
            assertEquals("PENDING", marca.status)

            advanceTimeBy(1_000); runCurrent()
            coVerify(exactly = 1) { api.syncIntents("v1", any(), any()) } // sin bucle caliente

            advanceTimeBy(60_000); runCurrent()
            coVerify(exactly = 2) { api.syncIntents("v1", any(), any()) }
            assertEquals("ACKED", marca.status)
        } finally { cola.stop() }
    }

    /**
     * hz:f9598584:D1 (Codex r1 #1): el SERVIDOR rechaza la ronda y su «Liberar» esperaba para siempre una comanda que nunca va a existir,
     * deteniendo los avances de las demás mesas de esta caja. Se rechaza con su ronda; el de otra ronda sigue pendiente.
     */
    @Test fun `el avance de una ronda rechazada se rechaza con ella y no detiene los de otras mesas`() = runTest {
        fun avance(id: String, ronda: String) = com.avoqado.pos.core.data.local.database.SyncIntentPayload(
            """{"action":"RELEASE","items":[{"externalId":"sync:$ronda:0","sourceKey":"round:$ronda:barra"}]}""", 1, id)
        val cola = subject()
        coEvery { dao.pendingPayloads("v1", SyncIntentTypes.KDS_ITEM_PROGRESS) } returns listOf(avance("libera-r1", "r1"), avance("libera-r12", "r12"),
            com.avoqado.pos.core.data.local.database.SyncIntentPayload("no es json", 1, "ilegible"))
        val ronda = SyncIntentEntity("r1", "v1", "staff", 1, SyncIntentTypes.ADD_ITEMS, """{"orderId":"o1"}""")
        try {
            cola.conservarAck(SyncAck("r1", "ACKED"), ronda, "v1", "d1", "d1")
            coVerify(exactly = 0) { dao.pendingPayloads(any(), any()) }

            cola.conservarAck(SyncAck("r1", "REJECTED", "BUSINESS_RULE", "Falta el peso"), ronda, "v1", "d1", "d1")
            coVerify(exactly = 1) { dao.resolve("libera-r1", "REJECTED", SyncOutbox.PREPARATION_ROUND_REJECTED, any(), null) }
            coVerify(exactly = 0) { dao.resolve("libera-r12", any(), any(), any(), any()) }
            coVerify(exactly = 0) { dao.resolve("ilegible", any(), any(), any(), any()) }

            // La app murió entre los dos pasos: darla por resuelta también lo suelta, antes de borrar la fila.
            coEvery { dao.findForVenue("v1", "r1") } returns ronda.copy(status = "REJECTED")
            cola.dismissRejected("v1", "r1")
            io.mockk.coVerifyOrder { dao.resolve("libera-r1", "REJECTED", SyncOutbox.PREPARATION_ROUND_REJECTED, any(), null); dao.dismiss("r1") }
        } finally { cola.stop() }
    }

    /**
     * hz:fa9f0001:D3, dirección A: tras cambiar de sucursal con el SERVIDOR mudo, `sync/intents` no sale con el token de la anterior
     * (respondería 403 en bucle). La cola intenta ligarlo; si no sale, la marca se queda pendiente y el reintento corto vuelve a probar.
     */
    @Test fun `con el token en la sucursal anterior Mesas no manda, reintenta ligarlo y manda en cuanto queda ligado`() = runTest {
        val cola = subject()
        cola.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        porLigar = true
        var intentos = 0
        cola.ligarLaSucursal = { intentos++; (intentos >= 2).also { if (it) porLigar = false } }
        coEvery { api.syncIntents("v1", any(), any()) } returns SyncIntentsResponse(data = listOf(SyncAck("listo-1", "ACKED")))
        try {
            cola.replayNow("v1")
            coVerify(exactly = 0) { api.syncIntents(any(), any(), any()) }
            assertEquals("PENDING", marca.status)

            advanceTimeBy(60_000); runCurrent()
            assertEquals(2, intentos)
            coVerify(exactly = 1) { api.syncIntents("v1", any(), any()) }
            assertEquals("ACKED", marca.status)
        } finally { cola.stop() }
    }

    /** hz:83064746:D4 (Codex r2 #2): el 500 constante de otra cola deja la bandera apagada; si la salud contesta, lo de Mesas sale igual. */
    @Test fun `D4 con la bandera apagada por otra cola Mesas pregunta la salud y manda`() = runTest {
        val cola = subject(bandera = false)
        cola.usarContextoDeSincronizacion(StandardTestDispatcher(testScheduler))
        coEvery { api.syncIntents("v1", any(), any()) } returns SyncIntentsResponse(data = listOf(SyncAck("listo-1", "ACKED")))
        try {
            coEvery { connectivity.elServidorContestaEn(any(), any(), any()) } returns false
            cola.replayNow("v1") // el SERVIDOR sí está mal: no se manda nada
            coVerify(exactly = 0) { api.syncIntents(any(), any(), any()) }

            coEvery { connectivity.elServidorContestaEn(any(), any(), any()) } returns true
            cola.replayNow("v1")
            coVerify(exactly = 1) { api.syncIntents("v1", any(), any()) }
            assertEquals("ACKED", marca.status)

            cola.replayNow("v1") // sin nada por mandar ni siquiera pregunta
            coVerify(exactly = 2) { connectivity.elServidorContestaEn(any(), any(), any()) }
        } finally { cola.stop() }
    }
}

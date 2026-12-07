package com.avoqado.pos.tables.presentation

import com.avoqado.pos.tables.escribeConLaCola
import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.lan.Apertura
import com.avoqado.pos.core.data.lan.LanHubService
import com.avoqado.pos.core.data.lan.LeaseOutcome
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.tables.data.*
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class TableAperturaIdentidadTest {
    private val coloresDeMesa = com.avoqado.pos.tables.data.coloresDeMesaEnMemoria()

    @get:Rule val main=MainDispatcherRule()
    private val repository=mockk<TableServiceRepository>(relaxed=true).escribeConLaCola()
    private val hub=mockk<LanHubService>(relaxed=true)
    private val storage=mockk<SecureStorage>(relaxed=true)
    private val session=TableSession()
    private val outbox=mockk<com.avoqado.pos.core.data.sync.SyncOutbox>(relaxed=true)
    private val cajon=mockk<com.avoqado.pos.cashdrawer.data.CashDrawerRepository>(relaxed=true)
    private var venue="FULLTEST-open-A"
    private val target=DiningTable("t-B","B")
    private fun active(id:String="A")=TableSession.Active("t-$id",id,null,"o-$id",id,1,8000,TableSession.Mode.PAYING)
    private fun vm():TablesViewModel {
        // La mesa que se abre está en el plano (se toca desde ahí): ausente y sin cargar, la apertura se abandona (Codex código r1 #4).
        every { repository.tables } returns MutableStateFlow(listOf(target))
        every { repository.isLoading } returns MutableStateFlow(false)
        coEvery { repository.refresh(any()) } returns Result.success(emptyList())
        every { storage.venueId } answers { venue }
        session.sincronizarContexto("actor",venue)
        every { hub.abrirApertura(any(),any(),any()) } answers { Apertura("ap-1",firstArg(),secondArg(),thirdArg(),venue,0L) }
        coEvery { hub.esperarApertura(any(),any(),any()) } returns LeaseOutcome.NoHub
        return TablesViewModel(repository=repository,planManager=mockk(relaxed=true),tableSession=session,
            printerService=mockk(relaxed=true),secureStorage=storage,syncOutbox=outbox,lanHub=hub,floorPlanRepository=com.avoqado.pos.tables.data.FloorPlanRepository(io.mockk.mockk(relaxed=true),io.mockk.mockk(relaxed=true)),roleManager=io.mockk.mockk(relaxed=true),versionSource=io.mockk.mockk<com.avoqado.pos.tables.data.ApiFuenteDeVersiones>(relaxed=true),cashDrawerRepository=cajon)
    }
    /**
     * P1 (A2, efectivo sin red en el turno correcto, Codex plan r4 #1) — la mesa abierta SIN red se vuelve un `OPEN_TABLE` en el
     * outbox: su payload lleva la caja abierta en ese momento, para que la cuenta nazca en el turno de esa caja aunque suba tarde.
     */
    @Test fun P1_la_mesa_abierta_sin_red_lleva_la_caja_abierta_en_su_OPEN_TABLE()=runTest {
        coEvery { repository.openTable(any(),any(),any()) } returns Result.failure(java.io.IOException("sin red"))
        coEvery { cajon.getOpenSession() } returns com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity(id="caja-B-local",
            venueId=venue,deviceName="D3",openedByStaffId="actor",openedByName="Ana",openedAt=1L,startingAmountCents=50_000,status="OPEN")
        val payload=slot<kotlinx.serialization.json.JsonObject>()
        coEvery { outbox.enqueue(venue,"OPEN_TABLE",capture(payload),any(),any(),any(),any(),any(),any(),any(),any(),any(),any()) } returns "intent-1"
        val subject=vm()
        try {
            subject.openTableAndStartOrdering(target,2){};advanceUntilIdle()
            assertTrue(payload.isCaptured)
            assertEquals("caja-B-local",(payload.captured["cashDrawerSessionId"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertEquals("t-B",(payload.captured["tableId"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
        } finally {subject.viewModelScope.cancel()}
    }
    /** Sin caja abierta, el `OPEN_TABLE` sale como hoy: sin el campo. */
    @Test fun sin_caja_abierta_el_OPEN_TABLE_va_igual_que_hoy()=runTest {
        coEvery { repository.openTable(any(),any(),any()) } returns Result.failure(java.io.IOException("sin red"))
        coEvery { cajon.getOpenSession() } returns null
        val payload=slot<kotlinx.serialization.json.JsonObject>()
        coEvery { outbox.enqueue(venue,"OPEN_TABLE",capture(payload),any(),any(),any(),any(),any(),any(),any(),any(),any(),any()) } returns "intent-1"
        val subject=vm()
        try {
            subject.openTableAndStartOrdering(target,2){};advanceUntilIdle()
            assertTrue(payload.isCaptured)
            assertEquals(setOf("tableId","covers","localOrderId"),payload.captured.keys)
        } finally {subject.viewModelScope.cancel()}
    }
    @Test fun apertura_B_pendiente_no_sustituye_A_que_ya_esta_cobrando()=runTest {
        val held=CompletableDeferred<Result<OpenedOrder>>()
        coEvery { repository.openTable(any(),any(),any()) } coAnswers {held.await()}
        val subject=vm();var navigation=0
        try {
            subject.openTableAndStartOrdering(target,2){navigation++};runCurrent()
            val a=active();session.start(a,venue)
            held.complete(Result.success(OpenedOrder("o-B","B")));advanceUntilIdle()
            assertEquals(a,session.current());assertEquals(0,navigation)
            assertEquals(TableActionState.Idle,subject.actionState.value)
        } finally {subject.viewModelScope.cancel()}
    }
    @Test fun logout_y_venue_nuevo_rechazan_respuesta_de_apertura_vieja()=runTest {
        val held=CompletableDeferred<Result<OpenedOrder>>()
        coEvery { repository.openTable(any(),any(),any()) } coAnswers {held.await()}
        val subject=vm();var navigation=0
        try {
            subject.openTableAndStartOrdering(target,2){navigation++};runCurrent()
            venue="FULLTEST-open-C";session.clear();session.sincronizarContexto("otro",venue)
            val c=active("C");session.start(c,venue)
            held.complete(Result.success(OpenedOrder("o-B","B")));advanceUntilIdle()
            assertEquals(c,session.current());assertEquals(0,navigation)
        } finally {subject.viewModelScope.cancel()}
    }
    @Test fun lease_pendiente_no_abre_B_despues_de_activar_A()=runTest {
        val lease=CompletableDeferred<LeaseOutcome>()
        val subject=vm();coEvery {hub.esperarApertura(any(),any(),any())} coAnswers {lease.await()}
        var navigation=0
        try {
            subject.openTableAndStartOrdering(target,2){navigation++};runCurrent()
            val a=active();session.start(a,venue);lease.complete(LeaseOutcome.NoHub);advanceUntilIdle()
            assertEquals(a,session.current());assertEquals(0,navigation)
            coVerify(exactly=0){repository.openTable(any(),any(),any())}
        } finally {subject.viewModelScope.cancel()}
    }
    @Test fun refresco_de_apertura_no_navega_sobre_otra_cuenta()=runTest {
        val held=CompletableDeferred<Result<List<DiningTable>>>()
        coEvery {repository.openTable(any(),any(),any())} returns Result.success(OpenedOrder("o-B","B"))
        val subject=vm();var navigation=0
        coEvery {repository.refresh(any())} coAnswers {held.await()}
        try {
            subject.openTableAndStartOrdering(target,2){navigation++};runCurrent()
            assertEquals("o-B",session.current()?.orderId)
            val a=active();session.start(a,venue);held.complete(Result.success(emptyList()));advanceUntilIdle()
            assertEquals(a,session.current());assertEquals(0,navigation)
        } finally {subject.viewModelScope.cancel()}
    }
    @Test fun apertura_vigente_conserva_sesion_y_navegacion_una_vez()=runTest {
        coEvery {repository.openTable(any(),any(),any())} returns Result.success(OpenedOrder("o-B","B"))
        val subject=vm();var navigation=0
        try {
            subject.openTableAndStartOrdering(target,2){navigation++};advanceUntilIdle()
            assertEquals("o-B",session.current()?.orderId);assertEquals(TableSession.Mode.ORDERING,session.current()?.mode)
            assertEquals(1,navigation);assertEquals(TableActionState.Idle,subject.actionState.value)
        } finally {subject.viewModelScope.cancel()}
    }
    @Test fun apertura_offline_encolada_no_sustituye_sesion_activada_durante_escritura()=runTest {
        val held=CompletableDeferred<String>()
        coEvery {repository.openTable(any(),any(),any())} returns Result.failure(java.io.IOException("red caída"))
        every {outbox.nextLocalFolio(any())} returns "L-1"
        coEvery {outbox.enqueue(any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any())} coAnswers {held.await()}
        val subject=vm();var navigation=0
        try {
            subject.openTableAndStartOrdering(target,2){navigation++};runCurrent()
            val a=active();session.start(a,venue)
            held.complete("intent-open-B");advanceUntilIdle()
            assertEquals(a,session.current());assertEquals(0,navigation)
            // D16: la tarjeta entra con su `OPEN_TABLE` en la misma escritura (r2-H3: el plano dice ocupada por esta caja), sin activarla.
            coVerify(exactly=1){repository.markTableOccupiedLocally("t-B",2,venue,match{it!=null&&it.orderId!="o-A"&&it.isProvisional},any(),any())}
        } finally {subject.viewModelScope.cancel()}
    }

    @Test fun cambio_antes_de_launch_no_pide_lease_del_contexto_nuevo()=runTest {
        kotlinx.coroutines.Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val subject=vm();var navigation=0
        try {
            subject.openTableAndStartOrdering(target,2){navigation++}
            venue="FULLTEST-context-C";session.clear();session.sincronizarContexto("otro",venue)
            val c=active("C");session.start(c,venue);advanceUntilIdle()
            coVerify(exactly=0){hub.abrirApertura(any(),any(),any())}
            coVerify(exactly=0){hub.esperarApertura(any(),any(),any())}
            coVerify(exactly=0){repository.openTable(any(),any(),any())}
            coVerify(exactly=0){outbox.enqueue(any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any())}
            assertEquals(c,session.current());assertEquals(0,navigation)
        } finally {subject.viewModelScope.cancel()}
    }
    /**
     * D16 (hz:0c7658c1:D16): la fila `OPEN_TABLE` y la tarjeta del plano son UNA escritura. Si falla (disco lleno, la app muere a la
     * mitad), no queda nada: ni apertura en la cola, ni mesa ocupada, ni cuenta activa. Antes quedaba la apertura en la cola sin la
     * tarjeta, y la mesa salía libre al reabrir.
     */
    @Test fun fallo_de_la_escritura_unica_muestra_error_y_no_deja_cuenta_ni_mesa_ocupada()=runTest {
        vm().viewModelScope.cancel() // configure only this fixture's storage and context
        val api=mockk<com.avoqado.pos.core.data.network.ApiService>(relaxed=true)
        val dao=mockk<com.avoqado.pos.core.data.local.database.CachedPayloadDao>(relaxed=true)
        coEvery {dao.get(any())} returns null
        coEvery {api.getTables(venue)} returns TablesResponse(data=listOf(target))
        coEvery {api.openTable(venue,target.id,any())} throws java.io.IOException("sin red")
        val real=TableServiceRepository(api,com.avoqado.pos.core.data.local.PayloadCache(dao),outbox,session,mockk(relaxed=true),mockk(relaxed=true), coloresDeMesa)
        assertTrue(real.refresh(venue).isSuccess)
        every {outbox.nextLocalFolio(venue)} returns "L-disk"
        val tarjeta=slot<com.avoqado.pos.core.data.local.database.CachedPayloadEntity>()
        coEvery {outbox.enqueue(any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),capture(tarjeta))} throws java.io.IOException("disco lleno")
        val subject=TablesViewModel(repository=real,planManager=mockk(relaxed=true),tableSession=session,
            printerService=mockk(relaxed=true),secureStorage=storage,syncOutbox=outbox,lanHub=hub,floorPlanRepository=com.avoqado.pos.tables.data.FloorPlanRepository(io.mockk.mockk(relaxed=true),io.mockk.mockk(relaxed=true)),roleManager=io.mockk.mockk(relaxed=true),versionSource=io.mockk.mockk<com.avoqado.pos.tables.data.ApiFuenteDeVersiones>(relaxed=true),cashDrawerRepository=cajon)
        var navigation=0
        try {
            subject.openTableAndStartOrdering(target,2){navigation++};advanceUntilIdle()
            assertTrue("la tarjeta viajó dentro de la escritura del OPEN_TABLE",tarjeta.isCaptured&&tarjeta.captured.json.contains("L-disk"))
            assertNull("sin cuenta activa",session.current())
            assertEquals(0,navigation)
            assertEquals(TableActionState.Error("No se pudo guardar la mesa en este aparato. Libera espacio e inténtalo de nuevo."),subject.actionState.value)
            assertTrue("la mesa sigue libre en la pantalla",real.tables.value.single { it.id=="t-B" }.openOrders.isEmpty())
            coVerify(exactly=0){dao.upsert(match{it.json.contains("L-disk")})}
        } finally {subject.viewModelScope.cancel()}
    }

    /** D16 r6 #1: cerrar «Mesas» mientras se escribe la apertura: la escritura termina (las dos filas), pero no se activa ni se navega. */
    @Test fun pantalla_cerrada_durante_la_escritura_unica_deja_la_mesa_ocupada_sin_activar_ni_navegar()=runTest {
        vm().viewModelScope.cancel()
        val api=mockk<com.avoqado.pos.core.data.network.ApiService>(relaxed=true)
        val dao=mockk<com.avoqado.pos.core.data.local.database.CachedPayloadDao>(relaxed=true)
        coEvery {dao.get(any())} returns null
        coEvery {api.getTables(venue)} returns TablesResponse(data=listOf(target))
        coEvery {api.openTable(venue,target.id,any())} throws java.io.IOException("sin red")
        val real=TableServiceRepository(api,com.avoqado.pos.core.data.local.PayloadCache(dao),outbox,session,mockk(relaxed=true),mockk(relaxed=true), coloresDeMesa)
        assertTrue(real.refresh(venue).isSuccess)
        every {outbox.nextLocalFolio(venue)} returns "L-cerrada"
        val escritura=CompletableDeferred<String>()
        coEvery {outbox.enqueue(any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any(),any())} coAnswers {escritura.await()}
        val subject=TablesViewModel(repository=real,planManager=mockk(relaxed=true),tableSession=session,
            printerService=mockk(relaxed=true),secureStorage=storage,syncOutbox=outbox,lanHub=hub,floorPlanRepository=com.avoqado.pos.tables.data.FloorPlanRepository(io.mockk.mockk(relaxed=true),io.mockk.mockk(relaxed=true)),roleManager=io.mockk.mockk(relaxed=true),versionSource=io.mockk.mockk<com.avoqado.pos.tables.data.ApiFuenteDeVersiones>(relaxed=true),cashDrawerRepository=cajon)
        var navigation=0
        subject.openTableAndStartOrdering(target,2){navigation++};runCurrent()
        subject.viewModelScope.cancel()
        escritura.complete("intent-B");advanceUntilIdle()
        assertNull("sin cuenta activa",session.current())
        assertEquals(0,navigation)
        assertEquals("la tarjeta quedó con su apertura",listOf(true),real.tables.value.filter{it.id=="t-B"}.map{it.openOrders.isNotEmpty()})
    }

}

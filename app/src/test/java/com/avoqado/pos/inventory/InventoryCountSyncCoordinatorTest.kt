package com.avoqado.pos.inventory

import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.BorradorDeConteo
import com.avoqado.pos.inventory.data.BorradorDeConteoStore
import com.avoqado.pos.inventory.data.CancelacionPendienteDeConteo
import com.avoqado.pos.inventory.data.ConflictoRevision
import com.avoqado.pos.inventory.data.ConteoEnCurso
import com.avoqado.pos.inventory.data.InventoryCountSyncCoordinator
import com.avoqado.pos.inventory.data.InventoryCountTransport
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.inventory.data.model.StockCountItem
import com.avoqado.pos.inventory.data.model.StockCountType
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class InventoryCountSyncCoordinatorTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `P1 cold start drena todos los venues sin construir InventoryViewModel`() = runTest {
        val store = FakeStore(
            borrador("venue-b", "count-b", revision = 7, lineaId = "line-b"),
            borrador("venue-a", "count-a", revision = 2, lineaId = "line-a"),
        )
        val transport = FakeTransport()
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        }
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity)

        coordinator.start(backgroundScope)
        runCurrent()

        assertEquals(
            listOf(
                AdvanceCall("venue-a", "count-a", expectedRevision = 2),
                AdvanceCall("venue-b", "count-b", expectedRevision = 7),
            ),
            transport.advances,
        )
    }

    @Test
    fun `P1 cold start conectado drena avances y cancelaciones con dispatcher inmediato`() {
        val store = FakeStore(
            borrador("venue-a", "count-a", revision = 2, lineaId = "line-a"),
        ).apply {
            agregarCancelacionPendiente(
                CancelacionPendienteDeConteo(
                    venueId = "venue-b",
                    countId = "count-b",
                    expectedRevision = 7,
                ),
            )
        }
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        val immediateScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        try {
            coordinator.start(immediateScope)

            assertEquals(listOf(AdvanceCall("venue-a", "count-a", 2)), transport.advances)
            assertEquals(listOf(CancelCall("venue-b", "count-b", 7)), transport.cancels)
        } finally {
            coordinator.stop()
            immediateScope.cancel()
        }
    }

    @Test
    fun `P1 ack de PUT avanza revision y no borra una edicion hecha durante el viaje`() = runTest {
        val original = borrador("venue-a", "count-a", revision = 4, lineaId = "line-a")
        val store = FakeStore(original)
        val empezo = CompletableDeferred<Unit>()
        val responder = CompletableDeferred<Unit>()
        val transport = FakeTransport(advance = { _, _, _, expectedRevision ->
            empezo.complete(Unit)
            responder.await()
            RespuestaHttp(200, """{"success":true,"revision":${expectedRevision + 1}}""")
        })
        val connectivity = mockk<ConnectivityMonitor>(relaxed = true) {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        }
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity)

        coordinator.start(backgroundScope)
        empezo.await()
        val lineaB = original.lineas.single().copy(
            id = "line-b",
            productId = "product-line-b",
            counted = 9.0,
            countedAt = "2026-09-08T10:00:01Z",
        )
        store.guardar(
            "venue-a",
            original.copy(
                lineas = original.lineas + lineaB,
                pendientesDeEnviar = setOf("line-a", "line-b"),
            ),
        )
        responder.complete(Unit)
        runCurrent()

        val vigente = store.leer("venue-a")!!
        assertEquals(5, vigente.revision)
        assertEquals(setOf("line-b"), vigente.pendientesDeEnviar)
        assertEquals(9.0, vigente.lineas.single { it.id == "line-b" }.counted, 0.0)
    }

    @Test
    fun `P1 snapshot RAM con revision conocida sale aunque el store este vacio`() = runTest {
        val store = FakeStore().apply { fallarSnapshotReconocido = true }
        val enviados = mutableListOf<Double>()
        val transport = FakeTransport(advance = { _, _, items, revision ->
            enviados += items.single().counted
            RespuestaHttp(200, """{"success":true,"revision":${revision + 1}}""")
        })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        runCurrent()

        val resultado = coordinator.sincronizarAvanceAhora(
            "venue-a",
            "count-a",
            borrador("venue-a", "count-a", revision = 4, lineaId = "line-a"),
        )

        assertEquals(listOf(3.0), enviados)
        assertEquals(5, resultado?.borrador?.revision)
        assertEquals(emptySet<String>(), resultado?.borrador?.pendientesDeEnviar)
        assertFalse(resultado?.persistido ?: true)
        assertNull("el ACK no finge que llego al disco", store.leer("venue-a"))
        assertTrue("un incremental nunca confirma", transport.confirms.isEmpty())
        assertTrue("un incremental nunca manda PUT final", transport.finals.isEmpty())
    }

    @Test
    fun `P1 ACK en RAM impide que replay del store viejo vuelva a mandar revision anterior`() = runTest {
        val viejo = borrador("venue-a", "count-a", revision = 4, lineaId = "line-a").copy(
            lineas = listOf(
                borrador("venue-a", "count-a", revision = 4, lineaId = "line-a")
                    .lineas.single().copy(counted = 1.0, countedAt = "viejo"),
            ),
        )
        val nuevo = viejo.copy(
            lineas = listOf(viejo.lineas.single().copy(counted = 7.0, countedAt = "ram")),
        )
        val store = FakeStore(viejo).apply { fallarSnapshotReconocido = true }
        val enviados = mutableListOf<Pair<Int, Double>>()
        val transport = FakeTransport(advance = { _, _, items, revision ->
            enviados += revision to items.single().counted
            RespuestaHttp(200, """{"success":true,"revision":${revision + 1}}""")
        })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)

        val resultado = coordinator.sincronizarAvanceAhora("venue-a", "count-a", nuevo)
        coordinator.solicitarSync()
        runCurrent()

        assertEquals(listOf(4 to 7.0), enviados)
        assertEquals(5, resultado?.borrador?.revision)
        assertEquals(7.0, resultado?.borrador?.lineas?.single()?.counted ?: -1.0, 0.0)
        assertEquals(7.0, coordinator.borradorNoPersistido("venue-a")?.lineas?.single()?.counted ?: -1.0, 0.0)
        assertEquals("el disco sigue viejo porque la escritura fallo", 4, store.leer("venue-a")?.revision)
    }

    @Test
    fun `P1 ACK RAM sobrevive stop login y la siguiente edicion sale desde esa revision`() = runTest {
        val viejo = borrador("venue-a", "count-a", revision = 4, lineaId = "line-a")
        val store = FakeStore(viejo).apply { fallarSnapshotReconocido = true }
        val enviados = mutableListOf<Pair<Int, Double>>()
        val transport = FakeTransport(advance = { _, _, items, revision ->
            enviados += revision to items.single().counted
            RespuestaHttp(200, """{"success":true,"revision":${revision + 1}}""")
        })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)

        val primero = coordinator.sincronizarAvanceAhora("venue-a", "count-a", viejo)!!
        coordinator.stop()
        coordinator.start(backgroundScope)
        runCurrent()

        assertEquals("el relogin no reproduce el disco r4", listOf(4 to 3.0), enviados)
        assertEquals(5, coordinator.borradorNoPersistido("venue-a")?.revision)

        val reconocido = primero.borrador!!
        val editado = reconocido.copy(
            lineas = listOf(reconocido.lineas.single().copy(counted = 8.0, countedAt = "ram-2")),
            pendientesDeEnviar = setOf("line-a"),
            actualizadoEn = reconocido.actualizadoEn + 1,
        )
        coordinator.recordarSnapshotNoPersistido(editado)
        coordinator.solicitarSync()
        runCurrent()

        assertEquals(listOf(4 to 3.0, 5 to 8.0), enviados)
        assertEquals(6, coordinator.borradorNoPersistido("venue-a")?.revision)
    }

    @Test
    fun `P1 edicion RAM durante PUT conserva cantidad pendiente y sale con revision ACK`() = runTest {
        val enviada = borrador("venue-a", "count-a", 4, "line-a")
        val store = FakeStore(enviada).apply { fallarSnapshotReconocido = true }
        val empezo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val enviados = mutableListOf<Pair<Int, Double>>()
        val transport = FakeTransport(advance = { _, _, items, revision ->
            enviados += revision to items.single().counted
            if (revision == 4) {
                empezo.complete(Unit)
                liberar.await()
            }
            RespuestaHttp(200, """{"success":true,"revision":${revision + 1}}""")
        })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        val primero = async {
            coordinator.sincronizarAvanceAhora("venue-a", "count-a", enviada)
        }
        empezo.await()

        coordinator.recordarSnapshotNoPersistido(
            enviada.copy(
                lineas = listOf(enviada.lineas.single().copy(counted = 8.0, countedAt = "ram-nueva")),
                pendientesDeEnviar = setOf("line-a"),
                actualizadoEn = enviada.actualizadoEn + 1,
            ),
        )
        liberar.complete(Unit)
        val resultado = primero.await()

        assertEquals(5, resultado?.borrador?.revision)
        assertEquals(8.0, resultado?.borrador?.lineas?.single()?.counted ?: -1.0, 0.0)
        assertEquals(setOf("line-a"), resultado?.borrador?.pendientesDeEnviar)
        assertFalse(resultado?.persistido ?: true)
        assertEquals(8.0, coordinator.borradorNoPersistido("venue-a")?.lineas?.single()?.counted ?: -1.0, 0.0)

        runCurrent()

        assertEquals(listOf(4 to 3.0, 5 to 8.0), enviados)
        assertEquals(6, coordinator.borradorNoPersistido("venue-a")?.revision)
    }

    @Test
    fun `P1 descarte consume revision ACK RAM aunque el disco siga atrasado`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a")).apply {
            fallarSnapshotReconocido = true
        }
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)

        coordinator.sincronizarAvanceAhora(
            "venue-a",
            "count-a",
            borrador("venue-a", "count-a", 4, "line-a"),
        )
        coordinator.stop()
        coordinator.start(backgroundScope)
        assertTrue(coordinator.descartarManualmente("venue-a", "count-a"))
        runCurrent()

        assertEquals(listOf(CancelCall("venue-a", "count-a", 5)), transport.cancels)
        assertNull(coordinator.borradorNoPersistido("venue-a"))
        assertNull(store.leer("venue-a"))
    }

    @Test
    fun `P1 no toca red offline y drena al reconectar`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 3, "line-a"))
        val transport = FakeTransport()
        val red = MutableStateFlow(false)
        val servidor = MutableStateFlow(true)
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red, servidor))

        coordinator.start(backgroundScope)
        runCurrent()
        assertTrue(transport.advances.isEmpty())

        red.value = true
        runCurrent()
        assertEquals(listOf(AdvanceCall("venue-a", "count-a", 3)), transport.advances)
    }

    @Test
    fun `P1 revision legacy desconocida se pausa durable y no inventa cero`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", null, "line-a"))
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())

        coordinator.start(backgroundScope)
        runCurrent()

        assertTrue(transport.advances.isEmpty())
        assertEquals(ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA, store.leer("venue-a")?.conflictoRevision?.code)
        assertNull(store.leer("venue-a")?.revision)
    }

    @Test
    fun `P1 409 de revision conserva cola y details sin decir cerrado`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a"))
        val transport = FakeTransport(
            advance = { _, _, _, _ -> conflicto(expected = 4, current = 5) },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())

        coordinator.start(backgroundScope)
        runCurrent()

        val draft = store.leer("venue-a")!!
        assertEquals(setOf("line-a"), draft.pendientesDeEnviar)
        assertEquals(4, draft.revision)
        assertEquals(5, draft.conflictoRevision?.currentRevision)
        assertEquals("IN_PROGRESS", draft.conflictoRevision?.status)
    }

    @Test
    fun `P1 403 y APPLYING conservan sin crear conflicto de revision`() = runTest {
        val store403 = FakeStore(borrador("venue-a", "count-a", 4, "line-a"))
        InventoryCountSyncCoordinator(
            store403,
            FakeTransport(advance = { _, _, _, _ -> RespuestaHttp(403, """{"message":"Sin permiso"}""") }),
            connectivity(),
        ).start(backgroundScope)
        runCurrent()
        assertEquals(setOf("line-a"), store403.leer("venue-a")?.pendientesDeEnviar)
        assertNull(store403.leer("venue-a")?.conflictoRevision)

        val storeApplying = FakeStore(borrador("venue-b", "count-b", 8, "line-b"))
        InventoryCountSyncCoordinator(
            storeApplying,
            FakeTransport(advance = { _, _, _, _ -> applying(current = 8) }),
            connectivity(),
        ).start(backgroundScope)
        runCurrent()
        assertEquals(setOf("line-b"), storeApplying.leer("venue-b")?.pendientesDeEnviar)
        assertNull(storeApplying.leer("venue-b")?.conflictoRevision)
    }

    @Test
    fun `P1 un rechazo 400 no se repite igual al reconectar y un 403 si`() = runTest {
        // hz:7dc9092c:D9 (Codex r1) — el mismo PUT daría el mismo 400 en cada flanco de red; un permiso o el servidor sí
        // pueden volver. Lo que pide la pantalla sí sale: es la persona actuando, y ahí se le enseña el motivo.
        val red = MutableStateFlow(true)
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a"), borrador("venue-b", "count-b", 7, "line-b"))
        val transport = FakeTransport(
            advance = { venueId, _, _, _ ->
                if (venueId == "venue-a") RespuestaHttp(400, """{"message":"Una de las líneas no pertenece a este conteo"}""")
                else RespuestaHttp(403, """{"message":"Sin permiso"}""")
            },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red))

        coordinator.start(backgroundScope)
        runCurrent()
        red.value = false
        runCurrent()
        red.value = true
        runCurrent()

        assertEquals(1, transport.advances.count { it.venueId == "venue-a" })
        assertEquals(2, transport.advances.count { it.venueId == "venue-b" })
        assertEquals(setOf("line-a"), store.leer("venue-a")?.pendientesDeEnviar)

        coordinator.sincronizarAvanceAhora("venue-a", "count-a")
        assertEquals(2, transport.advances.count { it.venueId == "venue-a" })
    }

    @Test
    fun `P1 D17 cancelacion rechazada por revision sale de la cola y la legacy sin revision sale sin tocar red`() = runTest {
        // hz:7dc9092c:D17 — antes se guardaba «para revisión» y nada la revisaba: frenaba el avance y el cierre de ese
        // conteo para siempre. El 409 dice que el SERVIDOR ya decidió (lo cambió otro, o ya estaba cancelado).
        val store = FakeStore()
        store.agregarCancelacionPendiente(
            CancelacionPendienteDeConteo("venue-a", "cancel-a", expectedRevision = 2),
        )
        store.agregarCancelacionPendiente(
            CancelacionPendienteDeConteo(
                "venue-b",
                "cancel-legacy",
                conflictoRevision = com.avoqado.pos.inventory.data.ConflictoRevision(
                    ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA,
                    ConteoEnCurso.REVISION_DESCONOCIDA,
                    "venue-b",
                    "cancel-legacy",
                ),
            ),
        )
        val transport = FakeTransport(cancel = { _, _, _ -> conflicto(2, 3, status = "CANCELLED") })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())

        coordinator.start(backgroundScope)
        runCurrent()

        assertEquals("la legacy nunca toca la red", listOf(CancelCall("venue-a", "cancel-a", 2)), transport.cancels)
        assertTrue("el 409 de revision consume la entrada", store.cancelacionesPendientes("venue-a").isEmpty())
        assertTrue("la que nunca puede salir se suelta", store.cancelacionesPendientes("venue-b").isEmpty())
    }

    @Test
    fun `P1 D17 un 409 de revision sin detalles tambien sale de la cola`() = runTest {
        val store = FakeStore()
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", expectedRevision = 4))
        val transport = FakeTransport(
            cancel = { _, _, _ -> RespuestaHttp(409, """{"message":"cambió","code":"INVENTORY_COUNT_REVISION_CONFLICT"}""") },
        )
        val red = MutableStateFlow(true)
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red))

        coordinator.start(backgroundScope)
        runCurrent()
        red.value = false
        runCurrent()
        red.value = true
        runCurrent()

        assertEquals("no se reintenta en cada pasada", listOf(CancelCall("venue-a", "count-a", 4)), transport.cancels)
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
    }

    @Test
    fun `P1 D17 tras el rechazo el mismo conteo reabierto sube su avance y confirmar cierra`() = runTest {
        // La ENCARGADA descartó sin red; otro aparato contó; al volver la red el servidor rechaza la cancelación.
        val store = FakeStore()
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", expectedRevision = 4))
        val transport = FakeTransport(cancel = { _, _, _ -> conflicto(expected = 4, current = 5) })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        runCurrent()

        // Lo reabre desde «Conteos» (sigue «En progreso», revisión 5) y cuenta.
        store.guardar(borrador("venue-a", "count-a", 5, "line-a"))
        coordinator.solicitarSync()
        runCurrent()
        val cierre = coordinator.cerrarManualmente("venue-a", "count-a")

        assertEquals(listOf(AdvanceCall("venue-a", "count-a", 5)), transport.advances)
        assertTrue("«Confirmar» cierra", cierre.completado)
        assertEquals(listOf(ConfirmCall("venue-a", "count-a", 7)), transport.confirms)
        assertEquals("nunca se reintenta la cancelación", 1, transport.cancels.size)
    }

    @Test
    fun `P1 D17 una cancelacion trabada por una version anterior se suelta y el avance sale en la misma pasada`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 5, "line-a"))
        store.agregarCancelacionPendiente(
            CancelacionPendienteDeConteo(
                "venue-a",
                "count-a",
                expectedRevision = 4,
                conflictoRevision = ConflictoRevision(
                    ConteoEnCurso.CODIGO_CONFLICTO_REVISION,
                    "cambió",
                    "venue-a",
                    "count-a",
                    expectedRevision = 4,
                    currentRevision = 5,
                ),
            ),
        )
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())

        coordinator.start(backgroundScope)
        runCurrent()

        assertTrue("no se vuelve a mandar", transport.cancels.isEmpty())
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
        assertEquals(listOf(AdvanceCall("venue-a", "count-a", 5)), transport.advances)
    }

    @Test
    fun `P1 D17 si el servidor rechaza la cancelacion el avance de ese conteo sale en la misma pasada`() = runTest {
        // Codex r1 #2 y #3: la cancelación volvió del disco (ANDROID: `commit()` falló al quitarla y la memoria ya la
        // había soltado, así que se siguió contando) o se soltó tarde en la pasada. Sin otro disparador, lo contado
        // se quedaba en «guardado en este aparato sin subir».
        val store = FakeStore(borrador("venue-a", "count-a", 5, "line-a"))
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", expectedRevision = 4))
        val transport = FakeTransport(cancel = { _, _, _ -> conflicto(expected = 4, current = 5) })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())

        coordinator.start(backgroundScope)
        runCurrent()

        assertEquals(1, transport.cancels.size)
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
        assertEquals(listOf(AdvanceCall("venue-a", "count-a", 5)), transport.advances)
    }

    @Test
    fun `P1 D17 si no se pudo quitar se vuelve a mandar con la misma revision y nunca queda marcada`() = runTest {
        // Lo mismo que si la app muere entre la respuesta y quitarla: queda en disco tal cual estaba.
        val store = FakeStore().apply { fallarQuitarCancelacion = true }
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", expectedRevision = 4))
        val transport = FakeTransport(cancel = { _, _, _ -> conflicto(expected = 4, current = 5) })
        val primero = InventoryCountSyncCoordinator(store, transport, connectivity())
        primero.start(backgroundScope)
        runCurrent()
        assertNull("sin marca: se puede volver a mandar", store.cancelacionesPendientes("venue-a").single().conflictoRevision)
        primero.stop()

        store.fallarQuitarCancelacion = false
        InventoryCountSyncCoordinator(store, transport, connectivity()).start(backgroundScope)
        runCurrent()

        assertEquals(listOf(CancelCall("venue-a", "count-a", 4), CancelCall("venue-a", "count-a", 4)), transport.cancels)
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
    }

    @Test
    fun `P1 D17 descartar otra vez un conteo con una cancelacion que no puede salir encola la nueva`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 5, "line-a"))
        store.agregarCancelacionPendiente(
            CancelacionPendienteDeConteo(
                "venue-a",
                "count-a",
                conflictoRevision = ConflictoRevision(
                    ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA,
                    ConteoEnCurso.REVISION_DESCONOCIDA,
                    "venue-a",
                    "count-a",
                ),
            ),
        )
        val transport = FakeTransport()
        val red = MutableStateFlow(false)
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red))
        coordinator.start(backgroundScope)
        runCurrent()

        assertTrue(coordinator.descartarManualmente("venue-a", "count-a"))
        red.value = true
        runCurrent()

        assertEquals("sale la cancelación nueva, con su revisión", listOf(CancelCall("venue-a", "count-a", 5)), transport.cancels)
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
    }

    @Test
    fun `P1 D17 descarte de un conteo que otro aparato ya completo sale de la cola y otro conteo sigue subiendo`() = runTest {
        // D12 Codex r3 #1: «Confirmar» sin respuesta → otro aparato lo confirma → «Continuar» → «Descartar el conteo».
        // La copia ya se borró al descartar; en el aparato queda el borrador de OTRO conteo con una línea sin subir.
        val store = FakeStore(borrador("venue-a", "count-b", 3, "line-b"))
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", expectedRevision = 6))
        val transport = FakeTransport(
            cancel = { _, _, _ ->
                RespuestaHttp(409, """{"message":"Un conteo completado no se puede cancelar: ya ajustó el inventario"}""")
            },
        )
        val red = MutableStateFlow(true)
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red))

        coordinator.start(backgroundScope)
        runCurrent()
        red.value = false
        runCurrent()
        red.value = true
        runCurrent()

        assertEquals(listOf(CancelCall("venue-a", "count-a", 6)), transport.cancels)
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
        assertEquals(AdvanceCall("venue-a", "count-b", 3), transport.advances.first())
    }

    @Test
    fun `P1 D17 descarte sin red de una copia guardada para consulta sale de la cola al volver la red`() = runTest {
        // D12 Codex r3 #2: copia de un conteo ya cerrado, guardada «para consulta» con sólo una nota → se reinicia sin
        // red → «Descartar el conteo» encola la cancelación → al volver la red, el SERVIDOR contesta 409 sin código.
        val copia = borrador("venue-a", "count-a", 7, "line-a").copy(pendientesDeEnviar = emptySet(), nota = "Revisar")
        val store = FakeStore(copia)
        val transport = FakeTransport(
            cancel = { _, _, _ -> RespuestaHttp(409, """{"message":"Este conteo ya estaba cancelado"}""") },
        )
        val red = MutableStateFlow(false)
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red))
        coordinator.start(backgroundScope)
        runCurrent()

        assertTrue(coordinator.descartarManualmente("venue-a", "count-a"))
        assertEquals(7, store.cancelacionesPendientes("venue-a").single().expectedRevision)
        red.value = true
        runCurrent()

        assertEquals(listOf(CancelCall("venue-a", "count-a", 7)), transport.cancels)
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
        assertTrue(transport.advances.isEmpty())
    }

    @Test
    fun `P1 D17 un 409 sin codigo con la revision al dia sale de la cola sin leer su texto`() = runTest {
        // Con la revisión al día, el SERVIDOR sólo contesta 409 sin código si el conteo ya está CANCELLED o COMPLETED
        // (`cancelStockCount`: APPLYING trae su código y una revisión distinta trae el de conflicto). Ninguno vuelve a
        // IN_PROGRESS: reintentarlo era mandarlo en cada pasada para siempre. Se decide por el código, no por el texto.
        val store = FakeStore()
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", expectedRevision = 6))
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-b", "count-b", expectedRevision = 2))
        val transport = FakeTransport(
            cancel = { venueId, _, _ ->
                RespuestaHttp(409, """{"message":"${if (venueId == "venue-a") "cualquier texto" else "otro texto"}"}""")
            },
        )
        val red = MutableStateFlow(true)
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red))

        coordinator.start(backgroundScope)
        runCurrent()
        red.value = false
        runCurrent()
        red.value = true
        runCurrent()

        assertEquals("una sola vez cada una", 2, transport.cancels.size)
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
        assertTrue(store.cancelacionesPendientes("venue-b").isEmpty())
    }

    @Test
    fun `P1 D17 APPLYING 403 5xx sin red y un 409 que no es del servidor dejan la cancelacion en cola sin marcarla`() = runTest {
        val respuestas = mapOf(
            "venue-a" to applying(current = 4),
            "venue-b" to RespuestaHttp(403, """{"message":"Sin permiso"}"""),
            "venue-c" to RespuestaHttp(503, """{"message":"caído"}"""),
            "venue-d" to RespuestaHttp(0, "sin red"),
            "venue-e" to RespuestaHttp(409, "<html>conflict</html>"),
        )
        val store = FakeStore()
        respuestas.keys.forEach { store.agregarCancelacionPendiente(CancelacionPendienteDeConteo(it, "count-$it", 4)) }
        val coordinator = InventoryCountSyncCoordinator(
            store,
            FakeTransport(cancel = { venueId, _, _ -> respuestas.getValue(venueId) }),
            connectivity(),
        )

        coordinator.start(backgroundScope)
        runCurrent()

        respuestas.keys.forEach { venue ->
            val queda = store.cancelacionesPendientes(venue).single()
            assertEquals(venue, 4, queda.expectedRevision)
            assertNull(venue, queda.conflictoRevision)
        }
    }

    @Test
    fun `P1 stop durante request no hace ack ni inicia otro venue`() = runTest {
        val store = FakeStore(
            borrador("venue-a", "count-a", 1, "line-a"),
            borrador("venue-b", "count-b", 7, "line-b"),
        )
        val empezo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val transport = FakeTransport(advance = { _, _, _, revision ->
            empezo.complete(Unit)
            withContext(NonCancellable) { liberar.await() }
            RespuestaHttp(200, """{"revision":${revision + 1}}""")
        })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())

        coordinator.start(backgroundScope)
        empezo.await()
        coordinator.stop()
        liberar.complete(Unit)
        runCurrent()

        assertEquals(listOf(AdvanceCall("venue-a", "count-a", 1)), transport.advances)
        assertEquals(1, store.leer("venue-a")?.revision)
        assertEquals(7, store.leer("venue-b")?.revision)
    }

    @Test
    fun `P1 descarte espera PUT y encola cancel con revision ACK sin reenviar lineas`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a"))
        val empezo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val transport = FakeTransport(
            advance = { _, _, _, _ ->
                empezo.complete(Unit)
                liberar.await()
                RespuestaHttp(200, """{"revision":5}""")
            },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        empezo.await()

        val descarte = launch { assertTrue(coordinator.descartarManualmente("venue-a", "count-a")) }
        runCurrent()
        assertTrue(transport.cancels.isEmpty())
        liberar.complete(Unit)
        descarte.join()
        runCurrent()

        assertEquals(listOf(AdvanceCall("venue-a", "count-a", 4)), transport.advances)
        assertEquals(listOf(CancelCall("venue-a", "count-a", 5)), transport.cancels)
        assertNull(store.leer("venue-a"))
    }

    @Test
    fun `P1 descarte que esperaba PUT 409 conserva conflicto RAM y no encola cancelacion`() = runTest {
        val original = borrador("venue-a", "count-a", 4, "line-a").copy(
            nota = "nota local exacta",
            notaPendienteDeEnviar = true,
        )
        val store = FakeStore(original)
        val empezo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val transport = FakeTransport(
            advance = { _, _, _, _ ->
                empezo.complete(Unit)
                liberar.await()
                // Fuerza la rama volátil: el 409 sí existe, pero el disco no puede guardar su
                // marcador. `seleccionarBorrador` debe verlo en RAM al tomar el lock del descarte.
                store.fallarGuardado = true
                conflicto(expected = 4, current = 5)
            },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        empezo.await()

        val descarte = async { coordinator.descartarManualmente("venue-a", "count-a") }
        runCurrent()
        assertFalse("el descarte espera el mismo lock del PUT", descarte.isCompleted)

        liberar.complete(Unit)
        assertFalse("el 409 revoca la intención destructiva que estaba esperando", descarte.await())
        runCurrent()

        val conservado = coordinator.borradorNoPersistido("venue-a")!!
        assertEquals(3.0, conservado.lineas.single().counted, 0.0)
        assertEquals("nota local exacta", conservado.nota)
        assertEquals(ConteoEnCurso.CODIGO_CONFLICTO_REVISION, conservado.conflictoRevision?.code)
        assertEquals(original, store.leer("venue-a"))
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
        assertTrue(transport.cancels.isEmpty())
    }

    @Test
    fun `P1 D12 la copia con 409 se borra sólo de este aparato sin cancelar ni reenviar lineas`() = runTest {
        // hz:7dc9092c:D12 — antes no había salida: la copia en conflicto bloqueaba cualquier otro conteo para siempre.
        val store = FakeStore(enConflicto(borrador("venue-a", "count-a", 4, "line-a"), ConteoEnCurso.CODIGO_CONFLICTO_REVISION))
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        runCurrent()
        assertTrue("el conflicto solo no borra la copia", store.leer("venue-a") != null)

        assertTrue(coordinator.descartarCopiaEnConflicto("venue-a", "count-a"))
        runCurrent()

        assertNull(store.leer("venue-a"))
        assertNull(coordinator.borradorNoPersistido("venue-a"))
        assertTrue("no se cancela en el servidor", store.cancelacionesPendientes("venue-a").isEmpty())
        assertTrue(transport.advances.isEmpty())
        assertTrue(transport.finals.isEmpty())
        assertTrue(transport.confirms.isEmpty())
        assertTrue(transport.cancels.isEmpty())
    }

    @Test
    fun `P1 D12 la copia sin revision se borra sólo de este aparato sin tocar el servidor`() = runTest {
        // Base desconocida: el drain la marca REVISION_UNKNOWN y nunca la manda; tampoco con el marcador aún sin guardar.
        listOf(true, false).forEach { conMarcador ->
            val sinBase = borrador("venue-a", "count-a", null, "line-a")
            val store = FakeStore(if (conMarcador) enConflicto(sinBase, ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA) else sinBase)
            val transport = FakeTransport()
            val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity(red = MutableStateFlow(false)))
            coordinator.start(backgroundScope)
            runCurrent()

            assertTrue(coordinator.descartarCopiaEnConflicto("venue-a", "count-a"))

            assertNull(store.leer("venue-a"))
            assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
            assertTrue(transport.advances.isEmpty())
            assertTrue(transport.cancels.isEmpty())
            coordinator.stop()
        }
    }

    @Test
    fun `P1 D12 el descarte local toma el lock del PUT y no borra una copia que ya no esta en conflicto`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a"))
        val empezo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val transport = FakeTransport(
            advance = { _, _, _, _ ->
                empezo.complete(Unit)
                liberar.await()
                RespuestaHttp(200, """{"revision":5}""")
            },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        empezo.await()

        val descarte = async { coordinator.descartarCopiaEnConflicto("venue-a", "count-a") }
        runCurrent()
        assertFalse("espera el mismo lock del PUT", descarte.isCompleted)

        liberar.complete(Unit)
        assertFalse("sin conflicto no se borra nada", descarte.await())
        assertEquals(5, store.leer("venue-a")?.revision)
        assertTrue(transport.cancels.isEmpty())
    }

    @Test
    fun `P1 D12 el descarte local que esperaba un PUT 409 borra la copia del disco y la de RAM`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a"))
        val empezo = CompletableDeferred<Unit>()
        val liberar = CompletableDeferred<Unit>()
        val transport = FakeTransport(
            advance = { _, _, _, _ ->
                empezo.complete(Unit)
                liberar.await()
                // El marcador no cabe en disco: el conflicto vive sólo en RAM y el disco sigue sin él.
                store.fallarGuardado = true
                conflicto(expected = 4, current = 5)
            },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        empezo.await()

        val descarte = async { coordinator.descartarCopiaEnConflicto("venue-a", "count-a") }
        runCurrent()
        assertFalse("espera el mismo lock del PUT", descarte.isCompleted)

        liberar.complete(Unit)
        assertTrue(descarte.await())
        runCurrent()

        assertNull(store.leer("venue-a"))
        assertNull(coordinator.borradorNoPersistido("venue-a"))
        assertTrue(store.cancelacionesPendientes("venue-a").isEmpty())
        assertEquals("sólo el PUT que ya estaba en vuelo", 1, transport.advances.size)
        assertTrue(transport.cancels.isEmpty())
    }

    @Test
    fun `P1 D12 el descarte local nunca borra la copia de otro conteo ni la de otra sucursal`() = runTest {
        val deA = enConflicto(borrador("venue-a", "count-a", 4, "line-a"), ConteoEnCurso.CODIGO_CONFLICTO_REVISION)
        val deB = enConflicto(borrador("venue-b", "count-b", 7, "line-b"), ConteoEnCurso.CODIGO_CONFLICTO_REVISION)
        val store = FakeStore(deA, deB)
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        runCurrent()

        assertFalse("otro conteo en la misma sucursal", coordinator.descartarCopiaEnConflicto("venue-a", "count-x"))
        assertFalse("el conteo de otra sucursal", coordinator.descartarCopiaEnConflicto("venue-a", "count-b"))
        assertEquals(deA, store.leer("venue-a"))
        assertEquals(deB, store.leer("venue-b"))

        assertTrue(coordinator.descartarCopiaEnConflicto("venue-a", "count-a"))
        assertNull(store.leer("venue-a"))
        assertEquals("la otra sucursal intacta", deB, store.leer("venue-b"))
        assertTrue(transport.cancels.isEmpty())
    }

    @Test
    fun `P1 barrera cancel existente evita replay de lineas del mismo conteo`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a"))
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", 4))
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())

        coordinator.start(backgroundScope)
        runCurrent()

        assertTrue(transport.advances.isEmpty())
        assertEquals(listOf(CancelCall("venue-a", "count-a", 4)), transport.cancels)
    }

    @Test
    fun `P1 barrera cancel bloquea tambien avance directo y cierre manual`() = runTest {
        val store = FakeStore(borrador("venue-a", "count-a", 4, "line-a"))
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-a", "count-a", 4))
        val transport = FakeTransport()
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)

        val avance = coordinator.sincronizarAvanceAhora("venue-a", "count-a")
        val cierre = coordinator.cerrarManualmente("venue-a", "count-a")

        assertNull(avance)
        assertFalse(cierre.completado)
        assertTrue(transport.advances.isEmpty())
        assertTrue(transport.finals.isEmpty())
        assertTrue(transport.confirms.isEmpty())
        assertEquals(1, store.cancelacionesPendientes("venue-a").size)
    }

    @Test
    fun `P1 final ACK durable permite retry manual tras recrear coordinador sin repetir PUT`() = runTest {
        val store = FakeStore(
            borrador("venue-a", "count-a", 4, "line-a").copy(pendientesDeEnviar = emptySet()),
        )
        val primeraRed = FakeTransport(
            final = { _, _, _, _, _ -> RespuestaHttp(200, """{"revision":5}""") },
            confirm = { _, _, _ -> applying(current = 5) },
        )
        val primero = InventoryCountSyncCoordinator(store, primeraRed, connectivity())
        primero.start(backgroundScope)
        runCurrent()

        val primerResultado = primero.cerrarManualmente("venue-a", "count-a")
        assertFalse(primerResultado.completado)
        assertEquals(5, store.leer("venue-a")?.revisionConPutFinalConfirmado)
        primero.stop()

        val segundaRed = FakeTransport(
            confirm = { _, _, expected -> RespuestaHttp(200, """{"revision":${expected + 1}}""") },
        )
        val recreado = InventoryCountSyncCoordinator(store, segundaRed, connectivity())
        recreado.start(backgroundScope)
        runCurrent()
        val segundoResultado = recreado.cerrarManualmente("venue-a", "count-a")

        assertTrue(segundoResultado.completado)
        assertTrue(segundaRed.finals.isEmpty())
        assertEquals(listOf(ConfirmCall("venue-a", "count-a", 5)), segundaRed.confirms)
    }

    @Test
    fun `P1 borrar nota viaja como string vacio y deja stage antes de confirm`() = runTest {
        val store = FakeStore(
            borrador("venue-a", "count-a", 4, "line-a").copy(
                nota = "",
                notaPendienteDeEnviar = true,
                pendientesDeEnviar = emptySet(),
            ),
        )
        var stageAlConfirmar: Int? = null
        val transport = FakeTransport(
            final = { _, _, _, _, _ -> RespuestaHttp(200, """{"revision":5}""") },
            confirm = { _, _, _ ->
                stageAlConfirmar = store.leer("venue-a")?.revisionConPutFinalConfirmado
                RespuestaHttp(200, """{"revision":6}""")
            },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        runCurrent()

        val resultado = coordinator.cerrarManualmente("venue-a", "count-a")

        assertTrue(resultado.completado)
        assertEquals("", transport.finals.single().note)
        assertEquals(5, stageAlConfirmar)
        assertEquals(false, store.leer("venue-a")?.notaPendienteDeEnviar)
    }

    @Test
    fun `P1 COMPLETED mas dos no se auto reconoce como confirm perdido`() = runTest {
        val store = FakeStore(
            borrador("venue-a", "count-a", 5, "line-a").copy(
                pendientesDeEnviar = emptySet(),
                revisionConPutFinalConfirmado = 5,
            ),
        )
        val transport = FakeTransport(confirm = { _, _, _ -> conflicto(5, 7, status = "COMPLETED") })
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        runCurrent()

        val resultado = coordinator.cerrarManualmente("venue-a", "count-a")

        assertFalse(resultado.completado)
        assertEquals(7, store.leer("venue-a")?.conflictoRevision?.currentRevision)
        assertEquals(5, store.leer("venue-a")?.revisionConPutFinalConfirmado)
    }

    @Test
    fun `P1 un 2xx sin revision siguiente no reconoce confirm ni cancel`() = runTest {
        val store = FakeStore(
            borrador("venue-a", "count-a", 5, "line-a").copy(
                pendientesDeEnviar = emptySet(),
                revisionConPutFinalConfirmado = 5,
            ),
        )
        store.agregarCancelacionPendiente(CancelacionPendienteDeConteo("venue-b", "cancel-b", 2))
        val transport = FakeTransport(
            confirm = { _, _, _ -> RespuestaHttp(200, """{"success":true}""") },
            cancel = { _, _, _ -> RespuestaHttp(200, """{"success":true,"count":{"status":"CANCELLED"}}""") },
        )
        val coordinator = InventoryCountSyncCoordinator(store, transport, connectivity())
        coordinator.start(backgroundScope)
        runCurrent()

        val cierre = coordinator.cerrarManualmente("venue-a", "count-a")

        assertFalse(cierre.completado)
        assertEquals(ConteoEnCurso.CODIGO_REVISION_DESCONOCIDA, store.leer("venue-a")?.conflictoRevision?.code)
        assertEquals("cancel-b", store.cancelacionesPendientes("venue-b").single().countId)
    }

    private fun borrador(
        venueId: String,
        countId: String,
        revision: Int?,
        lineaId: String,
    ) = BorradorDeConteo(
        venueId = venueId,
        countId = countId,
        type = StockCountType.FULL,
        lineas = listOf(
            StockCountItem(
                id = lineaId,
                productId = "product-$lineaId",
                productName = "Producto $lineaId",
                counted = 3.0,
                countedAt = "2026-09-08T10:00:00Z",
            ),
        ),
        pendientesDeEnviar = setOf(lineaId),
        revision = revision,
        actualizadoEn = 1_700_000_000_000,
    )

    private fun enConflicto(b: BorradorDeConteo, code: String) = b.copy(
        conflictoRevision = ConflictoRevision(
            code = code,
            message = "conflicto",
            venueId = b.venueId,
            countId = b.countId.orEmpty(),
            expectedRevision = b.revision,
        ),
    )

    private data class AdvanceCall(
        val venueId: String,
        val countId: String,
        val expectedRevision: Int,
    )

    private data class FinalCall(val venueId: String, val countId: String, val note: String?, val expectedRevision: Int)
    private data class ConfirmCall(val venueId: String, val countId: String, val expectedRevision: Int)
    private data class CancelCall(val venueId: String, val countId: String, val expectedRevision: Int)

    private fun connectivity(
        red: MutableStateFlow<Boolean> = MutableStateFlow(true),
        servidor: MutableStateFlow<Boolean> = MutableStateFlow(true),
    ) = mockk<ConnectivityMonitor>(relaxed = true) {
        every { isConnected } returns red
        every { isServerReachable } returns servidor
    }

    private fun conflicto(expected: Int, current: Int, status: String = "IN_PROGRESS") = RespuestaHttp(
        409,
        """{"message":"cambió","code":"INVENTORY_COUNT_REVISION_CONFLICT","details":{"venueId":"venue-a","countId":"count-a","expectedRevision":$expected,"currentRevision":$current,"status":"$status"}}""",
    )

    private fun applying(current: Int) = RespuestaHttp(
        409,
        """{"message":"aplicando","code":"STOCK_COUNT_APPLYING","details":{"venueId":"venue-a","countId":"count-a","currentRevision":$current,"status":"APPLYING"}}""",
    )

    private class FakeTransport(
        private val advance: suspend (String, String, List<StockCountItem>, Int) -> RespuestaHttp =
            { _, _, _, revision -> RespuestaHttp(200, """{"success":true,"revision":${revision + 1}}""") },
        private val final: suspend (String, String, List<StockCountItem>, String?, Int) -> RespuestaHttp =
            { _, _, _, _, revision -> RespuestaHttp(200, """{"success":true,"revision":${revision + 1}}""") },
        private val confirm: suspend (String, String, Int) -> RespuestaHttp =
            { _, _, revision -> RespuestaHttp(200, """{"success":true,"revision":${revision + 1}}""") },
        private val cancel: suspend (String, String, Int) -> RespuestaHttp =
            { _, _, revision -> RespuestaHttp(200, """{"success":true,"count":{"revision":${revision + 1}}}""") },
    ) : InventoryCountTransport {
        val advances = mutableListOf<AdvanceCall>()
        val finals = mutableListOf<FinalCall>()
        val confirms = mutableListOf<ConfirmCall>()
        val cancels = mutableListOf<CancelCall>()

        override suspend fun enviarAvance(
            venueId: String,
            countId: String,
            items: List<StockCountItem>,
            expectedRevision: Int,
        ): RespuestaHttp {
            advances += AdvanceCall(venueId, countId, expectedRevision)
            return advance(venueId, countId, items, expectedRevision)
        }

        override suspend fun enviarFinal(
            venueId: String,
            countId: String,
            items: List<StockCountItem>,
            note: String?,
            expectedRevision: Int,
        ): RespuestaHttp {
            finals += FinalCall(venueId, countId, note, expectedRevision)
            return final(venueId, countId, items, note, expectedRevision)
        }

        override suspend fun confirmarConteo(
            venueId: String,
            countId: String,
            expectedRevision: Int,
        ): RespuestaHttp {
            confirms += ConfirmCall(venueId, countId, expectedRevision)
            return confirm(venueId, countId, expectedRevision)
        }

        override suspend fun cancelStockCount(
            venueId: String,
            countId: String,
            expectedRevision: Int,
        ): RespuestaHttp {
            cancels += CancelCall(venueId, countId, expectedRevision)
            return cancel(venueId, countId, expectedRevision)
        }
    }

    /**
     * Doble de disco: el transporte es el único borde externo que se reemplaza. La prueba observa
     * las peticiones reales que construye el coordinador a partir de dos borradores persistidos.
     */
    private class FakeStore(vararg borradores: BorradorDeConteo) : BorradorDeConteoStore {
        private val porVenue = borradores.associateBy { it.venueId }.toMutableMap()
        private val cancelaciones = mutableMapOf<String, MutableList<CancelacionPendienteDeConteo>>()
        var fallarSnapshotReconocido = false
        var fallarGuardado = false
        var fallarQuitarCancelacion = false

        override fun leer(): BorradorDeConteo? = null
        override fun leer(venueId: String): BorradorDeConteo? = porVenue[venueId]
        override fun venuesConTrabajo(): List<String> = (porVenue.keys + cancelaciones.keys).distinct().sorted()
        override fun guardar(borrador: BorradorDeConteo): Boolean {
            if (fallarGuardado) return false
            porVenue[borrador.venueId] = borrador
            return true
        }
        override fun guardar(venueId: String, borrador: BorradorDeConteo): Boolean =
            guardar(borrador.copy(venueId = venueId))
        override fun borrar(): Boolean = true
        override fun borrar(venueId: String): Boolean = porVenue.remove(venueId) != null
        override fun cancelacionesPendientes() = emptyList<String>()
        override fun agregarCancelacionPendiente(countId: String) = true
        override fun quitarCancelacionPendiente(countId: String) = true
        override fun descartarYEncolarCancelacion(countId: String) = true
        override fun descartarYEncolarCancelacion(
            venueId: String,
            countId: String,
            expectedRevision: Int?,
        ): Boolean {
            porVenue.remove(venueId)
            // Como `BorradorDeConteoPrefs`: si ya hay una cancelación de ese conteo, no se agrega otra.
            if (countId.isNotBlank() && cancelaciones[venueId].orEmpty().none { it.countId == countId }) {
                agregarCancelacionPendiente(
                    CancelacionPendienteDeConteo(
                        venueId = venueId,
                        countId = countId,
                        expectedRevision = expectedRevision,
                    ),
                )
            }
            return true
        }
        override fun cancelacionesPendientes(venueId: String): List<CancelacionPendienteDeConteo> =
            cancelaciones[venueId].orEmpty()
        override fun agregarCancelacionPendiente(cancelacion: CancelacionPendienteDeConteo): Boolean {
            val lista = cancelaciones.getOrPut(cancelacion.venueId) { mutableListOf() }
            lista.removeAll { it.countId == cancelacion.countId }
            lista += cancelacion
            return true
        }
        override fun quitarCancelacionPendiente(venueId: String, countId: String): Boolean {
            if (fallarQuitarCancelacion) return false
            cancelaciones[venueId]?.removeAll { it.countId == countId }
            return true
        }
        override fun reconocerPut(
            venueId: String,
            countId: String,
            expectedRevision: Int,
            nuevaRevision: Int,
            sellos: Map<String, Pair<Double, String?>>,
            notaEnviada: String?,
            esFinal: Boolean,
        ): Boolean {
            val actual = porVenue[venueId] ?: return false
            if (actual.countId != countId || actual.revision != expectedRevision) return false
            val vivas = actual.lineas.associate { it.id to (it.counted to it.countedAt) }
            val pendientes = actual.pendientesDeEnviar - sellos.filter { (id, sello) -> vivas[id] == sello }.keys
            val notaReconocida = notaEnviada != null && actual.nota == notaEnviada &&
                ConteoEnCurso.notaPendienteDeEnviar(actual)
            val notaPendiente = if (notaReconocida) false else ConteoEnCurso.notaPendienteDeEnviar(actual)
            porVenue[venueId] = actual.copy(
                revision = nuevaRevision,
                pendientesDeEnviar = pendientes,
                notaPendienteDeEnviar = notaPendiente,
                revisionConPutFinalConfirmado = nuevaRevision.takeIf {
                    esFinal && pendientes.isEmpty() && !notaPendiente
                },
            )
            return true
        }

        override fun reconocerPutDesdeMemoria(
            venueId: String,
            countId: String,
            expectedRevision: Int,
            nuevaRevision: Int,
            snapshot: BorradorDeConteo,
            durableAlSeleccionar: BorradorDeConteo?,
            sellos: Map<String, Pair<Double, String?>>,
        ): Boolean {
            if (fallarSnapshotReconocido) return false
            val vigentes = snapshot.lineas.associate { it.id to (it.counted to it.countedAt) }
            porVenue[venueId] = snapshot.copy(
                revision = nuevaRevision,
                pendientesDeEnviar = snapshot.pendientesDeEnviar -
                    sellos.filter { (id, sello) -> vigentes[id] == sello }.keys,
                revisionConPutFinalConfirmado = null,
            )
            return true
        }

        override fun guardarSnapshotReconocido(
            venueId: String,
            countId: String,
            revisionReconocida: Int,
            borrador: BorradorDeConteo,
            durableAlSeleccionar: BorradorDeConteo?,
        ): Boolean {
            if (fallarSnapshotReconocido) return false
            porVenue[venueId] = borrador.copy(venueId = venueId, countId = countId, revision = revisionReconocida)
            return true
        }
    }
}

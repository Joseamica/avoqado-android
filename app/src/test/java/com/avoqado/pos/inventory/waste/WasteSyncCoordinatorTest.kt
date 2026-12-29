package com.avoqado.pos.inventory.waste

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.conUnaSolaSesion
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.inventory.data.RespuestaHttp
import com.avoqado.pos.inventory.waste.data.BloqueoDeMermaPorPlan
import com.avoqado.pos.inventory.waste.data.EstadoMerma
import com.avoqado.pos.inventory.waste.data.PendingWasteDao
import com.avoqado.pos.inventory.waste.data.PendingWasteEntity
import com.avoqado.pos.inventory.waste.data.TransporteDeMerma
import com.avoqado.pos.inventory.waste.data.WasteCatalogItem
import com.avoqado.pos.inventory.waste.data.WasteSyncCoordinator
import com.avoqado.pos.inventory.waste.data.esperaAntesDeReintentar
import com.avoqado.pos.inventory.waste.domain.PinDeMerma
import com.avoqado.pos.inventory.waste.domain.WasteReason
import com.avoqado.pos.inventory.waste.presentation.explicacionDeFila
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * El motor de la merma: registrar (siempre en disco ANTES de la red) y drenar (el desenlace lo
 * decide el CÓDIGO del servidor, con la sesión de quien la capturó y al venue donde se capturó).
 *
 * La cola corre el SQL real ([ColaDeMermaSobreSqlite]); la red es un transporte falso que apunta
 * qué se le mandó. Espejo exacto de `WasteSyncCoordinatorTests.swift` de avoqado-ios.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WasteSyncCoordinatorTest {

    private companion object {
        const val FOLIO = "3f9c2c1e-5b7a-4c1d-9e8f-0a1b2c3d4e5f"
        const val VENUE = "venue-centro"
        const val YO = "yo"
        val ITEM = WasteCatalogItem("RAW_MATERIAL", "rm-1", "Aguacate", "AGU-01", "kg")
        val CREADO = RespuestaHttp(201, """{"reportId":"r1","declared":"3","deducted":"3","unrecorded":"0"}""")
        val PIN = PinDeMerma(folio = FOLIO, token = "tok-1", sello = 7)
    }

    /** Apunta lo que se le mandó y contesta lo que se le diga. */
    private class TransporteFalso(
        var respuesta: (PendingWasteEntity) -> RespuestaHttp = { CREADO },
        var retrasoMs: Long = 0L,
        var alEnviar: (PendingWasteEntity) -> Unit = {},
    ) : TransporteDeMerma {
        val foliosEnviados = mutableListOf<String>()
        val venuesEnviados = mutableListOf<String>()
        private var enVuelo = 0
        var maxEnVuelo = 0
        override suspend fun enviar(fila: PendingWasteEntity): RespuestaHttp {
            foliosEnviados += fila.idempotencyKey
            venuesEnviados += fila.venueId
            alEnviar(fila)
            enVuelo++
            maxEnVuelo = maxOf(maxEnVuelo, enVuelo)
            try {
                if (retrasoMs > 0) delay(retrasoMs)
                return respuesta(fila)
            } finally {
                enVuelo--
            }
        }

        var respuestaDeAnulacion = RespuestaHttp(0, "")
        val anuladasPor = mutableListOf<String>()
        override suspend fun anular(fila: PendingWasteEntity, porStaffId: String): RespuestaHttp {
            anuladasPor += porStaffId
            return respuestaDeAnulacion
        }
    }

    /**
     * La MISMA cola, pero la escritura indicada tarda: es lo que tarda Room cuando la base está
     * ocupada. Sirve para que un plazo venza justo a media escritura (Codex r1).
     */
    private class ColaLenta(
        private val base: ColaDeMermaSobreSqlite,
        private val alReclamar: Long = 0L,
        private val alMarcar: Long = 0L,
    ) : PendingWasteDao by base {
        override suspend fun reclamar(ahora: Long, staffId: String): PendingWasteEntity? =
            base.reclamar(ahora, staffId).also { if (alReclamar > 0) delay(alReclamar) }

        override suspend fun marcar(folio: String, estado: String, codigo: String?, proximoIntentoEn: Long): Int {
            if (alMarcar > 0) delay(alMarcar)
            return base.marcar(folio, estado, codigo, proximoIntentoEn)
        }
    }

    private val cola = ColaDeMermaSobreSqlite()
    private var sesion: String? = YO
    private var bloqueadas: Set<String> = emptySet()
    private val bloqueo = BloqueoDeMermaPorPlan(
        mockk {
            every { venuesConMermaBloqueada } answers { bloqueadas }
            every { venuesConMermaBloqueada = any() } answers { bloqueadas = firstArg() }
        },
        mockk(),
        CatalogoDeMermaFalso(),
    )

    private fun TestScope.motor(
        transporte: TransporteDeMerma = TransporteFalso(),
        dao: PendingWasteDao = cola,
        /** hz:45c542ef:D4: quién dejó su sesión guardada en la caja. */
        guardadas: List<String> = emptyList(),
    ): WasteSyncCoordinator {
        val almacen = mockk<SecureStorage> {
            every { userId } answers { sesion }
            every { generacion } returns 1L
        }.conUnaSolaSesion()
        if (guardadas.isNotEmpty()) {
            every { almacen.sesionesGuardadas } returns guardadas.map { com.avoqado.pos.core.data.local.SesionGuardada(it, "access-$it", "refresh-$it") }
            every { almacen.tieneSesion(any()) } answers { firstArg<String>() == sesion || firstArg<String>() in guardadas }
        }
        val red = mockk<ConnectivityMonitor> {
            every { isConnected } returns MutableStateFlow(true)
            every { isServerReachable } returns MutableStateFlow(true)
        }
        return WasteSyncCoordinator(dao, transporte, almacen, red, bloqueo).apply {
            reloj = { currentTime }
            zona = ZoneId.of("America/Mexico_City")
        }
    }

    private fun fila(folio: String = FOLIO, staffId: String = YO, venueId: String = VENUE, creadaEn: Long = 0L) =
        PendingWasteEntity(
            idempotencyKey = folio, venueId = venueId, staffId = staffId, itemType = "RAW_MATERIAL",
            itemId = "rm-1", itemName = "Aguacate", unit = "kg", quantity = "3", reasonCode = "SPOILED",
            note = null, clientOccurredAt = "2026-09-22T12:00:00-06:00", estado = EstadoMerma.PENDING,
            creadaEn = creadaEn,
        )

    // MARK: - Registrar

    /**
     * 🔴 La pregunta 2 de `todo-funciona-sin-red.md`: si el proceso muere entre el toque y el POST,
     * ¿se pierde algo? Registrar escribe la fila y NO toca la red: encolar en el `catch` del POST
     * sería tarde. La cantidad tecleada con coma se guarda ya normalizada, con su folio.
     */
    @Test
    fun `registrar escribe la fila en disco y no toca la red`() = runTest {
        val transporte = TransporteFalso()
        val folio = motor(transporte).registrar(VENUE, YO, ITEM, "3,5", WasteReason.SPOILED, null).getOrThrow()

        assertEquals(0, transporte.foliosEnviados.size)
        val f = cola.todas().single()
        assertEquals(folio, f.idempotencyKey)
        assertEquals(EstadoMerma.PENDING, f.estado)
        assertEquals(VENUE, f.venueId)
        assertEquals(YO, f.staffId)
        assertEquals("3.5", f.quantity)
        assertEquals("kg", f.unit)
        assertEquals("SPOILED", f.reasonCode)
        assertTrue("sin zona: ${f.clientOccurredAt}", f.clientOccurredAt.endsWith("-06:00"))
    }

    /** Una cantidad que el servidor rechazaría (422 permanente) no llega a la cola. */
    @Test
    fun `una cantidad invalida se rechaza antes de escribir la fila`() = runTest {
        assertTrue(motor().registrar(VENUE, YO, ITEM, "1,234.5", WasteReason.SPOILED, null).isFailure)
        assertEquals(0, cola.todas().size)
    }

    /** OTHER sin nota tampoco: el servidor lo rechaza con 422 permanente. */
    @Test
    fun `OTHER sin nota se rechaza antes de escribir la fila`() = runTest {
        assertTrue(motor().registrar(VENUE, YO, ITEM, "3", WasteReason.OTHER, "   ").isFailure)
        assertEquals(0, cola.todas().size)
    }

    // MARK: - Con el PIN del gerente (permisos 4e-4, hz:1c2e2347:D7)

    /**
     * 🔴 El PIN autoriza UNA merma: la de su folio. Los dos quedan en disco antes de la red: si la app muere entre «Confirmar» y la
     * subida, la fila sale después con el mismo folio y el mismo token, sin otro PIN.
     */
    @Test
    fun `con PIN la fila guarda el folio y el token antes de la red`() = runTest {
        val transporte = TransporteFalso()
        val folio = motor(transporte).registrar(VENUE, YO, ITEM, "3", WasteReason.SPOILED, null, PIN).getOrThrow()

        assertEquals(0, transporte.foliosEnviados.size)
        assertEquals(FOLIO, folio)
        val f = cola.todas().single()
        assertEquals(FOLIO, f.idempotencyKey)
        assertEquals("tok-1", f.autorizacion)
        assertEquals(EstadoMerma.PENDING, f.estado)
    }

    /** Quien tiene el permiso registra como siempre: el folio nace en el motor, uno por merma. */
    @Test
    fun `sin PIN, folio nuevo y autorizacion nula`() = runTest {
        val motor = motor()
        val folios = List(2) { motor.registrar(VENUE, YO, ITEM, "3", WasteReason.SPOILED, null).getOrThrow() }.toSet()

        assertEquals(2, folios.size)
        assertEquals(folios, cola.todas().map { it.idempotencyKey }.toSet())
        assertEquals(listOf(null, null), cola.todas().map { it.autorizacion })
    }

    /** El token se manda igual en cada reenvío del folio: si se perdiera en el camino, la merma se quedaría sin su autorización. */
    @Test
    fun `el token sigue identico al releer, reclamar, pasar por PLAN_BLOCKED y volver a enviar`() = runTest {
        val enviados = mutableListOf<Pair<String, String?>>()
        val transporte = TransporteFalso(
            respuesta = { RespuestaHttp(403, """{"error":"Forbidden","featureCode":"INVENTORY_TRACKING"}""") },
            alEnviar = { enviados += it.idempotencyKey to it.autorizacion },
        )
        val motor = motor(transporte)
        motor.registrar(VENUE, YO, ITEM, "3", WasteReason.SPOILED, null, PIN).getOrThrow()
        assertEquals("tok-1", cola.porFolio(FOLIO)?.autorizacion)

        motor.drenarAhora()
        val bloqueada = cola.todas().single()
        assertEquals(EstadoMerma.PLAN_BLOCKED, bloqueada.estado)
        assertEquals("tok-1", bloqueada.autorizacion)

        transporte.respuesta = { CREADO }
        testScheduler.advanceTimeBy(3_600_000)
        motor.drenarAhora()

        assertEquals(List(2) { FOLIO to "tok-1" }, enviados)
        assertEquals(0, cola.todas().size)
    }

    /**
     * 🔴 `encolar` es IGNORE: con un folio que ya está no escribe ni avisa. El folio ahora lo trae la pantalla, así que contestar
     * «guardada» sería perder la segunda merma en silencio: falla, y la captura se queda.
     */
    @Test
    fun `un folio que ya esta en la cola falla y no pisa la fila`() = runTest {
        val motor = motor()
        motor.registrar(VENUE, YO, ITEM, "3", WasteReason.SPOILED, null, PIN).getOrThrow()
        val original = cola.todas().single()

        val repetida = motor.registrar(
            VENUE, YO, ITEM.copy(itemId = "rm-2", name = "Jitomate"), "5", WasteReason.EXPIRED, null, PIN.copy(token = "tok-2"),
        )

        assertTrue(repetida.isFailure)
        assertEquals("No se pudo guardar la merma. Vuelve a intentarlo.", repetida.exceptionOrNull()?.message)
        assertEquals(original, cola.todas().single())
    }

    /** El PIN caducó o ya se usó: reintentar no lo revive. Se detiene y la fila dice qué hacer con ella. */
    @Test
    fun `AUTORIZACION_NO_SIRVE queda en revision, no reintenta y dice que hacer`() = runTest {
        val transporte = TransporteFalso(
            respuesta = { RespuestaHttp(403, """{"code":"AUTORIZACION_NO_SIRVE","message":"La autorización ya no sirve para esta merma."}""") },
        )
        val motor = motor(transporte)
        motor.registrar(VENUE, YO, ITEM, "3", WasteReason.SPOILED, null, PIN).getOrThrow()

        motor.drenarAhora()
        testScheduler.advanceTimeBy(3_600_000)
        motor.drenarAhora()

        assertEquals(1, transporte.foliosEnviados.size)
        val f = cola.todas().single()
        assertEquals(EstadoMerma.NEEDS_REVIEW, f.estado)
        assertEquals("AUTORIZACION_NO_SIRVE", f.ultimoCodigo)
        assertEquals("La autorización del gerente ya no sirve. Descártala y regístrala de nuevo con su PIN.", explicacionDeFila(f))
    }

    // MARK: - Drenar

    @Test
    fun `un 201 cierra la fila`() = runTest {
        cola.encolar(fila())
        motor().drenarAhora()
        assertEquals(0, cola.todas().size)
    }

    /**
     * Sin red la merma se queda, con su folio, y espera su turno: no se reintenta en ráfaga. Cuando
     * pasa la espera sale con el MISMO folio, que el servidor deduplica.
     */
    @Test
    fun `sin red se queda y se reintenta con el mismo folio tras esperar`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(respuesta = { RespuestaHttp(0, "sin red") })
        val motor = motor(transporte)

        motor.drenarAhora()
        assertEquals(EstadoMerma.PENDING, cola.todas().single().estado)
        motor.drenarAhora()
        assertEquals(listOf(FOLIO), transporte.foliosEnviados)

        transporte.respuesta = { CREADO }
        testScheduler.advanceTimeBy(esperaAntesDeReintentar(1) + 1)
        motor.drenarAhora()
        assertEquals(listOf(FOLIO, FOLIO), transporte.foliosEnviados)
        assertEquals(0, cola.todas().size)
    }

    @Test
    fun `un 409 WASTE_VOIDED deja la fila anulada y no la reenvia`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(respuesta = { RespuestaHttp(409, """{"code":"WASTE_VOIDED"}""") }).apply {
            // Un desenlace DEFINITIVO del `void` (sin permiso): se cierra aunque no se sepa el autor.
            respuestaDeAnulacion = RespuestaHttp(403, """{"code":"WASTE_PERMISSION_DENIED"}""")
        }
        val motor = motor(transporte)

        motor.drenarAhora()
        assertEquals(EstadoMerma.VOIDED, cola.todas().single().estado)

        testScheduler.advanceTimeBy(3_600_000)
        motor.drenarAhora()
        assertEquals(1, transporte.foliosEnviados.size)
    }

    @Test
    fun `un 422 deja la fila en revision, ni la borra ni la reintenta`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(respuesta = { RespuestaHttp(422, """{"code":"QUANTITY_TOO_LARGE"}""") })
        val motor = motor(transporte)

        motor.drenarAhora()
        val f = cola.todas().single()
        assertEquals(EstadoMerma.NEEDS_REVIEW, f.estado)
        assertEquals("QUANTITY_TOO_LARGE", f.ultimoCodigo)

        testScheduler.advanceTimeBy(3_600_000)
        motor.drenarAhora()
        assertEquals(1, transporte.foliosEnviados.size)
    }

    /** El bloqueo de plan no pide nada al cajero: se reintenta solo y sube cuando el plan vuelve. */
    @Test
    fun `un 403 de plan queda bloqueado y sube solo cuando el plan vuelve`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(
            respuesta = { RespuestaHttp(403, """{"error":"Forbidden","featureCode":"INVENTORY_TRACKING"}""") },
        )
        val motor = motor(transporte)

        motor.drenarAhora()
        assertEquals(EstadoMerma.PLAN_BLOCKED, cola.todas().single().estado)
        assertTrue("Va a salir sola: la caja le conserva su sesión (hz:45c542ef:D4)", motor.faltaSubirDe(YO))

        transporte.respuesta = { CREADO }
        testScheduler.advanceTimeBy(3_600_000)
        motor.drenarAhora()
        assertEquals(0, cola.todas().size)
    }

    /**
     * 🔴 Review Focus 3 — cada fila viaja al venue en el que se CAPTURÓ, no al activo: el motor le da
     * la fila entera al transporte, y el transporte arma la URL con `fila.venueId`
     * (`WasteRepositoryTest` lo fija contra un servidor de verdad).
     */
    @Test
    fun `cada fila se manda al venue en el que se capturo`() = runTest {
        cola.encolar(fila(folio = "a", venueId = "venue-centro", creadaEn = 1L))
        cola.encolar(fila(folio = "b", venueId = "venue-sur", creadaEn = 2L))
        val transporte = TransporteFalso()

        motor(transporte).drenarAhora()

        assertEquals(listOf("venue-centro", "venue-sur"), transporte.venuesEnviados)
    }

    /**
     * 🔴 Spec §5: la merma sube con la sesión de quien la capturó. Si el aparato cambió de usuario,
     * la fila de la persona anterior NO sube con la credencial de la nueva — el servidor toma el
     * autor del token y la merma quedaría a nombre de quien no la registró. Se queda, con dueño.
     */
    @Test
    fun `una fila de otra persona no sube con la sesion actual`() = runTest {
        cola.encolar(fila(staffId = "persona-A"))
        sesion = "persona-B"
        val transporte = TransporteFalso()

        motor(transporte).drenarAhora()

        assertEquals(0, transporte.foliosEnviados.size)
        assertEquals(EstadoMerma.PENDING, cola.todas().single().estado)
    }

    /**
     * 🔴 Spec §5: «cada envío se ata a su sesión EN EL MOMENTO de la petición». Si el usuario cambia
     * A MEDIA VUELTA (el cambio por PIN no espera a que el drenado termine), la fila siguiente —aunque
     * ya estaba reclamada— no puede salir con la credencial nueva: vuelve a la cola, sin contarse como
     * intento, y espera a su dueño.
     */
    @Test
    fun `si la sesion cambia a media vuelta, lo que sigue no sale con la sesion nueva`() = runTest {
        cola.encolar(fila(folio = "a", creadaEn = 1L))
        cola.encolar(fila(folio = "b", creadaEn = 2L))
        val transporte = TransporteFalso(alEnviar = { sesion = "otra-persona" })

        motor(transporte).drenarAhora()

        assertEquals(listOf("a"), transporte.foliosEnviados)
        val b = cola.todas().single()
        assertEquals("b", b.idempotencyKey)
        assertEquals(EstadoMerma.PENDING, b.estado)
        assertEquals(0, b.intentos)
    }

    /** Sin sesión no se manda nada: no hay a nombre de quién. */
    @Test
    fun `sin sesion no se manda nada`() = runTest {
        cola.encolar(fila())
        sesion = null
        val transporte = TransporteFalso()

        motor(transporte).drenarAhora()

        assertEquals(0, transporte.foliosEnviados.size)
    }

    /**
     * Un solo trabajador: dos drenados a la vez nunca tienen dos envíos en el aire, y cada fila sale
     * una sola vez. (El CAS de la cola ya impide mandar la MISMA fila dos veces; lo que el candado del
     * motor agrega es el orden: sin él, dos drenados mandarían dos filas distintas en paralelo.)
     */
    @Test
    fun `dos drenados concurrentes nunca tienen dos envios en el aire`() = runTest {
        cola.encolar(fila(folio = "a", creadaEn = 1L))
        cola.encolar(fila(folio = "b", creadaEn = 2L))
        val transporte = TransporteFalso(retrasoMs = 50)
        val motor = motor(transporte)

        listOf(async { motor.drenarAhora() }, async { motor.drenarAhora() }).awaitAll()

        assertEquals(1, transporte.maxEnVuelo)
        assertEquals(listOf("a", "b"), transporte.foliosEnviados)
    }

    // MARK: - Lo que Codex r1 encontró en el drenado

    /**
     * 🔴 Codex r1 (P1): un 200 que NO es del contrato —un portal cautivo, un proxy— borraba la única
     * copia de la merma sin que existiera en el servidor. Sin `reportId` la fila se queda, con su
     * folio, y se reintenta; si sí había llegado, el servidor deduplica.
     */
    @Test
    fun `un 2xx sin la confirmacion del contrato no borra la merma`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(respuesta = { RespuestaHttp(200, "<html>Bienvenido al WiFi</html>") })

        motor(transporte).drenarAhora()

        val f = cola.todas().single()
        assertEquals(EstadoMerma.PENDING, f.estado)
        assertEquals(FOLIO, f.idempotencyKey)
        assertEquals("SIN_CONFIRMACION", f.ultimoCodigo)
        assertEquals(1, f.intentos)
    }

    /**
     * 🔴 Codex r1 (P1): si la sesión cambia MIENTRAS la fila viaja y el envío no se confirma (la
     * credencial de la otra persona lo frenó en la red), esa falla es del relevo, no de la merma: la
     * fila vuelve a esperar a su dueño sin contarse como intento.
     */
    @Test
    fun `si la sesion cambia durante el envio y no se confirma, la fila vuelve sin contar intento`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(
            alEnviar = { sesion = "persona-B" },
            respuesta = { RespuestaHttp(0, "la credencial no es la de quien registró la merma") },
        )

        motor(transporte).drenarAhora()

        val f = cola.todas().single()
        assertEquals(EstadoMerma.PENDING, f.estado)
        assertEquals(YO, f.staffId)
        assertEquals(0, f.intentos)
    }

    /**
     * 🔴 Codex r1: si el plazo del cierre de sesión vence mientras se ESCRIBE el desenlace (la base
     * tarda), la fila se quedaba en `SENDING` — sin subir y sin poderse descartar — hasta reiniciar
     * la app. El desenlace se escribe entero aunque el plazo haya vencido.
     */
    @Test
    fun `si el plazo vence mientras se escribe el desenlace, la fila no se queda en SENDING`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(respuesta = { RespuestaHttp(503, "") }, retrasoMs = 4_990)

        motor(transporte, ColaLenta(cola, alMarcar = 100)).vaciarAntesDeCerrarSesion(staffId = YO, plazoMs = 5_000)

        val f = cola.todas().single()
        assertEquals(EstadoMerma.PENDING, f.estado)
        assertEquals(1, f.intentos)
    }

    /** Lo mismo al RECLAMAR: si el plazo vence al regresar del reclamo, la fila vuelve a la cola. */
    @Test
    fun `si el plazo vence justo al reclamar, la fila vuelve a la cola`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso()

        motor(transporte, ColaLenta(cola, alReclamar = 100)).vaciarAntesDeCerrarSesion(staffId = YO, plazoMs = 50)

        val f = cola.todas().single()
        assertEquals(EstadoMerma.PENDING, f.estado)
        assertEquals(0, f.intentos)
    }

    /**
     * 🔴 Codex r1: el gerente anula, el servidor crea la lápida y la respuesta se pierde; la fila
     * vuelve a la cola y el drenado recibe `WASTE_VOIDED`. Se cerraba SIN autor. Ahora se le pide la
     * lápida al `void` (idempotente: devuelve la autoría canónica aunque la pida otro) y se guarda
     * quién la anuló y CUÁNDO, con la hora del servidor.
     */
    @Test
    fun `un 409 WASTE_VOIDED recupera de la lapida quien la anulo y cuando`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(respuesta = { RespuestaHttp(409, """{"code":"WASTE_VOIDED"}""") }).apply {
            respuestaDeAnulacion = RespuestaHttp(
                200,
                """{"outcome":"VOIDED","voidedByStaffId":"gerente-1","voidedAt":"2026-09-22T18:00:00.000Z"}""",
            )
        }

        motor(transporte).drenarAhora()

        val f = cola.todas().single()
        assertEquals(EstadoMerma.VOIDED, f.estado)
        assertEquals("gerente-1", f.cerradaPorStaffId)
        assertEquals(Instant.parse("2026-09-22T18:00:00.000Z").toEpochMilli(), f.cerradaEn)
        assertEquals(listOf(YO), transporte.anuladasPor)
    }

    /**
     * 🔴 Codex r2: si la lápida no se pudo LEER (red, 5xx), la merma se cerraba para siempre sin autor ni
     * hora: nadie volvía a preguntar. Ahora la fila se queda y el siguiente drenado lo intenta de nuevo —
     * el servidor contesta otra vez `WASTE_VOIDED` y esta vez sí se recupera la autoría.
     */
    @Test
    fun `si la lapida no se pudo leer, la anulacion se reintenta en vez de cerrarse sin autor`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(respuesta = { RespuestaHttp(409, """{"code":"WASTE_VOIDED"}""") }).apply {
            respuestaDeAnulacion = RespuestaHttp(503, "")
        }
        val motor = motor(transporte)

        motor.drenarAhora()

        val pendiente = cola.todas().single()
        assertEquals(EstadoMerma.PENDING, pendiente.estado)
        assertEquals("WASTE_VOIDED", pendiente.ultimoCodigo)

        transporte.respuestaDeAnulacion = RespuestaHttp(
            200,
            """{"outcome":"VOIDED","voidedByStaffId":"gerente-1","voidedAt":"2026-09-22T18:00:00.000Z"}""",
        )
        testScheduler.advanceTimeBy(3_600_000)
        motor.drenarAhora()

        val cerrada = cola.todas().single()
        assertEquals(EstadoMerma.VOIDED, cerrada.estado)
        assertEquals("gerente-1", cerrada.cerradaPorStaffId)
    }

    // MARK: - Al cerrar sesión

    /**
     * Al cerrar sesión o cambiar de usuario se intenta subir lo PROPIO, con un plazo corto: salir del
     * turno no debe dejar la merma esperando a que esa persona vuelva a ESE aparato. Lo ajeno no se
     * toca, y lo que no alcance se queda con su dueño.
     */
    @Test
    fun `al cerrar sesion se intenta vaciar lo propio`() = runTest {
        cola.encolar(fila(folio = "mia", staffId = YO, creadaEn = 1L))
        cola.encolar(fila(folio = "ajena", staffId = "otra-persona", creadaEn = 2L))
        val transporte = TransporteFalso()

        motor(transporte).vaciarAntesDeCerrarSesion(staffId = YO, plazoMs = 5_000)

        assertEquals(listOf("mia"), transporte.foliosEnviados)
        assertEquals(listOf("ajena"), cola.todas().map { it.idempotencyKey })
    }

    /**
     * 🔴 El plazo NO puede retener el cierre de sesión: con la red colgada, la persona sale igual.
     * Y la fila que estaba saliendo no se queda atorada en `SENDING` —que sólo se sana al reiniciar
     * la app—: vuelve a la cola, con su dueño y su folio, y el envío abandonado no cuenta como intento.
     */
    @Test
    fun `con la red colgada el cierre de sesion no se cuelga y la fila vuelve a la cola`() = runTest {
        cola.encolar(fila())
        val transporte = TransporteFalso(retrasoMs = Long.MAX_VALUE / 2)
        val inicio = currentTime

        motor(transporte).vaciarAntesDeCerrarSesion(staffId = YO, plazoMs = 5_000)

        assertTrue("tardó ${currentTime - inicio} ms", currentTime - inicio <= 5_000)
        val f = cola.todas().single()
        assertEquals(EstadoMerma.PENDING, f.estado)
        assertEquals(YO, f.staffId)
        assertEquals(FOLIO, f.idempotencyKey)
        assertEquals(0, f.intentos)
    }

    /** hz:45c542ef:D4: al volver la red sube primero la merma de quien ya se fue; quien está y no debe nada no la espera para cambiar de persona. */
    @Test
    fun `quien sale sin merma no espera a que termine de subir la de otra persona`() = runTest {
        cola.encolar(fila())
        val motor = motor(TransporteFalso(retrasoMs = 60_000))
        val subiendo = async { motor.drenarAhora() }
        runCurrent()

        motor.vaciarAntesDeCerrarSesion(staffId = "otra-persona")

        assertEquals(0L, currentTime)
        subiendo.cancel()
    }

    @Test
    fun `quien sale con merma solo espera la suya aunque se este subiendo la de otra persona`() = runTest {
        cola.encolar(fila(folio = "a", staffId = "otra-persona", creadaEn = 1L))
        cola.encolar(fila(folio = "b", staffId = YO, creadaEn = 2L))
        val transporte = TransporteFalso()
        transporte.alEnviar = { transporte.retrasoMs = if (it.staffId == YO) 100 else 60_000 }
        sesion = "otra-persona"
        val motor = motor(transporte, guardadas = listOf(YO))
        val subiendo = async { motor.drenarAhora() }
        runCurrent()

        motor.vaciarAntesDeCerrarSesion(staffId = YO)

        assertEquals("Lo que tardó la suya", 100L, currentTime)
        assertFalse(motor.faltaSubirDe(YO))
        assertTrue(motor.faltaSubirDe("otra-persona"))
        subiendo.cancel()
    }

    // MARK: - Arranque

    /**
     * 🔴 Review Focus 4 — al arrancar, lo que quedó en `SENDING` (el proceso murió entre el POST y la
     * respuesta) vuelve a la cola y sale con el MISMO folio, y con el PIN del gerente que la autorizó.
     */
    @Test
    fun `al arrancar, lo que quedo en SENDING vuelve a salir con su folio`() = runTest {
        cola.encolar(fila().copy(estado = EstadoMerma.SENDING, autorizacion = "tok-1"))
        val tokens = mutableListOf<String?>()
        val transporte = TransporteFalso(alEnviar = { tokens += it.autorizacion })
        val motor = motor(transporte)

        motor.start(backgroundScope)
        runCurrent()

        assertEquals(listOf(FOLIO), transporte.foliosEnviados)
        assertEquals(listOf<String?>("tok-1"), tokens)
        assertNull(cola.todas().singleOrNull())
        motor.stop()
    }

    // MARK: - Bloqueo de plan

    /**
     * Un 403 de plan marca la sucursal DE LA FILA: es lo que hace que «Más» y la pantalla digan
     * «Incluido en el Plan Premium». No marca la sucursal activa.
     */
    @Test
    fun `un 403 de plan marca como bloqueada la sucursal de la fila`() = runTest {
        cola.encolar(fila(venueId = "venue-sur"))
        val transporte = TransporteFalso(
            respuesta = { RespuestaHttp(403, """{"error":"Forbidden","featureCode":"INVENTORY_TRACKING"}""") },
        )

        motor(transporte).drenarAhora()

        assertTrue(bloqueo.estaBloqueado("venue-sur"))
        assertFalse(bloqueo.estaBloqueado(VENUE))
    }

    /**
     * 🔴 Un 201 NO levanta el bloqueo: el servidor recupera un folio ya aplicado ANTES del candado
     * de plan, así que ese 201 no prueba que el plan esté activo. Sólo lo levanta preguntarle.
     */
    @Test
    fun `un 201 no levanta el bloqueo de plan`() = runTest {
        bloqueo.bloquear(VENUE)
        cola.encolar(fila())

        motor().drenarAhora()

        assertEquals(0, cola.todas().size)
        assertTrue(bloqueo.estaBloqueado(VENUE))
    }

    /** La espera entre reintentos crece y tiene tope: ni ráfaga ni silencio de horas. */
    @Test
    fun `la espera entre reintentos crece y tiene tope`() {
        assertEquals(30_000L, esperaAntesDeReintentar(1))
        assertEquals(60_000L, esperaAntesDeReintentar(2))
        assertEquals(15 * 60_000L, esperaAntesDeReintentar(20))
    }
}

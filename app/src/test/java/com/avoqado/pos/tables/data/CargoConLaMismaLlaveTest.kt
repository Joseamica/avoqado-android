package com.avoqado.pos.tables.data

import com.avoqado.pos.core.data.local.PayloadCache
import com.avoqado.pos.core.data.local.database.CachedPayloadDao
import com.avoqado.pos.core.data.network.ApiService
import com.avoqado.pos.core.data.sync.SyncOutbox
import io.mockk.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

/**
 * hz:6d7988af:D4, la misma llave: «Aplicar» un cobro por servicio en MESAS manda la llave del toque en el POST (`httpOperation`) y, si
 * la red falla, la cola encola el intent con ESE MISMO id. Así, si el POST sí entró y se perdió la respuesta, el SERVIDOR encuentra su
 * recibo y el reenvío no vuelve a poner un cargo que la cajera ya quitó (como Square y Stripe: una llave por operación).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CargoConLaMismaLlaveTest {
    private val venue = "venue-d4"
    private val aparato = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"

    private class Mundo(val repo: TableServiceRepository, val api: ApiService, val encolados: MutableList<Triple<String, JsonObject, String>>, val sesion: TableSession)

    /** Lo que la cola de esta caja tiene por subir de la cuenta. */
    private val enCola = mutableListOf<com.avoqado.pos.core.data.sync.FilaDeLaOrden>()

    private fun mundo(deviceId: String = aparato, sesion: TableSession = TableSession()): Mundo {
        val api = mockk<ApiService>()
        val encolados = mutableListOf<Triple<String, JsonObject, String>>()
        val outbox = mockk<SyncOutbox>()
        every { outbox.deviceId } returns deviceId
        coEvery { outbox.trabajoEnCamino(any(), any()) } returns false
        coEvery { outbox.separacionEnCamino(any(), any()) } returns false
        coEvery { outbox.filasSinResolverDeLaOrden(any(), any()) } answers { enCola.toList() }
        coEvery { outbox.enqueue(venue, any(), any(), any()) } answers {
            encolados += Triple(secondArg(), thirdArg(), arg(3))
            arg(3)
        }
        val repo = TableServiceRepository(
            api, PayloadCache(mockk<CachedPayloadDao>(relaxed = true)), outbox, sesion, mockk(relaxed = true),
            TableRoundDraftStore(kotlin.io.path.createTempDirectory("misma-llave").toFile()), coloresDeMesaEnMemoria(),
        )
        return Mundo(repo, api, encolados, sesion)
    }

    @Test fun `en linea el POST lleva la llave del toque con la identidad del aparato y no encola nada`() = runTest {
        val m = mundo()
        val cuerpo = slot<ApplyServiceChargeRequest>()
        coEvery { m.api.applyServiceCharge(venue, "orden-1", capture(cuerpo)) } returns SimpleSuccessResponse(success = true)
        assertEquals(Aplicado.AHORA, m.repo.applyServiceCharge(venue, "orden-1", "sc-1").getOrThrow())
        val llave = cuerpo.captured.httpOperation!!
        assertEquals(1, llave.version)
        assertEquals(aparato, llave.deviceId)
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(llave.id))
        assertEquals("sc-1", cuerpo.captured.serviceChargeId)
        assertTrue(m.encolados.isEmpty())
    }

    @Test fun `P1 la red cae a media llamada - la cola lleva el MISMO id que la llave del POST`() = runTest {
        val m = mundo()
        val cuerpo = slot<ApplyServiceChargeRequest>()
        coEvery { m.api.applyServiceCharge(venue, "orden-1", capture(cuerpo)) } throws java.net.SocketTimeoutException("sin respuesta")
        assertEquals(Aplicado.AL_SINCRONIZAR, m.repo.applyServiceCharge(venue, "orden-1", "sc-1").getOrThrow()) // hz:95925cb6:D12
        val (tipo, payload, id) = m.encolados.single()
        assertEquals("APPLY_SERVICE_CHARGE", tipo)
        assertEquals(cuerpo.captured.httpOperation!!.id, id)
        assertEquals("orden-1", payload["orderId"]!!.jsonPrimitive.content)
        assertEquals("sc-1", payload["serviceChargeId"]!!.jsonPrimitive.content)
    }

    @Test fun `D2 la fila lleva lo que valia el cobro al tocarlo, aunque sea lo de fabrica`() = runTest {
        val m = mundo()
        coEvery { m.api.applyServiceCharge(venue, "orden-1", any()) } throws java.net.ConnectException("sin red")
        m.repo.applyServiceCharge(venue, "orden-1", "sc-1", ServiceChargeOption("sc-1", "Servicio", "PERCENTAGE", 12.5)).getOrThrow()
        m.repo.applyServiceCharge(venue, "orden-1", "sc-2", ServiceChargeOption("sc-2", "Descorche", value = 0.0)).getOrThrow()
        assertEquals(listOf("""{"id":"sc-1","name":"Servicio","type":"PERCENTAGE","value":12.5}""", """{"id":"sc-2","name":"Descorche","type":"FIXED_AMOUNT","value":0.0}"""),
            m.encolados.map { it.second["cobro"].toString() })
    }

    @Test fun `D2 una cuenta abierta sin red va directo a la cola, nunca al SERVIDOR`() = runTest {
        val local = "4d58d6f7-02aa-448b-aeeb-d521fc907f07"
        val m = mundo(sesion = TableSession().apply { start(TableSession.Active("t1", "5", null, local, "LOCAL", 1, 0, TableSession.Mode.ORDERING,
            isProvisional = true, localOrderId = local)) })
        assertEquals(Aplicado.AL_SINCRONIZAR, m.repo.applyServiceCharge(venue, local, "sc-1").getOrThrow())
        coVerify(exactly = 0) { m.api.applyServiceCharge(any(), any(), any()) }
        assertEquals(local, m.encolados.single().second["localOrderId"]!!.jsonPrimitive.content)
    }

    @Test fun `el SERVIDOR contesta 503 «desenlace pendiente» - se encola con la misma llave`() = runTest {
        val m = mundo()
        val cuerpo = slot<ApplyServiceChargeRequest>()
        coEvery { m.api.applyServiceCharge(venue, "orden-1", capture(cuerpo)) } throws
            retrofit2.HttpException(retrofit2.Response.error<Any>(503, """{"success":false,"code":"OPERATION_OUTCOME_PENDING"}""".toResponseBody()))
        assertTrue(m.repo.applyServiceCharge(venue, "orden-1", "sc-1").isSuccess)
        assertEquals(cuerpo.captured.httpOperation!!.id, m.encolados.single().third)
    }

    @Test fun `P1 el mesero sale de la mesa con el SERVIDOR colgado - queda en la cola con el MISMO id, y al volver otro toque no manda otro`() = runTest {
        val m = mundo()
        val cuerpo = slot<ApplyServiceChargeRequest>()
        val colgado = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery { m.api.applyServiceCharge(venue, "orden-1", capture(cuerpo)) } coAnswers { colgado.await(); throw java.net.SocketTimeoutException("sin respuesta") }
        val pantalla = launch { m.repo.applyServiceCharge(venue, "orden-1", "sc-1") }
        runCurrent()
        pantalla.cancel() // «Mesas» en la barra de abajo
        val otro = m.repo.applyServiceCharge(venue, "orden-1", "sc-1")
        assertEquals("Ese cobro todavía se está aplicando. Espera un momento.", otro.exceptionOrNull()?.message)
        coVerify(exactly = 1) { m.api.applyServiceCharge(any(), any(), any()) }
        colgado.complete(Unit); advanceUntilIdle()
        val (tipo, payload, id) = m.encolados.single()
        assertEquals("APPLY_SERVICE_CHARGE", tipo)
        assertEquals(cuerpo.captured.httpOperation!!.id, id)
        assertEquals("orden-1", payload["orderId"]!!.jsonPrimitive.content)
        assertEquals("sc-1", payload["serviceChargeId"]!!.jsonPrimitive.content)
    }

    @Test fun `con el primero ya en la cola otro toque no manda otro, y uno rechazado si se puede volver a poner`() = runTest {
        val m = mundo()
        val sc1 = ServiceChargeOption("sc-1", "Servicio", "PERCENTAGE", 10.0)
        fun fila(estado: String) = com.avoqado.pos.core.data.sync.FilaDeLaOrden("toque-1", "APPLY_SERVICE_CHARGE", estado, null, cobro = sc1)
        coEvery { m.api.applyServiceCharge(venue, "orden-1", any()) } returns SimpleSuccessResponse(success = true)
        enCola += fila("PENDING")
        assertEquals(Aplicado.AL_SINCRONIZAR, m.repo.applyServiceCharge(venue, "orden-1", "sc-1", sc1).getOrThrow())
        coVerify(exactly = 0) { m.api.applyServiceCharge(any(), any(), any()) }
        assertTrue(m.encolados.isEmpty())
        assertEquals("otro cobro sí sale", Aplicado.AHORA, m.repo.applyServiceCharge(venue, "orden-1", "sc-2").getOrThrow())
        enCola[0] = fila("REJECTED")
        assertEquals(Aplicado.AHORA, m.repo.applyServiceCharge(venue, "orden-1", "sc-1", sc1).getOrThrow())
    }

    @Test fun `entra otra persona con el POST en el aire - no se guarda a su nombre`() = runTest {
        val m = mundo(sesion = TableSession().apply { sincronizarContexto("ana", venue) })
        coEvery { m.api.applyServiceCharge(venue, "orden-1", any()) } coAnswers {
            m.sesion.sincronizarContexto("beto", venue); throw java.net.SocketTimeoutException("sin respuesta")
        }
        assertTrue(m.repo.applyServiceCharge(venue, "orden-1", "sc-1").isFailure)
        assertTrue(m.encolados.isEmpty())
    }

    @Test fun `dos toques son dos llaves distintas (un toque nuevo nunca se confunde con el reenvio del anterior)`() = runTest {
        val m = mundo()
        val cuerpos = mutableListOf<ApplyServiceChargeRequest>()
        coEvery { m.api.applyServiceCharge(venue, "orden-1", capture(cuerpos)) } returns SimpleSuccessResponse(success = true)
        m.repo.applyServiceCharge(venue, "orden-1", "sc-1")
        m.repo.applyServiceCharge(venue, "orden-1", "sc-1")
        assertNotEquals(cuerpos[0].httpOperation!!.id, cuerpos[1].httpOperation!!.id)
    }

    @Test fun `un rechazo del SERVIDOR no se encola (400)`() = runTest {
        val m = mundo()
        coEvery { m.api.applyServiceCharge(any(), any(), any()) } throws
            retrofit2.HttpException(retrofit2.Response.error<Any>(400, "{}".toResponseBody()))
        assertTrue(m.repo.applyServiceCharge(venue, "orden-1", "sc-1").isFailure)
        assertTrue(m.encolados.isEmpty())
    }

    @Test fun `aparato sin identidad UUID - el POST va sin llave (como hoy) y la cola sigue funcionando`() = runTest {
        val m = mundo(deviceId = "no-es-uuid")
        val cuerpo = slot<ApplyServiceChargeRequest>()
        coEvery { m.api.applyServiceCharge(venue, "orden-1", capture(cuerpo)) } throws java.net.ConnectException("sin red")
        assertTrue(m.repo.applyServiceCharge(venue, "orden-1", "sc-1").isSuccess)
        assertNull(cuerpo.captured.httpOperation)
        assertEquals("APPLY_SERVICE_CHARGE", m.encolados.single().first)
    }

    // 🔴 hz:b7db38c8:D1: «Fusionar cuentas» con la respuesta perdida. Sin la misma llave, el reenvío chocaba con su propia unión y salía
    // «1 operación necesita revisión» aunque las cuentas sí se juntaron.
    @Test fun `unir cuentas - la cola lleva el MISMO id que la llave del POST, y cada toque la suya`() = runTest {
        val m = mundo()
        val cuerpos = mutableListOf<MergeOrdersRequest>()
        coEvery { m.api.mergeOrders(venue, "destino", capture(cuerpos)) } throws java.net.SocketTimeoutException("sin respuesta")
        repeat(2) { assertEquals(Aplicado.AL_SINCRONIZAR, m.repo.mergeOrders(venue, "destino", "origen").getOrThrow()) }
        assertEquals(cuerpos.map { it.httpOperation!!.id }, m.encolados.map { it.third })
        assertEquals(2, m.encolados.map { it.third }.toSet().size)
        assertEquals(aparato, cuerpos[0].httpOperation!!.deviceId)
        assertEquals(listOf("MERGE_ORDERS"), m.encolados.map { it.first }.distinct())
        assertEquals("""{"sourceOrderId":"o","porCuenta":true}""", Json { encodeDefaults = true; explicitNulls = true }
            .encodeToString(MergeOrdersRequest.serializer(), MergeOrdersRequest("o", porCuenta = true)))
    }

    @Test fun `sin llave el cuerpo NO manda httpOperation null (el SERVIDOR lo rechazaria)`() {
        val json = Json { encodeDefaults = true; explicitNulls = true }
        assertEquals("""{"serviceChargeId":"sc-1"}""", json.encodeToString(ApplyServiceChargeRequest.serializer(), ApplyServiceChargeRequest("sc-1")))
    }
}

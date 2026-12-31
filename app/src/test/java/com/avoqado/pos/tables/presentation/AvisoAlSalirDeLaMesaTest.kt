package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.onlineorders.data.VentanaALaVista
import com.avoqado.pos.tables.data.AvisosDeMesa
import com.avoqado.pos.tables.data.DiningTable
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetailResponse
import com.avoqado.pos.tables.data.RedeemPointsData
import com.avoqado.pos.tables.data.RedeemPointsRequest
import com.avoqado.pos.tables.data.RedeemPointsResponse
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import com.avoqado.pos.tables.data.VoidItemResponse
import com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR
import com.avoqado.pos.tables.domain.ENTRO_OTRA_PERSONA
import com.avoqado.pos.tables.domain.NO_SE_PUDO_CONFIRMAR
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

/**
 * hz:dcc82294:D6 · Lo que el SERVIDOR contestó de un cambio de la cuenta se queda hasta que una pantalla lo termina de enseñar, esté donde esté
 * el MESERO cuando llega: en la mesa, saliendo de ella, en otra pestaña, en otra cuenta o ya con otra persona. Y se dice una vez.
 * Pantallas, repositorio, sesión y cola reales; quitar el aviso ([TableOrderViewModel.consumeActionMessage]) es haberlo leído.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AvisoAlSalirDeLaMesaTest : ConTabletaDePrueba() {
    private val motivo = "La cuenta ya está pagada"
    private val enElPlano = "Mesa 4: No se pudo asignar la cuenta: $motivo"
    private fun no(texto: String = motivo): Nothing = throw HttpException(Response.error<Any>(409, """{"message":"$texto"}""".toResponseBody()))

    @Volatile private var contestado = false
    /** El SERVIDOR tarda en asignar: contesta cuando la prueba lo dice. */
    private fun asignarTarda() = CompletableDeferred<() -> SimpleSuccessResponse>().also { puerta ->
        coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } coAnswers { val que = puerta.await(); contestado = true; que() }
    }
    private fun asignarDiceQueNo() = coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } answers { no() }

    /** Lo que se lee en el plano, un aviso tras otro, hasta que ya no sale ninguno. Luego sale del plano: su consulta de cada 10 s no termina sola. */
    private fun TestScope.leer(plano: TablesViewModel): List<String> {
        plano.startPolling()
        runCurrent()
        return generateSequence { plano.actionMessage.value?.also { plano.consumeActionMessage(); runCurrent() } }.take(9).toList()
            .also { plano.stopPolling() }
    }
    private fun TestScope.leer(mesa: TableOrderViewModel): List<String> =
        generateSequence { mesa.actionMessage.value?.also { mesa.consumeActionMessage(); runCurrent() } }.take(9).toList()

    /** Relee el plano sin mover el reloj: con el plano a la vista, esperar aquí al disco cumplía sus 10 s y volvía a consultar a media prueba. */
    private fun TestScope.releerElPlano() {
        val leido = launch { tablet.repo.refresh(SUCURSAL).getOrThrow() }
        esperarHasta("releer el plano") { leido.isCompleted }
    }

    /** Ya lo dice y el toque que lo dejó ya acabó: mientras corre (relee la cuenta en otro hilo) sólo él lo dice, y el plano espera. */
    private fun TestScope.dicho(mesa: TableOrderViewModel, que: String) = esperarHasta("leer «$que»") {
        mesa.actionMessage.value == que && tablet.sesion.avisos.lista.value.none { it.de?.isActive == true }
    }
    private fun entraOtraPersona() = entra("mesero-2")
    private fun entra(quien: String) { every { tablet.storage.userId } returns quien; tablet.sesion.sincronizarContexto(quien, SUCURSAL) }

    // MARK: - Llega cuando nadie lo alcanza a leer

    /** Visto en la tablet: el rojo asomaba ~0.6 s mientras se cerraba la mesa y no volvía. */
    @Test fun `el no llega mientras la mesa se cierra - el plano lo dice completo, una vez`() = runTest {
        val mesa = mesa4EnPantalla(sinRed = false)
        asignarDiceQueNo()
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, motivo)
        mesa.viewModelScope.cancel() // se cerró antes de que se quitara solo
        val plano = tablet.planoDeMesas()
        assertEquals(listOf(enElPlano), leer(plano))
        assertEquals("ni otra vez al volver al plano", emptyList<String>(), leer(tablet.planoDeMesas()))
    }

    @Test fun `el no llega con la mesa en otra pestaña y entra otra persona - lo dice el plano`() = runTest {
        tablet.sesion.sincronizarContexto("mesero-1", SUCURSAL)
        val mesa = mesa4EnPantalla(sinRed = false)
        asignarDiceQueNo()
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, motivo) // en otra pestaña: la mesa sigue viva y nadie la ve
        entraOtraPersona()
        assertEquals(listOf(enElPlano), leer(tablet.planoDeMesas()))
    }

    @Test fun `lo que ya se leyó en la mesa no se repite en el plano`() = runTest {
        val mesa = mesa4EnPantalla(sinRed = false)
        asignarDiceQueNo()
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, motivo)
        assertEquals(listOf(motivo), leer(mesa))
        mesa.viewModelScope.cancel()
        assertEquals(emptyList<String>(), leer(tablet.planoDeMesas()))
    }

    // MARK: - Otro aviso u otra cuenta lo tapan

    @Test fun `otro mensaje lo tapa antes de leerlo - se lee después, en la misma mesa`() = runTest {
        val mesa = mesa4EnPantalla(sinRed = false)
        asignarDiceQueNo()
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, motivo)
        mesa.showMessage("Ronda enviada")
        assertEquals(listOf("Ronda enviada", enElPlano), leer(mesa))
        assertNull(mesa.actionMessage.value)
    }

    @Test fun `cambia de cuenta antes de leerlo - se lee al volver a la suya, no en la otra`() = runTest {
        tablet.cuentas["o2"] = mesa4(POZOLE, total = 89.1, version = 1).copy(id = "o2", orderNumber = "1002")
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", total = 158.4, version = 4), OpenCheckSummary("o2", "1002", total = 89.1))
        val mesa = mesa4EnPantalla(sinRed = false)
        asignarDiceQueNo()
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, motivo)
        ver(mesa, "o2")
        assertNull("no es de esta cuenta", mesa.actionMessage.value)
        ver(mesa, "o1")
        assertEquals(listOf(enElPlano), leer(mesa))
        assertTrue("una vez", leer(tablet.planoDeMesas()).isEmpty())
    }

    @Test fun `el plano ya está diciendo otra cosa - el no espera su turno`() = runTest {
        val puerta = asignarTarda()
        val mesa = mesa4EnPantalla(sinRed = false)
        mesa.assignWaiter("ana", "Ana")
        runCurrent()
        mesa.viewModelScope.cancel()
        val plano = tablet.planoDeMesas()
        plano.startPolling(); runCurrent()
        plano.showMessage("Cuentas unidas")
        puerta.complete { no() }
        esperarHasta("llega el no") { contestado }
        runCurrent()
        assertEquals(listOf("Cuentas unidas", enElPlano), leer(plano))
    }

    @Test fun `el mismo no dos veces seguidas son dos avisos - el reloj del primero no se lleva al segundo`() = runTest {
        val mesa = mesa4EnPantalla(sinRed = false)
        asignarDiceQueNo()
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, motivo)
        val primero = mesa.numeroDelMensaje.value
        mesa.assignWaiter("luis", "Luis")
        esperarHasta("el segundo no") { mesa.numeroDelMensaje.value != primero }
        mesa.consumeActionMessage(motivo, primero) // se acabó el tiempo del primero
        assertEquals(motivo, mesa.actionMessage.value)
        assertEquals("el primero nadie lo terminó de leer", listOf(motivo, enElPlano), leer(mesa))
    }

    // MARK: - Vuelve a entrar a la mesa

    @Test fun `vuelve a entrar antes de la respuesta - lo lee en la mesa, no hasta regresar al plano`() = runTest {
        val puerta = asignarTarda()
        val primera = mesa4EnPantalla(sinRed = false)
        primera.assignWaiter("ana", "Ana")
        runCurrent()
        primera.viewModelScope.cancel()
        val otraVez = tablet.pantalla()
        otraVez.loadCheck()
        puerta.complete { no() }
        dicho(otraVez, enElPlano)
        assertTrue(otraVez.actionIsError.value)
        assertEquals(listOf(enElPlano), leer(otraVez))
        assertTrue(leer(tablet.planoDeMesas()).isEmpty())
    }

    // MARK: - Lo que quedó en la cola

    @Test fun `mover sin internet - el plano lo dice completo una vez, en gris`() = runTest {
        coEvery { tablet.api.moveOrder(SUCURSAL, any(), any()) } answers { tablet.enLinea { SimpleSuccessResponse(true) } }
        val mesa = mesa4EnPantalla()
        mesa.moveTable("m9") { ok, texto -> mesa.mostrarResultado(ok, texto) }
        dicho(mesa, SE_APLICARA_AL_SINCRONIZAR)
        mesa.viewModelScope.cancel() // «movida» cierra la mesa
        val plano = tablet.planoDeMesas()
        plano.startPolling(); runCurrent()
        assertTrue(plano.actionEsAviso.value)
        assertFalse(plano.actionIsError.value)
        assertEquals(listOf("Mesa 4: $SE_APLICARA_AL_SINCRONIZAR"), leer(plano))
        assertEquals(listOf("MOVE_ORDER PENDING"), tablet.enLaCola())
    }

    @Test fun `ya subió cuando regresa al plano - no se le dice que falta`() = runTest {
        val mesa = mesa4EnPantalla()
        coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } answers { tablet.enLinea { SimpleSuccessResponse(true) } }
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, SE_APLICARA_AL_SINCRONIZAR)
        mesa.viewModelScope.cancel()
        tablet.sincronizar { _, _ -> SyncAck("", "ACKED") }
        esperarHasta("subir") { tablet.cola.pendingCount.value == 0 }
        assertEquals(emptyList<String>(), leer(tablet.planoDeMesas()))
    }

    /** El gris es de SU fila: antes seguía hasta que la cola entera quedara vacía. */
    @Test fun `ya subió lo suyo y falta lo de otra cuenta - ni el plano ni la mesa guardada dicen que falta`() = runTest {
        val mesa = mesa4EnPantalla()
        coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } answers { tablet.enLinea { SimpleSuccessResponse(true) } }
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, SE_APLICARA_AL_SINCRONIZAR) // y se va a otra pestaña: la mesa sigue viva
        tablet.encolar("ASSIGN_ORDER", """{"orderId":"o9","staffId":"luis"}""")
        tablet.sincronizar { _, fila -> SyncAck("", "ACKED").takeIf { fila["orderId"]?.jsonPrimitive?.content == "o1" } }
        esperarHasta("subir lo suyo") { tablet.enLaCola() == listOf("ASSIGN_ORDER ACKED", "ASSIGN_ORDER PENDING") && tablet.sesion.avisos.lista.value.isEmpty() }
        assertEquals(emptyList<String>(), leer(tablet.planoDeMesas()))
        mesa.vigilarCambiosDeOtrosAparatos() // regresa a la mesa
        mesa.dejarDeVigilarOtrosAparatos()
        assertNull(mesa.actionMessage.value)
    }

    /** En WINDOWS, minimizar no detiene el plano ni la mesa: el gris se quedaba y al restaurar decía que faltaba algo que ya subió. */
    @Test fun `ya subió con la ventana minimizada - al restaurarla no se dice que falta`() = runTest {
        val mesa = mesa4EnPantalla()
        coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } answers { tablet.enLinea { SimpleSuccessResponse(true) } }
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, SE_APLICARA_AL_SINCRONIZAR)
        val plano = tablet.planoDeMesas()
        plano.startPolling(); runCurrent()
        assertEquals("Mesa 4: $SE_APLICARA_AL_SINCRONIZAR", plano.actionMessage.value)
        try {
            VentanaALaVista.publicar(false); runCurrent()
            tablet.sincronizar { _, _ -> SyncAck("", "ACKED") }
            esperarHasta("subir") { tablet.sesion.avisos.lista.value.isEmpty() }
            assertEquals("con la ventana minimizada nadie lo mira", SE_APLICARA_AL_SINCRONIZAR, mesa.actionMessage.value)
        } finally { VentanaALaVista.publicar(true) }
        runCurrent()
        assertNull(mesa.actionMessage.value)
        assertNull(plano.actionMessage.value)
        plano.stopPolling()
    }

    // MARK: - Otra sucursal

    @Test fun `en otra sucursal no se dice - espera a que regrese a la suya`() = runTest {
        val mesa = mesa4EnPantalla(sinRed = false)
        asignarDiceQueNo()
        mesa.assignWaiter("ana", "Ana")
        dicho(mesa, motivo)
        mesa.viewModelScope.cancel()
        every { tablet.storage.venueId } returns "otra"
        assertEquals(emptyList<String>(), leer(tablet.planoDeMesas()))
        every { tablet.storage.venueId } returns SUCURSAL
        assertEquals(listOf(enElPlano), leer(tablet.planoDeMesas()))
    }

    // MARK: - Lo que se toca en el plano

    @Test fun `un lote del plano dice su resumen y nada más`() = runTest {
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        asignarDiceQueNo()
        val plano = tablet.planoDeMesas()
        plano.startPolling(); runCurrent()
        var listo = false
        plano.bulkAsignar(tablet.repo.tables.value, "ana") { ok, fallaron, _ -> plano.showError("$ok asignadas, $fallaron falló"); listo = true }
        esperarHasta("asignar") { listo }
        assertEquals(listOf("0 asignadas, 1 falló"), leer(plano))
    }

    /** Auditoría r5 #1: el resumen decía sólo el primer motivo y los dos avisos se daban por leídos. */
    @Test fun `un lote falla por dos razones distintas - se leen las dos, cada una con su mesa`() = runTest {
        tablet.plano = planoConMesa4() + mesa5
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } answers { if (secondArg<String>() == "o5") no("Tiene un cobro en curso") else no() }
        val plano = tablet.planoDeMesas()
        plano.startPolling(); runCurrent()
        plano.bulkAsignar(tablet.repo.tables.value, "ana") { _, fallaron, porQue -> plano.showError("$fallaron fallaron", porQue) }
        dicho(plano, "2 fallaron")
        assertEquals("Mesa 4: $motivo\nMesa 5: Tiene un cobro en curso", plano.actionHint.value)
        assertEquals(listOf("2 fallaron"), leer(plano))
        assertTrue(tablet.sesion.avisos.lista.value.isEmpty())
    }

    /** Mientras el lote sigue, lo suyo es suyo: otro mensaje no lo da por dicho y la mesa que se abre no lo repite. */
    @Test fun `un lote a medias - otro mensaje no se lleva su no, y si el plano se cierra se dice`() = runTest {
        for (seCierra in listOf(false, true)) {
            val (plano, puerta) = loteDeDosMesas()
            plano.showMessage("Catálogo completo")
            assertEquals(listOf("Catálogo completo"), leer(plano))
            if (seCierra) {
                plano.viewModelScope.cancel()
                assertEquals(listOf(enElPlano), leer(tablet.planoDeMesas()))
                puerta.complete(Unit)
            } else {
                puerta.complete(Unit)
                dicho(plano, "2 fallaron")
                assertEquals(listOf("2 fallaron"), leer(plano))
                plano.viewModelScope.cancel()
            }
            esperarHasta("el lote termina") { tablet.sesion.avisos.lista.value.size == (if (seCierra) 1 else 0) }
            tablet.sesion.avisos.quitar(tablet.sesion.avisos.lista.value)
        }
    }

    @Test fun `un lote falla y el MESERO ya está en esa mesa - lo lee ahí y el plano no lo repite`() = runTest {
        val puerta = asignarTarda()
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        val plano = tablet.planoDeMesas()
        plano.startPolling(); runCurrent()
        plano.bulkAsignar(tablet.repo.tables.value, "ana") { _, fallaron, _ -> plano.showError("$fallaron falló") }
        runCurrent()
        plano.stopPolling()
        val mesa = mesa4EnPantalla(sinRed = false)
        puerta.complete { no() }
        dicho(mesa, enElPlano)
        assertEquals(listOf(enElPlano), leer(mesa))
        assertEquals(emptyList<String>(), leer(plano))
    }

    /** Asignar las dos mesas: la 4 ya dijo que no y la 5 sigue sin contestar. */
    private suspend fun TestScope.loteDeDosMesas(): Pair<TablesViewModel, CompletableDeferred<Unit>> {
        val puerta = CompletableDeferred<Unit>()
        tablet.plano = planoConMesa4() + mesa5
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } coAnswers { if (secondArg<String>() == "o5") puerta.await(); no() }
        val plano = tablet.planoDeMesas()
        plano.bulkAsignar(tablet.repo.tables.value, "ana") { _, fallaron, _ -> plano.showError("$fallaron fallaron") }
        esperarHasta("el no de la 4") { tablet.sesion.avisos.lista.value.size == 1 }
        return plano to puerta
    }
    private val mesa5 = DiningTable("m5", "5", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o5", "1005", total = 50.0)))
    private fun TestScope.dicho(plano: TablesViewModel, que: String) = esperarHasta("leer «$que»") { plano.actionMessage.value == que }

    private enum class Hoja { ABIERTA, CERRADA, DE_OTRA_MESA, SIN_ESA_CUENTA }

    @Test fun `cancelar desde el plano - el no se lee en la hoja de esa cuenta, y si ya no está, en el plano`() = runTest {
        val noSePudo = "Mesa 4: No se pudo cancelar la cuenta: $motivo"
        for (hoja in Hoja.entries) {
            tablet.plano = planoConMesa4() + mesa5
            tablet.repo.refresh(SUCURSAL).getOrThrow()
            val (pedida, puerta) = List(2) { CompletableDeferred<Unit>() }
            coEvery { tablet.api.cancelOrder(SUCURSAL, any(), any()) } coAnswers { pedida.complete(Unit); puerta.await(); no() }
            val plano = tablet.planoDeMesas()
            plano.startPolling(); runCurrent()
            plano.selectTable("m4")
            plano.anularCuenta(plano.selectedTable()!!, "Se fueron")
            esperarHasta("pedir $hoja") { pedida.isCompleted }
            assertEquals("$hoja", TableActionState.Working, plano.actionState.value)
            when (hoja) {
                Hoja.ABIERTA -> Unit
                Hoja.CERRADA -> plano.selectTable(null)
                Hoja.DE_OTRA_MESA -> plano.selectTable("m5")
                // La relee la app al fallar. Aquí no: esperar con el plano a la vista deja correr el reloj de la prueba, y con él su consulta de cada 10 s.
                Hoja.SIN_ESA_CUENTA -> tablet.plano = planoConMesa4(*emptyArray()) + mesa5
            }
            puerta.complete(Unit)
            esperarHasta("contestar $hoja") { plano.actionState.value is TableActionState.Error || plano.actionMessage.value != null }
            if (hoja == Hoja.ABIERTA) { assertEquals(motivo, (plano.actionState.value as TableActionState.Error).message); assertTrue(leer(plano).isEmpty()) }
            else { assertEquals("$hoja", TableActionState.Idle, plano.actionState.value); assertEquals("$hoja", listOf(noSePudo), leer(plano)) }
            plano.viewModelScope.cancel()
        }
    }

    /** Auditoría r5 #2: la respuesta de la 4 cerraba la hoja de la 5, o le borraba su motivo. */
    @Test fun `cancelar dos desde el plano - la respuesta de una no toca la hoja de la otra`() = runTest {
        for (la4 in listOf<() -> SimpleSuccessResponse>({ SimpleSuccessResponse(true) }, { no("Tiene un cobro en curso") })) {
            tablet.plano = planoConMesa4() + mesa5
            tablet.repo.refresh(SUCURSAL).getOrThrow()
            val puerta = CompletableDeferred<Unit>()
            var contesto4 = false
            coEvery { tablet.api.cancelOrder(SUCURSAL, any(), any()) } coAnswers {
                if (secondArg<String>() == "o5") no()
                puerta.await(); contesto4 = true; la4()
            }
            val plano = tablet.planoDeMesas()
            plano.startPolling(); runCurrent()
            plano.selectTable("m4")
            plano.anularCuenta(plano.selectedTable()!!, "Se fueron")
            esperarHasta("pedir la 4") { plano.actionState.value is TableActionState.Working }
            plano.selectTable("m5")
            plano.anularCuenta(plano.selectedTable()!!, "Se fueron")
            esperarHasta("el no de la 5") { plano.actionState.value is TableActionState.Error }
            puerta.complete(Unit)
            esperarHasta("lo de la 4") { contesto4 && plano.actionMessage.value != null }
            assertEquals("m5", plano.selectedTableId.value)
            assertEquals(motivo, (plano.actionState.value as TableActionState.Error).message)
            plano.stopPolling(); plano.viewModelScope.cancel()
        }
    }

    // MARK: - Auditoría r6

    /** Auditoría r6 #1: la segunda cuenta del lote salía (o se guardaba sin red) a nombre de quien entró mientras contestaba la primera. */
    @Test fun `entra otra persona a medio lote - lo que falta no se hace a su nombre y se dice de qué mesa era`() = runTest {
        val destino = DiningTable("m6", "6", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o6", "1006", total = 10.0)))
        for ((lote, sinRed) in listOf("asignar", "cortesia", "juntar", "cancelar").flatMap { listOf(it to false, it to true) }) {
            entra("mesero-1")
            tablet.conRed.value = true
            tablet.plano = planoConMesa4() + mesa5 + destino
            tablet.repo.refresh(SUCURSAL).getOrThrow()
            var mandadas = 0
            val puerta = CompletableDeferred<Unit>()
            val contesta: suspend () -> SimpleSuccessResponse = {
                mandadas++
                if (mandadas == 1) { puerta.await(); SimpleSuccessResponse(true) } else tablet.enLinea { SimpleSuccessResponse(true) }
            }
            coEvery { tablet.api.assignOrder(SUCURSAL, any(), any()) } coAnswers { contesta() }
            coEvery { tablet.api.compWholeOrder(SUCURSAL, any(), any()) } coAnswers { contesta() }
            coEvery { tablet.api.mergeOrders(SUCURSAL, any(), any()) } coAnswers { contesta() }
            coEvery { tablet.api.cancelOrder(SUCURSAL, any(), any()) } coAnswers { contesta() }
            val plano = tablet.planoDeMesas()
            val (m4, m5) = tablet.repo.tables.value
            var dijo: Triple<Int, Int, String?>? = null
            val listo = { ok: Int, fallaron: Int, porQue: String? -> dijo = Triple(ok, fallaron, porQue); plano.showError("$fallaron falló", porQue) }
            when (lote) {
                "asignar" -> plano.bulkAsignar(listOf(m4, m5), "ana", onDone = listo)
                "cortesia" -> plano.bulkCortesia(listOf(m4, m5), "Cumpleaños", onDone = listo)
                "juntar" -> plano.bulkUnir(destino, listOf(m4, m5), onDone = listo)
                else -> plano.bulkAnular(listOf(m4, m5), "Se fueron", onDone = listo)
            }
            esperarHasta("mandar la primera de $lote") { mandadas == 1 }
            entraOtraPersona()
            tablet.conRed.value = !sinRed
            puerta.complete(Unit)
            esperarHasta("terminar de $lote") { dijo != null }
            assertEquals("$lote, sin red=$sinRed", Triple(1, 1, "Mesa 5: $ENTRO_OTRA_PERSONA"), dijo)
            assertEquals("$lote: no salió", 1, mandadas)
            // Cancelar en línea deja anotada la que sí se hizo (CANCEL_ORDER ACKED): lo que no debe haber es algo por subir.
            assertEquals("$lote: ni se guardó", emptyList<String>(), tablet.enLaCola().filterNot { it.endsWith("ACKED") })
            // Visto en la tablet: al entrar otra persona la pantalla se rehace, y el resumen se quedaba en la de antes, que nadie ve.
            esperarHasta("acabar $lote") { plano.loteEnCurso.value == null }
            assertEquals("$lote, sin red=$sinRed", listOf("1 falló\nMesa 5: $ENTRO_OTRA_PERSONA"), leer(tablet.planoDeMesas()))
            assertEquals("$lote: una vez", emptyList<String>(), leer(plano))
            plano.viewModelScope.cancel()
        }
    }

    private fun fichaConDos() = DiningTable("f1", "Barra 1", status = "OCCUPIED", isTabSlot = true,
        openOrders = listOf(OpenCheckSummary("o7", "1007", name = "Juan", total = 10.0), OpenCheckSummary("o8", "1008", name = "Luis", total = 20.0)))

    /** Auditoría r6 #2: dos cuentas de «Sin mesa» en la misma ficha; la respuesta de una cerraba la hoja de la otra y borraba su motivo. */
    @Test fun `cancelar dos cuentas de la misma ficha - la respuesta de una no toca la hoja de la otra`() = runTest {
        for (laDeJuan in listOf<() -> SimpleSuccessResponse>({ SimpleSuccessResponse(true) }, { no("Tiene un cobro en curso") })) {
            tablet.plano = listOf(fichaConDos())
            tablet.repo.refresh(SUCURSAL).getOrThrow()
            val (pedida, puerta) = List(2) { CompletableDeferred<Unit>() }
            coEvery { tablet.api.cancelOrder(SUCURSAL, any(), any()) } coAnswers {
                if (secondArg<String>() == "o8") no()
                pedida.complete(Unit); puerta.await(); laDeJuan()
            }
            val plano = tablet.planoDeMesas()
            plano.startPolling(); runCurrent()
            plano.selectTable("f1", "o7")
            plano.anularCuenta(plano.selectedTable()!!, "Se fueron")
            esperarHasta("pedir la de Juan") { pedida.isCompleted }
            plano.selectTable("f1", "o8")
            plano.anularCuenta(plano.selectedTable()!!, "Se fueron")
            esperarHasta("el no de Luis") { plano.actionState.value is TableActionState.Error }
            puerta.complete(Unit)
            esperarHasta("lo de Juan") { plano.actionMessage.value != null }
            assertEquals("f1", plano.selectedTableId.value)
            assertEquals("o8", plano.selectedOrderId.value)
            assertEquals(motivo, (plano.actionState.value as TableActionState.Error).message)
            plano.stopPolling(); plano.viewModelScope.cancel()
        }
    }

    /**
     * Auditoría r6 #2: la precuenta y la cortesía de un producto de la 4 escribían en la hoja que estuviera abierta. Y r7 #2: también en la de
     * la misma mesa, cuando otra caja cobró esa cuenta y la hoja ya enseña la siguiente.
     */
    @Test fun `lo que contesta otra cosa de la 4 no borra el motivo que se lee en la hoja de otra cuenta`() = runTest {
        entra("mesero-1")
        for ((cosa, enLaMisma) in listOf("precuenta", "cortesia", "cortesia que no").flatMap { listOf(it to false, it to true) }) {
            tablet.plano = planoConMesa4() + mesa5
            tablet.repo.refresh(SUCURSAL).getOrThrow()
            val (pedida, puerta) = List(2) { CompletableDeferred<Unit>() }
            coEvery { tablet.api.cancelOrder(SUCURSAL, any(), any()) } answers { no() }
            coEvery { tablet.api.getOrderDetail(SUCURSAL, "o1") } coAnswers { pedida.complete(Unit); puerta.await(); OrderDetailResponse(order = mesa4()) }
            coEvery { tablet.api.compOrderItem(SUCURSAL, "o1", any(), any()) } coAnswers {
                pedida.complete(Unit); puerta.await(); if (cosa == "cortesia") SimpleSuccessResponse(true) else no("Ya es cortesía")
            }
            val plano = tablet.planoDeMesas()
            plano.selectTable("m4")
            val la4 = plano.selectedTable()!!
            if (cosa == "precuenta") plano.viewModelScope.launch { plano.prepararPreCuenta(la4) }
            else plano.compItem(la4, "i1", "Cumpleaños")
            esperarHasta("pedir $cosa") { pedida.isCompleted }
            if (cosa == "cortesia que no") { plano.startPolling(); runCurrent() } // su «no» es un aviso de la cuenta: lo dice el plano a la vista
            if (enLaMisma) {
                tablet.plano = planoConMesa4(OpenCheckSummary("o9", "1009", total = 80.0))
                releerElPlano()
                assertEquals("o9", plano.selectedTable()!!.primaryCheck!!.id)
            } else plano.selectTable("m5")
            plano.anularCuenta(plano.selectedTable()!!, "Se fueron")
            esperarHasta("el no de la 5") { plano.actionState.value is TableActionState.Error }
            val planos = tablet.planos.get()
            puerta.complete(Unit)
            esperarHasta("contestar $cosa") { if (cosa == "cortesia") tablet.planoAlDia(planos + 1) else plano.actionMessage.value != null }
            runCurrent()
            assertEquals(if (enLaMisma) "m4" else "m5", plano.selectedTableId.value)
            assertEquals(cosa, motivo, (plano.actionState.value as? TableActionState.Error)?.message)
            assertEquals(cosa, when (cosa) {
                "precuenta" -> "Mesa 4: La cuenta se está actualizando. Intenta en un momento."
                "cortesia" -> null
                else -> "Mesa 4: No se pudo dar de cortesía: Ya es cortesía"
            }, plano.actionMessage.value)
            plano.stopPolling(); plano.viewModelScope.cancel()
        }
    }

    // MARK: - Lo que va sólo en línea (hz:4df35876:D1)

    private class SoloEnLinea(val que: String, val siNo: String, val toca: (TableOrderViewModel) -> Unit)
    private val soloEnLinea = listOf(
        SoloEnLinea("cortesía", "No se pudo dar de cortesía") { it.compSentItem("i1", "Cumpleaños") },
        SoloEnLinea("cancelar", "No se pudo cancelar el producto") { it.voidSentItem("i1", "Error de entrada") },
        SoloEnLinea("descuento", "No se pudo quitar el descuento") { it.removeDiscount("od1") },
        SoloEnLinea("cobro", "No se pudo quitar el cobro") { it.removeServiceCharge("sc1") },
        SoloEnLinea("cupón", "No se pudo aplicar el cupón") { it.applyCoupon("CUMPLE20") },
        SoloEnLinea("puntos", "No se pudo canjear los puntos") { it.redeemPoints(100, 10.0) },
    )
    private val conLupita = mesa4().copy(customerId = "lupita")
    @Volatile private var pedidas = 0

    /** Las seis tardan: contestan cuando la prueba lo dice. */
    private fun soloEnLineaTarda() = CompletableDeferred<() -> Unit>().also { puerta ->
        suspend fun espera() { pedidas++; puerta.await()() }
        coEvery { tablet.api.compOrderItem(SUCURSAL, any(), any(), any()) } coAnswers { espera(); SimpleSuccessResponse(true) }
        coEvery { tablet.api.voidOrderItem(SUCURSAL, any(), any(), any()) } coAnswers { espera(); VoidItemResponse(data = UpdatedOrder("o1", 99)) }
        coEvery { tablet.api.removeOrderDiscount(SUCURSAL, any(), any()) } coAnswers { espera(); SimpleSuccessResponse(true) }
        coEvery { tablet.api.removeServiceCharge(SUCURSAL, any(), any()) } coAnswers { espera(); SimpleSuccessResponse(true) }
        coEvery { tablet.api.applyOrderCoupon(SUCURSAL, any(), any()) } coAnswers { espera(); SimpleSuccessResponse(true) }
        coEvery { tablet.api.redeemLoyaltyPoints(SUCURSAL, any(), any()) } coAnswers { espera(); RedeemPointsResponse(data = RedeemPointsData(100, 10.0)) }
        coEvery { tablet.api.getCustomerLoyalty(SUCURSAL, any(), any()) } throws java.io.IOException("sin lealtad")
    }
    /** «Mesa 4» con [accion] tocada y su petición en camino. */
    private suspend fun TestScope.tocada(accion: SoloEnLinea): TableOrderViewModel {
        val antes = pedidas
        val mesa = mesa4EnPantalla(sinRed = false, cuenta = conLupita)
        esperarHasta("leer los puntos") { mesa.loyaltyFallo.value != null } // sin esa lectura, «Canjear» no manda nada
        accion.toca(mesa)
        esperarHasta("mandar ${accion.que}") { pedidas == antes + 1 }
        return mesa
    }
    private fun TestScope.acabo() = esperarHasta("dejar el aviso") {
        tablet.sesion.avisos.lista.value.let { avisos -> avisos.isNotEmpty() && avisos.none { it.de?.isActive == true } }
    }

    @Test fun `solo en linea - sale y el SERVIDOR dice que no - el plano dice la mesa y el motivo, en rojo y una vez`() = runTest {
        for (a in soloEnLinea) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(a)
            mesa.viewModelScope.cancel()
            puerta.complete { no() }
            acabo()
            val plano = tablet.planoDeMesas()
            plano.startPolling(); runCurrent()
            assertTrue(a.que, plano.actionIsError.value)
            assertEquals(listOf("Mesa 4: ${a.siNo}: $motivo"), leer(plano))
            assertTrue(a.que, leer(tablet.planoDeMesas()).isEmpty())
        }
    }

    @Test fun `solo en linea - sale y no hay respuesta - el plano dice que no se sabe, en gris, y nada queda en la cola`() = runTest {
        for (a in soloEnLinea) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(a)
            mesa.viewModelScope.cancel()
            puerta.complete { throw java.net.SocketTimeoutException("timeout") }
            acabo()
            val plano = tablet.planoDeMesas()
            plano.startPolling(); runCurrent()
            assertTrue(a.que, plano.actionEsAviso.value)
            assertEquals(listOf("Mesa 4: $NO_SE_PUDO_CONFIRMAR"), leer(plano))
            assertTrue(a.que, tablet.enLaCola().isEmpty())
        }
    }

    @Test fun `solo en linea - se queda en la mesa - lo dice ella con sus palabras, y el plano ya no`() = runTest {
        for (a in soloEnLinea) for (sinRespuesta in listOf(false, true)) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(a)
            puerta.complete { if (sinRespuesta) throw java.net.SocketTimeoutException("timeout") else no() }
            esperarHasta("decir ${a.que}") { mesa.actionMessage.value != null && tablet.sesion.avisos.lista.value.none { it.de?.isActive == true } }
            if (!sinRespuesta) assertEquals(a.que, motivo, mesa.actionMessage.value)
            assertEquals("${a.que}: una vez", 1, leer(mesa).size)
            mesa.viewModelScope.cancel()
            assertTrue(a.que, leer(tablet.planoDeMesas()).isEmpty())
        }
    }

    @Test fun `solo en linea - sale y si se hizo - nadie dice nada, y la mesa cerrada no toca la version de la que se volvio a abrir`() = runTest {
        for (a in soloEnLinea) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(a)
            mesa.viewModelScope.cancel()
            val otraVez = tablet.pantalla()
            otraVez.loadCheck()
            esperarHasta("leer otra vez") { otraVez.check.value != null && !otraVez.isLoadingCheck.value }
            val version = tablet.sesion.current()?.version
            puerta.complete {}
            esperarHasta("terminar ${a.que}") { mesa.viewModelScope.coroutineContext.job.children.none() }
            runCurrent()
            assertEquals(a.que, version, tablet.sesion.current()?.version)
            assertNull(a.que, otraVez.actionMessage.value)
            otraVez.viewModelScope.cancel()
            assertTrue(a.que, leer(tablet.planoDeMesas()).isEmpty())
        }
    }

    /** El 409 de la oferta reabre «Recompensas» con «La cuenta cambió»: eso ya lo dice, y no sale además como mensaje. Si salió, lo dice el plano. */
    @Test fun `puntos - la cuenta cambio - lo dice la ventana que se reabre, o el plano si ya salio`() = runTest {
        val oferta = "La cuenta cambió: ahora se canjearían 10 puntos."
        fun cambio(): Nothing = throw HttpException(Response.error<Any>(409, """{"message":"$oferta","code":"LOYALTY_OFFER_CHANGED"}""".toResponseBody()))
        for (sale in listOf(false, true)) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(soloEnLinea.last())
            if (sale) mesa.viewModelScope.cancel()
            puerta.complete { cambio() }
            esperarHasta("contestar") { if (sale) tablet.sesion.avisos.lista.value.isNotEmpty() else mesa.recompensasAbiertas.value }
            runCurrent()
            if (!sale) {
                assertNull(mesa.actionMessage.value)
                assertEquals("La cuenta cambió: revisa los puntos.", mesa.avisoDelCanje.value)
                mesa.cerrarRecompensas() // la leyó
                assertNull(mesa.actionMessage.value)
                mesa.viewModelScope.cancel()
            } else assertFalse(mesa.recompensasAbiertas.value)
            assertEquals(if (sale) listOf("Mesa 4: No se pudo canjear los puntos: $oferta") else emptyList(), leer(tablet.planoDeMesas()))
        }
    }

    /** Codex r1 #3: tocó «Mesas» y el 409 llegó mientras la mesa se cerraba: la ventana ni se alcanzó a ver. */
    @Test fun `puntos - la cuenta cambio mientras la mesa se cerraba - lo dice el plano`() = runTest {
        val oferta = "La cuenta cambió: ahora se canjearían 10 puntos."
        val puerta = soloEnLineaTarda()
        val mesa = tocada(soloEnLinea.last())
        puerta.complete { throw HttpException(Response.error<Any>(409, """{"message":"$oferta","code":"LOYALTY_OFFER_CHANGED"}""".toResponseBody())) }
        esperarHasta("abrir la ventana") { mesa.recompensasAbiertas.value && tablet.sesion.avisos.lista.value.none { it.de?.isActive == true } }
        runCurrent()
        assertNull("la mesa no lo dice encima de su ventana", mesa.actionMessage.value)
        mesa.viewModelScope.cancel()
        assertEquals(listOf("Mesa 4: No se pudo canjear los puntos: $oferta"), leer(tablet.planoDeMesas()))
    }

    /** Codex r2 #3: la ventana y el mensaje de la mesa son dos cosas a la vista. Cada una da por leído lo suyo, y sólo lo suyo. */
    @Test fun `puntos - la cuenta cambio y encima sale otro mensaje - cada aviso se lee una vez, donde se dice`() = runTest {
        fun cambio(): Nothing = throw HttpException(Response.error<Any>(409, """{"message":"Cambió","code":"LOYALTY_OFFER_CHANGED"}""".toResponseBody()))
        for (seCierra in listOf(false, true)) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(soloEnLinea.last())
            puerta.complete { cambio() }
            esperarHasta("abrir la ventana") { mesa.recompensasAbiertas.value && tablet.sesion.avisos.lista.value.none { it.de?.isActive == true } }
            mesa.showMessage("Otro mensaje"); runCurrent()
            assertEquals("quitar el otro mensaje no trae el de la ventana", listOf("Otro mensaje"), leer(mesa))
            if (!seCierra) { mesa.cerrarRecompensas(); runCurrent(); assertNull("ya lo leyó en la ventana", mesa.actionMessage.value) }
            mesa.viewModelScope.cancel()
            assertEquals(if (seCierra) listOf("Mesa 4: No se pudo canjear los puntos: Cambió") else emptyList(), leer(tablet.planoDeMesas()))
        }
    }

    /** Codex r3 #4: el «no» de lo que tocó antes ya estaba en la mesa y el 409 abre la ventana encima: atrás nadie lo lee. Se dice al cerrarla. */
    @Test fun `puntos - la ventana tapa el aviso que ya se decia - se lee al cerrarla`() = runTest {
        for (seCierra in listOf(false, true)) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(soloEnLinea.last())
            tablet.sesion.avisos.dejar(AvisosDeMesa.Aviso("Mesa 4: No se pudo quitar el descuento: Ya no está", AvisosDeMesa.Tipo.RECHAZO, SUCURSAL, "o1"))
            esperarHasta("decir el de antes") { mesa.actionMessage.value != null }
            puerta.complete { throw HttpException(Response.error<Any>(409, """{"message":"Cambió","code":"LOYALTY_OFFER_CHANGED"}""".toResponseBody())) }
            esperarHasta("abrir la ventana") { mesa.recompensasAbiertas.value && tablet.sesion.avisos.lista.value.none { it.de?.isActive == true } }
            runCurrent()
            assertNull("detrás de la ventana no corre su tiempo", mesa.actionMessage.value)
            if (!seCierra) { mesa.cerrarRecompensas(); assertEquals(listOf("Mesa 4: No se pudo quitar el descuento: Ya no está"), leer(mesa)) }
            mesa.viewModelScope.cancel()
            assertEquals(!seCierra, leer(tablet.planoDeMesas()).isEmpty())
        }
    }

    /** Codex r2 #1: la cuenta cambió en otro aparato y el botón todavía estaba pintado. Sin la lectura de esta cuenta no hay oferta que canjear. */
    @Test fun `puntos - sin la lectura de la cuenta no se manda nada`() = runTest {
        soloEnLineaTarda()
        val mesa = mesa4EnPantalla(sinRed = false, cuenta = conLupita)
        esperarHasta("leer los puntos") { mesa.loyaltyFallo.value != null }
        val antes = pedidas
        mesa.releerRecompensas()
        mesa.redeemPoints(100, 10.0)
        esperarHasta("leer otra vez") { !mesa.isLoadingCheck.value }
        runCurrent()
        assertEquals(antes, pedidas)
        mesa.viewModelScope.cancel()
    }

    /** Codex r1 #1: con la cuenta que enseñó la ventana. Si otra petición ya la cambió (el canje que se perdió), el SERVIDOR no canjea dos veces. */
    @Test fun `puntos - manda la version de la cuenta que se leyo`() = runTest {
        val mandado = io.mockk.slot<RedeemPointsRequest>()
        val puerta = soloEnLineaTarda()
        coEvery { tablet.api.redeemLoyaltyPoints(SUCURSAL, any(), capture(mandado)) } coAnswers { pedidas++; puerta.await()(); RedeemPointsResponse(data = RedeemPointsData(100, 10.0)) }
        val mesa = tocada(soloEnLinea.last())
        puerta.complete {}
        esperarHasta("canjear") { mesa.actionMessage.value != null }
        assertEquals(conLupita.version, mandado.captured.expectedVersion)
        mesa.viewModelScope.cancel()
    }

    /** Codex r1 #7: 408, 429 o el HTML de un intermediario no los contestó nuestra API: no es un «no». */
    @Test fun `solo en linea - sale y contesta un intermediario - el plano dice que no se sabe`() = runTest {
        val html = "text/html".toMediaType()
        val json = "application/json".toMediaType()
        for (a in soloEnLinea) for ((codigo, tipo) in listOf(408 to json, 429 to json, 403 to html)) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(a)
            mesa.viewModelScope.cancel()
            puerta.complete { throw HttpException(Response.error<Any>(codigo, (if (tipo == html) "<html>" else "{}").toResponseBody(tipo))) }
            acabo()
            assertEquals("${a.que} $codigo", listOf("Mesa 4: $NO_SE_PUDO_CONFIRMAR"), leer(tablet.planoDeMesas()))
        }
    }

    /** Codex r1, pregunta 2: lo que se tocó antes de salir puede bajar la cuenta. «Pagar» espera, como si no hubiera salido. */
    @Test fun `solo en linea - vuelve a entrar con algo en camino - Pagar espera, y al terminar ya cobra`() = runTest {
        for (a in soloEnLinea) {
            val puerta = soloEnLineaTarda()
            val mesa = tocada(a)
            mesa.viewModelScope.cancel()
            val otraVez = tablet.pantalla()
            otraVez.loadCheck()
            esperarHasta("leer otra vez") { otraVez.check.value != null && !otraVez.isLoadingCheck.value }
            try {
                assertFalse(a.que, otraVez.preparePagar())
                assertEquals(a.que, CUENTA_SE_ACTUALIZA, otraVez.blockedNotice.value)
                assertEquals(a.que, TableSession.Mode.ORDERING, tablet.sesion.current()?.mode)
            } finally { puerta.complete {} } // el envío ya no se deja cancelar
            esperarHasta("terminar ${a.que}") { mesa.viewModelScope.coroutineContext.job.children.none() }
            assertTrue(a.que, otraVez.preparePagar())
            otraVez.viewModelScope.cancel()
        }
    }

    /** Codex r1 #6: con el PIN de un gerente y la respuesta perdida, el plano también dice de qué mesa habla. */
    @Test fun `cortesia de un producto desde el plano - con PIN y sin respuesta - dice la mesa`() = runTest {
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        val puerta = soloEnLineaTarda()
        val plano = tablet.planoDeMesas()
        plano.selectTable("m4")
        plano.compItem(plano.selectedTable()!!, "i1", "Cumpleaños")
        esperarHasta("mandar la cortesía") { pedidas == 1 }
        plano.selectTable("m9")
        puerta.complete { throw java.io.IOException("unexpected end of stream").apply { addSuppressed(com.avoqado.pos.core.data.network.EnviadoConAutorizacion) } }
        esperarHasta("decirlo") { plano.actionMessage.value != null }
        assertEquals("Mesa 4: $NO_SE_PUDO_CONFIRMAR", plano.actionMessage.value)
        assertTrue(plano.actionEsAviso.value)
        plano.viewModelScope.cancel()
    }

    /** Codex r2 #6: otra caja cobró la cuenta entre el toque y el envío, y ya no está en el plano: el aviso dice igual de qué mesa habla. */
    @Test fun `cortesia de un producto desde el plano - la cuenta ya no esta en el plano - dice la mesa`() = runTest {
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        val puerta = soloEnLineaTarda()
        val plano = tablet.planoDeMesas()
        plano.selectTable("m4")
        val la4 = plano.selectedTable()!!
        tablet.plano = planoConMesa4(*emptyArray())
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        plano.compItem(la4, "i1", "Cumpleaños")
        esperarHasta("mandar la cortesía") { pedidas == 1 }
        plano.viewModelScope.cancel()
        puerta.complete { no("La cuenta ya está pagada") }
        acabo()
        assertEquals(listOf("Mesa 4: No se pudo dar de cortesía: La cuenta ya está pagada"), leer(tablet.planoDeMesas()))
    }

    /** La misma cortesía se da desde la hoja del plano, y de ahí también se sale (a «Cobrar», «Pedidos»…). */
    @Test fun `cortesia de un producto desde el plano - sale del plano y al volver lo lee`() = runTest {
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        val puerta = soloEnLineaTarda()
        val plano = tablet.planoDeMesas()
        plano.selectTable("m4")
        plano.compItem(plano.selectedTable()!!, "i1", "Cumpleaños")
        esperarHasta("mandar la cortesía") { pedidas == 1 }
        plano.viewModelScope.cancel()
        puerta.complete { no("Ya es cortesía") }
        acabo()
        assertEquals(listOf("Mesa 4: No se pudo dar de cortesía: Ya es cortesía"), leer(tablet.planoDeMesas()))
    }

    /** SAMSUNG, 27-dic: con el SERVIDOR colgado, el plano también tarda 30 s en releerse; el aviso no lo espera (salía a los 60 s del toque). */
    @Test fun `cortesia de un producto desde el plano - cierra la hoja y el plano no contesta - lo dice sin esperarlo`() = runTest {
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        val puerta = soloEnLineaTarda()
        val plano = tablet.planoDeMesas()
        plano.startPolling(); runCurrent()
        plano.selectTable("m4")
        plano.compItem(plano.selectedTable()!!, "i1", "Cumpleaños")
        esperarHasta("mandar la cortesía") { pedidas == 1 }
        plano.selectTable(null)
        coEvery { tablet.api.getTables(SUCURSAL, any()) } coAnswers { kotlinx.coroutines.awaitCancellation() }
        puerta.complete { throw java.net.SocketTimeoutException("timeout") }
        esperarHasta("decirlo") { plano.actionMessage.value != null }
        assertEquals("Mesa 4: $NO_SE_PUDO_CONFIRMAR", plano.actionMessage.value)
        plano.viewModelScope.cancel()
    }

    /** Auditoría r6 #4: si la que cambió de lugar es la que recibe, el aviso nombraba a la que se iba a juntar. */
    @Test fun `juntar - si se movió la cuenta que recibe, el aviso nombra a ésa`() = runTest {
        val destino = DiningTable("m6", "6", status = "OCCUPIED", openOrders = listOf(OpenCheckSummary("o6", "1006", total = 10.0)))
        tablet.plano = planoConMesa4() + mesa5 + destino
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        coEvery { tablet.api.mergeOrders(SUCURSAL, any(), any()) } coAnswers {
            tablet.plano = planoConMesa4() + mesa5 // otra caja movió la de la 6
            tablet.repo.refresh(SUCURSAL)
            no("No se puede juntar")
        }
        val plano = tablet.planoDeMesas()
        val (m4, m5) = tablet.repo.tables.value
        var dijo: Triple<Int, Int, String?>? = null
        plano.bulkUnir(destino, listOf(m4, m5)) { ok, fallaron, porQue -> dijo = Triple(ok, fallaron, porQue) }
        esperarHasta("juntar") { dijo != null }
        assertEquals(Triple(0, 2, "Mesa 4: No se puede juntar\nMesa 6: $CUENTA_CAMBIO_DE_LUGAR"), dijo)
    }
}

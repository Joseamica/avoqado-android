package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.SimpleSuccessResponse
import com.avoqado.pos.tables.domain.SE_APLICARA_AL_SINCRONIZAR
import io.mockk.coEvery
import io.mockk.every
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

    private fun TestScope.dicho(mesa: TableOrderViewModel, que: String) = esperarHasta("leer «$que»") { mesa.actionMessage.value == que }
    private fun entraOtraPersona() { every { tablet.storage.userId } returns "mesero-2"; tablet.sesion.sincronizarContexto("mesero-2", SUCURSAL) }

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

    @Test fun `cancelar desde el plano - el no se lee en la hoja, o en el plano si ya la cerró`() = runTest {
        val noSePudo = "Mesa 4: No se pudo cancelar la cuenta: $motivo"
        for (cierraLaHoja in listOf(false, true)) {
            tablet.repo.refresh(SUCURSAL).getOrThrow()
            val puerta = CompletableDeferred<Unit>()
            coEvery { tablet.api.cancelOrder(SUCURSAL, any(), any()) } coAnswers { puerta.await(); no() }
            val plano = tablet.planoDeMesas()
            plano.startPolling(); runCurrent()
            plano.selectTable("m4")
            plano.anularCuenta(plano.selectedTable()!!, "Se fueron")
            esperarHasta("pedir") { plano.actionState.value is TableActionState.Working }
            if (cierraLaHoja) plano.selectTable(null)
            puerta.complete(Unit)
            esperarHasta("contestar") { plano.actionState.value is TableActionState.Error || plano.actionMessage.value != null }
            if (cierraLaHoja) assertEquals(listOf(noSePudo), leer(plano))
            else { assertEquals(motivo, (plano.actionState.value as TableActionState.Error).message); assertTrue(leer(plano).isEmpty()) }
            plano.viewModelScope.cancel()
        }
    }
}

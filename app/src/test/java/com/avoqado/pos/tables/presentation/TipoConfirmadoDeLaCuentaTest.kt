package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetailsResponse
import com.avoqado.pos.tables.data.TableSession
import io.mockk.coEvery
import java.net.UnknownHostException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * hz:0dc01bdd:D1 (Codex r2 del código, #2 y #4): el tipo que el SERVIDOR confirma lo guarda quien resolvió ESE cambio (la cola o la respuesta
 * en línea), en la copia de SU cuenta. Antes lo guardaba la pantalla abierta: se perdía si el mesero ya estaba en otra mesa, y el acuse de
 * cualquier otro cambio guardaba el tipo que seguía por subir. Pantalla, repositorio, cola y disco reales.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TipoConfirmadoDeLaCuentaTest : ConTabletaDePrueba() {
    private val api = tablet.api
    init { coEvery { api.updateOrderDetails(SUCURSAL, any(), any()) } answers { tablet.enLinea { OrderDetailsResponse() } } }
    private fun tipo(payload: JsonObject) = payload["orderType"]?.jsonPrimitive?.content
    private fun confirmado(cuenta: String = "o1") = SyncAck("", "ACKED", result = json("""{"orderId":"$cuenta","version":4}"""))
    private fun rechazado() = SyncAck("", "REJECTED", "BUSINESS_RULE", "No se pudo", result = json("""{"orderId":"o1"}"""))

    /** El internet se fue justo antes de releer la cuenta: la cola sube, la lectura no llega. */
    private fun laCuentaNoSePuedeLeer() {
        coEvery { api.getOrderDetail(SUCURSAL, any()) } answers { tablet.lecturas.incrementAndGet(); throw UnknownHostException("sin red") }
    }

    private fun TestScope.elige(pantalla: TableOrderViewModel, tipo: String) {
        val filas = tablet.disco.filas.size
        pantalla.updateDetails(orderType = tipo)
        esperarHasta("guardar el tipo en la cola") { tablet.disco.filas.size > filas && !pantalla.isLoadingCheck.value }
    }

    private fun TestScope.subeLaCola(contesta: (tipo: String, payload: JsonObject) -> SyncAck?) {
        val planos = tablet.planos.get()
        tablet.sincronizar(contesta)
        esperarHasta("subir la cola") { tablet.enLaCola().none { it.endsWith("PENDING") } && tablet.planoAlDia(planos + 1) }
    }

    /** Lo que diría su comanda, ya leída la cola (la lee aparte del resto). */
    private fun TestScope.dice(tipo: String, pantalla: TableOrderViewModel) = esperarHasta("decir $tipo (dice ${pantalla.tipoDeLaCuenta})") { pantalla.tipoDeLaCuenta == tipo }

    /** Cierra la app, la vuelve a abrir sin internet y entra a la cuenta: el tipo que diría su comanda. */
    private fun TestScope.alReabrirSinRed(abrir: () -> Unit = tablet::abrirMesa4): String? {
        tablet.conRed.value = false
        tablet.encender()
        abrir()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("abrir la cuenta guardada") { !pantalla.isLoadingCheck.value }
        return pantalla.tipoDeLaCuenta
    }

    @Test fun `el tipo que sube con el mesero en otra mesa se queda en su cuenta`() = runTest {
        elige(mesa4EnPantalla(), "PICKUP")
        tablet.sesion.clear()
        subeLaCola { _, _ -> confirmado() }
        assertEquals("PICKUP", alReabrirSinRed())
    }

    @Test fun `el tipo de una mesa abierta sin internet se queda aunque el SERVIDOR nunca la haya enseñado`() = runTest {
        abrirSinRed()
        elige(tablet.pantalla().also { it.loadCheck() }, "DELIVERY")
        tablet.sesion.clear()
        tablet.plano = planoConMesa4(OpenCheckSummary("o9", "1009", version = 3))
        subeLaCola { tipo, _ -> if (tipo == "OPEN_TABLE") SyncAck("", "ACKED", result = json("""{"localOrderId":"local-1","orderId":"o9","orderNumber":"1009","version":3}"""))
            else confirmado("o9") }
        assertEquals("DELIVERY", alReabrirSinRed {
            tablet.abrir(TableSession.Active("m4", "4", "Salón", "o9", "1009", 3, 0, TableSession.Mode.ORDERING))
        })
    }

    @Test fun `el tipo que la cola sube se sigue diciendo si la cuenta ya no se puede leer`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        laCuentaNoSePuedeLeer()
        subeLaCola { _, _ -> confirmado() }
        esperarHasta("intentar releer") { !pantalla.isLoadingCheck.value }
        assertEquals("PICKUP", pantalla.tipoDeLaCuenta)
        pantalla.addCustomAmount("Café", 3500) // guardar el borrador no regresa el tipo de la última lectura
        assertEquals("PICKUP", alReabrirSinRed())
    }

    @Test fun `el tipo rechazado no se queda por haberse confirmado otro cambio de la cuenta`() = runTest {
        val pantalla = mesa4EnPantalla(cuenta = mesa4().copy(orderType = "DINE_IN"))
        elige(pantalla, "TAKEOUT")
        elige(pantalla, "DELIVERY")
        laCuentaNoSePuedeLeer()
        subeLaCola { _, payload -> if (tipo(payload) == "DELIVERY") rechazado() else confirmado() }
        esperarHasta("intentar releer") { !pantalla.isLoadingCheck.value }
        dice("TAKEOUT", pantalla) // el que sí entró
        assertEquals("TAKEOUT", alReabrirSinRed())
    }

    @Test fun `con internet el tipo confirmado se queda aunque la cuenta ya no se pueda leer`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        pantalla.updateDetails(orderType = "PICKUP")
        esperarHasta("guardar el tipo") { tablet.planoAlDia(planos + 1) && !pantalla.isLoadingCheck.value }
        assertEquals("PICKUP", pantalla.tipoDeLaCuenta)
        assertEquals("PICKUP", alReabrirSinRed())
    }

    @Test fun `el rechazo del tipo de otra cuenta no borra el que esta acaba de guardar`() = runTest {
        val pantalla = mesa4EnPantalla(sinRed = false)
        laCuentaNoSePuedeLeer()
        val planos = tablet.planos.get()
        pantalla.updateDetails(orderType = "DELIVERY")
        esperarHasta("guardar el tipo") { tablet.planoAlDia(planos + 1) && !pantalla.isLoadingCheck.value }
        tablet.encolar("UPDATE_DETAILS", """{"orderId":"o-otra","orderType":"TAKEOUT"}""")
        subeLaCola { _, _ -> SyncAck("", "REJECTED", "BUSINESS_RULE", "No se pudo") }
        dice("DELIVERY", pantalla)
        assertEquals("DELIVERY", alReabrirSinRed())
    }

    /** Leída la cuenta, manda el SERVIDOR: otra caja pudo regresarla a «En el local». */
    @Test fun `la cuenta leida despues gana al tipo confirmado aqui`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "PICKUP")
        tablet.cuentas["o1"] = mesa4().copy(orderType = "PICKUP")
        subeLaCola { _, _ -> confirmado() }
        tablet.cuentas["o1"] = mesa4(version = 5).copy(orderType = "DINE_IN")
        pantalla.loadCheck()
        esperarHasta("leer la cuenta") { pantalla.check.value?.version == 5 && !pantalla.isLoadingCheck.value }
        dice("DINE_IN", pantalla)
        assertEquals("DINE_IN", alReabrirSinRed())
    }

    /** La cuenta que se separa sin internet nace con el tipo de la suya, también si ése todavía no venía en ninguna lectura. */
    @Test fun `la cuenta separada sin internet se lleva el tipo ya confirmado`() = runTest {
        val pantalla = mesa4EnPantalla()
        elige(pantalla, "TAKEOUT")
        tablet.sesion.clear()
        subeLaCola { _, _ -> confirmado() }
        tablet.conRed.value = false
        tablet.abrirMesa4()
        tablet.repo.splitOrder(SUCURSAL, "o1", listOf(REFRESCO), "k1").getOrThrow()
        assertEquals("TAKEOUT", tablet.borradores.load(SUCURSAL, "k1").cachedCheck?.orderType)
    }
}

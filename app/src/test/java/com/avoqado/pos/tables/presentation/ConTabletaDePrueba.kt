package com.avoqado.pos.tables.presentation

import androidx.lifecycle.viewModelScope
import com.avoqado.pos.MainDispatcherRule
import com.avoqado.pos.core.data.sync.SyncAck
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.TableSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Rule

/** hz:14c40593:D4 · Lo que repiten las pruebas de «Separar cuenta»: abrir la «Mesa 4», separar, mandar una ronda y cambiar de cuenta. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class ConTabletaDePrueba {
    internal val tablet = TabletaDePrueba()
    @get:Rule val main = MainDispatcherRule(tablet.hilo)

    @After fun apagar() = tablet.apagar()

    // MARK: - La mesa de cada prueba

    /** El plano guardado y «Mesa 4» abierta: lo que hay siempre que se puede separar. */
    protected suspend fun abrirMesa4() {
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        tablet.abrirMesa4()
    }

    /** «Mesa 4» abierta SIN red, como `TablesViewModel.openTableOffline`: su fila y su tarjeta del plano, juntas. */
    protected suspend fun abrirSinRed() {
        tablet.plano = planoConMesa4(*emptyArray())
        tablet.repo.refresh(SUCURSAL).getOrThrow()
        tablet.conRed.value = false
        val abierta = TableSession.Active("m4", "4", "Salón", "local-1", "LOCAL", 1, 0, TableSession.Mode.ORDERING, isProvisional = true, localOrderId = "local-1")
        tablet.repo.markTableOccupiedLocally("m4", 2, SUCURSAL, abierta) { tarjeta ->
            tablet.cola.enqueue(SUCURSAL, "OPEN_TABLE", json("""{"tableId":"m4","localOrderId":"local-1"}"""), tarjetaDelPlano = tarjeta)
        }
        tablet.abrir(abierta)
    }

    /** «Mesa 4» leída con red en la pantalla; con [sinRed], el internet se cae después. */
    protected suspend fun TestScope.mesa4EnPantalla(sinRed: Boolean = true, cuenta: OrderDetail = mesa4()): TableOrderViewModel {
        tablet.cuentas["o1"] = cuenta
        abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("leer la cuenta") { pantalla.check.value != null && !pantalla.isLoadingCheck.value }
        tablet.conRed.value = !sinRed
        return pantalla
    }

    // MARK: - Los toques

    /** Separa [ids] y se queda en la cuenta original: null = separada; si no, el motivo. */
    protected fun TestScope.separar(pantalla: TableOrderViewModel, vararg ids: String): String? {
        var motivo: Result<String?>? = null
        pantalla.viewModelScope.launch { motivo = Result.success(pantalla.separar(ids.toList()).exceptionOrNull()?.let { it.message ?: "$it" }) }
        esperarHasta("separar") { motivo != null && !pantalla.isLoadingCheck.value }
        return motivo!!.getOrThrow()
    }

    /** Toca «Pagar»: ¿abrió el cobro? */
    protected fun TestScope.abreElCobro(pantalla: TableOrderViewModel): Boolean {
        var abrio: Boolean? = null
        pantalla.viewModelScope.launch { abrio = pantalla.preparePagar() }
        esperarHasta("tocar Pagar") { abrio != null }
        return abrio!!
    }

    /** Manda una ronda con estos importes libres y devuelve su llave. */
    protected fun TestScope.mandarRonda(pantalla: TableOrderViewModel, vararg productos: Pair<String, Int>): String {
        var listo = false
        productos.forEach { (nombre, cents) -> pantalla.addCustomAmount(nombre, cents) }
        pantalla.sendRound { _, _ -> listo = true }
        esperarHasta("mandar la ronda") { listo && !pantalla.isLoadingCheck.value }
        return tablet.disco.filas.last { it.type == "ADD_ITEMS" }.id
    }

    /** Cambia a la cuenta [id] de la misma mesa. */
    protected fun TestScope.ver(pantalla: TableOrderViewModel, id: String) {
        assertNotNull(pantalla.switchToCheck(cuentas().first { it.id == id }))
        esperarHasta("ver la cuenta $id") { pantalla.check.value?.id == id && !pantalla.isLoadingCheck.value }
    }

    protected fun TestScope.verLaNueva(pantalla: TableOrderViewModel): String = cuentas().last().id.also { ver(pantalla, it) }

    /** «Deshacer» sin internet: su fila detrás de la separación, y lo que se había ido regresa a la original. */
    protected suspend fun TestScope.deshacer(pantalla: TableOrderViewModel, k: String) {
        tablet.encolar("MERGE_ORDERS", """{"orderId":"o1","sourceLocalOrderId":"$k","porCuenta":true,"deshacerSeparacion":true}""")
        tablet.borradores.cambiarSeparados(SUCURSAL, "o1") { it - k }
        pantalla.loadCheck()
        esperarHasta("volver a leer") { !pantalla.isLoadingCheck.value }
    }

    // MARK: - Lo que quedó

    /** La llave de la última cuenta separada. */
    protected fun nueva(): String = tablet.payload("SPLIT_ORDER").getValue("newLocalOrderId").jsonPrimitive.content
    protected fun cuentas(): List<OpenCheckSummary> = tablet.repo.tables.value.single { it.id == "m4" }.openOrders
    protected fun TableOrderViewModel.renglones(): List<String?> = splittableItems.value.map { it.productName }

    /** El acuse de una separación: la cuenta creada, con su id del SERVIDOR. */
    protected fun separacionSubida(payload: JsonObject, id: String = "o2", folio: String = "1002") = SyncAck("", "ACKED", result = json(
        """{"orderId":"o1","sourceVersion":4,"createdOrderId":"$id","createdOrderNumber":"$folio","createdVersion":1,"newLocalOrderId":${payload["newLocalOrderId"]}}"""))
}

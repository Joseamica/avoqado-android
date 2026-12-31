package com.avoqado.pos.tables.presentation

import com.avoqado.pos.core.domain.printing.ComandaDispatcher
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.tables.data.AddItemsRequest
import com.avoqado.pos.tables.data.AddItemsResponse
import com.avoqado.pos.tables.data.AppliedOrderDiscount
import com.avoqado.pos.tables.data.OpenCheckSummary
import com.avoqado.pos.tables.data.OrderDetail
import com.avoqado.pos.tables.data.OrderDetailItem
import com.avoqado.pos.tables.data.PreBillBalance
import com.avoqado.pos.tables.data.TableSession
import com.avoqado.pos.tables.data.UpdatedOrder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:3d4be3d8:D3 · Una mesa con descuentos automáticos se cobra y se separa sin internet: cada producto paga lo que se vio. Pantalla,
 * repositorio y cola reales. En la hora feliz: Limonada $100 (−$20) y Café $50 (−$10).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SaldoSinRedAutomaticoTest : ConTabletaDePrueba() {
    private val limonada = Product(id = "p1", name = "Limonada", priceValue = 100.0)
    private val cafe = Product(id = "p2", name = "Café", priceValue = 50.0)
    private val deCuenta = "Esta cuenta tiene descuento de cuenta: sin internet no se cobra aquí. Cóbrala cuando vuelva la conexión."

    init { tablet.ponAutomaticos = HoraFelizDePrueba(SUCURSAL).pon }

    /** Manda los productos en una ronda y devuelve su llave. */
    private fun TestScope.mandar(pantalla: TableOrderViewModel, vararg productos: Product): String {
        var listo = false
        productos.forEach(pantalla::addProduct)
        pantalla.sendRound { _, _ -> listo = true }
        esperarHasta("mandar la ronda") { listo && !pantalla.isLoadingCheck.value }
        return pantalla.queued.value.lastOrNull()?.externalId?.split(":")?.get(1).orEmpty()
    }

    /** Toca «Pagar» y cobra en efectivo lo que abre; null = no abrió, y la razón queda en el aviso. */
    private suspend fun TestScope.cobrar(pantalla: TableOrderViewModel): Int? {
        if (!abreElCobro(pantalla)) return null
        val mesa = tablet.sesion.current()!!
        tablet.encolar("PAY_CASH", """{"${if (mesa.isProvisional) "localOrderId" else "orderId"}":"${mesa.orderId}","amountCents":${mesa.totalCents},"tipCents":0,"method":"CASH"}""")
        pantalla.cerrarCobroDeMesa()
        esperarHasta("cerrar el cobro") { !pantalla.isLoadingCheck.value }
        return mesa.totalCents
    }

    // MARK: - Abierta en este aparato, sin internet

    @Test fun `abierta sin internet se separa y cada quien paga lo suyo ya rebajado`() = runTest {
        abrirSinRed()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        mandar(pantalla, limonada)
        val ronda = mandar(pantalla, cafe)
        esperarHasta("sumar la mesa") { pantalla.payableTotalCents == 12000 }

        assertNull(separar(pantalla, "sync:$ronda:0"))
        assertEquals(8000, cobrar(pantalla))
        verLaNueva(pantalla)
        assertEquals(4000, cobrar(pantalla))
    }

    /** hz:2eb4740a:D14 · «$10 menos»: la limonada en $90 y 3 cafés de $50 en $120, no en $140. */
    @Test fun `P1 un monto en 3 piezas se separa y se cobra sin internet en 120`() = runTest {
        tablet.ponAutomaticos = HoraFelizDePrueba(SUCURSAL, listOf(HoraFelizDePrueba.DIEZ_MENOS)).pon
        abrirSinRed()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        mandar(pantalla, limonada)
        val ronda = mandar(pantalla, cafe, cafe, cafe)
        esperarHasta("sumar la mesa") { pantalla.payableTotalCents == 9000 + 12000 }

        assertNull(separar(pantalla, "sync:$ronda:0"))
        assertEquals(9000, cobrar(pantalla))
        verLaNueva(pantalla)
        assertEquals(12000, cobrar(pantalla))
    }

    /**
     * hz:2eb4740a:D14 · Dos dulces de $13.00 (al de nuez ya se le bajaron $10): sólo los distinguen sus extras. Se perdían al separar, y con
     * ellos lo que «Repetir» y «¡MARCHAR!» sacan de la cuenta nueva.
     */
    @Test fun `P1 los extras siguen en la cuenta separada dos veces y al volver a abrir la app, y no se cobran otra vez`() = runTest {
        tablet.ponAutomaticos = HoraFelizDePrueba(SUCURSAL, listOf(HoraFelizDePrueba.DIEZ_MENOS)).pon
        val dulce = Product(id = "p3", name = "Dulce", priceValue = 8.0)
        abrirSinRed()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        pantalla.addProductWithModifiers(dulce, 1, listOf(SelectedModifier("g", "Extras", "m1", "Fresa", 500, note = "aparte")), note = null, automatico = null)
        pantalla.addProductWithModifiers(dulce, 1, listOf(SelectedModifier("g", "Extras", "m2", "Nuez", 1_500)), note = null)
        val ronda = mandar(pantalla, limonada)

        fun lee(de: TableOrderViewModel, cents: Int, vararg renglones: Triple<String, List<Pair<String, String?>>, Double>) {
            esperarHasta("sumar $cents") { de.payableTotalCents == cents && !de.isLoadingCheck.value }
            assertEquals(renglones.toList(), de.splittableItems.value.map { r -> Triple(r.productName, r.modifiers.map { it.name to it.notes }, r.total) })
        }
        val fresa = Triple("Dulce", listOf<Pair<String, String?>>("Fresa" to "aparte"), 13.0)
        val nuez = Triple("Dulce", listOf<Pair<String, String?>>("Nuez" to null), 13.0)
        lee(pantalla, 11600, fresa, nuez, Triple("Limonada", emptyList(), 90.0))

        assertNull(separar(pantalla, "sync:$ronda:0", "sync:$ronda:1"))
        lee(pantalla, 9000, Triple("Limonada", emptyList(), 90.0))
        verLaNueva(pantalla)
        lee(pantalla, 2600, fresa, nuez)

        assertNull(separar(pantalla, "sync:$ronda:1"))
        val fila = tablet.payload("SPLIT_ORDER")
        assertEquals("al SERVIDOR sólo le van las llaves y los importes",
            json("""{"itemRefs":[{"externalId":"sync:$ronda:1"}],"importeCents":1300,"restoCents":1300}"""),
            fila.filterKeys { it in setOf("itemRefs", "importeCents", "restoCents") })
        lee(pantalla, 1300, fresa)
        val ultima = verLaNueva(pantalla)
        lee(pantalla, 1300, nuez)

        tablet.encender()
        tablet.repo.hydrate(SUCURSAL)
        tablet.abrir(TableSession.Active("m4", "4", "Salón", ultima, "LOCAL", 1, 1300, TableSession.Mode.ORDERING, isProvisional = true, localOrderId = ultima))
        val otraVez = tablet.pantalla()
        otraVez.loadCheck()
        lee(otraVez, 1300, nuez)

        otraVez.repeatCourse(null)
        assertEquals("otro igual: $8 + $15 − $10", listOf(1300), otraVez.pending.value.map { it.item.totalPrice })
        val pedidos = slot<List<ComandaDispatcher.Pedido>>()
        every { tablet.cocina.despacharEnFondo(any(), any(), capture(pedidos), any(), any(), any(), any(), any()) } returns mockk(relaxed = true)
        otraVez.marcharCourse(null)
        esperarHasta("mandar la hoja") { pedidos.isCaptured } // lee el tipo de la cuenta antes de salir
        assertEquals(listOf(listOf("Nuez")), pedidos.captured.flatMap { it.lines }.map { it.modifiers })
        assertEquals(1300, cobrar(otraVez.apply { clearPending() }))
    }

    // MARK: - Del SERVIDOR

    private fun cuenta(vararg items: OrderDetailItem, descuentos: List<AppliedOrderDiscount> = emptyList(), version: Int = 3): OrderDetail {
        val total = items.sumOf { it.total } - descuentos.sumOf { it.amount }
        return OrderDetail(id = "o1", orderNumber = "1001", status = "CONFIRMED", paymentStatus = "PENDING", subtotal = items.sumOf { it.total }, total = total,
            covers = 3, discountAmount = descuentos.sumOf { it.amount }, discounts = descuentos, version = version, items = items.toList(),
            preBillBalance = Math.round(total * 100).toInt().let { PreBillBalance(it, 0, it) })
    }

    /** La limonada mandada con internet, como la guarda y la contesta el SERVIDOR; luego se cae la red. [otros]: lo que además trae la cuenta. */
    private suspend fun TestScope.limonadaEnviadaYSinRed(piloto: Boolean, otros: List<AppliedOrderDiscount> = emptyList(),
        parteCents: Int = 8000): TableOrderViewModel {
        tablet.piloto = piloto
        tablet.cuentas["o1"] = cuenta()
        tablet.plano = planoConMesa4(OpenCheckSummary("o1", "1001", covers = 3, total = 0.0, itemCount = 0, version = 3, waiterId = "mesero-1", waiterName = "Mesero"))
        coEvery { tablet.api.addOrderItems(SUCURSAL, "o1", any()) } answers {
            tablet.enLinea {
                val mandado = thirdArg<AddItemsRequest>().items.single()
                assertEquals("viaja firmado", "firma-hora", mandado.autoDiscount?.firma)
                tablet.cuentas["o1"] = cuenta(OrderDetailItem("i1", "p1", "Limonada", 1, 100.0, 100.0, externalId = mandado.externalId, parteCents = parteCents),
                    descuentos = listOf(AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i1")) + otros, version = 4)
                AddItemsResponse(data = UpdatedOrder("o1", 4))
            }
        }
        abrirMesa4()
        val pantalla = tablet.pantalla()
        pantalla.loadCheck()
        esperarHasta("leer la mesa vacía") { pantalla.check.value != null && !pantalla.isLoadingCheck.value }
        mandar(pantalla, limonada)
        esperarHasta("leerla con la limonada") { pantalla.check.value?.items?.size == 1 && pantalla.queued.value.isEmpty() && !pantalla.isLoadingCheck.value }
        if (piloto && otros.isEmpty()) esperarHasta("guardar la foto") { tablet.fotos.foto(SUCURSAL, "o1") != null }
        tablet.conRed.value = false
        if (piloto) esperarHasta("releerla sin red") { !pantalla.chequeAlDia.value && !pantalla.isLoadingCheck.value } // D19: el piloto la vuelve a pedir
        return pantalla
    }

    @Test fun `con el piloto, una cuenta con descuentos de renglon se cobra sin internet por su total`() = runTest {
        val pantalla = limonadaEnviadaYSinRed(piloto = true)
        val cobrado = cobrar(pantalla)
        assertEquals(pantalla.blockedNotice.value, 8000, cobrado)
    }

    @Test fun `con el piloto se separa lo enviado de lo que falta sincronizar y las dos se cobran`() = runTest {
        val pantalla = limonadaEnviadaYSinRed(piloto = true)
        val ronda = mandar(pantalla, cafe)
        assertNull(separar(pantalla, "sync:$ronda:0"))
        assertEquals(json("""{"importeCents":4000,"restoCents":8000,"sinAjustes":true}"""),
            tablet.payload("SPLIT_ORDER").filterKeys { it in setOf("importeCents", "restoCents", "sinAjustes") })
        val original = cobrar(pantalla)
        assertEquals(pantalla.blockedNotice.value, 8000, original)
        verLaNueva(pantalla)
        val nueva = cobrar(pantalla)
        assertEquals(pantalla.blockedNotice.value, 4000, nueva)
    }

    @Test fun `sin el piloto, una cuenta del SERVIDOR separada sigue por confirmar, como hoy`() = runTest {
        val pantalla = limonadaEnviadaYSinRed(piloto = false)
        val ronda = mandar(pantalla, cafe)
        assertNull(separar(pantalla, "sync:$ronda:0"))
        assertFalse("sin importes", "importeCents" in tablet.payload("SPLIT_ORDER"))
        assertNull(cobrar(pantalla))
        verLaNueva(pantalla)
        assertNull(cobrar(pantalla))
    }

    @Test fun `con un descuento de toda la cuenta sigue sin cobrarse, con el texto de hoy, y lo separado queda por confirmar`() = runTest {
        val pantalla = limonadaEnviadaYSinRed(piloto = true, otros = listOf(AppliedOrderDiscount("d2", "10 %", 8.0)), parteCents = 7200)
        assertNull(cobrar(pantalla))
        assertEquals(deCuenta, pantalla.blockedNotice.value)
        val ronda = mandar(pantalla, cafe)
        assertNull(separar(pantalla, "sync:$ronda:0"))
        assertFalse("sin importes", "importeCents" in tablet.payload("SPLIT_ORDER"))
        verLaNueva(pantalla)
        assertNull(cobrar(pantalla))
    }

    @Test fun `los descuentos que dicen su renglon no quitan lo simple a la cuenta, y los demas si`() {
        val limonada = OrderDetailItem("i1", "p1", "Limonada", 1, 100.0, 100.0)
        val hora = AppliedOrderDiscount("d1", "Hora feliz", 20.0, itemId = "i1")
        assertNull(motivoCuentaNoSimple(cuenta(limonada, descuentos = listOf(hora))))
        assertEquals("un SERVIDOR anterior no dice el renglón", deCuenta, motivoCuentaNoSimple(cuenta(limonada, descuentos = listOf(hora.copy(itemId = null)))))
        assertEquals("no suma lo rebajado", deCuenta, motivoCuentaNoSimple(cuenta(limonada, descuentos = listOf(hora)).copy(discountAmount = 28.0)))
        assertTrue(motivoCuentaNoSimple(cuenta(limonada, descuentos = listOf(hora)).copy(serviceChargeAmount = 8.0))!!.contains("cargo por servicio"))
    }
}

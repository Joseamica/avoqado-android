package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Con qué renglón se junta otra pieza (hz:3d4be3d8:D3). Lo comparten Cobrar y Mesas. */
class AutomaticosDelRenglonTest {

    private val horaFeliz = AutomaticoDelRenglon("regla-1", "Hora feliz", 15.0, "firma-1", "2026-12-29T00:30:00Z")
    private val entrada = ServiceCourseSnapshot("appetizers", "Aperitivos", "STANDARD")
    private val fuerte = ServiceCourseSnapshot("mains", "Principales", "STANDARD")

    private fun renglon(id: String, automatico: AutomaticoDelRenglon? = null, tiempo: ServiceCourseSnapshot? = null) = CartItem(
        id = id, type = CartItemType.ProductItem("sopa"), name = "Sopa", unitPrice = 10_000, automatico = automatico, serviceCourse = tiempo,
    )

    @Test
    fun `las piezas de mas nunca caen en un renglon de otro tiempo`() {
        val comoFuerte = renglon("fuerte", tiempo = fuerte)
        val conDescuento = renglon("entrada", horaFeliz, entrada)

        val uno = listOf(comoFuerte, conDescuento).conCantidad("entrada", 2, ahora = null)
        assertEquals(listOf(fuerte to 1, entrada to 1, entrada to 1), uno.map { it.serviceCourse to it.quantity })

        val dos = uno.conCantidad("entrada", 2, ahora = null)
        assertEquals("la siguiente se junta con la de su tiempo", listOf(1, 1, 2), dos.map { it.quantity })
    }

    @Test
    fun `agregar un producto se junta sin mirar el tiempo, como siempre`() {
        assertEquals(2, listOf(renglon("a", tiempo = fuerte)).agregarOJuntar(renglon("b", tiempo = entrada)).single().quantity)
    }

    @Test
    fun `una pieza con algo puesto a mano, por peso o de un combo nunca se junta`() {
        val limpio = renglon("a")
        val pieza = renglon("b")
        assertEquals("la limpia si", 1, listOf(limpio).agregarOJuntar(pieza).size)
        mapOf(
            "cortesia" to pieza.copy(isCortesia = true),
            "descuento elegido" to pieza.copy(itemDiscountId = "d1", itemDiscountType = "PERCENTAGE", itemDiscountValue = 10.0),
            "descuento sin id" to pieza.copy(itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 10.0),
            "precio a mano" to pieza.copy(priceAdjustment = 9_000),
            "por peso" to pieza.copy(weightKg = 0.5),
            "de un combo" to pieza.copy(promotionInstanceId = "combo-1"),
        ).forEach { (caso, nueva) -> assertEquals(caso, listOf("a", "b"), listOf(limpio).agregarOJuntar(nueva).map { it.id }) }
    }

    /** CA-3: con algo encima del automático, cada pieza guarda el suyo: al quitarlo, la de después de la hora no hereda la rebaja vencida. */
    @Test
    fun `con cortesia, precio a mano o Quitar encima, la pieza de despues de la hora no hereda el de abajo`() {
        class Encima(val poner: (CartItem) -> CartItem, val quitar: (CartItem) -> CartItem)
        mapOf(
            "cortesia" to Encima({ it.copy(isCortesia = true, cortesiaReason = "Demora") }, { it.copy(isCortesia = false, cortesiaReason = null) }),
            "precio a mano" to Encima({ it.copy(priceAdjustment = 9_000) }, { it.copy(priceAdjustment = null) }),
            "quitado" to Encima({ it.copy(automaticoQuitado = true) }, { it.copy(automaticoQuitado = false) }),
        ).forEach { (caso, encima) ->
            val uno = encima.poner(renglon("a", horaFeliz))
            val enLaHora = listOf(uno).conCantidad("a", 2, ahora = horaFeliz.copy(agregadoEn = "2026-12-29T00:45:00Z"))
            assertEquals("$caso: en la hora sube en su renglon", listOf(2), enLaHora.map { it.quantity })

            val despues = enLaHora.conCantidad("a", 3, ahora = null).conCantidad("a", 3, ahora = null)
            assertEquals("$caso: lo de despues, junto y aparte", listOf(2, 2), despues.map { it.quantity })
            assertEquals("$caso: mientras, todas valen lo mismo", 4 * uno.totalPrice, despues.sumOf { it.totalPrice })
            assertEquals("$caso: al quitarlo, cada una el suyo", listOf(17_000, 20_000), despues.map { encima.quitar(it).totalPrice })
        }
    }

    /** Uno elegido a mano no se puede quitar de un renglón: el de abajo no regresa, y partir uno de monto fijo lo daría dos veces. */
    @Test
    fun `con un descuento elegido a mano la cantidad sube en su renglon, como siempre`() {
        val elegido = renglon("a", horaFeliz).copy(itemDiscountId = "d1", itemDiscountType = "FIXED_AMOUNT", itemDiscountValue = 50.0)
        assertEquals(listOf(15_000), listOf(elegido).conCantidad("a", 2, ahora = null).map { it.totalPrice })
    }

    @Test
    fun `lo agregado despues de la hora no se junta con el quitado, que puede volver a ponerse`() {
        val quitado = renglon("a", horaFeliz).copy(automaticoQuitado = true)
        val venta = listOf(quitado).agregarOJuntar(renglon("b"))
        assertEquals(listOf(8_500, 10_000), venta.map { it.copy(automaticoQuitado = false).totalPrice })
    }

    /** Casi ningún negocio tiene reglas: un toque no debe costar nada de más. */
    @Test
    fun `sin reglas guardadas no se pregunta ni la sucursal`() {
        listOf(null, AutomaticosGuardados("venue-1", emptyList(), "2026-12-29T00:30:00Z", "arranque-a", 0, 0)).forEach { guardadas ->
            val memoria = mockk<SecureStorage>()
            val pon = PonAutomaticos(mockk { every { automaticos } returns MutableStateFlow(guardadas) }, memoria, mockk(), mockk())
            assertNull(pon.para(Product(id = "sopa", name = "Sopa", priceValue = 100.0)))
            verify(exactly = 0) { memoria.venueId }
        }
    }

    @Test
    fun `una pieza a la que se le quito no toma el descuento del renglon`() {
        val puesto = renglon("a", horaFeliz)
        assertEquals(2, listOf(puesto).agregarOJuntar(renglon("b", horaFeliz).copy(automaticoQuitado = true)).size)
        assertEquals("al reves, sigue sin el", 1, listOf(puesto.copy(automaticoQuitado = true)).agregarOJuntar(renglon("b", horaFeliz)).size)
    }
}

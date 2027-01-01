package com.avoqado.pos.pos.domain

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.AutomaticosGuardados
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.ServiceCourseSnapshot
import com.avoqado.pos.tables.presentation.HoraFelizDePrueba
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

    @Test
    fun `lo agregado despues de la hora no se junta con el quitado, que puede volver a ponerse`() {
        val quitado = renglon("a", horaFeliz).copy(automaticoQuitado = true)
        val venta = listOf(quitado).agregarOJuntar(renglon("b"))
        assertEquals(listOf(8_500, 10_000), venta.map { it.copy(automaticoQuitado = false).totalPrice })
    }

    /** hz:2eb4740a:D14: si el dueño cambia el monto, cada pieza se queda con el que tenía al agregarla. */
    @Test
    fun `otro monto o un porcentaje no se juntan, y dos montos iguales rebajan por las dos piezas`() {
        val diez = horaFeliz.copy(porcentaje = 0.0, montoCents = 1_000)
        fun juntar(otro: AutomaticoDelRenglon) = listOf(renglon("a", diez)).agregarOJuntar(renglon("b", otro)).map { it.quantity to it.totalPrice }

        assertEquals("$10 y $15", listOf(1 to 9_000, 1 to 8_500), juntar(diez.copy(montoCents = 1_500)))
        assertEquals("$10 y 15 %", listOf(1 to 9_000, 1 to 8_500), juntar(horaFeliz))
        assertEquals("$10 y $10", listOf(2 to 18_000), juntar(diez))
    }

    /** Casi ningún negocio tiene reglas: un toque no debe costar nada de más. */
    @Test
    fun `sin reglas guardadas no se pregunta ni la sucursal`() {
        listOf(null, AutomaticosGuardados("venue-1", emptyList(), "2026-12-29T00:30:00Z", "arranque-a", 0, 0)).forEach { guardadas ->
            val memoria = mockk<SecureStorage>()
            val pon = PonAutomaticos(mockk { every { automaticos } returns MutableStateFlow(guardadas) }, memoria, mockk(), mockk())
            assertNull(pon.para(Product(id = "sopa", name = "Sopa", priceValue = 100.0), null))
            verify(exactly = 0) { memoria.venueId }
        }
    }

    /** hz:2eb4740a:D14: a un corte de $30, «$10 menos» le quita más que un 20 %; a uno de $80, al revés. */
    @Test
    fun `se pone la que mas rebaja al precio del producto, y al repetir, al del renglon sin sus extras`() {
        val pon = HoraFelizDePrueba(
            reglas = listOf(
                ReglaAutomatica(id = "diez", name = "Martes de corte", value = null, montoCents = 1_000, scope = "ITEM", firma = "firma-diez"),
                ReglaAutomatica(id = "veinte", name = "Hora feliz", value = 20.0, scope = "ITEM", firma = "firma-veinte"),
            ),
        ).pon
        val diezPesos = AutomaticoDelRenglon("diez", "Martes de corte", firma = "firma-diez", agregadoEn = HoraFelizDePrueba.AGREGADO, montoCents = 1_000)
        val veintePorCiento = AutomaticoDelRenglon("veinte", "Hora feliz", 20.0, "firma-veinte", HoraFelizDePrueba.AGREGADO)

        assertEquals(diezPesos, pon.para(Product(id = "corte", name = "Corte", priceValue = 30.0), null))
        assertEquals(veintePorCiento, pon.para(Product(id = "corte", name = "Corte", priceValue = 80.0), null))

        val conExtra = renglon("a").copy(unitPrice = 3_000, selectedModifiers = listOf(SelectedModifier("g", "Extras", "m", "Barba", 9_000)))
        assertEquals(diezPesos, pon.para(conExtra, null))
        assertEquals(veintePorCiento, pon.para(conExtra.copy(unitPrice = 8_000), null))
    }

    /** hz:2eb4740a:D14 · `priceInCents` se topa en $21,474,836.47: con el precio recortado ganaba el monto, que rebaja menos. */
    @Test
    fun `arriba de 21 millones gana la que mas rebaja al precio completo`() {
        fun gana(precio: Double, vararg reglas: ReglaAutomatica) =
            HoraFelizDePrueba(reglas = reglas.toList()).pon.para(Product(id = "oro", name = "Oro", priceValue = precio, soldByWeight = true), null)?.id
        fun monto(cents: Int) = ReglaAutomatica(id = "a-monto", name = "Monto", montoCents = cents, scope = "ITEM", firma = "m")
        fun porCiento(cuanto: Double) = ReglaAutomatica(id = "b-por-ciento", name = "Por ciento", value = cuanto, scope = "ITEM", firma = "p")

        assertEquals("$300,000 contra $250,000", "b-por-ciento", gana(30_000_000.0, porCiento(1.0), monto(25_000_000)))

        // En el tope los dos lo dejan en $0 y desempata el id; con un centavo más, el monto ya no alcanza.
        val todo = arrayOf(porCiento(100.0), monto(Int.MAX_VALUE))
        assertEquals("$21,474,836.47", "a-monto", gana(21_474_836.47, *todo))
        assertEquals("$21,474,836.48", "b-por-ciento", gana(21_474_836.48, *todo))
    }

    @Test
    fun `una pieza a la que se le quito no toma el descuento del renglon`() {
        val puesto = renglon("a", horaFeliz)
        assertEquals(2, listOf(puesto).agregarOJuntar(renglon("b", horaFeliz).copy(automaticoQuitado = true)).size)
        assertEquals("al reves, sigue sin el", 1, listOf(puesto.copy(automaticoQuitado = true)).agregarOJuntar(renglon("b", horaFeliz)).size)
    }

    // MARK: - Con un cliente de un grupo (hz:2eb4740a:D14)

    private val delGrupo = AutomaticoDelRenglon("regla-a", "Empleados", 30.0, "firma-a", "2026-12-29T00:30:00Z", grupoId = "a")

    @Test
    fun `otra pieza con el descuento del mismo grupo se junta, y sin el no`() {
        val puesto = renglon("a", delGrupo)
        assertEquals(listOf(2 to 14_000), listOf(puesto).agregarOJuntar(renglon("b", delGrupo)).map { it.quantity to it.totalPrice })
        assertEquals("ya sin cliente", listOf(1 to 7_000, 1 to 10_000), listOf(puesto).agregarOJuntar(renglon("b")).map { it.quantity to it.totalPrice })
    }

    @Test
    fun `a un renglon que recuerda haber quitado uno no se le junta la pieza que lo trae`() {
        val sinEl = renglon("a").copy(automaticosQuitados = setOf("regla-a"))
        assertEquals(listOf(1 to 10_000, 1 to 7_000), listOf(sinEl).agregarOJuntar(renglon("b", delGrupo)).map { it.quantity to it.totalPrice })
        val loRecuerda = renglon("a", delGrupo).copy(automaticosQuitados = setOf("regla-a"))
        assertEquals("aunque lo traiga", 2, listOf(loRecuerda).agregarOJuntar(renglon("b", delGrupo)).size)

        val otra = listOf(sinEl).agregarOJuntar(renglon("b")).single()
        assertEquals("sin descuento las dos, si: y no se le olvida", 2 to setOf("regla-a"), otra.quantity to otra.automaticosQuitados)
    }

    @Test
    fun `dos piezas juntas conservan la hora mas vieja`() {
        fun hora(vieja: String?, automatico: AutomaticoDelRenglon? = null) =
            listOf(renglon("a", automatico).copy(agregadoEn = vieja)).agregarOJuntar(renglon("b", automatico).copy(agregadoEn = "2026-12-29T00:58:00Z")).single().agregadoEn

        assertEquals("2026-12-29T00:40:00Z", hora("2026-12-29T00:40:00Z"))
        // El renglón que ya estaba lo guardó la versión anterior, sin hora: la de su descuento, y si no traía, la de la pieza nueva.
        assertEquals(horaFeliz.agregadoEn, hora(null, horaFeliz))
        assertEquals("2026-12-29T00:58:00Z", hora(null))
    }
}

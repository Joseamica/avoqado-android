package com.avoqado.pos.pos.domain

import com.avoqado.pos.pos.data.model.AutomaticoDelRenglon
import com.avoqado.pos.pos.data.model.CartItem
import com.avoqado.pos.pos.data.model.CartItemType
import com.avoqado.pos.pos.data.model.Product
import com.avoqado.pos.pos.data.model.ReglaAutomatica
import com.avoqado.pos.pos.data.model.SelectedModifier
import com.avoqado.pos.pos.data.model.quitadas
import com.avoqado.pos.tables.presentation.HoraFelizDePrueba
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 🔴 DINERO. Qué descuento se queda en un renglón al elegir, cambiar o quitar al cliente (hz:2eb4740a:D14). Las reglas y los casos salen de
 * la tabla que también corren el SERVIDOR y la terminal: G10 (10 %, siempre), HF (20 %, de 18:00 a 18:59), y las de los grupos A (30 % y
 * $2.50), B (15 %) y C ($12).
 */
class AlCambiarDeClienteTest {

    private val tabla = Json.parseToJsonElement(File("src/test/resources/descuentoAlCambiarDeCliente.json").readText()).jsonObject
    private val reglas = tabla.getValue("reglas").jsonArray.map { Json.decodeFromJsonElement<ReglaAutomatica>(it) }

    /** Al empezar son las 18:30: dentro de la hora feliz. */
    private val caja = HoraFelizDePrueba(reglas = reglas)
    private val pon = caja.pon

    private val enLaHoraFeliz = "2026-12-29T00:58:00Z"
    private val alSalir = "2026-12-29T01:03:00Z"

    private fun trae(id: String, agregadoEn: String = alSalir): AutomaticoDelRenglon = reglas.single { it.id == id }.let {
        AutomaticoDelRenglon(it.id, it.name, it.value ?: it.porcentaje ?: 0.0, it.firma, agregadoEn, it.montoCents, it.customerGroupId)
    }

    private fun cafe(automatico: AutomaticoDelRenglon? = null, agregadoEn: String? = alSalir) = CartItem(
        id = "renglon", type = CartItemType.ProductItem("cafe"), name = "Café", unitPrice = 5_000, categoryId = "bebidas",
        automatico = automatico, agregadoEn = agregadoEn,
    )

    private fun extras(cents: Int) = listOf(SelectedModifier("g", "Extras", "m", "Shot", cents))

    @Test
    fun `la tabla que tambien corren el SERVIDOR y la terminal`() {
        val casos = tabla.getValue("casos").jsonArray.map { it.jsonObject }
        assertEquals("La tabla llegó incompleta", 21, casos.size)
        // La hora de ahora no cuenta: manda la de cuando se agregó, dentro de la hora feliz o ya pasada.
        val distintos = listOf("a las 18:30" to caja::empieza, "a las 20:30" to caja::termina).flatMap { (cuando, son) ->
            son()
            casos.mapNotNull { caso -> loQueFalla(caso)?.let { "$cuando, ${caso.getValue("nombre").jsonPrimitive.content}: $it" } }
        }
        assertEquals("", distintos.joinToString("\n"))
    }

    private fun loQueFalla(caso: JsonObject): String? {
        val hora = caso.getValue("hora").jsonPrimitive.content
        val (base, piezas) = caso.getValue("renglon").jsonObject.let { it.getValue("baseCents").jsonPrimitive.int to it.getValue("piezas").jsonPrimitive.int }
        val kilos = caso.getValue("renglon").jsonObject.getValue("gramos").jsonPrimitive.intOrNull?.let { it / 1000.0 }
        val sinExtras = cafe(agregadoEn = hora).copy(
            quantity = piezas, weightKg = kilos, automaticosQuitados = caso.getValue("quitadas").jsonArray.map { it.jsonPrimitive.content }.toSet(),
            automatico = (caso.getValue("trae") as? JsonObject)?.let {
                AutomaticoDelRenglon(
                    id = it.getValue("id").jsonPrimitive.content, nombre = "El que traía", porcentaje = it["value"]?.jsonPrimitive?.double ?: 0.0,
                    firma = "la-suya", agregadoEn = hora, montoCents = it["montoCents"]?.jsonPrimitive?.int,
                    grupoId = it.getValue("grupoId").jsonPrimitive.contentOrNull,
                )
            },
        )
        val antes = sinExtras.copy(selectedModifiers = extras((base - sinExtras.lineBeforeDiscountCents) / piezas))
        assertEquals(base, antes.lineBeforeDiscountCents)

        val despues = pon.alCambiarDeCliente(antes, caso.getValue("grupo").jsonPrimitive.contentOrNull)
        val queda = caso.getValue("queda").jsonPrimitive.contentOrNull
        val esperado = when (queda) {
            antes.automatico?.id -> antes
            null -> antes.copy(automatico = null)
            else -> antes.copy(automatico = trae(queda, despues.automatico?.agregadoEn.orEmpty()))
        }
        return when {
            despues.automatico?.id != queda -> "quedó ${despues.automatico?.id} y es $queda"
            despues != esperado -> "quedó $despues y es $esperado"
            // La hora con que viaja su firma es la del renglón, no la de ahora.
            despues != antes && queda != null && java.time.Instant.parse(despues.automatico?.agregadoEn) != java.time.Instant.parse(hora) ->
                "viaja con la hora ${despues.automatico?.agregadoEn}"
            else -> null
        }
    }

    // MARK: - Lo quitado a mano

    @Test
    fun `el de otro grupo que se habia quitado se suelta, y no se le olvida`() {
        val quitado = cafe(trae("A30")).copy(automaticoQuitado = true)

        val sinCliente = pon.alCambiarDeCliente(quitado, null)
        assertEquals("sin «Volver a poner» para quien ya no está", quitado.copy(automatico = null, automaticoQuitado = false, automaticosQuitados = setOf("A30")), sinCliente)
        assertEquals("y si regresa la misma, tampoco vuelve solo", sinCliente, pon.alCambiarDeCliente(sinCliente, "A"))

        val conOtro = pon.alCambiarDeCliente(quitado, "B")
        assertEquals("B15" to 4_250, conOtro.automatico?.id to conOtro.totalPrice)
        assertEquals(setOf("A30"), conOtro.quitadas)
    }

    @Test
    fun `uno general quitado se queda con su Volver a poner, y si entra el del grupo no regresa solo`() {
        val quitado = cafe(trae("G10")).copy(automaticoQuitado = true)
        assertSame(quitado, pon.alCambiarDeCliente(quitado, null))
        assertSame("nadie le da nada a ese grupo", quitado, pon.alCambiarDeCliente(quitado, "otro"))

        val conB = pon.alCambiarDeCliente(quitado, "B")
        assertEquals("B15" to 4_250, conB.automatico?.id to conB.totalPrice)
        assertEquals("quitan a la del grupo", null to setOf("G10"), pon.alCambiarDeCliente(conB, null).let { it.automatico to it.quitadas })
    }

    @Test
    fun `lo quitado es lo de antes mas lo que hoy esta quitado`() {
        val renglon = cafe(trae("G10")).copy(automaticosQuitados = setOf("A30"))
        assertEquals(setOf("A30"), renglon.quitadas)
        assertEquals(setOf("A30", "G10"), renglon.copy(automaticoQuitado = true).quitadas)
        assertEquals(emptySet<String>(), cafe().copy(automaticoQuitado = true).quitadas)
    }

    // MARK: - Lo puesto a mano manda en el precio, y por debajo también se decide

    @Test
    fun `de cortesia o rebajado a mano cobra lo mismo, y al deshacerlo sale el del cliente de ahora`() {
        val aMano = mapOf<String, CartItem.() -> CartItem>(
            "cortesia" to { copy(isCortesia = true) },
            "precio" to { copy(priceAdjustment = 4_900) },
            "descuento" to { copy(itemDiscountId = "d1", itemDiscountType = "PERCENTAGE", itemDiscountValue = 1.0) },
        )
        aMano.forEach { (caso, poner) ->
            val sinNada = cafe().poner()
            val elegida = pon.alCambiarDeCliente(sinNada, "A")
            assertEquals(caso, sinNada.totalPrice, elegida.totalPrice)
            val deshecho = elegida.copy(isCortesia = false, priceAdjustment = null, itemDiscountId = null, itemDiscountType = null, itemDiscountValue = null)
            assertEquals("$caso, al deshacerlo", 3_500, deshecho.totalPrice)

            val quitada = pon.alCambiarDeCliente(elegida, null)
            assertEquals("$caso, y ya sin ella", sinNada.totalPrice, quitada.totalPrice)
            assertEquals("$caso, y ya sin ella", "G10", quitada.automatico?.id)
        }
    }

    /** Con $1 a mano y $20 de extras, $12 le ganarían a 20 %; al regresar a $50, 20 % es más ($14): elegir a un cliente nunca sube el precio. */
    @Test
    fun `cual rebaja mas se mide con el precio de lista, no con el puesto a mano`() {
        val renglon = cafe(trae("HF", enLaHoraFeliz), enLaHoraFeliz).copy(selectedModifiers = extras(2_000), priceAdjustment = 100)
        assertSame(renglon, pon.alCambiarDeCliente(renglon, "C"))
    }

    // MARK: - Lo que no se toca

    @Test
    fun `combo, vale, renglon fijo, importe libre y paquete no se tocan`() {
        val renglon = cafe()
        assertEquals("control", "A30", pon.alCambiarDeCliente(renglon, "A").automatico?.id)
        listOf(
            renglon.copy(promotionInstanceId = "combo-1"), renglon.copy(areaTicketId = "vale-1"), renglon.copy(areaTicketLineId = "linea-1"),
            renglon.copy(locked = true), renglon.copy(type = CartItemType.CustomAmount), renglon.copy(type = CartItemType.CreditPack("paquete-1")),
        ).forEach { assertSame(it, pon.alCambiarDeCliente(it, "A")) }
    }

    @Test
    fun `un aparato que emite vales no pone nada`() {
        val emisor = HoraFelizDePrueba(reglas = reglas, emiteVales = true).pon
        val renglon = cafe()
        assertSame(renglon, emisor.alCambiarDeCliente(renglon, "A"))
        assertNull(emisor.para(Product(id = "cafe", name = "Café", priceValue = 50.0), "A"))
    }

    /** El dueño borró sus reglas mientras la venta estaba abierta: el del grupo no se queda con quien no es de él. */
    @Test
    fun `sin ninguna regla, el de otro grupo se va y lo demas queda igual`() {
        val vacia = HoraFelizDePrueba(reglas = emptyList()).pon
        assertNull(vacia.alCambiarDeCliente(cafe(trae("A30")), null).automatico)
        listOf(cafe(trae("A30")) to "A", cafe(trae("G10")) to null, cafe(trae("G10")) to "A", cafe() to "A").forEach { (renglon, grupo) ->
            assertSame(renglon, vacia.alCambiarDeCliente(renglon, grupo))
        }
    }

    // MARK: - Con qué hora

    @Test
    fun `sin la hora del renglon usa la de su descuento, y sin ninguna, la de ahora`() {
        caja.termina()
        val traiaElDelGrupo = cafe(trae("A30", enLaHoraFeliz), agregadoEn = null)
        assertEquals("la hora feliz con la que se pidió", "HF", pon.alCambiarDeCliente(traiaElDelGrupo, null).automatico?.id)

        val soloEnLaTarde = HoraFelizDePrueba(reglas = listOf(reglas.single { it.id == "A30" }.copy(timeFrom = "18:00", timeUntil = "18:59")))
        listOf(null, "", "ayer").forEach { ilegible ->
            soloEnLaTarde.empieza()
            val elegida = soloEnLaTarde.pon.alCambiarDeCliente(cafe(agregadoEn = ilegible), "A")
            assertEquals("$ilegible", "A30" to HoraFelizDePrueba.AGREGADO, elegida.automatico?.let { it.id to it.agregadoEn })
            soloEnLaTarde.termina()
            assertNull("$ilegible", soloEnLaTarde.pon.alCambiarDeCliente(cafe(agregadoEn = ilegible), "A").automatico)
        }
    }

    @Test
    fun `la hora de agregar es la del SERVIDOR, haya o no reglas`() {
        listOf(caja, HoraFelizDePrueba(reglas = emptyList())).forEach {
            assertEquals("2026-12-29T00:30:00Z", it.pon.horaDeAgregar())
            it.termina()
            assertEquals("2026-12-29T02:30:00Z", it.pon.horaDeAgregar())
        }
    }

    // MARK: - Al agregar

    @Test
    fun `con el cliente puesto entra el que mas rebaja entre el de su grupo y los de todos`() {
        val producto = Product(id = "cafe", name = "Café", priceValue = 50.0, categoryId = "bebidas")
        assertEquals("20 % contra 15 %", trae("HF", HoraFelizDePrueba.AGREGADO), pon.para(producto, "B"))
        assertEquals("un % del grupo", trae("A30", HoraFelizDePrueba.AGREGADO), pon.para(producto, "A"))
        assertEquals("pesos del grupo", trae("C12", HoraFelizDePrueba.AGREGADO), pon.para(producto, "C"))
        assertEquals("sin cliente", trae("HF", HoraFelizDePrueba.AGREGADO), pon.para(producto, null))
        assertEquals("al repetir", "A30" to "HF", pon.para(cafe(), "A")?.id to pon.para(cafe(), null)?.id)
    }

    // MARK: - Lo guardado

    @Test
    fun `lo guardado por la version anterior se lee como general, y sin nada nuevo se guarda igual que entonces`() {
        val deLaAnterior = """{"id":"renglon","type":{"type":"com.avoqado.pos.pos.data.model.CartItemType.ProductItem","productId":"cafe"},"name":"Café",""" +
            """"unitPrice":5000,"categoryId":"bebidas","automatico":{"id":"G10","nombre":"Todos los días","porcentaje":10.0,"firma":"firma-G10","agregadoEn":"$alSalir"}}"""
        val renglon = cafe(trae("G10"), agregadoEn = null)
        assertEquals(renglon, Json.decodeFromString<CartItem>(deLaAnterior))
        assertEquals(deLaAnterior, Json.encodeToString(renglon))
        assertSame("cuenta como general", renglon, pon.alCambiarDeCliente(renglon, null))

        val conTodo = cafe(trae("A30")).copy(automaticosQuitados = setOf("G10"))
        assertEquals(conTodo, Json.decodeFromString<CartItem>(Json.encodeToString(conTodo)))
        assertTrue("grupoId" in Json.encodeToString(conTodo))
        assertFalse("grupoId" in Json.encodeToString(renglon))
    }
}

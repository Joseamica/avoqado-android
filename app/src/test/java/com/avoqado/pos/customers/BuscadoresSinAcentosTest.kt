package com.avoqado.pos.customers

import com.avoqado.pos.inventory.data.model.StockItem
import com.avoqado.pos.inventory.data.model.StockSortOption
import com.avoqado.pos.inventory.presentation.filtrarYOrdenar
import com.avoqado.pos.inventory.presentation.sugerenciasDelConteo
import com.avoqado.pos.pos.data.model.Promotion
import com.avoqado.pos.pos.data.model.PromotionGroup
import com.avoqado.pos.pos.data.model.PromotionOption
import com.avoqado.pos.pos.presentation.promotions.filtradasPor
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** hz:f240839f:D10: los buscadores que filtran en el aparato encuentran lo mismo con «cafe», «CAFE» y «café»; los códigos, como siempre. */
class BuscadoresSinAcentosTest {
    private val formas = listOf("cafe", "CAFE", "café")
    private val cafe = StockItem(id = "1", name = "Café Americano", sku = "AME-01", gtin = "7501")
    private val piña = StockItem(id = "2", name = "PIÑA miel", sku = "PIÑ-02")
    private val existencias = listOf(piña, cafe)

    @Test fun `Promociones busca sin acentos en el nombre, la descripcion y sus productos`() {
        val promociones = listOf(
            Promotion(id = "nombre", name = "Café y pan"),
            Promotion(id = "descripcion", name = "Combo 1", description = "Con café de olla"),
            Promotion(id = "producto", name = "Combo 2", groups = listOf(PromotionGroup("g", "Bebida", listOf(PromotionOption("o", "p", productName = "Café"))))),
            Promotion(id = "otra", name = "2x1 en té"),
        )
        for (texto in formas) assertEquals(texto, listOf("nombre", "descripcion", "producto"), promociones.filtradasPor(texto).map { it.id })
        assertEquals(listOf("otra"), promociones.filtradasPor(" te ").map { it.id })
    }

    @Test fun `las sugerencias del conteo buscan sin acentos y el sku como siempre`() {
        fun ids(texto: String) = sugerenciasDelConteo(existencias, listOf(StockItem(id = "3", name = "Café en grano")), emptySet(), texto).map { it.id }
        for (texto in formas) assertEquals(texto, listOf("1", "3"), ids(texto))
        assertEquals(listOf("2"), ids("pina"))
        assertEquals(listOf("1"), ids("ame-0"))
        assertEquals("un codigo no pierde su Ñ", emptyList<String>(), ids("pin-"))
    }

    /** Codex r1 #1 y #4: sólo salen diez, y dos letras que se ven iguales no son la misma. */
    @Test fun `un codigo tal cual no se queda fuera detras de diez nombres, y la micra se encuentra con cualquiera de sus dos letras`() {
        val cafes = (1..10).map { StockItem(id = "c$it", name = "Café $it") }
        val insumo = StockItem(id = "i", name = "Grano tostado", sku = "CAFE")
        assertEquals("i", sugerenciasDelConteo(cafes, listOf(insumo), emptySet(), "cafe").first().id)
        val filtro = StockItem(id = "f", name = "Filtro 5 \u00B5m")
        assertEquals(listOf("f"), listOf(filtro).filtrarYOrdenar("5 \u03BCm", StockSortOption.NAME_ASC).map { it.id })
        assertEquals("«½ kg» no es «2 kg»", emptyList<StockItem>(), listOf(StockItem(id = "m", name = "Azúcar ½ kg")).filtrarYOrdenar("2 kg", StockSortOption.NAME_ASC))
    }

    @Test fun `Existencias busca sin acentos y los codigos como siempre`() {
        fun ids(texto: String) = existencias.filtrarYOrdenar(texto, StockSortOption.NAME_ASC).map { it.id }
        for (texto in formas) assertEquals(texto, listOf("1"), ids(texto))
        assertEquals(listOf("1"), ids("750"))
        assertEquals(listOf("2"), ids("piñ-0"))
        assertEquals("un codigo no pierde su Ñ", emptyList<String>(), ids("pin-"))
    }

    /** Un buscador nuevo que compare un nombre con sus acentos truena aquí: se busca con `sinAcentos` de los dos lados. */
    @Test fun `ningun buscador compara nombres con sus acentos`() {
        val nombre = Regex("""(?i)(name|nombre|description|descripcion|statusDisplay)\??\.(lowercase\(\)\??\.contains\(|contains\([^)]*ignoreCase)""")
        val conAcentos = File("src/main/java").walkTopDown().filter { it.extension == "kt" }
            .flatMap { f -> f.readLines().filter { nombre.containsMatchIn(it) }.map { "${f.name}: ${it.trim()}" } }.toList()
        assertEquals(emptyList<String>(), conAcentos)
    }
}

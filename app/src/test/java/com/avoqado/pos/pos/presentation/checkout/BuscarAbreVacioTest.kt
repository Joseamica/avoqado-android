package com.avoqado.pos.pos.presentation.checkout

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * hz:310453f8:D1: «Buscar» de Cobrar abría con lo que se buscó antes (F3 → «hk» → elegir o Esc → F3 → seguía «hk») y había que borrarlo.
 * Mesas no cambia: en tableta el texto se conserva a propósito (hz:cc708532:D3), por eso la limpieza no va en el buscador compartido.
 */
class BuscarAbreVacioTest {
    private fun fuente(ruta: String) = "src/main/java/com/avoqado/pos/$ruta".let { r ->
        listOf(File(r), File("app/$r")).first { it.exists() }.readText()
    }

    private fun String.veces(trozo: String) = split(trozo).size - 1

    private val cobrar = fuente("pos/presentation/checkout/CheckoutScreen.kt")

    @Test fun `Cobrar solo abre el buscador por el camino que lo vacia`() {
        assertEquals(1, cobrar.veces("val abrirBuscador = { cartViewModel.updateSearchQuery(\"\"); showSearch = true }"))
        assertEquals("ningún otro lugar lo abre sin vaciarlo", 1, cobrar.veces("showSearch = true"))
        assertEquals("ni con otra forma de prenderlo", cobrar.veces("showSearch = false") + 1, cobrar.veces("showSearch = "))
        // Con `rememberSaveable` reaparecería abierto, con el texto viejo, al volver de otra pestaña (auditoría r1).
        assertEquals(1, cobrar.veces("var showSearch by remember { mutableStateOf(false) }"))
    }

    @Test fun `F3 abre el buscador vacio y respeta la pausa de Pagar despues`() {
        val f3 = cobrar.substringAfter("AtajoDeTeclado(Key.F3, activo = !showPaymentFlow && !showSearch").substringBefore("AtajoDeTeclado(")
        assertEquals(1, f3.veces("if (!cartViewModel.detenerPorPagarDespues()) { showIPhoneCart = false; abrirBuscador() }"))
    }

    @Test fun `la barra de tableta y la de telefono abren el buscador vacio`() {
        val (tableta, telefono) = cobrar.substringAfter("    if (isTablet) {\n        // iPad-style").split("// iPhone-style: full-screen with bottom cart bar")
        assertEquals("tableta y PC", 1, tableta.veces("onSearchTap = abrirBuscador,"))
        assertEquals("teléfono", 1, telefono.veces("onSearchTap = abrirBuscador,"))
    }

    @Test fun `Mesas y el buscador compartido siguen conservando el texto al abrir`() {
        val mesas = fuente("tables/presentation/TableOrderScreen.kt")
        assertEquals("la barra de la tableta", 1, mesas.veces("TableSearchBar(onSearchTap = { showSearch = true })"))
        assertEquals("la lupa del teléfono", 1, mesas.veces("onBuscar = { showSearch = true }"))
        assertEquals("ningún otro lugar lo abre", 2, mesas.veces("showSearch = true"))
        // Sólo la flecha «←» y «Crear producto» lo vacían desde el buscador compartido.
        assertEquals(2, fuente("pos/presentation/search/SearchOverlayView.kt").veces("updateSearchQuery(\"\")"))
    }
}

package com.avoqado.pos.kiosk

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Lo que salió en la D3 real (F1 del kiosco con código, 29-nov) y no ve el compilador: una lista o un panel que se pasan de
 * alto no fallan, sólo recortan o esconden. Aquí no hay `createComposeRule`, así que se lee la fuente (como RebajaFijaTest).
 */
class KioskPantallaEnLaD3Test {

    private val pantalla: String = listOf(
        File("src/main/java/com/avoqado/pos/kiosk/presentation/KioskScreen.kt"),
        File("app/src/main/java/com/avoqado/pos/kiosk/presentation/KioskScreen.kt"),
    ).first { it.exists() }.readText()

    private val tienda: String = listOf(
        File("src/main/java/com/avoqado/pos/kiosk/presentation/KioskSelfServiceScreens.kt"),
        File("app/src/main/java/com/avoqado/pos/kiosk/presentation/KioskSelfServiceScreens.kt"),
    ).first { it.exists() }.readText()

    /** hz:5e806e4b:D1 (29-nov): con «El paquete cambió» la lista volvía arriba y el precio nuevo del elegido quedaba abajo. */
    @Test
    fun `con el paquete cambiado el elegido se trae a la vista`() {
        assertTrue("el elegido no se marca para verse", "alaVista = content.changed && elegido" in tienda)
        assertTrue("la tarjeta no se trae a la vista", ".bringIntoViewRequester(aLaVista)" in tienda)
    }

    @Test
    fun `con el panel abierto la lista va a una columna y la cama no saca el nombre`() {
        assertTrue("dos columnas con el panel abierto", "val columnas = if (ancha && panel == null) 2 else 1" in pantalla)
        assertTrue("la cama sin tope", "modifier = Modifier.widthIn(max = 160.dp)" in pantalla)
    }

    @Test
    fun `un nombre nuevo que va antes no se esconde arriba y se ve que hay mas`() {
        assertTrue("la lista no vuelve arriba al cambiar", "listState.requestScrollToItem(0)" in pantalla)
        assertTrue("la lista no usa el estado que vuelve arriba", "state = listState," in pantalla)
        assertTrue("sin pista de que hay más nombres", "Desliza para ver más nombres" in pantalla)
        assertTrue("la pista volvió a ir encima de un nombre", "animateScrollBy" !in pantalla)
        assertTrue("la pausa no se mide al apoyar el dedo", "onTap = { if (apoyoEn[0] - movidaEn[0] >= QUIETO_MS) onTap(p) }" in pantalla)
        assertTrue("el apoyo se queda con el toque", "awaitPointerEvent(PointerEventPass.Initial)" in pantalla)
    }

    @Test
    fun `el aviso va encima de la lista sin apartar una franja y el pie lleva el logo`() {
        assertTrue("el aviso volvió a apartar su franja", "Notice(notice, onNoticeOk, Modifier.align(Alignment.BottomCenter))" in pantalla)
        assertTrue("franja fija del aviso", "NOTICE_HEIGHT" !in pantalla)
        assertTrue("«Powered by» sin logo", "R.drawable.avoqado_logo_inline_black" in pantalla)
    }

    @Test
    fun `el panel compacto cabe sin deslizar`() {
        assertTrue("teclas de 72 dp en 601 dp de alto", "keyHeight = if (compact) 60.dp else null" in pantalla)
    }
}

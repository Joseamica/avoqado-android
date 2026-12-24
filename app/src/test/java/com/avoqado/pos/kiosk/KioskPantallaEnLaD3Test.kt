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

    @Test
    fun `en la cara chica todo se encoge y la tienda deja ver varios paquetes`() {
        // hz:5e806e4b:D3 — en la cara chica (962×601 dp) la tienda dejaba ver paquete y medio (founder, 30-nov).
        assertTrue("el corte de apretado no llega a las pantallas", "CompositionLocalProvider(LocalKioskApretado provides (maxHeight < 640.dp))" in pantalla)
        assertTrue("los botones no se encogen", ".height(if (apretado) 60.dp else 88.dp)" in pantalla)
        assertTrue("el título no se encoge", "fontSize = if (LocalKioskApretado.current) 26.sp else KTitle" in pantalla)
        assertTrue("comprar y cancelar siguen apilados en la cara chica", "GhostAction(\"Cancelar\", modifier = Modifier.weight(1f), onClick = onBack)" in tienda)
        assertTrue("las tarjetas de paquete no se encogen", "listOfNotNull(vigenciaTexto(pack.validityDays, pack.startsOnFirstClass == true, pack.productTypes), pack.detail).joinToString(\" · \")" in tienda)
        // Founder (1-dic): en la cuadrícula proporcionada el detalle cabe en 2 renglones (el elegido, completo); que todo quepa sin
        // desplazarse lo mide PaquetesDelKioscoEnLaEscenaTest en las caras de la D3 y en 1920×1080.
        assertTrue("el detalle largo se lleva la altura", "maxLines = if (selected) Int.MAX_VALUE else 2," in tienda)
        assertTrue("en la cara grande se corta el nombre del paquete", "maxLines = if (apretado) 2 else Int.MAX_VALUE" in pantalla)
        assertTrue("el precio pierde los centavos", "(cents % 100).toString().padStart(2, '0')" in tienda)
    }

    @Test
    fun `Coach va en la esquina solo en bienvenida y lista, y su panel se encoge en la cara chica`() {
        assertTrue("Coach fuera de bienvenida y lista", "c is KioskContent.Welcome || (c is KioskContent.Roster && c.openPanelId == null)" in pantalla)
        assertTrue("Coach no va arriba a la derecha", "CoachCorner(onClick = coach, modifier = Modifier.align(Alignment.TopEnd))" in pantalla)
        assertTrue("sin la instrucción del PIN", "Escribe tu PIN para registrar tu entrada o tu salida" in tienda)
        assertTrue("el PIN se pinta con cifras", "\"●\".repeat(content.pin.length)" in tienda)
        assertTrue("el teclado del Coach no se encoge", "keyHeight = if (apretado) 60.dp else null" in tienda)
        // Visto en la D3 (30-nov): el título de dos renglones se encimaba con el alto de renglón del tema.
        assertTrue("el título grande no trae su alto de renglón", "lineHeight = tam * 1.2f" in pantalla)
    }

    @Test
    fun `la compra confirmada no promete papel ni ensena nombre`() {
        assertTrue("«Ticket impreso» promete lo que no sabemos", "Ticket impreso" !in tienda && "Recibo impreso" !in tienda)
        assertTrue("sin «Compra confirmada»", "Big(\"Compra confirmada\")" in tienda)
        assertTrue("Imprimir sin integrada", "onPrint?.takeIf { content.canPrint && compra != null }" in tienda)
        assertTrue("la compra vuelve a enseñar un nombre", "customerName" !in tienda.substringAfter("internal fun Purchased(").substringBefore("// MARK: - 7. Coach"))
    }

    /** Founder, 1-dic: «Bienvenida» enseña el logo del negocio si lo tiene; sin logo o si no baja, el nombre de siempre. */
    @Test
    fun `la bienvenida pinta el logo del negocio con el mismo logo de la pantalla del cliente y sin red nueva`() {
        assertTrue("el kiosco no recibe la liga del logo", "logoUrl: String? = null" in pantalla)
        assertTrue("la bienvenida no pinta el logo", "LogoDeBienvenida(logoUrl, venueName, reintentoDelLogoMs)" in pantalla)
        assertTrue("el logo no pasa por Coil como el letrero", "coil.compose.AsyncImage(" in pantalla)
        assertTrue("sin logo cargado no debe quedar hueco", "if (cargado)" in pantalla && "onError = { fallo = true }" in pantalla)
        assertTrue("el logo que falló no se reintenta", "delay(reintentoMs)" in pantalla && "intento++" in pantalla)
        assertTrue("alto del logo fuera de 96-120 dp", "heightIn(max = 112.dp)" in pantalla)
        val activity = File("src/main/java/com/avoqado/pos/customerdisplay/CustomerDisplayActivity.kt").takeIf { it.exists() }
            ?: File("app/src/main/java/com/avoqado/pos/customerdisplay/CustomerDisplayActivity.kt")
        assertTrue("la ventana del kiosco no le pasa el logo", "logoUrl = logoUrl" in activity.readText())
    }

    /** El teléfono de quien compró va sólo al papel y el correo ya no viaja: ninguna pantalla del kiosco los pinta. */
    @Test
    fun `ninguna pantalla del kiosco pinta el telefono ni el correo de la compra`() {
        listOf(pantalla, tienda).forEach {
            assertTrue("una pantalla lee el teléfono de la compra", ".phone" !in it && "purchase?.phone" !in it)
            assertTrue("una pantalla lee el correo de la compra", ".email" !in it && "purchase?.email" !in it)
        }
    }
}

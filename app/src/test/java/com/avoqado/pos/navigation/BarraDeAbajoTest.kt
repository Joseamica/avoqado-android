package com.avoqado.pos.navigation

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** El reloj y las iniciales ocupan 108 dp a la izquierda; las pestañas nunca se les enciman ni se cortan. */
class BarraDeAbajoTest {
    private fun forma(ancho: Int, pestanas: Int) = formaDeLaBarra(ancho.dp, izquierda = 108.dp, pestanas = pestanas.dp)

    @Test fun `en una tableta grande van al centro de toda la barra`() =
        assertEquals(FormaDeLaBarra.AL_CENTRO, forma(1256, 503))

    @Test fun `si al centro se encimarian con el reloj se recorren pero siguen en fila`() =
        assertEquals(FormaDeLaBarra.JUNTO_AL_RELOJ, forma(700, 560))

    @Test fun `siete pestanas en una tableta de 600 van con el nombre abajo`() =
        assertEquals(FormaDeLaBarra.ANGOSTA, forma(576, 607))

    @Test fun `en el limite exacto todavia cabe`() {
        assertEquals(FormaDeLaBarra.AL_CENTRO, forma(716, 500))
        assertEquals(FormaDeLaBarra.JUNTO_AL_RELOJ, forma(715, 500))
        assertEquals(FormaDeLaBarra.JUNTO_AL_RELOJ, forma(608, 500))
        assertEquals(FormaDeLaBarra.ANGOSTA, forma(607, 500))
    }

    // Las conexiones que ninguna pieza suelta puede probar: se cuidan leyendo el archivo, como en `ExchangeLayoutGuardTest`.
    private fun fuente(ruta: String): String {
        val desde = "app/src/main/java/com/avoqado/pos/$ruta"
        return generateSequence(File(System.getProperty("user.dir")!!).absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, desde), File(it, desde.removePrefix("app/"))) }
            .first { it.isFile }.readText()
    }

    @Test
    fun `la barra cambia de usuario con el mismo freno y el mismo aviso que Mas`() {
        val hoja = fuente("navigation/AvoqadoNavGraph.kt").substringAfter("if (showSwitchUser) {").substringBefore("\n    }")
        assertTrue(hoja.contains("motivoParaNoCambiar = motivoParaNoCambiarUsuario"))
        assertTrue(hoja.contains("onEntro = onTabsShouldRefresh"))
    }

    @Test
    fun `Alertas y las iniciales se ponen al dia cada vez que alguien entra`() {
        assertTrue(fuente("notifications/presentation/NotificationsScreen.kt").contains("LaunchedEffect(sesion) { viewModel.refresh() }"))
        assertTrue(fuente("navigation/AvoqadoNavGraph.kt").contains("inicialesDeLaSesion = remember(sesionDeLaBarra)"))
    }
}

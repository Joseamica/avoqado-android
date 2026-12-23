package com.avoqado.escritorio

import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * El aviso global «No se pudo guardar» habla de cobros, caja y cierres: no es para las huellas. El archivo `avoqado_dactilar`
 * (la lista de huellas y su cajita de PINs) avisa en su propia página, «Lector de huellas» (hz:45c542ef:D1).
 */
class FallasDeGuardadoTest {
    private val carpeta: Path = Files.createTempDirectory("Avoqado POS fallas ñ")

    @BeforeTest @AfterTest fun limpiar() = FallasDeGuardado.entendido()

    private fun abrirQueFalla(nombre: String) = PreferenciasEnArchivo(
        carpeta.resolve("shared_prefs/$nombre.json"),
        null,
        { ruta, _ -> throw AccessDeniedException(ruta.toString()) },
        { },   // sin esperar de verdad entre reintentos
    )

    @Test fun `una falla de avoqado_dactilar no abre el aviso global`() {
        FallasDeGuardado.reportar("avoqado_dactilar")

        assertEquals(emptyList(), FallasDeGuardado.fallas.value)
    }

    @Test fun `una de otro archivo si`() {
        FallasDeGuardado.reportar("avoqado_secure_prefs")

        assertEquals(listOf("avoqado_secure_prefs"), FallasDeGuardado.fallas.value.map { it.archivo })
    }

    @Test fun `las huellas no tapan ni mezclan el aviso de un archivo que si lo abre`() {
        FallasDeGuardado.reportar("avoqado_secure_prefs")
        FallasDeGuardado.reportar("avoqado_dactilar")
        FallasDeGuardado.guardoBien("avoqado_dactilar")

        val falla = FallasDeGuardado.fallas.value.single()
        assertEquals("avoqado_secure_prefs", falla.archivo)
        assertFalse(falla.despuesSiGuardo)
    }

    @Test fun `un guardado que falla en avoqado_dactilar devuelve false y no avisa, pero en otro archivo si avisa`() {
        assertFalse(abrirQueFalla("avoqado_dactilar").edit().putString("lista:v1", "x").commit())
        assertEquals(emptyList(), FallasDeGuardado.fallas.value)

        assertFalse(abrirQueFalla("avoqado_secure_prefs").edit().putString("a", "1").commit())
        assertTrue(FallasDeGuardado.fallas.value.single().archivo == "avoqado_secure_prefs")
    }
}

package com.avoqado.pos.escritorio

import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.pos.dactilar.AlmacenDactilar
import com.avoqado.pos.dactilar.AlmacenDactilarCifrado
import com.avoqado.pos.dactilar.CajitaDePines
import com.avoqado.pos.dactilar.HuellaDeLaSucursal
import com.avoqado.pos.dactilar.HuellasDeLaSucursal
import com.avoqado.pos.dactilar.ParametrosDactilares
import com.avoqado.pos.dactilar.QuienEntro
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * La lista de huellas y la cajita de PINs (hz:45c542ef:D1) en el inyector REAL de escritorio: sobre el almacén cifrado, en su
 * propio archivo `avoqado_dactilar` (en Windows, `.cifrado` con DPAPI; fuera de Windows las preferencias normales), y siguen ahí
 * cuando la app se cierra y se vuelve a abrir.
 */
class AlmacenDactilarEnElInyectorTest {
    @Test
    fun `el inyector de escritorio arma la lista y la cajita sobre el almacen y sobreviven a cerrar la app`() {
        val carpeta = Files.createTempDirectory("Avoqado POS huellas ñ")
        try {
            val inyector = Inyector.crear(ActividadDeEscritorio(carpeta))
            val almacen = inyector.getInstance(AlmacenDactilar::class.java)
            assertIs<AlmacenDactilarCifrado>(almacen)
            assertSame(almacen, inyector.getInstance(AlmacenDactilar::class.java), "es @Singleton")
            // Lo que habla con el SERVIDOR (activar, repartir, registrar, quitar) se arma con el inyector real, una sola vez.
            val sincronizador = inyector.getInstance(com.avoqado.pos.dactilar.SincronizadorDeHuellas::class.java)
            assertSame(sincronizador, inyector.getInstance(com.avoqado.pos.dactilar.SincronizadorDeHuellas::class.java))
            assertSame(sincronizador.caja, inyector.getInstance(com.avoqado.pos.dactilar.DactilarRepository::class.java).caja)
            val huella = HuellaDeLaSucursal(
                "sv-1", "st-1", "Cajera de prueba", "CASHIER", "rev-1", ParametrosDactilares.FORMATO,
                listOf(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))),
            )

            assertTrue(inyector.getInstance(HuellasDeLaSucursal::class.java).reemplazar("v1", 1, listOf(huella), 1, almacen.epoca()))
            inyector.getInstance(CajitaDePines::class.java).guardarSiEsSuyo("v1", huella, "1234", QuienEntro.Staff("st-1"), almacen.epoca())

            val archivos = Files.list(carpeta.resolve("shared_prefs")).use { lista -> lista.map { it.fileName.toString() }.toList() }
            assertTrue(archivos.any { it.startsWith("avoqado_dactilar.") }, "su propio archivo, no el de la sesión: $archivos")

            val alAbrirOtraVez = Inyector.crear(ActividadDeEscritorio(carpeta))
            assertEquals(1, alAbrirOtraVez.getInstance(HuellasDeLaSucursal::class.java).version("v1"))
            assertEquals("1234", alAbrirOtraVez.getInstance(CajitaDePines::class.java).pinDe("v1", "sv-1", "rev-1"))
            assertNull(alAbrirOtraVez.getInstance(CajitaDePines::class.java).pinDe("v1", "sv-1", "rev-otra"))
        } finally {
            carpeta.toFile().deleteRecursively()
        }
    }
}

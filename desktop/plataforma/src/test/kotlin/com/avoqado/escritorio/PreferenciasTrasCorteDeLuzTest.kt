package com.avoqado.escritorio

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * hz:f04f51bf:D6: lo que `commit()` dice que guardó ya está en el disco, también el cambio de nombre. [disco] es lo que sobrevive a un corte de
 * luz: la carpeta como estaba la última vez que se mandó. ANDROID tiene la suya, con el mismo nombre, en `app/`.
 */
class PreferenciasTrasCorteDeLuzTest {
    private val raiz: Path = Files.createTempDirectory("Avoqado POS corte ñ")
    private val archivo = raiz.resolve("shared_prefs/avoqado_secure_prefs.json")
    private val disco = raiz.resolve("disco")
    private var veces = 0
    private val prefs = PreferenciasEnArchivo(archivo, null, ::escribirAtomico, {}) { veces++; llegaAlDisco() }

    @AfterTest fun limpiar() { raiz.toFile().deleteRecursively() }

    private fun llegaAlDisco() { disco.toFile().deleteRecursively(); archivo.parent.toFile().copyRecursively(disco.toFile()) }
    private fun trasElCorte() = PreferenciasEnArchivo(disco.resolve(archivo.fileName))

    @Test fun `el retiro que se guardo sigue ahi`() {
        assertTrue(prefs.edit().putString("cola", "[apertura]").commit()); llegaAlDisco()
        assertTrue(prefs.edit().putString("cola", "[apertura,retiro]").commit())
        assertEquals("[apertura,retiro]", trasElCorte().getString("cola", null))
    }

    @Test fun `lo que no espera al disco sigue sin esperar`() {
        prefs.edit().putString("color", "azul").apply()
        assertEquals("azul", PreferenciasEnArchivo(archivo).getString("color", null))
        assertEquals(0, veces)
    }

    @Test fun `en este sistema se manda sin tronar, y sin carpeta tampoco truena`() {
        val (_, bitacora) = bitacoraDe { assertTrue(PreferenciasEnArchivo(archivo).edit().putString("a", "1").commit()) }
        assertEquals("", bitacora)
        nombreAlDisco(raiz.resolve("no/existe.json"))
        assertEquals("1", PreferenciasEnArchivo(archivo).getString("a", null))
    }
}

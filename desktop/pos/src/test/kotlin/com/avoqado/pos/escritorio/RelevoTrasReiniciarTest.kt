package com.avoqado.pos.escritorio

import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.escritorio.FallasDeGuardado
import com.avoqado.pos.core.data.local.SecureStorage
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * hz:5e806e4b:D7 (Codex código r1 #2), con el SecureStorage real sobre el disco de escritorio (el mismo de ANDROID):
 *
 * **CAJERA B** teclea su PIN → el SERVIDOR cierra a la **CAJERA A** → una consulta de A recibe el 401 «fue un relevo» (la tablet no
 * cierra: el relevo sigue en camino) → ⚠️ la app muere antes de instalar a B → al volver a abrir, la sesión guardada sigue siendo la
 * de A. Sin la marca en disco, A podía abrir el candado con su PIN local y seguir operando aunque el SERVIDOR ya la había sacado.
 */
class RelevoTrasReiniciarTest {
    private val carpeta = Files.createTempDirectory("relevo-tras-reiniciar")

    // El disco sin permiso deja un aviso GLOBAL de «no se pudo guardar» que ensucia a las pruebas que corren después.
    @BeforeTest @AfterTest fun limpiarAviso() = FallasDeGuardado.entendido()

    @AfterTest fun limpiar() { carpeta.toFile().deleteRecursively() }

    private fun abrir() = SecureStorage(ContextoDeEscritorio(carpeta))

    private fun token(sid: String) =
        "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString("""{"sid":"$sid"}""".toByteArray()) + ".firma"

    private fun conSesion(sid: String, staff: String) = abrir().apply {
        userId = staff
        venueId = "v1"
        updateTokens(accessToken = token(sid), refreshToken = "r-$sid")
    }

    @Test fun `la app muere tras el rechazo por relevo y antes de instalar a B - al arrancar se cierra la sesion de A`() {
        val antes = conSesion("ses-a", "staff-a")
        antes.empezarRelevo()
        assertTrue(antes.anotarRechazoPorRelevo(antes.generacion))
        // (la app muere aquí: ni instala a B ni corre el `finally` de `terminarRelevo`)

        val despues = abrir()
        assertFalse(despues.isLoggedIn, "la sesión que el SERVIDOR ya cerró no se restaura")
        assertFalse(abrir().isLoggedIn, "y la marca no se queda: el siguiente arranque tampoco la restaura")
    }

    @Test fun `si B alcanzo a instalarse la marca de A no cierra a B al arrancar`() {
        val antes = conSesion("ses-a", "staff-a")
        antes.empezarRelevo()
        antes.anotarRechazoPorRelevo(antes.generacion)
        antes.updateTokens(accessToken = token("ses-b"), refreshToken = "r-ses-b")
        antes.userId = "staff-b"
        // (la app muere antes del `finally`)

        val despues = abrir()
        assertTrue(despues.isLoggedIn)
        assertEquals("staff-b", despues.userId)
    }

    @Test fun `sin rechazo por relevo (PIN incorrecto) reiniciar no saca a nadie`() {
        val antes = conSesion("ses-a", "staff-a")
        antes.empezarRelevo()
        // (la app muere a media petición del PIN; el SERVIDOR no cerró nada)

        assertTrue(abrir().isLoggedIn)
    }

    @Test fun `si el cierre al arrancar no llega al disco la marca se queda y el siguiente arranque cierra`() {
        // Codex código r2 #1: en WINDOWS, una escritura que falla deja la memoria como estaba. Antes, el borrado de la marca sí
        // llegaba al disco y la sesión de A se quedaba guardada para siempre.
        val antes = conSesion("ses-a", "staff-a")
        antes.empezarRelevo()
        antes.anotarRechazoPorRelevo(antes.generacion)

        val prefs = carpeta.resolve("shared_prefs")
        val originales = Files.getPosixFilePermissions(prefs)
        try {
            Files.setPosixFilePermissions(prefs, PosixFilePermissions.fromString("r-x------"))
            if (Files.isWritable(prefs)) return   // corre como root: no hay carpeta sin permiso
            // El cierre no llega al disco; hz:4e87da3e:D3: aun así, ESTA corrida no entra como A.
            assertFalse(abrir().isLoggedIn, "con el disco fallando, esta corrida tampoco entra como quien el SERVIDOR ya cerró")
        } finally { Files.setPosixFilePermissions(prefs, originales) }

        assertFalse(abrir().isLoggedIn, "la marca se quedó: el siguiente arranque sí cierra a A")
    }

    @Test fun `el relevo termina sin instalar - se cierra y al arrancar no queda nada`() {
        val antes = conSesion("ses-a", "staff-a")
        antes.empezarRelevo()
        antes.anotarRechazoPorRelevo(antes.generacion)

        assertTrue(antes.terminarRelevo(), "terminar sin instalar a nadie cierra, como hoy")
        assertFalse(abrir().isLoggedIn)
    }
}

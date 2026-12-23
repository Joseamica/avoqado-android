package com.avoqado.pos.transactions

import com.avoqado.escritorio.ContextoDeEscritorio
import com.avoqado.pos.cashdrawer.domain.AccesoAlRetiro
import com.avoqado.pos.cashdrawer.domain.accesoAlRetiro
import com.avoqado.pos.cashdrawer.domain.puedeRetirar
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import com.avoqado.pos.core.util.VenueTimeZone
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** El SecureStorage REAL sobre disco: la lista vigente de permisos (retiro con gerente, r3 #4) y su marca. */
class ListaDePermisosVigenteTest {
    private fun conStorage(bloque: (SecureStorage) -> Unit) {
        val folder = Files.createTempDirectory("lista-vigente")
        try { bloque(SecureStorage(ContextoDeEscritorio(folder))) } finally { folder.toFile().deleteRecursively() }
    }

    private fun SecureStorage.entrar(venue: String = "venue-a", permisos: List<String> = listOf("viejo"), vigentes: Boolean = false) = saveLogin(
        userId = "u1", email = "a@b.c", firstName = "A", lastName = "B", venueId = venue, venueName = "V", venueSlug = null,
        role = "MANAGER", accessToken = "t", refreshToken = "r", venuePermissions = permisos, permisosVigentes = vigentes,
    )

    /** Cómo llega al retiro quien está en la sesión, con lo que quedó guardado (lo mismo que lee la pantalla de Caja). */
    private fun SecureStorage.comoRetira(enLinea: Boolean) = accesoAlRetiro(
        puedeRetirar(listaDePermisosVigente, "cash-drawer:pay-out" in venuePermissions, userRole),
        pinDeGerenteActivo = true,
        enLinea = enLinea,
    )

    /** H3 (A): la lista que el SERVIDOR marcó vigente manda desde el login, también sin red después: el gerente sin el permiso no retira directo. */
    @Test fun `un login con la lista vigente sin el retiro no deja retirar directo al gerente`() = conStorage { s ->
        s.entrar(permisos = listOf("orders:read"), vigentes = true)
        assertTrue(s.listaDePermisosVigente)
        assertEquals(AccesoAlRetiro.CON_PIN, s.comoRetira(enLinea = true))
        assertEquals(AccesoAlRetiro.SIN_RED, s.comoRetira(enLinea = false))
    }

    @Test fun `un login de un servidor viejo (sin la marca) conserva el respaldo por rol`() = conStorage { s ->
        s.entrar(permisos = listOf("orders:read"))
        assertFalse(s.listaDePermisosVigente)
        assertEquals(AccesoAlRetiro.DIRECTO, s.comoRetira(enLinea = false))
    }

    @Test fun `cambiar de sucursal instala la marca del venue que entra`() = conStorage { s ->
        s.entrar()
        s.switchVenue(StoredVenue(id = "venue-b", name = "B", role = "MANAGER", permissions = listOf("orders:read"), permisosVigentes = true))
        assertTrue(s.listaDePermisosVigente)
        assertEquals(AccesoAlRetiro.SIN_RED, s.comoRetira(enLinea = false))
        s.switchVenue(StoredVenue(id = "venue-c", name = "C", role = "MANAGER", permissions = listOf("orders:read")))
        assertFalse(s.listaDePermisosVigente)
    }

    /** H5: una respuesta que salió en la sucursal A no instala sus permisos después de cambiar de sucursal, ni de vuelta en A (A → B → A). */
    @Test fun `cambiar de sucursal vence el sello de las respuestas en vuelo`() = conStorage { s ->
        s.entrar()
        val selloEnA = s.generacion
        s.switchVenue(StoredVenue(id = "venue-b", name = "B", permissions = listOf("de-b")))
        assertFalse(s.guardarPermisosDeLaSesionSi(selloEnA, "venue-b", listOf("de-a")), "con el sello de A, en B")
        s.switchVenue(StoredVenue(id = "venue-a", name = "A", permissions = listOf("de-a-nueva")))
        assertFalse(s.guardarPermisosDeLaSesionSi(selloEnA, "venue-a", listOf("de-a-vieja")), "de vuelta en A, con el sello viejo")
        assertEquals(listOf("de-a-nueva"), s.venuePermissions)
        assertFalse(s.listaDePermisosVigente)
        assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", listOf("x")), "con el sello vigente sí")
    }

    /** H5: el cambio de sucursal toma el mismo candado que el guardado de permisos: no se cuela entre su comprobación y su escritura. */
    @Test fun `cambiar de sucursal espera al guardado de permisos que ya empezo`() = conStorage { s ->
        s.entrar()
        val termino = CountDownLatch(1)
        lateinit var cambio: Thread
        synchronized(s) { // quien guarda permisos lo tiene tomado
            cambio = thread { s.switchVenue(StoredVenue(id = "venue-b", name = "B")); termino.countDown() }
            assertFalse(termino.await(300, TimeUnit.MILLISECONDS), "cambió de sucursal en medio de un guardado")
        }
        assertTrue(termino.await(5, TimeUnit.SECONDS))
        cambio.join()
        assertEquals("venue-b", s.venueId)
    }

    @Test fun `con el sello y la sucursal correctos guarda la lista y la marca`() = conStorage { s ->
        s.entrar()
        assertFalse(s.listaDePermisosVigente)
        assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", listOf("cash-drawer:pay-out")))
        assertEquals(listOf("cash-drawer:pay-out"), s.venuePermissions)
        assertTrue(s.listaDePermisosVigente)
        assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", emptyList()))
        assertEquals(emptyList<String>(), s.venuePermissions)
        assertTrue(s.listaDePermisosVigente)
    }

    @Test fun `con otro sello no cambia nada`() = conStorage { s ->
        s.entrar()
        assertFalse(s.guardarPermisosDeLaSesionSi(s.generacion - 1, "venue-a", listOf("x")))
        assertEquals(listOf("viejo"), s.venuePermissions)
        assertFalse(s.listaDePermisosVigente)
    }

    @Test fun `con otra sucursal no cambia nada`() = conStorage { s ->
        s.entrar()
        assertFalse(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-b", listOf("x")))
        assertEquals(listOf("viejo"), s.venuePermissions)
        assertFalse(s.listaDePermisosVigente)
    }

    @Test fun `login, cambio de venue y cerrar sesion apagan la marca`() = conStorage { s ->
        fun vigente() { s.entrar(); assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", listOf("x"))); assertTrue(s.listaDePermisosVigente) }
        vigente(); s.entrar(); assertFalse(s.listaDePermisosVigente, "saveLogin (login y cambio de usuario)")
        vigente(); s.switchVenue(StoredVenue(id = "venue-b", name = "B", permissions = listOf("y")))
        assertFalse(s.listaDePermisosVigente, "switchVenue")
        assertEquals(listOf("y"), s.venuePermissions)
        vigente(); s.clearSession(); assertFalse(s.listaDePermisosVigente, "clearSession")
    }

    /** Codex r5 #1: un cambio de sucursal que esperaba turno no se instala si ya no hay nadie adentro, ni tapa el aviso del cierre. */
    @Test fun `un cambio de sucursal que llega tras la salida no abre nada`() = conStorage { s ->
        s.entrar()
        s.clearSession()
        val alSalir = s.generacion
        s.switchVenue(StoredVenue(id = "venue-b", name = "B", permissions = listOf("de-b")))
        assertEquals(null, s.venueId)
        assertEquals(emptyList(), s.venuePermissions)
        assertEquals(alSalir, s.generacion, "el aviso del cierre se descartaría por viejo y la pantalla seguiría abierta")
    }

    /**
     * Codex 4c r2 #2: el DUEÑO le quita «Caja» a la CAJERA en A; ella pasa a B y vuelve a A sin red. Lo que instala el cambio de sucursal
     * sin red es la copia guardada de A: debe traer la lista que llegó después del login, no la del login.
     */
    @Test fun `volver sin red a una sucursal no regresa un permiso ya quitado`() = conStorage { s ->
        val conCaja = listOf("cash-drawer:pos-section", "payments:read", "payments:create")
        s.entrar(venue = "venue-a", permisos = conCaja, vigentes = true)
        s.venuesList = listOf(
            StoredVenue(id = "venue-a", name = "A", role = "CASHIER", permissions = conCaja, permisosVigentes = true, listaConSecciones = true),
            StoredVenue(id = "venue-b", name = "B", role = "CASHIER", permissions = conCaja, permisosVigentes = true, listaConSecciones = true),
        )
        assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", listOf("payments:read", "payments:create")))
        s.switchVenue(s.venuesList.first { it.id == "venue-b" })
        s.switchVenue(s.venuesList.first { it.id == "venue-a" })
        assertEquals(listOf("payments:read", "payments:create"), s.venuePermissions)
        assertTrue(s.listaConSecciones)
        assertTrue(s.listaDePermisosVigente)
        assertEquals(conCaja, s.venuesList.first { it.id == "venue-b" }.permissions, "la copia de la otra sucursal no se toca")
    }

    /**
     * Codex 4c r3 #3: la lista de la sesión y la copia de la sucursal viven en el MISMO archivo y se guardan en un solo `commit` (que en
     * WINDOWS escribe el archivo entero de una vez). Si la PC se apaga a medio refresco, al reabrir sin red las dos son viejas o las dos
     * nuevas: «Caja» no regresa por la sesión que no alcanzó a guardarse.
     */
    @Test fun `refrescar los permisos guarda la sesion y la copia de la sucursal en el mismo archivo`() {
        val folder = Files.createTempDirectory("una-escritura")
        try {
            val conCaja = listOf("cash-drawer:pos-section", "payments:read", "payments:create")
            val s = SecureStorage(ContextoDeEscritorio(folder))
            s.entrar(venue = "venue-a", permisos = conCaja, vigentes = true)
            s.venuesList = listOf(
                StoredVenue(id = "venue-a", name = "A", role = "CASHIER", permissions = conCaja, permisosVigentes = true, listaConSecciones = true),
            )
            assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", listOf("payments:read", "payments:create")))

            val archivos = folder.toFile().walk().filter { it.isFile && it.readText().contains("venuePermissions") }.toList()
            assertEquals(1, archivos.size, "la lista de la sesión está en ${archivos.map { it.name }}")
            assertTrue(archivos.single().readText().contains("venuesList"), "la copia de la sucursal va en otro archivo que la sesión")
            val alReabrir = SecureStorage(ContextoDeEscritorio(folder))
            assertEquals(listOf("payments:read", "payments:create"), alReabrir.venuePermissions)
            assertEquals(listOf("payments:read", "payments:create"), alReabrir.venuesList.single().permissions)
        } finally { folder.toFile().deleteRecursively() }
    }

    /** Una versión anterior guardaba las sucursales en el archivo sin cifrar: al actualizar se siguen leyendo de ahí. */
    @Test fun `las sucursales que guardo una version anterior se siguen leyendo`() {
        val folder = Files.createTempDirectory("sucursales-viejas")
        try {
            val contexto = ContextoDeEscritorio(folder)
            contexto.getSharedPreferences("avoqado_prefs", 0).edit()
                .putString("venuesList", """[{"id":"venue-a","name":"A","permissions":["orders:read"]}]""").commit()
            assertEquals(listOf("venue-a"), SecureStorage(ContextoDeEscritorio(folder)).venuesList.map { it.id })
        } finally { folder.toFile().deleteRecursively() }
    }

    /** Con la carpeta de las preferencias en sólo lectura: el disco de la PC ya no guarda nada (WINDOWS revierte la memoria). */
    private fun sinDisco(bloque: (SecureStorage, () -> Unit) -> Unit) {
        val folder = Files.createTempDirectory("sin-disco")
        try {
            bloque(SecureStorage(ContextoDeEscritorio(folder))) { folder.toFile().walk().forEach { it.setWritable(false) } }
        } finally {
            folder.toFile().walk().forEach { it.setWritable(true) }
            folder.toFile().deleteRecursively()
        }
    }

    /** hz:66afeac5:D6 #1: salir y entrar sin disco no se da por hecho (en memoria seguiría quien salió). */
    @Test fun `si el disco no guarda la entrada, saveLogin no la da por hecha`() = sinDisco { s, quitarDisco ->
        s.entrar(permisos = listOf("de-a"))
        quitarDisco()
        s.clearSession()
        assertFalse(s.entrar(venue = "venue-b", permisos = listOf("de-b")))
    }

    /**
     * hz:b258abec:D1: un cambio de sucursal que el disco no guarda deja la caja COMPLETA en la anterior: su zona horaria, sus permisos y
     * sus peticiones en camino. No cierra la sesión: es válida y, sin disco, nadie podría volver a entrar.
     */
    @Test fun `si el disco no guarda el cambio de sucursal, la caja sigue completa en la anterior`() = sinDisco { s, quitarDisco ->
        s.entrar(permisos = listOf("de-a"), vigentes = true)
        s.venueTimezone = "America/Tijuana"
        val sello = s.generacion
        quitarDisco()

        assertFalse(s.switchVenue(StoredVenue(id = "venue-b", name = "B", role = "OWNER", permissions = listOf("de-b"), timezone = "America/Cancun")))

        assertEquals("venue-a", s.venueId)
        assertEquals("MANAGER", s.userRole)
        assertEquals(listOf("de-a"), s.venuePermissions)
        assertTrue(s.listaDePermisosVigente)
        assertEquals("America/Tijuana", VenueTimeZone.zoneId().id, "la caja sigue en A con la hora de B")
        assertEquals(sello, s.generacion, "no cambió nada: lo que venía en camino para A sigue valiendo")
        assertTrue(s.isLoggedIn)
    }

    /** hz:66afeac5:D6 #2: un permiso quitado que el disco no guarda cierra la sesión: no sigue valiendo en esa PC. */
    @Test fun `si el disco no guarda una lista distinta, la sesion se cierra`() = sinDisco { s, quitarDisco ->
        s.entrar(permisos = listOf("cash-drawer:pay-out"), vigentes = true)
        quitarDisco()
        assertFalse(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", emptyList()))
        assertEquals(null, s.selloYSucursal().second, "la caja sigue abierta con el permiso quitado")
    }

    /** Codex 4c r2 #2: si el disco no guarda la copia de la sucursal, la lista quitada no se queda esperando a volver: se cierra. */
    @Test fun `si el disco no guarda la copia de la sucursal, la sesion se cierra`() = sinDisco { s, quitarDisco ->
        s.entrar(permisos = listOf("cash-drawer:pos-section"), vigentes = true)
        s.venuesList = listOf(StoredVenue(id = "venue-a", name = "A", permissions = listOf("cash-drawer:pos-section"), permisosVigentes = true))
        quitarDisco()
        assertFalse(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", emptyList()))
        assertEquals(null, s.selloYSucursal().second)
    }

    /** Codex r1 #2: la salida que el disco no guarda deja en memoria (WINDOWS) las llaves de quien salió; nadie las usa. */
    @Test fun `si el disco no guarda la salida, no quedan llaves ni sesion abierta`() = sinDisco { s, quitarDisco ->
        s.entrar()
        quitarDisco()
        s.clearSession()
        assertEquals(null, s.selloYAccess().second, "las peticiones salen con la llave de quien salió")
        assertEquals(null, s.refreshToken)
        // Codex r2 #3: con alguien «adentro» y sin llave, un 401 tardío de la cola cerraba otra vez y tiraba la entrada en camino.
        assertEquals(null, s.userId, "sigue el usuario de quien salió")
        // Codex r3 #2: todo lo de la sesión se lee vacío junto, como tras una salida normal. Con sucursal y sin usuario, una entrada de
        // efectivo a medio confirmar quedaba en la cola sin autor.
        assertEquals(null, s.venueId, "sigue la sucursal de quien salió")
        assertEquals(null, s.userRole)
        assertEquals(emptyList(), s.venuePermissions)
        assertFalse(s.isLoggedIn)
        assertFalse(s.entrar(venue = "venue-b"), "entrar sin disco")
        assertFalse(s.isLoggedIn, "tras la entrada que no se guardó")
    }

    /**
     * Codex r4 #1: con el disco fallando la salida tarda segundos en reintentar, y quien lee mientras tanto se queda esperando al mismo
     * archivo. Desde que empieza a cerrarse, lee vacío: un retiro no toma la sucursal de quien sale y luego un autor vacío.
     */
    @Test fun `mientras la salida espera al disco, nadie lee a quien sale`() = sinDisco { s, quitarDisco ->
        s.entrar()
        quitarDisco()
        val salida = thread { s.clearSession() }
        Thread.sleep(300) // la salida ya está reintentando (~1.5 s)
        assertTrue(salida.isAlive, "la salida terminó antes de leer: la prueba no mide nada")
        assertEquals(null, s.venueId)
        assertEquals(null, s.userId)
        salida.join()
        assertEquals(null, s.venueId)
        assertFalse(s.isLoggedIn)
    }

    /** Codex r1 #3: la misma lista SIN la marca de vigente (sesión de un servidor viejo) no es «ya está»: si no se guarda, se cierra. */
    @Test fun `si el disco no guarda la marca de vigente, la sesion se cierra`() = sinDisco { s, quitarDisco ->
        s.entrar(permisos = emptyList(), vigentes = false)
        quitarDisco()
        assertFalse(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", emptyList()))
        assertEquals(null, s.selloYSucursal().second)
    }

    @Test fun `si el disco no guarda la misma lista, la sesion sigue`() = sinDisco { s, quitarDisco ->
        s.entrar(permisos = listOf("orders:read"), vigentes = true)
        quitarDisco()
        assertTrue(s.guardarPermisosDeLaSesionSi(s.generacion, "venue-a", listOf("orders:read")))
        assertEquals("venue-a", s.selloYSucursal().second)
    }

    /** Codex r3 #1: un cambio por PIN cortado entre «Vendiendo» y las llaves deja a Ana adentro (el SERVIDOR no la ha cerrado): vende Ana. */
    @Test fun `el Vendiendo de otra sesion no vale al reabrir`() {
        val folder = Files.createTempDirectory("vendiendo")
        try {
            SecureStorage(ContextoDeEscritorio(folder)).apply {
                entrar()
                venderComoQuienEntra("venue-a", "u1", "Ana")
                venderComoQuienEntra("venue-a", "u2", "Lupita") // se fue la luz antes de `saveLogin` de Lupita
            }
            val alReabrir = SecureStorage(ContextoDeEscritorio(folder))
            assertEquals("u1", alReabrir.userId)
            assertEquals(null, alReabrir.selectedStaffIdForCurrentVenue, "Ana cobraría a nombre de Lupita")
            assertEquals(null, alReabrir.selectedStaffNameForCurrentVenue)
            // Elegir a otro vendedor dentro de la sesión sigue valiendo, también al reabrir.
            alReabrir.saveSelectedStaffForCurrentVenue("u3", "Beto")
            assertEquals("u3", SecureStorage(ContextoDeEscritorio(folder)).selectedStaffIdForCurrentVenue)
        } finally { folder.toFile().deleteRecursively() }
    }

    /** Lo que guardó una versión anterior (sin de quién es) sigue valiendo: actualizar la app no cambia quién vende. */
    @Test fun `el Vendiendo de una version anterior sigue valiendo`() {
        val folder = Files.createTempDirectory("vendiendo-viejo")
        try {
            val contexto = ContextoDeEscritorio(folder)
            SecureStorage(contexto).entrar()
            contexto.getSharedPreferences("avoqado_prefs", 0).edit()
                .putString("selectedStaffId_venue-a", "u3").putString("selectedStaffName_venue-a", "Beto").commit()
            assertEquals("u3", SecureStorage(ContextoDeEscritorio(folder)).selectedStaffIdForCurrentVenue)
        } finally { folder.toFile().deleteRecursively() }
    }

    /** Candado del modo (hz:66afeac5, Codex b4 #1): tras salir no hay sucursal para escribir, aunque el disco no haya podido borrarla. */
    @Test fun `tras salir, selloYSucursal no da sucursal aunque el disco no guarde la salida`() {
        val folder = Files.createTempDirectory("salida-sin-disco")
        try {
            val s = SecureStorage(ContextoDeEscritorio(folder))
            s.entrar()
            assertEquals("venue-a", s.selloYSucursal().second)
            folder.toFile().walk().forEach { it.setWritable(false) } // el disco ya no acepta la salida
            s.clearSession()
            assertEquals(null, s.selloYSucursal().second)
        } finally {
            folder.toFile().walk().forEach { it.setWritable(true) }
            folder.toFile().deleteRecursively()
        }
    }
}

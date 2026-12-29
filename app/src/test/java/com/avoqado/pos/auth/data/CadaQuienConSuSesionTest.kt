package com.avoqado.pos.auth.data

import com.avoqado.pos.bloqueo.SesionDelCandado
import com.avoqado.pos.bloqueo.VerificadorDePin
import com.avoqado.pos.bloqueo.VerificadorDePinTest
import com.avoqado.pos.core.data.network.AuthInterceptor
import com.avoqado.pos.core.data.network.EL_PIN_YA_NO_SIRVE
import com.avoqado.pos.core.data.network.NO_SE_ABRIO_SU_SESION
import com.avoqado.pos.core.data.network.SesionCambiada
import com.avoqado.pos.core.data.network.SesionSinRenovar
import com.avoqado.pos.core.data.network.TokenRefreshAuthenticator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:45c542ef:D4 · La prueba que decide si se puede cambiar de persona sin internet. Ana, Beto y Carla entran una tras otra sin red y cada una
 * conserva SU sesión en la caja hasta que sube lo suyo. Con un SERVIDOR que sabe de quién es cada llave ([Servidor]), el almacén real y la
 * cadena real ([AuthInterceptor] + [TokenRefreshAuthenticator]).
 *
 * Lo que se promete, y [tearDown] revisa en TODAS: lo de una persona nunca llega con la llave de otra (la ruta dice de quién es, `/ana-…`) y
 * ninguna llave de renovación se usa dos veces (el SERVIDOR cerraría la sesión).
 */
class CadaQuienConSuSesionTest : CajaConVariasSesiones() {

    // MARK: - Sin red

    @Test fun `entra Beto sin red - la pantalla es suya y Ana conserva su sesion`() {
        val ana = almacen.generacion
        val deAna = almacen.accessToken
        val beto = entraSinRed("beto")
        assertEquals("staff-beto", almacen.userId)
        assertEquals(listOf("orders:create"), almacen.venuePermissions)
        assertTrue("La caja sigue abierta", almacen.isLoggedIn)
        assertNotEquals("Nunca con la llave de Ana", deAna, almacen.accessToken)
        assertNull(almacen.refreshToken)
        assertEquals("Es un cambio de persona: lo que venía para la pantalla de Ana ya no vale", ana + 1, beto)
        assertEquals("Lo guardado de Ana sigue teniendo con qué salir", ana, almacen.selloDe("staff-ana", siNo = beto))
        assertEquals(beto, almacen.selloDe("staff-beto", siNo = beto))
        assertEquals("De quien no tiene sesión aquí, como hoy: con quien corre la pasada", beto, almacen.selloDe("staff-otra", siNo = beto))
        assertEquals("Lo de Beto sale con lo de Beto aunque la pasada la haya empezado Ana", beto, almacen.selloDe("staff-beto", siNo = ana))
        assertEquals(200, pedir("/ana-cobro", ana))
    }

    /** Cada lista guardada dice si ya trae la casilla del cajón (hz:e255fb63:D1). La de Ana la guardó la app de antes; la de Beto, ésta. */
    @Test fun `la lista de Beto trae la marca del cajon aunque la de Ana no - y si el disco falla la de Ana sigue igual`() {
        almacen.listaConCajon = false
        fallaElDisco = true
        assertFalse(almacen.entrarSinRed(almacen.generacion, persona("beto"), "credencial-beto", null))
        fallaElDisco = false
        assertFalse(almacen.listaConCajon)
        entraSinRed("beto")
        assertTrue(almacen.listaConCajon)
    }

    // MARK: - La que decide

    @Test fun `P1 Ana Beto y Carla - al volver la red cada quien sube lo suyo con su sesion`() {
        val ana = almacen.generacion
        val beto = entraSinRed("beto")
        val carla = entraSinRed("carla")
        servidor.vence("ana") // la caída duró más que su llave

        // La pantalla de Carla abre su sesión y la respuesta se tarda; mientras tanto quieren salir lo de Ana y lo de Beto.
        val abriendo = retener(abrirOtra)
        val deCarla = pedirAparte("/carla-pantalla")
        esperar(abriendo)
        val deAna = pedirAparte("/ana-cobro", ana)
        val deBeto = pedirAparte("/beto-cobro", beto)
        soltar(abrirOtra)
        assertEquals(listOf(200, 200, 200), listOf(deCarla.codigo(), deAna.codigo(), deBeto.codigo()))
        assertEquals(setOf("/carla-pantalla carla", "/ana-cobro ana", "/beto-cobro beto"), servidor.atendidas.toSet())
        assertEquals("Cada sesión se abre una sola vez", listOf("beto", "carla"), servidor.aperturas.sorted())

        // Y nada de eso movió la pantalla.
        assertEquals("staff-carla", almacen.userId)
        assertEquals(carla, almacen.generacion)
        assertTrue(almacen.sesionesGuardadas.map { it.staffId }.containsAll(listOf("staff-ana", "staff-beto")))
    }

    @Test fun `P1 el SERVIDOR se tarda en abrir la de Beto y Carla no la espera para cobrar`() {
        val beto = entraSinRed("beto")
        entraSinRed("carla")
        val abriendo = retener(abrirOtra)
        val deBeto = pedirAparte("/beto-ronda", beto)
        esperar(abriendo)
        val laDeBeto = soloEsaEspera(abrirOtra)
        try {
            assertEquals(200, pedirAparte("/carla-cobro").get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("La de Beto sigue en camino", deBeto.isDone)
        } finally {
            laDeBeto.countDown()
        }
        assertEquals(200, deBeto.codigo())
        assertEquals(listOf("beto", "carla"), servidor.aperturas.sorted())
    }

    @Test fun `P1 la renovacion de Ana se tarda y Carla no la espera para renovar la suya`() {
        val ana = almacen.generacion
        entraSinRed("carla")
        assertEquals(200, pedir("/carla-1"))
        servidor.vence("ana")
        servidor.vence("carla")
        val renovando = retener(renovar)
        val deAna = pedirAparte("/ana-ronda", ana)
        esperar(renovando)
        val laDeAna = soloEsaEspera(renovar)
        try {
            assertEquals(200, pedirAparte("/carla-cobro").get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("La de Ana sigue en camino", deAna.isDone)
        } finally {
            laDeAna.countDown()
        }
        assertEquals(200, deAna.codigo())
    }

    @Test fun `P1 la renovacion de Ana se tarda y la sesion de Beto esta libre - con ella se abre la de Carla`() {
        val ana = almacen.generacion
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        entraSinRed("carla")
        servidor.vence("ana")
        val renovando = retener(renovar)
        val deAna = pedirAparte("/ana-ronda", ana)
        esperar(renovando)
        val laDeAna = soloEsaEspera(renovar)
        try {
            assertEquals(200, pedirAparte("/carla-cobro").get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("La de Ana sigue en camino", deAna.isDone)
        } finally {
            laDeAna.countDown()
        }
        assertEquals(200, deAna.codigo())
    }

    @Test fun `P1 las de Ana y Beto se estan renovando - la de Carla se abre con la primera que termine`() {
        val ana = almacen.generacion
        val beto = entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        entraSinRed("carla")
        servidor.vence("ana")
        servidor.vence("beto")
        fun renueva(ruta: String, sello: Long) = retener(renovar).let { llego ->
            val peticion = pedirAparte(ruta, sello)
            esperar(llego)
            peticion to soloEsaEspera(renovar)
        }
        val (deAna, laDeAna) = renueva("/ana-ronda", ana)
        val (deBeto, laDeBeto) = renueva("/beto-merma", beto)
        try {
            val deCarla = pedirAparte("/carla-cobro")
            Thread.sleep(300) // ya vio que las dos están ocupadas
            assertFalse(deCarla.isDone)
            laDeBeto.countDown()
            assertEquals(200, deCarla.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("La de Ana sigue en camino", deAna.isDone)
        } finally {
            laDeBeto.countDown()
            laDeAna.countDown()
        }
        assertEquals(200, deAna.codigo())
        assertEquals(200, deBeto.codigo())
        assertEquals("Con la que ya renovó Beto, sin pedirla otra vez", 1, servidor.renovaciones.count { it == "beto" })
    }

    @Test fun `P1 el PIN de Carla cambio y la sesion de Ana tropieza - Carla no se queda adentro`() = elPinDeCarlaCambioY("ana")

    @Test fun `P1 el PIN de Carla cambio y la sesion de Beto tropieza - Carla no se queda adentro`() = elPinDeCarlaCambioY("beto")

    private fun elPinDeCarlaCambioY(tropieza: String) {
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        entraSinRed("carla")
        servidor.credencialesMalas += "carla"
        servidor.noAbreCon[tropieza] = 503
        assertEquals(401, pedir("/carla-1"))
        assertNull(almacen.userId)
    }

    @Test fun `P1 el SERVIDOR renueva la de Ana pero su base tropieza al abrir la de Carla - Carla sigue adentro y luego se abre`() {
        val carla = entraSinRed("carla")
        servidor.baseTropieza = true
        assertThrows("Falla como sin conexión", SesionSinRenovar::class.java) { pedir("/carla-1") }
        assertEquals("staff-carla", almacen.userId)
        servidor.baseTropieza = false
        hora += 60_000
        assertEquals(200, pedir("/carla-1"))
        assertEquals("Sin volver a teclear su PIN", carla, almacen.generacion)
    }

    @Test fun `P1 suspenden la sucursal y otra sesion de la caja tropieza - Carla no se queda adentro`() = laSucursalNoAbre("VENUE_NOT_OPERATIONAL")

    @Test fun `P1 el alta de la sucursal quedo a medias y otra sesion tropieza - Carla no se queda adentro`() = laSucursalNoAbre("ALTA_SIN_TERMINAR")

    @Test fun `suspenden la sucursal y se nota al renovar la de Ana - a Carla se le dice por que salio`() {
        entraSinRed("carla")
        servidor.suspendida = true
        assertEquals(401, pedir("/carla-1"))
        assertNull(almacen.userId)
        assertEquals("Tu sucursal está suspendida.", almacen.motivoDelCierre)
    }

    @Test fun `la suspendida es la sucursal de Beto y no la de Carla - no se le dice que cerraron la suya`() {
        servidor.esDeOtraSucursal += "beto"
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        servidor.cerradas += "ana"
        entraSinRed("carla")
        servidor.suspendida = true
        assertEquals(401, pedir("/carla-1"))
        assertNull(almacen.userId)
        assertEquals(NO_SE_ABRIO_SU_SESION, almacen.motivoDelCierre)
    }

    private fun laSucursalNoAbre(codigo: String) {
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        entraSinRed("carla")
        servidor.sucursalCerrada = codigo
        servidor.noAbreCon["beto"] = 503
        assertEquals(401, pedir("/carla-1"))
        assertNull(almacen.userId)
        assertEquals("Tu sucursal está suspendida.", almacen.motivoDelCierre)
    }

    @Test fun `P1 el SERVIDOR no acepta abrir con la sesion de Ana - se abre con la de Beto y nadie saca a Carla`() {
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        val carla = entraSinRed("carla")
        for (codigo in listOf(403, 401, 503)) {
            servidor.noAbreCon["ana"] = codigo
            servidor.noAbreCon["beto"] = 503
            hora += 60_000
            assertThrows("Ninguna pudo, pero el SERVIDOR no dijo que Carla ya no ($codigo)", SesionSinRenovar::class.java) { pedir("/carla-1") }
            assertEquals("staff-carla", almacen.userId)
        }
        servidor.noAbreCon["ana"] = 403 // es de otra sucursal
        servidor.noAbreCon -= "beto"
        hora += 60_000
        assertEquals(200, pedir("/carla-1"))
        assertEquals("Carla sigue adentro", carla, almacen.generacion)
    }

    @Test fun `ninguna sesion de la caja puede abrir la de Carla - vuelve a iniciar sesion`() {
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        entraSinRed("carla")
        servidor.noAbreCon += mapOf("ana" to 401, "beto" to 403)
        assertEquals(401, pedir("/carla-1"))
        assertNull(almacen.userId)
        assertEquals("Las demás conservan la suya", setOf("staff-ana", "staff-beto"), almacen.sesionesGuardadas.map { it.staffId }.toSet())
    }

    @Test fun `P1 se va la unica sesion con que se estaba abriendo la de Carla - usa la que ya abrio Beto y nadie la saca`() {
        val beto = entraSinRed("beto")
        val carla = entraSinRed("carla")
        val abriendo = retener(abrirOtra)
        val deBeto = pedirAparte("/beto-merma", beto)
        esperar(abriendo)
        val laDeBeto = soloEsaEspera(abrirOtra)
        val renovando = retener(renovar)
        val deCarla = pedirAparte("/carla-cobro")
        esperar(renovando) // pidió la suya cuando sólo Ana tenía llave
        val laDeAna = soloEsaEspera(renovar)
        laDeBeto.countDown()
        assertEquals(200, deBeto.codigo())
        assertTrue(almacen.clearSessionSiSigueElAccess(almacen.sesionesGuardadas.first { it.staffId == "staff-ana" }.access))
        laDeAna.countDown()
        assertEquals(200, deCarla.codigo())
        assertEquals("Carla sigue adentro", carla, almacen.generacion)
        assertEquals("staff-carla", almacen.userId)
    }

    @Test fun `Beto regresa a la pantalla mientras se abre su sesion - se abre una sola vez`() {
        val antes = entraSinRed("beto")
        entraSinRed("ana")
        val abriendo = retener(abrirOtra)
        val laRonda = pedirAparte("/beto-ronda", antes)
        esperar(abriendo)
        entraSinRed("beto")
        val laPantalla = pedirAparte("/beto-cobro")
        Thread.sleep(300) // ya recibió su 401 y espera a que se abra la suya
        soltar(abrirOtra)
        assertEquals(200, laPantalla.codigo())
        runCatching { laRonda.codigo() } // salió con el sello de antes: la cola la vuelve a mandar
        assertEquals(listOf("beto"), servidor.aperturas.toList())
    }

    @Test fun `P1 en WINDOWS el disco no guarda la renovacion de Ana - lo suyo sale con la llave nueva y conserva su sesion`() {
        val ana = almacen.generacion
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        servidor.vence("ana")
        enWindows = true
        fallaElDisco = true
        assertEquals(200, pedir("/ana-cobro", ana))
        assertEquals(listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })
    }

    @Test fun `Beto y Carla abren a la vez - la de Ana se renueva una sola vez para las dos`() {
        val beto = entraSinRed("beto")
        entraSinRed("carla")
        val renovando = retener(renovar)
        val deBeto = pedirAparte("/beto-ronda", beto)
        esperar(renovando)
        val deCarla = pedirAparte("/carla-cobro")
        Thread.sleep(300) // ya recibió su 401 y espera su turno para renovar la de Ana
        soltar(renovar)
        assertEquals(listOf(200, 200), listOf(deBeto.codigo(), deCarla.codigo()))
        assertEquals(listOf("ana"), servidor.renovaciones.toList())
    }

    @Test fun `P1 una renovacion que llega tarde se guarda en la sesion de su duena y no en la pantalla`() {
        val ana = almacen.generacion
        servidor.vence("ana")
        val renovando = retener(renovar)
        val deAna = pedirAparte("/ana-cobro", ana)
        esperar(renovando)
        // Con la renovación de Ana en camino se cae el internet y entran Beto y luego Carla.
        entraSinRed("beto")
        val carla = entraSinRed("carla")
        val deCarla = almacen.accessToken
        soltar(renovar)
        assertEquals("Salió con la suya, ya renovada", 200, deAna.codigo())
        assertEquals("La pantalla de Carla ni se enteró", deCarla, almacen.accessToken)
        assertEquals(carla, almacen.generacion)
        assertEquals("Y la siguiente de Ana ya no tiene que renovar", 200, pedir("/ana-retiro", ana))
        assertEquals(listOf("ana"), servidor.renovaciones.toList())
    }

    @Test fun `P1 un 401 tardio de Ana no saca a Beto ni le renueva nada`() {
        val ana = almacen.generacion
        servidor.vence("ana")
        val enCamino = retener("/ana-pantalla")
        val deAna = pedirAparte("/ana-pantalla")
        esperar(enCamino)
        val beto = entraSinRed("beto")
        servidor.cerradas += "ana" // y además le cerraron la sesión: su renovación también se rechaza
        soltar("/ana-pantalla")
        assertEquals("A quien preguntó le llega su 401", 401, deAna.codigo())
        assertEquals("staff-beto", almacen.userId)
        assertEquals(beto, almacen.generacion)
        assertTrue("Sólo se va la de Ana", almacen.sesionesGuardadas.isEmpty())
        assertEquals("Lo suyo que quedó sigue la regla de hoy: con quien corre la pasada", beto, almacen.selloDe("staff-ana", siNo = beto))
        assertThrows("Y con su sello viejo no sale nada", SesionCambiada::class.java) { pedir("/ana-cobro", ana) }
    }

    @Test fun `P1 a lo bruto - tres personas a la vez con las llaves venciendose y nada se cruza`() {
        val sellos = mapOf("ana" to almacen.generacion, "beto" to entraSinRed("beto"), "carla" to entraSinRed("carla"))
        val quienes = sellos.keys.toList()
        val azar = java.util.Random(45)
        repeat(12) { tanda ->
            // Entre tanda y tanda vencen las de una, dos o las tres (en la vida real cada 10 minutos).
            quienes.shuffled(azar).take(1 + azar.nextInt(3)).forEach(servidor::vence)
            val van = (1..15).map { n ->
                val quien = quienes[azar.nextInt(3)]
                pedirAparte("/$quien-$tanda-$n", sellos.getValue(quien).takeIf { quien != "carla" || n % 2 == 0 })
            }
            assertEquals("Tanda $tanda", List(15) { 200 }, van.map { it.codigo() })
        }
        assertEquals("Cada sesión se abrió una sola vez", listOf("beto", "carla"), servidor.aperturas.sorted())
        assertEquals("staff-carla", almacen.userId)
    }

    // MARK: - Cuando la sesión no se puede abrir

    @Test fun `sin red o con el SERVIDOR caido - Beto sigue adentro y se vuelve a intentar`() {
        entraSinRed("beto")
        servidor.caido = true
        assertThrows("Falla como sin conexión, no como sesión cerrada", SesionSinRenovar::class.java) { pedir("/beto-1") }
        servidor.caido = false
        hora += TokenRefreshAuthenticator.VENTANA_TRAS_FALLO_MS
        assertEquals("staff-beto", almacen.userId)
        assertEquals(200, pedir("/beto-1"))
    }

    @Test fun `P1 el SERVIDOR tropieza con la sesion de Ana - Beto sigue cobrando y la de Ana se vuelve a pedir despues`() {
        val ana = almacen.generacion
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        servidor.vence("ana")
        servidor.vence("beto")
        servidor.tropiezaCon += "ana"

        assertThrows(SesionSinRenovar::class.java) { pedir("/ana-1", ana) }
        assertEquals("El tropiezo es de la de Ana, no de la caja", 200, pedir("/beto-2"))
        servidor.tropiezaCon.clear()
        assertThrows("Dentro de la ventana no se vuelve a pedir", SesionSinRenovar::class.java) { pedir("/ana-2", ana) }
        hora += TokenRefreshAuthenticator.VENTANA_TRAS_FALLO_MS
        assertEquals(200, pedir("/ana-3", ana))
    }

    @Test fun `P1 lo mismo si Beto llega mientras la de Ana se esta renovando`() {
        val ana = almacen.generacion
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        servidor.vence("ana")
        servidor.vence("beto")
        servidor.tropiezaCon += "ana"

        val enCamino = retener(renovar)
        val deAna = pedirAparte("/ana-1", ana)
        esperar(enCamino)
        val deBeto = pedirAparte("/beto-2")
        Thread.sleep(300) // ya recibió su 401 y espera a que termine la renovación de Ana
        soltar(renovar)

        assertEquals(200, deBeto.codigo())
        assertTrue(runCatching { deAna.codigo() }.exceptionOrNull()?.cause is SesionSinRenovar)
    }

    @Test fun `el PIN de Beto cambio durante la caida y el esta en la pantalla - vuelve a iniciar sesion y Ana conserva la suya`() {
        val ana = almacen.generacion
        entraSinRed("beto")
        servidor.credencialesMalas += "beto"
        assertEquals(401, pedir("/beto-1"))
        assertNull(almacen.userId)
        assertFalse(almacen.isLoggedIn)
        assertEquals("Se le dice por qué salió", EL_PIN_YA_NO_SIRVE, almacen.motivoDelCierre)
        assertEquals("Lo guardado de Ana sigue pudiendo salir", 200, pedir("/ana-cobro", ana))
    }

    @Test fun `la credencial de Beto ya no vale y ya no esta en la pantalla - Carla ni se entera`() {
        val ana = almacen.generacion
        val beto = entraSinRed("beto")
        val carla = entraSinRed("carla")
        servidor.credencialesMalas += "beto"
        assertEquals(401, pedir("/beto-cobro", beto))
        assertEquals(listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })
        assertEquals(200, pedir("/carla-1"))
        assertEquals(200, pedir("/ana-cobro", ana))
        assertEquals(carla, almacen.generacion)
        assertNull(almacen.motivoDelCierre)
    }

    @Test fun `sacaron la tablet durante la caida - no hay con que abrir la de Beto y se cierra`() {
        entraSinRed("beto")
        servidor.cerradas += "ana"
        assertEquals(401, pedir("/beto-1"))
        assertNull(almacen.userId)
        assertTrue(almacen.sesionesGuardadas.isEmpty())
    }

    @Test fun `la sesion de Ana murio pero la de Beto sirve para abrir la de Carla`() {
        val beto = entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        val carla = entraSinRed("carla")
        servidor.cerradas += "ana"
        assertEquals(200, pedir("/carla-1"))
        assertEquals(200, pedir("/beto-2", beto))
        assertEquals(carla, almacen.generacion)
    }

    // MARK: - Reabrir la app, el disco y quien vuelve

    @Test fun `P1 se reabre la app - siguen las tres y cada quien sale con la suya`() {
        entraSinRed("beto")
        entraSinRed("carla")
        val (otra, valoresDeOtra) = VerificadorDePinTest.AlmacenDePrueba.nuevo()
        valoresDeOtra.putAll(valores)
        almacen = otra
        cliente = clienteDe(otra)
        val pantalla = otra.generacion
        val sellos = listOf("staff-ana", "staff-beto").map { otra.selloDe(it, siNo = pantalla) }
        assertEquals("Un sello por sesión, y ninguno es el de la pantalla", 3, (sellos + pantalla).toSet().size)
        assertEquals("El mismo cada vez que se pregunta", sellos, listOf("staff-ana", "staff-beto").map { otra.selloDe(it, siNo = pantalla) })
        assertEquals(200, pedir("/ana-cobro", sellos[0]))
        assertEquals(200, pedir("/beto-cobro", sellos[1]))
        assertEquals(200, pedir("/carla-1"))
    }

    @Test fun `P1 el disco no acepta la entrada - sigue Ana tal cual`() {
        fun loGuardado() = valores.filterValues { it != "false" } // un permiso apagado es lo mismo escrito que sin escribir
        val antes = loGuardado()
        val generacion = almacen.generacion
        fallaElDisco = true
        assertFalse(almacen.entrarSinRed(generacion, persona("beto"), "credencial-beto", null))
        fallaElDisco = false
        assertEquals(antes, loGuardado())
        assertEquals(generacion, almacen.generacion)
        assertEquals(200, pedir("/ana-1"))
    }

    @Test fun `P1 el disco no acepta la sesion que abrio el SERVIDOR - Beto sigue adentro y se vuelve a abrir`() {
        for (pc in listOf(false, true)) {
            enWindows = pc
            val quien = if (pc) "carla" else "beto"
            val sello = entraSinRed(quien)
            val abriendo = retener(abrirOtra)
            val peticion = pedirAparte("/$quien-1")
            esperar(abriendo)
            fallaElDisco = true
            soltar(abrirOtra)
            assertEquals(401, peticion.codigo())
            assertEquals("Nadie salió (WINDOWS: $pc)", sello, almacen.generacion)
            assertEquals("staff-$quien", almacen.userId)
            fallaElDisco = false
            assertEquals(200, pedir("/$quien-1"))
        }
    }

    @Test fun `Ana Beto Ana - Ana vuelve a SU sesion sin abrir otra`() {
        val deAna = almacen.accessToken
        val beto = entraSinRed("beto")
        val ana = entraSinRed("ana")
        assertEquals(deAna, almacen.accessToken)
        assertEquals("Una por persona", listOf("staff-beto"), almacen.sesionesGuardadas.map { it.staffId })
        assertEquals(200, pedir("/ana-1"))
        assertEquals(200, pedir("/beto-cobro", beto))
        assertEquals(listOf("beto"), servidor.aperturas.toList())
        assertEquals(ana, almacen.generacion)
    }

    @Test fun `Beto entra y sale sin haber abierto su sesion y vuelve - se abre una sola vez`() {
        entraSinRed("beto")
        entraSinRed("ana")
        entraSinRed("beto")
        assertEquals(200, pedir("/beto-1"))
        assertEquals(listOf("beto"), servidor.aperturas.toList())
    }

    @Test fun `con internet y algo de Ana sin subir - Beto entra con su sesion y Ana conserva la suya`() {
        val ana = almacen.generacion
        val (access, refresh) = servidor.abrir("beto")
        assertTrue(almacen.entrarConSuSesion(ana, persona("beto"), access, refresh, null))
        assertEquals(200, pedir("/beto-1"))
        assertEquals(200, pedir("/ana-cobro", ana))
        assertTrue(servidor.aperturas.isEmpty())
    }

    @Test fun `quien ya no es de esta pantalla no entra - alguien entro antes`() {
        val viejo = almacen.generacion
        entraSinRed("beto")
        assertFalse(almacen.entrarSinRed(viejo, persona("carla"), "credencial-carla", null))
        assertEquals("staff-beto", almacen.userId)
    }

    @Test fun `con una sucursal por ligar no se entra sin red`() {
        almacen.switchVenue(com.avoqado.pos.core.data.local.StoredVenue(id = "v2", name = "Otra"))
        assertFalse(almacen.entrarSinRed(almacen.generacion, persona("beto"), "credencial-beto", null))
        assertEquals("staff-ana", almacen.userId)
    }

    // MARK: - Entrar con contraseña, cerrar sesión y soltar

    @Test fun `entrar con contrasena quita la guardada de esa persona y deja las demas`() {
        entraSinRed("beto")
        entraSinRed("carla")
        val (access, refresh) = servidor.abrir("beto")
        almacen.saveLogin("staff-beto", "beto@x.com", "Beto", null, "v1", "Local", null, "CASHIER", access, refresh)
        assertEquals(listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })
        assertEquals(200, pedir("/beto-1"))
    }

    @Test fun `cerrar la sesion de la pantalla no se lleva la de Ana`() {
        val ana = almacen.generacion
        entraSinRed("beto")
        almacen.clearSession()
        assertNull(almacen.accessToken)
        assertEquals(listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })
        assertEquals(200, pedir("/ana-cobro", ana))
    }

    @Test fun `soltar - no se suelta la unica con la que falta abrir la de otra`() {
        val ana = almacen.generacion
        entraSinRed("beto")
        assertNull("Beto todavía no abre la suya", almacen.soltarGuardada("staff-ana"))
        assertEquals(1, almacen.sesionesGuardadas.size)
        assertEquals(200, pedir("/beto-1"))
        val refreshDeAna = almacen.sesionesGuardadas.single().refresh
        assertEquals("La llave con que se avisa al SERVIDOR", refreshDeAna, almacen.soltarGuardada("staff-ana"))
        assertTrue(almacen.sesionesGuardadas.isEmpty())
        assertThrows(SesionCambiada::class.java) { pedir("/ana-cobro", ana) }
    }

    @Test fun `P1 soltar - mientras falte abrir la de alguien no se suelta ninguna con llave`() {
        val beto = entraSinRed("beto")
        entraSinRed("carla")
        assertEquals(200, pedir("/beto-1", beto))
        assertNull("Con la de Ana se puede estar abriendo la de Carla ahora mismo", almacen.soltarGuardada("staff-ana"))
        assertEquals(200, pedir("/carla-1"))
        val refreshDeAna = almacen.sesionesGuardadas.first { it.staffId == "staff-ana" }.refresh
        assertEquals(refreshDeAna, almacen.soltarGuardada("staff-ana"))
    }

    @Test fun `P1 soltar - si el disco no lo acepta no se cierra en el SERVIDOR y se suelta despues`() {
        val refreshDeAna = almacen.refreshToken
        entraSinRed("beto")
        almacen.abrirSiSigue("credencial-beto", "access-beto", "refresh-beto")
        fallaElDisco = true
        assertNull(almacen.soltarGuardada("staff-ana"))
        assertEquals(listOf("staff-ana"), almacen.sesionesGuardadas.map { it.staffId })
        fallaElDisco = false
        assertEquals(refreshDeAna, almacen.soltarGuardada("staff-ana"))
        assertTrue(almacen.sesionesGuardadas.isEmpty())
    }

    @Test fun `soltar - la que nunca abrio sesion solo se quita`() {
        entraSinRed("beto")
        entraSinRed("ana")
        assertNull("No hay nada que cerrar en el SERVIDOR", almacen.soltarGuardada("staff-beto"))
        assertTrue(almacen.sesionesGuardadas.isEmpty())
    }

    // MARK: - El candado de la pantalla

    @Test fun `el PIN de Beto destapa antes y despues de abrir su sesion y el candado no nota el cambio`() {
        val suyo = VerificadorDePin.crear("2468", SesionDelCandado("staff-beto", "v1", "memoria"), "sv-beto:1", vueltas = 1_000)
        assertTrue(almacen.entrarSinRed(almacen.generacion, persona("beto"), "credencial-beto", suyo))
        val antes = almacen.sesionDelCandado!!
        assertTrue(almacen.verificadorDePin!!.esDe(antes))
        assertTrue(almacen.verificadorDePin!!.coincide("2468"))
        assertEquals("sv-beto:1", almacen.pinDeLaSesion?.version)
        assertEquals(200, pedir("/beto-1"))
        assertEquals("Mismo `sid` para el candado: ni se destapa solo ni pierde la espera", antes, almacen.sesionDelCandado)
        assertTrue(almacen.verificadorDePin!!.esDe(almacen.sesionDelCandado))
        assertTrue("La huella de ajustes sigue poniendo la versión", almacen.guardarPinDeLaSesionSi(almacen.generacion, "sv-beto:2", true))
        assertEquals(antes.sid, almacen.pinDeLaSesion?.sid)
    }

    @Test fun `dos entradas seguidas nunca comparten el sid del candado`() {
        entraSinRed("beto")
        val uno = almacen.sesionDelCandado!!.sid
        entraSinRed("carla")
        assertNotEquals(uno, almacen.sesionDelCandado!!.sid)
        entraSinRed("ana")
        assertEquals("Ana vuelve a la suya", "sid-ana", almacen.sesionDelCandado!!.sid)
    }
}

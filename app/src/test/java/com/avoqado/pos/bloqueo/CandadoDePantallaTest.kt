package com.avoqado.pos.bloqueo

import com.avoqado.pos.timeclock.data.NO_TE_CONOCE_SIN_INTERNET
import com.avoqado.pos.dactilar.DedoAPin
import com.avoqado.pos.dactilar.DedoDePrueba
import com.avoqado.pos.dactilar.HuellaDeLaSucursal
import com.avoqado.pos.dactilar.HuellaDelPin
import com.avoqado.pos.dactilar.ParametrosDactilares
import com.avoqado.pos.payment.domain.PaymentOverlayState
import io.mockk.coVerify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b, bloqueo-final.md · «Pruebas mínimas» de ANDROID): el reposo con cada señal, el
 * arranque que decide tras restaurar y el destape (vigente sin red; viejo sólo sin respuesta o 5xx; un 422 nunca abre con el viejo).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CandadoDePantallaTest {

    private val ana = SesionDelCandado(staffId = "ana", venueId = "v1", sid = "sid-1")

    /** Lo de afuera, de mentira: el SERVIDOR contesta lo que diga [respuesta] y se cuentan sus llamadas. */
    private inner class Fuente : FuenteDelCandado {
        var ajuste = AjusteDelBloqueo(prendido = true, minutos = 2, soportado = true)
        var sesion: SesionDelCandado? = ana
        var sello = 7L
        var pin: PinDeLaSesion? = PinDeLaSesion(sid = "sid-1", version = "sv-ana:3", tienePin = true)
        var verificador: VerificadorDePin? = VerificadorDePin.crear("1234", ana, "sv-ana:3", vueltas = 1_000)
        var intentos: IntentosDelCandado? = null
        var cobros = 0
        var maquina = false
        var sinEnviar = 0
        /** Quien sale dejó algo por subir y conserva su sesión (hz:45c542ef:D4). */
        var conservar = false
        val conservadas = mutableListOf<Boolean>()
        /** Lo que pasa afuera mientras el candado lee el disco para el aviso del relevo (justo antes de tapar). */
        var alLeerElRelevo: () -> Unit = {}
        /** Lo que pasa afuera justo DESPUÉS de que el candado lee la máquina. */
        var alLeerLaMaquina: () -> Unit = {}
        var respuesta: RespuestaDelServidor = RespuestaDelServidor.SinRespuesta
        val llamadas = mutableListOf<Pair<String, Boolean>>()
        /** La huella que viajó con cada `destapar` (hz:45c542ef:D1). */
        val huellas = mutableListOf<HuellaDelPin?>()
        /** Lo que pasa dentro de `screen-unlock` (el relevo instala la sesión de quien entró). */
        var alDestapar: () -> Unit = {}
        var enLinea = true
        var preparaciones = 0
        var entradas = 0

        override fun ajuste() = ajuste
        /** Lo que pasa al leer la sesión (p. ej. el disco truena). */
        var alLeerLaSesion: () -> Unit = {}
        override fun sesion(): SesionDelCandado? { alLeerLaSesion(); return sesion }
        override fun sello() = sello
        override fun nombre() = "Ana López"
        override fun pinDeLaSesion() = pin
        override fun verificador() = verificador
        override fun guardarVerificador(sello: Long, v: VerificadorDePin): Boolean {
            if (sello != this.sello) return false
            verificador = v
            pin = PinDeLaSesion(v.sid, v.pinVersion, true)
            return true
        }
        /** Lo que guarda la huella en el mismo instante en que el candado va a comparar la versión. */
        var antesDeComparar: () -> Unit = {}
        override fun siLaVersionSigue(sid: String, version: String, efecto: () -> Unit): Boolean {
            antesDeComparar()
            if (versionMasNueva(pin?.takeIf { it.sid == sid }?.version, version) != version) return false
            efecto()
            return true
        }
        override fun intentos() = intentos
        override fun guardarIntentos(i: IntentosDelCandado) { intentos = i }
        override suspend fun cobrosSinDesenlace() = cobros
        override suspend fun maquinaCobrando(): Boolean {
            val cobrando = maquina
            alLeerLaMaquina()
            return cobrando
        }
        override suspend fun paraElRelevo(): ParaElRelevo {
            alLeerElRelevo()
            return ParaElRelevo(frenan = sinEnviar, conservar = conservar)
        }
        override suspend fun prepararRelevo() { preparaciones++ }
        override suspend fun destapar(
            pin: String, puedeRelevo: Boolean, huella: HuellaDelPin?, conservar: Boolean, laCajitaSigue: (() -> Boolean)?,
        ): RespuestaDelServidor {
            llamadas += pin to puedeRelevo
            huellas += huella
            conservadas += conservar
            alDestapar()
            return respuesta
        }
        override fun enLinea() = enLinea
        override suspend fun aprender(pin: String): RespuestaDelServidor {
            llamadas += pin to false
            return respuesta
        }
        override suspend fun alEntrarOtraPersona() { entradas++ }
    }

    private var ahora = 1_000_000L
    private var pared = 50_000_000L
    private val fuente = Fuente()
    private val candado = CandadoDePantalla(fuente, reloj = { ahora }, pared = { pared }, pesado = Dispatchers.Unconfined)

    private fun reposo() {
        PantallaDelPos.enRaiz.value = true
        PantallaDelPos.ventanasAbiertas.value = 0
        PantallaDelPos.cobroAbierto.value = false
        PantallaDelPos.carritoConAbono.value = false
        PantallaDelPos.rutaConocida.value = true
        PaymentOverlayState.setPaying(false)
    }

    @Before fun limpiar() = reposo()

    @After fun soltar() {
        PantallaDelPos.enRaiz.value = false
        PantallaDelPos.rutaConocida.value = false
        PantallaDelPos.soltarTapada()
        // Como en la app ya andando: las demás pruebas suponen que el arranque ya decidió y los avisos no esperan.
        PantallaDelPos.marcarArranqueDecidido(true)
    }

    /** Pasan [ms] en reposo, con un tic por segundo (el del aparato). */
    private suspend fun pasan(ms: Long) {
        var falta = ms
        while (falta > 0) {
            val paso = minOf(1_000L, falta)
            ahora += paso
            pared += paso
            falta -= paso
            candado.tic()
        }
    }

    private suspend fun tapada(): Boolean {
        candado.tic()
        pasan(2 * 60_000L)
        return candado.estado.value.tapada
    }

    // MARK: - Reposo

    @Test
    fun `P1 en reposo y sin que nadie toque se tapa a los N minutos`() = runTest {
        candado.tic()
        pasan(2 * 60_000L - 1_000)
        assertFalse(candado.estado.value.tapada)
        pasan(1_000)
        assertTrue(candado.estado.value.tapada)
        assertTrue("El lector y los avisos lo leen de aquí", PantallaDelPos.tapada.value)
    }

    @Test
    fun `P1 tocar la pantalla reinicia el reloj`() = runTest {
        candado.tic()
        pasan(90_000)
        candado.actividad()
        pasan(90_000)
        assertFalse(candado.estado.value.tapada)
        pasan(30_000)
        assertTrue(candado.estado.value.tapada)
    }

    @Test
    fun `P1 fuera de la raiz de una pestana no se tapa y volver reinicia el reloj`() = runTest {
        candado.tic()
        pasan(90_000)
        PantallaDelPos.enRaiz.value = false
        pasan(5 * 60_000L)
        assertFalse(candado.estado.value.tapada)
        PantallaDelPos.enRaiz.value = true
        pasan(90_000)
        assertFalse("Salir de reposo reinicia el reloj", candado.estado.value.tapada)
    }

    @Test fun `P1 una ventana del personal abierta no es reposo`() = runTest {
        PantallaDelPos.ventanasAbiertas.value = 1
        assertFalse(tapada())
    }

    @Test fun `P1 un cobro abierto no es reposo`() = runTest {
        PantallaDelPos.cobroAbierto.value = true
        assertFalse(tapada())
    }

    @Test fun `P1 el cobro de mesas o de una cuenta abierto no es reposo`() = runTest {
        PaymentOverlayState.setPaying(true)
        assertFalse(tapada())
    }

    @Test fun `P1 un carrito con abono no es reposo`() = runTest {
        PantallaDelPos.carritoConAbono.value = true
        assertFalse(tapada())
    }

    @Test fun `P1 un cobro sin desenlace en disco no es reposo`() = runTest {
        fuente.cobros = 1
        assertFalse(tapada())
    }

    @Test fun `P1 la maquina de efectivo cobrando no es reposo`() = runTest {
        fuente.maquina = true
        assertFalse(tapada())
    }

    @Test fun `P1 si la maquina empieza a cobrar mientras se decide tapar no se tapa`() = runTest {
        // Codex bloqueo r1 #2: la CAJERA vuelve justo al vencer el reloj e inicia «Efectivo en la máquina» mientras el candado lee el
        // disco para su aviso. La decisión se vuelve a comprobar justo antes de tapar.
        fuente.alLeerElRelevo = { fuente.maquina = true }
        assertFalse(tapada())
    }

    @Test fun `P1 si la maquina aparta la venta entre la ultima revision y tapar no se tapa`() = runTest {
        // Codex bloqueo r2 #2, en su orden: el candado hace su última revisión (la máquina libre) → la CAJERA toca «Efectivo en la
        // máquina» y la máquina aparta la venta → el candado iba a publicar «Pantalla bloqueada».
        var ultima = false
        fuente.alLeerElRelevo = { ultima = true }   // lo que sigue al aviso es la última revisión, justo antes de tapar
        fuente.alLeerLaMaquina = {
            if (ultima) {
                ultima = false
                assertNotNull(PantallaDelPos.siNoEstaTapada { Any() })
                fuente.maquina = true
            }
        }
        assertFalse(tapada())
        pasan(5_000)
        assertFalse("Con la máquina cobrando tampoco después", candado.estado.value.tapada)
    }

    @Test fun `P1 apagado sin PIN o sin verificador no se tapa y la franja lo dice`() = runTest {
        fuente.ajuste = fuente.ajuste.copy(prendido = false)
        assertFalse(tapada())
        assertNull(textoDeLaFranja(candado.estado.value.armado))

        fuente.ajuste = fuente.ajuste.copy(prendido = true)
        fuente.verificador = null
        assertFalse(tapada())
        assertEquals(Armado.FALTA_APRENDER, candado.estado.value.armado)
        assertEquals(
            "El bloqueo de pantalla está prendido: escribe tu PIN para activarlo en este aparato",
            textoDeLaFranja(Armado.FALTA_APRENDER),
        )

        fuente.pin = PinDeLaSesion("sid-1", "sv-ana:3", tienePin = false)
        candado.tic()
        assertEquals(Armado.SIN_PIN, candado.estado.value.armado)
        assertEquals(
            "Para activar el bloqueo en este aparato necesitas un PIN: pídeselo a un administrador",
            textoDeLaFranja(Armado.SIN_PIN),
        )
    }

    @Test fun `P1 se quita solo al apagarse el ajuste o al quedarse sin PIN`() = runTest {
        assertTrue(tapada())
        fuente.ajuste = fuente.ajuste.copy(prendido = false)
        candado.tic()
        assertFalse(candado.estado.value.tapada)

        fuente.ajuste = fuente.ajuste.copy(prendido = true)
        assertTrue(tapada())
        fuente.pin = PinDeLaSesion("sid-1", "sv-ana:3", tienePin = false)
        candado.tic()
        assertFalse(candado.estado.value.tapada)
    }

    // MARK: - Arranque en frío

    @Test fun `P1 el arranque espera a lo restaurado y arranca tapada si todo es reposo`() = runTest {
        PantallaDelPos.rutaConocida.value = false
        val vigila = launch { candado.decidirArranque() }
        runCurrent()
        assertTrue("Mantiene la pantalla de arranque mientras restaura", candado.estado.value.cubriendoArranque)
        assertFalse(candado.estado.value.tapada)
        PantallaDelPos.rutaConocida.value = true
        vigila.join()
        assertFalse(candado.estado.value.cubriendoArranque)
        assertTrue(candado.estado.value.tapada)
    }

    @Test fun `P1 el arranque decide con lo que se restauro dentro de la pestana`() = runTest {
        PantallaDelPos.rutaConocida.value = false
        val vigila = launch { candado.decidirArranque() }
        runCurrent()
        // La pantalla de cobro restaurada se compone con su pestaña, antes de que la ruta se publique.
        PantallaDelPos.cobroAbierto.value = true
        PantallaDelPos.rutaConocida.value = true
        vigila.join()
        assertFalse("Algo a medias: arranca normal y el reloj espera", candado.estado.value.tapada)
        assertFalse(candado.estado.value.cubriendoArranque)
    }

    @Test fun `P1 una ventana que se abrio sola en el arranque no deja la caja sin PIN`() = runTest {
        // hz:d1835da2:D1, Codex r1 #1-#3: «La mesa se borró del plano», el teclado del gerente por un 403 o «No se pudo guardar»
        // en WINDOWS se abren solos encima de la pantalla de arranque. Una ventana ahí no es trabajo de nadie: arranca tapada.
        PantallaDelPos.rutaConocida.value = false
        val vigila = launch { candado.decidirArranque() }
        runCurrent()
        PantallaDelPos.ventanasAbiertas.value = 1
        PantallaDelPos.rutaConocida.value = true
        vigila.join()
        assertTrue(candado.estado.value.tapada)
    }

    @Test fun `P1 si la ruta tarda en restaurarse el arranque sigue esperando y luego arranca tapada`() = runTest {
        // Codex bloqueo r1 #3: la pestaña tarda más de 1.5 s en restaurarse. El arranque no decide con un tiempo fijo: espera a
        // conocer la ruta, lo de dentro de la pestaña y el saldo.
        PantallaDelPos.rutaConocida.value = false
        PantallaDelPos.enRaiz.value = false
        val vigila = launch { candado.decidirArranque() }
        runCurrent()
        advanceTimeBy(5_000)
        assertTrue("Sigue la pantalla de arranque: la ruta todavía no se conoce", candado.estado.value.cubriendoArranque)
        assertFalse(candado.estado.value.tapada)
        PantallaDelPos.enRaiz.value = true
        PantallaDelPos.rutaConocida.value = true
        vigila.join()
        assertTrue("La ruta restaurada es la raíz de una pestaña: arranca tapada", candado.estado.value.tapada)
    }

    @Test fun `P1 si la caja nunca se compone el arranque no se queda cubierto para siempre`() = runTest {
        PantallaDelPos.rutaConocida.value = false
        val vigila = launch { candado.decidirArranque() }
        advanceTimeBy(CandadoDePantalla.TOPE_DEL_ARRANQUE_MS + 1)
        vigila.join()
        assertFalse(candado.estado.value.cubriendoArranque)
        assertFalse("Sin saber la ruta arranca normal y el reloj espera", candado.estado.value.tapada)
    }

    @Test fun `P1 sin el candado armado el arranque no cubre nada`() = runTest {
        fuente.verificador = null
        candado.decidirArranque()
        assertFalse(candado.estado.value.cubriendoArranque)
        assertFalse(candado.estado.value.tapada)
    }

    // hz:d1835da2:D1: un aviso que se abre solo («Cobro con saldo recuperado», un anuncio, el 403) salía encima de la pantalla de
    // arranque, contaba como ventana abierta y la caja arrancaba sin PIN. Ahora los avisos esperan hasta que el arranque decide.

    @Test fun `P1 los avisos esperan mientras el arranque decide y siguen esperando si arranca tapada`() = runTest {
        PantallaDelPos.marcarArranqueDecidido(false)
        PantallaDelPos.rutaConocida.value = false
        assertTrue("Proceso nuevo: los avisos esperan desde el primer cuadro", PantallaDelPos.avisosEsperan.value)
        val vigila = launch { candado.decidirArranque() }
        runCurrent()
        assertTrue("Con la pantalla de arranque los avisos esperan", PantallaDelPos.avisosEsperan.value)
        PantallaDelPos.rutaConocida.value = true
        vigila.join()
        assertTrue(candado.estado.value.tapada)
        assertTrue("Arrancó tapada: los avisos siguen esperando al PIN", PantallaDelPos.avisosEsperan.value)
        assertEquals(ResultadoDelDestape.ABIERTA, candado.destapar("1234"))
        assertFalse("Con el PIN, los avisos salen", PantallaDelPos.avisosEsperan.value)
    }

    @Test fun `P1 si el arranque decide normal los avisos salen`() = runTest {
        PantallaDelPos.marcarArranqueDecidido(false)
        PantallaDelPos.cobroAbierto.value = true
        candado.decidirArranque()
        assertFalse(candado.estado.value.tapada)
        assertFalse(PantallaDelPos.avisosEsperan.value)
    }

    @Test fun `P1 sin el candado armado los avisos salen en cuanto arranca`() = runTest {
        PantallaDelPos.marcarArranqueDecidido(false)
        fuente.verificador = null
        candado.decidirArranque()
        assertFalse(PantallaDelPos.avisosEsperan.value)
    }

    @Test fun `P1 si la caja nunca se compone los avisos no se quedan esperando`() = runTest {
        PantallaDelPos.marcarArranqueDecidido(false)
        PantallaDelPos.rutaConocida.value = false
        val vigila = launch { candado.decidirArranque() }
        advanceTimeBy(CandadoDePantalla.TOPE_DEL_ARRANQUE_MS + 1)
        vigila.join()
        assertFalse(PantallaDelPos.avisosEsperan.value)
    }

    @Test fun `P1 si leer la sesion truena los avisos no se quedan esperando`() = runTest {
        PantallaDelPos.marcarArranqueDecidido(false)
        fuente.alLeerLaSesion = { error("disco") }
        runCatching { candado.decidirArranque() }
        assertFalse(PantallaDelPos.avisosEsperan.value)
    }

    // MARK: - Destapar

    @Test fun `P1 el verificador vigente destapa sin llamar al servidor`() = runTest {
        assertTrue(tapada())
        assertEquals(ResultadoDelDestape.ABIERTA, candado.destapar("1234"))
        assertFalse(candado.estado.value.tapada)
        assertTrue("Destapar con el PIN propio NO llama al SERVIDOR", fuente.llamadas.isEmpty())
    }

    @Test fun `P1 si la huella guarda una version nueva al destapar con el PIN guardado no abre sin preguntar`() = runTest {
        // Codex bloqueo r5: el PIN coincide con el verificador vigente → en ese instante la huella guarda la versión nueva (cambiaron el
        // PIN) → el destape local va en el mismo paso que la versión; si quedó viejo, se pregunta al SERVIDOR como cualquier otro.
        assertTrue(tapada())
        fuente.antesDeComparar = { fuente.pin = PinDeLaSesion("sid-1", "sv-ana:4", true) }
        fuente.respuesta = RespuestaDelServidor.Incorrecto
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("1234"))
        assertEquals("Se preguntó al SERVIDOR", 1, fuente.llamadas.size)
    }

    @Test fun `P1 el verificador viejo abre solo sin respuesta del servidor`() = runTest {
        fuente.pin = PinDeLaSesion("sid-1", "sv-ana:4", true)   // cambiaron el PIN en el DASHBOARD
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.SinRespuesta
        assertEquals(ResultadoDelDestape.ABIERTA, candado.destapar("1234"))
        assertEquals(1, fuente.llamadas.size)
    }

    @Test fun `P1 un 422 nunca abre con el verificador viejo`() = runTest {
        fuente.pin = PinDeLaSesion("sid-1", "sv-ana:4", true)
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Incorrecto
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("1234"))
        assertTrue(candado.estado.value.tapada)
        assertEquals("PIN incorrecto", candado.estado.value.error)
    }

    @Test fun `P1 cualquier otra respuesta del servidor se respeta y el viejo no abre`() = runTest {
        fuente.pin = PinDeLaSesion("sid-1", "sv-ana:4", true)
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Mensaje("Demasiados intentos. Espera 5 minutos.")
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("1234"))
        assertEquals("Demasiados intentos. Espera 5 minutos.", candado.estado.value.error)
    }

    @Test fun `P1 sin red otro PIN dice quien puede entrar`() = runTest {
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.SinRespuesta
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("9999"))
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, candado.estado.value.error)
    }

    @Test fun `sin red, con algo que frena, se dice por que sigue siendo la caja de Ana`() = runTest {
        fuente.sinEnviar = 1
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.SinRespuesta
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("2468"))
        assertEquals(textoDelRelevo("Ana López", 1), candado.estado.value.error)
    }

    @Test fun `sin red, tras varios PIN que la caja no conoce, nadie prueba otro en 30 segundos`() = runTest {
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Espera(30_000)
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("0000"))
        assertEquals(30, candado.estado.value.esperaSegundos)
        fuente.respuesta = RespuestaDelServidor.SinRespuesta
        assertEquals("Ni el de Ana: si no, se adivina el suyo", ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("1234"))
        assertEquals("Ni siquiera se preguntó", 1, fuente.llamadas.size)
        pared += 31_000
        assertEquals(ResultadoDelDestape.ABIERTA, candado.destapar("1234"))
    }

    @Test fun `si quien sale conserva su sesion, no se espera a que suba su merma`() = runTest {
        fuente.conservar = true
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Entro("Lupita")
        assertEquals(ResultadoDelDestape.ENTRO_OTRA_PERSONA, candado.destapar("2468"))
        assertEquals(listOf(true), fuente.conservadas)
        assertEquals(0, fuente.preparaciones)
    }

    @Test fun `P1 UNLOCKED destapa y reaprende el verificador con la version del servidor`() = runTest {
        fuente.pin = PinDeLaSesion("sid-1", "sv-ana:4", true)
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Abierto(pinVersion = "sv-ana:4")
        assertEquals(ResultadoDelDestape.ABIERTA, candado.destapar("5678"))
        assertTrue(fuente.verificador!!.coincide("5678"))
        assertEquals(EstadoDelVerificador.VIGENTE, estadoDelVerificador(fuente.verificador, ana, fuente.pin?.version))
    }

    @Test fun `P1 un UNLOCKED calculado con el PIN anterior no destapa y no suma a la espera`() = runTest {
        // Codex bloqueo r2: la CAJERA manda su PIN anterior → la ADMINISTRADORA lo cambia → la huella ya trajo la versión nueva → llega
        // el UNLOCKED que el SERVIDOR calculó con el PIN anterior.
        fuente.pin = PinDeLaSesion("sid-1", "sv-ana:4", true)
        assertTrue(tapada())
        val antes = fuente.verificador
        fuente.respuesta = RespuestaDelServidor.Abierto(pinVersion = "sv-ana:3")
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("5678"))
        assertTrue(candado.estado.value.tapada)
        assertEquals("PIN incorrecto", candado.estado.value.error)
        assertEquals("No suma a la espera", 0, fuente.intentos?.fallos ?: 0)
        assertEquals("No se aprende el PIN anterior", antes, fuente.verificador)
    }

    @Test fun `P1 si la version cambia mientras se calcula el verificador no destapa`() = runTest {
        // Codex bloqueo r3: llega el UNLOCKED del PIN anterior con su versión vigente → mientras se calcula el verificador, la huella
        // trae la versión nueva (la ADMINISTRADORA cambió el PIN) → se vuelve a comparar justo antes de abrir.
        var calculos = 0
        val alCalcular = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                // 1º: el PIN contra el verificador de la titular; 2º: el verificador nuevo con la versión de la respuesta.
                if (++calculos == 2) fuente.pin = PinDeLaSesion("sid-1", "sv-ana:4", true)
                block.run()
            }
        }
        val c = CandadoDePantalla(fuente, reloj = { ahora }, pared = { pared }, pesado = alCalcular)
        c.tic()
        repeat(120) { ahora += 1_000; pared += 1_000; c.tic() }
        assertTrue(c.estado.value.tapada)
        fuente.respuesta = RespuestaDelServidor.Abierto(pinVersion = "sv-ana:3")
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, c.destapar("5678"))
        assertEquals("PIN incorrecto", c.estado.value.error)
        assertEquals("No suma a la espera", 0, fuente.intentos?.fallos ?: 0)
    }

    @Test fun `P1 otra persona entra con la preparacion de Cambiar usuario antes de mandar`() = runTest {
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Entro("Lupita")
        assertEquals(ResultadoDelDestape.ENTRO_OTRA_PERSONA, candado.destapar("2468"))
        assertEquals(listOf("2468" to true), fuente.llamadas)
        assertEquals(1, fuente.preparaciones)
        assertEquals(1, fuente.entradas)
        assertFalse(candado.estado.value.tapada)
        assertFalse("su PIN cuenta como toque (hz:9a208117:D1)", candado.quietaPor(3_000))
    }

    @Test fun `P1 con operaciones sin enviar no se puede relevar y se dice antes de escribir`() = runTest {
        fuente.sinEnviar = 2
        assertTrue(tapada())
        assertEquals("Por ahora sólo entra Ana López: hay 2 operaciones sin enviar", candado.estado.value.avisoDelRelevo)
        fuente.respuesta = RespuestaDelServidor.Incorrecto
        candado.destapar("2468")
        assertEquals(listOf("2468" to false), fuente.llamadas)
        assertEquals("Sin relevo no se prepara nada", 0, fuente.preparaciones)
    }

    @Test fun `P1 tres PIN malos piden 30 segundos y la espera sobrevive al reinicio`() = runTest {
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Incorrecto
        repeat(3) { candado.destapar("0000") }
        candado.tic()
        assertTrue(candado.estado.value.esperaSegundos in 29..30)
        assertEquals(3, fuente.llamadas.size)

        // Reiniciar la app: otro candado, la misma fuente (el disco).
        val otro = CandadoDePantalla(fuente, reloj = { ahora }, pared = { pared }, pesado = Dispatchers.Unconfined)
        otro.tic()
        otro.decidirArranque()
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, otro.destapar("2468"))
        assertEquals("Con la espera, otro PIN no llega al SERVIDOR", 3, fuente.llamadas.size)
        assertTrue(otro.estado.value.error!!.startsWith("3 PIN equivocados: espera"))
        pared += 31_000
        otro.destapar("2468")
        assertEquals("Pasada la espera, sí", 4, fuente.llamadas.size)
    }

    // Codex bloqueo r1 #5: la falta de respuesta del SERVIDOR no es un PIN equivocado, y la espera nunca bloquea el PIN de la titular.

    @Test fun `P1 sin respuesta del servidor no cuenta como PIN equivocado`() = runTest {
        // CAJERA B escribe su PIN correcto tres veces con el SERVIDOR colgado.
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.SinRespuesta
        repeat(3) { candado.destapar("2468") }
        candado.tic()
        assertEquals("Sin espera: no fueron PIN rechazados", 0, candado.estado.value.esperaSegundos)
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, candado.estado.value.error)
        assertEquals(ResultadoDelDestape.ABIERTA, candado.destapar("1234"))
    }

    @Test fun `P1 tras 3 PIN rechazados la titular tambien espera los 30 segundos`() = runTest {
        // Como un celular: nadie puede adivinar el verificador a velocidad de dedo, ni la titular se salta la espera.
        assertTrue(tapada())
        fuente.respuesta = RespuestaDelServidor.Incorrecto
        repeat(3) { candado.destapar("0000") }
        candado.tic()
        assertTrue(candado.estado.value.esperaSegundos > 0)
        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, candado.destapar("1234"))
        assertEquals("Con la espera no se revisa ningún PIN", 3, fuente.llamadas.size)
        pared += 31_000
        assertEquals(ResultadoDelDestape.ABIERTA, candado.destapar("1234"))
    }

    @Test fun `P1 otra sesion destapa y reinicia`() = runTest {
        assertTrue(tapada())
        fuente.sesion = ana.copy(sid = "sid-2")
        candado.tic()
        assertFalse(candado.estado.value.tapada)
    }

    // MARK: - Aprender (la franja)

    @Test fun `P1 aprender guarda el verificador con la version que dio el servidor`() = runTest {
        fuente.verificador = null
        fuente.respuesta = RespuestaDelServidor.Abierto(pinVersion = "sv-ana:3")
        assertNull(candado.aprender("1234"))
        assertTrue(fuente.verificador!!.coincide("1234"))
        candado.tic()
        assertEquals(Armado.ARMADO, candado.estado.value.armado)
    }

    @Test fun `P1 aprender con un PIN que no es de la sesion no guarda nada`() = runTest {
        fuente.verificador = null
        fuente.respuesta = RespuestaDelServidor.Incorrecto
        assertEquals("PIN incorrecto", candado.aprender("9999"))
        assertNull(fuente.verificador)
    }

    @Test fun `P1 aprender cuya respuesta llega despues de que entro otra persona no guarda`() = runTest {
        fuente.verificador = null
        fuente.respuesta = RespuestaDelServidor.Abierto(pinVersion = "sv-ana:3")
        val conOtroSello = object : FuenteDelCandado by fuente {
            override fun sello() = 6L
        }
        val c = CandadoDePantalla(conOtroSello, reloj = { ahora }, pared = { pared }, pesado = Dispatchers.Unconfined)
        assertEquals("Ya entró otra persona en este aparato.", c.aprender("1234"))
        assertNull(fuente.verificador)
    }

    // MARK: - El dedo (hz:45c542ef:D1)

    /** La huella de la titular (Ana tiene la sesión). La de [DedoDePrueba] por default es de otra persona. */
    private val deAna = HuellaDeLaSucursal("sv-ana", "ana", "Ana López", "CASHIER", "rev-a", ParametrosDactilares.FORMATO, listOf("AQ=="))
    private val suMensaje = "No pude usar tu huella: escribe tu PIN"

    /** Un candado que escucha el dedo de [dedo], ya tapado. */
    private suspend fun tapadoCon(dedo: DedoDePrueba): CandadoDePantalla {
        val c = CandadoDePantalla(fuente, reloj = { ahora }, pared = { pared }, pesado = Dispatchers.Unconfined, dedoAPin = dedo.dedoAPin)
        c.tic()
        repeat(120) { ahora += 1_000; pared += 1_000; c.tic() }
        assertTrue(c.estado.value.tapada)
        return c
    }

    /** El SERVIDOR releva: «Cambiar usuario» instala la sesión de [staffId] y `saveLogin` sube la generación. */
    private fun entraConElRelevo(staffId: String) {
        fuente.respuesta = RespuestaDelServidor.Entro("Otra")
        fuente.alDestapar = {
            fuente.sesion = SesionDelCandado(staffId, "v1", "sid-2")
            fuente.sello++
        }
    }

    @Test fun `PrimeraVez con el PIN de otra persona entra esa persona y no guarda`() = runTest {
        val dedo = DedoDePrueba("v1")
        val c = tapadoCon(dedo)
        entraConElRelevo("st-otra")
        assertEquals(ResultadoDelDestape.ENTRO_OTRA_PERSONA, c.destapar("5555", dedo.primeraVez()))
        assertEquals("Lo tecleado va sin huella: entra quien diga el PIN", listOf<HuellaDelPin?>(null), fuente.huellas)
        assertNull(dedo.guardado())
    }

    @Test fun `PrimeraVez con su PIN guarda`() = runTest {
        // La titular pone el dedo por primera vez en esta caja y teclea su PIN: abre con su verificador, como hoy, y queda guardado.
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        assertEquals(ResultadoDelDestape.ABIERTA, c.destapar("1234", dedo.primeraVez()))
        assertEquals("1234", dedo.guardado())
    }

    @Test fun `PrimeraVez desde el candado como otra persona guarda aunque saveLogin subió la generación`() = runTest {
        val dedo = DedoDePrueba("v1")
        val c = tapadoCon(dedo)
        val primera = dedo.primeraVez()
        entraConElRelevo("st-1")
        assertEquals(ResultadoDelDestape.ENTRO_OTRA_PERSONA, c.destapar("2468", primera))
        assertEquals("El relevo subió la generación", 8L, fuente.sello)
        assertEquals("Quien entró es la persona del dedo: se guarda con la época del aparato", "2468", dedo.guardado())
    }

    @Test fun `MandarPin con HUELLA_PIN_VIEJO quita de la cajita y avisa`() = runTest {
        val dedo = DedoDePrueba("v1")
        try {
            val c = tapadoCon(dedo)
            val mandar = dedo.conPinGuardado("4321")
            fuente.respuesta = RespuestaDelServidor.Mensaje(suMensaje, DedoAPin.HUELLA_PIN_VIEJO)

            assertEquals("Nunca entra otra persona con ese rechazo", ResultadoDelDestape.SIGUE_TAPADA, c.destapar(mandar.pin, mandar))

            assertEquals(listOf<HuellaDelPin?>(dedo.suHuella), fuente.huellas)
            assertEquals(suMensaje, c.estado.value.error)
            dedo.esperarQueSeQuite()
            coVerify(timeout = 5_000) { dedo.sinc.pedirAhora("v1", true) }
        } finally {
            dedo.soltarLaLista()
        }
    }

    @Test fun `el rechazo de la cajita no suma intentos`() = runTest {
        val dedo = DedoDePrueba("v1")
        try {
            val c = tapadoCon(dedo)
            val mandar = dedo.conPinGuardado("4321")
            fuente.respuesta = RespuestaDelServidor.Mensaje(suMensaje, DedoAPin.HUELLA_PIN_VIEJO)

            repeat(3) { c.destapar(mandar.pin, mandar) }
            c.tic()

            assertEquals("Sin espera", 0, c.estado.value.esperaSegundos)
            assertEquals(0, fuente.intentos?.fallos ?: 0)
            assertEquals("La titular entra sin esperar", ResultadoDelDestape.ABIERTA, c.destapar("1234"))
        } finally {
            dedo.soltarLaLista()
        }
    }

    @Test fun `el corte por operaciones sin enviar no toca la cajita`() = runTest {
        // Codex r2 #13: la titular tiene operaciones sin enviar y otra persona pone su dedo. El SERVIDOR contesta el corte de hoy
        // (422 PIN_INCORRECTO): el PIN de la cajita sigue siendo suyo, así que ni se borra ni cuenta como PIN equivocado.
        fuente.sinEnviar = 2
        val dedo = DedoDePrueba("v1")
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("4321")
        fuente.respuesta = RespuestaDelServidor.Incorrecto

        repeat(3) { assertEquals(ResultadoDelDestape.SIGUE_TAPADA, c.destapar(mandar.pin, mandar)) }
        c.tic()

        assertEquals(List(3) { "4321" to false }, fuente.llamadas)
        assertEquals("Por ahora sólo entra Ana López: hay 2 operaciones sin enviar", c.estado.value.avisoDelRelevo)
        assertNull("el aviso del relevo ya está arriba: no se repite abajo", c.estado.value.error)
        assertEquals("No es un PIN equivocado: sin espera", 0, c.estado.value.esperaSegundos)
        assertEquals("4321", dedo.guardado())
        coVerify(exactly = 0) { dedo.sinc.pedirAhora(any(), any()) }
    }

    @Test fun `el dedo de la titular abre sin red`() = runTest {
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        fuente.enLinea = false

        assertEquals(ResultadoDelDestape.ABIERTA, c.destapar(mandar.pin, mandar))
        assertTrue("Sin red ni se pregunta: su verificador abre", fuente.llamadas.isEmpty())
    }

    @Test fun `con red, el dedo va primero al SERVIDOR con paraStaffVenueId y huellaRevision`() = runTest {
        // Codex plan-c-r3 #3: con red el SERVIDOR sabe si ese PIN guardado sigue siendo suyo; el verificador local no lo sabe.
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        fuente.respuesta = RespuestaDelServidor.Abierto(pinVersion = "sv-ana:3")

        assertEquals(ResultadoDelDestape.ABIERTA, c.destapar(mandar.pin, mandar))
        assertEquals("con la huella de la titular el SERVIDOR nunca releva", listOf("1234" to false), fuente.llamadas)
        assertEquals(listOf<HuellaDelPin?>(HuellaDelPin("sv-ana", "rev-a")), fuente.huellas)
    }

    @Test fun `con red, el dedo de la titular no prepara el relevo`() = runTest {
        // Con su huella el SERVIDOR nunca releva: contar lo sin enviar y preparar el relevo sólo la hacían esperar.
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        var lecturas = 0
        fuente.alLeerElRelevo = { lecturas++ }
        fuente.respuesta = RespuestaDelServidor.Abierto(pinVersion = "sv-ana:3")

        assertEquals(ResultadoDelDestape.ABIERTA, c.destapar(mandar.pin, mandar))

        assertEquals("no cuenta lo sin enviar", 0, lecturas)
        assertEquals("no prepara el relevo", 0, fuente.preparaciones)
    }

    @Test fun `con red y el SERVIDOR sin contestar, el dedo de la titular abre con su verificador`() = runTest {
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        fuente.respuesta = RespuestaDelServidor.SinRespuesta

        assertEquals(ResultadoDelDestape.ABIERTA, c.destapar(mandar.pin, mandar))
        assertEquals("Se preguntó primero", 1, fuente.llamadas.size)
    }

    @Test fun `sin respuesta, el dedo no abre si mientras esperaba la lista nueva quitó a la persona`() = runTest {
        // Codex windows r1 #2: la consulta se queda sin respuesta y mientras tanto la lista nueva quita a la titular (su huella se quitó
        // en el panel): el verificador local revisó un PIN que la cajita ya no tiene.
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        fuente.respuesta = RespuestaDelServidor.SinRespuesta
        fuente.alDestapar = { dedo.cajita.podar("v1", emptyMap()) }

        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, c.destapar(mandar.pin, mandar))
        assertEquals(suMensaje, c.estado.value.error)
        assertEquals("No es un PIN equivocado: sin espera", 0, c.estado.value.esperaSegundos)
    }

    @Test fun `sin respuesta, el dedo no abre si mientras esperaba cambió la versión del PIN`() = runTest {
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        fuente.respuesta = RespuestaDelServidor.SinRespuesta
        fuente.alDestapar = { fuente.pin = PinDeLaSesion(sid = "sid-1", version = "sv-ana:4", tienePin = true) }

        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, c.destapar(mandar.pin, mandar))
        assertEquals(suMensaje, c.estado.value.error)
    }

    @Test fun `sin red, el dedo no abre si la cajita ya no tiene ese PIN`() = runTest {
        val dedo = DedoDePrueba("v1", deAna)
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        fuente.enLinea = false
        dedo.cajita.podar("v1", emptyMap())   // la lista nueva llegó entre el dedo y abrir

        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, c.destapar(mandar.pin, mandar))
        assertEquals(suMensaje, c.estado.value.error)
    }

    @Test fun `el PIN de la cajita de otra persona nunca abre con el verificador de la titular`() = runTest {
        // Sin red, el dedo de OTRA persona no se revisa contra el verificador de la titular, aunque su PIN guardado coincida.
        val dedo = DedoDePrueba("v1")
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("1234")
        fuente.enLinea = false
        fuente.respuesta = RespuestaDelServidor.SinRespuesta

        assertEquals(ResultadoDelDestape.SIGUE_TAPADA, c.destapar(mandar.pin, mandar))
        assertEquals(NO_TE_CONOCE_SIN_INTERNET, c.estado.value.error)
    }

    @Test fun `401, 403, 429 y sin red no tocan la cajita`() = runTest {
        val dedo = DedoDePrueba("v1")
        val c = tapadoCon(dedo)
        val mandar = dedo.conPinGuardado("4321")
        for (r in listOf(
            RespuestaDelServidor.Mensaje("Tu sesión terminó. Vuelve a iniciar sesión."),   // 401
            RespuestaDelServidor.Mensaje("No puedes abrir la caja en este aparato."),       // 403
            RespuestaDelServidor.Mensaje("Demasiados intentos. Espera unos minutos."),      // 429
            RespuestaDelServidor.SinRespuesta,                                               // sin red o tiempo agotado
        )) {
            fuente.respuesta = r
            assertEquals(ResultadoDelDestape.SIGUE_TAPADA, c.destapar(mandar.pin, mandar))
        }

        assertEquals("4321", dedo.guardado())
        coVerify(exactly = 0) { dedo.sinc.pedirAhora(any(), any()) }
    }

    @Test
    fun `quieta cuenta desde el ultimo toque y con el candado apagado tambien (hz-9a208117-D1)`() = runTest {
        fuente.ajuste = fuente.ajuste.copy(prendido = false)
        ahora += 3_000
        candado.tic() // apagado reinicia el reposo cada segundo, pero nadie tocó
        assertTrue(candado.quietaPor(3_000))
        candado.actividad()
        ahora += 2_999
        assertFalse(candado.quietaPor(3_000))
        ahora += 1
        assertTrue(candado.quietaPor(3_000))
        candado.actividad(dedoPuesto = true)
        ahora += 60_000
        assertFalse("sigue con el dedo puesto", candado.quietaPor(3_000))
        candado.actividad(dedoPuesto = false)
        ahora += 3_000
        assertTrue(candado.quietaPor(3_000))
    }
}

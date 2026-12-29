package com.avoqado.pos.bloqueo

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.StoredVenue
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Bloqueo de pantalla con PIN (hz:5e806e4b, bloqueo-final.md · «Verificador local»). El verificador se ata a la persona, la sucursal
 * y el `sid` GUARDADO de la sesión (no a la generación en memoria) y a su `pinVersion`; «vigente» = su versión es la última que el
 * SERVIDOR dijo para ESA sesión.
 */
class VerificadorDePinTest {

    private val ana = SesionDelCandado(staffId = "ana", venueId = "v1", sid = "sid-1")

    /** Pocas vueltas en las pruebas de reglas: lo que se prueba aquí es a quién se ata, no el costo. */
    private fun verificador(pin: String = "1234", sesion: SesionDelCandado = ana, version: String = "sv-ana:3") =
        VerificadorDePin.crear(pin, sesion, version, vueltas = 1_000)

    @Test
    fun `P1 el PIN aprendido abre y otro PIN no`() {
        val v = verificador()
        assertTrue(v.coincide("1234"))
        assertFalse(v.coincide("4321"))
        assertFalse("El PIN nunca se guarda en claro", VerificadorDePin.escribir(v).contains("1234"))
    }

    @Test
    fun `P1 el de fabrica usa PBKDF2 con 15000 vueltas y sal aleatoria`() {
        // QA D2 en la D3: 120 000 vueltas tardaban ~1.5-2 s por intento (160 ms en una Mac); 15 000 ≈ 0.2 s en la D3.
        val a = VerificadorDePin.crear("1234", ana, "sv-ana:3")
        val b = VerificadorDePin.crear("1234", ana, "sv-ana:3")
        assertEquals(15_000, a.vueltas)
        assertTrue(a.coincide("1234"))
        assertTrue("Cada verificador lleva su propia sal", a.sal != b.sal && a.hash != b.hash)
    }

    @Test
    fun `P1 un verificador guardado antes del cambio sin el campo vueltas vale 120000 y sigue abriendo`() {
        // Codex bloqueo r4: antes 120 000 era el valor por defecto y no se escribía. Un registro armado a mano, como el que quedó en
        // los aparatos, sin `vueltas`.
        val conCampo = VerificadorDePin.escribir(VerificadorDePin.crear("1234", ana, "sv-ana:3", vueltas = 120_000))
        val sinCampo = conCampo.replace(Regex(""",?"vueltas":120000"""), "")
        assertFalse("El registro de prueba no trae el campo", sinCampo.contains("vueltas"))
        val leido = VerificadorDePin.leer(sinCampo)!!
        assertEquals(120_000, leido.vueltas)
        assertTrue("Sin red, el PIN correcto sigue abriendo", leido.coincide("1234"))
    }

    @Test
    fun `P1 al escribir siempre se guardan las vueltas`() {
        assertTrue(VerificadorDePin.escribir(VerificadorDePin.crear("1234", ana, "sv-ana:3")).contains("\"vueltas\":15000"))
    }

    @Test
    fun `P1 un verificador guardado con 120000 vueltas sigue abriendo`() {
        // Los que ya están en los aparatos guardan sus vueltas: siguen sirviendo hasta que se vuelvan a aprender.
        val viejo = VerificadorDePin.crear("1234", ana, "sv-ana:3", vueltas = 120_000)
        val leido = VerificadorDePin.leer(VerificadorDePin.escribir(viejo))!!
        assertEquals(120_000, leido.vueltas)
        assertTrue(leido.coincide("1234"))
        assertFalse(leido.coincide("4321"))
    }

    @Test
    fun `P1 version igual a la ultima de la sesion es vigente y una version nueva lo deja viejo`() {
        val v = verificador(version = "sv-ana:3")
        assertEquals(EstadoDelVerificador.VIGENTE, estadoDelVerificador(v, ana, "sv-ana:3"))
        assertEquals(EstadoDelVerificador.VIEJO, estadoDelVerificador(v, ana, "sv-ana:4"))
        // Borrar y volver a dar de alta a la persona cambia la fila aunque el contador empiece igual.
        assertEquals(EstadoDelVerificador.VIEJO, estadoDelVerificador(v, ana, "sv-ana-nueva:3"))
        // Si el SERVIDOR todavía no dijo nada para esta sesión, vale la versión con que se aprendió.
        assertEquals(EstadoDelVerificador.VIGENTE, estadoDelVerificador(v, ana, null))
    }

    @Test
    fun `P1 el verificador de otra sesion otra persona u otra sucursal no cuenta`() {
        val v = verificador()
        assertEquals(EstadoDelVerificador.NINGUNO, estadoDelVerificador(v, ana.copy(sid = "sid-2"), "sv-ana:3"))
        assertEquals(EstadoDelVerificador.NINGUNO, estadoDelVerificador(v, ana.copy(staffId = "lupita"), "sv-ana:3"))
        assertEquals(EstadoDelVerificador.NINGUNO, estadoDelVerificador(v, ana.copy(venueId = "v2"), "sv-ana:3"))
        assertEquals(EstadoDelVerificador.NINGUNO, estadoDelVerificador(null, ana, "sv-ana:3"))
        assertEquals(EstadoDelVerificador.NINGUNO, estadoDelVerificador(v, null, "sv-ana:3"))
    }

    @Test
    fun `P1 el sid sale del token y la renovacion lo conserva`() {
        val token = jwt("""{"sub":"ana","sid":"sid-1","v":1}""")
        val renovado = jwt("""{"sub":"ana","sid":"sid-1","v":1,"iat":999}""")
        assertEquals("sid-1", sidDelToken(token))
        assertEquals(sidDelToken(token), sidDelToken(renovado))
        assertNull("Un token legacy sin sid no arma el candado", sidDelToken(jwt("""{"sub":"ana"}""")))
        assertNull(sidDelToken("basura"))
        assertNull(sidDelToken(null))
    }

    // MARK: - En el almacén (SecureStorage)

    private fun almacen(): Pair<SecureStorage, MutableMap<String, String?>> = AlmacenDePrueba.nuevo()

    private fun conSesion(s: SecureStorage, values: MutableMap<String, String?>, sid: String = "sid-1") {
        values["userId"] = "ana"
        values["venueId"] = "v1"
        values["accessToken"] = jwt("""{"sub":"ana","sid":"$sid"}""")
        values["refreshToken"] = "r1"
        assertEquals(ana.copy(sid = sid), s.sesionDelCandado)
    }

    @Test
    fun `P1 la renovacion de llaves no borra el verificador`() {
        val (s, values) = almacen()
        conSesion(s, values)
        assertTrue(s.guardarVerificadorDePinSi(s.generacion, verificador()))
        s.updateTokens(jwt("""{"sub":"ana","sid":"sid-1","iat":2}"""), "r2")
        val sesion = s.sesionDelCandado
        assertEquals(EstadoDelVerificador.VIGENTE, estadoDelVerificador(s.verificadorDePin, sesion, s.pinDeLaSesion?.version))
    }

    @Test
    fun `P1 cerrar sesion y cambiar de sucursal borran el verificador`() {
        val (s, values) = almacen()
        conSesion(s, values)
        assertTrue(s.guardarVerificadorDePinSi(s.generacion, verificador()))
        s.clearSession()
        assertNull(s.verificadorDePin)

        conSesion(s, values)
        assertTrue(s.guardarVerificadorDePinSi(s.generacion, verificador()))
        s.switchVenue(StoredVenue(id = "v2", name = "Otra"))
        assertNull(s.verificadorDePin)
    }

    @Test
    fun `P1 aprender guarda tambien la version de la sesion y una respuesta de otra sesion no escribe`() {
        val (s, values) = almacen()
        conSesion(s, values)
        val sello = s.generacion
        assertTrue(s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:3")))
        assertEquals("sv-ana:3", s.pinDeLaSesion?.version)
        assertEquals(true, s.pinDeLaSesion?.tienePin)

        // Entra otra persona: lo que salió con la sesión anterior ya no escribe nada.
        s.saveLogin("lupita", "l@x", "Lupita", null, "v1", "Local", null, "CASHIER", jwt("""{"sub":"lupita","sid":"sid-9"}"""), "r9")
        assertFalse(s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:3")))
        assertFalse(s.guardarPinDeLaSesionSi(sello, "sv-ana:5", true))
        assertNull("El de la persona anterior no sobrevive al relevo", s.verificadorDePin)
    }

    @Test
    fun `P1 la huella de la sesion de hoy pone la version y otra sesion no la toca`() {
        val (s, values) = almacen()
        conSesion(s, values)
        val sello = s.generacion
        assertTrue(s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:3")))

        assertTrue(s.guardarPinDeLaSesionSi(sello, "sv-ana:4", null))
        assertEquals("sv-ana:4", s.pinDeLaSesion?.version)
        assertEquals("Omitido = se conserva", true, s.pinDeLaSesion?.tienePin)
        assertEquals(EstadoDelVerificador.VIEJO, estadoDelVerificador(s.verificadorDePin, s.sesionDelCandado, s.pinDeLaSesion?.version))
        assertNotNull("Una versión nueva no borra el verificador: queda viejo", s.verificadorDePin)

        assertFalse("Una respuesta que salió con otro sello no escribe", s.guardarPinDeLaSesionSi(sello - 1, "sv-ana:9", false))
        assertEquals("sv-ana:4", s.pinDeLaSesion?.version)
    }

    // Codex bloqueo r1 #1: manda la versión MÁS NUEVA conocida; lo que llega tarde con una más vieja no la regresa.

    @Test
    fun `P1 un Entrar confirmado con el PIN anterior que llega tarde no regresa la version`() {
        val (s, values) = almacen()
        conSesion(s, values)
        val sello = s.generacion
        assertTrue(s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:3")))
        // La ADMINISTRADORA cambia el PIN: la huella trae la versión nueva.
        assertTrue(s.guardarPinDeLaSesionSi(sello, "sv-ana:4", true))
        // Llega tarde la confirmación de «Entrar» que el SERVIDOR dio con el PIN anterior.
        s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:3"))
        assertEquals("sv-ana:4", s.pinDeLaSesion?.version)
        assertEquals(EstadoDelVerificador.VIEJO, estadoDelVerificador(s.verificadorDePin, s.sesionDelCandado, s.pinDeLaSesion?.version))
    }

    @Test
    fun `P1 un PIN quitado no revive con una confirmacion tardia`() {
        val (s, values) = almacen()
        conSesion(s, values)
        val sello = s.generacion
        assertTrue(s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:3")))
        assertTrue(s.guardarPinDeLaSesionSi(sello, "sv-ana:4", false))
        s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:3"))
        assertEquals("sv-ana:4", s.pinDeLaSesion?.version)
        assertEquals("Sigue sin PIN: el candado no se arma con el anterior", false, s.pinDeLaSesion?.tienePin)
    }

    @Test
    fun `P1 una huella tardia no regresa la version que ya se aprendio y el contador se compara como numero`() {
        val (s, values) = almacen()
        conSesion(s, values)
        val sello = s.generacion
        assertTrue(s.guardarVerificadorDePinSi(sello, verificador(version = "sv-ana:10")))
        s.guardarPinDeLaSesionSi(sello, "sv-ana:9", true)
        assertEquals("sv-ana:10", s.pinDeLaSesion?.version)
        assertEquals(EstadoDelVerificador.VIGENTE, estadoDelVerificador(s.verificadorDePin, s.sesionDelCandado, s.pinDeLaSesion?.version))
    }

    // Codex bloqueo r4: comparar la versión del PIN y abrir, dentro del mismo candado con que se guarda la versión.

    @Test
    fun `P1 con una version mas nueva guardada no se abre y comparar y abrir excluyen a quien guarda la version`() {
        val (s, values) = almacen()
        conSesion(s, values)
        val sello = s.generacion
        assertTrue(s.guardarPinDeLaSesionSi(sello, "sv-ana:4", true))
        var abrio = false
        assertFalse(s.siLaVersionDelPinSigue("sid-1", "sv-ana:3") { abrio = true })
        assertFalse(abrio)

        var huellaTermino = false
        assertTrue(
            s.siLaVersionDelPinSigue("sid-1", "sv-ana:4") {
                val huella = Thread { s.guardarPinDeLaSesionSi(sello, "sv-ana:5", true); huellaTermino = true }.apply { start() }
                huella.join(200)
                assertFalse("La huella espera a que se termine de abrir", huellaTermino)
            },
        )
    }

    /** Un [SecureStorage] sin Android: sus preferencias cifradas son un mapa en memoria (patrón de `SolicitudesDeTarjetaTest`). */
    object AlmacenDePrueba {
        /**
         * [escrituras]: cada escritura que llegaría al disco, en orden (un corte de corriente deja cualquiera de ellas). [fallaElCommit]: el
         * disco no aceptó un `commit` (devuelve false). [comoAndroid]: ahí la memoria ya cambió aunque el disco falle; en WINDOWS no cambia nada.
         * [applyTambienFalla]: con el disco lleno tampoco un `apply` cambia la memoria (`PreferenciasEnArchivo`, en WINDOWS).
         */
        fun nuevo(
            escrituras: MutableList<Map<String, String?>>? = null,
            fallaElCommit: () -> Boolean = { false },
            comoAndroid: Boolean = false,
            applyTambienFalla: () -> Boolean = { false },
        ): Pair<SecureStorage, MutableMap<String, String?>> {
            val values = mutableMapOf<String, String?>()
            fun preferencias(): SharedPreferences {
                val prefs = mockk<SharedPreferences>()
                every { prefs.getString(any(), any()) } answers { values[firstArg()] ?: secondArg() }
                every { prefs.getBoolean(any(), any()) } answers { values[firstArg()]?.toBooleanStrictOrNull() ?: secondArg() }
                every { prefs.contains(any()) } answers { values.containsKey(firstArg()) }
                every { prefs.edit() } answers {
                    val cambios = mutableMapOf<String, String?>()
                    val editor = mockk<SharedPreferences.Editor>(relaxed = true)
                    every { editor.putString(any(), any()) } answers { cambios[firstArg()] = secondArg(); editor }
                    every { editor.putBoolean(any(), any()) } answers { cambios[firstArg()] = secondArg<Boolean>().toString(); editor }
                    every { editor.remove(any()) } answers { cambios[firstArg()] = null; editor }
                    every { editor.commit() } answers {
                        val guardo = !fallaElCommit()
                        if (guardo || (comoAndroid && !applyTambienFalla())) { values.putAll(cambios); values.entries.removeIf { it.value == null } }
                        if (guardo) escrituras?.add(values.toMap())
                        guardo
                    }
                    every { editor.apply() } answers {
                        if (!(applyTambienFalla() && fallaElCommit())) {
                            values.putAll(cambios); values.entries.removeIf { it.value == null }; escrituras?.add(values.toMap())
                        }
                    }
                    editor
                }
                return prefs
            }
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val s = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, SecureStorage::class.java) as SecureStorage
            fun campo(nombre: String, valor: Any) { SecureStorage::class.java.getDeclaredField(nombre).apply { isAccessible = true }.set(s, valor) }
            campo("prefs", preferencias())
            // hz:66afeac5:D6: el archivo sin cifrar (sucursales, «Vendiendo») está en el mismo disco: su commit falla igual.
            // Sus escrituras van a la misma lista [escrituras], para ver en qué orden llega cada archivo al disco.
            val planos = mutableMapOf<String, String>()
            val cambiosPlanos = mutableMapOf<String, String?>()
            fun guardarPlanos() { cambiosPlanos.forEach { (llave, valor) -> if (valor == null) planos -= llave else planos[llave] = valor }; cambiosPlanos.clear() }
            val editorPlano = mockk<SharedPreferences.Editor>(relaxed = true)
            every { editorPlano.putString(any(), any()) } answers { cambiosPlanos[firstArg()] = secondArg(); editorPlano }
            every { editorPlano.remove(any()) } answers { cambiosPlanos[firstArg()] = null; editorPlano }
            every { editorPlano.apply() } answers { guardarPlanos() }
            every { editorPlano.commit() } answers {
                val guardo = !fallaElCommit()
                if (guardo) escrituras?.add(cambiosPlanos.toMap())
                if (guardo || comoAndroid) guardarPlanos()
                cambiosPlanos.clear()
                guardo
            }
            campo("plainPrefs", mockk<SharedPreferences>(relaxed = true) {
                every { edit() } returns editorPlano
                every { getString(any(), any()) } answers { planos[firstArg()] ?: secondArg() }
                every { all } answers { planos.toMap() }
            })
            campo("json", kotlinx.serialization.json.Json { ignoreUnknownKeys = true })
            campo("_sessionInvalidated", kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity = 1))
            return s to values
        }
    }

    companion object {
        fun jwt(payload: String): String {
            val enc = Base64.getUrlEncoder().withoutPadding()
            return enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." + enc.encodeToString(payload.toByteArray()) + ".firma"
        }
    }
}

package com.avoqado.pos.dactilar

import android.content.Context
import com.avoqado.pos.dactilar.EstadoDeLaLista.Bien
import com.avoqado.pos.dactilar.EstadoDeLaLista.NoSePudoGuardar
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** La lista de huellas de la sucursal en esta caja (hz:45c542ef:D1): se baja del SERVIDOR, se guarda y se compara contra ella. */
class HuellasDeLaSucursalTest {

    /**
     * Cada plantilla es un byte (su nombre) y el puntaje de (sonda, plantilla) sale de la tabla; 0 si no está. Anota con qué
     * plantillas se comparó, y una lista de nombres hace que esa comparación truene (una plantilla dañada).
     */
    private class ComparadorDeTabla(private val tabla: Map<Pair<Int, Int>, Double> = emptyMap()) : ComparadorDeHuellas {
        val comparadas = mutableListOf<Int>()
        var truenan = emptySet<Int>()
        /** Cuántas veces se preparó una sonda. */
        var preparadas = 0
        override fun plantilla(img: ImagenDeHuella): ByteArray = error("no se usa")
        override fun contra(sonda: ByteArray): (ByteArray) -> Double {
            preparadas++
            return { b ->
                comparadas += b[0].toInt()
                if (b[0].toInt() in truenan) error("plantilla dañada")
                tabla[sonda[0].toInt() to b[0].toInt()] ?: 0.0
            }
        }
    }

    private val almacen = AlmacenEnMemoria()
    private val cajita = CajitaDePines(almacen)
    private val venue = "venue-1"
    private val sonda = byteArrayOf(9)

    private fun huellas(comparador: ComparadorDeHuellas = ComparadorDeTabla(), con: AlmacenDactilar = almacen) =
        HuellasDeLaSucursal(con, comparador, CajitaDePines(con))

    /** Una plantilla de prueba: un solo byte, en base64 como la manda el SERVIDOR. */
    private fun p(n: Int) = Base64.getEncoder().encodeToString(byteArrayOf(n.toByte()))

    private fun huella(
        id: String,
        plantillas: List<Int> = listOf(1),
        revision: String = "rev-$id",
        formato: String = ParametrosDactilares.FORMATO,
    ) = HuellaDeLaSucursal("sv-$id", "st-$id", "Persona $id", "CASHIER", revision, formato, plantillas.map(::p))

    private fun HuellasDeLaSucursal.guardar(vararg lista: HuellaDeLaSucursal, version: Int = 1, venueId: String = venue) =
        reemplazar(venueId, version, lista.toList(), lista.size, almacen.epoca())

    // -- identificar --

    @Test fun `la sonda se prepara una vez por dedo, no por cada plantilla`() {
        // Revisión final I2: con SourceAFIS, preparar la sonda (y leer la plantilla) por cada par costaba 1–6 s con 500 personas.
        val c = ComparadorDeTabla(mapOf((9 to 1) to 85.0))
        val h = huellas(c)
        h.guardar(huella("a", listOf(1, 2, 3)), huella("b", listOf(4, 5, 6)))

        h.identificar(venue, sonda)

        assertEquals(1, c.preparadas)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), c.comparadas)
    }

    @Test fun `reconoce con el mejor puntaje y margen`() {
        val h = huellas(ComparadorDeTabla(mapOf((9 to 1) to 85.0, (9 to 2) to 60.0, (9 to 3) to 20.0)))
        h.guardar(huella("a", listOf(1)), huella("b", listOf(2)), huella("c", listOf(3)))

        val r = h.identificar(venue, sonda)

        assertEquals("sv-a", (r as Identificacion.Persona).huella.staffVenueId)
    }

    @Test fun `el puntaje de una persona es el maximo contra sus plantillas`() {
        val h = huellas(ComparadorDeTabla(mapOf((9 to 1) to 10.0, (9 to 2) to 90.0, (9 to 3) to 40.0)))
        h.guardar(huella("a", listOf(1, 2)), huella("b", listOf(3)))

        assertEquals("sv-a", (h.identificar(venue, sonda) as Identificacion.Persona).huella.staffVenueId)
    }

    @Test fun `bajo el umbral no reconoce`() {
        val h = huellas(ComparadorDeTabla(mapOf((9 to 1) to ParametrosDactilares.UMBRAL_IDENTIFICAR - 0.1)))
        h.guardar(huella("a", listOf(1)))

        assertEquals(Identificacion.NoReconocida, h.identificar(venue, sonda))
    }

    @Test fun `justo en el umbral reconoce, y justo con el margen tambien`() {
        val solo = huellas(ComparadorDeTabla(mapOf((9 to 1) to ParametrosDactilares.UMBRAL_IDENTIFICAR)))
        solo.guardar(huella("a", listOf(1)))
        assertTrue(solo.identificar(venue, sonda) is Identificacion.Persona)

        val conMargen = huellas(
            ComparadorDeTabla(mapOf((9 to 1) to 90.0, (9 to 2) to 90.0 - ParametrosDactilares.MARGEN_SOBRE_EL_SEGUNDO)),
            con = AlmacenEnMemoria(),
        )
        conMargen.reemplazar(venue, 1, listOf(huella("a", listOf(1)), huella("b", listOf(2))), 2, 0L)
        assertEquals("sv-a", (conMargen.identificar(venue, sonda) as Identificacion.Persona).huella.staffVenueId)
    }

    @Test fun `dos parecidas es empate`() {
        val h = huellas(ComparadorDeTabla(mapOf((9 to 1) to 80.0, (9 to 2) to 75.0)))
        h.guardar(huella("a", listOf(1)), huella("b", listOf(2)))

        assertEquals(Identificacion.Empate, h.identificar(venue, sonda))
    }

    @Test fun `la segunda bajo el umbral pero pegada a la primera no es una persona segura`() {
        // 45 contra 38 (umbral 40): la primera pasa el umbral, la segunda no, pero ni 10 puntos de margen. Una huella que se parece a dos
        // personas no escribe el PIN de ninguna: se pide el PIN (el desempate es del texto del plan: «le saca ≥ margen al segundo»).
        val h = huellas(ComparadorDeTabla(mapOf((9 to 1) to 45.0, (9 to 2) to 38.0)))
        h.guardar(huella("a", listOf(1)), huella("b", listOf(2)))

        assertEquals(Identificacion.NoReconocida, h.identificar(venue, sonda))
    }

    @Test fun `una lista vacia o sin lista no reconoce a nadie`() {
        val h = huellas()
        assertEquals(Identificacion.NoReconocida, h.identificar(venue, sonda))

        h.guardar(huella("a"))
        assertEquals(Identificacion.NoReconocida, h.identificar("venue-sin-lista", sonda))
    }

    @Test fun `solo compara la sucursal`() {
        val comparador = ComparadorDeTabla(mapOf((9 to 1) to 85.0, (9 to 7) to 99.0))
        val h = huellas(comparador)
        h.guardar(huella("a", listOf(1)), venueId = "venue-1")
        h.guardar(huella("z", listOf(7)), venueId = "venue-2")

        val r = h.identificar("venue-1", sonda)

        assertEquals("sv-a", (r as Identificacion.Persona).huella.staffVenueId)
        assertEquals("nunca se compara con la lista de otra sucursal", listOf(1), comparador.comparadas)
    }

    @Test fun `una plantilla dañada no tumba la identificacion ni a las demas`() {
        val comparador = ComparadorDeTabla(mapOf((9 to 2) to 90.0)).apply { truenan = setOf(1) }
        val h = huellas(comparador)
        h.guardar(huella("a", listOf(1)), huella("b", listOf(2)))

        assertEquals("sv-b", (h.identificar(venue, sonda) as Identificacion.Persona).huella.staffVenueId)

        comparador.truenan = setOf(1, 2)
        assertEquals(Identificacion.NoReconocida, h.identificar(venue, sonda))
    }

    // -- reemplazar --

    @Test fun `reemplazar guarda la lista y su version en una sola escritura`() {
        val h = huellas()
        val antes = almacen.escrituras

        assertTrue(h.guardar(huella("a"), huella("b"), version = 4))

        assertEquals(listOf("sv-a", "sv-b"), h.de(venue).map { it.staffVenueId })
        assertEquals(4, h.version(venue))
        assertEquals("la lista y la versión van juntas: una llave, una escritura (más la poda de la cajita, que no tenía nada)", antes + 1, almacen.escrituras)
        assertEquals(setOf(LlavesDactilares.lista(venue)), almacen.datos.keys)
    }

    @Test fun `reemplazar con version vieja o igual no escribe`() {
        val h = huellas()
        h.guardar(huella("a"), version = 5)
        val escrituras = almacen.escrituras

        assertFalse(h.guardar(huella("b"), version = 5))
        assertFalse(h.guardar(huella("b"), version = 4))

        assertEquals(escrituras, almacen.escrituras)
        assertEquals(listOf("sv-a"), h.de(venue).map { it.staffVenueId })
        assertEquals(5, h.version(venue))
    }

    @Test fun `reemplazar con total distinto no escribe ni poda`() {
        val h = huellas()
        cajita.guardarSiEsSuyo(venue, huella("z"), "1234", QuienEntro.Staff("st-z"), almacen.epoca())
        val escrituras = almacen.escrituras

        // El SERVIDOR cuenta una plantilla que no pudo descifrar: total 3, llegaron 2. Sellar eso sería una lista incompleta al día.
        assertFalse(h.reemplazar(venue, 1, listOf(huella("a"), huella("b")), 3, almacen.epoca()))

        assertEquals(escrituras, almacen.escrituras)
        assertEquals(0, h.version(venue))
        assertEquals("1234", cajita.pinDe(venue, "sv-z", "rev-z"))
    }

    @Test fun `reemplazar con otra epoca no escribe`() {
        val h = huellas()
        val epoca = almacen.epoca()
        almacen.vaciar()   // se cerró la sesión del aparato mientras bajaba la lista

        assertFalse(h.reemplazar(venue, 1, listOf(huella("a")), 1, epoca))

        assertEquals(emptyMap<String, String>(), almacen.datos)
        assertEquals(0, h.version(venue))
        assertEquals(emptyList<HuellaDeLaSucursal>(), h.de(venue))
    }

    @Test fun `reemplazar salta lo que no se puede leer y lo cuenta sin decir su contenido`() {
        val h = huellas()
        val malas = listOf(
            huella("formato", formato = "otro-formato-1"),
            huella("base64").copy(plantillas = listOf("esto no es base64 ###")),
            huella("sinPlantillas").copy(plantillas = emptyList()),
            huella("vacia").copy(plantillas = listOf("")),
        )

        assertTrue(h.reemplazar(venue, 2, listOf(huella("a")) + malas, 5, almacen.epoca()))

        assertEquals(listOf("sv-a"), h.de(venue).map { it.staffVenueId })
        assertEquals(2, h.version(venue))
        assertFalse("lo saltado no se guarda", almacen.datos.values.any { "otro-formato-1" in it || "###" in it })
    }

    @Test fun `reemplazar poda la cajita - otra revision o ya no esta`() {
        val h = huellas()
        val e = almacen.epoca()
        cajita.guardarSiEsSuyo(venue, huella("a"), "1111", QuienEntro.Staff("st-a"), e)
        cajita.guardarSiEsSuyo(venue, huella("b"), "2222", QuienEntro.Staff("st-b"), e)
        cajita.guardarSiEsSuyo(venue, huella("c"), "3333", QuienEntro.Staff("st-c"), e)

        h.guardar(huella("a"), huella("b", revision = "rev-b-nueva"), version = 3)   // b volvió a registrar su dedo; c ya no está

        assertEquals("1111", cajita.pinDe(venue, "sv-a", "rev-a"))
        assertNull(cajita.pinDe(venue, "sv-b", "rev-b"))
        assertNull(cajita.pinDe(venue, "sv-b", "rev-b-nueva"))
        assertNull(cajita.pinDe(venue, "sv-c", "rev-c"))
    }

    // -- el disco que no guarda --

    @Test fun `con el almacen que no guarda la lista queda vacia y el estado lo dice`() {
        val h = huellas()
        h.guardar(huella("a"), version = 1)
        assertEquals(Bien, h.estado.value)
        almacen.guarda = false

        val guardo = h.guardar(huella("a"), huella("b"), version = 2)   // sin excepción hacia nadie

        assertFalse(guardo)
        assertEquals(NoSePudoGuardar, h.estado.value)
        assertEquals("la lista en memoria queda vacía: nadie entra con el dedo", emptyList<HuellaDeLaSucursal>(), h.de(venue))
        assertEquals("y sin versión, para que la siguiente descarga baje todo", 0, h.version(venue))
        assertEquals(Identificacion.NoReconocida, h.identificar(venue, sonda))
    }

    @Test fun `cuando el disco vuelve a guardar, el estado vuelve a Bien`() {
        val h = huellas()
        almacen.guarda = false
        h.guardar(huella("a"))
        assertEquals(NoSePudoGuardar, h.estado.value)

        almacen.guarda = true
        assertTrue(h.guardar(huella("a")))

        assertEquals(Bien, h.estado.value)
        assertEquals(listOf("sv-a"), h.de(venue).map { it.staffVenueId })
    }

    @Test fun `un almacen que lanza no lanza hacia los teclados`() {
        val roto = object : AlmacenDactilar {
            override fun leer(llave: String): String? = error("DPAPI no puede leer")
            override fun escribir(llave: String, valor: String?): Boolean = error("DPAPI no puede escribir")
            override fun epoca(): Long = error("DPAPI no puede leer")
            override fun vaciar() = error("DPAPI no puede escribir")
        }
        val h = HuellasDeLaSucursal(roto, ComparadorDeTabla(), CajitaDePines(roto))

        assertEquals(emptyList<HuellaDeLaSucursal>(), h.de(venue))
        assertEquals(0, h.version(venue))
        assertEquals(Identificacion.NoReconocida, h.identificar(venue, sonda))
        assertFalse(h.reemplazar(venue, 1, listOf(huella("a")), 1, 0L))
        assertEquals(NoSePudoGuardar, h.estado.value)
    }

    @Test fun `una lista guardada ilegible es una lista vacia, y se puede reemplazar`() {
        almacen.datos[LlavesDactilares.lista(venue)] = "{esto no es la lista"
        val h = huellas()

        assertEquals(0, h.version(venue))
        assertEquals(emptyList<HuellaDeLaSucursal>(), h.de(venue))
        assertTrue(h.guardar(huella("a"), version = 1))
        assertEquals(listOf("sv-a"), h.de(venue).map { it.staffVenueId })
    }

    // -- arranque, vaciado y foto --

    @Test fun `al abrir la caja usa la lista guardada, sin red`() {
        huellas().guardar(huella("a"), huella("b", listOf(2, 3)), version = 7)

        val alAbrir = huellas(ComparadorDeTabla(mapOf((9 to 3) to 88.0)))

        assertEquals(7, alAbrir.version(venue))
        assertEquals(listOf("sv-a", "sv-b"), alAbrir.de(venue).map { it.staffVenueId })
        assertEquals("sv-b", (alAbrir.identificar(venue, sonda) as Identificacion.Persona).huella.staffVenueId)
    }

    @Test fun `vaciar el almacen suelta la lista que estaba en memoria`() {
        val h = huellas()
        h.guardar(huella("a"), version = 3)
        assertEquals(3, h.version(venue))

        almacen.vaciar()   // HUELLA_APARATO, otra sucursal o terminó la sesión del aparato

        assertEquals(0, h.version(venue))
        assertEquals(emptyList<HuellaDeLaSucursal>(), h.de(venue))
        assertEquals(Identificacion.NoReconocida, h.identificar(venue, sonda))
        assertTrue("y una lista nueva sí entra, con la época nueva", h.reemplazar(venue, 1, listOf(huella("b")), 1, almacen.epoca()))
    }

    @Test fun `vaciar apaga el aviso de que no se pudo guardar`() {
        val h = huellas()
        almacen.guarda = false
        h.guardar(huella("a"))
        assertEquals(NoSePudoGuardar, h.estado.value)

        almacen.vaciar()
        h.version(venue)   // el siguiente que mira la lista ve la época nueva

        assertEquals(Bien, h.estado.value)
    }

    @Test fun `la foto trae la version y la lista juntas`() {
        val h = huellas()
        assertEquals(FotoDeLaLista(0, emptyList()), h.foto(venue))

        h.guardar(huella("a"), version = 3)
        val foto = h.foto(venue)
        h.guardar(huella("a"), huella("b"), version = 4)   // la lista cambió después de sacar la foto

        assertEquals(3, foto.version)
        assertEquals(listOf("sv-a"), foto.huellas.map { it.staffVenueId })
        assertEquals(4, h.foto(venue).version)
        assertEquals(listOf("sv-a", "sv-b"), h.foto(venue).huellas.map { it.staffVenueId })
    }

    // -- el almacén real que no se puede abrir, o que no se dejó vaciar --

    @Test fun `un vaciado que no llego al disco no deja volver la lista vieja, ni su PIN, y el aviso lo dice`() {
        val p = PreferenciasFalsas().apply { restauraAlFallar = true }   // WINDOWS: la memoria vuelve a lo anterior al fallar
        val real = AlmacenDactilarCifrado { p.prefs }
        val h = HuellasDeLaSucursal(real, ComparadorDeTabla(mapOf((9 to 1) to 85.0)), CajitaDePines(real))
        val laCajita = CajitaDePines(real)
        assertTrue(h.reemplazar(venue, 3, listOf(huella("a", listOf(1))), 1, real.epoca()))
        laCajita.guardarSiEsSuyo(venue, huella("a"), "1234", QuienEntro.Staff("st-a"), real.epoca())
        real.escribir(LlavesDactilares.caja(venue), "secreto")
        assertTrue(h.identificar(venue, sonda) is Identificacion.Persona)
        p.commitFalla = true

        real.vaciar()   // se cerró la sesión del aparato, y el disco no contesta

        assertEquals(emptyList<HuellaDeLaSucursal>(), h.de(venue))
        assertEquals(0, h.version(venue))
        assertEquals("la caja ya no reconoce dedos", Identificacion.NoReconocida, h.identificar(venue, sonda))
        assertNull("ni escribe el PIN de nadie", laCajita.pinDe(venue, "sv-a", "rev-a"))
        assertEquals("el secreto de la caja no se vacía", "secreto", real.leer(LlavesDactilares.caja(venue)))
        assertEquals("y «Lector de huellas» no dice que todo está bien", NoSePudoGuardar, h.estado.value)
        assertFalse("sin disco no se guarda otra lista", h.reemplazar(venue, 4, listOf(huella("b", listOf(1))), 1, real.epoca()))
        assertEquals(NoSePudoGuardar, h.estado.value)

        p.commitFalla = false   // el disco vuelve
        assertTrue(h.reemplazar(venue, 1, listOf(huella("b", listOf(1))), 1, real.epoca()))

        assertEquals(Bien, h.estado.value)
        assertEquals(listOf("sv-b"), h.de(venue).map { it.staffVenueId })
        assertNull("lo viejo se terminó de borrar al volver el disco", laCajita.pinDe(venue, "sv-a", "rev-a"))
        assertNull(AlmacenDactilarCifrado { p.reiniciar().prefs }.leer(LlavesDactilares.pines(venue)))
        assertEquals("menos el secreto de la caja", "secreto", AlmacenDactilarCifrado { p.reiniciar().prefs }.leer(LlavesDactilares.caja(venue)))
    }

    @Test fun `un almacen que no abre dice que no se pudo guardar, y cuando abre vuelve todo a la normalidad`() {
        var t = 0L
        var fallaAlAbrir = true
        val p = PreferenciasFalsas()
        val real = AlmacenDactilarCifrado(ahora = { t }) { if (fallaAlAbrir) error("el antivirus tiene el archivo") else p.prefs }
        val h = HuellasDeLaSucursal(real, ComparadorDeTabla(), CajitaDePines(real))

        assertEquals(emptyList<HuellaDeLaSucursal>(), h.de(venue))
        assertEquals("no se queda en «Bien» ni ofrece activar la caja de nuevo", NoSePudoGuardar, h.estado.value)
        assertFalse(h.reemplazar(venue, 1, listOf(huella("a")), 1, real.epoca()))
        assertEquals(NoSePudoGuardar, h.estado.value)

        fallaAlAbrir = false
        t = AlmacenDactilarCifrado.PAUSA_TRAS_FALLAR_AL_ABRIR_MS
        assertTrue("sin reiniciar la app", h.reemplazar(venue, 1, listOf(huella("a")), 1, real.epoca()))

        assertEquals(Bien, h.estado.value)
        assertEquals(listOf("sv-a"), h.de(venue).map { it.staffVenueId })
    }

    @Test fun `si el almacen vuelve a abrir con una lista ya guardada, el aviso se apaga y la usa`() {
        val p = PreferenciasFalsas()
        val primero = AlmacenDactilarCifrado { p.prefs }
        HuellasDeLaSucursal(primero, ComparadorDeTabla(), CajitaDePines(primero)).reemplazar(venue, 2, listOf(huella("a")), 1, primero.epoca())
        var t = 0L
        var fallaAlAbrir = true
        val real = AlmacenDactilarCifrado(ahora = { t }) { if (fallaAlAbrir) error("ocupado") else p.reiniciar().prefs }
        val h = HuellasDeLaSucursal(real, ComparadorDeTabla(), CajitaDePines(real))
        assertEquals(0, h.version(venue))
        assertEquals(NoSePudoGuardar, h.estado.value)

        fallaAlAbrir = false
        t = AlmacenDactilarCifrado.PAUSA_TRAS_FALLAR_AL_ABRIR_MS

        assertEquals(2, h.version(venue))
        assertEquals(Bien, h.estado.value)
    }

    @Test fun `un guardado que falla en WINDOWS, con la memoria restaurada, deja la lista vacia y avisa`() {
        val p = PreferenciasFalsas().apply { restauraAlFallar = true }
        val real = AlmacenDactilarCifrado { p.prefs }
        val h = HuellasDeLaSucursal(real, ComparadorDeTabla(), CajitaDePines(real))
        assertTrue(h.reemplazar(venue, 1, listOf(huella("a")), 1, real.epoca()))
        p.commitFalla = true

        assertFalse(h.reemplazar(venue, 2, listOf(huella("a"), huella("b")), 2, real.epoca()))

        assertEquals(NoSePudoGuardar, h.estado.value)
        assertEquals(emptyList<HuellaDeLaSucursal>(), h.de(venue))
        assertEquals(0, h.version(venue))
    }

    // -- lo que no se imprime --

    @Test fun `ni la huella, ni la foto, ni la persona reconocida imprimen plantillas ni nombres`() {
        val h = huella("a").copy(nombre = "Nombre Secreto", plantillas = listOf("PLANTILLA_SECRETA_XYZ"))
        val impresos = listOf(h.toString(), FotoDeLaLista(3, listOf(h)).toString(), Identificacion.Persona(h).toString(), listOf(h).toString())

        impresos.forEach { assertFalse(it, "PLANTILLA_SECRETA" in it || "Nombre Secreto" in it) }
        assertEquals("FotoDeLaLista(version=3, huellas=1)", FotoDeLaLista(3, listOf(h)).toString())
        assertEquals("Persona(staffVenueId=sv-a)", Identificacion.Persona(h).toString())
        assertEquals("HuellaDeLaSucursal(staffVenueId=sv-a, revision=rev-a, formato=${ParametrosDactilares.FORMATO}, plantillas=1)", h.toString())
    }

    // -- saveLogin y cambiar de usuario --

    @Test fun `la cajita y la lista sobreviven a saveLogin y a cambiar de usuario`() {
        val disco = DiscoFalso()
        val del = AlmacenDactilarCifrado.deContexto(mockk<Context>(relaxed = true)) { _, nombre -> disco.abrir(nombre) }
        val h = HuellasDeLaSucursal(del, ComparadorDeTabla(), CajitaDePines(del))
        val cajitaReal = CajitaDePines(del)
        assertTrue(h.reemplazar(venue, 1, listOf(huella("a")), 1, del.epoca()))
        cajitaReal.guardarSiEsSuyo(venue, huella("a"), "1234", QuienEntro.Staff("st-a"), del.epoca())

        // Entra otra persona: `saveLogin` guarda su sesión y cambiar de usuario cierra la anterior. Los dos pasan por el archivo
        // de la sesión (`avoqado_secure_prefs`), nunca por el del aparato.
        val sesion = disco.abrir("avoqado_secure_prefs")
        sesion.edit().clear().putString("accessToken", "token-de-la-otra-persona").commit()

        assertEquals(setOf("avoqado_dactilar", "avoqado_secure_prefs"), disco.abiertos.toSet())
        assertEquals(listOf("sv-a"), h.de(venue).map { it.staffVenueId })
        assertEquals("1234", cajitaReal.pinDe(venue, "sv-a", "rev-a"))
        assertEquals(del.epoca(), AlmacenDactilarCifrado.deContexto(mockk<Context>(relaxed = true)) { _, n -> disco.abrir(n) }.epoca())
    }
}

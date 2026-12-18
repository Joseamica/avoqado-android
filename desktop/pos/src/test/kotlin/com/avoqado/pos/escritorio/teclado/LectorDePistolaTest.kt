package com.avoqado.pos.escritorio.teclado

import com.avoqado.pos.pos.presentation.scanner.BuscadorConElCursor
import java.awt.Component
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * La pistola de códigos en Windows (caso real: La Galeterie, 7-oct — el vale salía bien y la caja «no lo leía»).
 * Ante Windows la pistola ES el teclado: mismo aparato, sin deviceId. Lo que la separa es el ritmo, y como no se puede
 * saber de quién es una tecla hasta ver la siguiente, las teclas se RETIENEN un instante y se DEVUELVEN en orden si no
 * eran de la pistola. Lo que estas pruebas cuidan: la persona nunca pierde una tecla, y el código nunca llega a medias.
 */
class LectorDePistolaTest {
    private val origen = object : Component() {}
    private val reenviadas = mutableListOf<KeyEvent>()
    private val codigos = mutableListOf<String>()
    private val pendientes = mutableListOf<() -> Unit>()
    private val lector = LectorDePistola(
        reenviar = { reenviadas += it },
        emitir = { codigos += it },
        programar = { _, f -> pendientes += f },
    )

    /** Lo que un temporizador de Swing haría al vencer: corre lo programado (lo viejo no debe hacer nada). */
    private fun vencenLosTemporizadores() { val l = pendientes.toList(); pendientes.clear(); l.forEach { it() } }

    private fun codigoDe(c: Char): Int = when {
        c.isDigit() -> KeyEvent.VK_0 + (c - '0')
        c.isLetter() -> KeyEvent.VK_A + (c.uppercaseChar() - 'A')
        c == '\n' -> KeyEvent.VK_ENTER
        c == '\t' -> KeyEvent.VK_TAB
        c == '-' -> KeyEvent.VK_MINUS
        else -> KeyEvent.VK_UNDEFINED
    }

    /** Las tres que manda Windows por cada tecla que escribe: abajo, el carácter y arriba. */
    private fun tecla(c: Char, ms: Long, mods: Int = 0): List<KeyEvent> = listOf(
        KeyEvent(origen, KeyEvent.KEY_PRESSED, ms, mods, codigoDe(c), c),
        KeyEvent(origen, KeyEvent.KEY_TYPED, ms, mods, KeyEvent.VK_UNDEFINED, c),
        KeyEvent(origen, KeyEvent.KEY_RELEASED, ms + 2, mods, codigoDe(c), c),
    )

    /** @return lo que contestó el lector por cada evento: true = no siguió su camino (todavía). */
    private fun mandar(eventos: List<KeyEvent>, escribiendo: Boolean = false): List<Boolean> =
        eventos.map { lector.procesar(it, escribiendo) }

    /** Una pistola: un carácter cada 8 ms y Enter al final. */
    private fun pistola(texto: String, desdeMs: Long = 1_000, fin: Char = '\n'): List<KeyEvent> =
        (texto + fin).flatMapIndexed { i, c -> tecla(c, desdeMs + i * 8L) }

    /**
     * Como llega a Windows lo que manda SendKeys (y una pistola lenta): cada mayúscula es Shift↓ letra↓ letra↑ Shift↑, un evento
     * por cada salto del reloj ([pasoMs]). Medido el 2-nov en la Alienware: con SendKeys, 62-64 ms entre dos mayúsculas, 47 al pasar
     * de una mayúscula a otra cosa y 31 entre dos números. Con [shiftAntes], la pistola suelta el Shift antes que la letra.
     */
    private fun conShift(texto: String, desdeMs: Long = 1_000, pasoMs: Long = 16, shiftAntes: Boolean = false): List<KeyEvent> {
        var ms = desdeMs
        fun paso() = ms.also { ms += pasoMs }
        fun shift(id: Int) = KeyEvent(origen, id, paso(), if (id == KeyEvent.KEY_PRESSED) InputEvent.SHIFT_DOWN_MASK else 0, KeyEvent.VK_SHIFT, KeyEvent.CHAR_UNDEFINED)
        return texto.flatMap { c ->
            val mods = if (c.isUpperCase()) InputEvent.SHIFT_DOWN_MASK else 0
            buildList {
                if (c.isUpperCase()) add(shift(KeyEvent.KEY_PRESSED))
                val abajo = paso()
                add(KeyEvent(origen, KeyEvent.KEY_PRESSED, abajo, mods, codigoDe(c), c))
                add(KeyEvent(origen, KeyEvent.KEY_TYPED, abajo, mods, KeyEvent.VK_UNDEFINED, c))
                if (c.isUpperCase() && shiftAntes) add(shift(KeyEvent.KEY_RELEASED))
                add(KeyEvent(origen, KeyEvent.KEY_RELEASED, paso(), mods, codigoDe(c), c))
                if (c.isUpperCase() && !shiftAntes) add(shift(KeyEvent.KEY_RELEASED))
            }
        }
    }

    @Test fun `P1 un codigo con mayusculas al ritmo de Windows llega entero`() {
        // Visto el 1-nov en la Alienware: «PIZZAS-001» + Enter sólo captaba «S-001», y P-I-Z-Z-A le caían a la pantalla.
        mandar(conShift("PIZZAS-001\n"))

        assertEquals(listOf("PIZZAS-001"), codigos)
        assertTrue(reenviadas.isEmpty(), "ninguna letra del código llega a la pantalla")
    }

    @Test fun `P1 la pistola entrega cualquier forma de codigo a cualquier ritmo prometido`() {
        // La pasada completa de la familia (Codex r1 y r2): 2 a 16 ms por evento, soltando el Shift antes o después de la letra. 16 ms
        // es lo que se promete: medido en Windows real (Alienware, 3-nov), a 20 ms el reloj ya parte «S-» y sale «-004», como antes.
        val formas = listOf("PIZZAS-001", "AB12", "abc-DEF", "A1B2C3", "aBcD", "ABCDEFGHIJ", "9040586673", "a-Z-a-Z")
        var desde = 1_000L
        for (paso in listOf(2L, 8L, 16L)) for (shiftAntes in listOf(false, true)) for (forma in formas) {
            codigos.clear()
            desde += 10_000
            mandar(conShift(forma + "\n", desdeMs = desde, pasoMs = paso, shiftAntes = shiftAntes))
            assertEquals(listOf(forma), codigos, "«$forma» a $paso ms por evento, shiftAntes=$shiftAntes")
        }
        assertTrue(reenviadas.isEmpty(), "ninguna tecla de una lectura llega a la pantalla")
    }

    /** Una persona: una letra cada [cadaMs] y Enter [enterMs] después de la última. Las mayúsculas, con Shift sostenido o uno por letra. */
    private fun persona(texto: String, cadaMs: Long, enterMs: Long, shiftPorLetra: Boolean, desdeMs: Long): Pair<List<KeyEvent>, List<KeyEvent>> {
        fun shift(id: Int, ms: Long) = KeyEvent(origen, id, ms, if (id == KeyEvent.KEY_PRESSED) InputEvent.SHIFT_DOWN_MASK else 0, KeyEvent.VK_SHIFT, KeyEvent.CHAR_UNDEFINED)
        val letras = mutableListOf<KeyEvent>()
        val todas = mutableListOf<KeyEvent>()
        texto.forEachIndexed { i, c ->
            val ms = desdeMs + i * cadaMs
            val mods = if (c.isUpperCase()) InputEvent.SHIFT_DOWN_MASK else 0
            val siguienteEsMayuscula = texto.getOrNull(i + 1)?.isUpperCase() == true
            if (c.isUpperCase() && (shiftPorLetra || texto.getOrNull(i - 1)?.isUpperCase() != true)) todas += shift(KeyEvent.KEY_PRESSED, ms - 10)
            val eventos = tecla(c, ms, mods)
            letras += eventos
            todas += eventos
            if (c.isUpperCase() && (shiftPorLetra || !siguienteEsMayuscula)) todas += shift(KeyEvent.KEY_RELEASED, ms + 5)
        }
        todas += tecla('\n', desdeMs + (texto.length - 1) * cadaMs + enterMs)
        return letras to todas
    }

    @Test fun `P1 una persona nunca se vuelve pistola ni pierde una tecla`() {
        // Cada tecla a 61 ms o más (a 60 ya era una ráfaga antes de este cambio) y un Enter tan pegado como 10 ms, con las dos manos.
        var desde = 1_000L
        val conSostenido = listOf(61L, 80L, 100L, 150L, 300L)
        val porLetra = listOf(100L, 150L, 300L) // bajar y subir el Shift en cada letra no se puede hacer más rápido
        for (texto in listOf("Hola", "HOLA", "hola", "HoLa", "A1B2", "1234")) {
            for (porCadaLetra in listOf(false, true)) for (cada in if (porCadaLetra) porLetra else conSostenido) for (enter in listOf(10L, 40L, 60L, 100L)) {
                codigos.clear(); reenviadas.clear(); pendientes.clear()
                desde += 10_000
                val (letras, todas) = persona(texto, cada, enter, porCadaLetra, desde)
                mandar(todas)
                vencenLosTemporizadores()
                val caso = "«$texto» cada $cada ms, Enter a $enter ms, Shift por letra=$porCadaLetra"
                assertTrue(codigos.isEmpty(), "no es un código: $caso")
                assertEquals(letras, reenviadas, "todas, una sola vez y en su orden: $caso")
            }
        }
    }

    @Test fun `P1 una lectura justo despues de una tecla de una persona sale limpia`() {
        // Codex r2: una persona toca una tecla y con la otra mano dispara la pistola; la lectura llega 110 ms después.
        listOf('1', 'X').forEachIndexed { i, tecleada ->
            codigos.clear(); reenviadas.clear(); pendientes.clear()
            val inicio = 1_000L + i * 10_000
            val mods = if (tecleada.isUpperCase()) InputEvent.SHIFT_DOWN_MASK else 0
            val suTecla = tecla(tecleada, inicio, mods)
            mandar(suTecla)
            if (mods != 0) lector.procesar(KeyEvent(origen, KeyEvent.KEY_RELEASED, inicio + 5, 0, KeyEvent.VK_SHIFT, KeyEvent.CHAR_UNDEFINED), false)
            vencenLosTemporizadores()
            mandar(conShift("ABCD-001\n", desdeMs = inicio + 108, pasoMs = 2))

            assertEquals(listOf("ABCD-001"), codigos, "tras «$tecleada»")
            assertEquals(suTecla, reenviadas, "su tecla le llega a la persona")
        }
    }

    @Test fun `P1 un codigo con mayusculas que el temporizador partio no sale cortado`() {
        // La PC trabada: el temporizador soltó «P» a media ráfaga. El resto, con sus Shift, tampoco es un código.
        val eventos = conShift("PIZZAS-001\n")
        mandar(eventos.take(2))     // Shift↓ y P↓
        vencenLosTemporizadores()
        mandar(eventos.drop(2))

        assertTrue(codigos.isEmpty(), "«S-001» sería un código que no existe: mejor ninguno")
    }

    @Test fun `P1 la pistola entrega el vale entero y ninguna de sus teclas llega a la pantalla`() {
        val respuestas = mandar(pistola("9040586673"))
        vencenLosTemporizadores()

        assertEquals(listOf("9040586673"), codigos)
        assertTrue(respuestas.all { it }, "ninguna tecla del código (ni su Enter) debe llegar a la app")
        assertTrue(reenviadas.isEmpty(), "nada se devuelve: era la pistola")
    }

    @Test fun `P1 una persona que teclea no pierde ninguna tecla y le llegan en su orden`() {
        // El caso de LectorHidHallazgoTest: un par tecleado a 80 ms, y otro a 30 ms (rápido de verdad).
        val h = tecla('h', 1_000); val o = tecla('o', 1_080); val l = tecla('l', 1_110); val a = tecla('a', 1_400)
        mandar(h); mandar(o); mandar(l)
        vencenLosTemporizadores()   // la persona se detiene: se devuelve lo retenido
        val respuestaA = mandar(a)
        vencenLosTemporizadores()

        assertEquals(h + o + l + a, reenviadas, "todas, una sola vez y en el orden en que se teclearon")
        assertTrue(codigos.isEmpty())
        assertTrue(respuestaA.all { it }, "se retuvo y luego se devolvió: no pasó dos veces")
    }

    @Test fun `P1 con un campo escribiendo la pistola teclea en el campo como un teclado`() {
        // Así funciona hoy la pantalla «Escanear» (su campo de código manual) y cualquier buscador.
        val respuestas = mandar(pistola("9040586673"), escribiendo = true)

        assertTrue(respuestas.none { it }, "con un campo escribiendo no se toca nada")
        assertTrue(codigos.isEmpty())
        assertTrue(reenviadas.isEmpty())
    }

    @Test fun `lo retenido sale ANTES que la tecla que si pasa`() {
        val unoDos = tecla('1', 1_000) + tecla('2', 1_008)
        mandar(unoDos)
        // Se abrió un campo a media ráfaga: la tecla nueva pasa, pero lo retenido tiene que llegar primero.
        val tres = tecla('3', 1_016)
        val respuesta = lector.procesar(tres.first(), escribiendo = true)

        assertFalse(respuesta)
        assertEquals(unoDos, reenviadas)
    }

    @Test fun `el Enter de una persona pasa y lo que tecleo llega antes`() {
        val digitos = "1234".flatMapIndexed { i, c -> tecla(c, 1_000 + i * 150L) }
        mandar(digitos)
        val enter = tecla('\n', 1_600)
        val respuestas = mandar(enter)

        assertTrue(respuestas.none { it }, "el Enter de una persona sigue su camino")
        assertEquals(digitos, reenviadas)
        assertTrue(codigos.isEmpty())
    }

    @Test fun `menos de 4 caracteres no es un codigo aunque llegue rapido`() {
        val eventos = pistola("12")
        val respuestas = mandar(eventos)

        assertTrue(codigos.isEmpty())
        assertEquals(eventos.take(6), reenviadas)
        assertTrue(respuestas.takeLast(3).none { it }, "el Enter pasa")
    }

    @Test fun `P1 si el temporizador se adelanto a la pistola no sale un codigo cortado`() {
        // La PC trabada: el temporizador devolvió «90» aunque, por el reloj de las teclas, la pistola seguía escribiendo.
        val inicio = tecla('9', 1_000) + tecla('0', 1_008)
        mandar(inicio)
        vencenLosTemporizadores()
        val resto = "40586673\n".flatMapIndexed { i, c -> tecla(c, 1_016 + i * 8L) }
        val respuestas = mandar(resto)

        assertTrue(codigos.isEmpty(), "«40586673» sería un vale que no existe: mejor ninguno")
        assertEquals(inicio, reenviadas, "lo retenido se devolvió una sola vez")
        assertTrue(respuestas.none { it }, "el resto de esa ráfaga pasa tal cual, como hoy")
    }

    @Test fun `un temporizador viejo no suelta una rafaga que siguio`() {
        mandar(tecla('9', 1_000))
        val viejo = pendientes.toList()
        mandar(tecla('0', 1_008))
        viejo.forEach { it() }   // vence el del '9' cuando ya llegó el '0'

        assertTrue(reenviadas.isEmpty(), "la ráfaga sigue viva: nada se devuelve")
    }

    @Test fun `mayusculas con Shift el Shift pasa y el codigo sale entero`() {
        val shift = KeyEvent(origen, KeyEvent.KEY_PRESSED, 1_000, InputEvent.SHIFT_DOWN_MASK, KeyEvent.VK_SHIFT, KeyEvent.CHAR_UNDEFINED)
        val soltarShift = KeyEvent(origen, KeyEvent.KEY_RELEASED, 1_020, 0, KeyEvent.VK_SHIFT, KeyEvent.CHAR_UNDEFINED)
        assertFalse(lector.procesar(shift, escribiendo = false))
        mandar(tecla('A', 1_002, InputEvent.SHIFT_DOWN_MASK) + tecla('B', 1_010, InputEvent.SHIFT_DOWN_MASK))
        assertFalse(lector.procesar(soltarShift, escribiendo = false))
        mandar("12\n".flatMapIndexed { i, c -> tecla(c, 1_024 + i * 8L) })

        assertEquals(listOf("AB12"), codigos)
        assertTrue(reenviadas.isEmpty())
    }

    @Test fun `un atajo con Ctrl suelta lo retenido y pasa`() {
        val unoDos = tecla('1', 1_000) + tecla('2', 1_008)
        mandar(unoDos)
        val ctrlC = KeyEvent(origen, KeyEvent.KEY_PRESSED, 1_016, InputEvent.CTRL_DOWN_MASK, KeyEvent.VK_C, '\u0003')

        assertFalse(lector.procesar(ctrlC, escribiendo = false))
        assertEquals(unoDos, reenviadas)
    }

    @Test fun `una tecla que no escribe suelta lo retenido y pasa`() {
        val unoDos = tecla('1', 1_000) + tecla('2', 1_008)
        mandar(unoDos)
        val flecha = KeyEvent(origen, KeyEvent.KEY_PRESSED, 1_016, 0, KeyEvent.VK_LEFT, KeyEvent.CHAR_UNDEFINED)

        assertFalse(lector.procesar(flecha, escribiendo = false))
        assertEquals(unoDos, reenviadas)
    }

    @Test fun `el soltar de una tecla del codigo que llega despues del Enter tambien se traga`() {
        // Algunas pistolas encimen: el '3' sube DESPUÉS de que baja el Enter.
        val cuerpo = "904058667".flatMapIndexed { i, c -> tecla(c, 1_000 + i * 8L) }
        val tres = tecla('3', 1_072)
        val enter = tecla('\n', 1_080)
        val respuestas = mandar(cuerpo + tres.take(2) + enter.take(2) + tres.last() + enter.last())

        assertEquals(listOf("9040586673"), codigos)
        assertTrue(respuestas.all { it })
        assertTrue(reenviadas.isEmpty())
    }

    @Test fun `P1 con la caja tapada lo retenido se vacia sin entregarlo`() {
        // Bloqueo de pantalla (hz:5e806e4b): media ráfaga retenida cuando se tapa la caja no llega a la caja ni como código.
        mandar(pistola("750105531").dropLast(3))
        lector.vaciarSinEntregar()
        vencenLosTemporizadores()

        assertTrue(reenviadas.isEmpty())
        assertTrue(codigos.isEmpty())
    }

    // hz:4e87da3e:D12, Codex r1 #5: un código leído deja pendiente tragarse el «soltar» de su Enter. Si la caja se tapa o se destapa
    // antes de que llegue, la marca no se queda para comerse el «soltar» del siguiente Enter de la otra ventana.
    @Test fun `P1 al taparse o destaparse no queda pendiente tragarse un soltar`() {
        val eventos = pistola("750105531")
        mandar(eventos.dropLast(1))   // el código salió; falta el «soltar» de su Enter
        assertEquals(listOf("750105531"), codigos)
        lector.vaciarSinEntregar()

        val soltarEnter = KeyEvent(origen, KeyEvent.KEY_RELEASED, 5_000, 0, KeyEvent.VK_ENTER, '\n')
        assertFalse(lector.procesar(soltarEnter, escribiendo = false), "el soltar del siguiente Enter sigue su camino")
    }

    @Test fun `Tab tambien cierra un codigo`() {
        mandar(pistola("7501055310838", fin = '\t'))

        assertEquals(listOf("7501055310838"), codigos)
        assertTrue(reenviadas.isEmpty())
    }

    // ── Con el cursor en «Buscar» (hz:bddf63f4:D1): el disparo entra a la venta y lo que la cajera había escrito se queda ──

    private var buscar = ""
    private val campoDeBuscar = BuscadorConElCursor.Campo({ buscar }, { buscar = it })

    /** Como en la ventana: lo que el lector no se queda (o devuelve) lo recibe el campo, si [conLasTeclas] es él. */
    private fun teclear(eventos: List<KeyEvent>, escribiendo: Boolean = true, conLasTeclas: Boolean = true) = eventos.forEach { e ->
        val antes = reenviadas.size
        val suya = lector.procesar(e, escribiendo, campoDeBuscar)
        val llegan = reenviadas.drop(antes) + listOfNotNull(e.takeUnless { suya })
        if (conLasTeclas) llegan.filter { it.id == KeyEvent.KEY_TYPED && !it.keyChar.isISOControl() }.forEach { buscar += it.keyChar }
    }

    @Test fun `P1 con el cursor en Buscar el disparo se lee y la busqueda se queda como estaba`() {
        buscar = "agua"
        teclear(pistola("9040586673", desdeMs = 1_000) + pistola("ABC-123", desdeMs = 1_300) + conShift("PIZZAS-001\n", desdeMs = 2_000))

        assertEquals(listOf("9040586673", "ABC-123", "PIZZAS-001"), codigos)
        assertEquals("agua", buscar)
    }

    /** Codex r5 #4: con todo «Buscar» seleccionado, el mismo código lo deja igual al final, pero las letras sí cayeron en él. */
    @Test fun `P1 con Buscar seleccionado el disparo del mismo codigo entra`() {
        buscar = "BEBIDAS-001"
        var seleccionado = true
        pistola("BEBIDAS-001", desdeMs = 1_000).forEach { e ->
            val antes = reenviadas.size
            val suya = lector.procesar(e, true, campoDeBuscar)
            (reenviadas.drop(antes) + listOfNotNull(e.takeUnless { suya })).filter { it.id == KeyEvent.KEY_TYPED && !it.keyChar.isISOControl() }
                .forEach { buscar = if (seleccionado) "${it.keyChar}" else buscar + it.keyChar; seleccionado = false }
        }

        assertEquals(listOf("BEBIDAS-001"), codigos)
        assertEquals("BEBIDAS-001", buscar)
    }

    @Test fun `P1 una persona escribe en Buscar sin demora ni perdida y su Enter sigue su camino`() {
        val (_, todas) = persona("Coca 600", cadaMs = 61, enterMs = 10, shiftPorLetra = false, desdeMs = 1_000)
        val respuestas = todas.map { e ->
            lector.procesar(e, true, campoDeBuscar).also { suya -> if (!suya && e.id == KeyEvent.KEY_TYPED && !e.keyChar.isISOControl()) buscar += e.keyChar }
        }

        assertTrue(respuestas.none { it }, "nada se retiene: cada letra se ve al teclearla")
        assertEquals("Coca 600", buscar)
        assertTrue(codigos.isEmpty())
        assertTrue(reenviadas.isEmpty())
    }

    @Test fun `P1 disparar mientras la persona escribe en Buscar no se lleva sus letras`() {
        val (_, letras) = persona("agu", cadaMs = 90, enterMs = 500, shiftPorLetra = false, desdeMs = 1_000)
        teclear(letras.dropLast(3))                                  // sin su Enter
        teclear(pistola("9040586673", desdeMs = 1_300))

        assertEquals(listOf("9040586673"), codigos)
        assertEquals("agu", buscar)
    }

    // El aviso «Producto sin existencias» del disparo anterior se abre o se cierra a media ráfaga: con él encima las teclas ya no van al
    // campo (el lector las retiene) y sin él sí. En ANDROID esto partía el código (D3, 17-dic).
    @Test fun `P1 un aviso que se abre o se cierra a media rafaga no parte el codigo`() {
        for (corte in listOf(3, 12, 30)) {
            codigos.clear(); reenviadas.clear(); buscar = "agua"
            val alAbrirse = pistola("BEBIDAS-003", desdeMs = 1_000L + corte * 10_000)
            teclear(alAbrirse.take(corte), escribiendo = true)
            teclear(alAbrirse.drop(corte), escribiendo = false)
            assertEquals(listOf("BEBIDAS-003"), codigos, "se abre en el evento $corte")
            assertEquals("agua", buscar)

            codigos.clear(); reenviadas.clear()
            val alCerrarse = pistola("BEBIDAS-003", desdeMs = 5_000L + corte * 10_000)
            teclear(alCerrarse.take(corte), escribiendo = false)
            teclear(alCerrarse.drop(corte), escribiendo = true)
            assertEquals(listOf("BEBIDAS-003"), codigos, "se cierra en el evento $corte")
            assertEquals("agua", buscar)
        }
    }

    // Codex r3 #1: en «Buscar» pistola y persona son el mismo teclado. Una palabra corta tecleada muy rápido con su Enter no es un disparo.
    @Test fun `P1 en Buscar una palabra corta tecleada muy rapido con su Enter se queda escrita`() {
        for (texto in listOf("coca", "12345")) {
            codigos.clear(); reenviadas.clear(); buscar = ""
            teclear(persona(texto, cadaMs = 20, enterMs = 20, shiftPorLetra = false, desdeMs = 1_000L).second)
            assertTrue(codigos.isEmpty(), texto)
            assertEquals(texto, buscar)
        }
    }

    @Test fun `en Buscar un codigo de seis o mas se lee`() {
        buscar = "agua"
        teclear(pistola("123456", desdeMs = 1_000))
        assertEquals(listOf("123456"), codigos)
        assertEquals("agua", buscar)
    }

    // Codex r5 #2: en «Buscar» una persona rápida que teclea «1234» y Enter para consultar un producto no lo agrega, aunque exista. Una
    // etiqueta corta de la pistola se queda escrita y la búsqueda la enseña (r4 #5, aceptado: se ve y se toca).
    @Test fun `P1 en Buscar un codigo corto se queda escrito aunque el catalogo lo conozca`() {
        buscar = "agua"
        pistola("1234", desdeMs = 1_000).forEach { e ->
            val antes = reenviadas.size
            val suya = lector.procesar(e, true, campoDeBuscar)
            (reenviadas.drop(antes) + listOfNotNull(e.takeUnless { suya }))
                .filter { it.id == KeyEvent.KEY_TYPED && !it.keyChar.isISOControl() }.forEach { buscar += it.keyChar }
        }
        assertEquals(emptyList<String>(), codigos)
        assertEquals("agua1234", buscar)
    }

    @Test fun `con la caja tapada o una ventana encima no se vigila Buscar`() {
        assertEquals(campoDeBuscar, buscadorParaElLector(tapada = false, capaEncima = false, actual = campoDeBuscar))
        assertEquals(null, buscadorParaElLector(tapada = true, capaEncima = false, actual = campoDeBuscar))
        assertEquals(null, buscadorParaElLector(tapada = false, capaEncima = true, actual = campoDeBuscar))
    }

    @Test fun `P1 si las letras cayeron en otro campo el lector no se las queda`() {
        // «Buscar» quedó marcado detrás de una ventana con su propio campo (un vale, un PIN): ahí la pistola teclea, con su Enter.
        buscar = "agua"
        val respuestas = pistola("9040586673").map { lector.procesar(it, true, campoDeBuscar) }

        assertTrue(respuestas.none { it })
        assertTrue(codigos.isEmpty())
        assertEquals("agua", buscar)
    }
}

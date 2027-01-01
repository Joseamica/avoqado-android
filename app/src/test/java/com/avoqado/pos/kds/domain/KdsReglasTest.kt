package com.avoqado.pos.kds.domain

import com.avoqado.pos.core.domain.PlanManager
import com.avoqado.pos.kds.data.KdsHttpException
import com.avoqado.pos.printing.routing.StationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Las reglas de la pantalla de cocina, sin red ni pantalla. Espejo de `KDSReglasTests` de iOS. */
class KdsReglasTest {


    @Test fun `acknowledged urgent ticket stays ahead without changing clock or cooking counts`() {
        val ordinary = comanda("old")
        val urgent = comanda("urgent").copy(createdAt = ordinary.createdAt + 1000,
            items = listOf(KDSOrderItem("i", "Café", 1, emptyList(), null,
                preparation = PreparationCounts(PREPARING = 1, urgency = PreparationUrgency("urgent", true)))))
        assertEquals(listOf("urgent", "old"), priorizarUrgentes(listOf(ordinary, urgent)).map { it.id })
        assertEquals(urgent.createdAt, priorizarUrgentes(listOf(ordinary, urgent)).first().createdAt)
        assertEquals(1, urgent.items.single().preparation!!.PREPARING)
    }
    private val base = EntradaDeCasilla(
        abiertaAClientes = true, esSuperadmin = false, puedeConfigurar = true, tieneAccesoPro = true, prendida = false,
    )

    // MARK: - estadoDeCasilla: el MISMO cuerpo que el dashboard (plan 3.2, Task 1)

    @Test
    fun `antes del lanzamiento el cliente no ve Prender`() =
        assertEquals(EstadoDeCasilla.Oculta, estadoDeCasilla(base.copy(abiertaAClientes = false)))

    @Test
    fun `P1 antes del lanzamiento, una que Avoqado prendio se puede APAGAR con printers manage`() = assertEquals(
        EstadoDeCasilla.SoloApagar(MotivoSoloApagar.LANZAMIENTO),
        estadoDeCasilla(base.copy(abiertaAClientes = false, prendida = true)),
    )

    @Test
    fun `antes del lanzamiento y sin permiso, tampoco se ofrece nada sobre una prendida`() = assertEquals(
        EstadoDeCasilla.Oculta,
        estadoDeCasilla(base.copy(abiertaAClientes = false, prendida = true, puedeConfigurar = false)),
    )

    @Test
    fun `superadmin la prende antes del lanzamiento, marcada solo Avoqado`() =
        assertEquals(EstadoDeCasilla.Editable(soloAvoqado = true), estadoDeCasilla(base.copy(abiertaAClientes = false, esSuperadmin = true)))

    @Test
    fun `superadmin despues del lanzamiento - editable normal`() =
        assertEquals(EstadoDeCasilla.Editable(soloAvoqado = false), estadoDeCasilla(base.copy(esSuperadmin = true)))

    @Test
    fun `P1 KITCHEN sin printers manage sólo mira`() =
        assertEquals(EstadoDeCasilla.SoloLectura, estadoDeCasilla(base.copy(puedeConfigurar = false)))

    @Test
    fun `sin Pro y apagada pide mejorar el plan`() =
        assertEquals(EstadoDeCasilla.RequierePro, estadoDeCasilla(base.copy(tieneAccesoPro = false)))

    @Test
    fun `sin Pro y prendida - solo apagar`() = assertEquals(
        EstadoDeCasilla.SoloApagar(MotivoSoloApagar.PLAN),
        estadoDeCasilla(base.copy(tieneAccesoPro = false, prendida = true)),
    )

    @Test
    fun `con Pro y permiso es editable`() =
        assertEquals(EstadoDeCasilla.Editable(soloAvoqado = false), estadoDeCasilla(base))

    @Test
    fun `prender sólo si esta apagada y es editable, apagar si esta prendida y no es sólo mirar`() {
        assertTrue(puedePrender(EstadoDeCasilla.Editable(false), prendida = false))
        assertFalse(puedePrender(EstadoDeCasilla.Editable(false), prendida = true))
        assertFalse(puedePrender(EstadoDeCasilla.SoloLectura, prendida = false))
        assertTrue(puedeApagar(EstadoDeCasilla.SoloApagar(MotivoSoloApagar.LANZAMIENTO), prendida = true))
        assertTrue(puedeApagar(EstadoDeCasilla.Editable(false), prendida = true))
        assertFalse(puedeApagar(EstadoDeCasilla.SoloLectura, prendida = true))
        assertFalse(puedeApagar(EstadoDeCasilla.Editable(false), prendida = false))
    }

    // MARK: - Estaciones

    private val barra = StationInfo(id = "st-barra", name = "Barra", displayOrder = 1)
    private val cocina = StationInfo(id = "st-cocina", name = "Cocina", displayOrder = 0)
    private val vieja = StationInfo(id = "st-vieja", name = "Vieja", active = false)

    @Test
    fun `se eligen sólo estaciones activas, en su orden`() =
        assertEquals(listOf("st-cocina", "st-barra"), estacionesParaElegir(listOf(barra, vieja, cocina)).map { it.id })

    /** «No lleva comanda»: nunca tiene pantalla, así que una tablet de cocina no la puede elegir. */
    @Test
    fun estacionesParaElegir_excluye() =
        assertEquals(listOf("st-cocina", "st-barra"), estacionesParaElegir(listOf(barra, cocina, barra.copy(id = "st-tienda", name = "Tienda", sendsComanda = false))).map { it.id })

    @Test
    fun `P1 la estacion guardada que se borro o se desactivo ya no cuenta como elegida`() {
        assertEquals("st-barra", estacionElegida("st-barra", listOf(barra, cocina))?.id)
        assertNull("borrada", estacionElegida("st-borrada", listOf(barra, cocina)))
        assertNull("desactivada", estacionElegida("st-vieja", listOf(barra, vieja)))
        assertNull("nada guardado", estacionElegida(null, listOf(barra)))
    }

    @Test
    fun `la etiqueta dice Sin estacion o de que estacion viene - nada si es la propia`() {
        assertNull(etiquetaDeEstacion("st-barra", elegida = "st-barra", estaciones = listOf(barra, cocina)))
        assertEquals("Sin estación", etiquetaDeEstacion(null, elegida = "st-barra", estaciones = listOf(barra)))
        assertEquals("Cocina", etiquetaDeEstacion("st-cocina", elegida = "st-barra", estaciones = listOf(barra, cocina)))
        assertEquals("Sin estación", etiquetaDeEstacion("st-borrada", elegida = "st-barra", estaciones = listOf(barra)))
    }

    // MARK: - Tablero

    private fun comanda(id: String, needsAcceptance: Boolean = false, needsPrint: Boolean = false, sourceKey: String? = null) =
        KDSOrder(
            id = id, orderNumber = id, orderType = "En tienda", needsAcceptance = needsAcceptance, needsPrint = needsPrint,
            items = emptyList(), createdAt = 0L, status = KDSOrderStatus.NEW, sourceKey = sourceKey,
        )

    @Test
    fun `P1 marcar todas deja fuera el delivery que nadie ha aceptado y respeta el tope`() {
        assertEquals(listOf("k1", "k3"), idsParaMarcarTodas(listOf(comanda("k1"), comanda("k2", needsAcceptance = true), comanda("k3")), emptySet()))
        assertEquals(100, idsParaMarcarTodas((1..150).map { comanda("k$it") }, emptySet()).size)
    }

    @Test
    fun `marcar todas habla en singular cuando solo hay una comanda`() {
        assertEquals("Marcar 1 lista", TextosDeCocina.marcarN(1))
        assertEquals("Marcar 2 listas", TextosDeCocina.marcarN(2))
        assertEquals("La comanda de Cocina sale de la pantalla. Si te equivocas, la regresas desde «Recientes».",
            TextosDeCocina.marcarTodasDetalle(1, "Cocina"))
        assertEquals("Las 2 comandas de Cocina salen de la pantalla. Si te equivocas, las regresas desde «Recientes».",
            TextosDeCocina.marcarTodasDetalle(2, "Cocina"))
    }

    @Test
    fun `marcar todas pregunta como siempre si entran todas las del tablero`() {
        assertEquals(
            "¿Marcar todas como listas?" to "Las 2 comandas de Cocina salen de la pantalla. Si te equivocas, las regresas desde «Recientes».",
            TextosDeCocina.preguntaMarcarTodas(listOf(comanda("k1"), comanda("k2")), "Cocina", emptySet()))
        assertEquals(
            "¿Marcar todas como listas?" to "La comanda de Cocina sale de la pantalla. Si te equivocas, la regresas desde «Recientes».",
            TextosDeCocina.preguntaMarcarTodas(listOf(comanda("k1")), "Cocina", emptySet()))
    }

    @Test
    fun `marcar todas dice cuantas y cuales si alguna se queda en la pantalla`() {
        val porProducto = comanda("mesa").copy(preparationVersion = 1)
        val sinAceptar = comanda("reparto", needsAcceptance = true)
        assertEquals(
            "¿Marcar 2 comandas como listas?" to
                "Son las que traen el botón «Listo». El resto se queda en la pantalla. Si te equivocas, las regresas desde «Recientes».",
            TextosDeCocina.preguntaMarcarTodas(listOf(comanda("k1"), porProducto, comanda("k2")), "Cocina", emptySet()))
        for (seQueda in listOf(porProducto, sinAceptar)) assertEquals(
            "¿Marcar 1 comanda como lista?" to
                "Es la que trae el botón «Listo». El resto se queda en la pantalla. Si te equivocas, la regresas desde «Recientes».",
            TextosDeCocina.preguntaMarcarTodas(listOf(comanda("k1"), seQueda), "Cocina", emptySet()))
        // Codex r1 #1: la que espera a la app de reparto también trae «Listo»; no se cuenta y se dice por qué se queda.
        val avisando = comanda("k9").let { c -> c.copy(items = listOf(com.avoqado.pos.kds.domain.KDSOrderItem(id = "i9", productName = "Papas", quantity = 1))) }
        assertEquals("¿Marcar 2 comandas como listas?" to
            "Las que esperan respuesta de la app de reparto se quedan en la pantalla. Si te equivocas, las regresas desde «Recientes».",
            TextosDeCocina.preguntaMarcarTodas(listOf(comanda("k1"), avisando, comanda("k2")), "Cocina", setOf("i9")))
    }

    @Test
    fun `pendientes en palabras, con el tope del servidor dicho`() {
        assertEquals("1 pendiente", TextosDeCocina.pendientes(1))
        assertEquals("7 pendientes", TextosDeCocina.pendientes(7))
        assertEquals("100+ pendientes", TextosDeCocina.pendientes(100))
    }

    // MARK: - Errores: sin red es un ESTADO, no un error rojo

    @Test
    fun `P1 sin red se dice qué no se hizo, sin rojo`() {
        assertEquals(AvisoDeCocina(AccionDeCocina.LISTO.sinRed, esError = false), avisoDeFallo(IOException("x"), AccionDeCocina.LISTO))
        assertEquals(
            AvisoDeCocina(AccionDeCocina.MARCAR_TODAS.sinRed, esError = false),
            avisoDeFallo(KdsHttpException(503, null, "Service Unavailable"), AccionDeCocina.MARCAR_TODAS),
        )
    }

    @Test
    fun `los rechazos de la casilla se explican con el texto del dashboard`() {
        assertEquals(
            AvisoDeCocina(TextosDeCocina.NO_LANZADA, esError = false),
            avisoDeFallo(KdsHttpException(403, RECHAZO_NO_LANZADA, "x"), AccionDeCocina.PANTALLA),
        )
        assertEquals(
            AvisoDeCocina(TextosDeCocina.requierePlan("Pro"), esError = false),
            avisoDeFallo(KdsHttpException(403, RECHAZO_REQUIERE_PRO, "x"), AccionDeCocina.PANTALLA),
        )
    }

    @Test
    fun `el rechazo por plan dice el plan que manda el servidor y nunca uno que no la trae`() {
        assertEquals(
            AvisoDeCocina("La pantalla de cocina es del plan Plus.", esError = false),
            avisoDeFallo(KdsHttpException(403, RECHAZO_REQUIERE_PRO, "x"), AccionDeCocina.PANTALLA, "Plus"),
        )
        assertEquals("La pantalla de cocina es del plan Pro.", TextosDeCocina.requierePlan("Pro"))
        assertEquals(PlanManager.NINGUN_PLAN, TextosDeCocina.requierePlan(PlanManager.NINGUN_PLAN))
    }

    @Test
    fun `otro no del servidor se dice con su mensaje, y lo desconocido con el generico`() {
        assertEquals(
            AvisoDeCocina("No hay una comanda terminada con ese id para regresar", esError = true),
            avisoDeFallo(KdsHttpException(404, null, "No hay una comanda terminada con ese id para regresar"), AccionDeCocina.DESHACER),
        )
        assertEquals(AvisoDeCocina(AccionDeCocina.DESHACER.generico, esError = true), avisoDeFallo(IllegalStateException(), AccionDeCocina.DESHACER))
    }

    // MARK: - Etapa 3 del KDS (3.5, D9): la mezcla por folio

    private fun delServidor(id: String, folio: String?, creada: Long) = KDSOrder(
        id = id, orderId = "o-$id", orderNumber = id, orderType = "En tienda",
        items = listOf(KDSOrderItem("i-$id", "Taco", 1)), createdAt = creada, status = KDSOrderStatus.NEW,
        sourceKey = folio, printStationId = "st-barra",
    )

    private fun local(folio: String, recibida: Long, lista: Long? = null) = KdsTicketLocal(
        sourceKey = folio, venueId = "v1", stationId = "st-barra", orderNumber = "77", orderType = "Mesa 8 · Aperitivos",
        items = listOf(KDSOrderItem("l-1", "Café", 2)), recibidaEnMillis = recibida, listaEnMillis = lista,
    )

    @Test
    fun `P1 el servidor gana por folio y lo marcado sin red no resucita`() {
        val servidor = listOf(delServidor("k1", "sale:a:st-barra", 1_000), delServidor("k2", "sale:b:st-barra", 2_000))
        val locales = listOf(
            local("sale:a:st-barra", recibida = 900), // ya la mandó el servidor: gana su copia (k1), se descarta la local
            local("sale:b:st-barra", recibida = 1_900, lista = 1_950), // LISTO sin red: NO se muestra aunque el servidor la devuelva
            local("round:c:st-barra", recibida = 3_000), // sólo local: se muestra con id sintético
        )
        val juntas = juntarPorFolio(servidor, locales)
        assertEquals(listOf("k1", "lan:round:c:st-barra"), juntas.map { it.id })
        val soloLocal = juntas.last()
        assertEquals("round:c:st-barra", soloLocal.sourceKey)
        assertEquals("Mesa 8 · Aperitivos", soloLocal.orderType)
        assertEquals("st-barra", soloLocal.printStationId)
        assertNull(soloLocal.orderId)
        assertTrue(esLocal(soloLocal.id))
        assertFalse(esLocal("k1"))
    }

    @Test
    fun `sin copia del servidor (sin red) se muestra lo guardado, en orden de llegada, y lo de Uber sin folio no se toca`() {
        val uber = delServidor("u1", null, 500)
        val juntas = juntarPorFolio(listOf(uber), listOf(local("round:c:st-barra", 3_000), local("sale:d:st-barra", 1_000)))
        assertEquals(listOf("u1", "lan:sale:d:st-barra", "lan:round:c:st-barra"), juntas.map { it.id })
        assertEquals(emptyList<KDSOrder>(), juntarPorFolio(emptyList(), listOf(local("x", 1, lista = 2))))
    }

    @Test
    fun `el texto de la pantalla recibiendo por WiFi es el acordado`() {
        assertEquals("Sin internet: recibiendo por el WiFi del local", TextosDeCocina.SIN_INTERNET_CON_WIFI)
    }

    // MARK: - KDS 3.6: los tiempos de una mesa

    private fun platillo(nombre: String, tiempo: String?) = KDSOrderItem(id = nombre, productName = nombre, quantity = 1, course = tiempo)

    @Test
    fun `sin tiempos la tarjeta se ve como siempre - un grupo sin encabezado`() {
        val items = listOf(platillo("Café", null), platillo("Pan", null))
        assertEquals(listOf(GrupoDeTiempo(null, items)), gruposPorTiempo(items))
    }

    @Test
    fun `con tiempos agrupa en el orden en que aparece cada uno, y lo que no trae va PRIMERO en Inmediato`() {
        val guac = platillo("Guacamole", "Aperitivos")
        val tacos = platillo("Tacos", "Principales")
        val sopa = platillo("Sopa", "Aperitivos")
        val agua = platillo("Agua", null)

        val grupos = gruposPorTiempo(listOf(guac, tacos, sopa, agua))

        assertEquals(listOf("Inmediato", "Aperitivos", "Principales"), grupos.map { it.tiempo })
        assertEquals(listOf(agua), grupos[0].items)
        assertEquals(listOf(guac, sopa), grupos[1].items)
    }

    @Test
    fun `una tarjeta vacia no truena`() {
        assertEquals(listOf(GrupoDeTiempo(null, emptyList())), gruposPorTiempo(emptyList()))
    }

    // MARK: - D17: la comanda con tiempos sale cuando la cocina termina

    private fun conTiempos(vararg counts: PreparationCounts) = comanda("t").copy(preparationVersion = 1,
        items = counts.mapIndexed { i, c -> KDSOrderItem("i$i", "Plato $i", c.HELD + c.PENDING + c.PREPARING + c.READY + c.DELIVERED + c.CANCELLED,
            emptyList(), null, preparation = c) })

    @Test fun `D17 la cocina termino solo sin nada retenido, pendiente ni preparando`() {
        assertTrue(terminadaEnCocina(conTiempos(PreparationCounts(READY = 1), PreparationCounts(DELIVERED = 1))))
        assertFalse(terminadaEnCocina(conTiempos(PreparationCounts(READY = 1), PreparationCounts(HELD = 1))))
        assertFalse(terminadaEnCocina(conTiempos(PreparationCounts(PREPARING = 1))))
        assertFalse(terminadaEnCocina(comanda("vieja"))) // un solo Listo (v0): no cambia
        assertFalse(terminadaEnCocina(conTiempos())) // sin productos no hay nada terminado
    }

    @Test fun `D17 el tablero la esconde solo si el servidor tambien la saca y la deja en Recientes`() {
        val lista = listOf(conTiempos(PreparationCounts(READY = 1)), comanda("otra"))
        assertEquals(listOf("t", "otra"), sinTerminadasEnCocina(lista, PreparationCapabilities(version = 1)).map { it.id })
        assertEquals(listOf("otra"), sinTerminadasEnCocina(lista, PreparationCapabilities(version = 1, kitchenDoneVersion = 1)).map { it.id })
    }

    // MARK: - hz:6ee38407:D2 «Terminar comanda»

    private val conTerminar = PreparationCapabilities(version = 1, enabled = true, kitchenDoneVersion = 1, finishVersion = 1)
    private fun boton(comanda: KDSOrder, capacidades: PreparationCapabilities = conTerminar, puede: Boolean = true, sinRed: Boolean = false) =
        botonTerminar(comanda, capacidades, puedeMarcarListo = puede, sinConexion = sinRed)

    @Test fun `D2 el boton se oculta en lo que no puede terminar el servidor`() {
        val viva = conTiempos(PreparationCounts(HELD = 1), PreparationCounts(READY = 1))
        assertEquals(BotonTerminar.HABILITADO, boton(viva))
        assertEquals("comanda vieja (v0)", BotonTerminar.OCULTO, boton(comanda("vieja")))
        assertEquals("reparto sin aceptar", BotonTerminar.OCULTO, boton(viva.copy(needsAcceptance = true)))
        assertEquals("ya terminada", BotonTerminar.OCULTO, boton(conTiempos(PreparationCounts(READY = 1), PreparationCounts(DELIVERED = 1))))
        assertEquals("servidor sin finishVersion", BotonTerminar.OCULTO, boton(viva, conTerminar.copy(finishVersion = 0)))
        assertEquals("preparación apagada en el negocio", BotonTerminar.OCULTO, boton(viva, conTerminar.copy(enabled = false)))
        assertEquals("sin permiso de marcar listo", BotonTerminar.OCULTO, boton(viva, puede = false))
        // Regla C: una tarjeta que sólo está en este aparato (llegó por el WiFi) no tiene id del SERVIDOR que terminar.
        assertEquals("tarjeta lan sin id del servidor", BotonTerminar.OCULTO, boton(viva.copy(id = ID_LAN + "round:r1:st-barra")))
    }

    @Test fun `D2 lo unico sin terminar esta anulado en la caja - no hay nada que terminar`() {
        val anulada = conTiempos(PreparationCounts(READY = 1), PreparationCounts(PENDING = 1))
        val conAnulado = anulada.copy(items = anulada.items.mapIndexed { i, it -> if (i == 1) it.copy(removedAt = "2026-11-27T12:00:00.000Z") else it })
        assertEquals(BotonTerminar.OCULTO, boton(conAnulado))
    }

    @Test fun `D28 lo que la caja cancelo no se va solo - se queda con su Enterado`() {
        val cancelada = conTiempos(PreparationCounts(CANCELLED = 1), PreparationCounts(READY = 1)).copy(cancelNotice = true)
        assertFalse(terminadaEnCocina(cancelada))
        assertEquals(listOf("t"), sinTerminadasEnCocina(listOf(cancelada), conTerminar).map { it.id })
        assertEquals(BotonTerminar.HABILITADO, boton(cancelada))
        assertEquals(BotonTerminar.GRIS_SIN_RED, boton(cancelada, sinRed = true))
        assertEquals(BotonTerminar.OCULTO, boton(cancelada, puede = false))
        assertEquals("sin aviso, como siempre", BotonTerminar.OCULTO, boton(cancelada.copy(cancelNotice = false)))
    }

    @Test fun `D2 sin red o con avances por sincronizar el boton se ve en gris`() {
        val viva = conTiempos(PreparationCounts(PREPARING = 1), PreparationCounts(PENDING = 1))
        assertEquals(BotonTerminar.GRIS_SIN_RED, boton(viva, sinRed = true))
        val pendiente = viva.copy(items = viva.items.mapIndexed { i, it -> if (i == 0) it.copy(pendingPreparation = true) else it })
        assertEquals(BotonTerminar.GRIS_PENDIENTE, boton(pendiente))
        assertEquals("sin red manda sobre el pendiente", BotonTerminar.GRIS_SIN_RED, boton(pendiente, sinRed = true))
    }

    @Test fun `D2 regla D se retiran solo las copias del WiFi de folios que el servidor ya cerro`() {
        fun local(folio: String, lista: Long? = null) = KdsTicketLocal(folio, "v1", "st-barra", "7", "Mesa 1", emptyList(), 0L, lista)
        val locales = listOf(local("round:a:st-barra"), local("round:b:st-barra"), local("round:c:st-barra", lista = 5L))
        assertEquals(setOf("round:a:st-barra"), foliosLocalesCerrados(locales, listOf("round:a:st-barra", "round:c:st-barra", "round:z:st-barra")))
        assertEquals(emptySet<String>(), foliosLocalesCerrados(locales, emptyList()))
    }

    /** hz:6ee38407:D4: la tablet pregunta por sus copias del WiFi que el SERVIDOR no le devolvió (las marcadas listas aquí no). */
    @Test fun `D4 folios por preguntar son las copias sin listaEnMillis que el servidor no devolvio, sin repetir y hasta 100`() {
        fun local(folio: String, lista: Long? = null) = KdsTicketLocal(folio, "v1", "st-barra", "7", "Mesa 1", emptyList(), 0L, lista)
        fun servidor(folio: String) = KDSOrder(id = "k-$folio", orderId = "o", orderNumber = "1", orderType = "Mesa", needsAcceptance = false,
            needsPrint = false, items = emptyList(), createdAt = 0L, status = KDSOrderStatus.NEW, sourceKey = folio, printStationId = "st-barra")
        val locales = listOf(local("round:a:st-barra"), local("round:b:st-barra"), local("round:c:st-barra", lista = 5L), local("round:a:st-barra"))
        assertEquals(listOf("round:a:st-barra"), foliosPorPreguntar(locales, listOf(servidor("round:b:st-barra"))))
        assertEquals(emptyList<String>(), foliosPorPreguntar(emptyList(), listOf(servidor("round:b:st-barra"))))
        val muchas = (1..150).map { local("round:$it:st-barra") }
        assertEquals(100, foliosPorPreguntar(muchas, emptyList()).size)
        // Codex r1 #4: rota; la vuelta siguiente empieza donde se quedó (y da la vuelta al final).
        assertEquals("round:101:st-barra", foliosPorPreguntar(muchas, emptyList(), inicio = 100).first())
        assertEquals(listOf("round:150:st-barra", "round:1:st-barra"), foliosPorPreguntar(muchas, emptyList(), inicio = 149).take(2))
        // Codex r1 #5: no más de ~6,000 caracteres de folios en la URL (el SERVIDOR rechaza más de 16 KB de encabezado).
        val largas = (1..100).map { local("round:" + "x".repeat(190) + it) }
        val pedidas = foliosPorPreguntar(largas, emptyList())
        assertTrue(pedidas.isNotEmpty() && pedidas.size < 100)
        assertTrue(pedidas.sumOf { java.net.URLEncoder.encode(it, "UTF-8").length + 8 } <= 6_000)
    }

    @Test fun `D2 el dialogo nombra la mesa o, sin mesa, el folio, y avisa lo que la caja tiene que liberar`() {
        val viva = conTiempos(PreparationCounts(HELD = 1), PreparationCounts(HELD = 2), PreparationCounts(PENDING = 1), PreparationCounts(HELD = 1))
        assertEquals("¿Terminar la comanda de Mesa 3?", TextosDeCocina.terminarTitulo(viva.copy(orderType = "Mesa 3")))
        assertEquals("¿Terminar la comanda de #t?", TextosDeCocina.terminarTitulo(viva))
        // Regla F: sólo lo retenido de un producto de varias estaciones (lo libera la caja en todas); lo anulado no cuenta.
        val varias = viva.copy(items = viva.items.mapIndexed { i, it -> when (i) {
            0, 2 -> it.copy(stationCount = 2)
            3 -> it.copy(stationCount = 2, removedAt = "2026-11-27T12:00:00.000Z")
            else -> it
        } })
        assertEquals(listOf("Plato 0"), porLiberarEnCaja(varias))
        assertEquals("La caja todavía tiene que liberar: Plato 0, Flan", TextosDeCocina.cajaTieneQueLiberar(listOf("Plato 0", "Flan")))
        assertEquals(emptyList<String>(), porLiberarEnCaja(viva))
    }

    // MARK: - hz:74e85c6b:D2: la comanda que llegó tarde a esta pantalla

    private fun KDSOrder.tarde(vararg renglones: Int) = copy(items = items.mapIndexed { i, it -> if (i in renglones) it.copy(tardia = true) else it })

    @Test fun `el letrero dura mientras falte preparar algo de lo que llego tarde`() {
        val viva = conTiempos(PreparationCounts(PENDING = 1), PreparationCounts(PREPARING = 1), PreparationCounts(HELD = 1))
        assertFalse("llegó a tiempo", llegoTarde(viva))
        assertTrue(llegoTarde(viva.tarde(0)))
        assertTrue(llegoTarde(viva.tarde(1)))
        assertFalse("lo que espera su tiempo no lo ha hecho nadie", llegoTarde(viva.tarde(2)))
        assertFalse("ya está listo; lo pendiente llegó a tiempo", llegoTarde(conTiempos(PreparationCounts(READY = 1), PreparationCounts(PENDING = 1)).tarde(0)))
        val cancelado = viva.tarde(0).let { o -> o.copy(items = o.items.mapIndexed { i, it -> if (i == 0) it.copy(removedAt = "2026-12-22T12:00:00.000Z") else it }) }
        assertFalse("cancelado en la caja", llegoTarde(cancelado))
        assertTrue("con un solo Listo, hasta que se marca", llegoTarde(delServidor("k1", null, 1).tarde(0)))
        assertEquals("Llegó tarde · revisa si ya se preparó", TextosDeCocina.LLEGO_TARDE)
    }

    @Test fun `la copia del SERVIDOR conserva la hora y la marca de lo que llego tarde`() {
        fun renglon(externo: String, tarde: Boolean = false) = KDSOrderItem("i-$externo", "Taco", 1, externalId = externo, preparation = PreparationCounts(PENDING = 1), tardia = tarde)
        val tarjeta = delServidor("lan:round:a:s", "round:a:s", creada = 1_000).copy(preparationVersion = 1, items = listOf(renglon("x", tarde = true), renglon("y")))
        val suya = delServidor("k1", "round:a:s", creada = 9_000).copy(preparationVersion = 1, items = listOf(renglon("x"), renglon("y")))

        val junta = suya.comoLlegoTarde(tarjeta)
        assertEquals("k1", junta.id)
        assertEquals("la hora en que se mandó, no la de cuando volvió internet", 1_000L, junta.createdAt)
        assertEquals("sólo el producto que llegó tarde", listOf(true, false), junta.items.map { it.tardia })
        assertEquals("la del SERVIDOR es más vieja", 500L, suya.copy(createdAt = 500).comoLlegoTarde(tarjeta).createdAt)
        // Con un solo «Listo» los renglones no traen identificador: la comanda llega entera.
        assertTrue(delServidor("k2", "sale:b:s", 9_000).comoLlegoTarde(delServidor("lan:sale:b:s", "sale:b:s", 1_000).tarde(0)).items.all { it.tardia })
    }

    // MARK: - hz:74e85c6b:D2 P6: «Terminar comanda» sin internet, sólo en lo que llegó tarde

    @Test fun `el boton sale en una comanda que llego tarde por el WiFi, con o sin internet, y no en una que llego a tiempo`() {
        val viva = conTiempos(PreparationCounts(PENDING = 1), PreparationCounts(HELD = 1)).copy(id = ID_LAN + "round:r1:st-barra")
        assertEquals("la que llegó a tiempo se queda como estaba", BotonTerminar.OCULTO, boton(viva))
        for (sinRed in listOf(true, false)) assertEquals(BotonTerminar.HABILITADO, boton(viva.tarde(0, 1), sinRed = sinRed))
        assertEquals("sus avances van por la cola: nada que esperar", BotonTerminar.HABILITADO,
            boton(viva.tarde(0, 1).let { it.copy(items = it.items.map { i -> i.copy(pendingPreparation = true) }) }, sinRed = true))
        assertEquals("no pide que el SERVIDOR sepa terminar", BotonTerminar.HABILITADO, boton(viva.tarde(0), conTerminar.copy(finishVersion = 0)))
    }

    /** Visto en aparato: volvió internet, la copia del SERVIDOR tomó su lugar y la red se volvió a ir. El letrero sigue y el botón salía en gris. */
    @Test fun `sin internet la que llego tarde se termina aunque ya sea la del SERVIDOR, y la que llego a tiempo espera la red`() {
        val aTiempo = conTiempos(PreparationCounts(PENDING = 1), PreparationCounts(HELD = 1))
        val tarde = aTiempo.tarde(0, 1)
        fun KDSOrder.encolada() = copy(items = items.map { it.copy(pendingPreparation = true) })
        assertEquals(BotonTerminar.HABILITADO, boton(tarde, sinRed = true))
        assertEquals(BotonTerminar.HABILITADO, boton(tarde.encolada(), sinRed = true))
        assertEquals(BotonTerminar.GRIS_SIN_RED, boton(aTiempo, sinRed = true))
        assertEquals("sólo le falta lo que espera su tiempo: eso lo cierra el SERVIDOR", BotonTerminar.GRIS_SIN_RED,
            boton(conTiempos(PreparationCounts(READY = 1), PreparationCounts(HELD = 1)).tarde(0, 1), sinRed = true))
        assertEquals("con internet la termina el SERVIDOR, como siempre", BotonTerminar.GRIS_PENDIENTE, boton(tarde.encolada()))
        assertTrue(seTerminaAqui(tarde, sinConexion = true))
        assertFalse(seTerminaAqui(tarde, sinConexion = false))
    }

    @Test fun `en una tarjeta mezclada el boton sigue cuando ya solo falta lo que llego a tiempo`() {
        val mezclada = conTiempos(PreparationCounts(READY = 1), PreparationCounts(PREPARING = 1)).copy(id = ID_LAN + "round:r1:st-barra").tarde(0)
        assertFalse("lo tardío ya está", llegoTarde(mezclada))
        assertEquals(BotonTerminar.HABILITADO, boton(mezclada, sinRed = true))
    }

    @Test fun `sin permiso o sin nada que preparar el boton de la que llego tarde no sale`() {
        fun tardia(vararg c: PreparationCounts) = conTiempos(*c).copy(id = ID_LAN + "round:r1:st-barra").tarde(0)
        val viva = tardia(PreparationCounts(PENDING = 1))
        assertEquals(BotonTerminar.OCULTO, boton(viva, puede = false))
        assertEquals(BotonTerminar.OCULTO, boton(viva, conTerminar.copy(enabled = false)))
        assertEquals("sólo espera su tiempo", BotonTerminar.OCULTO, boton(tardia(PreparationCounts(HELD = 2))))
        assertEquals("un solo Listo ya tiene su botón", BotonTerminar.OCULTO, boton(delServidor(ID_LAN + "sale:b:s", "sale:b:s", 1).tarde(0)))
        val cancelada = viva.copy(items = viva.items.map { it.copy(removedAt = "2026-12-22T12:00:00.000Z") })
        assertEquals(BotonTerminar.OCULTO, boton(cancelada))
    }

    @Test fun `el dialogo de la que llego tarde dice que queda listo y cuantos siguen en espera`() {
        assertEquals("Lo pendiente y lo que se está preparando queda listo.", TextosDeCocina.terminarTardeDetalle(0))
        assertEquals("Lo pendiente y lo que se está preparando queda listo. Queda 1 en espera de liberar.", TextosDeCocina.terminarTardeDetalle(1))
        assertEquals("Lo pendiente y lo que se está preparando queda listo. Quedan 3 en espera de liberar.", TextosDeCocina.terminarTardeDetalle(3))
        val cuenta = conTiempos(PreparationCounts(HELD = 2, PENDING = 1), PreparationCounts(HELD = 1), PreparationCounts(HELD = 4))
        assertEquals("lo cancelado no espera nada", 3, enEsperaDeLiberar(cuenta.copy(items = cuenta.items.mapIndexed { i, it ->
            if (i == 2) it.copy(removedAt = "2026-12-22T12:00:00.000Z") else it })))
    }
}

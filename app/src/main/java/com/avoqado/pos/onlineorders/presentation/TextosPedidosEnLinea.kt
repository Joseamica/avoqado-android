package com.avoqado.pos.onlineorders.presentation

import com.avoqado.pos.core.domain.textoDePlan

/** Anexo A del spec (es-MX, literales). iOS usa los mismos textos. */
object TextosPedidosEnLinea {
    const val MENU = "Pedidos en línea"

    const val SECCION_POR_ACEPTAR = "Por aceptar"
    const val SECCION_EN_PREPARACION = "En preparación"
    const val SECCION_LISTOS = "Listos"
    const val SECCION_HOY = "Hoy"

    const val ACEPTAR = "Aceptar"
    const val RECHAZAR = "Rechazar"
    const val LISTO = "Listo"
    const val COBRAR = "Cobrar"
    const val ENTREGADO = "Entregado"

    const val PARA_RECOGER = "Para recoger"
    const val PAGADO = "Pagado"
    fun cobrarAlRecoger(monto: String) = "Cobrar al recoger $monto"
    /** Junto a «Entregado» apagado de un pedido que debe: las mismas palabras que el DASHBOARD (hz:a79a8778:D1). */
    const val FALTA_COBRARLO = "Falta cobrarlo"

    // Pedidos en línea fase 2 (tarjeta): iOS debe copiarlos igual.
    const val TARJETA_SE_COBRA_AL_ACEPTAR = "Con tarjeta: se cobra al aceptar"
    const val CONFIRMANDO_PAGO = "Confirmando el pago…"
    const val PAGADO_CON_TARJETA = "Pagado con tarjeta"
    const val TARJETA_COBRADA_DEVUELVELA = "Tarjeta cobrada: devuélvela desde el panel"
    const val NO_SE_COBRO_LA_TARJETA = "No se cobró la tarjeta"
    const val LIBERANDO_LA_TARJETA = "Liberando la tarjeta…"
    const val COMANDA_PAGADO_CON_TARJETA = "PAGADO CON TARJETA"
    const val MOTIVO_PAGO_FALLIDO = "No se pudo cobrar la tarjeta"

    /** Motivo recibido (`rejectReason` del servidor) en texto; null si no hay o es un código que no conocemos. */
    fun textoDelMotivo(rejectReason: String?): String? = when (rejectReason) {
        "PAYMENT_FAILED" -> MOTIVO_PAGO_FALLIDO
        "OUT_OF_ITEMS" -> MOTIVO_SIN_INGREDIENTES
        "CLOSED" -> MOTIVO_CERRADO
        "TOO_BUSY" -> MOTIVO_MUY_OCUPADOS
        "OTHER" -> MOTIVO_OTRO
        else -> null
    }

    const val MOTIVO_SIN_INGREDIENTES = "Sin ingredientes"
    const val MOTIVO_CERRADO = "Cerrado"
    const val MOTIVO_MUY_OCUPADOS = "Muy ocupados"
    const val MOTIVO_OTRO = "Otro"

    /** Texto -> código que espera el servidor. */
    val MOTIVOS: List<Pair<String, String>> = listOf(
        MOTIVO_SIN_INGREDIENTES to "OUT_OF_ITEMS",
        MOTIVO_CERRADO to "CLOSED",
        MOTIVO_MUY_OCUPADOS to "TOO_BUSY",
        MOTIVO_OTRO to "OTHER",
    )

    const val SIN_CONEXION = "Sin conexión: no llegan pedidos nuevos"
    const val REINTENTA = "Reintenta cuando vuelva la conexión"
    const val YA_NO_DISPONIBLE = "Ese pedido ya no está disponible"

    val MINUTOS_ACEPTAR: List<Int> = listOf(10, 15, 20, 30)
    val MINUTOS_PAUSA: List<Int> = listOf(15, 30, 60)
    const val REANUDAR = "Reanudar"
    /** D662: la tienda se pausó sola. En la Bandeja, con «Reanudar»; en el banner de cualquier pantalla, con «Ver». */
    const val PAUSADA_SOLA = "La tienda en línea se pausó sola: 2 pedidos seguidos no se aceptaron a tiempo. No llegan pedidos nuevos."
    const val PAUSADA_SOLA_BANNER = "Pedidos en línea en pausa: 2 pedidos seguidos sin aceptar"
    const val SIGUE_PAUSA_DEL_GERENTE = "Los pedidos siguen en pausa: la pausa de Configuración se quita en el panel (Pedidos en línea › Configuración)."

    // --- Textos de la pantalla que el Anexo A no fija (iOS debe copiarlos tal cual) ---
    const val SE_MUESTRAN_ULTIMOS = "Se muestran los últimos 50"
    const val CARGAR_MAS = "Cargar más"
    // Task A4 — texto nuevo fuera del Anexo A: iOS debe copiarlo igual.
    // Líneas del encabezado de la comanda en papel (iOS debe copiarlas igual).
    fun listoALas(hora: String) = "Listo a las $hora"
    fun notaDelPedido(nota: String) = "Nota: $nota"
    const val REIMPRIMIR = "Reimprimir"
    const val REIMPRIMIENDO = "Reimprimiendo…"
    const val REIMPRESA = "Comanda enviada a la impresora"
    const val REIMPRESION_FALLO = "No se pudo imprimir la comanda"
    /** hz:d97109a2:D7: salió en una impresora de cocina y en otra no (iOS debe copiarlo igual). */
    fun noSalioEn(folio: String, faltan: List<String>) = "El pedido #$folio no salió en ${faltan.joinToString(" ni en ")}. Revisa la impresora."
    /**
     * hz:a5bfc2b4:D1: la de uno de salida no ha salido; lo dice toda caja prendida, no sólo la que tocó «Preparar ya». La tablet puede ser de un
     * negocio sin impresora ni cocina, y ahí sale en cada pedido: por eso no es el texto de la TPV («…en esta terminal: avísale a cocina»).
     */
    fun comandaNoSalio(folio: String) = "La comanda del pedido $folio no salió en esta caja: prepáralo o avísale a quien lo prepara"

    /** hz:a5bfc2b4:D1: varias a la vez (una clase entera). Dice cuáles; de más de seis, las primeras cinco y cuántas más. */
    fun comandasNoSalieron(folios: List<String>) =
        "Las comandas de los pedidos ${nombrados(folios)} no salieron en esta caja: prepáralas o avísale a quien las prepara"

    /**
     * hz:a5bfc2b4:D1: en un negocio sin impresora ni pantalla de cocina no hay comanda: sólo se dice que ya es hora. [hora]: la de su salida, si se
     * sabe. iOS los copia igual.
     */
    fun yaEsHoraDePreparar(folio: String, hora: String?) =
        "Ya es hora de preparar el pedido $folio." + hora?.let { " Es para la salida de las $it." }.orEmpty()
    fun yaEsHoraDePrepararVarios(folios: List<String>) = "Ya es hora de preparar los pedidos ${nombrados(folios)}."

    private fun nombrados(folios: List<String>): String {
        val cuantos = if (folios.size > 6) 5 else folios.size - 1
        val resto = if (folios.size > 6) "${folios.size - cuantos} más" else folios.last()
        return "${folios.take(cuantos).joinToString(", ")} y $resto"
    }
    // Task A5 — textos nuevos fuera del Anexo A: iOS debe copiarlos igual.
    const val COBRO_EN_EFECTIVO_GUARDADO = "Cobro en efectivo guardado: se sube al volver la conexión"
    const val COBRO_EN_EFECTIVO_POR_REVISAR =
        "Este pedido tiene un cobro en efectivo por revisar: un gerente lo resuelve en Operaciones por revisar"
    const val SOLO_EFECTIVO_SIN_SALDO = "Saldo sin actualizar: sólo efectivo. Para tarjeta, cierra este cobro y vuelve a abrirlo con conexión."
    const val SALDO_NO_LEIDO = "No se pudo leer el saldo del pedido. Intenta de nuevo."
    // Codex r2 #1 (P1 folio-efectivo, 11-nov): una tarjeta en duda de la orden cambió mientras «Cobrar» esperaba. iOS debe copiarlo igual.
    const val TARJETA_CAMBIO = "El cobro con tarjeta de este pedido acaba de cambiar. Intenta de nuevo."
    // Los mismos textos que el aviso de las mesas (`TableOrderScreen`): un cobro con tarjeta de OTRA venta que sí pasó.
    const val COBRO_ANTERIOR_TITULO = "Cobro anterior resuelto"
    fun cobroAnteriorResuelto(mensaje: String) = "$mensaje. Búscala en Ventas si necesitas dar el ticket."
    const val NO_SE_PUDO_LEER = "No se pudo leer la bandeja. Reintentando…"
    const val SIN_PEDIDOS = "No hay pedidos por ahora"
    const val PAUSAR_TIENDA = "Pausar pedidos"
    const val PAUSAR_TITULO = "Pausar pedidos en línea"
    const val PAUSAR_AYUDA = "La tienda deja de recibir pedidos nuevos durante este tiempo."
    fun pausadaPor(minutos: Int) = "Pedidos en pausa por $minutos min"
    const val PAUSA_REANUDADA = "Pedidos reanudados"
    const val ACEPTAR_TITULO = "¿En cuántos minutos estará listo?"
    fun minutosEtiqueta(minutos: Int) = "$minutos min"
    const val RECHAZAR_TITULO = "¿Por qué lo rechazas?"
    const val CANCELAR = "Cancelar pedido"
    const val CANCELAR_TITULO = "¿Cancelar este pedido?"
    const val CANCELAR_CONFIRMA = "Cancelar pedido"
    const val CANCELAR_VOLVER = "Volver"
    const val CERRAR = "Cerrar"
    const val ENTENDIDO = "Entendido"
    const val TEASER_TITULO = "Pedidos en línea"
    const val TEASER_CUERPO = "Recibe los pedidos de la tienda web de tu negocio y acéptalos desde aquí."
    fun teaserPlan(plan: String) = textoDePlan(plan) { "Incluido en el Plan $it" }
    fun pedidoNumero(folio: String) = "Pedido #$folio"

    // Rappi 2b — textos nuevos: iOS debe copiarlos igual.
    const val SECCION_REPARTO_POR_COBRAR = "Rappi · por cobrar"
    /** «Venta $175 · Propina $20 · Rappi $10»; la propina y la parte de la plataforma se omiten cuando son null (valen 0). */
    fun desgloseDeReparto(venta: String, propina: String?, plataforma: String, terceros: String?) =
        listOfNotNull("Venta $venta", propina?.let { "Propina $it" }, terceros?.let { "$plataforma $it" }).joinToString(" · ")
    fun totalACobrar(monto: String) = "Total a cobrar $monto"
    fun notaDeReparto(plataforma: String, folio: String) = "$plataforma #$folio"
    const val REPARTO_SOLO_EFECTIVO = "Los pedidos de Rappi con tu repartidor se cobran en efectivo."
    const val REPARTO_VACIO = "No hay pedidos de Rappi por cobrar."
    fun mostrandoDe(n: Int, total: Int) = "Mostrando $n de $total"

    // Tienda híbrida (etapa 1, A2) — textos de los mockups v2 §3 y de las reglas de UX: iOS debe copiarlos igual.
    const val SECCION_POR_PAGAR = "Por pagar"
    const val SECCION_POR_ENTREGAR = "Por entregar"
    const val BUSCAR_FOLIO = "Buscar folio o nombre"
    fun folio(folio: String) = "Folio $folio"
    fun yaPago(pagado: String, total: String) = "Ya pagó $pagado de $total"
    fun falta(monto: String) = "Falta $monto"
    fun venceEn(minutos: Int) = "Vence en $minutos min"
    fun venceALas(hora: String) = "Vence a las $hora"
    fun yaVencio(hora: String) = "Venció a las $hora"
    fun pagado(monto: String) = "Pagado $monto"
    /** «W8M2C entregado a Leo»; sin nombre, «W8M2C entregado». */
    fun folioEntregado(folio: String, nombre: String?) =
        nombre?.trim()?.takeIf { it.isNotEmpty() }?.let { "$folio entregado a $it" } ?: "$folio entregado"
    /** El único aviso sin red de los folios (reemplaza al corto de la bandeja cuando hay folios). */
    const val SIN_CONEXION_FOLIOS =
        "Sin conexión: no llegan pedidos nuevos. El efectivo se guarda en el aparato y se sube solo. " +
            "«Cancelar», «Listo» y «Entregado» vuelven con la conexión."
    fun deHaceMin(minutos: Long) = if (minutos <= 0) "(de hace un momento)" else "(de hace $minutos min)"
    const val FOLIOS_ERROR = "No se pudieron leer los folios"
    const val FOLIOS_LEYENDO = "Leyendo folios…"
    fun sinResultadosEntre(cargados: Int) = "Sin resultados entre los $cargados cargados"
    const val SIN_RESULTADOS_ENTRE_AYUDA = "Puede haber más: toca «Cargar más» para seguir buscando."
    const val REINTENTAR = "Reintentar"
    const val LIMPIAR_BUSQUEDA = "Borrar búsqueda"
    const val POR_PAGAR_VACIO = "No hay pedidos por pagar"
    const val POR_PAGAR_VACIO_AYUDA = "Cuando alguien pida por el QR, aparece aquí con su folio y su nombre."
    fun sinResultados(texto: String) = "No encontramos «$texto»"
    // A3 (A2-m5) + rumbo A (Codex r5): una búsqueda sin resultados nunca invita a «venta normal» (puede ser una lista vieja o un
    // folio que se acaba de convertir); esa invitación sólo sale de lo que el SERVIDOR contesta al tocar el folio.
    const val SIN_RESULTADOS_AYUDA = "Revisa que esté bien escrito. Si ya se pagó, búscalo en «Por entregar»."
    // Codex r3 #1: sin red la lista es la copia del aparato; el folio pudo pagarse o cambiar. Nunca se sugiere la venta normal.
    const val SIN_RESULTADOS_SIN_CONEXION = "Sin conexión: la lista puede estar vieja. Búscalo otra vez al volver la conexión."

    // Tienda híbrida (etapa 1, A3) — cobrar y cancelar un folio: iOS debe copiarlos igual.
    const val COBRAR_EN_EFECTIVO = "Cobrar en efectivo"
    /** Al tocar «Cobrar» (o al confirmar el efectivo) con red, el folio ya venció: no se cobra el folio. */
    const val FOLIO_VENCIDO = "Este pedido ya venció: cóbralo como venta normal"
    /** Igual, pero otra caja (o el panel) lo canceló antes de su hora. */
    const val FOLIO_CANCELADO = "Este folio ya se canceló: cóbralo como venta normal"
    /**
     * Ya lo cobraron: «Este folio ya se pagó» + «Lo cobró otra caja a las HH:MM. Ya está en «Por entregar».». Si el cobro salió de
     * ESTE aparato ([enEstaCaja]), no se culpa a otra caja: «Se cobró en esta caja a las HH:MM». [donde]: dónde quedó (uno de salida
     * puede estar esperando su hora, [saleSola]); null = no se sabe y no se dice (hz:a5bfc2b4:D1).
     */
    fun folioYaPagado(hora: String?, enEstaCaja: Boolean = false, donde: String? = YA_ESTA_EN_POR_ENTREGAR) =
        "Este folio ya se pagó. ${if (enEstaCaja) "Se cobró en esta caja" else "Lo cobró otra caja"}" +
            "${hora?.let { " a las $it" }.orEmpty()}.${donde?.let { " $it" }.orEmpty()}"
    const val YA_ESTA_EN_POR_ENTREGAR = "Ya está en «Por entregar»."
    /** hz:a5bfc2b4:D1: uno de salida ya pagado que espera su hora todavía no se entrega. [cuando]: [cuandoSale]. */
    fun saleSola(cuando: String) = "Sale sola $cuando."
    const val CANCELAR_FOLIO = "Cancelar folio"
    fun cancelarFolioTitulo(folio: String) = "¿Cancelar el folio $folio?"
    fun cancelarFolioCuerpo(nombre: String?) =
        (nombre?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it lo verá" } ?: "Lo verá") +
            " cancelado en su celular. Úsalo para un pedido falso o si ya no lo quiere."
    const val NO = "No"
    const val SI_CANCELAR = "Sí, cancelar"
    fun pagadoEnEfectivo(monto: String) = "Pagado en efectivo $monto"
    /** [cuando]: «a las 10:05» o «el 23 dic a las 10:05» ([cuandoSale]). */
    fun pagadoCuando(cuando: String) = "Pagado $cuando"
    // A5 (Codex fase 3-4 r1 #1): un folio cobrado con la terminal ligada que la lista todavía no cuenta. iOS los copia igual.
    const val FOLIO_COBRADO_CON_TARJETA = "Este folio ya se cobró con tarjeta en esta caja."
    // R100: lo mismo para un pedido de «Mi equipo» (vocabulario: «pedido», nunca «folio»). iOS lo copia igual.
    const val PEDIDO_COBRADO_CON_TARJETA = "Este pedido ya se cobró con tarjeta en esta caja."
    // R104: sin red, el saldo de un folio sólo sale de la copia guardada; si no está ahí, no se cobra. iOS lo copia igual.
    const val FOLIO_SIN_SALDO_GUARDADO = "Sin conexión: no se puede confirmar el saldo de este folio."
    const val COBRO_CON_TARJETA_AQUI = "Se cobró con tarjeta en esta caja: se actualiza al volver la conexión"
    fun pagadoConTarjeta(monto: String) = "$PAGADO_CON_TARJETA $monto"

    // Tienda híbrida, parte 2 (A1): el folio con su clienta y sus beneficios, y el cobro con saldo. iOS los copia igual.
    /** La misma frase que el DASHBOARD («Con cuenta: {{name}}»); el nombre es el corto del SERVIDOR («Ana L.»). */
    fun conCuenta(nombre: String) = "Con cuenta: $nombre"
    fun montoDeBeneficio(monto: String) = "−$monto"
    fun beneficiosDeMas(n: Int) = "y $n más"
    /** Un cobro con saldo de esta caja que la lista guardada todavía no cuenta: «Cobrar» no abre otro (pudo ser parcial). */
    const val FOLIO_COBRADO_CON_SALDO = "Este folio ya tiene un cobro con saldo en esta caja: lo que falte se cobra al volver la conexión."

    // D661 (Task 11): pagados con tarjeta en línea en «No, entran solos». Abrir = cobrar. iOS los copia igual.
    const val SECCION_PAGADOS_EN_LINEA = "Pagados en línea · ábrelo para cobrar"
    const val ABRIR_Y_COBRAR = "Abrir y cobrar"
    const val ABRIENDO = "Abriendo…"
    /** Abrir es cobrar una tarjeta: necesita conexión. Se dice en el botón, antes de tocarlo. */
    const val ABRIR_NECESITA_CONEXION = "Abrir y cobrar necesita conexión"
    const val COBRANDO_EN_OTRA_CAJA = "Cobrándose en otra caja…"
    const val PAGADO_EN_LINEA_AYUDA = "Pagó con tarjeta en línea: se cobra al abrirlo y sale su comanda."
    const val PAGADOS_EN_LINEA_SIN_PERMISO = "Pide a quien pueda atender pedidos que lo abra."
    fun totalPagadoEnLinea(monto: String) = "Total $monto"
    /** El resultado de abrir (lo abrió esta caja u otra ya lo había abierto): dónde quedó. */
    fun abiertoEnPorEntregar(folio: String) = "El pedido $folio ya está en «Por entregar»."
    /** Otra caja ya lo abrió y ya se cerró (entregado, «No lo recogió» o devuelto). */
    fun pedidoYaCerrado(folio: String) = "El pedido $folio ya está cerrado: no hay nada que abrir."
    /** Sin red al abrir: no se sabe si llegó; el servidor nunca lo cobra dos veces. */
    const val ABRIR_SIN_CONEXION = "Sin conexión: no se pudo confirmar. Al volver la conexión la lista dice dónde quedó; nunca se cobra dos veces."
    /** Ruling 9: arriba de una comanda cuyo reclamo anterior venció sin confirmarse. */
    const val POSIBLE_REPETIDA = "POSIBLE REPETIDA: revisa si ya salió"
    /** hz:d97109a2:D7: arriba de lo que sale con «Reimprimir»: la impresora que no falló ya lo tiene. */
    const val REIMPRESION = "REIMPRESIÓN: revisa si ya salió"
    // Revisión del PR #308 (Ruling 19): la banda del timbre de los pagados en línea, en cualquier pantalla. iOS los copia igual.
    const val PAGADO_EN_LINEA_POR_ABRIR = "Pedido pagado en línea · ábrelo para cobrar"
    /** La banda: el texto oficial y, con más de uno, cuántos hay por abrir. */
    fun avisoDePagadosEnLinea(n: Int) = if (n > 1) "$PAGADO_EN_LINEA_POR_ABRIR ($n por abrir)" else PAGADO_EN_LINEA_POR_ABRIR
    const val VER = "Ver"
    /** «Ver» tocado a medio cobro: la bandeja espera (hz:d4b40380:D3). */
    const val SE_ABRE_AL_TERMINAR = "Se abre al terminar el cobro"
    // Ronda 2 (R2-2): los cierres de un pedido pagado en línea (los mismos nombres del SERVIDOR y del DASHBOARD). iOS los copia igual.
    const val DEVOLVIENDO = "Devolviendo…"
    const val DEVUELTO = "Devuelto"
    const val NO_LO_RECOGIO = "No lo recogió"

    // «Se prepara al llegar» (pedir sin caja prendida): la tabla «Textos fijos», igual en ANDROID y TPV. iOS los copia igual.
    fun seccionAlLlegar(n: Int) = "Se prepara al llegar · $n"
    const val NOTA_AL_LLEGAR = "Los pidieron antes de que abrieras caja. No van a cocina hasta que el cliente llegue y los cobres."
    /** hz:be9ff982:D1: la misma con alguno ya pagado en línea a la vista: a ésos no se les cobra. */
    const val NOTA_AL_LLEGAR_CON_PAGADOS = "Los pidieron antes de que abrieras caja. No van a cocina hasta que el cliente llegue."
    /** hz:a5bfc2b4:D1: la nota de los que se pidieron para la salida de una clase ([notasDeAlLlegar]). */
    const val NOTA_DE_SALIDA = "Los pidieron para cuando termine su clase: cóbralos cuando pasen y salen solos a su hora."
    /** hz:a5bfc2b4:D1: «Ya llegó» de uno ya pagado que espera su hora: ni se cobra ni se entrega. [cuando]: [cuandoSale]; null = no se sabe. */
    fun pagadoSaleSola(cuando: String?) = "Pagado · sale sola ${cuando ?: "a su hora"}"
    fun paraLaSalida(dia: String, hora: String, clase: String?) = "Para la salida $dia, $hora${clase?.let { " · $it" }.orEmpty()}"
    // hz:a5bfc2b4:D1: los ya pagados que esperan la hora de su salida, en «Por entregar». Los mismos en la TPV. iOS los copia igual.
    const val SALEN_SOLOS = "Salen solos a su hora"
    const val PREPARAR_YA = "Preparar ya"
    fun prepararTitulo(folio: String) = "¿Preparar $folio ya?"
    /** [dia]: «de hoy», «de mañana» o «del 24 dic» ([preguntaDePrepararYa]). */
    fun prepararCuerpo(dia: String, hora: String) = "Es para la salida $dia, $hora. Si lo mandas ahora, sale su comanda en este momento."
    const val SI_PREPARAR = "Sí, preparar"
    fun sePrepara(folio: String) = "$folio se está preparando"
    /**
     * Pasó su hora y esta caja no puede leer la lista. No da por hecho que falte: otra caja con conexión pudo sacar su comanda. El porqué lo dice
     * la franja de arriba de la lista ([SIN_CONEXION_FOLIOS] o [NO_SE_PUDO_LEER]). Igual en la TPV.
     */
    const val ES_SU_HORA_SIN_RED = "Ya es su hora. Si su comanda no ha salido en otra caja, prepáralo: aquí puede salir después."
    /** En el renglón que espera: [SIN_CONEXION_FOLIOS] no nombra este botón y es igual para todos los negocios. */
    const val PREPARAR_SIN_RED = "«Preparar ya» vuelve con la conexión"
    const val DEVUELTO_NO_SE_PREPARA = "Devuelto: este pedido ya no se prepara."
    /**
     * En «Cuentas», en lugar de «Reimprimir comanda». El SERVIDOR manda la misma marca para el que espera su hora (hz:a5bfc2b4:D1) y para el que espera a
     * que la clienta llegue (hz:be9ff982:D1), y sigue en el que se devolvió o se entregó sin llegar: el texto es cierto para todos.
     */
    const val COMANDA_RETENIDA =
        "Su comanda no se imprime aquí. Si espera su hora, sale sola; si espera a que el cliente llegue, se prepara al tocar «Ya llegó» en «Pedidos en línea»."
    const val YA_LLEGO = "Ya llegó"
    fun valeHasta(cuando: String) = "Vale hasta $cuando"
    const val NECESITA_CONEXION = "Necesita conexión"
    const val VENCIO = "Venció"
    const val CANCELADO = "Cancelado"
    const val PRODUCTO_YA_NO_DISPONIBLE = "Producto ya no disponible"
    fun cancelarGuardadoPregunta(folio: String, nombre: String?) =
        nombre?.trim()?.takeIf { it.isNotEmpty() }?.let { "¿Cancelar el pedido $folio de $it? No se le cobra nada." }
            ?: "¿Cancelar el pedido $folio? No se le cobra nada."
    const val NO_CANCELAR = "No cancelar"
    fun nadaPorCobrar(folio: String) = "Folio $folio: no hay nada por cobrar"
    const val YA_QUEDO_PAGADO = "Ya quedó pagado: entrégalo"
    const val YA_SE_ENTREGO = "Este pedido ya se entregó"
    const val SE_CANCELO = "Este pedido se canceló"
    const val VENCIO_COBRALO = "Este pedido venció: cóbralo como venta nueva"
    fun yaNoHay(productos: List<String>) = "Ya no hay ${productos.joinToString(", ")}: cóbralo como venta nueva"
    const val UNO_YA_NO_DISPONIBLE = "Uno de los productos ya no está disponible"
    const val NO_SE_PUEDE_CONVERTIR = "No se puede pasar a cuenta: cóbralo como venta nueva"
    fun noSeComoQuedo(folio: String) = "No sé cómo quedó el pedido $folio: revisa con el gerente antes de cobrar"
    fun cambioDeTotal(ahora: String, antes: String, razon: String) = "Cambió desde la noche: ahora $ahora (era $antes; $razon). ¿Cobrar $ahora?"
    fun fichaInactiva(ahora: String) = "Su cuenta de cliente ya no está activa: ahora $ahora sin sus puntos. ¿Cobrar $ahora?"
    /** Por qué cambió el total, por cada `quitar` del SERVIDOR (lo que no se conoce se omite). */
    val RAZONES_DE_CAMBIO = mapOf(
        "PUNTOS" to "sus puntos ya se usaron en otra compra",
        "PREMIO" to "su premio ya se usó",
        "CUPON" to "su cupón ya no aplica",
    )
    const val CAMBIO_UN_PRECIO = "cambió un precio"
    fun cobrarMonto(monto: String) = "Cobrar $monto"
    const val NO_COBRAR = "No cobrar"
    const val YA_NO_ESTA_EN_LA_LISTA = "Este pedido ya no está en la lista"
    /** Toda salida de «Ya llegó» sin confirmar: tocarlo otra vez es seguro (el SERVIDOR es idempotente por guardado). Igual en la TPV. */
    const val NO_SE_PUDO_CONFIRMAR_LLEGADA = "No se pudo confirmar si ya llegó: vuelve a tocar «Ya llegó» o búscalo en «Por pagar»"
    const val SIN_PERMISO_YA_LLEGO = "Tu puesto ya no puede cobrar pedidos en línea"
    const val SIN_PERMISO_CANCELAR_GUARDADO = "Tu puesto ya no puede cancelar pedidos"
    const val CLIENTA_YA_CANCELO = "El cliente ya lo había cancelado"
    fun yaLlegoComoFolio(folio: String) = "Este pedido ya llegó a caja como folio $folio. Pide a un gerente que lo revise."
    const val GUARDADO_YA_VENCIO = "Este pedido ya venció"
    /** Cancelar contestó algo que esta versión no conoce: no se dice que se canceló. */
    const val NO_SE_PUDO_CANCELAR = "No se pudo cancelar el pedido"
    /** Permisos 4e-1 (hz:1c2e2347:D7): el PIN del gerente ya no sirve para esa acción (mismo texto que la TPV). */
    const val PIN_YA_NO_SIRVE = "La autorización ya no sirve. Pide el PIN otra vez."
    /** Permisos 4e-1: sin red no se pide el PIN (el mismo texto que el teclado y que la TPV). */
    const val PIN_SIN_RED = "Necesitas conexión para pedir autorización"
    /** Permisos 4e-1: «Ya llegó» con el PIN de un gerente, pero esta caja no cobra: la cuenta nació y espera en «Por pagar». */
    fun loCobraQuienPuede(folio: String) = "El folio $folio ya está en «Por pagar»: lo cobra alguien con permiso de cobrar"
    /** Permisos 4e-1: lo que lee el gerente en el teclado del PIN (la acción y el folio). */
    fun motivoDeAccion(accion: com.avoqado.pos.onlineorders.data.AccionDeFolio, folio: String) = when (accion) {
        com.avoqado.pos.onlineorders.data.AccionDeFolio.ACEPTAR -> "Aceptar el pedido $folio"
        com.avoqado.pos.onlineorders.data.AccionDeFolio.RECHAZAR -> "Rechazar el pedido $folio"
        com.avoqado.pos.onlineorders.data.AccionDeFolio.LISTO -> "Marcar listo el pedido $folio"
        com.avoqado.pos.onlineorders.data.AccionDeFolio.ENTREGADO -> "Marcar entregado el pedido $folio"
        com.avoqado.pos.onlineorders.data.AccionDeFolio.CANCELAR -> motivoDeCancelarPedido(folio)
        com.avoqado.pos.onlineorders.data.AccionDeFolio.PREPARAR -> "Preparar ya el pedido $folio"
        com.avoqado.pos.onlineorders.data.AccionDeFolio.YA_LLEGO -> "Ya llegó el pedido $folio"
    }
    fun motivoDeCancelarPedido(folio: String) = "Cancelar el pedido $folio"
    fun motivoYaLlego(folio: String, hasta: String, sin: List<String>) =
        "Ya llegó el pedido $folio · hasta $hasta" + if (sin.isEmpty()) "" else " · sin ${sin.joinToString(" / ")}"
    /** Lo que se quita en «Ya llegó» (`quitar` del SERVIDOR), como lo lee el gerente en el teclado del PIN. */
    val BENEFICIO_QUE_SE_QUITA = mapOf("CUPON" to "cupón", "PREMIO" to "premio", "PUNTOS" to "puntos")
    /** Cancelar sin respuesta: pudo cancelarse; la relectura lo dice. */
    const val NO_SE_PUDO_CONFIRMAR_CANCELACION = "No se pudo confirmar si se canceló"
    /** «Ya llegó» con otro cobro abierto: la cuenta ya existe y espera ahí. */
    fun folioYaEnPorPagar(folio: String) = "El folio $folio ya está en «Por pagar»: cóbralo desde ahí"
    // hz:be9ff982:D1: los ya pagados en línea que esperan a que la clienta llegue. Los mismos en la TPV. iOS los copia igual.
    /** La marca del renglón: el banco todavía no contesta. */
    const val CONFIRMANDO_PAGO_AL_LLEGAR = "Confirmando el pago"
    /** El aviso, si ya se tocó «Ya llegó». */
    const val CONFIRMANDO_PAGO_VUELVE_A_TOCAR = "$CONFIRMANDO_PAGO_AL_LLEGAR: espera unos segundos y vuelve a tocar «Ya llegó». No lo cobres."
    /** Su botón mientras se manda: el de un guardado dice [ABRIENDO] porque sí abre un cobro. */
    const val AVISANDO = "Avisando…"
    const val YA_ESTA_PAGADO = "Ya está pagado: entrégalo"
    const val VENCIO_PAGADO = "Venció: el dueño lo devuelve o lo marca entregado desde el panel. No lo cobres."
    /** Como [NO_SE_PUDO_CONFIRMAR_LLEGADA]: otro toque es seguro (el SERVIDOR es idempotente por pedido). */
    const val NO_SE_PUDO_CONFIRMAR_LLEGADA_DE_PAGADO = "No se pudo confirmar si ya llegó: vuelve a tocar «Ya llegó» o búscalo en «Por entregar»"
    fun noSeComoQuedoPagado(folio: String) = "No sé cómo quedó el pedido $folio: no lo cobres y revisa con el gerente"
    /** El 403 de un pagado. Sin el PIN de gerente prendido el botón ya no está: no se invita a tocarlo otra vez. */
    const val SIN_PERMISO_YA_LLEGO_PAGADO = "Tu puesto ya no puede recibir pedidos en línea"
    const val SIN_PERMISO_YA_LLEGO_PAGADO_CON_PIN = "$SIN_PERMISO_YA_LLEGO_PAGADO: toca «Ya llegó» otra vez y un gerente pone su PIN"
    /** Un rechazo del SERVIDOR: nunca su texto crudo ni «cóbralo como venta nueva» (la cuenta pudo nacer). */
    fun noSePudoAbrir(folio: String) = "No se pudo abrir el pedido $folio: intenta de nuevo"
}

package com.avoqado.pos.giftcards.domain

import com.avoqado.pos.core.util.formatMoneyFromCents

/** Textos comunes del contrato 1b, Q1–Q110 y relevo de teléfono del 22-oct. */
object TextosDeTarjetas {
    const val MOSAICO = "Tarjeta de regalo"
    const val VENDER = "Vender tarjeta"
    const val CONSULTAR = "Consultar saldo"
    const val PRENDER = "Prender tarjetas de regalo"
    const val APAGADAS_PRENDELAS_AQUI = "Las tarjetas de regalo están apagadas. Préndelas aquí arriba."
    const val APAGADAS_PIDELE_A_UN_ADMIN = "Las tarjetas de regalo están apagadas. Pídele a un administrador o al dueño que las prenda."
    const val SIN_PERMISO_PRENDER = "No tienes permiso para prender las tarjetas de regalo. Pídeselo a un administrador o al dueño."
    const val PRENDER_RECHAZADO = "No se prendieron las tarjetas de regalo. Inténtalo de nuevo."
    const val PRENDER_SIN_RESPUESTA = "No pudimos confirmar si se prendieron. Revisa tu conexión e inténtalo de nuevo."
    const val PRENDER_LISTO = "¡Tarjetas de regalo prendidas!"
    // Las mismas reglas y la misma casilla que el panel (locales/es/giftCards.json, `activate`).
    const val PRENDER_TITULO = "Antes de prender las tarjetas de regalo"
    const val PRENDER_INTRO = "Estas reglas protegen a tu negocio y a tus clientes:"
    val PRENDER_REGLAS = listOf(
        "El saldo de cada tarjeta es una deuda de tu negocio con el cliente.",
        "Nunca se cambia por efectivo ni se transfiere.",
        "Hasta $10,000 por tarjeta y menos de $70,000 por compra.",
        "Se factura cuando el cliente la usa.",
        "Sólo se cancela el mismo día y si nunca se usó.",
    )
    const val PRENDER_ACEPTO = "Acepto los Términos y Condiciones y el Aviso de Privacidad"
    const val TERMINOS = "Términos y Condiciones"
    const val AVISO_DE_PRIVACIDAD = "Aviso de Privacidad"
    const val PRENDER_BOTON = "Prender"
    const val SIN_RED = "Sin conexión: las tarjetas de regalo necesitan internet"
    /** Tarjeta de sellos fase 1: el servidor recalculó el premio. No se debitó nada; la venta vuelve al carrito con el monto nuevo. */
    fun premioCambio(montoPesos: Double) =
        "El premio ahora descuenta ${com.avoqado.pos.core.util.formatMoney(montoPesos)}. Revisa el total y vuelve a cobrar."
    const val SIN_PERMISO_VENDER = "No tienes permiso para vender tarjetas de regalo. Pídeselo a tu gerente."
    const val SIN_PERMISO_COBRAR = "No tienes permiso para cobrar con tarjeta de regalo. Pídeselo a tu gerente."
    const val SIN_PERMISO_CONSULTAR = "No tienes permiso para consultar tarjetas de regalo. Pídeselo a tu gerente."
    const val VENTA_CON_ARTICULOS = "La tarjeta se vende en su propia cuenta. Cobra o guarda esta venta primero."
    const val MONTO = "Monto"
    const val OTRO_MONTO = "Otro monto"
    const val COMO_LA_ENTREGAS = "¿Cómo la entregas?"
    const val WHATSAPP = "WhatsApp"
    const val CORREO = "Correo"
    const val IMPRIMIR = "Imprimir"
    const val ENTREGAR_AL_COMPRADOR = "Entregar al comprador"
    const val ENTREGAR_TARJETA = "Entregar tarjeta de regalo"
    const val PARA = "Para (opcional)"
    const val TELEFONO_DE_QUIEN_LA_RECIBE = "Celular de quien la recibe (WhatsApp)"
    /** Ejemplo del campo: sin «+52» delante, que invitaba a escribirlo cuando el campo no lo aceptaba (Flautas, 19-nov). */
    const val EJEMPLO_DE_CELULAR = "Ej. 55 1234 5678"
    const val CELULAR_INVALIDO = "Escribe el celular a 10 dígitos, con o sin +52"
    const val CORREO_INVALIDO = "Revisa el correo"
    const val REVISA_LOS_CAMPOS = "Revisa los campos de la tarjeta"
    const val O_ESCRIBE_OTRO_MONTO = "O escribe otro monto"
    const val CORREO_DE_QUIEN_LA_RECIBE = "Correo de quien la recibe"
    const val MENSAJE = "Mensaje (opcional)"
    const val DE_PARTE_DE = "De parte de"
    const val AGREGAR_OTRA = "Agregar otra tarjeta"
    const val CUENTA_SIN_RED = "Esta cuenta es de tarjetas de regalo; cóbrala cuando vuelva la conexión."
    const val COBRAR_CUENTA_SIN_RED = "Sin conexión: para cobrar esta cuenta necesitas internet"
    const val NOMBRE_EN_CUENTAS = "Tarjetas de regalo"
    const val ACTIVANDO = "Activando…"
    const val ENVIANDO = "Enviando…"
    const val ENVIADA = "Enviada"
    const val NO_SE_PUDO_ENVIAR = "No se pudo enviar"
    const val MOSTRAR_QR = "Mostrar QR"
    const val COMPARTIR_LIGA = "Compartir liga"
    const val REENVIAR = "Reenviar"
    const val CAMBIAR_DESTINO = "Cambiar destino"
    const val ESCANEAR = "Escanear"
    const val TECLEAR_CODIGO = "Teclear código"
    const val TELEFONO = "Teléfono"
    const val PEDIR_CODIGO = "Pedir código"
    const val CODIGO_ENVIADO = "Si ese teléfono tiene tarjetas de regalo, le llegó un código por WhatsApp."
    const val CODIGO_DE_6_DIGITOS = "Código de 6 dígitos"
    const val VERIFICAR = "Verificar"
    const val SALDO_DISPONIBLE = "Saldo disponible"
    const val SALDO_DE_TARJETAS_MOSTRADAS = "Saldo de las tarjetas mostradas"
    const val SIN_VENCIMIENTO = "Sin vencimiento"
    const val FILA_COBRO = "Tarjeta de regalo"
    const val MONTO_CON_SALDO = "Monto a pagar con saldo"
    const val PAGAR_CON_SALDO = "Pagar con saldo"
    const val COMPROBANDO_COBRO = "Comprobando el cobro con saldo…"
    /** Fase 2 (hz:ca384958:D3, Codex r2 #1): con un combo, el SERVIDOR no tiene el cobro de la llave: no se gastó nada. */
    const val COMBO_NO_SE_COBRO = "No se cobró y el premio sigue en el carrito: cobra otra vez."
    const val REGRESAR_SALDO_Y_CANCELAR = "Regresar el saldo y cancelar la cuenta"
    const val REGRESAR_SALDO_CUERPO = "Todo lo que se pagó con tarjeta de regalo en esta cuenta regresa a su misma tarjeta, y la cuenta se cancela. No se entrega efectivo."
    const val COBRAR_CON_ESTA = "Cobrar con esta tarjeta"
    const val CUENTA_NO_ENCONTRADA = "No encontramos esa cuenta"
    const val CUENTA_YA_PAGADA = "Esta cuenta ya está pagada"
    const val REGRESAR_A_LA_TARJETA = "Regresar a la tarjeta"
    const val CANCELAR_VENTA = "Cancelar venta"
    const val LIBERAR = "Liberar"
    const val COMPROBE_NO_DEVUELTO = "Comprobé que el reembolso NO se hizo"
    const val METODO_EN_INFORMES = "Tarjeta de regalo"
    const val VENDIDAS_EN_INFORMES = "Tarjetas de regalo vendidas"
    const val OBLIGATORIO_CON_ENTREGA = "Obligatorio con WhatsApp o correo"
    const val DEVUELVE_COMPLETO = "Ahora reembolsa completo cada cobro de esta venta."
    const val FALTA_DEVOLVER = "Todavía falta reembolsar esto:"
    const val LO_REVISO_DESPUES = "Lo reviso después"
    const val TARJETA_SIN_SALDO = "Esta tarjeta de regalo no tiene saldo."
    const val SALDO_NO_ALCANZA_PROPINA = "El saldo no alcanza para la propina; cobra la propina con otro medio."
    const val SALDO_NO_ALCANZA_PROPINA_COMBO =
        "El saldo alcanza para la venta, pero no para la propina. Usa otra forma de pago o cobra otra vez sin propina."
    const val SALDO_NO_ALCANZA_COMBO = "El saldo no alcanza. El premio combo se cobra en un solo pago: usa otra forma de pago."
    const val PREMIO_CUBRE_TODO = "El premio cubre toda la cuenta: cobra la propina con otro medio."
    const val VENTA_EN_CUENTAS_ABIERTAS = "La venta quedó en Cuentas abiertas."
    const val VALES_SIN_SALDO = "Los vales por área no se pagan con tarjeta de regalo."
    const val MEMBRESIA_SIN_SALDO = "Las membresías no se pagan con tarjeta de regalo."
    const val VENTA_POR_RECUPERAR = "Hay una venta por recuperar: no se pudo cobrar con saldo."
    const val RECUPERAR_VENTA = "Recuperar venta"
    const val TERMINA_LA_VENTA_ACTUAL = "Termina o guarda la venta actual para recuperar ésta."
    const val ESPERA_SINCRONIZAR = "Espera a que se sincronice la venta para cobrar con tarjeta de regalo."
    const val VENTA_LOCAL_SIN_COBROS = "Esta venta quedó guardada en el aparato sin conexión: cóbrala con otro medio."
    const val NO_SE_COBRO_CON_LA_TARJETA = "No se cobró con la tarjeta. Cobra lo que falta en la cuenta."
    const val NO_SE_PUDO_PREPARAR_EL_COBRO = "No se pudo preparar el cobro. Intenta otra vez."
    const val VENTA_GUARDADA_SIN_PAGO = "Esta venta está guardada: mándala a cuenta con \"Pagar después\" y cóbrala desde ahí con la tarjeta de regalo."
    const val VENTA_GUARDADA_CON_PAGO = "Esta venta guardada ya tiene un pago: cobra el resto con otra forma de pago."
    const val NO_SE_PUDO_PREPARAR_LA_CUENTA = "No se pudo preparar la cuenta. Intenta otra vez."
    const val NO_SE_PUDO_RECUPERAR = "No se pudo recuperar la venta. Intenta otra vez."
    const val REINTENTAR = "Reintentar"
    const val CONSULTANDO = "Consultando…"
    const val CUENTA_NO_SE_CANCELO_SIN_RED = "Sin conexión: la cuenta no se canceló. Inténtalo cuando vuelva la conexión."
    /** Permisos 4e-2 (hz:1c2e2347:D7): la respuesta de «Cancelar cuenta» se perdió; no se sabe si se canceló. */
    const val CUENTA_SIN_CONFIRMAR = "No pudimos confirmar si la cuenta se canceló. Vuelve a intentarlo."
    /** Permisos 4e-2 (hz:1c2e2347:D7): respuesta perdida de «Regresar el saldo»; al volver la red sigue sin saberse, así que no se borra. */
    const val REGRESO_SIN_CONFIRMAR = "No pudimos confirmar si el saldo regresó. Vuelve a intentarlo."
    /** Permisos 4e-2 (hz:1c2e2347:D7): lo que lee el gerente en el teclado del PIN. */
    const val CONTEXTO_CANCELAR_CUENTA = "Cancelar la cuenta de tarjetas de regalo"
    const val COBRO_SIN_SINCRONIZAR = "Hay un cobro sin sincronizar de esta venta; espera a que se sincronice."
    const val POR_TERMINAR = "Por terminar"
    const val VENTA_RAPIDA_SIN_ARTICULOS = "Para pagar con tarjeta de regalo, la venta necesita productos del catálogo."
    const val NO_SE_PUDO_GUARDAR = "No se pudo guardar en el aparato; no se mandó nada. Inténtalo de nuevo."
    const val LIGA_COPIADA = "¡Liga copiada!"
    const val CANCELAR_CUENTA = "Cancelar cuenta"
    const val TELEFONO_SIN_TARJETAS = "Ese teléfono no tiene tarjetas de regalo para cobrar."
    const val CERT_TITULO = "TARJETA DE REGALO"
    const val CERT_PARA = "Para:"
    const val CERT_DE = "De:"
    const val CERT_CODIGO = "Código:"
    const val CERT_FOLIO = "Folio:"
    const val CERT_VENCE = "Vence:"
    const val CERT_SIN_VENCIMIENTO = "Sin vencimiento"
    const val CERT_ESCANEA = "Escanea el QR para ver tu saldo y los términos."
    // iOS-PENDIENTE (R20): misma leyenda bajo las barras, sólo si caben.
    const val CERT_BARRAS = "Mismo código en barras, para lectores de rayas."
    const val CERT_NO_EFECTIVO = "No se cambia por efectivo. Quien tenga el código puede usarla: cuídala como efectivo."
    const val COBRO_RECUPERADO = "Cobro con saldo recuperado"
    /** hz:a5bfa5e4:D6 (Codex r3 #7): el cobro se confirmó en segundo plano, fuera de la pantalla que imprime. */
    const val RECUPERADO_Y_PAGADA = "La venta quedó pagada. Si falta su ticket o su comanda, reimprímelos en Más › Cuentas."
    const val CONTINUAR = "Continuar"
    const val ENTENDIDO = "Entendido"
    const val VOLVER_A_CONSULTAR_TARJETAS = "Volver a consultar las tarjetas"
    const val VOLVER_A_CONSULTAR_CUENTA = "Volver a consultar la cuenta"
    /** Tienda híbrida (A1): el resto de un folio no se cobra desde este aviso. iOS lo copia igual. */
    const val FOLIO_FALTA_EN_POR_PAGAR = "Cobra lo que falta en «Pedidos en línea», en «Por pagar»."
    fun cobroRecuperado(montoCents: Int, ultimos4: String, folio: String) =
        "Se terminó un cobro con saldo que había quedado pendiente: se cobraron ${formatMoneyFromCents(montoCents)} con la tarjeta •••• $ultimos4 en la venta #$folio."
    /**
     * hz:6855eadb:D1: franja fija en Cobrar mientras un cobro con saldo de este aparato sigue sin respuesta (tras «Lo reviso
     * después» el carrito queda vacío). [cents] = lo PEDIDO (saldo + propina; el SERVIDOR puede cobrar menos, Codex r1 #2); null si
     * no se pudo leer. No promete cuándo se resuelve (Codex r1 #3: una sesión sin permiso lo deja esperando aun con red). iOS lo
     * copia igual.
     */
    /** hz:655766e6:D1: la sesión no tiene `giftCards:redeem` y el SERVIDOR no le deja revisar el cobro (403). */
    const val SALDO_SIN_PERMISO_PARA_REVISAR = "Pide a alguien con permiso de tarjetas de regalo que entre para revisarlo."
    fun saldoSinConfirmar(n: Int, cents: Int?): String {
        val monto = cents?.let { ": se pidieron ${formatMoneyFromCents(it)}" }.orEmpty()
        return if (n == 1) "Cobro con saldo sin confirmar$monto. Todavía puede cobrarse: no cobres otra vez esa venta."
        else "$n cobros con saldo sin confirmar$monto. Todavía pueden cobrarse: no cobres otra vez esas ventas."
    }
    /** Permisos 4e-3 (hz:1c2e2347:D7): el PIN de la venta ya no sirve y quien está en la caja no es quien la empezó: no se borra. */
    fun ventaDeOtraPersona(nombre: String?) =
        "Esta venta la empezó ${nombre?.takeIf { it.isNotBlank() } ?: "otra persona"}: que la retome con su sesión."
    fun cobrar(totalCents: Int) = "Cobrar ${formatMoneyFromCents(totalCents)}"
    /** hz:a5bfa5e4:D6 (plan B): en la ventana de la cuenta, arriba de «Falta $X de $Y», tras un abono con saldo. */
    fun yaPagoConSaldo(montoCents: Int, last4: String?, quedanCents: Int?) =
        "Ya pagó ${formatMoneyFromCents(montoCents)} con saldo" + (last4?.let { " de la tarjeta •••• $it" } ?: "") +
            (quedanCents?.let { " (a la tarjeta le quedan ${formatMoneyFromCents(it)})" } ?: "") + "."
    /** hz:a5bfa5e4:D6: la cajera salió de la cuenta con saldo sin cobrar lo que falta. */
    const val SALDO_REGRESADO = "Cuenta cancelada"
    const val SALDO_REGRESADO_DETALLE = "El saldo regresó a su tarjeta de regalo."
    const val CUENTA_QUEDO_ABIERTA = "La cuenta sigue abierta con saldo por cobrar. También la encuentras en Más › Cuentas."
    fun yaPago(xCents: Int, yCents: Int) = "Ya pagó ${formatMoneyFromCents(xCents)} con saldo; faltan ${formatMoneyFromCents(yCents)}"
    fun venceEl(fecha: String) = "Vence el $fecha"
    fun entre(minCents: Int, maxCents: Int) = "Entre ${formatMoneyFromCents(minCents)} y ${formatMoneyFromCents(maxCents)}"
    fun totalDebajoDe(topeCents: Int) = "El total debe quedar debajo de ${formatMoneyFromCents(topeCents)}"
    fun cancelarVentaConfirmacion(n: String, k: Int, xCents: Int) = if (k == 1) "Venta #$n: se cancela su tarjeta (${formatMoneyFromCents(xCents)})" else "Venta #$n: se cancelan juntas sus $k tarjetas (${formatMoneyFromCents(xCents)})"
    fun cobroConfirmadoFaltan(cents: Int) = "Cobro con saldo confirmado: faltan ${formatMoneyFromCents(cents)} en la cuenta."
    fun ventaPorTerminar(cents: Int) = "Tienes una venta por terminar: faltan ${formatMoneyFromCents(cents)}."
    fun hayMasTarjetas(n: Int) = "Hay más tarjetas. Se muestran $n; consulta otra con su código o QR."
    fun razon(reason: String?): String? = when (reason) {
        "PENDING" -> "Todavía no se cobra"
        "BLOCKED" -> "Bloqueada"
        "EXPIRED" -> "Vencida"
        "DEACTIVATED" -> "Cancelada"
        "EMPTY" -> "Sin saldo"
        else -> null
    }
}

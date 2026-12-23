package com.avoqado.pos.kiosk.domain

import com.avoqado.pos.core.util.Plurales
import com.avoqado.pos.core.util.palabrasDelPaquete
import com.avoqado.pos.designsystem.components.Country

/**
 * Lo que ve el CLIENTE cuando la segunda cara del equipo trabaja como KIOSCO:
 * se identifica solo, confirma su llegada y compra su paquete sin pedirle nada
 * a nadie.
 *
 * 🔴 Esto NO es [com.avoqado.pos.customerdisplay.CustomerContent], y la
 * tentación de meterlo ahí como un caso más es real. Son cosas opuestas:
 *
 * - `CustomerContent` es un **espejo**. El cajero teclea y el cliente MIRA. La
 *   verdad vive en el carrito; la pantalla del cliente solo la refleja, y su
 *   propio archivo lo declara ("cero matemática de dinero aquí").
 * - `KioskContent` es un **volante**. Aquí no hay cajero: el cliente CONDUCE, y
 *   lo que toca se convierte en un check-in o en un cobro de verdad.
 *
 * Mezclarlos obligaría a que el espejo supiera cuándo NO es espejo, y ese `if`
 * se filtraría a cada estado. Separados, el kiosco no puede romper el mostrador:
 * son dos máquinas que se turnan la misma ventana, nunca la comparten.
 *
 * ## Lo que el kiosco NO hace, por diseño
 *
 * El cliente **nunca elige cuánto se cobra ni a quién**: escoge algo con precio
 * de catálogo y pasa SU tarjeta en la terminal. Por eso el autoservicio no pide
 * PIN de empleado — pedirlo en cada compra sería dejar de ser un kiosco.
 * Devoluciones, descuentos, cortesías, montos libres y efectivo NO viven aquí.
 */
sealed interface KioskContent {

    /** En reposo: no hay ninguna clase dentro de su ventana de check-in. */
    data object Welcome : KioskContent

    /**
     * La clase que está corriendo AHORA, con quién viene. Se abre y se cierra
     * sola: la manda el reloj del negocio, no una persona.
     *
     * 🔴 **Sólo la clase en curso, jamás la agenda del día.** El kiosco mira a
     * la entrada: la lista completa del día pondría los nombres de toda la
     * clientela en una pantalla pública durante horas. Las cuatro personas que
     * van a compartir el salón en diez minutos se van a ver la cara de todos
     * modos — la de las 9 PM no tiene por qué salir a las 6.
     *
     * La ventana la define el servidor y él la vuelve a checar al confirmar
     * (`CHECK_IN_OUTSIDE_WINDOW`, 422): esta pantalla es comodidad, no permiso. Sin red la
     * lista caduca sola al cerrar su ventana ([KioskState.expireRoster]).
     */
    data class Roster(
        val classTitle: String,
        val timeLabel: String,
        val staffLabel: String?,
        val people: List<KioskPerson>,
        /** Se está confirmando a alguien. */
        val busyId: String? = null,
        /**
         * A quién se le acaba de confirmar. Su renglón se abre unos segundos con
         * su lugar y su instructor, y luego se encoge solo.
         *
         * 🔴 Se expande EN SITIO en vez de mandar a una pantalla de "listo": en
         * una clase se registran varias personas seguidas, y una confirmación a
         * pantalla completa dejaría a la de atrás mirando ocho segundos.
         */
        val justConfirmedId: String? = null,
        val failed: Boolean = false,
        /**
         * El último toque se guardó SIN RED y se manda solo (Modo Autoservicio 0.e). No es error: la persona sí llegó, ve
         * su palomita y un aviso en gris.
         */
        val offline: Boolean = false,
        /**
         * Asistencia verificada (16-nov-2026): cuántos lugares ya llegaron y cuántos se esperan. Desde entonces el
         * SERVIDOR no manda nombres ([people] vacío) y la pantalla enseña el QR en vez de la lista.
         */
        val arrivedCount: Int = 0,
        val expectedCount: Int = 0,
        /** Paneles del código abiertos, por reserva; [openPanelId] es el que se ve. */
        val panels: Map<String, KioskCodePanel> = emptyMap(),
        val openPanelId: String? = null,
        /** La clase listada: el código se pide y se confirma para ESTA (Codex r4 #3). */
        val classSessionId: String? = null,
    ) : KioskContent

    /**
     * "¿Cuál es tu teléfono?" — el único dato que pedimos.
     *
     * Sin cuenta y sin contraseña a propósito: alguien parado en la entrada,
     * con prisa, no va a crear una cuenta ni recordar una contraseña. El
     * teléfono ya identifica a quien reservó, haya reservado como invitada o
     * con cuenta — el servidor busca en los dos lados.
     */
    data class Identify(
        val country: Country,
        val national: String,
        val searching: Boolean = false,
        /** Se buscó y no había nada. Distinto de "todavía no busca". */
        val notFound: Boolean = false,
        /** Falló la red o el servidor. Distinto de "no existe". */
        val failed: Boolean = false,
        /** El servidor SÍ contestó y dijo que no (permiso, horario, demasiados intentos): su motivo. Nunca «sin conexión». */
        val rejection: String? = null,
        /**
         * No nulo ⇒ el teléfono es para COMPRAR este paquete, no para buscar una reserva: con él
         * las clases caen a su nombre (D3: sin contacto, Stripe cobraba y no se entregaba nada).
         */
        val forPack: KioskPack? = null,
    ) : KioskContent {
        /** El número completo para su país (ver [nationalDigitsFor]). */
        val canSearch: Boolean get() = national.length in nationalDigitsFor(country) && !searching

        /** E.164 con la lada elegida: «+12025550123», «+525512345678». */
        val phone: String get() = "+${country.dialCode}$national"
    }

    /**
     * La encontramos, y esto es lo que tiene hoy.
     *
     * `sessions` vacío ⇒ vino sin reserva para hoy: no es un error, es el caso
     * de quien pasa a comprar. Por eso la compra no cuelga del check-in.
     */
    data class Found(
        val customerName: String,
        val sessions: List<KioskSession>,
        val working: Boolean = false,
        val failed: Boolean = false,
    ) : KioskContent

    /** Confirmó su llegada. Se va sola al reposo. */
    data class CheckedIn(
        val customerName: String,
        val session: KioskSession,
        /**
         * Tecleó su teléfono SIN RED: la llegada quedó guardada en el aparato y se manda sola. No es error (regla «sin red»):
         * la persona pasa, y la pantalla lo dice en gris, sin nombre (sin red el aparato no sabe de quién es el teléfono).
         */
        val offline: Boolean = false,
        /** Con [offline]: quedó guardada pero NO por falta de red; el servidor contestó que espere (tope o falla suya). */
        val waiting: Boolean = false,
    ) : KioskContent

    /**
     * "¿Quieres un paquete?" — el momento en que el cliente ya está enfrente.
     *
     * 🔴 `selectedId` MARCA, no cobra. El mismo criterio que el upsell del
     * mostrador: un toque que cobrara al instante suena mejor hasta que alguien
     * roza la pantalla con la manga.
     */
    data class Offer(
        val customerName: String,
        val packs: List<KioskPack>,
        val selectedId: String? = null,
        /** El paquete cambió en el servidor ("El paquete cambió"): se enseña el nuevo antes de cobrar. */
        val changed: Boolean = false,
        /** Se están pidiendo los paquetes: «Cargando paquetes…», y otro «Comprar paquete» no hace nada. */
        val loading: Boolean = false,
    ) : KioskContent {
        val selected: KioskPack? get() = packs.firstOrNull { it.id == selectedId }
    }

    /**
     * El pago se hace en el TELÉFONO del cliente, escaneando un QR.
     *
     * Es lo que dice el spec ("CreditPack → PAX o Stripe Checkout como QR") y resuelve
     * tres cosas de una: nadie mete su tarjeta en el aparato compartido de la entrada;
     * el kiosco no tiene que averiguar quién eres antes de cobrarte, así que no se
     * vuelve un buscador de personas; y reutiliza el carril de pago en línea que ya
     * existe y ya está probado, en vez de estrenar código en el camino del dinero.
     *
     * 🔴 [payUrl] en null = todavía se está pidiendo el enlace. La pantalla NO puede
     * enseñar un QR vacío ni decir que ya se puede pagar.
     */
    data class Paying(
        val customerName: String,
        val pack: KioskPack,
        val payUrl: String? = null,
        val failed: Boolean = false,
    ) : KioskContent

    /**
     * Se cobró y el paquete ya es suyo. Con [purchase] (lo que confirmó el SERVIDOR, contratos §2) enseña paquete, folio,
     * clases, vigencia y total con su moneda; sin él (SERVIDOR viejo), sólo el paquete que se eligió.
     *
     * 🔴 Sin nombre ni correo (diseño r4 #31): si la alumna se va sin tocar «Listo», quien sigue en la fila lo ve.
     * Dura 20 s pase lo que pase: ni «Imprimir» ni tocar la pantalla la alargan (r4 #40).
     */
    data class Purchased(
        val pack: KioskPack,
        val purchase: KioskPurchase? = null,
        /** «Vigencia: hasta el …», «Empieza en tu primera clase · N días» o «Sin vencimiento», ya en hora del NEGOCIO. */
        val vigencia: String = vigenciaTexto(pack.validityDays, pack.startsOnFirstClass == true, pack.productTypes),
        /** El aparato trae impresora integrada (y hay compra que imprimir): sólo entonces sale [Imprimir recibo]. */
        val canPrint: Boolean = false,
        val printing: KioskPrint? = null,
    ) : KioskContent

    /**
     * La coach registra SU entrada o SU salida con su PIN, en la pantalla de las alumnas (diseño r4: un solo paso). El
     * SERVIDOR decide qué toca y lo aplica en el mismo toque: no hay un segundo botón que otra persona pueda tocar.
     *
     * 🔴 [pin] sólo se pinta como puntos, y se borra al mandarlo, a los 10 s sin tocar el teclado y al cerrar. No es del
     * reloj ([tickerOwnsScreen]): se cierra a los 30 s sin toques, o 6 s después del resultado.
     */
    data class Coach(
        val pin: String = "",
        val sending: Boolean = false,
        val aviso: CoachAviso? = null,
    ) : KioskContent {
        val canRegister: Boolean
            get() = pin.length >= COACH_PIN_MIN && !sending && aviso !is CoachAviso.Espera && aviso !is CoachAviso.Hecho
    }

    /**
     * Algo se cayó y hay que decirlo en la pantalla, no en un log.
     *
     * 🔴 Un kiosco que se queda mudo es peor que uno que falla: el cliente se
     * queda parado sin saber si sirvió, y nadie del negocio se entera. Siempre
     * hay salida a mano ([onRestart]).
     */
    data class Trouble(
        val message: String,
        /**
         * 🔴 El título por defecto ALARMA, y no todo lo que cae aquí es una falla.
         *
         * "Este negocio todavía no tiene paquetes a la venta" es un estado NORMAL de
         * configuración, y anunciarlo como "Algo salió mal" le dice al cliente que algo
         * se rompió cuando no se rompió nada — y al negocio le esconde que lo único que
         * falta es dar de alta sus paquetes. Se vio en la D3, de frente a la pantalla.
         */
        val title: String = "Algo salió mal",
    ) : KioskContent
}

/** Aviso de arriba de la lista tras confirmar con código. */
sealed interface KioskNotice {
    data class Arrived(val firstName: String, val spotLabel: String?) : KioskNotice
    data object AlreadyArrived : KioskNotice
}

/**
 * Cuántos dígitos nacionales lleva un teléfono según su lada.
 *
 * México (+52) y Norteamérica (+1): exactamente 10 — abajo de eso la búsqueda por coincidencia parcial devolvería a
 * media colonia. Otra lada: de 8 en adelante, como la pantalla del cliente, sin pasar de los 15 dígitos de E.164
 * contando la lada.
 *
 * 🔴 La lada la elige la persona (Codex r1, D3): fija en +52, una clienta con teléfono de EE.UU. tecleaba sus 10
 * dígitos y sus clases podían caer en la ficha de otra persona.
 *
 * 🔴 Y lada + número suman AL MENOS 11 (Codex r2, D3): el SERVIDOR lee «+» + 10 dígitos como un celular mexicano mal
 * guardado (`sinPrefijoMexicanoViejo`, 71 fichas así), así que «+49 20123456» caía en la ficha de «+52 4920123456».
 * Un número así de corto (Cuba +53 con 8, Islandia +354 con 7) se registra en el mostrador.
 */
fun nationalDigitsFor(country: Country): IntRange = com.avoqado.pos.core.util.digitosNacionalesValidos(country.dialCode)

/** Una clase o cita de hoy, ya resuelta por el servidor. Aquí no se calcula nada. */
data class KioskSession(
    val reservationId: String,
    /** "Yoga Flow" */
    val title: String,
    /** "7:00 PM" — ya formateado en hora del NEGOCIO, nunca del aparato. */
    val timeLabel: String,
    /** "con Sofía", o null si no hay quien la imparta asignado. */
    val staffLabel: String?,
    /** Ya hizo check-in antes: se muestra, pero no se le vuelve a pedir. */
    val alreadyCheckedIn: Boolean = false,
    /** «Tapete 4», o null sin acomodo. Mismo dato que [KioskPerson.spotLabel]. */
    val spotLabel: String? = null,
)

/** Un paquete comprable, con su precio de catálogo. El kiosco nunca lo cambia. */
data class KioskPack(
    val id: String,
    /** "10 clases" */
    val name: String,
    /** En centavos, tal como llega del servidor. */
    val priceCents: Int,
    /** "Vence en 3 meses", o null. */
    val detail: String?,
    /** Vigencia que enseñó el kiosco; se manda al comprar para el cotejo «El paquete cambió». */
    val validityDays: Int? = null,
    /** hz:79185340:D6: los días corren desde la primera clase; null = el SERVIDOR no lo mandó (viejo). Se manda al comprar. */
    val startsOnFirstClass: Boolean? = null,
    /** hz:05efe1a4:D3: los tipos de lo que trae, para decir «clase» o «cita»; null = el SERVIDOR no los mandó (viejo). */
    val productTypes: List<String?>? = null,
)

/**
 * La compra que confirmó el SERVIDOR para la D3 (contratos §2). Sin nombre de la alumna, a propósito: la D3 la puede ver quien
 * sigue en la fila. [phone] es el que la persona tecleó en este kiosco: lo pone el aparato, no el SERVIDOR, y sólo viaja al papel:
 * nunca se pinta en la pantalla.
 */
data class KioskPurchase(
    /** El folio («A1B2C3D4»): con él la impresión revisa que siga a la vista ESTA compra. */
    val ref: String,
    val packName: String,
    val items: List<KioskPurchaseItem>,
    val amountPaidCents: Long,
    val currency: String,
    val expiresAt: String?,
    val purchasedAt: String?,
    val venueName: String?,
    /** Codex código r1 #14: la zona de la sucursal que cobró; sin ella, la del negocio de la sesión. */
    val timeZone: String? = null,
    /** Codex código r1 #15: el total de clases que calcula el SERVIDOR (todos los renglones, sin corte). */
    val totalClasses: Int? = null,
    /** Algún renglón es ilimitado: el total es «Ilimitado». */
    val unlimited: Boolean? = null,
    /** hz:79185340:D6: con número y sin [expiresAt], la compra espera su primera clase; con los dos, ya la estrenó. */
    val daysFromFirstClass: Int? = null,
    val phone: String? = null,
    /** hz:05efe1a4:D3: los tipos de lo comprado; null = SERVIDOR viejo. */
    val productTypes: List<String?>? = null,
)

data class KioskPurchaseItem(val name: String, val qty: Int, val unlimited: Boolean)

/** «20 x Clase de yoga» o «Clase de yoga · Ilimitado». El mismo renglón en la pantalla y en el papel. */
fun renglonDeLaCompra(i: KioskPurchaseItem): String = if (i.unlimited) "${i.name} · Ilimitado" else "${i.qty} x ${i.name}"

/** «Clases: Ilimitado» o «20 clases» («Créditos…» si no todo es clase), con lo que calculó el SERVIDOR. Sin ese dato (SERVIDOR viejo), null. */
fun resumenDeClases(p: KioskPurchase): String? {
    val palabras = palabrasDelPaquete(p.productTypes)
    return when {
        p.unlimited == true -> "${palabras.unidades.replaceFirstChar(Char::uppercase)}: Ilimitado"
        else -> p.totalClasses?.let { Plurales.contar(it, palabras.unidad) }
    }
}

/** «$5,900.00 MXN»: con centavos y la moneda en que se cobró (r3 #27). */
fun totalConMoneda(cents: Long, currency: String): String =
    com.avoqado.pos.core.util.formatMoney(cents / 100.0) + " " + currency.uppercase()

/** Lo que pasó al mandar el recibo a la integrada. Nunca «Recibo impreso»: sólo sabemos que se mandó (r3 #24). */
enum class KioskPrint { Sending, Sent, Failed }

/** Sin afirmar el correo (r4 #33): el recibo seguro está en su celular, la página de la compra. */
fun textoDeImpresion(p: KioskPrint): String = when (p) {
    KioskPrint.Sending -> "Mandando a imprimir…"
    KioskPrint.Sent -> "Se mandó a imprimir"
    KioskPrint.Failed -> "No se pudo imprimir. Tu ticket está en tu celular"
}

/**
 * Alguien con lugar en la clase en curso.
 *
 * 🔴 [displayName] es nombre + inicial ("Ana G."), NUNCA el nombre completo ni
 * el teléfono: esto se pinta de cara a la entrada. Alcanza para que alguien se
 * reconozca y no alcanza para que un extraño identifique a nadie.
 */
data class KioskPerson(
    val reservationId: String,
    val displayName: String,
    val checkedIn: Boolean,
    /**
     * Su lugar en el salón, ya legible ("Tapete 3"). Null cuando el negocio no
     * tiene acomodo configurado o la reserva no eligió lugar — que hoy es lo
     * normal, así que la pantalla NO puede darlo por hecho.
     */
    val spotLabel: String? = null,
    /** Lugares de la reserva (un grupo llega junto). */
    val partySize: Int = 1,
    /** Últimos 2 dígitos del teléfono, para distinguir homónimas. */
    val phoneHint: String? = null,
    /** «an•••@gmail.com». */
    val emailHint: String? = null,
    /** La clase del renglón PINTADO: el toque la lleva y el código se pide para ésa (Codex r5 #3). */
    val classSessionId: String? = null,
)

/**
 * ¿Esta pantalla es del RELOJ o de la persona que está enfrente?
 *
 * El kiosco tiene dos dueños. El reloj manda en el reposo y en la lista de la clase: las
 * abre y las cierra solo, sin que nadie toque nada. Todo lo demás —teclear el teléfono,
 * elegir un paquete, mirar el QR de pago— es de quien está ahí parado, y sólo termina con
 * su propio temporizador o porque se sale.
 *
 * 🔴 Existe porque el tick de refresco borraba el teclado a los 25 segundos con la persona
 * todavía tecleando. Se vio en la D3, no en el compilador ni en las pruebas.
 */
fun tickerOwnsScreen(content: KioskContent): Boolean =
    content is KioskContent.Welcome || content is KioskContent.Roster

/**
 * El orden en que se pintan los nombres de la clase.
 *
 * 🔴 Alfabético, y es una decisión de SEGURIDAD, no de estética. El servidor devuelve las
 * reservas en su propio orden y confirmar una llegada MUEVE a esa persona de sitio. En la
 * D3 se vio: Ana tocó su nombre y saltó al final de la lista. En un kiosco eso es
 * peligroso — la siguiente persona ya venía estirando el dedo hacia donde SU nombre estaba
 * hace un segundo, y termina confirmando la llegada de alguien más.
 *
 * Alfabético es el único orden que NO se mueve cuando alguien confirma, y además es como
 * uno busca su propio nombre en una lista.
 */
fun sortRoster(people: List<KioskPerson>): List<KioskPerson> {
    // Con acentos y ñ: "Ñuño" va tras "Nadia", no al final del abecedario.
    val nombre = java.text.Collator.getInstance(java.util.Locale("es", "MX"))
    return people.sortedWith(compareBy(nombre) { it.displayName })
}

package com.avoqado.pos.core.data.network

import com.avoqado.pos.core.domain.PermissionLabels
import kotlinx.serialization.json.contentOrNull

/**
 * Traduce los mensajes que manda el server a algo que un mesero pueda leer.
 *
 * El server escribe sus errores para quien depura: `Permission
 * 'reservations:create' required`. Ese texto llegaba TAL CUAL a la pantalla, así
 * que quien intentaba agendar una cita sin permiso leía una frase en inglés con
 * comillas y dos puntos, sin saber si hizo algo mal, si la app se rompió, ni a
 * quién pedirle ayuda.
 *
 * No se traduce en el server a propósito: ahí el detalle técnico sirve para los
 * logs y para el dashboard. Lo que cambia es lo que ve la persona.
 */


object ServerErrorText {
    private val PERMISSION_REGEX = Regex("""Permission\s+'([^']+)'\s+required""", RegexOption.IGNORE_CASE)
    private val JSON = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private const val CATALOG_GOVERNANCE_REQUIRED = "CATALOG_GOVERNANCE_REQUIRED"
    private const val CATALOG_GOVERNANCE_MESSAGE =
        "Este producto debe crearse o activarse desde el Catálogo maestro."

    /**
     * D59: el SERVIDOR rechaza un cobro NUEVO sobre una cuenta ya pagada con «Order is already paid» (400, sin código). El texto
     * en inglés se queda así en el servidor: las apps viejas lo comparan (cola sin red, tarjetas de regalo). Aquí sólo se dice.
     */
    const val CUENTA_YA_PAGADA = "Esta cuenta ya está pagada. Este cobro no se registró: revisa la cuenta y no la cobres otra vez."

    /** hz:4c6cc82a:D14: igual que arriba, el inglés se queda en el servidor: hay código que lo compara ([RespuestaProhibida]). */
    const val SIN_ACCESO_A_LA_SUCURSAL = "Ya no tienes acceso a esta sucursal. Pide a tu gerente que te active o entra con otra cuenta."
    private const val SIN_ACCESO_EN_INGLES = "No access to this venue"

    /**
     * Una venta nueva a nombre de alguien dado de baja: el rechazo es a propósito (founder, 21-nov), pero llegaba en inglés y con ids
     * (hz:nube0000:na6aaa61). El inglés se queda en el servidor, como los de arriba.
     */
    const val VENDEDOR_DADO_DE_BAJA =
        "La persona a cuyo nombre va esta venta ya no está activa en esta sucursal. Regresa, elige a otra en «Vendiendo» y vuelve a cobrar."
    private val VENDEDOR_DADO_DE_BAJA_EN_INGLES = Regex("""Staff \S+ is not assigned to venue \S+ or is inactive""")

    private const val SIN_PERMISO = "No tienes permiso para hacer esto."

    /** hz:5e806e4b:D10: un «no» guardado, que puede leer cualquiera de la sucursal: «No tienes permiso» le hablaría a quien sí lo tiene. */
    fun paraQuienRevisa(guardado: String): String {
        val mensaje = humanize(guardado, guardado)   // una versión anterior lo guardó como vino del SERVIDOR, en inglés
        if (mensaje == SIN_ACCESO_A_LA_SUCURSAL) return "Quien la mandó ya no tiene acceso a esta sucursal."
        if (mensaje == VENDEDOR_DADO_DE_BAJA) return "La persona a cuyo nombre iba ya no está activa en esta sucursal."
        if (!mensaje.startsWith(SIN_PERMISO)) return mensaje
        val accion = mensaje.substringAfter('«', "").substringBefore('»')
        return if (accion.isEmpty()) "Falta un permiso para esta acción." else "Falta el permiso «$accion»."
    }

    /** [SIN_ACCESO_A_LA_SUCURSAL] si el rechazo dice exactamente eso; si no, `null`. Para la pantalla que enseña su propio error. */
    fun sinAcceso(cuerpo: String?): String? = SIN_ACCESO_A_LA_SUCURSAL.takeIf { mensajeYCodigo(cuerpo).first == SIN_ACCESO_EN_INGLES }

    /**
     * Versión para una excepción, que es lo que llega a la mayoría de los `catch`.
     *
     * Cubre los dos idiomas ajenos que veía el usuario: el del SISTEMA — un
     * `UnknownHostException` llega como "Unable to resolve host ...", en inglés y
     * hablando de DNS— y el del server, que escribe para quien depura. Sin esto,
     * quedarse sin WiFi se leía como si la app estuviera rota.
     *
     * @param offlineMessage qué decir cuando el fallo es de red. Se personaliza
     *   donde la falta de conexión significa algo concreto — el reloj checador,
     *   por ejemplo, EXIGE internet porque el turno vive en el server, y decirlo
     *   evita que alguien se vaya creyendo que marcó.
     */
    fun humanize(
        error: Throwable?,
        fallback: String = "No se pudo completar la acción. Inténtalo de nuevo.",
        offlineMessage: String = "Sin conexión. Revisa la red e inténtalo de nuevo.",
    ): String {
        if (error == null) return fallback
        return when (error) {
            is java.net.UnknownHostException,
            is java.net.SocketException, // ConnectException, NoRouteToHostException, «Connection reset»
            is javax.net.ssl.SSLException,
            -> offlineMessage
            is java.net.SocketTimeoutException,
            -> "El servidor tardó demasiado en responder. Inténtalo de nuevo."
            is java.io.InterruptedIOException,
            -> offlineMessage
            // 🔴 Retrofit: `HttpException.message` es "HTTP 400 Bad Request" y el
            // MOTIVO real viaja en el cuerpo, que nadie leía.
            //
            // Así, un rechazo de negocio perfectamente explicado por el server
            // —"La cuenta origen ya tiene pagos; no se puede fusionar"— llegaba
            // al mesero como "HTTP 400". Visto en la T3 el 2026-08-09 al intentar
            // fusionar cuentas: el aviso no decía nada útil y no había forma de
            // saber qué hacer. Vale para TODA llamada Retrofit de la app, no sólo
            // para fusionar.
            // Sin mensaje del server se va al fallback DEL LLAMADOR ("No se pudo
            // fusionar"), nunca a `error.message`: ese es "HTTP 500
            // Response.error()" y filtrar esa jerga a la pantalla es el mismo
            // defecto que estamos arreglando, sólo que con otro texto.
            is retrofit2.HttpException -> serverMessageFrom(error)?.let { humanize(it, fallback) } ?: fallback
            else -> if (esCorteAMediaRespuesta(error)) offlineMessage else humanize(error.message, fallback)
        }
    }

    /**
     * hz:539f3754:D2: el servidor o la red cortan la conexión a media respuesta. OkHttp lo lanza como un `IOException` a
     * secas («unexpected end of stream on http://…», con un `EOFException` dentro) y su texto en inglés llegaba a la
     * pantalla. Sólo cambia el TEXTO: `isOffline` sigue sin contarlo como sin red a propósito (N6, abajo). Se busca el
     * corte exacto y no cualquier `IOException`: la app lanza varios propios con un texto en español que debe verse.
     */
    private fun esCorteAMediaRespuesta(error: Throwable): Boolean =
        error is java.io.EOFException ||
            error.cause is java.io.EOFException ||
            error.message?.startsWith("unexpected end of stream", ignoreCase = true) == true

    /** `message` y `code` de un cuerpo de error del SERVIDOR (`{ message, code? }`); lo que no se pueda leer, `null`. */
    fun mensajeYCodigo(cuerpo: String?): Pair<String?, String?> = try {
        val raiz = JSON.parseToJsonElement(cuerpo.orEmpty()) as? kotlinx.serialization.json.JsonObject
        fun texto(llave: String) =
            (raiz?.get(llave) as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        texto("message") to texto("code")
    } catch (_: Exception) {
        null to null
    }

    /**
     * hz:dcc82294:D6: el cuerpo del error sin gastarlo. `string()` lo deja vacío para el que sigue, y lo leen dos: quien deja el aviso y la
     * pantalla que lo dice con sus palabras. El segundo se quedaba sin el motivo.
     */
    private fun cuerpoDe(error: retrofit2.HttpException): String? = error.response()?.errorBody()?.source()?.peek()?.readUtf8()

    /**
     * El `message` que el server puso en el cuerpo del error, o null si no vino.
     *
     * Se lee sin gastarlo ([cuerpoDe]) y se atrapa cualquier fallo: un error al
     * explicar un error no puede tumbar la pantalla.
     */
    fun serverMessageFrom(error: retrofit2.HttpException): String? = try {
        val body = cuerpoDe(error)
        if (body.isNullOrBlank()) {
            null
        } else {
            val root = JSON.parseToJsonElement(body)
                .let { it as? kotlinx.serialization.json.JsonObject }
            listOf("message", "error", "errorMessage")
                .firstNotNullOfOrNull { key ->
                    (root?.get(key) as? kotlinx.serialization.json.JsonPrimitive)
                        ?.contentOrNull
                        ?.takeIf { it.isNotBlank() }
                }
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Extrae el error de las fronteras OkHttp que no usan Retrofit. El código
     * estable del catálogo conserva una instrucción útil incluso si una respuesta
     * excepcional omite `message`; los demás errores respetan el texto del server.
     */
    fun fromResponseBody(rawBody: String?, fallback: String): String = try {
        val root = rawBody
            ?.takeIf { it.isNotBlank() }
            ?.let(JSON::parseToJsonElement)
            as? kotlinx.serialization.json.JsonObject
        val code = (root?.get("code") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        val message = listOf("message", "error", "errorMessage")
            .firstNotNullOfOrNull { key ->
                (root?.get(key) as? kotlinx.serialization.json.JsonPrimitive)
                    ?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
            }
        if (code == CATALOG_GOVERNANCE_REQUIRED) {
            message ?: CATALOG_GOVERNANCE_MESSAGE
        } else {
            humanize(message, fallback)
        }
    } catch (_: Exception) {
        fallback
    }

    /**
     * Lo que ve el mesero cuando el server RECHAZA anular, fusionar o cancelar una cuenta.
     *
     * 🔴 El 409 `ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE` tiene texto propio porque el motivo no
     * basta: con fila enfrente hace falta el siguiente movimiento («cancélalo o espera a que
     * termine»), no el diagnóstico. Todo lo demás conserva el mensaje del server.
     */
    fun humanizeCancelacionDeCuenta(error: Throwable?, fallback: String): String {
        if (error !is retrofit2.HttpException) return humanize(error, fallback)
        val body = try {
            cuerpoDe(error)
        } catch (_: Exception) {
            null
        }
        return humanizeCancelacionDeCuentaDesdeCuerpo(body, fallback)
    }

    /** Permisos 4e-2 (hz:1c2e2347:D7): lo mismo con el cuerpo ya leído (quien también lo clasifica lo lee una sola vez). */
    fun humanizeCancelacionDeCuentaDesdeCuerpo(body: String?, fallback: String): String {
        val root = try {
            body?.takeIf { it.isNotBlank() }?.let(JSON::parseToJsonElement) as? kotlinx.serialization.json.JsonObject
        } catch (_: Exception) {
            null
        }
        val code = (root?.get("code") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        if (code == com.avoqado.pos.payment.domain.CancelacionDeCobro.ORDER_CANCEL_BLOCKED_BY_TERMINAL_CHARGE) {
            return com.avoqado.pos.payment.domain.CancelacionDeCobro.COBRO_EN_CURSO_BLOQUEA_CUENTA
        }
        // Ola 4: la cuenta ya no estaba donde se eligió (otra caja la movió, cobró o reabrió la mesa).
        if (code == com.avoqado.pos.tables.domain.ORDER_MOVED) return com.avoqado.pos.tables.domain.CUENTA_CAMBIO_DE_LUGAR
        if (code == com.avoqado.pos.tables.domain.SEPARACION_CAMBIO) return com.avoqado.pos.tables.domain.LA_CUENTA_CAMBIO_DESPUES
        val mensaje = listOf("message", "error", "errorMessage").firstNotNullOfOrNull { llave ->
            (root?.get(llave) as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        }
        return humanize(mensaje, fallback)
    }

    /**
     * Espejo de iOS: distinguir sin-red de fallo real, sin tener la excepción. N6 (Codex r2): es sin red un fallo de
     * TRANSPORTE — el socket (conexión rechazada, sin ruta, cortada), el host, el tiempo agotado sin respuesta o el apretón
     * TLS. Una respuesta del servidor no lo es aunque se corte su cuerpo: quien llama conserva su estado HTTP.
     */
    fun isOffline(error: Throwable?): Boolean = when (error) {
        is java.net.UnknownHostException,
        is java.net.SocketException, // ConnectException, NoRouteToHostException, «Connection reset»
        is java.io.InterruptedIOException,
        is javax.net.ssl.SSLException,
        // La sesión venció y no hubo red para renovarla (Testarudo, 15-oct): es falta de red.
        is SesionSinRenovar,
        -> true
        else -> false
    }

    /**
     * @param raw mensaje del server, tal cual llegó.
     * @param fallback qué decir cuando no hay mensaje.
     */
    fun humanize(raw: String?, fallback: String = "No se pudo completar la acción. Inténtalo de nuevo."): String {
        val text = raw?.trim()
        if (text.isNullOrEmpty()) return fallback

        PERMISSION_REGEX.find(text)?.let { match ->
            val permiso = match.groupValues[1]
            // 🔴 Se nombra la ACCIÓN, nunca el código.
            //
            // Hasta 2026-08-16 aquí se enseñaba el código crudo ("que te active
            // «tpv:read»"), con el argumento de que el administrador lo
            // necesitaba para buscarlo. En hardware se vio lo que costaba: un
            // CASHIER cobrando leyó exactamente eso en la pantalla de propina
            // —la app consulta sola qué terminales PAX están en línea— y el
            // texto no explicaba nada. Queja textual del founder: "tiene
            // tpv:read, no explica la causa real".
            //
            // `PermissionLabels` ya traducía permiso → acción, pero sólo lo
            // usaba el teclado del PIN de gerente. El código sigue existiendo
            // para quien depura: va al logcat en `ForbiddenInterceptor`, que es
            // donde sirve, no en la cara de quien está atendiendo.
            val accion = PermissionLabels.labelOrNull(permiso)
            return if (accion != null) {
                "$SIN_PERMISO Pídele a un administrador que te active «$accion»."
            } else {
                // Sin etiqueta NO se cae al código ni al respaldo metido a
                // fuerzas ("que te active «esta acción»", que suena a app rota):
                // la frase tiene que sostenerse sola.
                "$SIN_PERMISO Pídele a un administrador que te dé permiso para esta acción."
            }
        }

        // D59: cobrar una cuenta que otro aparato (o la cola sin red) ya pagó.
        if (text.equals("Order is already paid", ignoreCase = true)) return CUENTA_YA_PAGADA

        if (text == SIN_ACCESO_EN_INGLES) return SIN_ACCESO_A_LA_SUCURSAL

        if (VENDEDOR_DADO_DE_BAJA_EN_INGLES.matches(text)) return VENDEDOR_DADO_DE_BAJA

        // Otros errores que el server manda en inglés y no significan nada para quien
        // está en el piso.
        if (text.equals("Forbidden", ignoreCase = true) ||
            text.equals("Unauthorized", ignoreCase = true)
        ) {
            return SIN_PERMISO
        }

        return text
    }
}

package com.avoqado.pos.customers.domain

import com.avoqado.pos.customers.data.model.Customer
import java.text.Normalizer

/**
 * Búsqueda de clientes SIN red: la misma regla que el servidor (`GET /customers?search=`), sobre los clientes que esta
 * tablet ya recibió. Con red manda el servidor (busca en TODO el negocio); esto sólo corre cuando no hay.
 *
 * - Teléfono: si el texto tiene ≥ 4 dígitos y sólo `[0-9 +-()]`, se comparan dígitos contra dígitos; si trae más de 10
 *   dígitos y empieza con `521` o `52`, esa lada se quita del texto buscado (los clientes viejos sin lada también casan).
 * - Nombre: cada palabra debe aparecer en el nombre, el apellido o el correo, sin importar mayúsculas ni acentos.
 *
 * 🔴 Antes había TRES copias de un filtro que comparaba el teléfono letra por letra («81 2944 0042» nunca casaba con
 * «+528129440042»). Una sola función, con su tabla de pruebas, para que no vuelvan a divergir.
 */
const val AVISO_SIN_RED_CLIENTES = "Sin conexión: buscando sólo entre los clientes guardados en este aparato"

/**
 * El servidor SÍ contestó, pero con un error (5xx, 401, sin sucursal): la lista sale de lo guardado y se dice, como sin
 * red. Antes caía a lo guardado EN SILENCIO y el cajero veía «No se encontraron clientes» + «Crear cliente» para un
 * cliente que sí existe (revisión A2).
 */
const val AVISO_SERVIDOR_FALLO_CLIENTES = "No se pudo buscar en el servidor: mostrando sólo los clientes guardados en este aparato"

/** hz:e255fb63:D1: se buscó un teléfono o un correo y aquí hay clientes con ese dato oculto: «no se encontró» sería mentira. */
const val AVISO_SOLO_POR_NOMBRE_SIN_RED = "Sin conexión sólo puedes buscar por nombre"
const val AVISO_SOLO_POR_NOMBRE_SERVIDOR = "No se pudo buscar en el servidor: por ahora sólo puedes buscar por nombre"

/** El aviso ámbar cuando la lista sale de lo [guardados]. */
fun avisoDeBusquedaEnGuardados(texto: String, guardados: List<Customer>, sinRed: Boolean): String {
    val soloPorNombre = (esTextoDeTelefono(texto) || '@' in texto) && guardados.any { it.contactoOculto != null }
    return when {
        soloPorNombre -> if (sinRed) AVISO_SOLO_POR_NOMBRE_SIN_RED else AVISO_SOLO_POR_NOMBRE_SERVIDOR
        sinRed -> AVISO_SIN_RED_CLIENTES
        else -> AVISO_SERVIDOR_FALLO_CLIENTES
    }
}

fun esAvisoSoloPorNombre(aviso: String?): Boolean =
    aviso == AVISO_SOLO_POR_NOMBRE_SIN_RED || aviso == AVISO_SOLO_POR_NOMBRE_SERVIDOR

/** «No se encontraron clientes» sólo cuando de verdad se buscó por lo que se escribió. */
fun tituloSinResultados(aviso: String?): String =
    if (esAvisoSoloPorNombre(aviso)) "Busca por nombre" else "No se encontraron clientes"

/** `nombreRepetido` sin red: entre lo [guardados], como lo cuenta el servidor (mismo nombre a la vista). */
fun marcarNombresRepetidos(encontrados: List<Customer>, guardados: List<Customer>): List<Customer> {
    if (encontrados.none { it.contactoOculto != null }) return encontrados
    fun aLaVista(c: Customer) = sinAcentos(c.fullName).trim().replace(ESPACIOS, " ")
    val cuantos = guardados.groupingBy(::aLaVista).eachCount()
    return encontrados.map { if (it.contactoOculto != null && (cuantos[aLaVista(it)] ?: 0) > 1) it.copy(nombreRepetido = true) else it }
}

/** Con [Customer.nombreRepetido]: por qué no se distinguen y cómo encontrar al bueno. Avisa, no bloquea. */
const val AVISO_NOMBRE_REPETIDO = "Hay otra persona con este nombre: pide su teléfono o correo completo"

private val SOLO_TELEFONO = Regex("^[0-9 +\\-()]+$")
private val NO_DIGITO = Regex("[^0-9]")
private val ESPACIOS = Regex("\\s+")

fun filtrarClientesLocal(clientes: List<Customer>, texto: String): List<Customer> {
    val limpio = texto.trim()
    if (limpio.isEmpty()) return clientes

    digitosDeTelefonoBuscado(limpio)?.let { buscado ->
        return clientes.filter { cliente -> cliente.phone?.replace(NO_DIGITO, "")?.contains(buscado) == true }
    }

    val palabras = sinAcentos(limpio).split(ESPACIOS).filter { it.isNotEmpty() }
    return clientes.filter { cliente ->
        val campos = listOfNotNull(cliente.firstName, cliente.lastName, cliente.email).map(::sinAcentos)
        palabras.all { palabra -> campos.any { campo -> campo.contains(palabra) } }
    }
}

/**
 * ¿El texto escrito es un teléfono? Decide si siembra el TELÉFONO o el NOMBRE del alta de cliente. Necesita al menos un
 * dígito: «()» o «-» sueltos no son un teléfono (revisión final, Minor #5).
 */
fun esTextoDeTelefono(texto: String): Boolean =
    texto.isNotBlank() && SOLO_TELEFONO.matches(texto.trim()) && texto.any { it.isDigit() }

/** Los dígitos a buscar si el texto parece teléfono (≥ 4 dígitos), sin la lada sobrante; null si es un nombre. */
internal fun digitosDeTelefonoBuscado(texto: String): String? {
    if (!esTextoDeTelefono(texto)) return null
    val digitos = texto.replace(NO_DIGITO, "")
    if (digitos.length < 4) return null
    return when {
        digitos.length > 10 && digitos.startsWith("521") -> digitos.removePrefix("521")
        digitos.length > 10 && digitos.startsWith("52") -> digitos.removePrefix("52")
        else -> digitos
    }
}

/**
 * Minúsculas y sin acentos («Muñoz» → «munoz»), como `unaccent` + `ILIKE` en el servidor. Sin expresión regular: con ella, cada letra
 * de «Buscar» entre 5,000 productos tardaba 92 ms en una tableta y así 33 (medido el 25-dic, hz:f240839f:D7). La «µ» del teclado y la
 * griega son dos letras: se igualan a mano, porque NFKD también vuelve «½ kg» «1⁄2 kg» y «2 kg» lo encontraba (Codex r2 #2).
 */
internal fun sinAcentos(texto: String): String =
    Normalizer.normalize(texto.lowercase().replace('\u00B5', '\u03BC'), Normalizer.Form.NFD).filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }

/**
 * «{n} de {total}: escribe más para afinar» (auditoría A #10 y B3). La tablet pide 50; el servidor dice cuántos cumplen
 * la búsqueda en TODO el negocio — el exacto (`meta.totalMatches`) aunque haya topado en 5000. Sin «cargar más» a
 * propósito: con texto, afinar es más rápido que hojear.
 * null = no hay nada que decir: sin texto (la lista son los recientes), sin total (servidor viejo), o ya se ven todos.
 */
fun avisoDeMasResultados(texto: String, mostrados: Int, total: Int?, topada: Boolean): String? {
    if (texto.isBlank() || total == null) return null
    if (total <= mostrados && !topada) return null
    return "$mostrados de $total: escribe más para afinar"
}

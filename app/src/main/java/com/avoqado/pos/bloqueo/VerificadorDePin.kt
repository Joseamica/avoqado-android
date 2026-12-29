package com.avoqado.pos.bloqueo

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/*
 * Bloqueo de pantalla con PIN (hz:5e806e4b, docs/audit/2026-11-30-kiosco-lo-que-falto/bloqueo-final.md · «Verificador local»).
 * Con esto la titular destapa al instante, con o sin internet, sin que su PIN salga del aparato. Lo que se guarda no es el PIN:
 * es PBKDF2-HMAC-SHA256 con sal aleatoria y [VerificadorDePin.VUELTAS] vueltas, cifrado con la llave del aparato; la espera de 30 s
 * cada 3 PIN rechazados frena al teclado.
 */

/**
 * Quién tiene el aparato: la persona, la sucursal y la sesión del SERVIDOR (`sid` del token guardado). El `sid` sobrevive a
 * reiniciar la app y a renovar las llaves; la generación en memoria de `SecureStorage` no (vuelve a 0 en cada proceso).
 */
data class SesionDelCandado(val staffId: String, val venueId: String, val sid: String)

/** Lo que el SERVIDOR dijo del PIN de la sesión [sid]: su versión (`"<id de StaffVenue>:<contador>"`) y si tiene PIN. null = no lo dijo. */
@Serializable
data class PinDeLaSesion(val sid: String, val version: String? = null, val tienePin: Boolean? = null)

@Serializable
data class VerificadorDePin(
    val staffId: String,
    val venueId: String,
    val sid: String,
    /** La versión del PIN que el SERVIDOR comparó al aprenderlo. Sólo se compara por igualdad. */
    val pinVersion: String,
    val sal: String,
    val hash: String,
    /** Sin el campo vale [VUELTAS_SIN_CAMPO]: antes se omitía al ser el valor por defecto (Codex bloqueo r4). */
    val vueltas: Int = VUELTAS_SIN_CAMPO,
) {
    fun esDe(sesion: SesionDelCandado?): Boolean =
        sesion != null && staffId == sesion.staffId && venueId == sesion.venueId && sid == sesion.sid

    /** Comparación de tiempo constante. Cuesta ~0.2 s en una D3 con [VUELTAS]: se llama fuera del hilo principal. */
    fun coincide(pin: String): Boolean = runCatching {
        MessageDigest.isEqual(pbkdf2(pin, decodificar(sal), vueltas), decodificar(hash))
    }.getOrDefault(false)

    companion object {
        /**
         * QA D2 en la D3 (1-dic): 120 000 vueltas costaban ~1.5-2 s por intento en una D3 (160 ms en una Mac), y «Entrar» con otro PIN
         * tardaba ~3 s. Con 15 000, ~0.2 s en la D3. Un PIN de 4-10 dígitos no gana mucho con más: el verificador vive cifrado con la
         * llave del aparato y el teclado frena a 3 PIN rechazados. Cada verificador guarda sus vueltas: los de 120 000 siguen abriendo.
         */
        const val VUELTAS = 15_000
        /** Lo que valía un verificador guardado sin `vueltas` (antes de ef888f75 120 000 era el valor por defecto y no se escribía). */
        const val VUELTAS_SIN_CAMPO = 120_000

        /** `encodeDefaults`: las vueltas se escriben SIEMPRE, para que cambiar el valor de fábrica nunca cambie cómo se lee uno guardado. */
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun crear(
            pin: String,
            sesion: SesionDelCandado,
            pinVersion: String,
            aleatorio: SecureRandom = SecureRandom(),
            vueltas: Int = VUELTAS,
        ): VerificadorDePin = derivar(pin, aleatorio, vueltas).para(sesion, pinVersion)

        /**
         * Lo caro (PBKDF2) sin atarlo todavía a una sesión: el relevo por PIN lo calcula MIENTRAS viaja su petición y lo ata a la
         * sesión de quien entra en cuanto llega la respuesta (QA D1 en la D3).
         */
        fun derivar(pin: String, aleatorio: SecureRandom = SecureRandom(), vueltas: Int = VUELTAS): PinDerivado {
            val sal = ByteArray(16).also(aleatorio::nextBytes)
            return PinDerivado(codificar(sal), codificar(pbkdf2(pin, sal, vueltas)), vueltas)
        }

        fun leer(crudo: String?): VerificadorDePin? =
            crudo?.takeIf { it.isNotBlank() }?.let { runCatching { JSON.decodeFromString(serializer(), it) }.getOrNull() }

        fun escribir(v: VerificadorDePin): String = JSON.encodeToString(serializer(), v)

        /** Sólo el PBKDF2: también lo usa la memoria del reloj checador (`MemoriaDelChecador`), con su propia sal. */
        internal fun pbkdf2(pin: String, sal: ByteArray, vueltas: Int): ByteArray {
            val spec = PBEKeySpec(pin.toCharArray(), sal, vueltas, 256)
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }

        private fun codificar(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
        private fun decodificar(s: String): ByteArray = Base64.getDecoder().decode(s)
    }
}

/** El PBKDF2 de un PIN ([VerificadorDePin.derivar]), listo para atarse a una sesión y a su versión. */
class PinDerivado internal constructor(private val sal: String, private val hash: String, private val vueltas: Int) {
    fun para(sesion: SesionDelCandado, pinVersion: String) =
        VerificadorDePin(sesion.staffId, sesion.venueId, sesion.sid, pinVersion, sal, hash, vueltas)
}

enum class EstadoDelVerificador { VIGENTE, VIEJO, NINGUNO }

/**
 * «Vigente» = de ESTA sesión y con la última versión que el SERVIDOR dijo para ella ([ultimaVersion]; si todavía no dijo nada,
 * vale la versión con que se aprendió). «Viejo» = de esta sesión pero el PIN cambió: abre sólo si el SERVIDOR no contesta.
 */
fun estadoDelVerificador(v: VerificadorDePin?, sesion: SesionDelCandado?, ultimaVersion: String?): EstadoDelVerificador = when {
    v == null || !v.esDe(sesion) -> EstadoDelVerificador.NINGUNO
    ultimaVersion == null || v.pinVersion == ultimaVersion -> EstadoDelVerificador.VIGENTE
    else -> EstadoDelVerificador.VIEJO
}

/**
 * La versión del PIN que manda entre la que ya se conoce y la que [llega] (Codex bloqueo r1 #1): la MÁS NUEVA, no la última que se
 * escribió. Una confirmación que el SERVIDOR dio con el PIN anterior y llega después de la huella nueva no regresa la versión. Del
 * mismo `"<id de StaffVenue>:<contador>"` gana el contador mayor (como número); si no se pueden comparar (otra fila de StaffVenue o
 * forma rara), gana la que llega, como antes. null = no se dijo nada.
 */
fun versionMasNueva(conocida: String?, llega: String?): String? {
    if (conocida == null || llega == null) return llega ?: conocida
    val c = conocida.substringAfterLast(':').toIntOrNull()
    val l = llega.substringAfterLast(':').toIntOrNull()
    val mismaFila = conocida.substringBeforeLast(':', "") == llega.substringBeforeLast(':', "")
    return if (mismaFila && c != null && l != null && c > l) conocida else llega
}

/** El `sid` del token (sin verificar la firma: sólo dice a qué sesión pertenece lo guardado). null = token legacy o ilegible. */
fun sidDelToken(token: String?): String? = delToken(token, "sid")

/** De qué sucursal es la sesión de ese token, también sin verificar la firma. */
fun sucursalDelToken(token: String?): String? = delToken(token, "venueId")

private fun delToken(token: String?, campo: String): String? = runCatching {
    val cuerpo = token?.split('.')?.getOrNull(1) ?: return null
    val json = String(Base64.getUrlDecoder().decode(cuerpo.trimEnd('=')), Charsets.UTF_8)
    ((Json.parseToJsonElement(json) as? JsonObject)?.get(campo) as? JsonPrimitive)?.takeIf { it.isString }?.content
}.getOrNull()?.takeIf { it.isNotBlank() }

package com.avoqado.pos.tables.data

import android.util.Log
import android.content.Context
import com.avoqado.pos.tables.presentation.TableOrderViewModel.PendingLine
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** hz:2eb4740a:D14: con qué cliente y grupo se decidió lo que falta por enviar, y hasta qué fila de la cola se tomó en cuenta. */
@Serializable data class GrupoDecidido(val clienteId: String? = null, val grupoId: String? = null, val hasta: Long = 0)

/** Scoped durable drafts. Prepared lines cannot also be restored as new, unsent products. */
@Singleton
class TableRoundDraftStore(private val directory: File, private val alDisco: (File) -> Unit = ::nombreAlDisco) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "table-round-drafts"))
    @Serializable data class Snapshot(
        val pending: List<PendingLine> = emptyList(),
        val rounds: Map<String, List<PendingLine>> = emptyMap(),
        val createdAtLocal: Map<String, Long> = emptyMap(),
        val cachedCheck: OrderDetail? = null,
        val redirectOrderId: String? = null,
        val preparationRouting: Map<String, com.avoqado.pos.printing.routing.PrintConfig> = emptyMap(),
        // nil = historical file whose reverse identities are not proven. Never infer empty.
        val originalOrderIdsQ16: List<String>? = null,
        /** D5 · B2b: esta tablet le mandó al menos una ronda a la cuenta (sólo ella la cobra sin internet). Nunca se apaga. */
        val tomadaAqui: Boolean = false,
        /** D29: rondas rechazadas que el gerente marcó resueltas. Nunca se vuelven a escribir (tampoco desde una pantalla abierta). */
        val descartadas: Set<String> = emptySet(),
        /** hz:14c40593:D4: la cuenta de la que se separó ésta. */
        val separadaDe: String? = null,
        /**
         * hz:14c40593:D4: lo que se fue de esta cuenta a cada cuenta nueva (su llave → los ids y llaves de sus renglones). [cachedCheck] no se
         * toca: quien la enseña le quita esto (`laCuentaALaVista`), y un rechazo lo devuelve con sólo soltarlo.
         */
        val separados: Map<String, Set<String>> = emptyMap(),
        /** hz:0dc01bdd:D1: el tipo de pedido leído, aparte de [cachedCheck]. */
        val tipoVisto: com.avoqado.pos.core.data.sync.TipoVisto? = null,
        /** hz:2eb4740a:D14: va junto a [pending], de quien habla: reabrir la app no vuelve a decidir. */
        val grupo: GrupoDecidido? = null,
    ) {
        /** Una guardada antes de que esto existiera no dice qué traía: vale lo elegido aquí hasta que se vuelva a leer (Codex r5 #2). */
        val elTipoVisto: com.avoqado.pos.core.data.sync.TipoVisto get() = tipoVisto ?: com.avoqado.pos.core.data.sync.TipoVisto(cachedCheck?.orderType, 0)
        /** hz:15ec4b14:D25: la nota leída y hasta qué fila de la cola venía ([notaVista]). */
        val laNotaVista: Pair<String?, Long> get() = notaVista(tipoVisto, cachedCheck)
    }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun file(venueId: String, orderId: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest("$venueId\u0000$orderId".toByteArray()).joinToString("") { "%02x".format(it) }
        return File(directory, "$hash.json")
    }
    private fun read(venueId: String, orderId: String): Snapshot {
        val file = file(venueId, orderId)
        return if (file.exists()) json.decodeFromString(file.readText()) else Snapshot(originalOrderIdsQ16 = emptyList())
    }
    private fun resolved(venueId: String, orderId: String): Pair<String, Snapshot> {
        var current = orderId
        val visited = mutableSetOf<String>()
        repeat(8) {
            check(visited.add(current)) { "No se pudo recuperar la cuenta guardada" }
            val snapshot = read(venueId, current)
            val redirect = snapshot.redirectOrderId ?: return current to snapshot
            check(redirect.isNotBlank()) { "No se pudo recuperar la cuenta guardada" }
            current = redirect
        }
        error("No se pudo recuperar la cuenta guardada")
    }
    fun load(venueId: String, orderId: String): Snapshot = synchronized(diskLock) { resolved(venueId, orderId).second }
    fun loadResolved(venueId: String, orderId: String): Pair<String, Snapshot> = synchronized(diskLock) { resolved(venueId, orderId) }
    internal class UnknownHistoryQ16: IllegalStateException("Falta comprobar el enlace original de la cuenta")

    fun priceReferencesQ16(venueId: String, orderId: String): Set<String> = synchronized(diskLock) {
        val (target, snapshot) = resolved(venueId, orderId)
        val inverse = snapshot.originalOrderIdsQ16 ?: throw UnknownHistoryQ16()
        require(inverse.size <= 98 && inverse.distinct().size == inverse.size)
        val refs = (inverse + orderId + target).toSet()
        require(refs.size <= 100 && refs.all { it.isNotBlank() })
        for (original in inverse) {
            check(resolved(venueId, original).first == target) { "El enlace original de la cuenta sigue incompleto" }
        }
        refs
    }
    fun freezePreparationRouting(venueId: String, orderId: String, roundKey: String,
        config: com.avoqado.pos.printing.routing.PrintConfig): com.avoqado.pos.printing.routing.PrintConfig = synchronized(diskLock) {
        val (targetOrder, snapshot) = resolved(venueId, orderId)
        require(snapshot.rounds.containsKey(roundKey)) { "Primero guarda la ronda en esta cuenta" }
        snapshot.preparationRouting[roundKey]?.let { return@synchronized it }
        write(venueId, targetOrder, snapshot.copy(preparationRouting = snapshot.preparationRouting + (roundKey to config)))
        config
    }
    fun save(venueId: String, orderId: String, pending: List<PendingLine>, rounds: Map<String, List<PendingLine>>, cachedCheck: OrderDetail? = null,
        preparationRouting: Map<String, com.avoqado.pos.printing.routing.PrintConfig> = emptyMap(), tomadaAqui: Boolean = false,
        separadaDe: String? = null, tipoVisto: com.avoqado.pos.core.data.sync.TipoVisto? = null,
        grupo: GrupoDecidido? = null): Snapshot = synchronized(diskLock) {
        val (targetOrder, previous) = resolved(venueId, orderId)
        require(cachedCheck == null || cachedCheck.id == orderId || cachedCheck.id == targetOrder) { "La cuenta no coincide con la guardada en este aparato" }
        require(preparationRouting.keys.all { it in rounds }) { "Primero guarda la ronda en esta cuenta" }
        val stagedIds = rounds.values.flatten().map { it.item.id }.toSet()
        // D29: la pantalla reescribe el borrador entero con las rondas de su MEMORIA; una ya descartada no regresa al disco.
        val vivas = rounds - previous.descartadas
        val now = System.currentTimeMillis()
        val snapshot = Snapshot(pending.filterNot { it.item.id in stagedIds }, vivas,
            vivas.keys.associateWith { previous.createdAtLocal[it] ?: now }, cachedCheck?.copy(id = targetOrder) ?: previous.cachedCheck,
            preparationRouting = (preparationRouting + previous.preparationRouting).filterKeys { it in vivas },
            originalOrderIdsQ16 = previous.originalOrderIdsQ16, tomadaAqui = previous.tomadaAqui || tomadaAqui, descartadas = previous.descartadas,
            separadaDe = separadaDe ?: previous.separadaDe, separados = previous.separados,
            tipoVisto = tipoVisto ?: previous.tipoVisto, grupo = grupo ?: previous.grupo)
        // Agregar un producto no paga la espera del disco; que entre o salga una ronda, o nazca una cuenta separada, sí (hz:f04f51bf:D3).
        write(venueId, targetOrder, snapshot, firme = separadaDe != null || vivas.keys != previous.rounds.keys)
        snapshot
    }

    /**
     * D29 (deuda A4 del D5): el gerente marcó resuelta la ronda que el servidor rechazó. Sale del borrador y su llave queda
     * descartada: `restoreDraft` ya no la vuelve a encolar al reabrir la mesa (una ronda sin fila es la que la app no alcanzó a
     * encolar) y ningún guardado posterior la revive. Si el disco no deja escribir, lanza (la fila rechazada se queda).
     */
    fun descartarRonda(venueId: String, orderId: String, roundKey: String) = synchronized(diskLock) {
        val (targetOrder, snapshot) = resolved(venueId, orderId)
        if (roundKey !in snapshot.rounds) return@synchronized
        write(venueId, targetOrder, snapshot.copy(rounds = snapshot.rounds - roundKey, createdAtLocal = snapshot.createdAtLocal - roundKey,
            preparationRouting = snapshot.preparationRouting - roundKey, descartadas = snapshot.descartadas + roundKey))
    }

    /** hz:14c40593:D4: cambia lo que se fue de la cuenta ([Snapshot.separados]) y devuelve cómo quedó. */
    fun cambiarSeparados(venueId: String, orderId: String, cambio: (Map<String, Set<String>>) -> Map<String, Set<String>>): Map<String, Set<String>> =
        synchronized(diskLock) {
            val (targetOrder, snapshot) = resolved(venueId, orderId)
            cambio(snapshot.separados).also { if (it != snapshot.separados) write(venueId, targetOrder, snapshot.copy(separados = it)) }
        }

    /** Destination is durable BEFORE the alias and the terminal OPEN_TABLE acknowledgement. */
    fun promote(venueId: String, localOrderId: String, orderId: String) {
        com.avoqado.pos.core.data.sync.AdmisionDePrecioQ16.begin(venueId)
        try { synchronized(diskLock) {
        require(localOrderId.isNotBlank() && orderId.isNotBlank())
        val (sourceOrder, source) = resolved(venueId, localOrderId)
        val (targetOrder, target) = resolved(venueId, orderId)
        if (sourceOrder == targetOrder) return@synchronized
        check(sourceOrder == localOrderId) { "La cuenta guardada ya pertenece a otra cuenta" }
        require(source.cachedCheck == null || source.cachedCheck.id == localOrderId)
        require(target.cachedCheck == null || target.cachedCheck.id == targetOrder)
        val inverse = if (source.originalOrderIdsQ16 != null && target.originalOrderIdsQ16 != null)
            (source.originalOrderIdsQ16 + target.originalOrderIdsQ16 + localOrderId).distinct() else null
        require(inverse == null || inverse.size <= 98) { "No se pudo comprobar la identidad completa de la cuenta" }
        val descartadas = source.descartadas + target.descartadas
        val rounds = source.rounds + target.rounds - descartadas
        val stagedIds = rounds.values.flatten().map { it.item.id }.toSet()
        val pending = (source.pending + target.pending).associateBy { it.item.id }.values.filterNot { it.item.id in stagedIds }
        val dates = rounds.keys.associateWith { key ->
            listOfNotNull(source.createdAtLocal[key], target.createdAtLocal[key]).minOrNull() ?: System.currentTimeMillis()
        }
        val routing = (source.preparationRouting + target.preparationRouting).filterKeys { it in rounds }
        write(venueId, targetOrder, Snapshot(pending, rounds, dates, target.cachedCheck ?: source.cachedCheck?.copy(id = targetOrder),
            preparationRouting = routing, originalOrderIdsQ16 = inverse, tomadaAqui = source.tomadaAqui || target.tomadaAqui,
            descartadas = descartadas, separadaDe = source.separadaDe ?: target.separadaDe, separados = source.separados + target.separados,
            tipoVisto = target.tipoVisto ?: source.tipoVisto.takeIf { target.cachedCheck == null },
            grupo = source.grupo ?: target.grupo))
        write(venueId, localOrderId, Snapshot(redirectOrderId = targetOrder))
        } } finally { com.avoqado.pos.core.data.sync.AdmisionDePrecioQ16.end(venueId) }
    }
    private fun write(venueId: String, orderId: String, snapshot: Snapshot, firme: Boolean = true) {
        check(directory.isDirectory || directory.mkdirs()) { "No se pudo guardar la cuenta en este aparato" }
        val target = file(venueId, orderId)
        val temporary = File.createTempFile("draft-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { it.write(json.encodeToString(snapshot).toByteArray()); it.fd.sync() }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (firme) alDisco(target)
        } finally { temporary.delete() }
    }
    companion object {
        // The outbox and the screen have separate store instances over the same files.
        private val diskLock = Any()
    }
}

/**
 * hz:f04f51bf:D3: tras un corte de luz, un cambio de nombre puede no haber pasado y regresa el archivo de antes. Queda firme al mandar al
 * disco también la carpeta; WINDOWS no deja abrirla, y ahí se manda el archivo ya renombrado. Si el disco no deja, queda como antes.
 */
private fun nombreAlDisco(archivo: File) {
    runCatching { FileChannel.open(archivo.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        .recoverCatching { FileChannel.open(archivo.toPath(), StandardOpenOption.WRITE).use { it.force(true) } }
        .onFailure { Log.w("TableRoundDraft", "Lo guardado de la mesa no se pudo mandar al disco", it) }
}

/**
 * hz:15ec4b14:D25: qué nota traía la última lectura de la cuenta y hasta qué fila de la cola ya venía en ella. Sin anotar (la guardó una versión
 * anterior) vale la de la cuenta, y sólo le gana lo que sigue por subir: una nota de este aparato ya confirmada pudo cambiarla otra caja después.
 * Si la cuenta nunca se leyó del SERVIDOR (sin `version`), le gana todo lo escrito aquí. En una cancelada ese texto es «Cancelada: …».
 */
internal fun notaVista(visto: com.avoqado.pos.core.data.sync.TipoVisto?, leida: OrderDetail?): Pair<String?, Long> = when {
    leida?.status == "CANCELLED" -> null to Long.MAX_VALUE
    visto?.notaHasta != null -> visto.nota to visto.notaHasta
    else -> leida?.specialRequests to if (leida?.version == null) 0L else Long.MAX_VALUE
}

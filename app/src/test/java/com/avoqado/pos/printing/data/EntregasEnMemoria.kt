package com.avoqado.pos.printing.data

import com.avoqado.pos.kds.data.local.EntregaKdsPendienteEntity
import com.avoqado.pos.kds.data.local.EntregasKdsPendientesDao
import com.avoqado.pos.kds.data.local.FilaPorEntregar
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** La tabla de entregas en memoria. Como Room, lanza si el contexto ya está cancelado (sin `NonCancellable` no escribe). */
internal class EntregasEnMemoria : EntregasKdsPendientesDao {
    val filas = java.util.concurrent.ConcurrentHashMap<String, EntregaKdsPendienteEntity>()

    /** hz:74e85c6b:D2: cuántos guardados siguen fallando (disco lleno). */
    var fallanLosProximos = 0
    override suspend fun guardar(fila: EntregaKdsPendienteEntity) {
        currentCoroutineContext().ensureActive()
        if (fallanLosProximos > 0) { fallanLosProximos--; throw IllegalStateException("disco lleno") }
        filas[fila.entregaId] = fila
    }

    /** D28 (Codex código r3): la base no deja leer la lista (así cada `quitarPapel` se anota en memoria). */
    var fallaDelVenue = false
    override suspend fun delVenue(venueId: String): List<EntregaKdsPendienteEntity> {
        if (fallaDelVenue) throw IllegalStateException("disco ocupado")
        return filas.values.filter { it.venueId == venueId }.sortedWith(compareBy({ it.creadaEnMillis }, { it.sourceKey }))
    }

    override suspend fun porEntregar(venueId: String): List<FilaPorEntregar> = delVenue(venueId).filter { it.mensajeJson.isNotEmpty() }
        .map { FilaPorEntregar(it.entregaId, it.stationId, it.creadaEnMillis, it.soltadaEnMillis) }

    override suspend fun porId(entregaId: String) = filas[entregaId]

    override suspend fun borrar(entregaId: String): Int {
        currentCoroutineContext().ensureActive()
        return if (filas.remove(entregaId) != null) 1 else 0
    }

    override suspend fun borrarDeLaRonda(venueId: String, prefijo: String): Int {
        currentCoroutineContext().ensureActive()
        return filas.values.filter { it.venueId == venueId && it.sourceKey.startsWith(prefijo) && it.mensajeJson.isNotEmpty() }.count { filas.remove(it.entregaId) != null }
    }

    override suspend fun soltar(entregaId: String, ahora: Long): Int = cambiar(entregaId) { it.copy(soltadaEnMillis = ahora) }

    /** D28 (Codex código r1 #1): la escritura que le quita el papel a la fila falla (disco). */
    var fallaSoltarConTrabajo = false
    override suspend fun soltarConTrabajo(entregaId: String, trabajoJson: String, ahora: Long): Int {
        if (fallaSoltarConTrabajo) throw IllegalStateException("disco ocupado")
        return cambiar(entregaId) { it.copy(trabajoJson = trabajoJson, soltadaEnMillis = ahora) }
    }

    override suspend fun yaEnSuPantalla(entregaId: String): Int = cambiar(entregaId) { it.copy(mensajeJson = "") }

    override suspend fun enLaPantallaDe(venueId: String, stationId: String) =
        delVenue(venueId).filter { it.stationId == stationId && it.mensajeJson.isEmpty() }

    private suspend fun cambiar(entregaId: String, como: (EntregaKdsPendienteEntity) -> EntregaKdsPendienteEntity): Int {
        currentCoroutineContext().ensureActive()
        return if (filas.computeIfPresent(entregaId) { _, fila -> como(fila) } != null) 1 else 0
    }
}

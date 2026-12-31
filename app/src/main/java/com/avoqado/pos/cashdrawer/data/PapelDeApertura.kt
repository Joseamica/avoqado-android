package com.avoqado.pos.cashdrawer.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.printing.data.GuardaDelPrimerByte
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

private val Context.papelDeAperturaDataStore by preferencesDataStore(name = "papel_de_apertura")

/** Lo que la hoja «Abrir caja» pide del papel: si lo quiere y lo que contó (null o vacío = escribió el monto). */
data class PedidoDelPapel(val imprimir: Boolean, val conteo: ConteoDeEfectivo?)

/**
 * El papel del monto inicial (hz:308c6202:D1; founder, 30-dic: opcional, un solo papel, en todos los planes). El ÚNICO que lo imprime: lo
 * llaman los dos caminos que abren la caja («Caja» y la puerta de un cobro) y los dos botones para sacarlo otra vez.
 *
 * 🔴 Nunca detiene la apertura ni el cobro: [alAbrir] regresa al momento y todo corre en su propio alcance. Por eso tampoco usa
 * [SecureStorage] para guardar: en WINDOWS ese archivo escribe en el momento, con el candado que usan las lecturas del cobro.
 * Nada se vuelve a imprimir solo: el papel se firma con la persona enfrente.
 */
@Singleton
class PapelDeApertura internal constructor(
    private val repository: CashDrawerRepository,
    private val printerService: PrinterService,
    private val ajustes: TpvSettingsRepository,
    private val secureStorage: SecureStorage,
    private val disco: DataStore<Preferences>,
    private val alcance: CoroutineScope,
    private val plazoMs: Long,
) {
    @Inject constructor(
        repository: CashDrawerRepository,
        printerService: PrinterService,
        ajustes: TpvSettingsRepository,
        secureStorage: SecureStorage,
        @ApplicationContext context: Context,
    ) : this(repository, printerService, ajustes, secureStorage, context.papelDeAperturaDataStore, alcancePropio(), PLAZO_MS)

    enum class Falla { SIN_IMPRESORA, NO_SALIO }

    /** No salió el papel de [caja]: con ella «Volver a imprimir» saca ESE papel, aunque ya haya otro turno (Codex código r1 #1). */
    data class Aviso(val caja: CashDrawerSessionEntity, val falla: Falla)

    /** La última apertura de este aparato en un negocio: lo que el papel lleva y la caja no guarda, y si ya se le mandó a la impresora. */
    @Serializable
    private data class Nota(
        val sessionId: String,
        val caja: String? = null,
        val aparato: String? = null,
        val conteo: List<String>? = null,
        val intentado: Boolean = false,
    )

    private val candado = Mutex()
    private val enMemoria = disco.data.catch { emit(emptyPreferences()) }.stateIn(alcance, SharingStarted.Eagerly, emptyPreferences())

    private val _imprimiendo = MutableStateFlow(false)
    val imprimiendo: StateFlow<Boolean> = _imprimiendo.asStateFlow()

    private val _aviso = MutableStateFlow<Aviso?>(null)
    /** El papel no salió. Vive en memoria: si la app muere, queda el botón de Caja. */
    val aviso: StateFlow<Aviso?> = _aviso.asStateFlow()

    fun entendido() {
        _aviso.value = null
    }

    /** ¿Este aparato lo tiene prendido en este negocio? Apagado de fábrica. De memoria: se lee al pintar la hoja. */
    fun prendido(): Boolean = secureStorage.venueId?.let { enMemoria.value[llaveDelInterruptor(it)] } ?: false

    /** [caja] YA quedó guardada en el aparato. Recuerda el interruptor y lo que contó, y saca el papel si lo pidió. */
    fun alAbrir(caja: CashDrawerSessionEntity, pedido: PedidoDelPapel) {
        _aviso.value = null
        alcance.launch {
            // Antes de esperar turno: con el papel anterior atorado, 30 s después ya podría ser otra sucursal.
            val negocio = repository.venueName
            val nota = Nota(
                sessionId = caja.id,
                caja = repository.nombreDeLaCaja(caja.cajaId),
                aparato = ajustes.terminalNavigation.value.terminalName,
                conteo = pedido.conteo?.guardar(),
            )
            enSuTurno(ocupado = pedido.imprimir) {
                entendido() // otra vez: el papel de la caja anterior pudo fallar mientras éste esperaba su turno
                runCatching {
                    disco.edit {
                        it[llaveDelInterruptor(caja.venueId)] = pedido.imprimir
                        it[llaveDeLaNota(caja.venueId)] = json.encodeToString(Nota.serializer(), nota)
                    }
                }.onFailure { Log.e(TAG, "No se anotó el papel de la apertura: ${it.message}") }
                // Con el disco malo no sale a ciegas: [sacar] la anota otra vez antes del primer byte, y si no puede lo dice.
                if (pedido.imprimir) avisar(caja, sacar(caja, negocio, nota))
            }
        }
    }

    /** «Volver a imprimir» de la franja (la del aviso) y el botón de Caja (la que se ve): el papel de [caja], no el de la que haya hoy. */
    fun imprimir(caja: CashDrawerSessionEntity, alMandarlo: () -> Unit = {}) {
        if (!_imprimiendo.compareAndSet(expect = false, update = true)) return
        alcance.launch {
            val negocio = repository.venueName
            enSuTurno(ocupado = true) {
                val falla = sacar(caja, negocio, notaDe(caja))
                avisar(caja, falla)
                if (falla == null) alMandarlo()
            }
        }
    }

    /** Si salió, sólo se quita SU aviso: sacar el de la caja que se ve no borra el de otra apertura que sigue sin papel. */
    private fun avisar(caja: CashDrawerSessionEntity, falla: Falla?) {
        if (falla != null) _aviso.value = Aviso(caja, falla) else if (_aviso.value?.caja?.id?.let { esDe(it, caja) } == true) entendido()
    }

    private suspend fun enSuTurno(ocupado: Boolean, trabajo: suspend () -> Unit) = candado.withLock {
        if (ocupado) _imprimiendo.value = true
        try {
            trabajo()
        } finally {
            if (ocupado) _imprimiendo.value = false
        }
    }

    /** null = se mandó. La marca queda EN DISCO antes del primer byte: si la app muere en medio, el siguiente dice REIMPRESIÓN. */
    private suspend fun sacar(caja: CashDrawerSessionEntity, negocio: String, nota: Nota?): Falla? {
        val limite = System.nanoTime() + plazoMs * 1_000_000
        // Aparte, como el recibo del kiosco: el controlador de WINDOWS puede trabarse en una llamada que ni cancelar suelta. Al vencer el plazo
        // se avisa y se sigue sin esperarlo, y la guarda no deja salir lo vencido. Sólo retiene su propia impresora: por ahí no saldría nada.
        val trabajo = alcance.async<Falla?> {
            val impresora = printerService.getDefaultPrinterWithHardwareFallback(PrinterRole.RECEIPT) ?: return@async Falla.SIN_IMPRESORA
            val papel = AperturaTicketBuilder.build(
                caja = caja,
                negocio = negocio,
                nombreDeLaCaja = nota?.caja ?: repository.nombreDeLaCaja(caja.cajaId),
                aparato = nota?.aparato,
                conteo = nota?.conteo?.let { runCatching { ConteoDeEfectivo.recuperar(it) }.getOrNull() },
                reimpresion = nota == null || nota.intentado, // sin nota no se sabe: pudo imprimirlo otro aparato
                impresora = impresora,
            )
            if (nota?.intentado == false) {
                disco.edit { it[llaveDeLaNota(caja.venueId)] = json.encodeToString(Nota.serializer(), nota.copy(intentado = true)) }
            }
            withContext(GuardaDelPrimerByte { System.nanoTime() < limite }) { printerService.sendPrintData(papel, impresora) }
            null
        }
        return try {
            withTimeout(plazoMs) { trabajo.await() }
        } catch (e: Exception) {
            trabajo.cancel()
            Log.e(TAG, "No salió el papel de la apertura: ${e.message}")
            Falla.NO_SALIO
        }
    }

    /** La nota de ESA apertura. Adoptar la caja de otro aparato nunca deja alias. */
    private suspend fun notaDe(caja: CashDrawerSessionEntity): Nota? = runCatching {
        disco.data.first()[llaveDeLaNota(caja.venueId)]
            ?.let { json.decodeFromString(Nota.serializer(), it) }
            ?.takeIf { esDe(it.sessionId, caja) }
    }.getOrNull()

    /** ¿[sessionId] es [caja], aunque el servidor ya le haya cambiado el id? */
    private fun esDe(sessionId: String, caja: CashDrawerSessionEntity) =
        sessionId == caja.id || repository.idDeCajaParaElServidor(sessionId, caja.venueId) == caja.id

    private fun llaveDelInterruptor(venueId: String) = booleanPreferencesKey("imprimir:$venueId")
    private fun llaveDeLaNota(venueId: String) = stringPreferencesKey("nota:$venueId")

    private companion object {
        const val TAG = "PapelDeApertura"
        const val PLAZO_MS = 30_000L
        val json = Json { ignoreUnknownKeys = true }

        /** Lo que truene aquí (Room, preferencias) se queda en la bitácora: por un papel no se cae la app. */
        fun alcancePropio() = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.e(TAG, "El papel de la apertura", e) })
    }
}

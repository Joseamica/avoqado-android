package com.avoqado.pos.settings.domain

import android.content.Context
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** Ajustes › Aspecto. «Como el sistema» es lo de hoy. */
enum class Aspecto(val etiqueta: String) { SISTEMA("Como el sistema"), CLARO("Claro"), OSCURO("Oscuro") }

fun Aspecto.esOscuro(sistemaOscuro: Boolean): Boolean = when (this) {
    Aspecto.SISTEMA -> sistemaOscuro
    Aspecto.CLARO -> false
    Aspecto.OSCURO -> true
}

/** Lo físico de ESTE aparato (como Square: no viaja al SERVIDOR ni a otras cajas). Cada default = lo de hoy. */
data class AjustesDelAparato(
    val aspecto: Aspecto = Aspecto.SISTEMA,
    val carritoALaIzquierda: Boolean = false,
    val escanerConCamara: Boolean = true,
    val sonarSiNoSeCobra: Boolean = true,
)

/** Lo publica la raíz de cada app (`MainActivity`, `AppEscritorio`); fuera de ella, los de hoy. */
val LocalAjustesDelAparato: ProvidableCompositionLocal<AjustesDelAparato> = compositionLocalOf { AjustesDelAparato() }

@Singleton
class PreferenciasDelAparato @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("avoqado_ajustes_del_aparato", Context.MODE_PRIVATE)

    private val _ajustes = MutableStateFlow(
        AjustesDelAparato(
            aspecto = Aspecto.entries.firstOrNull { it.name == prefs.getString(KEY_ASPECTO, null) } ?: Aspecto.SISTEMA,
            carritoALaIzquierda = prefs.getBoolean(KEY_CARRITO_IZQUIERDA, false),
            escanerConCamara = prefs.getBoolean(KEY_ESCANER_CAMARA, true),
            sonarSiNoSeCobra = prefs.getBoolean(KEY_SONAR_NO_COBRO, true),
        ),
    )
    val ajustes: StateFlow<AjustesDelAparato> = _ajustes.asStateFlow()

    /** Un solo hilo, en orden: `commit()` en el hilo de la pantalla la puede trabar si el disco tarda (Codex código r5 #2). */
    @VisibleForTesting
    internal var enSegundoPlano: (Runnable) -> Unit =
        Executors.newSingleThreadExecutor { Thread(it, "ajustes-del-aparato").apply { isDaemon = true } }::execute

    private val _noSeGuardo = MutableStateFlow(false)

    /** El último cambio no se guardó (disco lleno): Ajustes lo dice en ANDROID; WINDOWS ya enseña su «No se pudo guardar». */
    val noSeGuardo: StateFlow<Boolean> = _noSeGuardo.asStateFlow()

    private val encolados = AtomicLong()

    /** Cuántos cambios ya estaban en fila cuando falló el último guardado. Sólo lo toca el hilo que escribe. */
    private var enFilaAlFallar = 0L

    /**
     * La pantalla sólo enseña lo que ya quedó en el disco (founder, 13-dic, «A»; como DataStore de Google). El cambio se calcula
     * y se escribe en el hilo del guardado, en orden y contra lo guardado: dos toques a un interruptor cuentan los dos. Si el
     * aparato no lo guarda, nada cambia y `noSeGuardo` lo avisa. Sin vuelta atrás que pueda dejar la pantalla distinta del disco
     * (Codex código r6 #1), y lo que no se guardó al cerrar la app nunca se enseñó (r6 #2).
     */
    fun cambiar(cambio: (AjustesDelAparato) -> AjustesDelAparato) {
        val turno = encolados.incrementAndGet()
        enSegundoPlano(
            Runnable {
                val nuevos = cambio(_ajustes.value)
                val guardado = prefs.edit()
                    .putString(KEY_ASPECTO, nuevos.aspecto.name)
                    .putBoolean(KEY_CARRITO_IZQUIERDA, nuevos.carritoALaIzquierda)
                    .putBoolean(KEY_ESCANER_CAMARA, nuevos.escanerConCamara)
                    .putBoolean(KEY_SONAR_NO_COBRO, nuevos.sonarSiNoSeCobra)
                    .commit()
                if (guardado) {
                    _ajustes.value = nuevos
                    // Uno bueno que ya estaba en fila cuando otro falló no borra el aviso: lo de antes se perdió (Codex código r7 #1).
                    if (turno > enFilaAlFallar) _noSeGuardo.value = false
                } else {
                    enFilaAlFallar = encolados.get()
                    _noSeGuardo.value = true
                }
            },
        )
    }

    private companion object {
        const val KEY_ASPECTO = "aspecto"
        const val KEY_CARRITO_IZQUIERDA = "carrito_izquierda"
        const val KEY_ESCANER_CAMARA = "escaner_camara"
        const val KEY_SONAR_NO_COBRO = "sonar_no_cobro"
    }
}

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

    /** Lo último que el aparato sí guardó. Sólo lo toca el hilo que escribe. */
    private var ultimoGuardado = _ajustes.value

    /**
     * La pantalla cambia al momento (como antes, con `apply()`) y se escribe en otro hilo. Si el aparato no lo guarda (en WINDOWS,
     * disco lleno: sale «No se pudo guardar»), la pantalla regresa a lo último guardado, porque no puede enseñar un ajuste que al
     * reabrir desaparece (Codex código r4 #4). Si mientras tanto hubo otro cambio, se deja: su propio guardado lo escribe completo.
     */
    fun cambiar(cambio: (AjustesDelAparato) -> AjustesDelAparato) {
        val nuevos = cambio(_ajustes.value)
        _ajustes.value = nuevos
        enSegundoPlano(
            Runnable {
                val guardado = prefs.edit()
                    .putString(KEY_ASPECTO, nuevos.aspecto.name)
                    .putBoolean(KEY_CARRITO_IZQUIERDA, nuevos.carritoALaIzquierda)
                    .putBoolean(KEY_ESCANER_CAMARA, nuevos.escanerConCamara)
                    .putBoolean(KEY_SONAR_NO_COBRO, nuevos.sonarSiNoSeCobra)
                    .commit()
                if (guardado) ultimoGuardado = nuevos else _ajustes.compareAndSet(nuevos, ultimoGuardado)
                _noSeGuardo.value = !guardado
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

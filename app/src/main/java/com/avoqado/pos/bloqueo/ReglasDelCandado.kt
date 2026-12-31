package com.avoqado.pos.bloqueo

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/*
 * Bloqueo de pantalla con PIN (hz:5e806e4b, bloqueo-final.md). Las reglas puras: cuándo se arma, cuándo es reposo, el reloj y los
 * textos. Sin red, sin disco y sin reloj propio: lo de afuera lo pone `CandadoDePantalla`.
 */

/** El ajuste del aparato (`Terminal.screenLockEnabled/Minutes`). [soportado]: el SERVIDOR ya lo manda para este aparato. */
@Serializable
data class AjusteDelBloqueo(val prendido: Boolean = false, val minutos: Int = MINUTOS_DE_FABRICA, val soportado: Boolean = false) {
    companion object {
        const val MINUTOS_DE_FABRICA = 2
        val MINUTOS = listOf(1, 2, 5, 10)
    }
}

/** Los intentos fallidos del teclado del candado, en disco y ligados al `sid`: reiniciar la app no borra la espera. */
@Serializable
data class IntentosDelCandado(val sid: String, val fallos: Int = 0, val esperaHasta: Long = 0)

enum class Armado { APAGADO, ARMADO, FALTA_APRENDER, SIN_PIN, SIN_SESION }

/** Se arma con el ajuste prendido + verificador de quien tiene la sesión. Sin PIN (`sessionHasPin=false`) nunca. */
fun armado(ajuste: AjusteDelBloqueo, sesion: SesionDelCandado?, tienePin: Boolean?, verificador: EstadoDelVerificador): Armado = when {
    !ajuste.prendido -> Armado.APAGADO
    sesion == null -> Armado.SIN_SESION
    tienePin == false -> Armado.SIN_PIN
    verificador == EstadoDelVerificador.NINGUNO -> Armado.FALTA_APRENDER
    else -> Armado.ARMADO
}

/** La franja del POS cuando el ajuste está prendido pero el candado no se puede armar. null = no hay franja. */
fun textoDeLaFranja(a: Armado): String? = when (a) {
    Armado.FALTA_APRENDER -> "El bloqueo de pantalla está prendido: escribe tu PIN para activarlo en este aparato"
    Armado.SIN_PIN -> "Para activar el bloqueo en este aparato necesitas un PIN: pídeselo a un administrador"
    Armado.SIN_SESION -> "Vuelve a iniciar sesión con tu contraseña en este aparato para activar el bloqueo"
    Armado.APAGADO, Armado.ARMADO -> null
}

/** Lo que dice si la ventana del POS está en reposo. Las primeras cuatro las pone la pantalla ([PantallaDelPos]); las dos últimas, el disco. */
data class SenalesDeReposo(
    val enRaizDePestana: Boolean,
    val ventanasAbiertas: Int,
    val cobroAbierto: Boolean,
    val carritoConAbono: Boolean,
    val cobrosSinDesenlace: Int,
    val maquinaCobrando: Boolean,
)

/**
 * Reposo = la raíz de una pestaña que `MainTabsPolicy` muestra, sin ventana del personal, panel o captura abiertos, sin cobro abierto,
 * sin carrito con abono, sin cobros sin desenlace en disco y sin la máquina de efectivo cobrando. Mejor esfuerzo salvo la máquina: si
 * algo a medias se escapa, el candado lo tapa, lo de abajo sigue y la titular destapa con su PIN (founder, «A, basta su PIN»).
 */
fun enReposo(s: SenalesDeReposo): Boolean =
    s.enRaizDePestana && s.ventanasAbiertas == 0 && !s.cobroAbierto && !s.carritoConAbono &&
        s.cobrosSinDesenlace == 0 && !s.maquinaCobrando

/** El reloj del candado: corre sólo en reposo; salir de reposo o tocar lo reinicia. [reloj] es monotónico (cuenta el segundo plano). */
class RelojDelReposo(private val reloj: () -> Long) {
    /** Lo toca el hilo de la pantalla (toques) y el del candado (cada segundo). */
    @Volatile private var desde: Long? = null

    fun actividad() { desde = reloj() }

    /** true = ya pasaron [minutos] en reposo sin que nadie tocara. */
    fun tic(enReposo: Boolean, minutos: Int): Boolean {
        if (!enReposo) {
            desde = null
            return false
        }
        val ahora = reloj()
        val inicio = desde ?: ahora.also { desde = it }
        return ahora - inicio >= minutos * 60_000L
    }
}

const val PIN_INCORRECTO = "PIN incorrecto"
const val FALLOS_ANTES_DE_ESPERAR = 3
const val ESPERA_TRAS_FALLOS_MS = 30_000L

fun textoDeEspera(segundos: Int) = "$FALLOS_ANTES_DE_ESPERAR PIN equivocados: espera $segundos s"

/** Arriba del teclado, ANTES de escribir, cuando el relevo no se puede. null = sí se puede. */
fun textoDelRelevo(nombre: String, pendientes: Int): String? = when {
    pendientes <= 0 -> null
    pendientes == 1 -> "Por ahora sólo entra $nombre: hay 1 operación sin enviar"
    else -> "Por ahora sólo entra $nombre: hay $pendientes operaciones sin enviar"
}

/** Un PIN que no abrió: al tercero seguido, 30 s de espera. */
fun trasUnFallo(i: IntentosDelCandado, ahora: Long): IntentosDelCandado =
    if (i.fallos + 1 >= FALLOS_ANTES_DE_ESPERAR) i.copy(fallos = 0, esperaHasta = ahora + ESPERA_TRAS_FALLOS_MS)
    else i.copy(fallos = i.fallos + 1)

/**
 * Lo que la pantalla del POS le dice al candado (y lo que el candado le dice a la app). Global a propósito, como
 * `PaymentOverlayState`: lo leen el lector de códigos, los atajos de WINDOWS y los avisos que se abren solos, que no tienen inyección.
 */
object PantallaDelPos {
    private val _tapada = MutableStateFlow(false)

    /** La caja está tapada: el lector descarta y los atajos no hacen nada. Los avisos automáticos leen [avisosEsperan]. */
    val tapada: StateFlow<Boolean> = _tapada.asStateFlow()

    private var arranqueDecidido = false
    private val _avisosEsperan = MutableStateFlow(true)

    /**
     * Los avisos que se abren solos (anuncio, 403, saldo recuperado, venta por recuperar) esperan: con la caja tapada y, en un proceso
     * nuevo, hasta que el candado decide el arranque (hz:d1835da2:D1). Si no, al reabrir la app el aviso salía encima de la pantalla
     * de arranque (que no es una ventana), contaba como ventana abierta y la caja arrancaba sin PIN.
     */
    val avisosEsperan: StateFlow<Boolean> = _avisosEsperan.asStateFlow()

    /** Lo llama el candado al terminar de decidir el arranque, por cualquier camino. [si] = false sólo en pruebas (proceso nuevo). */
    internal fun marcarArranqueDecidido(si: Boolean = true) = synchronized(guarda) {
        arranqueDecidido = si
        recalcularAvisos()
    }

    private fun recalcularAvisos() { _avisosEsperan.value = _tapada.value || !arranqueDecidido }

    /** «Crear producto» o «Crear cliente» está guardando: no se cambia de pestaña ni de persona, o lo creado no entra a la venta (hz:94a235df:D3, D4, D7). */
    val guardandoAlta = MutableStateFlow(false)

    /** La ruta actual es la raíz de una pestaña visible. */
    val enRaiz = MutableStateFlow(false)

    /**
     * La caja ya compuso la ruta restaurada (y lo de dentro de su pestaña) y publicó [enRaiz]: el arranque en frío decide con ella
     * (Codex bloqueo r1 #3). Una vez por proceso.
     */
    val rutaConocida = MutableStateFlow(false)

    /** Ventanas del personal, paneles y capturas abiertos: las mismas que ya frenan los atajos (`BarreraDeAtajos`, `HojaConAtajo`). */
    val ventanasAbiertas = MutableStateFlow(0)

    /** El cobro abierto de Cobrar (la entrada común del botón y de F12). */
    val cobroAbierto = MutableStateFlow(false)

    /** «Cambio» de talla o de producto a la vista: también cobra o devuelve con la terminal (hz:7f6c365e:D4). */
    val haciendoUnCambio = MutableStateFlow(false)

    /** Un importe tecleado en Cobrar que todavía no se agrega: vive en la pantalla y se pierde al salir de ella (hz:9a208117:D1). */
    val importeTecleado = MutableStateFlow(false)

    /** El carrito ligado a una venta con un abono («Saldo pendiente»). */
    val carritoConAbono = MutableStateFlow(false)

    /*
     * La máquina de efectivo contra el candado (Codex bloqueo r2 #2): UNA guarda común. Si la máquina apartó o soltó una venta desde
     * que el candado empezó su última revisión, no se tapa; si ya se tapó, «Efectivo en la máquina» no aparta la venta hasta destapar
     * (ese toque, además, ya pega en el candado).
     */
    private val guarda = Any()
    private var cambiosDeLaMaquina = 0L

    /** Lo lee el candado ANTES de su última revisión. */
    internal fun cambiosDeLaMaquina(): Long = synchronized(guarda) { cambiosDeLaMaquina }

    /** La máquina aparta una venta ([apartar]) sólo con la caja destapada. null = tapada, o lo que devolvió [apartar]. */
    fun <T : Any> siNoEstaTapada(apartar: () -> T?): T? = synchronized(guarda) {
        if (_tapada.value) null else apartar()?.also { cambiosDeLaMaquina++ }
    }

    /** La máquina suelta una venta: siempre se suelta, y cuenta como cambio (lo que el candado leyó del disco antes ya no vale). */
    fun alSoltarLaMaquina(soltar: () -> Unit) = synchronized(guarda) {
        soltar()
        cambiosDeLaMaquina++
    }

    /** Tapa sólo si la máquina no apartó ni soltó nada desde [visto]. */
    internal fun taparSi(visto: Long): Boolean = synchronized(guarda) {
        if (cambiosDeLaMaquina != visto) return false
        _tapada.value = true
        recalcularAvisos()
        true
    }

    internal fun marcarTapada(si: Boolean) = synchronized(guarda) {
        _tapada.value = si
        recalcularAvisos()
    }
    internal fun soltarTapada() = marcarTapada(false)
}

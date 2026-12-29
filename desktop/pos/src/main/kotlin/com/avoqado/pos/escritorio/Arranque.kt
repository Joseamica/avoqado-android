package com.avoqado.pos.escritorio

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.room.useReaderConnection
import com.avoqado.escritorio.ActividadDeEscritorio
import com.avoqado.escritorio.CarpetaDeDatos
import com.avoqado.escritorio.Escritorio
import com.avoqado.escritorio.configuracionDeAndroid
import com.avoqado.pos.BuildConfig
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.data.local.database.AvoqadoDatabase
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.customerdisplay.DeviceCapabilitySyncCoordinator
import com.avoqado.pos.kiosk.domain.KioskDriver
import com.avoqado.pos.kiosk.domain.KioskPrefs
import com.avoqado.pos.kiosk.domain.KioskState
import com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator
import com.avoqado.pos.onlineorders.data.VentanaActiva
import com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea
import com.avoqado.pos.pos.data.RefrescoDelCatalogo
import com.avoqado.pos.printing.data.VigilanteDeImpresoras
import com.google.inject.CreationException
import com.google.inject.Injector
import com.google.inject.ProvisionException
import java.awt.GraphicsEnvironment
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.UndeclaredThrowableException
import java.nio.file.FileSystemException
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

object Arranque {
    /** Con este tamaño abre la ventana, y con él se siembra la Configuration antes de la primera petición. */
    val TAMANO_INICIAL = DpSize(1280.dp, 800.dp)

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Lo que en Android hacen el sistema, Hilt y AvoqadoApp.onCreate antes de la primera pantalla.
     * Lanza si lo guardado no se puede leer (preferencias ilegibles, base de otra versión) o si la carpeta es del otro
     * modo ([com.avoqado.escritorio.CarpetaDeOtroModo]): Main lo DICE y sale sin borrar.
     */
    fun abrir(carpeta: Path, produccion: Boolean = BuildConfig.PRODUCCION) {
        // 🔴 Lo primero, antes de abrir preferencias o la base: una carpeta del OTRO modo (producción ↔ prueba) no se abre.
        // Quien llama ya tomó el candado (Main, FasesE2E): nadie más la está marcando.
        CarpetaDeDatos.comprobarModo(carpeta, produccion)
        val actividad = ActividadDeEscritorio(carpeta)
        // 🔴 ANTES de la red: DeviceHeadersInterceptor lee smallestScreenWidthDp UNA vez (by lazy); con 0 diría PHONE toda la sesión.
        actividad.resources.configuration.copiarDe(
            configuracionDeAndroid(TAMANO_INICIAL.width, TAMANO_INICIAL.height, densidadDeLaPantalla()),
        )
        val inyector = Inyector.crear(actividad)   // la actividad, no un Context suelto: findActivity() la busca (ScreenPinningContent)
        // Room abre la base hasta la primera consulta. Se abre aquí (y migra, con respaldo previo) para que una migración
        // que falle truene DENTRO del arranque, con aviso, y no en una corrutina a media venta.
        runBlocking { inyector.getInstance(AvoqadoDatabase::class.java).useReaderConnection { it.usePrepared("SELECT 1") { s -> s.step() } } }
        Escritorio.instalar(actividad, inyector)
        iniciar(inyector, RaizDeEscritorio.lifecycle)
    }

    /** 🔴 Espejo de AvoqadoApp.onCreate (Android): si aquel cambia, éste también. Es parte del costo de mantener la copia. */
    fun iniciar(inyector: Injector, ciclo: Lifecycle) {
        // D661 · Ruling 78: el vigilante se registra (y lee) antes de que exista la ventana: hasta que ella diga que es la activa, la caja
        // no le anuncia a la tienda que aquí avisan los pagados en línea. La prende `PublicarSiLaCajaEsLaVentanaActiva` (Main.kt).
        VentanaActiva.publicar(false)
        ciclo.addObserver(inyector.getInstance(DeviceCapabilitySyncCoordinator::class.java))
        // «Se cobra el precio que vio el cliente»: el catálogo se baja solo al volver a primer plano, cada 5 min y al volver la red.
        ciclo.addObserver(inyector.getInstance(RefrescoDelCatalogo::class.java))
        // «Pedidos en línea»: el vigilante global (insignia, banner y sonido que insiste), espejo de AvoqadoApp.onCreate.
        ciclo.addObserver(inyector.getInstance(VigilanteDePedidosEnLinea::class.java))
        // Rappi/Uber: imprime solo y avisa el pedido de reparto desde cualquier pantalla, espejo de AvoqadoApp.onCreate.
        ciclo.addObserver(inyector.getInstance(com.avoqado.pos.kds.data.VigilanteDeReparto::class.java))
        // El número de «Alertas» y la franja de una reserva de mesa en línea, espejo de AvoqadoApp.onCreate.
        ciclo.addObserver(inyector.getInstance(com.avoqado.pos.notifications.data.VigilanteDeAvisos::class.java))
        VenueTimeZone.set(inyector.getInstance(SecureStorage::class.java).venueTimezone)
        inyector.getInstance(CancelacionDeCobroCoordinator::class.java).start()
        inyector.getInstance(com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta::class.java).start()
        // «La impresora que se encuentra sola» (Android 3cef2f4, 2-oct): al abrir, al volver la red y cada 10 min revisa que
        // cada impresora de red siga en su dirección y avisa al servidor si se movió. En Windows corre igual (red 9100).
        inyector.getInstance(VigilanteDeImpresoras::class.java).start()
        // hz:45c542ef:D4: las checadas guardadas sin internet suben solas, haya sesión o no, espejo de AvoqadoApp.onCreate.
        inyector.getInstance(com.avoqado.pos.timeclock.data.ColaDeChecadas::class.java).start()
        // hz:e255fb63:D1: sube quién abrió el cajón sin una venta, espejo de AvoqadoApp.onCreate.
        inyector.getInstance(com.avoqado.pos.cashdrawer.sinventa.CajonSinVenta::class.java).start()
        inyector.getInstance(KioskDriver::class.java).attach()
        val kioskPrefs = inyector.getInstance(KioskPrefs::class.java)
        val kioskState = inyector.getInstance(KioskState::class.java)
        // Llave propia del kiosco: en escritorio ScreenPinningManager es un reemplazo que no usa esas preferencias, así que
        // `kiosk_enabled` allá sólo lo escribió el kiosco y se conserva tal cual.
        kioskPrefs.migrateLegacyFlag(keepLegacy = true)
        appScope.launch { kioskPrefs.enabled.collect { kioskState.setEnabled(it) } }
    }

    /** La escala de la pantalla principal, la misma que Compose le da a la ventana (LocalDensity). Sin pantalla, 1. */
    private fun densidadDeLaPantalla(): Float =
        if (GraphicsEnvironment.isHeadless()) 1f
        else GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.defaultTransform.scaleX.toFloat()
}

/** Las envolturas de Guice, de la reflexión y de los inicializadores: debajo está la excepción de verdad. */
private val envolturas = listOf(
    ProvisionException::class.java, CreationException::class.java, InvocationTargetException::class.java,
    ExceptionInInitializerError::class.java, UndeclaredThrowableException::class.java,
)

/**
 * Quita SÓLO envolturas y se detiene en la primera excepción que no lo es. La causa de una excepción de la app es
 * detalle para la bitácora: bajo «Preferencias ilegibles…» viene el fallo al apartar el archivo, que es sólo una ruta.
 */
fun causaRaiz(t: Throwable): Throwable =
    generateSequence(t) { e -> e.cause?.takeIf { c -> c !== e && envolturas.any { it.isInstance(e) } } }.take(20).last()

/**
 * Lo que ve el cajero si el arranque truena (en Windows no hay consola). Sólo lo principal: el resto va a la bitácora.
 * Sin [carpeta] (no se pudo resolver, o la bitácora misma falló) no se apunta a unos logs que no existen.
 * [alAbrir] = todavía no terminaba `Arranque.abrir`; después (la ventana tronó) la app no «no abrió»: se cerró.
 */
fun mensajeDeArranqueFallido(t: Throwable, carpeta: Path?, alAbrir: Boolean = true): String {
    val causa = causaRaiz(t)
    val propio = causa.message?.takeIf { it.isNotBlank() }?.lines()?.take(10)?.joinToString("\n")
    val texto = when {
        propio == null -> causa.javaClass.simpleName
        causa is FileSystemException -> "${causa.javaClass.simpleName}: $propio"   // su mensaje es sólo la ruta
        causa is IllegalStateException && propio.contains("migration", ignoreCase = true) ->
            "La base de datos del aparato no se pudo actualizar a esta versión de la app. $propio"
        else -> propio
    }
    val detalle = carpeta?.let { " Detalle en ${it.resolve("logs")}" }.orEmpty()
    val que = if (alAbrir) "No se pudo abrir Avoqado POS" else "Avoqado POS se cerró por un error"
    return "$que: $texto\nNo se borró nada.$detalle"
}

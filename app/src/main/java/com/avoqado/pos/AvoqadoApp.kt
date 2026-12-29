package com.avoqado.pos

import android.app.Application
import androidx.lifecycle.ProcessLifecycleOwner
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.VenueTimeZone
import com.avoqado.pos.customerdisplay.DeviceCapabilitySyncCoordinator
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Inject

@HiltAndroidApp
class AvoqadoApp : Application() {
    @Inject lateinit var secureStorage: SecureStorage
    @Inject lateinit var solicitudesDeTarjeta: com.avoqado.pos.giftcards.data.ResolutorDeSolicitudesDeTarjeta
    @Inject lateinit var kioskDriver: com.avoqado.pos.kiosk.domain.KioskDriver
    @Inject lateinit var kioskPrefs: com.avoqado.pos.kiosk.domain.KioskPrefs
    @Inject lateinit var kioskState: com.avoqado.pos.kiosk.domain.KioskState
    @Inject lateinit var deviceCapabilitySyncCoordinator: DeviceCapabilitySyncCoordinator

    /**
     * «Se cobra el precio que vio el cliente»: la caja baja el catálogo sola (al volver a primer plano, cada 5 min y al
     * volver la red) para que el precio que muestra no pase de las 72 h que el servidor respeta.
     */
    @Inject lateinit var refrescoDelCatalogo: com.avoqado.pos.pos.data.RefrescoDelCatalogo

    /**
     * «Pedidos en línea»: el vigilante global (insignia, banner y sonido que insiste) vive con el PROCESO y se detiene en
     * segundo plano. Espejo obligatorio en `desktop/.../Arranque.iniciar`.
     */
    @Inject lateinit var vigilanteDePedidosEnLinea: com.avoqado.pos.onlineorders.data.VigilanteDePedidosEnLinea

    /** Rappi/Uber: imprime solo y avisa el pedido de reparto desde cualquier pantalla (vive con el PROCESO, como el de arriba). */
    @Inject lateinit var vigilanteDeReparto: com.avoqado.pos.kds.data.VigilanteDeReparto

    /** El número de «Alertas» y la franja de una reserva de mesa en línea (vive con el PROCESO, como los de arriba). */
    @Inject lateinit var vigilanteDeAvisos: com.avoqado.pos.notifications.data.VigilanteDeAvisos

    /**
     * 🔴 Las cancelaciones de cobro se reproducen desde el ARRANQUE DEL PROCESO, no desde la
     * pantalla de cobro ni desde la sesión: una cancelación que quedó a medias cuando la app murió
     * tiene que seguir su camino aunque nadie vuelva a abrir Cobrar, y sobrevive al logout y al
     * cambio de sucursal igual que la llave durable del cobro.
     */
    @Inject lateinit var cancelacionDeCobroCoordinator:
        com.avoqado.pos.payment.data.CancelacionDeCobroCoordinator

    /**
     * «La impresora que se encuentra sola»: revisa que cada impresora de red siga siendo la misma en
     * su dirección (DHCP) y le avisa al servidor cuando se mueve. Desde el arranque del proceso.
     */
    @Inject lateinit var vigilanteDeImpresoras: com.avoqado.pos.printing.data.VigilanteDeImpresoras

    /**
     * hz:45c542ef:D4: las checadas guardadas sin internet suben solas, haya sesión o no (la firma de cada una dice de quién es).
     * Espejo obligatorio en `desktop/.../Arranque.iniciar`.
     */
    @Inject lateinit var colaDeChecadas: com.avoqado.pos.timeclock.data.ColaDeChecadas

    /** hz:e255fb63:D1: sube quién abrió el cajón sin una venta. Espejo obligatorio en `desktop/.../Arranque.iniciar`. */
    @Inject lateinit var cajonSinVenta: com.avoqado.pos.cashdrawer.sinventa.CajonSinVenta

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        // Lifecycle del PROCESO, una sola vez. MainActivity puede reiniciarse o
        // mudarse de display y no debe multiplicar el scheduler.
        ProcessLifecycleOwner.get().lifecycle.addObserver(deviceCapabilitySyncCoordinator)
        ProcessLifecycleOwner.get().lifecycle.addObserver(refrescoDelCatalogo)
        ProcessLifecycleOwner.get().lifecycle.addObserver(vigilanteDePedidosEnLinea)
        ProcessLifecycleOwner.get().lifecycle.addObserver(vigilanteDeReparto)
        ProcessLifecycleOwner.get().lifecycle.addObserver(vigilanteDeAvisos)
        // Hydrate the global venue timezone holder so DTO-level formatters
        // (TransactionModel.timeDisplay etc.) work from the very first compose.
        VenueTimeZone.set(secureStorage.venueTimezone)
        cancelacionDeCobroCoordinator.start()
        solicitudesDeTarjeta.start()
        vigilanteDeImpresoras.start()
        colaDeChecadas.start()
        cajonSinVenta.start()

        // El kiosco: el interruptor del aparato manda, y el motor sólo se
        // enchufa una vez. Apagado (lo normal) esto no hace absolutamente
        // nada — la segunda pantalla sigue siendo el espejo del mostrador.
        kioskDriver.attach()
        // Llave propia del kiosco (antes compartida con «Esconder barras»): se migra UNA vez, ANTES de observar.
        // Sólo una pantalla de presentación (D3) conserva un kiosco que venía "prendido" por la llave vieja.
        kioskPrefs.migrateLegacyFlag(com.avoqado.pos.kiosk.system.KioskBootReceiver.hasPresentationDisplay(this))
        // Se OBSERVA, no se lee una vez: si el negocio prende o apaga el kiosco
        // desde Ajustes, tiene que surtir efecto en el momento y no hasta el
        // siguiente arranque de la app.
        appScope.launch { kioskPrefs.enabled.collect { kioskState.setEnabled(it) } }
    }
}

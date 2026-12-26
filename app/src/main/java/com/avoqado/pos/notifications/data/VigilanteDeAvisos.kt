package com.avoqado.pos.notifications.data

import android.content.Context
import android.media.RingtoneManager
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.notifications.data.model.AppNotification
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** El aviso de una reserva de mesa hecha, cambiada o cancelada en línea (hz:dfe25992:D34): el único que suena y saca franja. */
internal const val RESERVA_DE_MESA_EN_LINEA = "RESERVATION_ONLINE_TABLE"

/**
 * hz:9a208117:D1 · «Alertas» al día sin abrirla: con la app en primer plano vuelve a leer los avisos cada [INTERVALO_MS], al entrar
 * alguien, al cambiar de sucursal y al cambiar la red. De ahí salen el número de la barra ([sinLeer]) y la franja de una reserva de mesa
 * ([deMesa]). Molde: `VigilanteDeReparto`. Se registra en `AvoqadoApp.onCreate` y, en WINDOWS, en `Arranque.iniciar`.
 *
 * - Consulta y no Socket.IO: la app no trae ese cliente, y un aviso que tarda hasta un minuto no justifica estrenarlo.
 * - La primera lista de cada sesión sólo cuenta: lo que ya estaba no suena. Un aviso suena una vez, aunque la lista vuelva a traerlo.
 * - Sin red no pasa nada: el repositorio se traga el error y se queda el último número.
 */
@Singleton
class VigilanteDeAvisos internal constructor(
    private val leer: suspend () -> Unit,
    private val avisos: StateFlow<AvisosDeLaSesion?>,
    /** Sube al entrar o salir alguien y al cambiar de sucursal. */
    private val sesion: StateFlow<Long>,
    private val sucursal: () -> String?,
    private val conectado: StateFlow<Boolean>,
    private val sonar: () -> Unit,
    private val scope: CoroutineScope,
) : DefaultLifecycleObserver {

    @Inject
    constructor(
        repositorio: NotificationsRepository,
        almacen: SecureStorage,
        red: ConnectivityMonitor,
        @ApplicationContext contexto: Context,
    ) : this(
        leer = { repositorio.fetchNotifications() },
        avisos = repositorio.avisos,
        sesion = almacen.generacionDeSesion,
        sucursal = { almacen.venueId },
        conectado = red.isConnected,
        sonar = {
            RingtoneManager.getRingtone(contexto, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play()
        },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    /**
     * Los avisos sin leer de quien usa la caja en la sucursal abierta. En cuanto cambia la sesión queda vacío, sin esperar a la red.
     * ponytail: sobre los 50 más nuevos de la persona en TODAS sus sucursales; con más de 50 más nuevos en las otras contaría de menos.
     * Si pasa, `venueId` opcional en `GET /mobile/notifications` (el servicio ya sabe filtrar).
     */
    private val pendientes: StateFlow<List<AppNotification>> = combine(avisos, sesion) { a, s ->
        if (a == null || a.sello != s) emptyList() else sinLeerDe(a.lista, sucursal())
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val sinLeer: StateFlow<Int> = pendientes.map { it.size }.stateIn(scope, SharingStarted.Eagerly, 0)

    /** Los de mesa que llegaron con la caja abierta y nadie ha visto. */
    private val porAvisar = MutableStateFlow<Set<String>>(emptySet())

    /** El de la franja: el más nuevo. Se va al leerlo, aquí o en otro aparato. */
    val deMesa: StateFlow<AppNotification?> = combine(pendientes, porAvisar) { lista, ids -> lista.firstOrNull { it.id in ids } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private var ciclo: Job? = null

    init {
        scope.launch {
            var sello: Long? = null
            val conocidos = mutableSetOf<String>()
            avisos.collect { a ->
                if (a == null) return@collect
                val primera = a.sello != sello
                if (primera) {
                    sello = a.sello
                    conocidos.clear()
                    porAvisar.value = emptySet()
                }
                val nuevos = a.lista.filter { conocidos.add(it.id) }
                if (primera) return@collect
                val deMesa = sinLeerDe(nuevos, sucursal()).filter { it.type == RESERVA_DE_MESA_EN_LINEA }
                if (deMesa.isEmpty()) return@collect
                porAvisar.update { it + deMesa.map { n -> n.id } }
                try { sonar() } catch (e: Exception) { Log.w("🔔", "No se pudo reproducir el aviso: ${e.message}") }
            }
        }
    }

    /** «Entendido», o abrió «Notificaciones»: la franja se quita; siguen sin leer y en el número. */
    fun entendido() { porAvisar.value = emptySet() }

    @Synchronized
    override fun onStart(owner: LifecycleOwner) {
        ciclo?.cancel()
        ciclo = scope.launch {
            combine(sesion, conectado) { s, c -> s to c }.collectLatest {
                while (isActive) {
                    // Aparte: si entra otra persona no se espera a que venza la petición de la anterior (su respuesta no se publica).
                    scope.launch { leer() }
                    delay(INTERVALO_MS)
                }
            }
        }
    }

    /** En segundo plano no se consulta. Lo que llegue mientras tanto avisa al volver. */
    @Synchronized
    override fun onStop(owner: LifecycleOwner) {
        ciclo?.cancel()
        ciclo = null
    }

    companion object {
        const val INTERVALO_MS = 60_000L
    }
}

/** Los sin leer de [sucursal], más los personales (sin negocio) y los anuncios de Avoqado: el mismo filtro que la campana del DASHBOARD. */
internal fun sinLeerDe(lista: List<AppNotification>, sucursal: String?): List<AppNotification> =
    lista.filter { !it.isRead && (it.venueId == null || it.venueId == sucursal || it.entityType == "PlatformAnnouncement") }

/** «9+»: de ahí en adelante el número exacto ya no ayuda y no cabe en la barra. */
internal fun textoDeSinLeer(cuantos: Int): String = if (cuantos > 9) "9+" else "$cuantos"

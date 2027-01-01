package com.avoqado.pos.printing.data

import android.content.Context
import android.util.Log
import com.avoqado.pos.core.data.local.firmes
import com.avoqado.pos.core.domain.printing.CAMBIO_LA_NOTA
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * La comanda que no salió, guardada en el APARATO.
 *
 * 🔴 Existe por el P1 #7 de la auditoría de Codex (2026-09-07): el reintento vivía SÓLO en
 * memoria (variables locales de una corrutina en `viewModelScope`). Si la app moría a media
 * espera —se cierra, la mata el sistema, se reinicia la tablet— el trabajo desaparecía sin
 * dejar rastro, y la única recuperación (abrir el pedido en Pedidos y reimprimir) depende de un
 * GET al servidor: justo lo que NO hay cuando el local se queda sin internet.
 *
 * 🔴 **No reimprime sola al arrancar, y es deliberado.** Si la app murió, lo más probable es que
 * alguien ya le cantara el pedido a la cocina o lo escribiera a mano; sacar el papel horas
 * después sería el ticket duplicado que toda esta ronda existe para evitar. Lo que hace es
 * DEVOLVER EL AVISO: al abrir, el cajero ve «no salió la comanda del pedido X» con su botón, y
 * decide él. Es la misma frontera que en el resto del trabajo — la máquina insiste, la persona
 * duplica.
 */
@Singleton
class ComandasPendientesStore @Inject constructor(
    /**
     * 🔴 La dependencia es el ALMACÉN, no Android. Así el almacén entero se prueba en la JVM
     * —guardar, releer, vencer, descartar basura— con una implementación en memoria.
     * `SharedPreferences` es de Android y este repo no tiene Robolectric: si el `Context`
     * estuviera aquí, lo único comprobable sería la aritmética de la vigencia, y lo que de
     * verdad importa (que un aviso guardado vuelva COMPLETO, con su trabajo reenviable) se
     * quedaría sin una sola prueba.
     */
    private val almacen: AlmacenDeTexto,
    /**
     * Etapa 3 del KDS (3.5), ronda 3 de la Task 6: con qué se cierran las entregas por WiFi de una comanda que una
     * persona dio por resuelta ([yaLaCante]). Hilt SIEMPRE la inyecta. ponytail: opcional porque ~20 pruebas construyen
     * el almacén con un solo argumento; sin ella «Ya la canté» sólo suelta la libreta, como antes.
     */
    private val entregaPorWifi: EntregaPorWifi? = null,
    /** nab17320 (Codex r4): el borrado de «Ya la canté» se turna con el replay de entregas. Hilt da el único del proceso. */
    private val candadoDeCierres: CandadoDeCierres = CandadoDeCierres(),
) {
    /** Donde corre el cierre de [yaLaCante]: el toque es de la pantalla, el borrado es de la base. */
    private val fondo = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Una comanda pendiente: el aviso, la hora de su PRIMER fallo (`null` = no se sabe; la vigencia de 8 h cuenta desde
     * ahí, no desde el último reintento), su sucursal y si nació en esta vida de la app ([aqui]: sin sucursal cargada sólo
     * se enseña lo de aquí, como antes).
     */
    private data class Entrada(
        val estado: EstadoDeComanda.NoSalio,
        val desde: Long?,
        val venueId: String?,
        val aqui: Boolean,
        /**
         * 🔴 Su folio interno (Codex D1 r4–r8): fijo mientras viva en la libreta, aunque un reintento parcial cambie su
         * contenido (Cocina salió y queda Barra) o haya otro aviso idéntico. Va en el aviso publicado
         * (`NoSalio.llaveEnLaLibreta`): es como el cajero señala «esta» al tocar «Ya la canté» u ocultar. Sólo en memoria.
         */
        val llave: String = java.util.UUID.randomUUID().toString(),
        /** Llaves de avisos idénticos que se juntaron en éste ([reemplazar]): la pantalla pudo pintar cualquiera. */
        val alias: Set<String> = emptySet(),
        /**
         * hz:d97109a2:D4: apuntada antes de su primer intento ([apartar]) y todavía imprimiéndose: ni se enseña ni la toma el
         * reloj. Sólo en memoria: si la app muere a media impresión, al reabrir es un pendiente normal (repetido, nunca perdido).
         */
        val enCurso: Boolean = false,
    ) {
        fun es(aviso: EstadoDeComanda.NoSalio): Boolean {
            val l = aviso.llaveEnLaLibreta ?: return false
            return l == llave || l in alias
        }

        /** El aviso que se PUBLICA: una copia del de quien llama, con la llave puesta. */
        fun publicado(aviso: EstadoDeComanda.NoSalio) = aviso.copy().also { it.llaveEnLaLibreta = llave }
    }

    /** Una entrada nueva con su aviso publicado (llave nueva). */
    private fun nuevaEntrada(estado: EstadoDeComanda.NoSalio, desde: Long?, venueId: String?, aqui: Boolean): Entrada {
        val e = Entrada(estado, desde, venueId, aqui)
        return e.copy(estado = e.publicado(estado))
    }

    /**
     * 🔴 D1 (hz:033d44ca:D1, 16-nov-2026): TODAS las comandas que no salieron, de todas las sucursales, en el orden en que
     * fallaron. Antes la libreta era de UNA ranura: con la cocina apagada en hora pico, la segunda comanda pisaba a la
     * primera y sólo la última se reintentaba sola y conservaba su «Volver a imprimir».
     *
     * 🔴 **La MEMORIA es la verdad; el disco es su copia** (Codex D1 r2 #1, #2 y #4). Se lee del disco una vez, la primera
     * vez que hace falta, y desde entonces cada cambio se aplica aquí y se copia entera al disco. Si el disco no acepta la
     * escritura (lleno), nada se pierde ni se revive mientras la app viva: la comanda sigue aquí, con su aviso y su
     * reintento, y [vigentes] —el reloj, cada minuto— vuelve a copiar en cuanto el disco responde. Lo único que queda al
     * azar es que la app MUERA con el disco sin responder: al abrir vuelve la última copia buena, que puede traer una ya
     * resuelta (duplicado), nunca perder una pendiente — la misma regla que el resto de lo sin red.
     *
     * Sólo se toca bajo [cerrojo].
     */
    private var entradas: List<Entrada> = emptyList()
    private var leidoDelDisco = false
    /** La última copia al disco falló: [vigentes] la vuelve a intentar. */
    private var discoAtrasado = false

    private val _pendientes = MutableStateFlow<List<EstadoDeComanda.NoSalio>>(emptyList())
    private val _pendiente = MutableStateFlow<EstadoDeComanda.NoSalio?>(null)

    /** Todas las comandas que no salieron de ESTA sucursal, de la más vieja a la más nueva. Las reintenta el reloj. */
    val pendientes: StateFlow<List<EstadoDeComanda.NoSalio>> = _pendientes.asStateFlow()

    /**
     * La comanda que no salió que se ENSEÑA — la más reciente, **UNA sola en toda la app**. Al resolverla («Ya la canté»
     * o porque salió), aparece la anterior.
     *
     * 🔴 Antes cada `PaymentFlowViewModel` cargaba su propia copia del disco. Checkout y el cobro
     * de una mesa son destinos de navegación distintos, así que convivían dos: reimprimir desde
     * uno dejaba al otro ofreciendo imprimirla otra vez (P1 #6 de la 2ª auditoría de Codex).
     * Ahora todos observan esto y nadie guarda una copia.
     */
    val pendiente: StateFlow<EstadoDeComanda.NoSalio?> = _pendiente.asStateFlow()

    /**
     * hz:ffa5d034:D3: lo que debe [venueId] AHORA y desde cuándo, armado bajo [cerrojo]: la sucursal va con su lista y nunca se cruza con la
     * de otra a medio cambio. Sólo lo que tiene qué reimprimir: a una estación sin impresora no se le apagó nada.
     */
    data class Foto(val venueId: String, val pendientes: List<Debida>)
    data class Debida(val trabajo: TrabajoPendiente, val causa: String?, val desde: Long)

    private val _foto = MutableStateFlow<Foto?>(null)

    /** `null` = todavía no se carga ninguna sucursal. Cambia con cada comanda que entra, se reduce, sale o vence. */
    val foto: StateFlow<Foto?> = _foto.asStateFlow()

    /** El venue del último [cargar]; `null` = nunca se cargó (sin venue conocido). Lo usa la guarda de [guardar]. */
    @Volatile private var venueCargado: String? = null

    /**
     * 🔴 Un solo candado para todo lo que lee-y-escribe la libreta (Codex D11 r1 #1 y #2). Sin él, el reintento comprobaba
     * «sigue siendo mi comanda» y, antes de escribir, una ronda de mesa (otro hilo) guardaba la suya: el reintento la
     * pisaba y esa comanda desaparecía. Escribe un JSON chico: el candado dura milisegundos.
     */
    private val cerrojo = Any()

    /**
     * 🔴 Sólo se enseña y se reintenta lo de ESTE negocio. La app cambia de sucursal y de sesión sin reinstalarse, y un
     * aviso guardado en la sucursal A reaparecía en la B: si las dos redes usan la misma IP privada —lo normal en un
     * 192.168.1.x— el papel podía salir FÍSICAMENTE en el local equivocado (P1 #5 de la 2ª auditoría de Codex). Lo de
     * otra sucursal se SUSPENDE, no se borra: al volver a su sucursal, ahí sigue (Codex, 2026-09-08).
     */
    private fun visible(e: Entrada): Boolean {
        if (e.enCurso) return false
        val cargado = venueCargado
        return if (cargado != null) e.venueId == cargado else e.aqui
    }

    /** Lee el disco UNA vez (la primera operación). Lo vencido a [ahora] no entra (`null` = no se mira el reloj). */
    private fun asegurarLeido(ahora: Long?) {
        if (leidoDelDisco) return
        leidoDelDisco = true
        val delDisco = leerDisco(ahora).map { nuevaEntrada(it.aviso(), it.guardadaEn, it.trabajo?.venueId, aqui = false) }
        entradas = delDisco.filter { d -> entradas.none { it.estado.trabajo == d.estado.trabajo } } + entradas
    }

    /** Suelta lo vencido (8 h desde su primer fallo, o un reloj que se fue hacia atrás). @return si quitó algo. */
    private fun expirar(ahora: Long): Boolean {
        val siguen = entradas.filter { it.enCurso || it.desde == null || !vencida(it.desde, ahora) } // la que se está imprimiendo la cierra quien la apartó
        if (siguen.size == entradas.size) return false
        entradas = siguen
        return true
    }

    /** Copia al disco TODO lo que tiene trabajo reenviable (todas las sucursales). Bajo [cerrojo]. */
    private fun persistir(ahora: Long = System.currentTimeMillis()): Boolean {
        val lista = entradas.mapNotNull { e ->
            e.estado.trabajo?.let { Guardada(e.estado.estaciones, e.estado.causa, e.estado.orderNumber, it, e.desde ?: ahora) }
        }
        val ok = escribirDisco(lista)
        if (!ok) Log.w(TAG, "El aparato no aceptó la copia de las comandas pendientes: siguen en memoria y se reintenta")
        discoAtrasado = !ok
        return ok
    }

    /** Publica lo visible: la lista para el reloj y la más reciente para el aviso. Bajo [cerrojo]. */
    private fun publicar() {
        val visibles = entradas.filter(::visible).map { it.estado }
        _pendientes.value = visibles
        _pendiente.value = visibles.lastOrNull()
        _foto.value = venueCargado?.let { venue ->
            Foto(venue, entradas.filter(::visible).mapNotNull { e ->
                e.estado.trabajo?.let { Debida(it, e.estado.causa, e.desde ?: System.currentTimeMillis()) }
            })
        }
    }

    /** Se llama al abrir sesión en un venue (y al cambiar de sucursal) — ver `AppState.startOfflineOutbox`. */
    fun cargar(venueIdActual: String?, ahora: Long = System.currentTimeMillis()) = synchronized(cerrojo) {
        asegurarLeido(ahora)
        venueCargado = venueIdActual
        if (expirar(ahora) || discoAtrasado) persistir(ahora)
        publicar()
    }

    /**
     * La comanda que se enseña si sigue VIGENTE; ver [vigentes].
     */
    fun vigente(ahora: Long = System.currentTimeMillis()): EstadoDeComanda.NoSalio? = vigentes(ahora).lastOrNull()

    /**
     * Las comandas pendientes de esta sucursal que siguen VIGENTES (8 h desde su primer fallo), de la más vieja a la más
     * nueva; las vencidas se sueltan aquí. Si la última copia al disco falló, se vuelve a intentar aquí (lo llama el
     * reloj cada minuto).
     *
     * 🔴 Es lo que lee el reintento. `leer` sólo aplicaba la vigencia al abrir la app: con la tablet prendida nueve horas,
     * el reloj imprimía una comanda de ayer en cuanto volvía la impresora (Codex D11 r1 #3).
     */
    fun vigentes(ahora: Long = System.currentTimeMillis()): List<EstadoDeComanda.NoSalio> = synchronized(cerrojo) {
        asegurarLeido(ahora)
        if (expirar(ahora) || discoAtrasado) persistir(ahora)
        publicar()
        _pendientes.value
    }

    /**
     * ¿Se puede mandar YA este trabajo? Sigue en la libreta, no venció y es de la sucursal cargada. El reloj lo pregunta
     * justo antes de cada comanda, antes y DESPUÉS de refrescar la config (Codex D1 r1 #3, #5 y #6): en una pasada con
     * varias comandas, o mientras se espera el refresco, una pudo vencer, resolverse con «Ya la canté» o quedarse de otra
     * sucursal porque cambiaron de sucursal en la tablet. Una vencida se suelta aquí.
     */
    fun sigueVigente(trabajo: TrabajoPendiente, ahora: Long = System.currentTimeMillis()): Boolean = synchronized(cerrojo) {
        val e = entradas.firstOrNull { it.estado.trabajo == trabajo } ?: return false
        if (!visible(e)) return false
        if (e.desde != null && vencida(e.desde, ahora)) {
            entradas = entradas.filter { it !== e }
            persistir(ahora)
            publicar()
            return false
        }
        true
    }

    /** ¿[aviso] (por su llave) es una comanda de la libreta de esta sucursal? */
    fun contiene(aviso: EstadoDeComanda.NoSalio): Boolean = synchronized(cerrojo) {
        entradas.any { visible(it) && it.es(aviso) }
    }

    /** ¿[a] y [b] son la MISMA comanda de la libreta (por su llave; ver `NoSalio.llaveEnLaLibreta`)? */
    fun mismaComanda(a: EstadoDeComanda.NoSalio, b: EstadoDeComanda.NoSalio): Boolean = synchronized(cerrojo) {
        a === b || entradas.any { it.es(a) && it.es(b) }
    }

    @Serializable
    private data class Guardada(
        val estaciones: List<String>,
        val causa: String?,
        val orderNumber: String,
        val trabajo: TrabajoPendiente?,
        val guardadaEn: Long,
    ) {
        fun aviso() = EstadoDeComanda.NoSalio(estaciones = estaciones, causa = causa, orderNumber = orderNumber, trabajo = trabajo)
    }

    /**
     * La ÚNICA guarda de lo que entra aquí (revisión final de la 3.4, I-1 y m-8): los llamadores —mostrador y ronda—
     * pueden conservar la suya, pero la verdad vive en este almacén.
     *
     * 1. **Sin trabajo, nada.** Un `NoSalio` sin trabajo (todas las estaciones saltadas, o el camino legado) no se
     *    puede reimprimir; guardarlo no le da nada al reloj ni al botón (para enseñarlo: [avisarSinTrabajo]). Devuelve `false` sin tocar nada.
     * 2. **Venue ajeno, se SUSPENDE.** Si `trabajo.venueId` no es el del último [cargar] (cambiaron de sucursal mientras
     *    su comanda seguía insistiendo), entra pero NO se publica: el reloj de reintento y Cobrar, que leen [pendientes],
     *    lo mandarían a las impresoras de la sucursal equivocada. Vuelve al regresar a su sucursal. 🔴 Antes se rechazaba
     *    entero (la libreta era de una ranura) y esa comanda se perdía (Codex D1 r3 #3).
     * 3. **Nunca cargado** (sin venue conocido): como antes, entra y se enseña.
     *
     * 🔴 D1: se AGREGA a la lista; ya no pisa la comanda de otra venta. El MISMO trabajo guardado otra vez no se duplica
     * (saldría dos veces) y conserva su lugar y la hora de su primer fallo.
     *
     * @return `true` si además quedó en el DISCO. 🔴 Con `false` (y trabajo de esta sucursal) la comanda SÍ queda en
     * memoria —aviso y reintento— y el reloj reintenta la copia (Codex D1 r2 #4); sólo se perdería si la app muere antes.
     */
    fun guardar(estado: EstadoDeComanda.NoSalio, ahora: Long = System.currentTimeMillis()): Boolean = synchronized(cerrojo) {
        val trabajo = estado.trabajo ?: return false
        asegurarLeido(ahora)
        val previa = entradas.firstOrNull { it.estado.trabajo == trabajo }
        entradas = when {
            previa == null -> entradas + nuevaEntrada(estado, ahora, trabajo.venueId, aqui = true)
            // El mismo trabajo otra vez: misma comanda, misma llave (Codex D1 r8 #1); el aviso publicado sólo cambia si
            // cambió su contenido.
            previa.estado == estado -> entradas.map { if (it === previa) it.copy(aqui = true) else it }
            else -> entradas.map { if (it === previa) it.copy(estado = it.publicado(estado), aqui = true) else it }
        }
        val ok = persistir(ahora)
        publicar()
        return ok
    }

    /**
     * Un «No salió» que no se puede reimprimir (ninguna de sus estaciones tiene impresora): sólo se AVISA, en memoria, hasta que alguien lo
     * cante o pasen 8 h. Aquí y no en la pantalla: Cobrar se rehace al cambiar de persona o de sucursal y era su único rastro
     * (hz:4268d38a:D2, Codex r1 #2). Dos iguales dicen lo mismo: queda uno. [venueId]: la sucursal de la venta; `null` = la cargada.
     */
    fun avisarSinTrabajo(estado: EstadoDeComanda.NoSalio, venueId: String?, ahora: Long = System.currentTimeMillis()) = synchronized(cerrojo) {
        asegurarLeido(ahora)
        val suya = venueId ?: venueCargado
        if (entradas.none { it.venueId == suya && it.estado == estado }) entradas = entradas + nuevaEntrada(estado, ahora, suya, aqui = true)
        publicar()
    }

    /**
     * Apunta [trabajo] en disco ANTES de imprimirlo (hz:d97109a2:D4); con [reemplaza], es lo que queda de esa misma hoja. Al
     * terminar, quien lo apartó llama a [soltarSi] (ya no falta nada) o a [reemplazar] (queda lo que no salió). Mientras, no se
     * enseña ni lo toma el reloj.
     *
     * Otro «¡MARCHAR!» del mismo tiempo: la hoja nueva ocupa el lugar de la que seguía pendiente, en la MISMA escritura, sólo si lleva
     * todos sus renglones a las MISMAS estaciones. Si no (movieron un platillo a otra cuenta, o cambió de estación), la vieja se queda
     * ENTERA: puede repetir un platillo, con su «ATRASADA» y su hora, como si las dos hubieran salido a tiempo. No la recortes: los
     * platillos iguales van sumados en un renglón y el aviso hablaría sólo de una parte (Codex r10).
     * Sin estaciones pasa igual con la impresora que el gerente ya sacó de las comandas: lo que le faltaba se queda (Codex r12 #1).
     * hz:15ec4b14:D25: en «CAMBIÓ LA NOTA» sí se recorta, por estación: la cocina nunca puede leer la nota de antes después de la de ahora.
     */
    fun apartar(trabajo: TrabajoPendiente, reemplaza: TrabajoPendiente? = null, ahora: Long = System.currentTimeMillis()) {
        synchronized(cerrojo) {
            asegurarLeido(ahora)
            if (reemplaza == null) {
                val nuevas = renglonesPorEstacion(trabajo)
                entradas = entradas.mapNotNull { e ->
                    val suya = e.estado.trabajo
                    if (suya?.marcha == null || suya.marcha != trabajo.marcha || e.venueId != trabajo.venueId) return@mapNotNull e
                    val quedan = suya.planes.filterNot { nuevas.containsAll(renglonesPorEstacion(suya.copy(planes = listOf(it)))) }
                    when {
                        quedan.isEmpty() -> null
                        suya.marcha != CAMBIO_LA_NOTA || quedan.size == suya.planes.size -> e
                        // Ya no es de quien la estaba imprimiendo ([Hoja.esperarSuTurno]): la lleva el reloj.
                        else -> suya.copy(planes = quedan).let { e.copy(estado = e.publicado(e.estado.copy(estaciones = estacionesDe(it), trabajo = it)), enCurso = false) }
                    }
                }
            }
            if (entradas.any { it.estado.trabajo == trabajo }) return
            val previa = reemplaza?.let { r -> entradas.firstOrNull { it.estado.trabajo == r } }
            if (reemplaza != null && previa == null) return // ya la resolvió alguien: no se revive
            val aviso = EstadoDeComanda.NoSalio(estacionesDe(trabajo), causa = null, orderNumber = trabajo.orderNumber, trabajo = trabajo)
            entradas = if (previa != null) {
                entradas.map { if (it === previa) it.copy(estado = it.publicado(aviso)) else it }
            } else {
                entradas + nuevaEntrada(aviso, ahora, trabajo.venueId, aqui = true).copy(enCurso = true)
            }
            persistir(ahora)
            publicar()
        }
    }

    private fun estacionesDe(trabajo: TrabajoPendiente): List<String> = trabajo.planes.map { plan ->
        // Sin estaciones se llama como en el aviso en vivo ([ComandaPrinter]): «Cocina», no «SIN ESTACIÓN».
        if (esImpresoraDeLaCaja(plan.stationId) || (plan.stationId == null && trabajo.config.sinEstacionesDeCocina())) COCINA_SIN_ESTACIONES
        else trabajo.config.stations.firstOrNull { it.id == plan.stationId }?.name ?: UNROUTED_STATION_LABEL
    }.distinct()

    /**
     * hz:ffa5d034:D2: UNA hoja que se lleva en disco desde antes de su primer intento. El despachador apunta en ella lo que falta
     * ([falta]) y la cierra ANTES de avisar ([cerrar]). Si la app o la pantalla se cierran en medio, queda pendiente y la manda el reloj.
     *
     * @param encabezado lo que dice la hoja si sale después: la cocina tiene que saber que no es un pedido nuevo.
     * @param marcha ver [TrabajoPendiente.marcha].
     * @param enTurno ver [esperarSuTurno]. Vacío = no espera a nadie.
     */
    inner class Hoja internal constructor(private val encabezado: List<String>, private val marcha: String?, private val enTurno: Set<String>) {
        private val apartado = java.util.concurrent.atomic.AtomicReference<TrabajoPendiente?>()
        @Volatile private var turno: Any? = null

        fun falta(trabajo: TrabajoPendiente) {
            val hoja = trabajo.copy(encabezado = encabezado, marcha = marcha)
            apartar(hoja, reemplaza = apartado.getAndSet(hoja))
        }

        /**
         * hz:15ec4b14:D25: ya en disco, espera a que termine de imprimirse la anterior de esa cuenta (la del mesero o la del reloj). Quien la
         * despacha la suelta con [soltarTurno]. @return `false`: mientras esperaba, otra ocupó su lugar en la libreta ([apartar]) y ésta ya no sale.
         */
        suspend fun esperarSuTurno(): Boolean {
            if (enTurno.isEmpty()) return true
            while (turno == null) { turno = tomarMarcha(enTurno); if (turno == null) delay(ESPERA_DEL_TURNO_MS) }
            return apartado.get()?.let { hoja -> synchronized(cerrojo) { entradas.any { it.estado.trabajo == hoja } } } ?: true
        }

        fun soltarTurno() { turno?.let(::soltarMarcha) }

        /** Deja en la libreta sólo lo que de verdad falta. @return [estado], con el trabajo que quedó guardado. */
        fun cerrar(estado: EstadoDeComanda): EstadoDeComanda {
            val hoja = apartado.get() ?: return estado
            val falta = (estado as? EstadoDeComanda.NoSalio)
                // Una estación que nunca tuvo impresora: no hay qué reintentar. Sin trabajo por otra causa (tronó a media hoja) se conserva la
                // completa; también si la caja ya no tiene NINGUNA de cocina: al apartarla sí tenía, la quitaron mientras salía el recibo.
                ?.takeIf { it.trabajo != null || !ReintentoDeComanda.faltaImpresora(it.causa) || it.sinImpresoraDeCocina }
                ?.let { it.copy(trabajo = it.trabajo?.copy(encabezado = encabezado, marcha = marcha) ?: hoja, sinImpresoraDeCocina = false) }
            if (falta == null) soltarSi(hoja) else reemplazar(hoja, falta)
            return falta ?: estado
        }
    }

    /** Una [Hoja] nueva, con la hora de ahora. [titulo] va arriba de «ATRASADA» (el «TIEMPO COMPLETO» de un «¡MARCHAR!»); la [nota] de la cuenta, abajo. */
    fun hoja(titulo: String? = null, marcha: String? = null, nota: String? = null, enTurno: Set<String> = emptySet()): Hoja {
        val hora = com.avoqado.pos.core.util.VenueTimeZone.at(java.time.Instant.now()).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        val encabezado = listOfNotNull(titulo, "ATRASADA · se pidió a las $hora").map { com.avoqado.pos.printing.data.model.MARCA_NEGRITA_ENCABEZADO + it } + com.avoqado.pos.core.domain.printing.lineasDeNota(nota)
        return Hoja(encabezado, marcha, enTurno)
    }

    /** hz:0555ee15:D28: la que el reloj está reintentando, desde ANTES de preguntar qué se canceló: lo que se cancele después ya no lo alcanza. */
    @Volatile var saliendo: TrabajoPendiente? = null

    /**
     * hz:0555ee15:D28: espera a que termine la comanda de estos [renglones] que se está imprimiendo o insistiendo. Sin esto, visto en la D3, la hoja «CANCELADO»
     * salía ANTES que su comanda y la cocina la leía como un pedido nuevo. Con tope siempre: una hoja en desorden es mejor que ninguna.
     * Le da a [listos] cada grupo en cuanto puede salir: una impresora apagada no retrasa el aviso en la que ya imprimió (auditoría r3 #1). Por eso
     * también espera poco si la comanda va a varias impresoras, o a una de varias de la caja, que llevan los mismos productos.
     */
    suspend fun esperarLoQueSale(venueId: String, renglones: Set<String>, listos: suspend (Set<String>) -> Unit) {
        var quedan = renglones
        for ((enUnaSola, tope) in listOf(false to ESPERA_CON_OTRA_IMPRESORA_MS, true to ESPERA_DE_LO_QUE_SALE_MS)) {
            val (esperan, van) = quedan.partition { estaSaliendo(venueId, setOf(it), enUnaSola) }
            if (van.isNotEmpty()) listos(van.toSet())
            quedan = esperan.toSet()
            if (quedan.isEmpty()) return
            kotlinx.coroutines.withTimeoutOrNull(tope) { while (estaSaliendo(venueId, quedan, enUnaSola)) delay(ESPERA_DEL_TURNO_MS) }
        }
        listos(quedan)
    }

    private fun estaSaliendo(venueId: String, renglones: Set<String>, enUnaSola: Boolean): Boolean = synchronized(cerrojo) {
        entradas.filter { it.venueId == venueId && (it.enCurso || (it.estado.trabajo != null && it.estado.trabajo == saliendo)) }
            .map { it.estado.trabajo?.planes.orEmpty() }.filter { !enUnaSola || (it.size == 1 && !esImpresoraDeLaCaja(it.single().stationId)) }
            .any { planes -> planes.any { plan -> plan.lines.any { l -> l.piezas.orEmpty().keys.any(renglones::contains) } } }
    }

    /**
     * hz:0555ee15:D28: los renglones cuya comanda la cocina todavía NO tiene en papel y nadie está imprimiendo: cuando salga, saldrá sin lo cancelado
     * ([LoCancelado]). No cuentan una hoja «¡MARCHAR!» ni la segunda copia de una comanda: ésas son de algo que la cocina ya leyó.
     * Tampoco una de varias impresoras de la caja ([enCadaImpresoraDeCocina]): otra pudo sacar los mismos productos. Ahí sobra una hoja, no falta un aviso.
     */
    fun renglonesPorSalir(venueId: String): Set<String> = synchronized(cerrojo) {
        asegurarLeido(System.currentTimeMillis())
        entradas.filter { !it.enCurso && it.venueId == venueId }.mapNotNull { it.estado.trabajo }.filter { it.marcha == null && it != saliendo }.flatMap { trabajo ->
            trabajo.planes.filter { plan ->
                if (esImpresoraDeLaCaja(plan.stationId)) return@filter false
                val faltan = trabajo.copiasPendientes[plan.stationId] ?: return@filter true
                faltan >= (trabajo.config.stations.firstOrNull { it.id == plan.stationId }?.copies ?: 1)
            }.flatMap { plan -> plan.lines.flatMap { it.piezas.orEmpty().keys } }
        }.toSet()
    }

    private fun renglonesPorEstacion(trabajo: TrabajoPendiente): Set<Pair<String?, String>> = trabajo.planes.flatMap { plan ->
        plan.lines.flatMap { it.orderItemIds }.map { plan.stationId to it }
    }.toSet()

    /**
     * Lo que dejó un reintento de [anterior] — el reloj o «Volver a imprimir» (D11, 16-nov-2026).
     *
     * 🔴 Existe porque el reintento sólo BORRABA cuando todo salía. Si Cocina salía y Barra volvía a fallar, el
     * `NoSalio` traía la lista ya reducida (sólo Barra), pero aquí seguía la vieja (Cocina + Barra): el siguiente tic
     * del reloj, o el siguiente toque, le mandaba a Cocina el mismo ticket otra vez — la cocina podía preparar dos
     * veces el mismo plato.
     *
     * - **Sólo si [anterior] sigue en la libreta**, comprobado y escrito bajo el mismo candado que [guardar]. Se cambia en
     *   su lugar; las comandas de otras ventas que entraron mientras se imprimía no se tocan.
     * - **Con trabajo reenviable**, queda la lista reducida **conservando la hora del primer fallo**: la vigencia de 8 h
     *   cuenta desde que la comanda no salió, no desde el último intento (si no, el reloj la renovaría cada minuto).
     * - **Sin nada reenviable** (lo que faltaba salió, pero lo que queda ya no tiene impresora): el aviso se sigue
     *   VIENDO —la pantalla lo pinta sin «Volver a imprimir» y el cajero lo cierra con «Ya la canté»— pero sale del
     *   disco y el reloj ya no tiene qué mandar. Reenviar el trabajo viejo sólo repetiría lo que ya salió.
     *
     * @return `false` si no cambió nada ([anterior] ya no estaba) o si el disco no quedó al día (se reintenta solo).
     */
    fun reemplazar(
        anterior: TrabajoPendiente,
        resultado: EstadoDeComanda.NoSalio,
        ahora: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(cerrojo) {
        val previa = entradas.firstOrNull { it.estado.trabajo == anterior } ?: return false
        // Un reintento que falló igual devuelve un aviso NUEVO con el mismo contenido: la comanda se queda con el suyo (su
        // identidad es ese objeto, el que la pantalla pinta) y su historia no crece cada minuto.
        if (resultado == previa.estado && !previa.enCurso) return !discoAtrasado
        val nueva = previa.copy(estado = previa.publicado(resultado), desde = previa.desde ?: ahora, enCurso = false)
        // Sin nada reenviable y con un aviso IDÉNTICO a otro de la MISMA sucursal (mismo folio, estaciones y causa): al
        // cajero le dicen exactamente lo mismo y ninguno tiene qué reintentar, así que se queda uno, que hereda la llave
        // del otro (Codex D1 r7 #2; r8 #2: nunca entre sucursales).
        val gemela = if (resultado.trabajo == null) {
            entradas.firstOrNull { it !== previa && it.venueId == previa.venueId && it.estado == resultado }
        } else {
            null
        }
        entradas = if (gemela != null) {
            entradas.filter { it !== previa }.map { if (it === gemela) it.copy(alias = it.alias + previa.llave + previa.alias) else it }
        } else {
            entradas.map { if (it === previa) nueva else it }
        }
        val ok = persistir(ahora)
        publicar()
        return ok
    }

    /**
     * El reintento de [anterior] terminó sin nada pendiente (salió, o ya no lleva comanda): se suelta ESA comanda, y sólo
     * ésa. 🔴 Antes `limpiar()` a secas: si mientras se reimprimía falló OTRA venta, su aviso y su reintento se borraban
     * con el éxito de ésta (Codex D11 r1 #2).
     */
    fun soltarSi(anterior: TrabajoPendiente): Boolean = synchronized(cerrojo) {
        if (entradas.none { it.estado.trabajo == anterior }) return false
        entradas = entradas.filter { it.estado.trabajo != anterior }
        persistir()
        publicar()
        true
    }

    /**
     * El aviso más reciente guardado para [venueIdActual], o `null` si no hay o si ya VENCIÓ (lo vencido se suelta).
     *
     * La vigencia no es cosmética: una comanda de ayer ya se resolvió de alguna forma —la
     * cocina la preparó, el cliente se fue, alguien la cantó— y ofrecer reimprimirla invita a
     * mandar comida que nadie pidió. [VIGENCIA_MS] cubre una jornada de mostrador sin llegar al
     * día siguiente. Sin venue no se arriesga: `null`.
     */
    fun leer(
        venueIdActual: String?,
        ahora: Long = System.currentTimeMillis(),
    ): EstadoDeComanda.NoSalio? = synchronized(cerrojo) {
        asegurarLeido(ahora)
        if (expirar(ahora)) {
            persistir(ahora)
            publicar()
        }
        if (venueIdActual == null) return null
        entradas.lastOrNull { it.venueId == venueIdActual && it.estado.trabajo != null }?.estado
    }

    /** Con margen hacia atrás: un aparato que corrige su hora no puede tirar la comanda que acaba de fallar (hz:d97109a2:D4). */
    private fun vencida(desde: Long, ahora: Long) = ahora - desde !in -MARGEN_DEL_RELOJ_MS..VIGENCIA_MS

    /**
     * Lo que hay en disco, de todas las sucursales, sin lo vencido a [ahora] (`null` = no se mira el reloj). Bajo [cerrojo].
     *
     * Lee la lista nueva (`[…]`) y también la hoja suelta de la versión anterior (`{…}`): al actualizar la app, la comanda
     * pendiente que ya estaba guardada no se pierde. Un formato viejo o corrupto no puede dejar la app atorada
     * arrastrándolo para siempre: se descarta y se sigue.
     */
    private fun leerDisco(ahora: Long?): List<Guardada> {
        val texto = runCatching { almacen.leer() }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val todas = runCatching {
            if (texto.startsWith("[")) json.decodeFromString<List<Guardada>>(texto)
            else listOf(json.decodeFromString<Guardada>(texto))
        }.getOrElse {
            Log.w(TAG, "Comandas pendientes ilegibles, se descartan: ${it.message}")
            runCatching { almacen.borrar() }
            return emptyList()
        }
        val vigentes = if (ahora == null) todas else todas.filter { !vencida(it.guardadaEn, ahora) }
        if (vigentes.isEmpty()) runCatching { almacen.borrar() }
        return vigentes
    }

    /**
     * Escribe la lista entera; vacía, borra la llave. Bajo [cerrojo].
     *
     * Sin tope a propósito (Codex D1 r1 #1): cualquier tope tiraría una comanda vigente al reiniciar. Lo que acota el
     * archivo es la vigencia de 8 h, que retira cada comanda sola.
     */
    private fun escribirDisco(lista: List<Guardada>): Boolean {
        // 🔴 Vaciar = primero escribir la lista vacía (eso SÍ dice si quedó: `commit()`), y luego borrar la llave por
        // limpieza. `borrar` no avisa si falló (`PrefsComoAlmacen` descarta el `commit()`): si fuera lo único, una comanda
        // ya cantada podría seguir en disco sin que el reloj se enterara (Codex D1 r3 #1). Un «[]» que se queda es inocuo.
        if (lista.isEmpty()) {
            val ok = runCatching { almacen.escribir("[]") }.getOrDefault(false)
            if (ok) runCatching { almacen.borrar() }
            return ok
        }
        return runCatching { almacen.escribir(json.encodeToString(lista)) }
            .onFailure { Log.w(TAG, "No se pudieron escribir las comandas pendientes: ${it.message}") }
            .getOrDefault(false)
    }

    /**
     * «Ya la canté» (I2 de la revisión de la Task 7): una PERSONA resolvió la comanda que se VE ([pendiente], la más
     * reciente). Se suelta ESA comanda —la anterior, si hay, pasa a verse— Y sus entregas por WiFi se quedan SIN papel
     * ([EntregaPorWifi.quitarPapel]): si no, el reloj de `ReplayDeEntregasKds` la imprimiría sola en el siguiente tic o en la próxima
     * apertura — el ticket duplicado que esta libreta existe para evitar. La tarjeta sí le llega a su pantalla (hz:74e85c6b:D2).
     *
     * 🔴 NO va dentro de [limpiar] ni de [soltarSi]: cerrar ahí borraría la fila que recupera la comanda de una ronda de
     * mesa en la próxima apertura (pérdida, no duplicado).
     *
     * 🔴 [aviso] es la comanda que la persona VIO al tocar (Codex D1 r4 #1): si entre leerla y tocar llegó otra, «la más
     * reciente» ya sería la nueva, y se tachaba ésa —sin haber salido ni haberla cantado nadie— mientras la cantada seguía
     * viva. Se reconoce por su llave, aunque un reintento parcial la haya cambiado (r6–r8). `null` = la que se enseña.
     *
     * @return el cierre en curso (las pruebas lo esperan), o `null` si no había nada que cerrar.
     */
    fun yaLaCante(aviso: EstadoDeComanda.NoSalio? = null): Job? {
        val cierre = synchronized(cerrojo) {
            val vista = (if (aviso != null) entradas.lastOrNull { visible(it) && it.es(aviso) } else entradas.lastOrNull(::visible))
                ?: return null
            // nab17320 (nube, 17-nov): lo que se va a cerrar se anota ANTES de soltar la libreta. Quitarle el papel a sus filas corre
            // en otro hilo: en ese hueco el replay de entregas ya no la ve en la libreta, pero su fila sigue con papel, y la
            // imprimía (el papel de una comanda que la cocina ya cantó). [seEstaCerrando] lo cubre hasta que el cierre termina.
            val cierre = vista.estado.trabajo?.let(::cierreDeLaCantada)?.also { cerrandose += it }
            entradas = entradas.filter { it !== vista }
            persistir()
            publicar()
            cierre
        } ?: return null
        val entregas = entregaPorWifi ?: run { cerrandose.remove(cierre); return null }
        return fondo.launch {
            var cerrado = false
            try {
                // Codex r2 #4 y r3: un tropiezo de la base no se queda así: se reintenta quitarlo (nunca se imprime) a 1 s, 5 s,
                // 30 s y luego cada minuto mientras la app viva. Si la app se cierra antes, al abrir saldría UNA vez (duplicado).
                var intento = 0
                while (true) {
                    cerrado = candadoDeCierres.turno.withLock {
                        !entregas.quitarPapel(cierre.venueId!!, cierre.orderNumber, cierre.planes) // `true` = tropezó
                    }
                    if (cerrado) break
                    kotlinx.coroutines.delay(REINTENTOS_DEL_CIERRE_MS.getOrElse(intento++) { REINTENTOS_DEL_CIERRE_MS.last() * 2 })
                }
            } finally {
                // Codex r1 #2: si la base nunca dejó, la fila conserva su papel; seguir anotada en memoria evita que el replay la
                // imprima en este proceso (al reabrir la app saldría UNA vez: duplicado, nunca pérdida).
                if (cerrado) cerrandose.remove(cierre)
            }
        }
    }

    /** Lo que «Ya la canté» cierra de un trabajo: todos sus planes. Cuentan para [seEstaCerrando] mientras el cierre corre. */
    private fun cierreDeLaCantada(trabajo: TrabajoPendiente): TrabajoPendiente? {
        if (entregaPorWifi == null || trabajo.venueId == null) return null
        return trabajo.takeIf { it.planes.isNotEmpty() }
    }

    /** nab17320: los cierres de «Ya la canté» que todavía le están quitando el papel a sus filas de entregas. */
    private val cerrandose = java.util.concurrent.CopyOnWriteArrayList<TrabajoPendiente>()

    /**
     * nab17320: ¿una persona ya cantó este papel y su cierre sigue en curso? Venue + orden + todos sus planes dentro de lo cantado.
     * El replay de entregas lo trata como «ya resuelto»: no lo imprime.
     */
    fun seEstaCerrando(trabajo: TrabajoPendiente): Boolean = trabajo.planes.isNotEmpty() && cerrandose.any { c ->
        c.venueId == trabajo.venueId && c.orderNumber == trabajo.orderNumber && trabajo.planes.all { it in c.planes }
    }

    private val turnos = HashMap<String, Any>()

    /**
     * hz:d97109a2:D4: un «¡MARCHAR!» lo imprime UNO a la vez —el toque del mesero, el reloj o «Volver a imprimir»—, también si sale de
     * la mesa y vuelve a entrar. @return el turno para [soltarMarcha], o `null` si algo de [llaves] ya se está imprimiendo.
     */
    fun tomarMarcha(llaves: Set<String>): Any? = synchronized(turnos) {
        if (llaves.any { it in turnos }) null else Any().also { turno -> llaves.forEach { turnos[it] = turno } }
    }

    fun soltarMarcha(turno: Any) {
        synchronized(turnos) { turnos.values.removeAll { it === turno } }
    }

    /** Vacía la libreta entera, en memoria y en disco (todas las sucursales). Lo normal es soltar UNA: [soltarSi]. */
    fun limpiar() = synchronized(cerrojo) {
        leidoDelDisco = true
        entradas = emptyList()
        runCatching { almacen.borrar() }
        discoAtrasado = false
        publicar()
    }

    private companion object {
        /** Codex r2 #4: reintentos del borrado de las entregas de «Ya la canté» si la base tropieza. */
        val REINTENTOS_DEL_CIERRE_MS = listOf(1_000L, 5_000L, 30_000L)
        const val TAG = "ComandasPendientes"
        const val ESPERA_DEL_TURNO_MS = 200L
        /** Un poco más que lo que insiste una comanda antes de rendirse ([PoliticaDeReintento.INTENTOS_MAXIMOS], ~1 minuto). */
        const val ESPERA_DE_LO_QUE_SALE_MS = 120_000L
        const val ESPERA_CON_OTRA_IMPRESORA_MS = 15_000L
        /** 8 horas: cubre un turno de mostrador y nunca llega al día siguiente. */
        const val VIGENCIA_MS = 8L * 60 * 60 * 1000

        /** Más adelantado que esto, el sello no es de fiar: podría ser de otro turno. */
        const val MARGEN_DEL_RELOJ_MS = 60L * 60 * 1000
    }
}

/** Dónde se guarda el texto. Ver el constructor de pruebas de [ComandasPendientesStore]. */
interface AlmacenDeTexto {
    fun leer(): String?
    /** @return `true` si de verdad quedó en disco — ver la nota de `commit()` vs `apply()`. */
    fun escribir(texto: String): Boolean
    fun borrar()
}

class PrefsComoAlmacen(context: Context) : AlmacenDeTexto {
    private val prefs = context.getSharedPreferences("comandas_pendientes", Context.MODE_PRIVATE).firmes(context)
    override fun leer(): String? = prefs.getString("ultima_no_salio", null)
    // 🔴 `commit()`, no `apply()`. `apply()` escribe en segundo plano y devuelve de inmediato:
    // si el proceso muere justo después, lo «guardado» puede no estar en disco — y este almacén
    // existe precisamente para sobrevivir a que la app muera. Android distingue las dos a
    // propósito. El coste es un write síncrono de un JSON pequeño, y quien llama ya está fuera
    // del camino del cobro. Devuelve si de verdad quedó guardado.
    override fun escribir(texto: String): Boolean = prefs.edit().putString("ultima_no_salio", texto).commit()
    override fun borrar() { prefs.edit().remove("ultima_no_salio").commit() }
}

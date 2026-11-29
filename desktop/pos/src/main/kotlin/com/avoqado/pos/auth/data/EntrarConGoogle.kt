package com.avoqado.pos.auth.data

import androidx.fragment.app.FragmentActivity
import com.avoqado.pos.auth.data.model.GoogleConfigResponse
import com.avoqado.pos.auth.data.model.PaseDeGoogle
import com.avoqado.pos.core.data.lan.LineaAcotada
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.nio.file.Files
import javax.inject.Inject
import javax.inject.Singleton

internal const val TEXTO_APARATO = "Entrar con Google no está disponible en este aparato. Entra con tu correo y contraseña."
internal const val TEXTO_SERVIDOR_SIN_GOOGLE = "Entrar con Google no está disponible por ahora. Entra con tu correo y contraseña."
internal const val TEXTO_SIN_EDGE = "No pudimos abrir Microsoft Edge. Entra con tu correo y contraseña."
internal const val TEXTO_SIN_RESPUESTA = "No recibimos respuesta de Google. Vuelve a intentarlo."
internal const val TEXTO_EDGE_ADMINISTRADO =
    "Las reglas de Edge en esta computadora no dejan entrar con Google sin guardar la sesión. Entra con tu correo y contraseña."
private const val PAGINA_LISTA = "Listo. Ya puedes volver al POS de Avoqado."
private const val ESPERA_DE_GOOGLE_MS = 180_000L
private const val ESPERA_POR_CONEXION_MS = 5_000
/** Conexiones que se leen a la vez; las demás esperan su turno sin ocupar un hilo (Codex r2 #6). */
private const val CONEXIONES_A_LA_VEZ = 4

private const val PREFIJO_PERFIL = "avoqado-google-"
/** Marca vieja, DENTRO de la carpeta (r6): se sigue leyendo en el barrido, ya no se escribe. */
internal const val MARCA_DE_DUENO = ".avoqado-pos"
/** `<carpeta>.dueno` con «pidPos inicioPosMs», hermano de la carpeta: sobrevive a un borrado a medias (Codex r7 #2). */
internal const val SUFIJO_DE_DUENO = ".dueno"
private const val ESPERA_TRAS_EDGE_MS = 2_000L

/** El intento vivo, para que el gancho de salida del POS cierre su Edge y borre su carpeta (Codex r7 #1). Se lee y se escribe en [turnoDeEdge]. */
internal class IntentoVivo(val perfil: File, var proceso: Process?)
@Volatile internal var intentoVivo: IntentoVivo? = null

/**
 * Crear la carpeta, arrancar Edge y cerrar el POS se turnan aquí (Codex r9 #1): si el gancho llega mientras Edge arranca,
 * espera a tenerlo y lo cierra; si llega antes, ya no se crea carpeta ni se abre Edge.
 */
internal val turnoDeEdge = ReentrantLock()
/** El POS está cerrando: ningún intento abre carpeta ni Edge. Lo pone el gancho ANTES de pedir el turno; las pruebas lo regresan a false. */
@Volatile internal var posCerrando = false

private val ganchoDeSalida = lazy {
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { limpiarAlSalir() } })
}

/**
 * Lo que corre el gancho: tope ~13 s (10 s por el turno, 2 s a que muera Edge, borrado con pausas cortas). Sin intento vivo
 * no hace nada. El turno se espera con tope para que el POS nunca se quede abierto si Windows se atora creando Edge (Codex r10 #1).
 */
internal fun limpiarAlSalir(esperaMs: Long = 200, esperaTurnoMs: Long = 10_000) {
    posCerrando = true
    val conTurno = runCatching { turnoDeEdge.tryLock(esperaTurnoMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    try {
        val vivo = intentoVivo ?: return
        val proceso = vivo.proceso
        // Con el turno y sin proceso, Edge ya no va a arrancar para esta carpeta: carpeta y marcas fuera (Codex r9 #2).
        // ponytail: sin turno (Windows lleva >10 s creando Edge) sólo se borra lo que se pueda y las marcas quedan para el
        // barrido del siguiente arranque; si ese Edge alcanza a abrir antes de que la JVM se vaya, lo cierra su propio arranque.
        if (conTurno || proceso != null) limpiar(proceso, vivo.perfil, esperaMs = esperaMs, esperaMuerteMs = 2_000)
        else borrarPerfil(vivo.perfil, esperaMs = esperaMs)
    } finally {
        if (conTurno) turnoDeEdge.unlock()
    }
}

/**
 * Arranca el Edge de [perfil] en su turno, lo anota para el gancho y escribe su `.pid` dentro del mismo turno (Codex r10 #2).
 * null si el POS ya está cerrando: no se abre nada, y si cerró mientras Windows creaba el proceso, este mismo lo cierra.
 */
internal fun arrancarEnSuTurno(perfil: File, arrancar: () -> Process): Process? = turnoDeEdge.withLock {
    if (posCerrando) return@withLock null
    val p = arrancar()
    if (posCerrando) { limpiar(p, null, esperaMuerteMs = 2_000); return@withLock null }
    intentoVivo?.takeIf { it.perfil == perfil }?.proceso = p
    runCatching { escribirPid(perfil, p.pid(), runCatching { inicioDe(p.toHandle()) }.getOrNull()) }
    p
}

/** Un intento a la vez, desde el barrido hasta su limpieza (Codex r5 #4): «Cancelar» + Google al instante espera aquí. */
internal val unIntentoALaVez = Mutex()

/**
 * Reemplazo de escritorio (la Auth Tab de Chrome no existe en Windows), con la misma forma pública que el de Android
 * (hz:6bfcd3a1:D1): abre Microsoft Edge de invitado y sin sincronizar, con un perfil desechable (nada de la sesión de Google queda en la PC) con PKCE y recibe la vuelta de Google en 127.0.0.1 (puerto libre).
 * Devuelve el `code` con su verificador y su dirección; el SERVIDOR lo canjea (aquí no hay secreto).
 */
@Singleton
class EntrarConGoogle internal constructor(
    private val plazoMs: Long = ESPERA_DE_GOOGLE_MS,
    /** Si se puede abrir Edge según sus políticas (producción: lee el registro). */
    private val politicaDeEdge: () -> DecisionDePolitica = { DecisionDePolitica.Abrir },
    /** Abre Edge con la carpeta de perfil del intento y devuelve su proceso para cerrarlo al terminar (null en pruebas). */
    private val abrirNavegador: (URI, File) -> Process?,
) {
    @Inject constructor() : this(ESPERA_DE_GOOGLE_MS, ::politicaDeEdgeEnElRegistro, ::abrirEnEdge)

    val abreNavegador: Boolean = true

    @Volatile private var enCurso: Intento? = null

    suspend fun pedirPase(activity: FragmentActivity, config: GoogleConfigResponse): PaseDeGoogle {
        val clientId = config.desktopClientId
        if (!config.windows || clientId.isNullOrBlank()) {
            return PaseDeGoogle.Fallo(TEXTO_SERVIDOR_SIN_GOOGLE, "config sin windows/desktopClientId")
        }
        return try {
            withContext(Dispatchers.IO) { pedirPorElNavegador(clientId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            traducirFallo(e)
        }
    }

    /** «Cancelar» y Atrás: cierra el socket y la conexión en curso; el intento devuelve [PaseDeGoogle.Cancelado]. */
    fun cancelar() {
        enCurso?.cancelar()
    }

    /** El plazo cuenta desde el toque: la espera del candado, las políticas y el barrido también gastan de los 3 min (Codex r6). */
    private suspend fun pedirPorElNavegador(clientId: String): PaseDeGoogle =
        withTimeoutOrNull(plazoMs) { unIntentoALaVez.withLock { intentar(clientId) } }
            ?: PaseDeGoogle.Fallo(TEXTO_SIN_RESPUESTA, "plazo de 3 min agotado sin vuelta del navegador")

    private suspend fun intentar(clientId: String): PaseDeGoogle {
        val verificador = nuevoVerificador()
        val state = nuevoState()
        // Lo que hay que cerrar se anota DENTRO de cada withContext: si cancelan justo al volver, el finally igual lo ve.
        var perfil: File? = null
        var proceso: Process? = null
        var intento: Intento? = null
        ganchoDeSalida.value
        try {
            when (val politica = withContext(Dispatchers.IO) { politicaDeEdge() }) {
                is DecisionDePolitica.Politica -> return PaseDeGoogle.Fallo(TEXTO_EDGE_ADMINISTRADO, "política de Edge: ${politica.nombre}")
                is DecisionDePolitica.NoSePuedeLeer ->
                    return PaseDeGoogle.Fallo(TEXTO_APARATO, "no se pudieron leer las políticas de Edge: ${politica.motivo}")
                DecisionDePolitica.Abrir -> Unit
            }
            withContext(Dispatchers.IO) {
                barrerRestos()
                // En su turno: si el POS ya cierra, no se crea carpeta (el gancho ya pasó y nadie la borraría).
                perfil = turnoDeEdge.withLock {
                    if (posCerrando) null else Files.createTempDirectory(PREFIJO_PERFIL).toFile().also {
                        intentoVivo = IntentoVivo(it, null)
                        File(it.path + SUFIJO_DE_DUENO).writeText(esteProceso().let { (pid, inicio) -> "$pid ${inicio ?: 0L}" })
                    }
                }
            }
            val perfilDelIntento = perfil ?: return PaseDeGoogle.Cancelado
            val enCursoAhora = Intento(ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")))
            intento = enCursoAhora
            enCurso = enCursoAhora
            val redirectUri = "http://127.0.0.1:${enCursoAhora.servidor.localPort}"
            try {
                val url = URI(urlDeGoogle(clientId, redirectUri, state, retoPkce(verificador)))
                withContext(Dispatchers.IO) { proceso = abrirNavegador(url, perfilDelIntento) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val causa = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                return PaseDeGoogle.Fallo(TEXTO_SIN_EDGE, causa)
            }
            // Cerrar Edge con la X cancela; si la vuelta con código llegó antes, el desenlace ya está y esto no cambia nada.
            turnoDeEdge.withLock { intentoVivo?.takeIf { it.perfil == perfilDelIntento && it.proceso == null }?.proceso = proceso }
            // Si Edge se cierra, el código puede venir ya en camino: se le dan 2 s antes de dar por cancelado.
            proceso?.onExit()?.thenRun { CompletableFuture.delayedExecutor(ESPERA_TRAS_EDGE_MS, TimeUnit.MILLISECONDS).execute { enCursoAhora.cancelar() } }
            return when (val vuelta = enCursoAhora.esperar(state)) {
                is Vuelta.Codigo -> PaseDeGoogle.Codigo(vuelta.code, verificador, redirectUri)
                else -> PaseDeGoogle.Cancelado
            }
        } finally {
            try {
                // Por cualquier camino (código, cancelar, plazo o error), también si ya los cancelaron, y fuera del hilo de la pantalla.
                withContext(NonCancellable + Dispatchers.IO) { limpiar(proceso, perfil) }
            } finally {
                turnoDeEdge.withLock { if (intentoVivo?.perfil == perfil) intentoVivo = null }
                intento?.cerrar()
                if (enCurso === intento) enCurso = null
            }
        }
    }
}

internal fun traducirFallo(e: Throwable): PaseDeGoogle =
    PaseDeGoogle.Fallo(TEXTO_APARATO, "${e.javaClass.simpleName}: ${e.message.orEmpty()}")

/** Edge en las rutas de siempre: Archivos de programa (x86), Archivos de programa y AppData local. */
internal fun buscarEdge(env: (String) -> String?, existe: (File) -> Boolean): File? =
    listOf("ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA")
        .mapNotNull { env(it) }
        .map { File(it, "Microsoft\\Edge\\Application\\msedge.exe") }
        .firstOrNull(existe)

/**
 * Invitado y sin sincronizar (medido 27-nov, hz:6bfcd3a1:D1): con sólo `--user-data-dir` Edge firma el perfil nuevo con la
 * cuenta de Windows y baja contraseñas y pestañas de la PC; `--inprivate` y `signin.allowed=false` no lo evitan.
 * Sin `cmd`: con otro `--user-data-dir` Edge arranca un proceso propio que el POS controla.
 */
internal fun ordenDeEdge(edge: File, perfil: File, url: String): List<String> =
    listOf(edge.path, "--user-data-dir=${perfil.path}", "--guest", "--disable-sync", "--no-first-run", "--no-default-browser-check", url)

/** null: el POS ya está cerrando y no se abre Edge. */
private fun abrirEnEdge(uri: URI, perfil: File): Process? {
    val edge = buscarEdge({ System.getenv(it) }) { it.isFile } ?: throw FileNotFoundException("msedge.exe")
    return arrancarEnSuTurno(perfil) {
        ProcessBuilder(ordenDeEdge(edge, perfil, uri.toString())).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    }
}

/** Valores de política de Edge que hacen que el invitado se guarde o se firme: bloquean (línea de `reg query`: `  nombre  REG_TIPO  valor`). */
internal fun motivoDePoliticaDeEdge(salidas: List<String?>): String? {
    for (salida in salidas) for (linea in salida.orEmpty().lineSequence()) {
        val t = linea.trim().split(Regex("\\s+"))
        if (t.size < 2) continue
        val tipo = t[1].uppercase()
        val valor = t.getOrNull(2)?.lowercase()
        when (t[0].lowercase()) {
            "userdatadir" -> if (tipo.startsWith("REG_")) return "UserDataDir"
            "browserguestmodeenabled" -> if (tipo == "REG_DWORD" && valor == "0x0") return "BrowserGuestModeEnabled"
            "browsersignin" -> if (tipo == "REG_DWORD" && valor == "0x2") return "BrowserSignin"
            "ambientauthenticationinprivatemodesenabled" ->
                if (tipo == "REG_DWORD" && (valor == "0x2" || valor == "0x3")) return "AmbientAuthenticationInPrivateModesEnabled"
            "edgedefaultprofileenabled" -> if (tipo.startsWith("REG_")) return "EdgeDefaultProfileEnabled"
        }
    }
    return null
}

/** Salida de un `reg query`: [codigo] null = tronó o pasó de 5 s. */
internal class ResultadoReg(val codigo: Int?, val salida: String?)

internal sealed interface DecisionDePolitica {
    object Abrir : DecisionDePolitica
    data class Politica(val nombre: String) : DecisionDePolitica
    data class NoSePuedeLeer(val motivo: String) : DecisionDePolitica
}

private const val POL_HKLM = "HKLM\\SOFTWARE\\Policies"
private const val POL_HKCU = "HKCU\\SOFTWARE\\Policies"

/** ¿La salida de `reg query <padre>` lista la subllave [ruta] (línea que es la ruta completa, sin mayúsculas ni raíz larga)? */
private fun lista(salida: String?, ruta: String): Boolean = salida.orEmpty().lineSequence().any {
    it.trim().replace("HKEY_LOCAL_MACHINE", "HKLM", true).replace("HKEY_CURRENT_USER", "HKCU", true).equals(ruta, ignoreCase = true)
}

/**
 * `reg query` sale 1 tanto si la llave no existe como por otros errores, así que no se adivina con ese 1: en HKLM y en HKCU se
 * lista `Policies` (salida 0 obligatoria) y se baja a Microsoft y a Edge sólo donde el padre dice que existen (también con
 * salida 0 obligatoria). [reg] corre un `reg query`; lo que no sale 0 es «no se pudo leer» y no se abre Edge.
 */
internal fun decidirPoliticas(reg: (String) -> ResultadoReg): DecisionDePolitica {
    val salidas = mutableListOf<String?>()
    for (pol in listOf(POL_HKLM, POL_HKCU)) {
        val padre = reg(pol).takeIf { it.codigo == 0 } ?: return DecisionDePolitica.NoSePuedeLeer("$pol no se pudo leer")
        val ms = "$pol\\Microsoft"
        if (!lista(padre.salida, ms)) continue
        val msR = reg(ms).takeIf { it.codigo == 0 } ?: return DecisionDePolitica.NoSePuedeLeer("$ms no se pudo leer")
        val edge = "$ms\\Edge"
        if (!lista(msR.salida, edge)) continue
        val edgeR = reg(edge).takeIf { it.codigo == 0 } ?: return DecisionDePolitica.NoSePuedeLeer("$edge no se pudo leer")
        salidas += edgeR.salida
    }
    val motivo = motivoDePoliticaDeEdge(salidas)
    return if (motivo != null) DecisionDePolitica.Politica(motivo) else DecisionDePolitica.Abrir
}

private fun consultarReg(llave: String): ResultadoReg = try {
    val p = ProcessBuilder("reg", "query", llave).redirectErrorStream(true).start()
    val salida = CompletableFuture.supplyAsync { p.inputStream.readBytes().toString(Charsets.ISO_8859_1) }
    if (!p.waitFor(5, TimeUnit.SECONDS)) { p.destroyForcibly(); error("reg query tardó más de 5 s") }
    ResultadoReg(p.exitValue(), if (p.exitValue() == 0) salida.get(1, TimeUnit.SECONDS) else null)
} catch (e: Exception) {
    System.err.println("No se pudo leer $llave: ${e.message}")
    ResultadoReg(null, null)
}

private fun politicaDeEdgeEnElRegistro(): DecisionDePolitica =
    decidirPoliticas(::consultarReg)

private fun inicioDe(h: ProcessHandle): Long? = h.info().startInstant().orElse(null)?.toEpochMilli()

/** Este POS: su pid y su instante de arranque. */
private fun esteProceso(): Pair<Long, Long?> = ProcessHandle.current().let { it.pid() to inicioDe(it) }

/**
 * `<carpeta>.pid` con «pidEdge inicioEdge pidPos inicioPos» (hermano de la carpeta): si el POS cae, el siguiente arranque cierra
 * ese Edge, salvo que su POS dueño siga vivo (otra copia del POS con un intento en curso).
 */
internal fun escribirPid(perfil: File, pid: Long, inicioMs: Long?, pidPos: Long = esteProceso().first, inicioPosMs: Long? = esteProceso().second) {
    if (inicioMs != null) File(perfil.path + ".pid").writeText("$pid $inicioMs $pidPos ${inicioPosMs ?: 0L}")
}

/** Mata Edge (y lo que lanzó), espera a que muera, borra su carpeta y, sólo si quedó borrada, su `.pid` y su `.dueno`. Nunca lanza. */
internal fun limpiar(
    proceso: Process?, perfil: File?, borrar: (File) -> Boolean = { it.deleteRecursively() }, esperaMs: Long = 500,
    esperaMuerteMs: Long = 3_000,
) {
    if (proceso != null) {
        runCatching { proceso.toHandle().descendants().forEach { it.destroyForcibly() } }
        runCatching { proceso.destroyForcibly() }
        runCatching { proceso.onExit().get(esperaMuerteMs, TimeUnit.MILLISECONDS) }
    }
    if (perfil != null && borrarPerfil(perfil, borrar, esperaMs)) quitarMarcas(perfil)
}

private fun quitarMarcas(perfil: File) {
    runCatching { File(perfil.path + ".pid").delete() }
    runCatching { File(perfil.path + SUFIJO_DE_DUENO).delete() }
}

/** Hasta 3 intentos con [esperaMs] entre ellos (Windows suelta los archivos un instante después de morir el proceso). */
internal fun borrarPerfil(perfil: File, borrar: (File) -> Boolean = { it.deleteRecursively() }, esperaMs: Long = 500): Boolean {
    repeat(3) { n ->
        if (runCatching { borrar(perfil) }.getOrDefault(false) || !perfil.exists()) return true
        if (n < 2) runCatching { Thread.sleep(esperaMs) }
    }
    System.err.println("No se pudo borrar ${perfil.path}; se borra en el siguiente intento")
    return false
}

/** Lo que se sabe de un proceso vivo para decidir si es el Edge de un intento viejo. */
internal class InfoProceso(val inicioMs: Long?, val comando: String?, val matar: () -> Unit)

private fun infoDeProceso(pid: Long): InfoProceso? = ProcessHandle.of(pid).orElse(null)?.let { h ->
    InfoProceso(h.info().startInstant().orElse(null)?.toEpochMilli(), h.info().command().orElse(null)) {
        h.descendants().forEach { it.destroyForcibly() }
        h.destroyForcibly()
    }
}

/**
 * Lo que un intento anterior no pudo cerrar o borrar: el prefijo lo identifica. Un `.pid` cuyo proceso sigue vivo, con el
 * MISMO instante de arranque y que es `msedge.exe` (un pid reciclado no cuenta) se mata con sus hijos, salvo que su POS dueño
 * (campos 3 y 4) siga vivo y no sea [yo]: es un intento en curso de otra copia y no se toca ni su `.pid` ni su carpeta. Luego se
 * borran los `.pid` y las carpetas que traen la [MARCA_DE_DUENO].
 */
internal fun barrerRestos(
    tmp: File = File(System.getProperty("java.io.tmpdir")),
    consulta: (Long) -> InfoProceso? = ::infoDeProceso,
    esperaMs: Long = 500,
    yo: Pair<Long, Long?> = esteProceso(),
    borrar: (File) -> Boolean = { it.deleteRecursively() },
) {
    val ajenas = mutableSetOf<String>()
    tmp.listFiles { f -> f.isFile && f.name.startsWith(PREFIJO_PERFIL) && f.name.endsWith(".pid") }?.forEach { archivo ->
        runCatching {
            val campos = archivo.readText().trim().split(" ").map { it.toLong() }
            val dueno = if (campos.size >= 4) campos[2] to campos[3] else null
            if (dueno != null && dueno != yo && consulta(dueno.first)?.inicioMs == dueno.second) {
                ajenas += archivo.name.removeSuffix(".pid")
                return@forEach
            }
            val info = consulta(campos[0])
            if (info != null && info.inicioMs == campos[1] && info.comando.orEmpty().endsWith("msedge.exe", ignoreCase = true)) info.matar()
        }
        runCatching { archivo.delete() }
    }
    tmp.listFiles { f -> f.isDirectory && f.name.startsWith(PREFIJO_PERFIL) && f.name !in ajenas }?.forEach { dir ->
        val hermana = File(dir.path + SUFIJO_DE_DUENO)
        val interna = File(dir, MARCA_DE_DUENO)
        if (!hermana.exists() && !interna.exists()) return@forEach   // sin marca no es nuestra
        // Marca vacía o ilegible (carpetas de antes): sin dueño que respetar, se borra.
        val dueno = runCatching { (if (hermana.exists()) hermana else interna).readText().trim().split(" ").map { it.toLong() }.let { it[0] to it[1] } }.getOrNull()
        if (dueno != null && dueno != yo && consulta(dueno.first)?.inicioMs == dueno.second) return@forEach
        if (borrarPerfil(dir, borrar, esperaMs)) quitarMarcas(dir)
    }
    // Una marca hermana cuya carpeta ya no existe no sirve para nada.
    tmp.listFiles { f -> f.isFile && f.name.startsWith(PREFIJO_PERFIL) && f.name.endsWith(SUFIJO_DE_DUENO) }?.forEach {
        if (!File(it.path.removeSuffix(SUFIJO_DE_DUENO)).exists()) runCatching { it.delete() }
    }
}

/** Al arrancar el POS de WINDOWS: cierra el Edge huérfano de un POS que cayó, bajo el mismo candado de los intentos. */
suspend fun barrerGoogleAlArrancar() = withContext(Dispatchers.IO) { unIntentoALaVez.withLock { barrerRestos() } }

/** Un intento: el socket de 127.0.0.1, las conexiones aceptadas y su primer desenlace (Codigo o Cancelado). */
private class Intento(val servidor: ServerSocket) {
    private val desenlace = CompletableDeferred<Vuelta>()
    private val conexiones = mutableSetOf<Socket>()
    private var cerrado = false

    fun cancelar() {
        desenlace.complete(Vuelta.Cancelado)
        cerrar()
    }

    /** Cerrar los sockets es lo que destraba los `accept()` y `read()` bloqueados. */
    @Synchronized fun cerrar() {
        cerrado = true
        runCatching { servidor.close() }
        conexiones.forEach { runCatching { it.close() } }
        conexiones.clear()
    }

    @Synchronized private fun registrar(conexion: Socket): Boolean {
        if (cerrado) runCatching { conexion.close() }
        return !cerrado && conexiones.add(conexion)
    }

    @Synchronized private fun soltar(conexion: Socket) {
        conexiones.remove(conexion)
    }

    /**
     * Hasta [CONEXIONES_A_LA_VEZ] conexiones se leen a la vez, cada una con [ESPERA_POR_CONEXION_MS] en TOTAL: una que no
     * manda nada (el «preconnect» del navegador) o que gotea bytes no hace fila para siempre delante de la buena, y un
     * proceso local con muchas abiertas no se come los hilos compartidos del POS. Todas viven dentro de este scope y se
     * cancelan al salir por cualquier camino.
     */
    suspend fun esperar(state: String): Vuelta = coroutineScope {
        val turnos = Semaphore(CONEXIONES_A_LA_VEZ)
        val escucha = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val conexion = servidor.accept()
                    if (registrar(conexion)) {
                        launch(Dispatchers.IO) {
                            turnos.withPermit {
                                val plazo = launch { delay(ESPERA_POR_CONEXION_MS.toLong()); runCatching { conexion.close() } }
                                try {
                                    atender(conexion, state)
                                } finally {
                                    plazo.cancel()
                                }
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                desenlace.completeExceptionally(e)   // si la cerramos nosotros, ya hubo desenlace y esto no hace nada
            }
        }
        try {
            desenlace.await()
        } finally {
            cerrar()
            escucha.cancel()
        }
    }

    private fun atender(conexion: Socket, state: String) {
        try {
            conexion.soTimeout = ESPERA_POR_CONEXION_MS
            val entrada = BufferedInputStream(conexion.getInputStream())
            val vuelta = try {
                LineaAcotada.leer(entrada)?.let { leerVuelta(it, state) } ?: return
            } catch (_: IOException) {
                return   // muda 5 s, cortada o cerrada por nosotros: no decide nada
            }
            try {
                // Los encabezados se leen antes de contestar: cerrar con bytes sin leer manda un RST y el navegador
                // enseñaría «conexión restablecida» en vez de la página.
                var renglones = 0
                while (renglones++ < 100 && !LineaAcotada.leer(entrada).isNullOrEmpty()) Unit
                if (vuelta == Vuelta.Ajena) responder(conexion, "404 Not Found", "No encontrado.")
                else responder(conexion, "200 OK", PAGINA_LISTA)
            } catch (_: IOException) {
                // el navegador se fue antes de la página: el code ya llegó y cuenta igual
            }
            if (vuelta != Vuelta.Ajena) desenlace.complete(vuelta)   // la primera gana; las demás no cambian nada
        } catch (_: IOException) {
            // cerrada antes de leerla (su plazo, el desenlace o «Cancelar»): no decide nada
        } finally {
            soltar(conexion)
            runCatching { conexion.close() }
        }
    }

    private fun responder(conexion: Socket, estado: String, texto: String) {
        val cuerpo = "<!doctype html><html lang=\"es\"><head><meta charset=\"utf-8\"><title>Avoqado</title></head>" +
            "<body><p>$texto</p></body></html>"
        val bytes = cuerpo.toByteArray(Charsets.UTF_8)
        val cabeza = "HTTP/1.1 $estado\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        conexion.getOutputStream().apply {
            write(cabeza.toByteArray(Charsets.US_ASCII))
            write(bytes)
            flush()
        }
    }
}

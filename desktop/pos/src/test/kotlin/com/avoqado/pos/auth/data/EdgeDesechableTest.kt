package com.avoqado.pos.auth.data

import androidx.fragment.app.FragmentActivity
import com.avoqado.pos.auth.data.model.GoogleConfigResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.sync.withLock
import com.avoqado.pos.auth.data.model.PaseDeGoogle
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Edge con perfil desechable en WINDOWS (hz:6bfcd3a1:D1, Codex r4#1). */
class EdgeDesechableTest {
    /** El gancho de salida deja `posCerrando` en true para siempre (en producción la JVM ya se va): cada prueba lo regresa. */
    @AfterTest fun soltarGancho() {
        posCerrando = false
        intentoVivo = null
    }

    private val sufijo = "Microsoft\\Edge\\Application\\msedge.exe"

    @Test fun `buscarEdge toma la primera ruta que existe`() {
        val env = mapOf("ProgramFiles(x86)" to "X86", "ProgramFiles" to "PF", "LOCALAPPDATA" to "LA")
        val r = buscarEdge({ env[it] }) { it.path == File("PF", sufijo).path || it.path == File("LA", sufijo).path }
        assertEquals(File("PF", sufijo).path, r?.path)
    }

    @Test fun `sin ninguna ⇒ null`() = assertNull(buscarEdge({ "C" }) { false })

    @Test fun `variable de entorno ausente se salta`() {
        val r = buscarEdge({ if (it == "LOCALAPPDATA") "LA" else null }) { true }
        assertEquals(File("LA", sufijo).path, r?.path)
    }

    @Test fun `la orden lleva --user-data-dir con la carpeta del intento, invitado y sin sincronizar, no pasa por cmd ni lleva --inprivate`() {
        val perfil = File("tmp", "avoqado-google-1")
        val o = ordenDeEdge(File("msedge.exe"), perfil, "https://x/?a=1&b=2")
        assertEquals(
            listOf(
                "msedge.exe", "--user-data-dir=${perfil.path}", "--guest", "--disable-sync",
                "--no-first-run", "--no-default-browser-check", "https://x/?a=1&b=2",
            ),
            o,
        )
        assertFalse(o.any { it.contains("inprivate", true) || it.equals("cmd", true) })
    }

    /** Proceso falso vivo hasta que lo matan o el test completa [salida] (su `onExit`). */
    private open class ProcesoFalso : Process() {
        val salida = CompletableFuture<Process>()
        @Volatile var muerto = false
        override fun destroy() { muerto = true; salida.complete(this) }
        override fun destroyForcibly(): Process { destroy(); return this }
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun onExit(): CompletableFuture<Process> = salida
    }

    /** Manija con hora de arranque (la de esta JVM) y sin hijos: para que el `.pid` se escriba sin tocar procesos reales. */
    private class ManijaFalsa(private val pid: Long) : ProcessHandle {
        override fun pid() = pid
        override fun parent(): java.util.Optional<ProcessHandle> = java.util.Optional.empty()
        override fun children(): java.util.stream.Stream<ProcessHandle> = java.util.stream.Stream.empty()
        override fun descendants(): java.util.stream.Stream<ProcessHandle> = java.util.stream.Stream.empty()
        override fun info(): ProcessHandle.Info = ProcessHandle.current().info()
        override fun onExit(): CompletableFuture<ProcessHandle> = CompletableFuture()
        override fun supportsNormalTermination() = true
        override fun destroy() = false
        override fun destroyForcibly() = false
        override fun isAlive() = true
        override fun compareTo(other: ProcessHandle) = pid.compareTo(other.pid())
    }

    private class ProcesoConPid : ProcesoFalso() {
        override fun pid() = 4242L
        override fun toHandle(): ProcessHandle = ManijaFalsa(4242L)
    }

    @Test fun `limpiar mata el proceso y borra la carpeta`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        File(perfil, "Default").mkdirs()
        val p = ProcesoFalso()
        limpiar(p, perfil, esperaMs = 0)
        assertTrue(p.muerto)
        assertFalse(perfil.exists())
    }

    @Test fun `limpiar sin proceso igual borra la carpeta`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        limpiar(null, perfil, esperaMs = 0)
        assertFalse(perfil.exists())
    }

    @Test fun `borrar que falla 3 veces no lanza, lo intenta 3 veces y la carpeta queda para el siguiente intento`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        try {
            var veces = 0
            limpiar(ProcesoFalso(), perfil, borrar = { veces++; false }, esperaMs = 0)
            assertEquals(3, veces)
            assertTrue(perfil.exists())
        } finally {
            perfil.deleteRecursively()
        }
    }

    @Test fun `borrar que lanza tampoco rompe`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        try {
            assertFalse(borrarPerfil(perfil, { error("bloqueado") }, 0))
        } finally {
            perfil.deleteRecursively()
        }
    }

    @Test fun `cancelar con Edge abierto ⇒ la limpieza corre igual, mata el proceso y fuera del hilo que llamó`() = runBlocking<Unit> {
        val hiloLlamador = Thread.currentThread()
        val hiloDeLimpieza = java.util.concurrent.atomic.AtomicReference<Thread>()
        val perfilUsado = java.util.concurrent.atomic.AtomicReference<File>()
        val falso = object : ProcesoFalso() {
            override fun destroy() { hiloDeLimpieza.set(Thread.currentThread()); super.destroy() }
        }
        val entrar = EntrarConGoogle(180_000) { _, perfil -> perfilUsado.set(perfil); falso }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val job = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        withTimeout(10_000) { while (perfilUsado.get() == null) delay(20) }
        job.cancelAndJoin()
        assertTrue(falso.muerto)
        assertTrue(hiloDeLimpieza.get() !== hiloLlamador)
        assertFalse(perfilUsado.get().exists())
    }

    @Test fun `cancelar mientras el opener arranca Edge ⇒ el proceso igual se mata y la carpeta se borra`() = runBlocking<Unit> {
        val perfilUsado = java.util.concurrent.atomic.AtomicReference<File>()
        val arrancando = java.util.concurrent.CountDownLatch(1)
        val soltar = java.util.concurrent.CountDownLatch(1)
        val falso = ProcesoFalso()
        // El opener sigue «arrancando» (bloqueado) cuando llega la cancelación, y recién después devuelve el proceso.
        val entrar = EntrarConGoogle(180_000) { _, perfil ->
            perfilUsado.set(perfil); arrancando.countDown(); soltar.await(5, java.util.concurrent.TimeUnit.SECONDS); falso
        }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val job = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        assertTrue(arrancando.await(5, java.util.concurrent.TimeUnit.SECONDS))
        job.cancel()
        soltar.countDown()
        job.join()
        assertTrue(falso.muerto)
        assertFalse(perfilUsado.get().exists())
    }

    // --- W2: políticas de Edge ---

    private fun linea(n: String, t: String, v: String) = "    $n    $t    $v"

    @Test fun `politica - cada caso que bloquea devuelve el nombre del valor`() {
        assertEquals("UserDataDir", motivoDePoliticaDeEdge(listOf(linea("UserDataDir", "REG_SZ", "C:\\x"))))
        assertEquals("UserDataDir", motivoDePoliticaDeEdge(listOf(linea("userdatadir", "REG_EXPAND_SZ", "%t%"))))
        assertEquals("BrowserGuestModeEnabled", motivoDePoliticaDeEdge(listOf(linea("BrowserGuestModeEnabled", "REG_DWORD", "0x0"))))
        assertEquals("BrowserSignin", motivoDePoliticaDeEdge(listOf(linea("BROWSERSIGNIN", "REG_DWORD", "0x2"))))
        assertEquals("BrowserSignin", motivoDePoliticaDeEdge(listOf(null, "HKEY_X\r\n", linea("BrowserSignin", "REG_DWORD", "0x2"))))
    }

    @Test fun `politica - lo demas no bloquea`() {
        assertNull(motivoDePoliticaDeEdge(listOf(linea("BrowserGuestModeEnabled", "REG_DWORD", "0x1"))))
        assertNull(motivoDePoliticaDeEdge(listOf(linea("BrowserSignin", "REG_DWORD", "0x1"), linea("BrowserSignin", "REG_DWORD", "0x0"))))
        assertNull(motivoDePoliticaDeEdge(listOf(linea("HomepageLocation", "REG_SZ", "https://a"))))
        assertNull(motivoDePoliticaDeEdge(listOf(null, "")))
        assertNull(motivoDePoliticaDeEdge(emptyList()))
    }

    @Test fun `con politica que bloquea - Fallo y no se crea carpeta ni se abre Edge`() = runBlocking<Unit> {
        var abierto = false
        val entrar = EntrarConGoogle(180_000, { DecisionDePolitica.Politica("UserDataDir") }) { _, _ -> abierto = true; null }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val r = entrar.pedirPase(FragmentActivity(null), config)
        assertTrue(r is com.avoqado.pos.auth.data.model.PaseDeGoogle.Fallo)
        assertEquals(TEXTO_EDGE_ADMINISTRADO, r.texto)
        assertFalse(abierto)
    }

    // --- W3: el .pid ---

    @Test fun `el pid se escribe junto a la carpeta y limpiar lo borra`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        val pid = File(perfil.path + ".pid")
        escribirPid(perfil, 1234, 99_000L, 55, 66_000L)
        assertEquals("1234 99000 55 66000", pid.readText().trim())
        limpiar(null, perfil, esperaMs = 0)
        assertFalse(pid.exists())
        assertFalse(perfil.exists())
    }

    @Test fun `sin instante de arranque no se escribe el pid`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        try {
            escribirPid(perfil, 1234, null)
            assertFalse(File(perfil.path + ".pid").exists())
        } finally { perfil.deleteRecursively() }
    }

    private fun tmpConRestos(pid: String): Pair<File, File> {
        val tmp = Files.createTempDirectory("tmp-barrido").toFile()
        val perfil = File(tmp, "avoqado-google-abc").also { it.mkdirs(); File(it, MARCA_DE_DUENO).writeText("") }
        val f = File(tmp, "avoqado-google-abc.pid").also { it.writeText(pid) }
        return tmp to f
    }

    @Test fun `barrido mata msedge con el mismo instante y borra pid y carpeta`() {
        val (tmp, pid) = tmpConRestos("77 5000")
        var muertos = 0
        barrerRestos(tmp, { n -> if (n == 77L) InfoProceso(5000L, "C:\\Edge\\MSEDGE.EXE") { muertos++ } else null }, esperaMs = 0)
        assertEquals(1, muertos)
        assertFalse(pid.exists())
        assertFalse(File(tmp, "avoqado-google-abc").exists())
        tmp.deleteRecursively()
    }

    @Test fun `barrido ignora pid reciclado (otro instante) y proceso que no es msedge, pero igual borra lo suyo`() {
        for (info in listOf(InfoProceso(6000L, "msedge.exe") { error("no debe morir") }, InfoProceso(5000L, "chrome.exe") { error("no debe morir") })) {
            val (tmp, pid) = tmpConRestos("77 5000")
            barrerRestos(tmp, { info }, esperaMs = 0)
            assertFalse(pid.exists())
            assertFalse(File(tmp, "avoqado-google-abc").exists())
            tmp.deleteRecursively()
        }
    }

    // --- W4: un intento a la vez ---

    @Test fun `un intento nuevo espera a que termine la limpieza del cancelado`() = runBlocking<Unit> {
        val limpiezaTermino = java.util.concurrent.atomic.AtomicBoolean(false)
        val abiertoDespuesDeLimpiar = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val carpetaDelSegundo = java.util.concurrent.atomic.AtomicReference<File>()
        val abiertos = java.util.concurrent.atomic.AtomicInteger(0)
        val lento = object : ProcesoFalso() {
            override fun destroy() { Thread.sleep(400); limpiezaTermino.set(true); super.destroy() }
        }
        val entrar = EntrarConGoogle(180_000) { _, perfil ->
            if (abiertos.incrementAndGet() == 1) lento
            else { abiertoDespuesDeLimpiar.set(limpiezaTermino.get()); carpetaDelSegundo.set(perfil); assertTrue(perfil.exists()); null }
        }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val j1 = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        while (abiertos.get() < 1) delay(10)
        delay(50)
        j1.cancel()
        val j2 = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        while (abiertos.get() < 2) delay(10)
        assertEquals(true, abiertoDespuesDeLimpiar.get())
        entrar.cancelar()
        j2.cancelAndJoin()
        j1.join()
    }

    // --- r6 R1: más políticas ---

    @Test fun `r6 R1 - ambient e perfil inicial bloquean`() {
        assertEquals("AmbientAuthenticationInPrivateModesEnabled", motivoDePoliticaDeEdge(listOf(linea("AmbientAuthenticationInPrivateModesEnabled", "REG_DWORD", "0x2"))))
        assertEquals("AmbientAuthenticationInPrivateModesEnabled", motivoDePoliticaDeEdge(listOf(linea("AmbientAuthenticationInPrivateModesEnabled", "REG_DWORD", "0x3"))))
        assertEquals("EdgeDefaultProfileEnabled", motivoDePoliticaDeEdge(listOf(linea("EdgeDefaultProfileEnabled", "REG_SZ", "Default"))))
        assertEquals("EdgeDefaultProfileEnabled", motivoDePoliticaDeEdge(listOf(linea("EdgeDefaultProfileEnabled", "REG_DWORD", "0x1"))))
        assertNull(motivoDePoliticaDeEdge(listOf(linea("AmbientAuthenticationInPrivateModesEnabled", "REG_DWORD", "0x0"))))
        assertNull(motivoDePoliticaDeEdge(listOf(linea("AmbientAuthenticationInPrivateModesEnabled", "REG_DWORD", "0x1"))))
    }

    // --- r6 R2: sin poder leer las políticas no se abre Edge ---

    private fun ok(salida: String = "") = ResultadoReg(0, salida)
    private val noExiste = ResultadoReg(1, "")
    private val truena = ResultadoReg(null, null)

    private val msHklm = "HKLM\\SOFTWARE\\Policies\\Microsoft"
    private val edgeHklm = "$msHklm\\Edge"
    private val polHkcu = "HKCU\\SOFTWARE\\Policies"
    private val msHkcu = "$polHkcu\\Microsoft"
    private val edgeHkcu = "$msHkcu\\Edge"
    private val conBloqueo = ok(linea("BrowserSignin", "REG_DWORD", "0x2"))

    /** Salida de `reg query <padre>`: la propia llave y sus subllaves (con la raíz larga, como la imprime Windows). */
    private fun lista(padre: String, vararg hijas: String) =
        ok((listOf(padre) + hijas.map { "$padre\\$it" }).joinToString("\r\n", prefix = "\r\n", postfix = "\r\n")
            .replace("HKLM", "HKEY_LOCAL_MACHINE").replace("HKCU", "HKEY_CURRENT_USER"))

    private val polHklm = "HKLM\\SOFTWARE\\Policies"

    /** HKLM\SOFTWARE\Policies lista Microsoft por default (como el Windows de siempre), salvo que la tabla diga otra cosa. */
    private fun decidir(tabla: Map<String, ResultadoReg>): DecisionDePolitica {
        val t = if (polHklm in tabla) tabla else tabla + (polHklm to lista(polHklm, "Microsoft"))
        return decidirPoliticas { t[it] ?: error("consultó $it") }
    }

    @Test fun `r8 - HKLM Policies sin Microsoft ⇒ sin politicas, Abrir, y si no sale 0 ⇒ no se puede leer`() {
        assertEquals(DecisionDePolitica.Abrir, decidir(mapOf(polHklm to lista(polHklm, "Google"), polHkcu to lista(polHkcu))))
        assertTrue(decidir(mapOf(polHklm to noExiste, polHkcu to lista(polHkcu))) is DecisionDePolitica.NoSePuedeLeer)
    }

    @Test fun `r7 F4 - sin Edge listado en ninguna parte ⇒ Abrir, sin consultar Edge`() {
        assertEquals(DecisionDePolitica.Abrir, decidir(mapOf(msHklm to lista(msHklm, "Windows"), polHkcu to lista(polHkcu, "Google"))))
        assertEquals(DecisionDePolitica.Abrir, decidir(mapOf(msHklm to lista(msHklm), polHkcu to lista(polHkcu))))
        // «EdgeUpdate» no es «Edge»
        assertEquals(DecisionDePolitica.Abrir, decidir(mapOf(msHklm to lista(msHklm, "EdgeUpdate"), polHkcu to lista(polHkcu))))
    }

    @Test fun `r7 F4 - Edge listado en HKLM se lee y se analiza, sin importar mayusculas`() {
        assertEquals(DecisionDePolitica.Politica("BrowserSignin"),
            decidir(mapOf(msHklm to lista(msHklm, "Edge"), edgeHklm to conBloqueo, polHkcu to lista(polHkcu))))
        val minus = ok("hkey_local_machine\\software\\policies\\microsoft\\edge")
        assertEquals(DecisionDePolitica.Politica("BrowserSignin"),
            decidir(mapOf(msHklm to minus, edgeHklm to conBloqueo, polHkcu to lista(polHkcu))))
        assertEquals(DecisionDePolitica.Abrir,
            decidir(mapOf(msHklm to lista(msHklm, "Edge"), edgeHklm to ok(linea("BrowserSignin", "REG_DWORD", "0x1")), polHkcu to lista(polHkcu))))
    }

    @Test fun `r7 F4 - Edge listado que no sale 0, o un padre que no sale 0 ⇒ no se puede leer`() {
        for (falla in listOf(noExiste, truena, ResultadoReg(5, ""))) {
            assertTrue(decidir(mapOf(msHklm to lista(msHklm, "Edge"), edgeHklm to falla, polHkcu to lista(polHkcu))) is DecisionDePolitica.NoSePuedeLeer)
            assertTrue(decidir(mapOf(msHklm to falla, polHkcu to lista(polHkcu))) is DecisionDePolitica.NoSePuedeLeer)
            assertTrue(decidir(mapOf(msHklm to lista(msHklm), polHkcu to falla)) is DecisionDePolitica.NoSePuedeLeer)
        }
    }

    @Test fun `r7 F4 - HKCU baja de Policies a Microsoft y a Edge`() {
        val base = mapOf(msHklm to lista(msHklm), polHkcu to lista(polHkcu, "Microsoft"))
        assertEquals(DecisionDePolitica.Abrir, decidir(base + (msHkcu to lista(msHkcu, "Office"))))
        assertEquals(DecisionDePolitica.Politica("BrowserSignin"), decidir(base + mapOf(msHkcu to lista(msHkcu, "Edge"), edgeHkcu to conBloqueo)))
        assertEquals(DecisionDePolitica.Abrir,
            decidir(base + mapOf(msHkcu to lista(msHkcu, "Edge"), edgeHkcu to ok(linea("BrowserSignin", "REG_DWORD", "0x0")))))
        for (falla in listOf(noExiste, truena)) {
            assertTrue(decidir(base + (msHkcu to falla)) is DecisionDePolitica.NoSePuedeLeer)
            assertTrue(decidir(base + mapOf(msHkcu to lista(msHkcu, "Edge"), edgeHkcu to falla)) is DecisionDePolitica.NoSePuedeLeer)
        }
    }

    @Test fun `r6 R2 - no se puede leer ⇒ Fallo de aparato y no se abre Edge`() = runBlocking<Unit> {
        var abierto = false
        val entrar = EntrarConGoogle(180_000, { DecisionDePolitica.NoSePuedeLeer("HKLM") }) { _, _ -> abierto = true; null }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val r = entrar.pedirPase(FragmentActivity(null), config)
        assertTrue(r is PaseDeGoogle.Fallo)
        assertEquals(TEXTO_APARATO, r.texto)
        assertTrue(r.causa.contains("no se pudieron leer las políticas de Edge"))
        assertFalse(abierto)
    }

    // --- r6 R3: marca de dueño, dueño del .pid y orden de la limpieza ---

    private fun tmpConPid(contenido: String, marca: Boolean = true): Pair<File, File> {
        val tmp = Files.createTempDirectory("tmp-barrido").toFile()
        File(tmp, "avoqado-google-abc").also { it.mkdirs(); if (marca) File(it, MARCA_DE_DUENO).writeText("") }
        return tmp to File(tmp, "avoqado-google-abc.pid").also { it.writeText(contenido) }
    }
    private val edge = "C:\\Edge\\msedge.exe"

    @Test fun `r6 R3 - dueno vivo ajeno ⇒ no se mata ni se borra nada`() {
        val (tmp, pid) = tmpConPid("77 5000 88 9000")
        barrerRestos(tmp, { n -> if (n == 77L) InfoProceso(5000L, edge) { error("no debe morir") } else if (n == 88L) InfoProceso(9000L, "pos.exe") {} else null }, esperaMs = 0, yo = 1L to 1L)
        assertTrue(pid.exists())
        assertTrue(File(tmp, "avoqado-google-abc").exists())
        tmp.deleteRecursively()
    }

    @Test fun `r6 R3 - dueno muerto o con otro inicio ⇒ mata y borra`() {
        for (duenoVivo in listOf<InfoProceso?>(null, InfoProceso(1L, "pos.exe") {})) {
            val (tmp, pid) = tmpConPid("77 5000 88 9000")
            var muertos = 0
            barrerRestos(tmp, { n -> if (n == 77L) InfoProceso(5000L, edge) { muertos++ } else if (n == 88L) duenoVivo else null }, esperaMs = 0, yo = 1L to 1L)
            assertEquals(1, muertos)
            assertFalse(pid.exists())
            assertFalse(File(tmp, "avoqado-google-abc").exists())
            tmp.deleteRecursively()
        }
    }

    @Test fun `r6 R3 - dueno soy yo ⇒ mata y borra`() {
        val (tmp, pid) = tmpConPid("77 5000 88 9000")
        var muertos = 0
        barrerRestos(tmp, { n -> if (n == 77L) InfoProceso(5000L, edge) { muertos++ } else if (n == 88L) InfoProceso(9000L, "pos.exe") {} else null }, esperaMs = 0, yo = 88L to 9000L)
        assertEquals(1, muertos)
        assertFalse(pid.exists())
        assertFalse(File(tmp, "avoqado-google-abc").exists())
        tmp.deleteRecursively()
    }

    @Test fun `r6 R3 - pid viejo de 2 campos se trata como antes`() {
        val (tmp, pid) = tmpConPid("77 5000")
        var muertos = 0
        barrerRestos(tmp, { n -> if (n == 77L) InfoProceso(5000L, edge) { muertos++ } else null }, esperaMs = 0, yo = 1L to 1L)
        assertEquals(1, muertos)
        assertFalse(pid.exists())
        tmp.deleteRecursively()
    }

    @Test fun `r6 R3 - carpeta sin marca de dueno no se borra`() {
        val (tmp, _) = tmpConPid("77 5000", marca = false)
        barrerRestos(tmp, { null }, esperaMs = 0, yo = 1L to 1L)
        assertTrue(File(tmp, "avoqado-google-abc").exists())
        tmp.deleteRecursively()
    }

    @Test fun `r6 R3 - el intento escribe la marca hermana antes de abrir Edge`() = runBlocking<Unit> {
        val marcaVista = java.util.concurrent.atomic.AtomicBoolean(false)
        val entrar = EntrarConGoogle(180_000) { _, perfil -> marcaVista.set(File(perfil.path + SUFIJO_DE_DUENO).exists()); null }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val job = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        while (!marcaVista.get()) delay(10)
        entrar.cancelar()
        job.cancelAndJoin()
    }

    @Test fun `r6 R3 - borrado fallido ⇒ el pid se queda, y borrado bueno ⇒ se va`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        val pid = File(perfil.path + ".pid")
        try {
            escribirPid(perfil, 1, 2L, 3, 4L)
            limpiar(null, perfil, borrar = { false }, esperaMs = 0)
            assertTrue(pid.exists())
            limpiar(null, perfil, esperaMs = 0)
            assertFalse(pid.exists())
            assertFalse(perfil.exists())
        } finally { perfil.deleteRecursively(); pid.delete() }
    }

    @Test fun `r6 R3 - limpiar espera a que Edge muera antes de borrar`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        val orden = java.util.Collections.synchronizedList(mutableListOf<String>())
        val lento = object : ProcesoFalso() {
            override fun destroy() { muerto = true; Thread.sleep(300); orden.add("muerto"); salida.complete(this) }
        }
        limpiar(lento, perfil, borrar = { orden.add("borrado"); it.deleteRecursively() }, esperaMs = 0)
        assertEquals(listOf("muerto", "borrado"), orden)
    }

    // --- r6 R4: el plazo cuenta la espera del candado ---

    @Test fun `r6 R4 - candado ocupado mas que el plazo ⇒ Fallo sin abrir Edge`() = runBlocking<Unit> {
        var abierto = false
        val entrar = EntrarConGoogle(300) { _, _ -> abierto = true; null }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val r = unIntentoALaVez.withLock { entrar.pedirPase(FragmentActivity(null), config) }
        assertTrue(r is PaseDeGoogle.Fallo)
        assertEquals(TEXTO_SIN_RESPUESTA, r.texto)
        assertFalse(abierto)
        assertFalse(unIntentoALaVez.isLocked)
    }

    // --- r6 R5: cerrar Edge con la X cancela ---

    @Test fun `r6 R5 - el proceso de Edge termina ⇒ Cancelado y limpieza hecha`() = runBlocking<Unit> {
        val perfilUsado = java.util.concurrent.atomic.AtomicReference<File>()
        val falso = ProcesoFalso()
        val entrar = EntrarConGoogle(180_000) { _, perfil -> perfilUsado.set(perfil); falso }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val resultado = CompletableFuture<PaseDeGoogle>()
        val job = launch(Dispatchers.Default) { resultado.complete(entrar.pedirPase(FragmentActivity(null), config)) }
        withTimeout(10_000) { while (perfilUsado.get() == null) delay(20) }
        falso.salida.complete(falso)   // la persona cerró Edge con la X
        job.join()
        assertEquals(PaseDeGoogle.Cancelado, resultado.get())
        assertTrue(falso.muerto)
        assertFalse(perfilUsado.get().exists())
    }

    // --- Duda 1: la marca guarda al dueño ---

    private fun tmpSoloMarca(contenido: String): Pair<File, File> {
        val tmp = Files.createTempDirectory("tmp-barrido").toFile()
        val dir = File(tmp, "avoqado-google-abc").also { it.mkdirs(); File(it, MARCA_DE_DUENO).writeText(contenido) }
        return tmp to dir
    }

    @Test fun `marca con dueno vivo ajeno y sin pid ⇒ intacta`() {
        val (tmp, dir) = tmpSoloMarca("88 9000")
        barrerRestos(tmp, { n -> if (n == 88L) InfoProceso(9000L, "pos.exe") {} else null }, esperaMs = 0, yo = 1L to 1L)
        assertTrue(dir.exists())
        tmp.deleteRecursively()
    }

    @Test fun `marca con dueno muerto, de otro inicio, yo, vacia o ilegible ⇒ se borra`() {
        val casos = listOf(
            Triple("88 9000", { n: Long -> if (n == 88L) null else null }, 1L to 1L),
            Triple("88 9000", { n: Long -> if (n == 88L) InfoProceso(5L, "pos.exe") {} else null }, 1L to 1L),
            Triple("88 9000", { n: Long -> if (n == 88L) InfoProceso(9000L, "pos.exe") {} else null }, 88L to 9000L),
            Triple("", { _: Long -> null }, 1L to 1L),
            Triple("basura", { _: Long -> null }, 1L to 1L),
        )
        for ((marca, consulta, yo) in casos) {
            val (tmp, dir) = tmpSoloMarca(marca)
            barrerRestos(tmp, consulta, esperaMs = 0, yo = yo)
            assertFalse(dir.exists(), marca)
            tmp.deleteRecursively()
        }
    }

    @Test fun `el intento escribe en la marca su pid e inicio`() = runBlocking<Unit> {
        val contenido = java.util.concurrent.atomic.AtomicReference<String>()
        val entrar = EntrarConGoogle(180_000) { _, perfil -> contenido.set(File(perfil.path + SUFIJO_DE_DUENO).readText()); null }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val job = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        withTimeout(10_000) { while (contenido.get() == null) delay(10) }
        entrar.cancelar()
        job.cancelAndJoin()
        assertTrue(contenido.get().startsWith("${ProcessHandle.current().pid()} "), contenido.get())
    }

    // --- r7 F1: cerrar el POS con Edge abierto ---

    @Test fun `r7 F1 - el gancho de salida mata a Edge y borra carpeta y marcas`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        File(perfil, "Default").mkdirs()
        val pid = File(perfil.path + ".pid").also { it.writeText("1 2 3 4") }
        val dueno = File(perfil.path + SUFIJO_DE_DUENO).also { it.writeText("3 4") }
        val falso = ProcesoFalso()
        intentoVivo = IntentoVivo(perfil, falso)
        try {
            limpiarAlSalir(esperaMs = 0)
            assertTrue(falso.muerto)
            assertFalse(perfil.exists())
            assertFalse(pid.exists())
            assertFalse(dueno.exists())
        } finally { intentoVivo = null; perfil.deleteRecursively(); pid.delete(); dueno.delete() }
    }

    @Test fun `r7 F1 - sin intento vivo el gancho no hace nada`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        try {
            intentoVivo = null
            limpiarAlSalir(esperaMs = 0)
            assertTrue(perfil.exists())
        } finally { perfil.deleteRecursively() }
    }

    @Test fun `r7 F1 - un intento en curso queda registrado y al terminar se quita`() = runBlocking<Unit> {
        val vistos = java.util.concurrent.atomic.AtomicReference<IntentoVivo?>()
        val falso = ProcesoFalso()
        val entrar = EntrarConGoogle(180_000) { _, _ -> vistos.set(intentoVivo); falso }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val job = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        withTimeout(10_000) { while (vistos.get() == null) delay(10) }
        assertTrue(vistos.get()!!.perfil.name.startsWith("avoqado-google-"))
        entrar.cancelar()
        job.cancelAndJoin()
        assertNull(intentoVivo)
    }

    // --- r7 F2: la marca de dueño va fuera de la carpeta ---

    private fun tmpConDueno(marca: String): Triple<File, File, File> {
        val tmp = Files.createTempDirectory("tmp-barrido").toFile()
        val dir = File(tmp, "avoqado-google-abc").also { it.mkdirs(); File(it, "a").writeText("x"); File(it, "b").writeText("y") }
        return Triple(tmp, dir, File(tmp, "avoqado-google-abc$SUFIJO_DE_DUENO").also { it.writeText(marca) })
    }

    @Test fun `r7 F2 - borrado parcial ⇒ la marca hermana se queda y el siguiente barrido termina`() {
        val (tmp, dir, dueno) = tmpConDueno("88 9000")
        // borra un archivo y falla, como un Edge que aún retiene otro
        barrerRestos(tmp, { null }, esperaMs = 0, yo = 1L to 1L, borrar = { File(it, "a").delete(); false })
        assertTrue(dir.exists())
        assertTrue(dueno.exists())
        barrerRestos(tmp, { null }, esperaMs = 0, yo = 1L to 1L)
        assertFalse(dir.exists())
        assertFalse(dueno.exists())
        tmp.deleteRecursively()
    }

    @Test fun `r7 F2 - marca hermana con dueno vivo ajeno ⇒ carpeta y marca intactas`() {
        val (tmp, dir, dueno) = tmpConDueno("88 9000")
        barrerRestos(tmp, { n -> if (n == 88L) InfoProceso(9000L, "pos.exe") {} else null }, esperaMs = 0, yo = 1L to 1L)
        assertTrue(dir.exists())
        assertTrue(dueno.exists())
        tmp.deleteRecursively()
    }

    @Test fun `r7 F2 - marca hermana de una carpeta que ya no existe ⇒ se borra`() {
        val (tmp, dir, dueno) = tmpConDueno("88 9000")
        dir.deleteRecursively()
        barrerRestos(tmp, { null }, esperaMs = 0, yo = 1L to 1L)
        assertFalse(dueno.exists())
        tmp.deleteRecursively()
    }

    @Test fun `r7 F2 - limpiar borra la marca hermana sólo si la carpeta se borró`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        val dueno = File(perfil.path + SUFIJO_DE_DUENO).also { it.writeText("1 2") }
        try {
            limpiar(null, perfil, borrar = { false }, esperaMs = 0)
            assertTrue(dueno.exists())
            limpiar(null, perfil, esperaMs = 0)
            assertFalse(dueno.exists())
        } finally { perfil.deleteRecursively(); dueno.delete() }
    }

    // --- r7 F3: Edge se cierra justo cuando el código ya viene en camino ---

    @Test fun `r7 F3 - Edge termina y el codigo llega 300 ms despues ⇒ Codigo`() = runBlocking<Unit> {
        val query = java.util.concurrent.atomic.AtomicReference<Map<String, String>>()
        val falso = ProcesoFalso()
        val entrar = EntrarConGoogle(180_000) { uri, _ -> query.set(parametrosDe(uri.rawQuery)); falso }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val resultado = CompletableFuture<PaseDeGoogle>()
        val job = launch(Dispatchers.Default) { resultado.complete(entrar.pedirPase(FragmentActivity(null), config)) }
        withTimeout(10_000) { while (query.get() == null) delay(20) }
        falso.salida.complete(falso)
        delay(300)
        val q = query.get()
        val puerto = java.net.URI(q.getValue("redirect_uri")).port
        java.net.Socket("127.0.0.1", puerto).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write("GET /?state=${q.getValue("state")}&code=4%2Ftarde HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            s.getInputStream().readBytes()
        }
        job.join()
        val r = resultado.get()
        assertTrue(r is PaseDeGoogle.Codigo, r.toString())
        assertEquals("4/tarde", r.code)
    }

    // --- r9: cerrar el POS y arrancar Edge se turnan (sin plazos) ---

    private fun soltarTurno(perfil: File) {
        posCerrando = false
        intentoVivo = null
        perfil.deleteRecursively(); File(perfil.path + ".pid").delete(); File(perfil.path + SUFIJO_DE_DUENO).delete()
    }

    @Test fun `r9 - el gancho llega mientras Edge tarda 1,5 s en arrancar ⇒ lo espera, lo destruye y borra carpeta y marcas`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        val pid = File(perfil.path + ".pid").also { it.writeText("1 2 3 4") }
        val dueno = File(perfil.path + SUFIJO_DE_DUENO).also { it.writeText("3 4") }
        val falso = ProcesoConPid()
        intentoVivo = IntentoVivo(perfil, null)
        val arrancando = java.util.concurrent.CountDownLatch(1)
        val hilo = Thread { arrancarEnSuTurno(perfil) { arrancando.countDown(); Thread.sleep(1_500); falso } }.also { it.start() }
        try {
            arrancando.await()
            limpiarAlSalir(esperaMs = 0)
            hilo.join()
            assertTrue(falso.muerto)
            assertFalse(perfil.exists())
            assertFalse(pid.exists(), "el .pid se escribe en el turno del arranque: el gancho lo borra después (r10 #2)")
            assertFalse(dueno.exists())
        } finally { hilo.join(); soltarTurno(perfil) }
    }

    @Test fun `r10 - el arranque escribe el pid de Edge dentro de su turno`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        intentoVivo = IntentoVivo(perfil, null)
        try {
            val p = arrancarEnSuTurno(perfil) { ProcesoConPid() }
            assertTrue(p != null)
            assertTrue(File(perfil.path + ".pid").readText().startsWith("4242 "))
            assertEquals(p, intentoVivo?.proceso)
        } finally { soltarTurno(perfil) }
    }

    @Test fun `r10 - Windows atorado creando Edge ⇒ el POS cierra en el tope y el arranque cierra su propio Edge`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        val falso = ProcesoFalso()
        intentoVivo = IntentoVivo(perfil, null)
        val arrancando = java.util.concurrent.CountDownLatch(1)
        val devuelto = java.util.concurrent.atomic.AtomicReference<Any?>("sin terminar")
        val hilo = Thread { devuelto.set(arrancarEnSuTurno(perfil) { arrancando.countDown(); Thread.sleep(1_500); falso }) }.also { it.start() }
        try {
            arrancando.await()
            val inicio = System.nanoTime()
            limpiarAlSalir(esperaMs = 0, esperaTurnoMs = 200)
            val ms = (System.nanoTime() - inicio) / 1_000_000
            assertTrue(ms < 1_000, "el gancho no espera de más: $ms ms")
            hilo.join()
            assertNull(devuelto.get())
            assertTrue(falso.muerto)
        } finally { hilo.join(); soltarTurno(perfil) }
    }

    @Test fun `r9 - despues del gancho ya no se abre Edge`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        intentoVivo = IntentoVivo(perfil, null)
        try {
            limpiarAlSalir(esperaMs = 0)
            var llamado = false
            assertNull(arrancarEnSuTurno(perfil) { llamado = true; ProcesoFalso() })
            assertFalse(llamado)
        } finally { soltarTurno(perfil) }
    }

    @Test fun `r9 - gancho sin Edge ⇒ se borran la carpeta y sus marcas`() {
        val perfil = Files.createTempDirectory("avoqado-google-").toFile()
        val pid = File(perfil.path + ".pid").also { it.writeText("1 2 3 4") }
        val dueno = File(perfil.path + SUFIJO_DE_DUENO).also { it.writeText("3 4") }
        intentoVivo = IntentoVivo(perfil, null)
        try {
            limpiarAlSalir(esperaMs = 0)
            assertFalse(perfil.exists())
            assertFalse(pid.exists())
            assertFalse(dueno.exists())
        } finally { soltarTurno(perfil) }
    }

    @Test fun `r9 - con el POS cerrando, Google no crea carpeta ni abre Edge`() = runBlocking<Unit> {
        var abierto = false
        val entrar = EntrarConGoogle(180_000) { _, _ -> abierto = true; ProcesoFalso() }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        posCerrando = true
        try {
            assertEquals(PaseDeGoogle.Cancelado, entrar.pedirPase(FragmentActivity(null), config))
            assertFalse(abierto)
            assertNull(intentoVivo)
        } finally { posCerrando = false }
    }
}

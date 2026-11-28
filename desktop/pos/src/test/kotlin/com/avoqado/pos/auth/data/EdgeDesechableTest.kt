package com.avoqado.pos.auth.data

import androidx.fragment.app.FragmentActivity
import com.avoqado.pos.auth.data.model.GoogleConfigResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.sync.withLock
import com.avoqado.pos.auth.data.model.PaseDeGoogle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Edge con perfil desechable en WINDOWS (hz:6bfcd3a1:D1, Codex r4#1). */
class EdgeDesechableTest {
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
        while (perfilUsado.get() == null) delay(20)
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

    @Test fun `r6 R2 - decidirPoliticas`() {
        assertEquals(DecisionDePolitica.Abrir, decidirPoliticas(listOf(ok(), ok()), listOf(noExiste, noExiste)))
        assertEquals(DecisionDePolitica.Abrir, decidirPoliticas(listOf(ok(), ok()), listOf(ok(linea("BrowserSignin", "REG_DWORD", "0x1")), noExiste)))
        assertEquals(DecisionDePolitica.Politica("BrowserSignin"), decidirPoliticas(listOf(ok(), ok()), listOf(noExiste, ok(linea("BrowserSignin", "REG_DWORD", "0x2")))))
        // un padre que no sale 0, truena o pasa el plazo ⇒ no se puede leer
        assertTrue(decidirPoliticas(listOf(noExiste, ok()), listOf(noExiste, noExiste)) is DecisionDePolitica.NoSePuedeLeer)
        assertTrue(decidirPoliticas(listOf(ok(), truena), listOf(noExiste, noExiste)) is DecisionDePolitica.NoSePuedeLeer)
        // llave de Edge: 1 = no existe; otra salida o error ⇒ no se puede leer
        assertTrue(decidirPoliticas(listOf(ok(), ok()), listOf(ResultadoReg(5, ""), noExiste)) is DecisionDePolitica.NoSePuedeLeer)
        assertTrue(decidirPoliticas(listOf(ok(), ok()), listOf(noExiste, truena)) is DecisionDePolitica.NoSePuedeLeer)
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

    @Test fun `r6 R3 - el intento escribe la marca en su carpeta`() = runBlocking<Unit> {
        val marcaVista = java.util.concurrent.atomic.AtomicBoolean(false)
        val entrar = EntrarConGoogle(180_000) { _, perfil -> marcaVista.set(File(perfil, MARCA_DE_DUENO).exists()); null }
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
        while (perfilUsado.get() == null) delay(20)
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
        val entrar = EntrarConGoogle(180_000) { _, perfil -> contenido.set(File(perfil, MARCA_DE_DUENO).readText()); null }
        val config = GoogleConfigResponse(success = true, windows = true, desktopClientId = "cliente.apps.googleusercontent.com")
        val job = launch(Dispatchers.Default) { entrar.pedirPase(FragmentActivity(null), config) }
        while (contenido.get() == null) delay(10)
        entrar.cancelar()
        job.cancelAndJoin()
        assertTrue(contenido.get().startsWith("${ProcessHandle.current().pid()} "), contenido.get())
    }
}

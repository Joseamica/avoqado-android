package com.avoqado.pos.cashdrawer.sinventa

import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.core.domain.PermisosRealesDelServer
import com.avoqado.pos.core.domain.ABRIR_CAJON_SIN_VENTA
import com.avoqado.pos.core.domain.PinAtado
import com.avoqado.pos.core.domain.RoleManager
import com.avoqado.pos.core.util.ConnectivityMonitor
import com.avoqado.pos.printing.data.GuardaDelPrimerByte
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.SavedPrinter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * «Abrir cajón» sin una venta (hz:e255fb63:D1): quién puede, que quede guardado ANTES de la orden y que suba una vez, aunque no haya
 * internet, la impresora esté apagada o la app se cierre a la mitad.
 */
class CajonSinVentaTest {
    /** Un disco de mentira con las mismas reglas del SQL. */
    private class Disco : AperturasSinVentaDao {
        val filas = linkedMapOf<String, AperturaSinVentaEntity>()
        var falla = false
        var fallaAlAnotar = false
        var fallaAlBorrar = false
        override suspend fun guardar(fila: AperturaSinVentaEntity) {
            if (falla) throw IOException("disco lleno")
            filas[fila.localId] = fila
        }
        override suspend fun anotar(localId: String, resultado: String) {
            if (fallaAlAnotar) throw IOException("disco lleno")
            filas[localId]?.let { filas[localId] = it.copy(resultado = resultado) }
        }
        override suspend fun porSubir(venueId: String, proceso: String) =
            filas.values.filter { it.venueId == venueId && (it.resultado != null || it.proceso != proceso) }.sortedBy { it.ocurrioAt }
        override suspend fun borrar(localId: String) {
            if (fallaAlBorrar) throw IOException("disco lleno")
            filas.remove(localId)
        }
    }

    private val disco = Disco()
    private val impresora = mockk<SavedPrinter>(relaxed = true)
    private val impresoras = mockk<PrinterService>(relaxed = true)
    private val almacen = mockk<SecureStorage>(relaxed = true)
    private val internet = MutableStateFlow(false)
    private val red = mockk<ConnectivityMonitor> {
        every { isConnected } returns internet
        every { isServerReachable } returns MutableStateFlow(true)
    }
    private val mandadas = mutableListOf<Map<String, String>>()
    private var contesta: (Map<String, String>) -> Pair<Int, String> = { 201 to """{"success":true,"localId":"${it["localId"]}"}""" }
    private val http = OkHttpClient.Builder().addInterceptor { cadena ->
        val r: Request = cadena.request()
        val cuerpo = Json.parseToJsonElement(Buffer().also { r.body!!.writeTo(it) }.readUtf8()).jsonObject.mapValues { it.value.jsonPrimitive.content }
        mandadas += cuerpo + ("ruta" to r.url.encodedPath)
        val (codigo, texto) = contesta(cuerpo)
        Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(codigo).message("").body(texto.toResponseBody()).build()
    }.build()

    private var pinPrendido = true
    private var token: String? = "tok"
    private val pedidos = mutableListOf<Pair<String, String>>()

    private fun sesion(rol: String, permisos: List<String> = PermisosRealesDelServer.PorRol.getValue(rol), listaNueva: Boolean = true) {
        every { almacen.userRole } returns rol
        every { almacen.venuePermissions } returns permisos
        every { almacen.listaDePermisosVigente } returns true
        every { almacen.listaConCajon } returns listaNueva
        every { almacen.venueId } returns "v1"
        every { almacen.userId } returns "ana"
    }

    private fun caja() = CajonSinVenta(disco, impresoras, almacen, RoleManager(almacen), red, http, mockk(relaxed = true), mockk(relaxed = true)).apply {
        pin = PinAtado({ pinPrendido }, { permiso, llave, _ -> pedidos += permiso to llave; token }, { "ana" }, { 1L }, { internet.value })
    }

    private fun ordenes(veces: Int) = coVerify(exactly = veces) { impresoras.openCashDrawer(any()) }

    @Test fun `la cajera abre sin PIN y sin internet, y queda guardado`() = runBlocking {
        sesion("CASHIER")
        assertEquals(AvisoDelCajon("Orden enviada al cajón", error = false), caja().abrir(impresora))
        ordenes(1)
        assertTrue(pedidos.isEmpty())
        assertEquals(listOf("SENT"), disco.filas.values.map { it.resultado })
        assertTrue("Sin internet no se manda nada", mandadas.isEmpty())
    }

    @Test fun `se guarda ANTES de mandar la orden`() = runBlocking {
        sesion("CASHIER")
        coEvery { impresoras.openCashDrawer(any()) } answers {
            assertEquals("La fila ya está en el disco, sin resultado", listOf<String?>(null), disco.filas.values.map { it.resultado })
        }
        caja().abrir(impresora)
        ordenes(1)
    }

    @Test fun `si no se puede guardar, el cajon no se abre y lo dice`() = runBlocking {
        sesion("CASHIER")
        disco.falla = true
        assertEquals(AvisoDelCajon(CajonSinVenta.SIN_DISCO, error = true), caja().abrir(impresora))
        ordenes(0)
    }

    @Test fun `el mesero pide el PIN atado a esa apertura`() = runBlocking {
        sesion("WAITER"); internet.value = true
        assertFalse(caja().abrir(impresora)!!.error)
        ordenes(1)
        assertEquals("cash-drawer:open-no-sale", pedidos.single().first)
        assertEquals("cajon:" + (disco.filas.keys + mandadas.map { it.getValue("localId") }).first(), pedidos.single().second)
    }

    @Test fun `el mesero sin internet, sin PIN prendido o con el teclado cerrado no abre`() = runBlocking {
        sesion("WAITER")
        assertEquals(CajonSinVenta.SIN_RED, caja().abrir(impresora)!!.texto)
        pinPrendido = false
        assertEquals(CajonSinVenta.SIN_PERMISO, caja().abrir(impresora)!!.texto)
        pinPrendido = true; internet.value = true; token = null
        assertNull(caja().abrir(impresora))
        ordenes(0)
        assertTrue(disco.filas.isEmpty())
    }

    @Test fun `el dueno le quita la casilla a la cajera y tambien pide PIN`() = runBlocking {
        sesion("CASHIER", PermisosRealesDelServer.PorRol.getValue("CASHIER") - ABRIR_CAJON_SIN_VENTA)
        assertEquals(CajonSinVenta.SIN_RED, caja().abrir(impresora)!!.texto)
        ordenes(0)
    }

    @Test fun `recien actualizada la app y sin internet, la lista de antes no le quita el cajon a la cajera ni se lo da al mesero`() = runBlocking {
        sesion("CASHIER", listOf("payments:read"), listaNueva = false)
        assertFalse(caja().abrir(impresora)!!.error)
        sesion("WAITER", listOf("payments:read"), listaNueva = false)
        assertTrue(caja().abrir(impresora)!!.error)
        ordenes(1)
    }

    @Test fun `impresora apagada - lo dice y sube como fallida`() = runBlocking {
        sesion("CASHIER")
        coEvery { impresoras.openCashDrawer(any()) } throws IOException("sin respuesta")
        val caja = caja()
        assertEquals(AvisoDelCajon("No se pudo abrir el cajón: sin respuesta", error = true), caja.abrir(impresora))
        internet.value = true
        caja.subir()
        assertEquals("FAILED", mandadas.single()["result"])
    }

    @Test fun `dos toques seguidos son una sola orden`() = runBlocking {
        sesion("CASHIER")
        val suelta = CompletableDeferred<Unit>()
        coEvery { impresoras.openCashDrawer(any()) } coAnswers { suelta.await() }
        val caja = caja()
        val primera = async { caja.abrir(impresora) }
        while (!caja.abriendo.value) yield()
        assertEquals(CajonSinVenta.EN_CAMINO, caja.abrir(impresora)!!.texto)
        suelta.complete(Unit)
        assertFalse(primera.await()!!.error)
        ordenes(1)
        assertFalse("El botón vuelve a servir", caja.abriendo.value)
    }

    @Test fun `salir de la mesa con la impresora lenta no deja mandar otra orden (Codex r1 #2)`() = runBlocking {
        sesion("CASHIER")
        val suelta = CompletableDeferred<Unit>()
        coEvery { impresoras.openCashDrawer(any()) } coAnswers { suelta.await() }
        val caja = caja()
        val pantalla = launch { caja.abrir(impresora) }
        while (disco.filas.isEmpty()) yield()
        pantalla.cancelAndJoin()
        assertTrue("La orden sigue en camino", caja.abriendo.value)
        assertEquals(CajonSinVenta.EN_CAMINO, caja.abrir(impresora)!!.texto)
        suelta.complete(Unit)
        while (caja.abriendo.value) yield()
        ordenes(1)
        assertEquals(listOf("SENT"), disco.filas.values.map { it.resultado })
    }

    @Test fun `si el disco no acepto el resultado, sube en cuanto lo acepta y sin reiniciar la app (Codex r1 #3)`() = runBlocking {
        sesion("CASHIER")
        disco.fallaAlAnotar = true
        val caja = caja()
        assertFalse(caja.abrir(impresora)!!.error)
        internet.value = true
        caja.subir()
        assertTrue("Sigue guardada", mandadas.isEmpty() && disco.filas.size == 1)
        disco.fallaAlAnotar = false
        caja.subir()
        assertEquals("SENT", mandadas.single()["result"])
        assertTrue(disco.filas.isEmpty())
    }

    @Test fun `una impresora que nunca contesta no deja muerto el boton, y sube sin confirmar (Codex r2 #2)`() = runBlocking {
        sesion("CASHIER")
        // Como PrinterService: convierte también la cancelación en «falló». No debe leerse como que falló (Codex r3 #1).
        coEvery { impresoras.openCashDrawer(any()) } coAnswers {
            try { CompletableDeferred<Unit>().await() } catch (e: Exception) { throw IllegalStateException("Timed out") }
        }
        val caja = caja().apply { esperaMs = 50 }
        assertEquals(AvisoDelCajon(CajonSinVenta.NO_CONTESTO, error = true), caja.abrir(impresora))
        assertFalse(caja.abriendo.value)
        internet.value = true
        caja.subir()
        assertEquals("UNKNOWN", mandadas.single()["result"])
        ordenes(1)
    }

    @Test fun `una impresora trabada no retiene el boton ni manda el pulso despues del plazo (Codex r3 #2)`() = runBlocking {
        sesion("CASHIER")
        val regreso = CompletableDeferred<Boolean>()
        coEvery { impresoras.openCashDrawer(any()) } coAnswers {
            Thread.sleep(600)
            regreso.complete(currentCoroutineContext()[GuardaDelPrimerByte]!!.puedeEscribir())
        }
        val caja = caja().apply { esperaMs = 50 }
        val inicio = System.nanoTime()
        assertEquals(CajonSinVenta.NO_CONTESTO, caja.abrir(impresora)!!.texto)
        assertTrue("No espera al aparato trabado", System.nanoTime() - inicio < 500_000_000)
        assertFalse(caja.abriendo.value)
        assertFalse("Vencida, ya no sale", regreso.await())
    }

    @Test fun `si no se puede borrar una confirmada, suben las demas (Codex r3 #3)`() = runBlocking {
        sesion("CASHIER")
        listOf("a", "b").forEachIndexed { i, id -> disco.guardar(AperturaSinVentaEntity(id, "v1", "ana", i.toLong(), "x", "SENT")) }
        disco.fallaAlBorrar = true
        internet.value = true
        caja().subir()
        assertEquals(listOf("a", "b"), mandadas.map { it["localId"] })
    }

    @Test fun `con el disco lleno suben las que ya estaban listas (Codex r2 #1)`() = runBlocking {
        sesion("CASHIER")
        disco.guardar(AperturaSinVentaEntity("lista", "v1", "ana", 1, "x", "SENT"))
        disco.fallaAlAnotar = true
        val caja = caja()
        caja.abrir(impresora)
        internet.value = true
        caja.subir()
        assertEquals("lista", mandadas.single()["localId"])
    }

    @Test fun `la app se cerro a media orden - otro proceso la sube sin confirmar y no repite la orden`() = runBlocking {
        sesion("CASHIER")
        disco.guardar(AperturaSinVentaEntity("k-1", "v1", "beto", 1_000, proceso = "el-de-antes"))
        internet.value = true
        caja().subir()
        assertEquals("UNKNOWN", mandadas.single()["result"])
        assertEquals("De quien la abrió, no de quien está adentro", "beto", mandadas.single()["staffId"])
        assertEquals("1970-01-01T00:00:01Z", mandadas.single()["openedAt"])
        ordenes(0)
        assertTrue(disco.filas.isEmpty())
    }

    @Test fun `sale del aparato solo cuando el SERVIDOR confirma esa apertura`() = runBlocking {
        sesion("CASHIER")
        val caja = caja()
        caja.abrir(impresora)
        internet.value = true
        for (respuesta in listOf(200 to "<html>portal del WiFi</html>", 500 to "", 404 to "{}", 200 to """{"localId":"otra"}""")) {
            contesta = { respuesta }
            caja.subir()
            assertEquals("$respuesta", 1, disco.filas.size)
        }
        contesta = { 200 to """{"localId":"${it["localId"]}"}""" }
        caja.subir()
        assertTrue(disco.filas.isEmpty())
        assertTrue(mandadas.all { it.getValue("ruta").endsWith("/mobile/venues/v1/cash-drawer/no-sale-opens") })
        assertEquals("Siempre la misma llave", 1, mandadas.map { it["localId"] }.toSet().size)
    }

    @Test fun `una que no entra no detiene a las demas, y lo de otra sucursal espera`() = runBlocking {
        sesion("CASHIER"); internet.value = true
        disco.guardar(AperturaSinVentaEntity("mala", "v1", "ana", 1, "x", "SENT"))
        disco.guardar(AperturaSinVentaEntity("buena", "v1", "ana", 2, "x", "SENT"))
        disco.guardar(AperturaSinVentaEntity("de-otra", "v2", "ana", 3, "x", "SENT"))
        contesta = { if (it["localId"] == "mala") 400 to "{}" else 201 to """{"localId":"${it["localId"]}"}""" }
        caja().subir()
        assertEquals(setOf("mala", "de-otra"), disco.filas.keys)
    }
}

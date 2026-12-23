package com.avoqado.pos.dactilar

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Qué PIN manda el dedo y qué se borra cuando el SERVIDOR lo rechaza (hz:45c542ef:D1, Review Focus 3). */
class DedoAPinTest {
    private val s = ServidorDeHuellas()
    private val almacen = AlmacenEnMemoria()
    private val cajita = CajitaDePines(almacen)
    private val huellas = HuellasDeLaSucursal(almacen, SinComparar, cajita)
    private val repo = DactilarRepository(s.api(), almacen) { "v1" }
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lector = object : LectorDeHuellas {
        override val estado = MutableStateFlow<EstadoDelLector>(EstadoDelLector.SinLector)
        override suspend fun capturar(timeoutMs: Long): ImagenDeHuella? = null
    }
    private val sinc = SincronizadorDeHuellas(repo, huellas, almacen, lector, reloj = { 1_000_000L }, alcance = alcance)
    private val dedo = DedoAPin(cajita, sinc, huellas)
    private val v1 = "v1"

    @After
    fun apagar() {
        alcance.cancel()
        s.apagar()
    }

    private object SinComparar : ComparadorDeHuellas {
        override fun plantilla(img: ImagenDeHuella): ByteArray = error("no se usa")
        override fun contra(sonda: ByteArray): (ByteArray) -> Double = error("no se usa")
    }

    private fun huella(revision: String = "rev-1") =
        HuellaDeLaSucursal("sv-1", "st-1", "Cajera de prueba", "CASHIER", revision, ParametrosDactilares.FORMATO, listOf("AQ=="))

    private fun guardarPin(h: HuellaDeLaSucursal, pin: String = "4321") =
        cajita.guardarSiEsSuyo(v1, h, pin, QuienEntro.Staff(h.staffId), almacen.epoca())

    /** Caja activada: el rechazo pide la lista otra vez. */
    private fun activada() = almacen.escribir(LlavesDactilares.caja(v1), "secreto-1")

    @Test fun `con PIN guardado manda MandarPin`() {
        val h = huella()
        guardarPin(h)

        val r = dedo.que(v1, h)

        assertEquals(DelDedo.MandarPin("4321", h), r)
        assertFalse("el PIN nunca sale por un log", r.toString().contains("4321"))
    }

    @Test fun `sin PIN guardado es PrimeraVez`() {
        val h = huella()
        assertEquals(DelDedo.PrimeraVez(h, almacen.epoca()), dedo.que(v1, h))

        guardarPin(huella(revision = "rev-vieja"))
        assertEquals("el PIN de otra revisión de su huella no se manda", DelDedo.PrimeraVez(h, almacen.epoca()), dedo.que(v1, h))
    }

    @Test fun `rechazado lo quita`() = runBlocking {
        activada()
        val h = huella()
        guardarPin(h)
        s.contesta(ServidorDeHuellas.bien("""{"version":0,"sinCambios":true}"""))

        dedo.rechazado(v1, h, DedoAPin.HUELLA_PIN_VIEJO)

        assertNull(cajita.pinDe(v1, "sv-1", "rev-1"))
        assertEquals(
            "la próxima vez pide el PIN diciendo que cambió (sesión del dedo, paso 14), no «Primera vez»",
            DelDedo.PrimeraVez(h, almacen.epoca(), pinCambio = true),
            dedo.que(v1, h),
        )
        assertEquals("y la caja pide la lista de la sucursal sin esperar", "/api/v1/mobile/venues/v1/dactilar?version=0", s.pedido().path)
    }

    @Test fun `tras PIN cambiado, al guardar el nuevo el dedo lo manda y ya no dice que cambio`() = runBlocking {
        activada()
        val h = huella()
        guardarPin(h)
        s.contesta(ServidorDeHuellas.bien("""{"version":0,"sinCambios":true}"""))
        dedo.rechazado(v1, h, DedoAPin.HUELLA_PIN_VIEJO)

        guardarPin(h, "5555")   // lo tecleó una vez tras «Tu PIN cambió»

        assertEquals(DelDedo.MandarPin("5555", h), dedo.que(v1, h))
    }

    @Test fun `tras PIN cambiado, si vuelve a registrar el dedo es Primera vez de verdad`() = runBlocking {
        activada()
        val h = huella()
        guardarPin(h)
        s.contesta(ServidorDeHuellas.bien("""{"version":0,"sinCambios":true}"""))
        dedo.rechazado(v1, h, DedoAPin.HUELLA_PIN_VIEJO)

        cajita.podar(v1, mapOf("sv-1" to "rev-2"))   // la lista nueva trae otra revisión de su huella
        val nueva = huella(revision = "rev-2")

        assertEquals(DelDedo.PrimeraVez(nueva, almacen.epoca()), dedo.que(v1, nueva))
        assertEquals("la marca vieja tampoco sobrevive para la revisión vieja", DelDedo.PrimeraVez(h, almacen.epoca()), dedo.que(v1, h))
    }

    @Test fun `HUELLA_PIN_VIEJO con otra revisión no borra la nueva`() = runBlocking {
        activada()
        val nueva = huella(revision = "rev-2")
        guardarPin(nueva, "9999")
        s.contesta(ServidorDeHuellas.bien("""{"version":0,"sinCambios":true}"""))

        dedo.rechazado(v1, huella(revision = "rev-1"), DedoAPin.HUELLA_PIN_VIEJO)   // un rechazo tardío de la huella vieja

        assertEquals("9999", cajita.pinDe(v1, "sv-1", "rev-2"))
    }

    @Test fun `un 429 no toca la cajita`() = runBlocking {
        activada()
        val h = huella()
        guardarPin(h)

        for (code in listOf("HTTP_429", "HTTP_401", "PIN_INCORRECTO", "HUELLA_REINTENTA")) dedo.rechazado(v1, h, code)

        assertEquals("4321", cajita.pinDe(v1, "sv-1", "rev-1"))
        assertNull("tampoco pide la lista", s.servidor.takeRequest(300, TimeUnit.MILLISECONDS))
    }

    // -- ola C (hz:45c542ef:D1) --

    @Test fun `PrimeraVez no guarda el PIN si mientras se tecleaba la lista nueva ya no trae esa huella`() = runBlocking {
        // Codex windows r2 #2: el dedo da «Primera vez», el gerente quita su huella y la caja baja la lista nueva, y la persona entra
        // con su PIN. La entrada con PIN sigue igual; lo que no debe pasar es que la cajita vuelva a guardar el PIN de esa revisión.
        val h = huella()
        assertTrue(huellas.reemplazar(v1, 1, listOf(h), 1, almacen.epoca()))
        val quitada = dedo.que(v1, h) as DelDedo.PrimeraVez
        assertTrue(huellas.reemplazar(v1, 2, emptyList(), 0, almacen.epoca()))

        dedo.alContestar(v1, quitada, "4321", QuienEntro.Staff("st-1"), null, alcance)

        assertNull(cajita.pinDe(v1, "sv-1", "rev-1"))
        assertNull(almacen.leer(LlavesDactilares.pines(v1)))

        // Volvió a registrar el dedo (otra revisión): el PIN de la revisión vieja tampoco se guarda.
        val vieja = dedo.que(v1, h) as DelDedo.PrimeraVez
        assertTrue(huellas.reemplazar(v1, 3, listOf(huella(revision = "rev-2")), 1, almacen.epoca()))
        dedo.alContestar(v1, vieja, "4321", QuienEntro.Staff("st-1"), null, alcance)
        assertNull(almacen.leer(LlavesDactilares.pines(v1)))
    }

    @Test fun `PrimeraVez guarda el PIN si la lista todavía trae esa huella con esa revisión`() = runBlocking {
        val h = huella()
        assertTrue(huellas.reemplazar(v1, 1, listOf(h), 1, almacen.epoca()))
        val primera = dedo.que(v1, h) as DelDedo.PrimeraVez

        dedo.alContestar(v1, primera, "4321", QuienEntro.Staff("st-1"), null, alcance)

        assertEquals("4321", cajita.pinDe(v1, "sv-1", "rev-1"))
    }
}

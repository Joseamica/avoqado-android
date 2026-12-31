package com.avoqado.pos.cashdrawer

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.avoqado.pos.cashdrawer.data.CashDrawerRepository
import com.avoqado.pos.cashdrawer.data.ConteoDeEfectivo
import com.avoqado.pos.cashdrawer.data.PapelDeApertura
import com.avoqado.pos.cashdrawer.data.PapelDeApertura.Falla
import com.avoqado.pos.cashdrawer.data.PedidoDelPapel
import com.avoqado.pos.cashdrawer.data.PiezaDeEfectivo
import com.avoqado.pos.core.data.local.SecureStorage
import com.avoqado.pos.printing.data.GuardaDelPrimerByte
import com.avoqado.pos.printing.data.PermisoParaImprimirVencido
import com.avoqado.pos.printing.data.PrinterService
import com.avoqado.pos.printing.data.model.PrinterRole
import com.avoqado.pos.printing.data.model.SavedPrinter
import com.avoqado.pos.tpvsettings.data.TerminalNavigationSettings
import com.avoqado.pos.tpvsettings.data.TpvSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Collections

/**
 * El papel del monto inicial (hz:308c6202:D1): cuándo sale, cuándo dice REIMPRESIÓN y qué pasa si la impresora o el disco fallan. La
 * pieza y su almacén son los de verdad; la impresora y el repositorio, falsos.
 */
class PapelDeAperturaTest {
    @get:Rule val temporal = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @After fun fin() = scope.cancel()

    private var negocio = "v1"
    private var aparato = "Mostrador"
    private var cajaDelAparato: String? = null
    /** La que se ve en Caja: la que manda su botón. */
    private var abierta: com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity? = null
    private val alias = mutableMapOf<String, String>()

    private val repo = mockk<CashDrawerRepository>(relaxed = true).also {
        every { it.venueName } returns "Estética Rosa"
        every { it.nombreDeLaCaja(any()) } answers { cajaDelAparato }
        every { it.idDeCajaParaElServidor(any(), any()) } answers { alias[firstArg<String?>()] }
    }
    private val ajustes = mockk<TpvSettingsRepository>(relaxed = true).also {
        every { it.terminalNavigation } answers { MutableStateFlow(TerminalNavigationSettings(terminalName = aparato)) }
    }
    private val storage = mockk<SecureStorage>(relaxed = true).also { every { it.venueId } answers { negocio } }

    private val papeles: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var impresora: SavedPrinter? = SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
    @Volatile private var impresoraFalla = false
    /** Si está puesta, la impresora no contesta hasta que la prueba la abra. */
    @Volatile private var compuerta: CompletableDeferred<Unit>? = null
    /** WINDOWS: el controlador se traba en su llamada nativa y ni cancelar lo suelta. */
    @Volatile private var controladorTrabado: java.util.concurrent.CountDownLatch? = null
    @Volatile private var intentos = 0
    private val printer = mockk<PrinterService>(relaxed = true).also {
        coEvery { it.getDefaultPrinterWithHardwareFallback(PrinterRole.RECEIPT) } answers { impresora }
        coEvery { it.sendPrintData(any(), any()) } coAnswers {
            intentos++
            val puede = currentCoroutineContext()[GuardaDelPrimerByte]?.puedeEscribir ?: { true }
            compuerta?.await()
            controladorTrabado?.await()
            if (!puede()) throw PermisoParaImprimirVencido()
            if (impresoraFalla) throw IOException("apagada")
            papeles += String(firstArg<ByteArray>(), Charsets.ISO_8859_1)
        }
    }

    /**
     * Con su archivo ya creado, como en una caja que ya se usó. DataStore 1.1.1 lanza `FileNotFoundException` a quien lee justo mientras se crea
     * (16 de 1,500 veces; Google lo arregló en la 1.2.0), y aquí la prueba lee sin parar para saber cuándo quedó la nota.
     */
    private val disco by lazy {
        discoEn(temporal.root.resolve("papel.preferences_pb")).also { d -> runBlocking { d.edit { it[stringPreferencesKey("estreno")] = "" } } }
    }
    private fun discoEn(archivo: File) = PreferenceDataStoreFactory.create(scope = scope, produceFile = { archivo })
    /**
     * La pieza, ya con su primera lectura hecha. DataStore 1.1.1 sube la versión ANTES de escribir el archivo: si la primera lectura cae en
     * medio de la primera escritura, se queda con lo viejo. En la caja pasan segundos entre las dos; aquí, nada.
     */
    private fun pieza(disco: DataStore<Preferences> = this.disco, plazoMs: Long = 30_000): PapelDeApertura {
        val leyo = java.util.concurrent.CountDownLatch(1)
        val avisa = object : DataStore<Preferences> by disco {
            override val data = disco.data.onEach { leyo.countDown() }.onCompletion { leyo.countDown() }
        }
        return PapelDeApertura(repo, printer, ajustes, storage, avisa, scope, plazoMs)
            .also { assertTrue("no leyó el disco", leyo.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
    }

    private val conteo = ConteoDeEfectivo().con(PiezaDeEfectivo.BILLETE_500, 1)
    private fun caja(id: String = "local-1", cents: Int = 50_000, venueId: String = "v1") =
        sesionLocal(id, openedAt = haceMinutos(1), startingAmountCents = cents).copy(venueId = venueId)
    private val si = PedidoDelPapel(imprimir = true, conteo = conteo)
    private val no = PedidoDelPapel(imprimir = false, conteo = conteo)

    private fun esperar(que: String, cond: () -> Boolean) {
        val limite = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < limite) { if (cond()) return; Thread.sleep(5) }
        fail(que)
    }
    private fun PapelDeApertura.quieta() = esperar("sigue imprimiendo") { !imprimiendo.value }
    private fun PapelDeApertura.abre(caja: com.avoqado.pos.cashdrawer.data.model.CashDrawerSessionEntity, pedido: PedidoDelPapel) {
        abierta = caja
        alAbrir(caja, pedido)
        esperar("no anotó la apertura") { runBlocking { disco.data.first() }[stringPreferencesKey("nota:${caja.venueId}")]?.contains(caja.id) == true }
        esperar("no guardó el interruptor") { prendido() == pedido.imprimir }
        quieta()
    }
    private fun PapelDeApertura.toca() { imprimir(abierta!!); quieta() }
    private fun PapelDeApertura.volverAImprimir() { imprimir(aviso.value!!.caja); quieta() }

    // MARK: - El papel al abrir

    @Test
    fun `con el interruptor prendido sale un papel original, con lo que conto y los nombres de ese momento`() {
        cajaDelAparato = "Barra"
        val p = pieza()
        p.abre(caja(), si)

        assertEquals(1, papeles.size)
        for (s in listOf("Estética Rosa", "Caja: Barra", "Aparato: Mostrador", "\$500.00", "1 x \$500")) assertTrue(s, papeles[0].contains(s))
        assertFalse(papeles[0].contains("REIMPRESIÓN"))
        assertNull(p.aviso.value)
    }

    @Test
    fun `viene apagado, apagado no imprime, y el aparato recuerda lo ultimo aunque se reinicie`() {
        val p = pieza()
        assertFalse("de fábrica", p.prendido())
        p.abre(caja(), si)
        negocio = "v2"
        assertFalse("es por negocio", p.prendido())
        negocio = "v1"
        val reiniciada = pieza()
        esperar("lo recuerda al reiniciar") { reiniciada.prendido() }
        p.abre(caja("local-2"), no)
        assertEquals("sólo el de la primera", 1, papeles.size)
    }

    /** Un rollo de 58 mm en una impresora de 80: sin su margen, el papel sale mocho de la izquierda. */
    @Test
    fun `sale con el margen que el negocio le puso a su impresora`() {
        impresora = impresora!!.copy(paperWidthMm = 58, leftMarginChars = 5)
        pieza().abre(caja(), si)
        assertTrue(papeles.single().contains("\u001DL\u003C\u0000")) // GS L, 5 columnas de 12 puntos
    }

    @Test
    fun `abrir nunca espera a la impresora`() {
        compuerta = CompletableDeferred()
        val p = pieza()
        abierta = caja()
        p.alAbrir(caja(), si) // regresa aunque la impresora no conteste
        esperar("ya va en camino") { intentos == 1 }
        assertTrue(papeles.isEmpty())
        compuerta!!.complete(Unit)
        p.quieta()
        assertEquals(1, papeles.size)
    }

    // MARK: - El botón

    @Test
    fun `apagado, el boton saca el original con su desglose y el siguiente ya dice REIMPRESION`() {
        val p = pieza()
        p.abre(caja(), no)
        assertTrue(papeles.isEmpty())
        p.toca(); p.toca()
        assertEquals(2, papeles.size)
        assertFalse(papeles[0].contains("REIMPRESIÓN"))
        assertTrue(papeles[0].contains("1 x \$500"))
        assertTrue(papeles[1].contains("REIMPRESIÓN"))
        assertTrue(papeles[1].contains("1 x \$500"))
    }

    @Test
    fun `una caja que este aparato no anoto sale marcada, sin desglose ni aparato`() {
        val p = pieza()
        p.abre(caja(), si)
        abierta = caja("de-otra-tableta", cents = 50_000)
        p.toca()
        assertTrue(papeles[1].contains("REIMPRESIÓN"))
        for (s in listOf("Billetes", "Aparato:")) assertFalse(s, papeles[1].contains(s))
    }

    @Test
    fun `cuando el servidor le cambia el id sigue siendo la misma apertura`() {
        val p = pieza()
        p.abre(caja("local-1"), no)
        alias["local-1"] = "srv-9"
        abierta = caja("srv-9")
        p.toca()
        assertFalse(papeles.single().contains("REIMPRESIÓN"))
        assertTrue(papeles.single().contains("1 x \$500"))
    }

    @Test
    fun `si el servidor la ligo a la caja de otro, el boton saca el fondo de la caja real`() {
        impresoraFalla = true
        val p = pieza()
        p.abre(caja("local-1", cents = 50_000), si)
        impresoraFalla = false
        abierta = caja("srv-de-otro", cents = 80_000) // sin alias: así adopta el repositorio la de otro aparato
        p.toca()
        assertTrue(papeles.single().contains("\$800.00"))
        assertFalse(papeles.single().contains("\$500.00"))
    }

    @Test
    fun `un segundo toque a media impresion no saca otro, y solo el boton avisa que ya se mando`() {
        val p = pieza()
        p.abre(caja(), si)
        compuerta = CompletableDeferred()
        var enviados = 0
        p.imprimir(abierta!!) { enviados++ }
        assertTrue("ocupado desde que se acepta el toque", p.imprimiendo.value)
        p.imprimir(abierta!!) { enviados++ }
        compuerta!!.complete(Unit)
        p.quieta()
        assertEquals(2, papeles.size)
        assertEquals(1, enviados)
    }

    // MARK: - Cuando algo falla

    @Test
    fun `impresora apagada avisa, y Volver a imprimir saca la REIMPRESION y quita el aviso`() {
        impresoraFalla = true
        val p = pieza()
        p.abre(caja(), si)
        assertEquals("local-1" to Falla.NO_SALIO, p.aviso.value?.let { it.caja.id to it.falla })
        impresoraFalla = false
        p.toca()
        assertTrue(papeles.single().contains("REIMPRESIÓN"))
        assertNull(p.aviso.value)
    }

    /** Codex plan r3 #1: el DUEÑO pasó la tableta de la principal a «Barra», ya abierta con otro fondo, con la franja a la vista. */
    @Test
    fun `si le cambiaron la caja al aparato, la franja saca el que no salio y el boton el de la que se ve`() {
        impresoraFalla = true
        val p = pieza()
        p.abre(caja(), si)
        impresoraFalla = false
        abierta = caja("barra-1", cents = 80_000).copy(cajaId = "barra")
        p.volverAImprimir()
        p.toca()
        assertTrue(papeles[0].contains("\$500.00"))
        assertTrue(papeles[1].contains("\$800.00"))
    }

    /**
     * Codex código r1 #1: no sale el papel de $500 -> cierran esa caja -> otra tableta abre la MISMA caja con $800 y aquí llega sola, con la
     * franja todavía a la vista. «Volver a imprimir» es el papel que no salió, no el fondo del turno siguiente.
     */
    @Test
    fun `Volver a imprimir saca el papel que no salio aunque ya haya otro turno en la misma caja`() {
        impresoraFalla = true
        val p = pieza()
        p.abre(caja(), si)
        impresoraFalla = false
        abierta = caja("de-otra-tableta", cents = 80_000)
        p.volverAImprimir()
        for (s in listOf("\$500.00", "1 x \$500", "REIMPRESIÓN")) assertTrue(s, papeles.single().contains(s))
        assertNull(p.aviso.value)
    }

    /** Codex código r2 #1: el papel de $500 sigue sin salir, y sacar el de la caja que se ve no lo da por bueno. */
    @Test
    fun `sacar el de la caja que se ve no quita el aviso de otra apertura, y sacar el suyo si`() {
        impresoraFalla = true
        val p = pieza()
        p.abre(caja(), si)
        impresoraFalla = false
        abierta = caja("de-otra-tableta", cents = 80_000)
        p.toca()
        assertEquals("local-1", p.aviso.value?.caja?.id)
        alias["local-1"] = "srv-9"
        abierta = caja("srv-9") // la misma, ya con el id del servidor
        p.toca()
        assertNull(p.aviso.value)
    }

    /** Codex plan r3 #1: el papel anterior falla cuando ya se abrió otra caja con el interruptor apagado. */
    @Test
    fun `la falla de un papel anterior no deja su aviso sobre la caja nueva`() {
        compuerta = CompletableDeferred()
        impresoraFalla = true
        val p = pieza()
        abierta = caja("local-1")
        p.alAbrir(caja("local-1"), si)
        esperar("ya va en camino") { intentos == 1 }
        abierta = caja("local-2")
        p.alAbrir(caja("local-2"), no)
        compuerta!!.complete(Unit)
        esperar("quedó la nota nueva") { runBlocking { disco.data.first() }[stringPreferencesKey("nota:v1")]?.contains("local-2") == true }
        p.quieta()
        assertNull(p.aviso.value)
    }

    @Test
    fun `sin impresora lo dice, no gasta el original y Entendido lo quita`() {
        impresora = null
        val p = pieza()
        p.abre(caja(), si)
        assertEquals(Falla.SIN_IMPRESORA, p.aviso.value?.falla)
        p.entendido()
        assertNull(p.aviso.value)
        impresora = SavedPrinter(name = "Recibos", connectionType = "wifi", address = "10.0.0.9", port = 9100)
        p.toca()
        assertFalse("nunca se había mandado nada", papeles.single().contains("REIMPRESIÓN"))
    }

    @Test
    fun `una impresora que no contesta suelta su turno, avisa y no imprime tarde`() {
        compuerta = CompletableDeferred()
        val p = pieza(plazoMs = 200)
        p.abre(caja(), si)
        assertEquals(Falla.NO_SALIO, p.aviso.value?.falla)
        compuerta!!.complete(Unit)
        Thread.sleep(100)
        assertTrue("lo vencido no sale tarde", papeles.isEmpty())
    }

    /**
     * Codex código r1 #3: en WINDOWS la llamada nativa trabada no se puede cancelar. No detiene lo demás: se avisa a su hora, la siguiente
     * apertura queda anotada y con otra impresora el papel sale. Lo vencido no sale aunque el controlador se destrabe.
     */
    @Test
    fun `un controlador trabado no detiene los papeles siguientes ni saca el suyo tarde`() {
        val trabado = java.util.concurrent.CountDownLatch(1).also { controladorTrabado = it }
        try {
            val p = pieza(plazoMs = 200)
            abierta = caja("local-1")
            p.alAbrir(caja("local-1"), si)
            esperar("avisa aunque siga trabado") { p.aviso.value?.falla == Falla.NO_SALIO }
            controladorTrabado = null // cambiaron a otra impresora
            p.abre(caja("local-2", cents = 70_000), no)
            p.toca()
            assertTrue(papeles.single().contains("\$700.00"))
            trabado.countDown()
            Thread.sleep(200)
            assertEquals("lo vencido no sale tarde", 1, papeles.size)
        } finally {
            trabado.countDown()
        }
    }

    @Test
    fun `la app murio a media impresion - la marca ya estaba en disco`() {
        compuerta = CompletableDeferred()
        val archivo = temporal.root.resolve("papel.preferences_pb")
        val p = pieza()
        abierta = caja()
        p.alAbrir(caja(), si)
        esperar("ya va en camino") { intentos == 1 }
        val copia = archivo.copyTo(temporal.root.resolve("tras-morir.preferences_pb")) // lo que hay en disco en ese instante
        compuerta = null
        val otra = pieza(disco = discoEn(copia))
        otra.toca()
        assertTrue(papeles.single().contains("REIMPRESIÓN"))
    }

    @Test
    fun `si el disco no guarda, abrir no truena, no imprime a ciegas y lo dice`() {
        val roto = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = kotlinx.coroutines.flow.flow { throw IOException("disco") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("disco")
        }
        val p = pieza(disco = roto)
        assertFalse(p.prendido())
        abierta = caja()
        p.alAbrir(caja(), si)
        esperar("lo dice") { p.aviso.value?.falla == Falla.NO_SALIO }
        p.quieta()
        assertTrue(papeles.isEmpty())
        p.toca()
        assertTrue("el botón sí lo saca, marcado", papeles.single().contains("REIMPRESIÓN"))
    }

    @Test
    fun `abrir otra caja mientras el papel anterior no sale deja la nota y el aviso de la nueva`() {
        compuerta = CompletableDeferred()
        val p = pieza()
        abierta = caja("local-1")
        p.alAbrir(caja("local-1"), si)
        esperar("ya va en camino") { intentos == 1 }
        abierta = caja("local-2", cents = 70_000)
        p.alAbrir(caja("local-2", cents = 70_000), PedidoDelPapel(imprimir = false, conteo = null))
        compuerta!!.complete(Unit)
        esperar("quedó la nota nueva") { runBlocking { disco.data.first() }[stringPreferencesKey("nota:v1")]?.contains("local-2") == true }
        p.quieta()
        p.toca()
        assertEquals(2, papeles.size)
        assertTrue(papeles[1].contains("\$700.00"))
        assertFalse("la nueva nunca se había impreso", papeles[1].contains("REIMPRESIÓN"))
    }
}

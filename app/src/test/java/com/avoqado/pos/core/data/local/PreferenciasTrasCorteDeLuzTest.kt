package com.avoqado.pos.core.data.local

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.core.app.ApplicationProvider
import com.avoqado.pos.articles.data.ArticlesRepository
import com.avoqado.pos.customers.data.LineaDePaquete
import com.avoqado.pos.customers.data.PendingGrantQueue
import com.avoqado.pos.payment.data.AlmacenEnPreferencias
import com.avoqado.pos.payment.data.PayLaterQueue
import com.avoqado.pos.payment.data.PayLaterRow
import com.avoqado.pos.pos.data.AreaTicketCodeStore
import com.avoqado.pos.pos.data.AreaTicketMint
import com.avoqado.pos.pos.data.SavedCartsRepository
import com.avoqado.pos.pos.data.model.SavedCart
import com.avoqado.pos.printing.data.PrefsComoAlmacen
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * hz:f04f51bf:D6: `commit()` manda al disco el archivo, pero no la carpeta: tras un corte de luz Android encuentra el archivo de antes y regresa
 * lo anterior (medido en ext4, `Avoqado/docs/audit/2026-12-24-preferencias-firmes/corte-de-luz/`). Aquí [disco] es lo que sobrevive al corte: la
 * carpeta como estaba la última vez que se mandó. Cada lista de dinero se abre como en la app, con las preferencias de verdad.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PreferenciasTrasCorteDeLuzTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val carpeta = File(app.dataDir, "shared_prefs")
    private val disco = Files.createTempDirectory("disco").toFile()
    private var veces = 0

    /** Sólo quien manda la carpeta al disco pregunta dónde está. */
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getDataDir(): File { veces++; llegaAlDisco(); return super.getDataDir() }
    }
    private val sesion = mockk<SecureStorage>(relaxed = true) { every { venueId } returns "v1"; every { userId } returns "ana" }

    private fun llegaAlDisco() { disco.deleteRecursively(); carpeta.copyRecursively(disco) }
    private fun trasElCorte(nombre: String) = File(disco, "$nombre.xml").takeIf { it.exists() }?.readText().orEmpty()

    @Before fun abrir() {
        mockkStatic(EncryptedSharedPreferences::class)
        mockkConstructor(MasterKey.Builder::class)
        every { anyConstructed<MasterKey.Builder>().setKeyScheme(any()) } answers { self as MasterKey.Builder }
        every { anyConstructed<MasterKey.Builder>().build() } returns mockk()
        every { EncryptedSharedPreferences.create(any<Context>(), any(), any<MasterKey>(), any(), any()) } answers {
            app.getSharedPreferences(secondArg(), Context.MODE_PRIVATE)
        }
    }

    @After fun limpiar() { unmockkAll(); disco.deleteRecursively() }

    @Test fun `el retiro por subir`() {
        val s = SecureStorage(context)
        s.setPendingDrawerOpsJson("v1", "[apertura]")
        s.setPendingDrawerOpsJson("v1", "[apertura,retiro]")
        assertTrue(trasElCorte("avoqado_secure_prefs"), "[apertura,retiro]" in trasElCorte("avoqado_secure_prefs"))
    }

    @Test fun `el cobro con tarjeta que se le mando a la terminal`() {
        assertTrue(SecureStorage(context).escribirCuentasCobradasAqui { "cuenta-1" })
        assertTrue(trasElCorte("avoqado_secure_prefs"), "cuenta-1" in trasElCorte("avoqado_secure_prefs"))
    }

    @Test fun `la llave con la que se emite un vale`() {
        assertTrue(LlaveDeEmisionDeVales.guardar(preferenciasDe(SecureStorage(context)), "v1", "llave-1"))
        assertTrue(trasElCorte("avoqado_secure_prefs"), "llave-1" in trasElCorte("avoqado_secure_prefs"))
    }

    @Test fun `la cuenta de Pagar despues`() = runBlocking {
        val cola = PayLaterQueue(context, mockk(relaxed = true), sesion, SavedCartsRepository(context, sesion), mockk(relaxed = true))
        val fila = PayLaterRow("pay-later:1", "v1", "ana", "cli", "Eva", 5000, "{}", creadaEn = 1)
        assertTrue(cola.guardar(fila))
        assertTrue(trasElCorte("pagar_despues_pendientes"), "pay-later:1" in trasElCorte("pagar_despues_pendientes"))
    }

    @Test fun `el paquete que se cobra y falta entregar`() {
        val articulos = mockk<ArticlesRepository>(relaxed = true) { every { creditPacks } returns MutableStateFlow(emptyList()) }
        val cola = PendingGrantQueue(context, articulos, sesion, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        assertTrue(cola.armar("venta-1", listOf(LineaDePaquete("l1", "ocho-clases", "8 clases", 80_000)), "cli", "Eva"))
        assertTrue(trasElCorte("pending_pack_grants"), "ocho-clases" in trasElCorte("pending_pack_grants"))
    }

    @Test fun `la cancelacion de un cobro`() {
        assertTrue(AlmacenEnPreferencias(context, "cancelaciones_de_cobro", "intenciones").escribir("cancelar-1"))
        assertTrue(trasElCorte("cancelaciones_de_cobro"), "cancelar-1" in trasElCorte("cancelaciones_de_cobro"))
    }

    @Test fun `el carrito guardado`() {
        assertTrue(SavedCartsRepository(context, sesion).saveCart(SavedCart(id = "carrito-1", name = "Eva", items = emptyList())))
        assertTrue(trasElCorte("saved_carts"), "carrito-1" in trasElCorte("saved_carts"))
    }

    /** Si el contador regresa, el siguiente vale sale con el código de uno que ya se entregó. */
    @Test fun `el numero del ultimo vale`() {
        val vales = AreaTicketCodeStore(context)
        assertTrue(vales.setPartition(17))
        val ultimo = (1..3).map { vales.mintNext() as AreaTicketMint.Minted }.last()
        assertTrue(trasElCorte("avoqado_area_ticket_code"), "\"${ultimo.counter}\"" in trasElCorte("avoqado_area_ticket_code"))
    }

    @Test fun `la comanda que no salio`() {
        assertTrue(PrefsComoAlmacen(context).escribir("comanda-1"))
        assertTrue(trasElCorte("comandas_pendientes"), "comanda-1" in trasElCorte("comandas_pendientes"))
    }

    @Test fun `lo que no espera al disco sigue sin esperar`() {
        val s = SecureStorage(context)
        veces = 0
        s.venueName = "Centro"
        assertEquals("Centro", s.venueName)
        assertEquals(0, veces)
    }

    @Test fun `si la carpeta no se deja mandar, lo guardado sigue contando como guardado`() {
        val sinCarpeta = object : ContextWrapper(app) { override fun getDataDir() = File("/no/existe") }
        assertTrue(PrefsComoAlmacen(sinCarpeta).escribir("comanda-1"))
        assertEquals("comanda-1", PrefsComoAlmacen(sinCarpeta).leer())
    }

    private fun preferenciasDe(s: SecureStorage) = SecureStorage::class.java.getDeclaredField("prefs")
        .apply { isAccessible = true }.get(s) as android.content.SharedPreferences
}

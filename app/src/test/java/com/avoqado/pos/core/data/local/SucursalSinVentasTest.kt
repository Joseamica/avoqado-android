package com.avoqado.pos.core.data.local

import android.content.SharedPreferences
import com.avoqado.pos.auth.data.model.RefreshResponse
import com.avoqado.pos.auth.data.model.VenueData
import com.avoqado.pos.auth.data.model.marca
import com.avoqado.pos.payment.PrefsEnMemoria
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * hz:ddfcd1d0:D5 · CEDIS fase 0: el almacén entra al POS para contar y registrar merma, pero no vende. El aparato sabe de CADA
 * sucursal si vende con lo que le dijo el SERVIDOR al entrar, al cambiar de usuario y en cada renovación. Es un dato de la sucursal
 * (no de quien entra): se guarda por id, sirve sin red, y una sesión de antes (sin el dato) vende como hoy.
 */
class SucursalSinVentasTest {

    @Test
    fun `un almacen sin ventas dice que es almacen`() {
        assertEquals(
            "Esta sucursal es un almacén: aquí no se vende.",
            avisoSinVentas(MarcaDeSucursal(venueId = "v", operationalRole = "CEDIS", salesEnabled = false)),
        )
    }

    @Test
    fun `una sucursal con las ventas apagadas que no es almacen lo dice asi`() {
        assertEquals(
            "Esta sucursal tiene las ventas apagadas: aquí no se vende.",
            avisoSinVentas(MarcaDeSucursal(venueId = "v", operationalRole = "STORE", salesEnabled = false)),
        )
    }

    @Test
    fun `una sucursal que vende, o sin el dato, vende como hoy`() {
        assertNull(avisoSinVentas(MarcaDeSucursal(venueId = "v", operationalRole = "STORE", salesEnabled = true)))
        assertNull(avisoSinVentas(MarcaDeSucursal(venueId = "v", operationalRole = null, salesEnabled = null)))
        assertNull(avisoSinVentas(null))
    }

    // MARK: - Lo guardado en el aparato

    private fun almacen(prefs: SharedPreferences): SecureStorage {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val s = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, SecureStorage::class.java) as SecureStorage
        fun field(name: String, value: Any) { SecureStorage::class.java.getDeclaredField(name).apply { isAccessible = true }.set(s, value) }
        field("prefs", mockk<SharedPreferences>(relaxed = true)); field("plainPrefs", prefs)
        return s
    }

    private val disco = PrefsEnMemoria()
    private val prefs = disco.context.getSharedPreferences("avoqado", 0)

    @Test
    fun `P1 las marcas se guardan por sucursal y una lista nueva no borra las que ya se sabian`() {
        val s = almacen(prefs)
        s.anotarMarcas(listOf(MarcaDeSucursal("almacen", "CEDIS", false), MarcaDeSucursal("tienda", "STORE", true)))

        // Otra persona entra (o un relevo por PIN) y sólo trae su sucursal: el almacén sigue sin vender.
        s.anotarMarcas(listOf(MarcaDeSucursal("tienda", "STORE", true)))

        assertEquals("Esta sucursal es un almacén: aquí no se vende.", s.avisoSinVentasDe("almacen"))
        assertNull(s.avisoSinVentasDe("tienda"))
        // Sobrevive a reiniciar la app: está en disco.
        assertEquals("Esta sucursal es un almacén: aquí no se vende.", almacen(prefs).avisoSinVentasDe("almacen"))
    }

    @Test
    fun `el SUPERADMIN quita la marca y la siguiente renovacion la quita del aparato`() {
        val s = almacen(prefs)
        s.anotarMarcas(listOf(MarcaDeSucursal("almacen", "CEDIS", false)))

        s.anotarMarcas(listOf(MarcaDeSucursal("almacen", "STORE", true)))

        assertNull(s.avisoSinVentasDe("almacen"))
    }

    @Test
    fun `un servidor viejo sin el dato no borra la marca que ya se sabia`() {
        val s = almacen(prefs)
        s.anotarMarcas(listOf(MarcaDeSucursal("almacen", "CEDIS", false)))

        s.anotarMarcas(listOf(MarcaDeSucursal("almacen", null, null)))

        assertEquals("Esta sucursal es un almacén: aquí no se vende.", s.avisoSinVentasDe("almacen"))
    }

    @Test
    fun `sin sucursal o sin nada guardado, vende`() {
        val s = almacen(prefs)
        assertNull(s.avisoSinVentasDe(null))
        assertNull(s.avisoSinVentasDe("nunca-vista"))
    }

    // MARK: - Lo que manda el SERVIDOR (campos nuevos y opcionales)

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `la renovacion trae las marcas de todas sus sucursales, y un servidor viejo sin ellas se lee igual`() {
        val nueva = json.decodeFromString<RefreshResponse>(
            """{"accessToken":"a","refreshToken":"r","marcasDeSucursal":[{"venueId":"v1","operationalRole":"CEDIS","salesEnabled":false}]}""",
        )
        assertEquals(listOf(MarcaDeSucursal("v1", "CEDIS", false)), nueva.marcasDeSucursal)

        val vieja = json.decodeFromString<RefreshResponse>("""{"accessToken":"a","refreshToken":"r"}""")
        assertTrue(vieja.marcasDeSucursal.isEmpty())
    }

    @Test
    fun `la sucursal del login trae su marca, y sin ella queda sin dato`() {
        val conMarca = json.decodeFromString<VenueData>("""{"id":"v1","name":"Almacén","operationalRole":"CEDIS","salesEnabled":false}""")
        assertEquals(MarcaDeSucursal("v1", "CEDIS", false), conMarca.marca())

        val sinMarca = json.decodeFromString<VenueData>("""{"id":"v1","name":"Centro"}""")
        assertEquals(MarcaDeSucursal("v1", null, null), sinMarca.marca())
    }
}

package com.avoqado.pos.kds.data

import android.content.Context
import android.content.SharedPreferences
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Lo que ESTA tablet recuerda. Sin Robolectric: `SharedPreferences` es interfaz (patrón `BorradorDeConteoPrefsTest`). */
class KdsPrefsTest {

    private val guardado = mutableMapOf<String, Any?>()
    private val editor = mockk<SharedPreferences.Editor>()
    private val prefs = mockk<SharedPreferences>()
    private val context = mockk<Context>()

    @Before
    fun armar() {
        every { context.getSharedPreferences("avoqado_kds", Context.MODE_PRIVATE) } returns prefs
        every { prefs.getString(any(), any()) } answers { guardado[firstArg<String>()] as String? ?: secondArg<String?>() }
        every { prefs.getBoolean(any(), any()) } answers { guardado[firstArg<String>()] as Boolean? ?: secondArg<Boolean>() }
        every { prefs.edit() } returns editor
        every { editor.putString(any(), any()) } answers { guardado[firstArg<String>()] = secondArg<String?>(); editor }
        every { editor.putBoolean(any(), any()) } answers { guardado[firstArg<String>()] = secondArg<Boolean>(); editor }
        every { editor.apply() } just Runs
        every { editor.commit() } returns true
    }

    @Test
    fun `la estacion se recuerda POR NEGOCIO - otra sucursal no hereda la de la primera`() {
        val kds = KdsPrefs(context)
        kds.guardarEstacion("venue-centro", "st-barra")
        assertEquals("st-barra", kds.estacion("venue-centro"))
        assertNull(kds.estacion("venue-norte"))
    }

    @Test
    fun `la foto del tablero conserva impresionReparto y una foto vieja sin el campo se lee con null`() = runTest {
        val kds = KdsPrefs(context).also { it.io = Dispatchers.Unconfined }
        val ir = com.avoqado.pos.kds.domain.ImpresionReparto("RAPPI", "cA", false, "cB")
        val o = com.avoqado.pos.kds.domain.KDSOrder(
            id = "k1", orderNumber = "1", orderType = "Delivery", items = emptyList(), createdAt = 1L,
            status = com.avoqado.pos.kds.domain.KDSOrderStatus.NEW, impresionReparto = ir,
        )
        kds.guardarFoto("v", "s", listOf(o), tomadaEnMillis = 1_000L)
        assertEquals(ir, kds.foto("v", "s", ahora = 2_000L)!!.single().impresionReparto)

        guardado["board_v_old"] = """{"tomadaEnMillis":1000,"comandas":[{"id":"k1","orderNumber":"1","orderType":"Delivery","items":[],"createdAt":1,"status":"NEW"}]}"""
        assertNull(kds.foto("v", "old", ahora = 2_000L)!!.single().impresionReparto)
    }

    /**
     * hz:128dcac1:D1 #3: si el disco no acepta la foto, Android ya cambió su memoria (aquí, `putString` escribe de una vez): se
     * regresa a la anterior, que es la que hay en el disco, y lo dice con `false`.
     */
    @Test
    fun `si el disco no acepta la foto la memoria vuelve a la anterior y lo dice`() = runTest {
        val kds = KdsPrefs(context).also { it.io = Dispatchers.Unconfined }
        assertTrue(kds.guardarFoto("v", "s", foto("k1"), tomadaEnMillis = 1_000L))

        every { editor.commit() } returns false
        assertFalse(kds.guardarFoto("v", "s", foto("k2"), tomadaEnMillis = 1_000L))

        assertEquals(listOf("k1"), kds.foto("v", "s", ahora = 2_000L)!!.map { it.id })
    }

    /** hz:128dcac1:D1 (Codex r1 #1): una foto ya pedida se escribe aunque se cancele quien la pidió (la pantalla se cerró). */
    @Test
    fun `una foto pedida se escribe aunque se cancele quien la pidio`() = runTest {
        val kds = KdsPrefs(context).also { it.io = StandardTestDispatcher(testScheduler) }
        val pidio = launch(start = CoroutineStart.UNDISPATCHED) { kds.guardarFoto("v", "s", foto("k1"), tomadaEnMillis = 1_000L) }
        pidio.cancel()
        advanceUntilIdle()
        assertEquals(listOf("k1"), kds.foto("v", "s", ahora = 2_000L)?.map { it.id })
    }

    private fun foto(id: String) = listOf(com.avoqado.pos.kds.domain.KDSOrder(
        id = id, orderNumber = "1", orderType = "Mesa 1", items = emptyList(), createdAt = 1L,
        status = com.avoqado.pos.kds.domain.KDSOrderStatus.NEW,
    ))

    @Test
    fun `sin nada guardado suena y la letra es normal`() {
        val kds = KdsPrefs(context)
        assertTrue(kds.sonido)
        assertFalse(kds.letraGrande)
    }

    @Test
    fun `sonido y letra grande sobreviven a que la pantalla se cierre`() {
        KdsPrefs(context).apply {
            sonido = false
            letraGrande = true
        }
        val otra = KdsPrefs(context)
        assertFalse(otra.sonido)
        assertTrue(otra.letraGrande)
    }
}

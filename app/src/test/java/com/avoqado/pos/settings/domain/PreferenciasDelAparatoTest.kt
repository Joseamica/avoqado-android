package com.avoqado.pos.settings.domain

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Lo que ESTE aparato recuerda de sí mismo (Ajustes › Este aparato). Patrón de `KdsPrefsTest`. */
class PreferenciasDelAparatoTest {

    private val guardado = mutableMapOf<String, Any?>()
    private val editor = mockk<SharedPreferences.Editor>()
    private val prefs = mockk<SharedPreferences>()
    private val context = mockk<Context>()

    @Before
    fun armar() {
        every { context.getSharedPreferences("avoqado_ajustes_del_aparato", Context.MODE_PRIVATE) } returns prefs
        every { prefs.getString(any(), any()) } answers { guardado[firstArg<String>()] as String? ?: secondArg<String?>() }
        every { prefs.getBoolean(any(), any()) } answers { guardado[firstArg<String>()] as Boolean? ?: secondArg<Boolean>() }
        every { prefs.edit() } returns editor
        every { editor.putString(any(), any()) } answers { guardado[firstArg<String>()] = secondArg<String?>(); editor }
        every { editor.putBoolean(any(), any()) } answers { guardado[firstArg<String>()] = secondArg<Boolean>(); editor }
        every { editor.commit() } returns true
    }

    @Test
    fun `sin nada guardado - todo como hoy`() =
        assertEquals(AjustesDelAparato(), PreferenciasDelAparato(context).ajustes.value)

    @Test
    fun `cambiar guarda y una instancia nueva lo lee igual`() {
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = Runnable::run }
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO, carritoALaIzquierda = true, escanerConCamara = false, sonarSiNoSeCobra = false) }
        val esperado = AjustesDelAparato(Aspecto.OSCURO, carritoALaIzquierda = true, escanerConCamara = false, sonarSiNoSeCobra = false)
        assertEquals(esperado, p.ajustes.value)
        assertEquals(esperado, PreferenciasDelAparato(context).ajustes.value)
    }

    @Test
    fun `si el aparato no lo guarda la pantalla se queda como estaba (Codex codigo r4 #4)`() {
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = Runnable::run }
        every { editor.commit() } returns false
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO, sonarSiNoSeCobra = false) }
        assertEquals(AjustesDelAparato(), p.ajustes.value)
    }

    @Test
    fun `guardar no traba la pantalla - se ve al momento y se escribe en otro hilo (Codex codigo r5 #2)`() {
        val listo = CountDownLatch(1)
        var hiloDelGuardado: Thread? = null
        every { editor.commit() } answers { hiloDelGuardado = Thread.currentThread(); listo.countDown(); true }
        val p = PreferenciasDelAparato(context)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        assertEquals(Aspecto.OSCURO, p.ajustes.value.aspecto)
        assertTrue(listo.await(5, TimeUnit.SECONDS))
        assertTrue(hiloDelGuardado != Thread.currentThread())
    }

    @Test
    fun `un guardado que falla no deshace lo que se cambio despues - lo guarda el siguiente`() {
        val cola = mutableListOf<Runnable>()
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = { cola += it } }
        every { editor.commit() } returnsMany listOf(false, true)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        p.cambiar { it.copy(carritoALaIzquierda = true) }
        cola.forEach { it.run() }
        assertEquals(AjustesDelAparato(Aspecto.OSCURO, carritoALaIzquierda = true), p.ajustes.value)
    }

    @Test
    fun `si falla el ultimo guardado la pantalla regresa a lo ultimo que si se guardo`() {
        val cola = mutableListOf<Runnable>()
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = { cola += it } }
        every { editor.commit() } returnsMany listOf(true, false)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        p.cambiar { it.copy(carritoALaIzquierda = true) }
        cola.forEach { it.run() }
        assertEquals(AjustesDelAparato(Aspecto.OSCURO), p.ajustes.value)
    }

    @Test
    fun `si el aparato no lo guarda queda marcado para avisar y el siguiente guardado bueno lo quita (Codex codigo r5 #3)`() {
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = Runnable::run }
        every { editor.commit() } returnsMany listOf(false, true)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        assertTrue(p.noSeGuardo.value)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        assertFalse(p.noSeGuardo.value)
    }

    @Test
    fun `un aspecto desconocido guardado cae a Como el sistema`() {
        guardado["aspecto"] = "AZUL"
        assertEquals(Aspecto.SISTEMA, PreferenciasDelAparato(context).ajustes.value.aspecto)
    }

    @Test
    fun `esOscuro - sistema sigue al aparato, claro y oscuro mandan`() {
        assertTrue(Aspecto.SISTEMA.esOscuro(true)); assertFalse(Aspecto.SISTEMA.esOscuro(false))
        assertFalse(Aspecto.CLARO.esOscuro(true)); assertTrue(Aspecto.OSCURO.esOscuro(false))
    }
}

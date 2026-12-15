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
    fun `guardar no traba la pantalla y la pantalla cambia hasta que el disco confirma (decision A, 13-dic)`() {
        val escribiendo = CountDownLatch(1)
        val suelta = CountDownLatch(1)
        var hiloDelGuardado: Thread? = null
        every { editor.commit() } answers {
            hiloDelGuardado = Thread.currentThread(); escribiendo.countDown(); suelta.await(5, TimeUnit.SECONDS); true
        }
        val p = PreferenciasDelAparato(context)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        assertTrue(escribiendo.await(5, TimeUnit.SECONDS))
        assertEquals(Aspecto.SISTEMA, p.ajustes.value.aspecto)
        suelta.countDown()
        val limite = System.currentTimeMillis() + 5_000
        while (p.ajustes.value.aspecto != Aspecto.OSCURO && System.currentTimeMillis() < limite) Thread.sleep(5)
        assertEquals(Aspecto.OSCURO, p.ajustes.value.aspecto)
        assertTrue(hiloDelGuardado != Thread.currentThread())
    }

    @Test
    fun `un guardado que falla se pierde y el siguiente parte de lo guardado`() {
        val cola = mutableListOf<Runnable>()
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = { cola += it } }
        every { editor.commit() } returnsMany listOf(false, true)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        p.cambiar { it.copy(carritoALaIzquierda = true) }
        cola.forEach { it.run() }
        assertEquals(AjustesDelAparato(carritoALaIzquierda = true), p.ajustes.value)
        assertEquals(AjustesDelAparato(carritoALaIzquierda = true), PreferenciasDelAparato(context).ajustes.value)
    }

    @Test
    fun `si falla el ultimo guardado la pantalla se queda en lo ultimo que si se guardo`() {
        val cola = mutableListOf<Runnable>()
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = { cola += it } }
        every { editor.commit() } returnsMany listOf(true, false)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        p.cambiar { it.copy(carritoALaIzquierda = true) }
        cola.forEach { it.run() }
        assertEquals(AjustesDelAparato(Aspecto.OSCURO), p.ajustes.value)
    }

    @Test
    fun `falla Oscuro y luego Oscuro se guarda - la pantalla dice Oscuro (Codex codigo r6 #1)`() {
        guardado["aspecto"] = "CLARO"
        val cola = mutableListOf<Runnable>()
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = { cola += it } }
        every { editor.commit() } returnsMany listOf(false, true)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        assertEquals(Aspecto.CLARO, p.ajustes.value.aspecto)
        cola.forEach { it.run() }
        assertEquals(Aspecto.OSCURO, p.ajustes.value.aspecto)
    }

    @Test
    fun `un interruptor tocado dos veces antes de guardar regresa a como estaba - cuenta cada toque`() {
        val cola = mutableListOf<Runnable>()
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = { cola += it } }
        p.cambiar { it.copy(sonarSiNoSeCobra = !it.sonarSiNoSeCobra) }
        p.cambiar { it.copy(sonarSiNoSeCobra = !it.sonarSiNoSeCobra) }
        cola.forEach { it.run() }
        assertTrue(p.ajustes.value.sonarSiNoSeCobra)
        assertEquals(true, guardado["sonar_no_cobro"])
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
    fun `un guardado bueno que ya estaba en fila no borra el aviso de uno que fallo (Codex codigo r7 #1)`() {
        val cola = mutableListOf<Runnable>()
        val p = PreferenciasDelAparato(context).apply { enSegundoPlano = { cola += it } }
        every { editor.commit() } returnsMany listOf(false, true, true)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        p.cambiar { it.copy(sonarSiNoSeCobra = !it.sonarSiNoSeCobra) }
        cola.forEach { it.run() }; cola.clear()
        assertTrue(p.noSeGuardo.value)
        assertEquals(AjustesDelAparato(sonarSiNoSeCobra = false), p.ajustes.value)
        p.cambiar { it.copy(aspecto = Aspecto.OSCURO) }
        cola.forEach { it.run() }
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

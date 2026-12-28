package com.avoqado.pos.designsystem.components

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hz:1d0a1223:D1: al entrar a contar se ignora el segundo toque del que abrió la cuenta, y ningún otro. */
class ElQueAbrioTest {
    private val boton = Offset(541f, 596f)
    private val cerca = Offset(541f, 583f) // a 13: el «+» de $20
    private val lejos = Offset(541f, 533f) // a 63: el «+» de $50

    private fun abierta(en: Offset? = boton) = ElQueAbrio(48f).apply { solto(en, 1_000); cambioLaPantalla() }

    @Test fun `el segundo toque ahi mismo se ignora y el tercero tambien`() {
        val a = abierta()
        assertTrue(a.esElSegundo(boton, 1_160)); a.solto(boton, 1_220)
        assertTrue(a.esElSegundo(cerca, 1_400))
    }

    @Test fun `pasado el medio segundo cuenta`() = assertFalse(abierta().esElSegundo(boton, 1_500))

    @Test fun `despues de elegir otro lugar el de cerca cuenta (Codex r9 1)`() {
        val a = abierta()
        assertFalse(a.esElSegundo(lejos, 1_224)); a.solto(lejos, 1_260)
        assertFalse(a.esElSegundo(cerca, 1_424))
    }

    @Test fun `dos seguidos en otro lugar son dos`() {
        val a = abierta()
        assertFalse(a.esElSegundo(lejos, 1_200)); a.solto(lejos, 1_230)
        assertFalse(a.esElSegundo(lejos, 1_300))
    }

    @Test fun `entrar con el teclado no ignora nada aunque se acabe de tocar ahi (Codex r8 1 y r9 2)`() {
        val a = ElQueAbrio(48f)
        a.solto(cerca, 1_000); a.tecla(); a.cambioLaPantalla()
        assertFalse(a.esElSegundo(cerca, 1_400))
    }

    @Test fun `teclear ya adentro tambien acaba la espera`() {
        val a = abierta()
        a.tecla()
        assertFalse(a.esElSegundo(boton, 1_300))
    }

    @Test fun `un segundo dedo cerca no cancela al primero (Codex r9 3)`() {
        val a = abierta()
        assertFalse(a.esElSegundo(lejos, 1_300)) // sin soltar
        assertFalse(a.esElSegundo(cerca, 1_350))
    }

    @Test fun `solo el Enter que la abrio espera, y nada mas mientras nadie use otra cosa (Codex r12 3)`() {
        val conEnter = ElQueAbrio(48f).apply { tecla(enter = true); cambioLaPantalla() }
        assertTrue(conEnter.abrioConEnter)
        conEnter.tecla(enter = true)
        assertTrue("sostenerlo sigue siendo el mismo", conEnter.abrioConEnter)
        conEnter.tecla()
        assertFalse("ya se tecleó otra cosa", conEnter.abrioConEnter)
        assertFalse("la abrió un toque", abierta().abrioConEnter)
    }

    @Test fun `sin un toque que la abriera no se ignora nada`() = assertFalse(abierta(en = null).esElSegundo(boton, 1_100))
}

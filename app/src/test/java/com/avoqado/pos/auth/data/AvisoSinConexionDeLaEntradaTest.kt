package com.avoqado.pos.auth.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sin red no es un error (C2, 16-nov): los dos avisos de «sin conexión» de la entrada van en gris (hz:6bfcd3a1:D1). */
class AvisoSinConexionDeLaEntradaTest {
    @Test fun `sin red con contraseña y con Google son avisos de sin conexion`() {
        assertTrue(AuthRepository.esAvisoSinConexion(AuthRepository.SIN_CONEXION_PARA_ENTRAR))
        assertTrue(AuthRepository.esAvisoSinConexion(AuthRepository.SIN_CONEXION_PARA_GOOGLE))
    }

    @Test fun `un fallo de verdad sigue siendo error`() {
        assertFalse(AuthRepository.esAvisoSinConexion(AuthRepository.NO_SE_PUDO_ENTRAR))
        assertFalse(AuthRepository.esAvisoSinConexion("No pudimos confirmar tu cuenta de Google. Vuelve a intentarlo."))
    }
}

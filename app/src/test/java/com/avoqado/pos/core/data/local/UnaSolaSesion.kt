package com.avoqado.pos.core.data.local

import io.mockk.every

/**
 * hz:45c542ef:D4 · Un [SecureStorage] fingido con una sola sesión, la de la pantalla: nadie dejó la suya guardada en la caja. Contesta con lo que
 * la prueba ya finge (`userId`, `selloYAccess`, `accessToken`, `refreshToken`), leído en el momento. Sin esto, uno `relaxed` contesta `""` a
 * «¿cuál es la llave de esa sesión?», que se lee como «sigue aquí».
 */
internal fun SecureStorage.conUnaSolaSesion(): SecureStorage = also { caja ->
    every { caja.sesionesGuardadas } returns emptyList()
    every { caja.firmaSinSesion } returns null
    every { caja.selloDe(any(), any(), any()) } answers { secondArg() }
    every { caja.tieneSesion(any()) } answers { firstArg<String>() == caja.userId }
    every { caja.accessSiSigue(any()) } answers { caja.selloYAccess().let { (sello, access) -> access.takeIf { sello == firstArg<Long>() } } }
    every { caja.sesionDe(any()) } answers { caja.userId?.let { SesionGuardada(it, caja.accessToken, caja.refreshToken) } }
}

package com.avoqado.pos.escritorio

import android.content.Context
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.google.inject.Injector
import java.nio.file.Files
import java.nio.file.Path

/**
 * La app de escritorio de verdad (como Main, antes de la ventana) para una prueba de pantalla: [preparar] la levanta una vez
 * (bitácora + arranque, con su carpeta temporal) y [soltar] deja todo como estaba: vacía [RaizDeEscritorio], el dueño de los
 * ViewModels, y reinstala el contexto que hubiera antes. Va en el `@AfterTest` de la prueba.
 */
internal class BancoDeEscritorio(private val nombre: String) {
    private var datos: Path? = null
    private var instaladaAntes: Pair<Context, Injector>? = null

    fun preparar() {
        if (datos != null) return
        instaladaAntes = runCatching { Escritorio.contexto to Escritorio.inyector }.getOrNull()
        val carpeta = Files.createTempDirectory(nombre)
        datos = carpeta
        Bitacora.iniciar(carpeta)
        Arranque.abrir(carpeta)
    }

    fun soltar() {
        val carpeta = datos ?: return
        datos = null
        RaizDeEscritorio.viewModelStore.clear()
        instaladaAntes?.let { (contexto, inyector) -> Escritorio.instalar(contexto, inyector) }
        carpeta.toFile().deleteRecursively()
    }
}

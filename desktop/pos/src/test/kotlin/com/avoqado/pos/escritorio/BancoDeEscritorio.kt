package com.avoqado.pos.escritorio

import android.content.Context
import com.avoqado.escritorio.Bitacora
import com.avoqado.escritorio.Escritorio
import com.avoqado.pos.core.data.sync.SyncOutbox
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
        // Una prueba que levantó la app sin este banco deja ahí su AppState sin sesión, y ésta abriría en «Iniciar sesión».
        RaizDeEscritorio.viewModelStore.clear()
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
        // La cola vive en su propio scope, no en el de la pantalla: si se queda prendida, al volver la red busca su base en la carpeta
        // que se borra aquí abajo y el error le cae a la prueba que esté corriendo en ese momento.
        Escritorio.inyector.getInstance(SyncOutbox::class.java).stop()
        instaladaAntes?.let { (contexto, inyector) -> Escritorio.instalar(contexto, inyector) }
        carpeta.toFile().deleteRecursively()
    }
}

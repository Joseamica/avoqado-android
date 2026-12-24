package android.view;

import android.content.Context;
import android.util.Log;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import java.awt.EventQueue;
import java.util.function.IntUnaryOperator;

/** Sustituto: la «vista» detrás de LocalView (tarea 4). No hay jerarquía de vistas. Con {@code keepScreenOn}, en Windows la PC no se duerme. */
public class View {
    private final Context context;
    private final boolean enWindows;
    private final IntUnaryOperator sistema;
    private boolean keepScreenOn;

    public View(Context context) {
        // Una lambda y no Kernel32.INSTANCE::…: la biblioteca se carga al usarla, dentro del try.
        this(context, System.getProperty("os.name", "").startsWith("Windows"), estado -> Kernel32.INSTANCE.SetThreadExecutionState(estado));
    }

    /** Para pruebas: si es Windows y quién atiende {@code SetThreadExecutionState}. */
    View(Context context, boolean enWindows, IntUnaryOperator sistema) {
        this.context = context;
        this.enWindows = enWindows;
        this.sistema = sistema;
    }

    public Context getContext() { return context; }
    public boolean isInEditMode() { return false; }
    /** En Android es el ViewParent; en escritorio nunca es un DialogWindowProvider. */
    public Object getParent() { return null; }
    // Medidas de la ventana: sólo las usa AvoqadoDialog para apartar el teclado de Android, que en escritorio no existe.
    public View getRootView() { return this; }
    public int getHeight() { return 0; }
    public void getLocationOnScreen(int[] lugar) { }
    public boolean getKeepScreenOn() { return keepScreenOn; }

    /**
     * En Windows, prendida: ni la PC ni su pantalla se duermen solas (hz:a5bfc2b4:D1). Windows lo lleva por HILO: se pide y se suelta siempre desde
     * el de la ventana. 🔴 Nunca lanza: si no se puede, la PC se duerme como siempre y queda un renglón en el log.
     */
    public void setKeepScreenOn(boolean keepScreenOn) {
        if (this.keepScreenOn == keepScreenOn) return;
        this.keepScreenOn = keepScreenOn;
        if (!enWindows) return;
        int estado = WinBase.ES_CONTINUOUS | (keepScreenOn ? WinBase.ES_SYSTEM_REQUIRED | WinBase.ES_DISPLAY_REQUIRED : 0);
        EventQueue.invokeLater(() -> {
            try {
                if (sistema.applyAsInt(estado) == 0) throw new IllegalStateException("Windows contestó que no");
            } catch (Throwable t) {   // un fallo de JNA es un Error
                Log.w("Pantalla", "No se pudo cambiar si la PC se duerme (keepScreenOn=" + keepScreenOn + "): "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        });
    }
}

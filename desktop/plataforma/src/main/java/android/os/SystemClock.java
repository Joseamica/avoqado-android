package android.os;

/** Sustituto: relojes monótonos de la JVM (como en Android, no cambian si alguien mueve la hora de la computadora). */
public final class SystemClock {
    private SystemClock() {}
    /** Sólo lo cambian las pruebas: con el de verdad, una máquina lenta deja pasar entre dos clics más de lo que la prueba dice. */
    public static java.util.function.LongSupplier reloj = () -> System.nanoTime() / 1_000_000;
    public static long uptimeMillis() { return reloj.getAsLong(); }
    public static long elapsedRealtime() { return System.nanoTime() / 1_000_000; }
}

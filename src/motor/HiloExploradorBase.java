package motor;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Deque;
import java.util.Locale;
import java.util.Set;

/**
 * Plantilla base que encapsula el recorrido DFS local y la coordinacion de robo
 * de trabajo.
 */
public abstract class HiloExploradorBase implements Runnable {

    private static final String OS_NAME = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean ES_LINUX = OS_NAME.contains("linux");
    private static final boolean ES_MAC = OS_NAME.contains("mac") || OS_NAME.contains("darwin");
    private static final boolean ES_WINDOWS = OS_NAME.startsWith("windows");

    private static final Set<Path> RUTAS_VIRTUALES_LINUX = Set.of(
            Path.of("/proc"),
            Path.of("/sys"),
            Path.of("/dev"),
            Path.of("/run"));

    private static final Set<Path> RUTAS_VIRTUALES_MAC = Set.of(
            Path.of("/dev"),
            Path.of("/System/Volumes/Data"),
            Path.of("/.Spotlight-V100"),
            Path.of("/.fseventsd"),
            Path.of("/.DocumentRevisions-V100"),
            Path.of("/.Trashes"),
            Path.of("/private/var/vm"));

    private static final Set<String> CARPETAS_RAIZ_EXCLUIDAS_WINDOWS = Set.of(
            "$recycle.bin",
            "system volume information",
            "$winreagent");

    protected final SupervisorExploracion supervisor;
    private final int indiceCola;
    // El dueno opera en LIFO por adelante y los otros hilos roban en FIFO por atras
    private final Deque<Path> colaLocal;

    public HiloExploradorBase(SupervisorExploracion supervisor) {
        this.supervisor = supervisor;
        this.indiceCola = supervisor.registrarTrabajador();
        this.colaLocal = supervisor.obtenerColaLocal(this.indiceCola);
    }

    /** Procesa cada archivo regular encontrado durante el recorrido. */
    protected void procesarArchivo(Path archivo) {
    }

    /** Determina si un subdirectorio debe apilarse para exploracion. */
    protected boolean debeExplorarDirectorio(Path directorio) {
        return true;
    }

    /** Procesa cada archivo regular junto con sus atributos ya leidos. */
    protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) {
        procesarArchivo(archivo);
    }

    /** Hook opcional para inspeccionar enlaces simbolicos sin seguirlos. */
    protected void procesarEnlaceSimbolico(Path enlace, BasicFileAttributes attrs) {
    }

    /** Hook invocado al completar normalmente el recorrido de un directorio. */
    protected void alFinalizarDirectorio(
            Path directorio, int subdirectoriosApilados, int archivosRegulares, int entradasOmitidas) {
    }

    static boolean esRutaSistemaExcluida(Path ruta, String osNameLower) {
        if (ruta == null || osNameLower == null) {
            return false;
        }
        if (osNameLower.contains("linux")) {
            return RUTAS_VIRTUALES_LINUX.contains(ruta);
        }
        if (osNameLower.contains("mac") || osNameLower.contains("darwin")) {
            return RUTAS_VIRTUALES_MAC.contains(ruta);
        }
        if (osNameLower.startsWith("windows") && ruta.getRoot() != null && ruta.getNameCount() == 1) {
            Path nombre = ruta.getFileName();
            return nombre != null
                    && CARPETAS_RAIZ_EXCLUIDAS_WINDOWS.contains(nombre.toString().toLowerCase(Locale.ROOT));
        }
        return false;
    }

    private boolean esRutaExcluida(Path ruta) {
        if (ruta == null) {
            return false;
        }
        if (ES_LINUX) {
            return RUTAS_VIRTUALES_LINUX.contains(ruta);
        }
        if (ES_MAC) {
            return RUTAS_VIRTUALES_MAC.contains(ruta);
        }
        if (ES_WINDOWS && ruta.getRoot() != null && ruta.getNameCount() == 1) {
            Path nombre = ruta.getFileName();
            return nombre != null
                    && CARPETAS_RAIZ_EXCLUIDAS_WINDOWS.contains(nombre.toString().toLowerCase(Locale.ROOT));
        }
        return false;
    }

    /**
     * Recorre un directorio, ignora enlaces simbolicos y entradas especiales
     * (como junctions de NTFS), guarda subcarpetas y procesa archivos.
     */
    private void procesarDirectorio(Path dir) {
        if (esRutaExcluida(dir)) {
            return;
        }

        boolean avisado = false;
        int subdirectoriosApilados = 0;
        int archivosRegulares = 0;
        int entradasOmitidas = 0;
        boolean completadoNormalmente = false;

        try (DirectoryStream<Path> flujo = Files.newDirectoryStream(dir)) {
            for (Path entrada : flujo) {
                if (supervisor.estaFinalizado()) {
                    return;
                }
                // Una sola syscall sin seguir symlinks; si falla el acceso o desaparece, se
                // omite
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(entrada, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (IOException | SecurityException ignorada) {
                    entradasOmitidas++;
                    continue;
                }

                if (attrs.isSymbolicLink()) {
                    entradasOmitidas++;
                    procesarEnlaceSimbolico(entrada, attrs);
                    continue;
                }

                // isOther() cubre NTFS junctions/reparse points en Windows y archivos
                // especiales en POSIX
                if (attrs.isOther()) {
                    entradasOmitidas++;
                    continue;
                }

                if (attrs.isDirectory()) {
                    if (!esRutaExcluida(entrada) && debeExplorarDirectorio(entrada)) {
                        colaLocal.push(entrada);
                        subdirectoriosApilados++;

                        // Despierta solo con >= 2 carpetas (peekFirst != peekLast evita size() O(N))
                        if (!avisado && supervisor.hayHilosSinTrabajo()
                                && colaLocal.peekFirst() != colaLocal.peekLast()) {
                            supervisor.despertarHilosSinTrabajo();
                            avisado = true;
                        }
                    } else {
                        entradasOmitidas++;
                    }
                } else if (attrs.isRegularFile()) {
                    archivosRegulares++;
                    procesarArchivo(entrada, attrs);
                }
            }
            completadoNormalmente = true;
        } catch (IOException | DirectoryIteratorException | SecurityException excepcion) {
            // Registra la carpeta ante permisos denegados o errores de E/S sin detener el hilo
            supervisor.registrarCarpetaInaccesible();
        }

        if (completadoNormalmente) {
            alFinalizarDirectorio(dir, subdirectoriosApilados, archivosRegulares, entradasOmitidas);
        }

        if (!avisado && supervisor.hayHilosSinTrabajo() && colaLocal.peekFirst() != colaLocal.peekLast()) {
            supervisor.despertarHilosSinTrabajo();
        }
    }

    /**
     * Ejecuta el ciclo del hilo: trabaja en su deque local o roba trabajo cuando se
     * vacia.
     */
    @Override
    public final void run() {
        try {
            while (!supervisor.estaFinalizado()) {
                Path carpeta = colaLocal.pollFirst();
                if (carpeta != null) {
                    procesarDirectorio(carpeta);
                    continue;
                }

                Path carpetaRobada = supervisor.robarCarpeta(indiceCola);
                if (carpetaRobada != null) {
                    procesarDirectorio(carpetaRobada);
                }
            }
        } catch (InterruptedException excepcion) {
            Thread.currentThread().interrupt();
            supervisor.abortar();
        } catch (RuntimeException | Error excepcion) {
            // para evitar que los demas hilos esperen indefinidamente si uno falla
            supervisor.abortar();
            throw excepcion;
        }
    }

}

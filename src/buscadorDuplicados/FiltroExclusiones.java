package buscadorDuplicados;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import motor.ValidadorRuta;

/**
 * Filtro O(1) de exclusiones para podar carpetas de ruido antes de apilarlas y
 * descartar archivos vacios, temporales, metadatos del SO y placeholders en la nube.
 */
public final class FiltroExclusiones {

    private static final boolean ES_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT)
            .startsWith("windows");

    private static final int WIN32_FILE_ATTRIBUTE_OFFLINE = 0x1000;
    private static final int WIN32_FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS = 0x400000;
    private static final int MASCARA_PLACEHOLDER_NUBE = WIN32_FILE_ATTRIBUTE_OFFLINE
            | WIN32_FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS;

    private static final Set<String> NOMBRES_CARPETAS_EXCLUIDAS = Set.of(
            // Dependencias JS/Node
            "node_modules", ".pnpm-store", ".npm", ".yarn", "bower_components",
            // Build y artefactos
            "target", "build", "dist", "out", ".gradle", ".m2", "obj", ".next", ".nuxt", ".turbo",
            // Entornos Python / Go / otros
            "venv", ".venv", "__pycache__", ".pytest_cache", ".mypy_cache", ".tox", "vendor", "pods", ".cargo",
            // Control de versiones e IDEs
            ".git", ".svn", ".hg", ".idea", ".vs", ".eclipse",
            // Caches de un segmento
            ".cache", ".thumbnails");

    private static final Set<String> NOMBRES_ARCHIVOS_METADATOS = Set.of(
            "thumbs.db", "desktop.ini", ".ds_store");

    private static final String[] EXTENSIONES_TEMPORALES = {
            ".tmp", ".part", ".crdownload", ".lock"
    };

    private final long tamanoMinimoBytes;
    private final boolean excluirCarpetasRuido;
    private final Set<Path> rutasAbsolutasExcluidas;

    public FiltroExclusiones(ConfiguracionDuplicados config) {
        this(config.tamanoMinimoBytes(), config.excluirCarpetasRuido(), ValidadorRuta.obtenerUserHomeValido());
    }

    public FiltroExclusiones(long tamanoMinimoBytes, boolean excluirCarpetasRuido, Optional<Path> userHome) {
        this.tamanoMinimoBytes = tamanoMinimoBytes;
        this.excluirCarpetasRuido = excluirCarpetasRuido;
        this.rutasAbsolutasExcluidas = construirRutasAbsolutasExcluidas(userHome);
    }

    private static Set<Path> construirRutasAbsolutasExcluidas(Optional<Path> userHome) {
        if (userHome == null || userHome.isEmpty()) {
            return Set.of();
        }
        Path home = userHome.get().toAbsolutePath().normalize();
        Set<Path> rutas = new HashSet<>();
        rutas.add(home.resolve(Path.of(".local", "share", "Trash")).normalize());
        rutas.add(home.resolve(Path.of("AppData", "Local", "Temp")).normalize());
        rutas.add(home.resolve(Path.of("AppData", "Local", "Microsoft", "Windows", "INetCache")).normalize());
        rutas.add(home.resolve(Path.of("AppData", "Local", "CrashDumps")).normalize());
        rutas.add(home.resolve(Path.of("AppData", "Local", "Packages")).normalize());
        return Set.copyOf(rutas);
    }

    /** Evalua en O(1) si un subdirectorio debe podarse antes de apilarlo. */
    public boolean esCarpetaExcluida(Path dir) {
        if (!excluirCarpetasRuido || dir == null) {
            return false;
        }
        if (!rutasAbsolutasExcluidas.isEmpty() && rutasAbsolutasExcluidas.contains(dir)) {
            return true;
        }
        Path nombre = dir.getFileName();
        return nombre != null && NOMBRES_CARPETAS_EXCLUIDAS.contains(nombre.toString().toLowerCase(Locale.ROOT));
    }

    /** Evalua si un archivo regular debe descartarse antes de agruparlo por tamano. */
    public boolean esArchivoExcluido(Path archivo, BasicFileAttributes attrs) {
        if (archivo == null || attrs == null) {
            return true;
        }
        if (attrs.size() < tamanoMinimoBytes) {
            return true;
        }
        Path nombrePath = archivo.getFileName();
        if (nombrePath == null) {
            return true;
        }
        String nombre = nombrePath.toString().toLowerCase(Locale.ROOT);
        if (NOMBRES_ARCHIVOS_METADATOS.contains(nombre) || nombre.startsWith("~$")) {
            return true;
        }
        for (String extension : EXTENSIONES_TEMPORALES) {
            if (nombre.endsWith(extension)) {
                return true;
            }
        }
        return esPlaceholderNubeWindows(archivo);
    }

    private static boolean esPlaceholderNubeWindows(Path archivo) {
        if (!ES_WINDOWS) {
            return false;
        }
        try {
            Object valor = Files.getAttribute(archivo, "win32:attributes", LinkOption.NOFOLLOW_LINKS);
            if (valor instanceof Integer atributos) {
                return (atributos & MASCARA_PLACEHOLDER_NUBE) != 0;
            }
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException | SecurityException ignorada) {
            // Fallback seguro cuando el sistema de archivos no expone win32:attributes
        }
        return false;
    }
}

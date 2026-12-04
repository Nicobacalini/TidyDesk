package buscadorDuplicados;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import motor.ValidadorRuta;

/**
 * Filtro O(1) de exclusiones para podar carpetas de sistema, contenedores,
 * entornos aislados, gestores de paquetes y archivos ocultos de usuario antes de
 * apilarlas, y descartar archivos vacios, temporales, metadatos del SO y
 * marcadores en la nube.
 */
public final class FiltroExclusiones {

    private static final boolean ES_WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT)
            .startsWith("windows");

    private static final int DOS_FILE_ATTRIBUTE_OFFLINE = 0x1000;
    private static final int DOS_FILE_ATTRIBUTE_RECALL_ON_OPEN = 0x40000;
    private static final int DOS_FILE_ATTRIBUTE_UNPINNED = 0x100000;
    private static final int DOS_FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS = 0x400000;
    private static final int MASCARA_PLACEHOLDER_NUBE = DOS_FILE_ATTRIBUTE_OFFLINE
            | DOS_FILE_ATTRIBUTE_RECALL_ON_OPEN
            | DOS_FILE_ATTRIBUTE_UNPINNED
            | DOS_FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS;

    private static final Set<String> NOMBRES_CARPETAS_EXCLUIDAS = Set.of(
            // Dependencias JS/Node y empaquetadores web
            "node_modules", ".pnpm-store", ".npm", ".yarn", "bower_components",
            ".next", ".nuxt", ".turbo", ".svelte-kit", ".angular", ".parcel-cache",
            ".vite", ".astro", ".expo", ".bun", ".deno",
            // Compilacion, artefactos y gestores JVM/.NET/iOS
            "target", "build", "dist", "out", "obj", ".gradle", ".m2", ".ivy2",
            ".sbt", ".coursier", ".nuget", ".dotnet", "deriveddata", "pods",
            // Entornos y herramientas Python, Go, Rust, C++, PHP, Ruby, Dart
            "venv", ".venv", "__pycache__", ".pytest_cache", ".mypy_cache", ".ruff_cache",
            ".tox", "vendor", ".cargo", ".rustup", ".platformio", ".conda",
            ".pyenv", ".rbenv", ".asdf", ".sdkman", ".nvm", ".fnm", ".volta",
            ".composer", ".pub-cache",
            // Control de versiones e IDEs
            ".git", ".svn", ".hg", ".idea", ".vs", ".vscode", ".eclipse", ".cursor", ".fleet",
            // Caches generales y almacenamiento interno de navegadores/Electron
            ".cache", ".thumbnails", "__macosx",
            "indexeddb", "cachestorage", "code cache", "gpucache", "dawncache", "shadercache");

    private static final Set<Path> RUTAS_SISTEMA_EXCLUIDAS = Set.of(
            Path.of("/mnt"),
            Path.of("/media"),
            Path.of("/timeshift"),
            Path.of("/.snapshots"),
            Path.of("/lost+found"),
            Path.of("/snap"),
            Path.of("/var/lib/docker"),
            Path.of("/var/lib/containers"),
            Path.of("/var/lib/flatpak"),
            Path.of("/var/lib/snapd"),
            Path.of("/System"),
            Path.of("/Library"),
            Path.of("/Volumes"),
            Path.of("/private"),
            Path.of("/Applications"),
            Path.of("/cores"));

    private static final Set<String> CARPETAS_RAIZ_WINDOWS_EXCLUIDAS = Set.of(
            "windows",
            "program files",
            "program files (x86)",
            "programdata",
            "recovery",
            "$winreagent",
            "perflogs");

    private static final String[] SUFIJOS_PAQUETES_EXCLUIDOS = {
            ".app", ".framework", ".photoslibrary"
    };

    private static final List<Path> SUBRUTAS_USER_HOME_EXCLUIDAS = List.of(
            // Linux / XDG / contenedores / entornos aislados
            Path.of("go", "pkg"),
            Path.of("snap"),
            Path.of("miniconda3"),
            Path.of("anaconda3"),
            Path.of("miniforge3"),
            Path.of(".local", "share", "Trash"),
            Path.of(".local", "share", "flatpak"),
            Path.of(".local", "share", "containers"),
            Path.of(".local", "share", "Steam"),
            Path.of(".local", "share", "Docker"),
            Path.of(".local", "share", "JetBrains"),
            Path.of(".local", "share", "lutris"),
            // Windows AppData completo + subrutas criticas si se escanea dentro de AppData
            Path.of("AppData"),
            Path.of("AppData", "Local", "Temp"),
            Path.of("AppData", "Local", "Microsoft", "Windows", "INetCache"),
            Path.of("AppData", "Local", "CrashDumps"),
            Path.of("AppData", "Local", "Packages"),
            // macOS Library completo + subrutas criticas si se escanea dentro de Library
            Path.of("Library"),
            Path.of("Library", "Caches"),
            Path.of("Library", "Application Support"),
            Path.of("Library", "Containers"),
            Path.of("Library", "Group Containers"),
            Path.of("Library", "Developer"),
            Path.of("Library", "Logs"));

    private static final Set<String> NOMBRES_ARCHIVOS_METADATOS = Set.of(
            "thumbs.db", "desktop.ini", ".ds_store");

    private static final String[] PREFIJOS_ARCHIVOS_EXCLUIDOS = {
            "~$", ".~lock.", "._"
    };

    private static final String[] EXTENSIONES_TEMPORALES = {
            ".tmp", ".part", ".partial", ".crdownload", ".opdownload",
            ".aria2", ".!qb", ".lock", ".swp", ".swo"
    };

    private static volatile boolean vistaDosSoportada = true;

    private final long tamanoMinimoBytes;
    private final boolean excluirCarpetasRuido;
    private final Set<Path> raicesUserHome;
    private final Set<Path> rutasAbsolutasExcluidas;

    public FiltroExclusiones(ConfiguracionDuplicados config) {
        this(config.tamanoMinimoBytes(), config.excluirCarpetasRuido(), ValidadorRuta.obtenerUserHomeValido());
    }

    public FiltroExclusiones(long tamanoMinimoBytes, boolean excluirCarpetasRuido, Optional<Path> userHome) {
        this.tamanoMinimoBytes = tamanoMinimoBytes;
        this.excluirCarpetasRuido = excluirCarpetasRuido;
        this.raicesUserHome = construirRaicesUserHome(userHome);
        this.rutasAbsolutasExcluidas = construirRutasAbsolutasExcluidas(this.raicesUserHome);
    }

    private static Set<Path> construirRaicesUserHome(Optional<Path> userHome) {
        if (userHome == null || userHome.isEmpty()) {
            return Set.of();
        }
        Set<Path> raices = new HashSet<>(2);
        Path normalizada = userHome.get().toAbsolutePath().normalize();
        raices.add(normalizada);
        try {
            raices.add(normalizada.toRealPath());
        } catch (IOException | SecurityException ignorada) {
            // Conserva la ruta normalizada cuando user.home es simulado o inaccesible
        }
        return Set.copyOf(raices);
    }

    private static Set<Path> construirRutasAbsolutasExcluidas(Set<Path> raicesHome) {
        Set<Path> rutas = new HashSet<>(RUTAS_SISTEMA_EXCLUIDAS);
        for (Path home : raicesHome) {
            for (Path subruta : SUBRUTAS_USER_HOME_EXCLUIDAS) {
                rutas.add(home.resolve(subruta).normalize());
            }
        }
        return Set.copyOf(rutas);
    }

    /** Evalua en O(1) si un subdirectorio debe podarse antes de apilarlo. */
    public boolean esCarpetaExcluida(Path dir) {
        if (!excluirCarpetasRuido || dir == null) {
            return false;
        }
        if (rutasAbsolutasExcluidas.contains(dir)) {
            return true;
        }
        Path nombre = dir.getFileName();
        if (nombre == null) {
            return false;
        }
        String nombreOriginal = nombre.toString();
        // Poda carpetas ocultas directas en user.home (~/.var, ~/.config, ~/.local, ~/.nvm, etc.)
        if (!raicesUserHome.isEmpty() && nombreOriginal.startsWith(".")) {
            Path padre = dir.getParent();
            if (padre != null && raicesUserHome.contains(padre)) {
                return true;
            }
        }
        String nombreMin = nombreOriginal.toLowerCase(Locale.ROOT);
        if (NOMBRES_CARPETAS_EXCLUIDAS.contains(nombreMin)) {
            return true;
        }
        for (String sufijo : SUFIJOS_PAQUETES_EXCLUIDOS) {
            if (nombreMin.endsWith(sufijo) && nombreMin.length() > sufijo.length()) {
                return true;
            }
        }
        if (ES_WINDOWS && dir.getRoot() != null && dir.getNameCount() == 1) {
            return CARPETAS_RAIZ_WINDOWS_EXCLUIDAS.contains(nombreMin);
        }
        return false;
    }

    /**
     * Evalua usando solo los atributos ya leidos (sin llamadas al sistema
     * adicionales) si un archivo regular debe descartarse antes de agruparlo.
     */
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
        String nombreOriginal = nombrePath.toString();
        for (String prefijo : PREFIJOS_ARCHIVOS_EXCLUIDOS) {
            if (nombreOriginal.startsWith(prefijo)) {
                return true;
            }
        }
        String nombre = nombreOriginal.toLowerCase(Locale.ROOT);
        if (NOMBRES_ARCHIVOS_METADATOS.contains(nombre)) {
            return true;
        }
        for (String extension : EXTENSIONES_TEMPORALES) {
            if (nombre.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    static boolean tieneAtributosPlaceholderNube(int atributosDos) {
        return (atributosDos & MASCARA_PLACEHOLDER_NUBE) != 0;
    }

    /**
     * Verifica en Windows mediante atributos DOS si un candidato con tamano
     * repetido es un marcador sin datos locales (OneDrive Files On-Demand),
     * evitando descargas automaticas al leer su contenido.
     */
    public boolean esPlaceholderNube(Path archivo) {
        if (!ES_WINDOWS || !vistaDosSoportada || archivo == null) {
            return false;
        }
        try {
            Object valor = Files.getAttribute(archivo, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
            if (valor instanceof Integer atributos) {
                return tieneAtributosPlaceholderNube(atributos);
            }
        } catch (UnsupportedOperationException | IllegalArgumentException excepcion) {
            vistaDosSoportada = false;
        } catch (IOException | SecurityException ignorada) {
            // Si el archivo desaparecio o no es accesible se gestionara al abrirlo
        }
        return false;
    }
}

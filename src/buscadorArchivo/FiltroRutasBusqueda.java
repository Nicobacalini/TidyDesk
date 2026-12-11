package buscadorArchivo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import motor.ValidadorRuta;

/**
 * Filtro O(1) de carpetas de ruido para busqueda por nombre: poda dependencias,
 * artefactos de compilacion, control de versiones, herramientas de desarrollo,
 * caches de navegador e instantaneas/contenedores sin ocultar carpetas de
 * configuracion o montajes donde el usuario puede buscar archivos explicitamente
 * (como ~/.config, /mnt, /media o C:\Windows).
 */
public final class FiltroRutasBusqueda {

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
            // Control de versiones e indices de IDEs
            ".git", ".svn", ".hg", ".idea", ".vs", ".vscode", ".eclipse", ".cursor", ".fleet",
            // Caches volatiles y almacenamiento interno de navegadores/Electron
            ".cache", ".thumbnails", "__macosx",
            "indexeddb", "cachestorage", "code cache", "gpucache", "dawncache", "shadercache");

    private static final Set<Path> RUTAS_SISTEMA_EXCLUIDAS = Set.of(
            Path.of("/timeshift"),
            Path.of("/.snapshots"),
            Path.of("/lost+found"),
            Path.of("/var/lib/docker"),
            Path.of("/var/lib/containers"),
            Path.of("/var/lib/flatpak"),
            Path.of("/var/lib/snapd"));

    private static final List<Path> SUBRUTAS_USER_HOME_EXCLUIDAS = List.of(
            Path.of("go", "pkg"),
            Path.of("miniconda3"),
            Path.of("anaconda3"),
            Path.of("miniforge3"),
            Path.of(".Trash"),
            Path.of(".local", "share", "Trash"),
            Path.of(".local", "share", "flatpak"),
            Path.of(".local", "share", "containers"),
            Path.of(".local", "share", "Steam"),
            Path.of(".local", "share", "Docker"),
            Path.of("AppData", "Local", "Temp"),
            Path.of("AppData", "Local", "Microsoft", "Windows", "INetCache"),
            Path.of("AppData", "Local", "CrashDumps"),
            Path.of("Library", "Caches"));

    private static final FiltroRutasBusqueda SIN_EXCLUSIONES = new FiltroRutasBusqueda(false, Optional.empty());

    private final boolean excluirCarpetasRuido;
    private final Set<Path> rutasAbsolutasExcluidas;

    public FiltroRutasBusqueda(boolean excluirCarpetasRuido) {
        this(excluirCarpetasRuido, excluirCarpetasRuido ? ValidadorRuta.obtenerUserHomeValido() : Optional.empty());
    }

    public FiltroRutasBusqueda(boolean excluirCarpetasRuido, Optional<Path> userHome) {
        this.excluirCarpetasRuido = excluirCarpetasRuido;
        this.rutasAbsolutasExcluidas = excluirCarpetasRuido
                ? construirRutasAbsolutasExcluidas(userHome)
                : Set.of();
    }

    public static FiltroRutasBusqueda sinExclusiones() {
        return SIN_EXCLUSIONES;
    }

    private static Set<Path> construirRutasAbsolutasExcluidas(Optional<Path> userHome) {
        Set<Path> rutas = new HashSet<>(RUTAS_SISTEMA_EXCLUIDAS);
        if (userHome != null && userHome.isPresent()) {
            Set<Path> raicesHome = new HashSet<>(2);
            Path normalizada = userHome.get().toAbsolutePath().normalize();
            raicesHome.add(normalizada);
            try {
                raicesHome.add(normalizada.toRealPath());
            } catch (IOException | SecurityException ignorada) {
                // Conserva la ruta normalizada
            }
            for (Path home : raicesHome) {
                for (Path subruta : SUBRUTAS_USER_HOME_EXCLUIDAS) {
                    rutas.add(home.resolve(subruta).normalize());
                }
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
        return nombre != null && NOMBRES_CARPETAS_EXCLUIDAS.contains(nombre.toString().toLowerCase(Locale.ROOT));
    }
}

package buscadorDuplicados;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import soporte.Pruebas;

/** Pruebas unitarias de FiltroExclusiones. */
public final class FiltroExclusionesTest {

    private FiltroExclusionesTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: FiltroExclusionesTest");

        Pruebas.caso("excluye carpetas de ruido sin distinguir mayusculas", () -> {
            Path fakeHome = Files.createTempDirectory("tidydesk-filtro-home-");
            try {
                FiltroExclusiones filtro = new FiltroExclusiones(1L, true, Optional.of(fakeHome));
                Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("NODE_MODULES")),
                        "Debe excluir NODE_MODULES");
                Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("proyecto/.Git")),
                        "Debe excluir .Git");
                Pruebas.afirmar(!filtro.esCarpetaExcluida(fakeHome.resolve("Documentos")),
                        "No debe excluir carpetas normales del usuario");
            } finally {
                Pruebas.borrarRecursivo(fakeHome);
            }
        });

        Pruebas.caso("excluye subrutas multi-segmento sobre user.home sin afectar carpetas homonimas", () -> {
            Path fakeHome = Files.createTempDirectory("tidydesk-filtro-multi-");
            try {
                FiltroExclusiones filtro = new FiltroExclusiones(1L, true, Optional.of(fakeHome));

                Path trash = fakeHome.resolve(Path.of(".local", "share", "Trash")).toAbsolutePath().normalize();
                Path winTemp = fakeHome.resolve(Path.of("AppData", "Local", "Temp")).toAbsolutePath().normalize();
                Path proyectoTemp = fakeHome.resolve(Path.of("proyecto", "Temp")).toAbsolutePath().normalize();
                Path proyectoPackages = fakeHome.resolve(Path.of("proyecto", "Packages")).toAbsolutePath().normalize();

                Pruebas.afirmar(filtro.esCarpetaExcluida(trash), "Debe excluir .local/share/Trash en user.home");
                Pruebas.afirmar(filtro.esCarpetaExcluida(winTemp), "Debe excluir AppData/Local/Temp en user.home");
                Pruebas.afirmar(!filtro.esCarpetaExcluida(proyectoTemp),
                        "No debe excluir una carpeta proyecto/Temp");
                Pruebas.afirmar(!filtro.esCarpetaExcluida(proyectoPackages),
                        "No debe excluir una carpeta proyecto/Packages");
            } finally {
                Pruebas.borrarRecursivo(fakeHome);
            }
        });

        Pruebas.caso("respeta excluirCarpetasRuido=false", () -> {
            Path fakeHome = Files.createTempDirectory("tidydesk-filtro-off-");
            try {
                FiltroExclusiones filtro = new FiltroExclusiones(1L, false, Optional.of(fakeHome));
                Pruebas.afirmar(!filtro.esCarpetaExcluida(fakeHome.resolve("node_modules")),
                        "No debe excluir node_modules cuando excluirCarpetasRuido es false");
                Pruebas.afirmar(!filtro.esCarpetaExcluida(fakeHome.resolve(Path.of(".local", "share", "Trash"))),
                        "No debe excluir Trash cuando excluirCarpetasRuido es false");
            } finally {
                Pruebas.borrarRecursivo(fakeHome);
            }
        });

        Pruebas.caso("descarta archivos de 0 bytes, metadatos del SO y temporales", () -> {
            Path temp = Files.createTempDirectory("tidydesk-filtro-archivos-");
            try {
                FiltroExclusiones filtro = new FiltroExclusiones(1L, true, Optional.of(temp));

                Path vacio = Files.write(temp.resolve("vacio.txt"), new byte[0]);
                Path thumbs = Files.writeString(temp.resolve("Thumbs.db"), "x");
                Path dsStore = Files.writeString(temp.resolve(".DS_Store"), "x");
                Path officeLock = Files.writeString(temp.resolve("~$informe.docx"), "x");
                Path descarga = Files.writeString(temp.resolve("video.crdownload"), "x");
                Path valido = Files.writeString(temp.resolve("foto.jpg"), "contenido");

                Pruebas.afirmar(filtro.esArchivoExcluido(vacio, leerAttrs(vacio)), "Debe descartar 0 bytes");
                Pruebas.afirmar(filtro.esArchivoExcluido(thumbs, leerAttrs(thumbs)), "Debe descartar Thumbs.db");
                Pruebas.afirmar(filtro.esArchivoExcluido(dsStore, leerAttrs(dsStore)), "Debe descartar .DS_Store");
                Pruebas.afirmar(filtro.esArchivoExcluido(officeLock, leerAttrs(officeLock)),
                        "Debe descartar archivos temporales ~$");
                Pruebas.afirmar(filtro.esArchivoExcluido(descarga, leerAttrs(descarga)),
                        "Debe descartar .crdownload");
                Pruebas.afirmar(!filtro.esArchivoExcluido(valido, leerAttrs(valido)),
                        "No debe descartar archivos normales con contenido");

                Path libreOfficeLock = Files.writeString(temp.resolve(".~lock.planilla.xlsx#"), "x");
                Path appleDouble = Files.writeString(temp.resolve("._foto.jpg"), "x");
                Path vimSwap = Files.writeString(temp.resolve("codigo.java.swp"), "x");
                Path descargaParcial = Files.writeString(temp.resolve("iso.opdownload"), "x");
                Pruebas.afirmar(filtro.esArchivoExcluido(libreOfficeLock, leerAttrs(libreOfficeLock)),
                        "Debe descartar locks de LibreOffice");
                Pruebas.afirmar(filtro.esArchivoExcluido(appleDouble, leerAttrs(appleDouble)),
                        "Debe descartar recursos AppleDouble ._*");
                Pruebas.afirmar(filtro.esArchivoExcluido(vimSwap, leerAttrs(vimSwap)),
                        "Debe descartar swaps de Vim .swp");
                Pruebas.afirmar(filtro.esArchivoExcluido(descargaParcial, leerAttrs(descargaParcial)),
                        "Debe descartar descargas incompletas .opdownload");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("poda dotfiles directos de user.home, go/pkg, AppData completo, bundles y caches de navegador",
                () -> {
                    Path fakeHome = Files.createTempDirectory("tidydesk-filtro-xplat-").toAbsolutePath().normalize();
                    try {
                        FiltroExclusiones filtro = new FiltroExclusiones(1L, true, Optional.of(fakeHome));

                        // Dotfiles directos de user.home (.var, .config, .local, .platformio, .nvm, etc.)
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(".var")),
                                "Debe podar ~/.var (Flatpak)");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(".config")),
                                "Debe podar ~/.config");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(".local")),
                                "Debe podar ~/.local");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(".platformio")),
                                "Debe podar ~/.platformio");

                        // Rutas sin punto bajo user.home
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(Path.of("go", "pkg"))),
                                "Debe podar ~/go/pkg");
                        Pruebas.afirmar(!filtro.esCarpetaExcluida(fakeHome.resolve(Path.of("go", "src"))),
                                "No debe podar ~/go/src");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("AppData")),
                                "Debe podar ~/AppData completo");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("Library")),
                                "Debe podar ~/Library en macOS");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("snap")),
                                "Debe podar ~/snap");

                        // Subrutas protegidas incluso si se explora dentro de ~/.local
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(Path.of(".local", "share", "flatpak"))),
                                "Debe podar ~/.local/share/flatpak");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(Path.of(".local", "share", "containers"))),
                                "Debe podar ~/.local/share/containers");

                        // Bundles y caches internos de Chromium/Electron en cualquier ruta
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(Path.of("Descargas", "MiApp.app"))),
                                "Debe podar paquetes .app");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(Path.of("portable", "IndexedDB"))),
                                "Debe podar carpetas IndexedDB");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(Path.of("portable", "GPUCache"))),
                                "Debe podar carpetas GPUCache");

                        // Rutas de raiz del sistema cuando se escanea el disco completo
                        Pruebas.afirmar(filtro.esCarpetaExcluida(Path.of("/timeshift")),
                                "Debe podar /timeshift");
                        Pruebas.afirmar(filtro.esCarpetaExcluida(Path.of("/var/lib/docker")),
                                "Debe podar /var/lib/docker");
                    } finally {
                        Pruebas.borrarRecursivo(fakeHome);
                    }
                });

        Pruebas.caso("detecta bits DOS de placeholders en la nube de Windows sin falsos positivos", () -> {
            Pruebas.afirmar(FiltroExclusiones.tieneAtributosPlaceholderNube(0x1000),
                    "Debe detectar FILE_ATTRIBUTE_OFFLINE (0x1000)");
            Pruebas.afirmar(FiltroExclusiones.tieneAtributosPlaceholderNube(0x40000),
                    "Debe detectar FILE_ATTRIBUTE_RECALL_ON_OPEN (0x40000)");
            Pruebas.afirmar(FiltroExclusiones.tieneAtributosPlaceholderNube(0x100000),
                    "Debe detectar FILE_ATTRIBUTE_UNPINNED (0x100000)");
            Pruebas.afirmar(FiltroExclusiones.tieneAtributosPlaceholderNube(0x400000),
                    "Debe detectar FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS (0x400000)");
            Pruebas.afirmar(!FiltroExclusiones.tieneAtributosPlaceholderNube(0x20),
                    "No debe marcar un archivo local normal FILE_ATTRIBUTE_ARCHIVE (0x20)");
        });
    }

    private static BasicFileAttributes leerAttrs(Path ruta) throws Exception {
        return Files.readAttributes(ruta, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }
}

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
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });
    }

    private static BasicFileAttributes leerAttrs(Path ruta) throws Exception {
        return Files.readAttributes(ruta, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }
}

package buscadorArchivo;

import java.nio.file.Path;
import java.util.Optional;
import soporte.Pruebas;

/** Pruebas unitarias de reglas de poda en FiltroRutasBusqueda. */
public final class FiltroRutasBusquedaTest {

    private FiltroRutasBusquedaTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: FiltroRutasBusquedaTest");

        Pruebas.caso("excluye carpetas de ruido sin distinguir mayusculas y preserva carpetas de configuracion", () -> {
            Path fakeHome = Path.of("/tmp/fake-home-busqueda").toAbsolutePath().normalize();
            FiltroRutasBusqueda filtro = new FiltroRutasBusqueda(true, Optional.of(fakeHome));

            Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("proyecto/node_modules")),
                    "node_modules debe excluirse");
            Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("proyecto/BUILD")),
                    "BUILD debe excluirse sin distinguir mayusculas");
            Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("proyecto/.git")),
                    ".git debe excluirse");
            Pruebas.afirmar(!filtro.esCarpetaExcluida(fakeHome.resolve(".config")),
                    "~/.config debe permanecer accesible en busqueda por nombre");
            Pruebas.afirmar(!filtro.esCarpetaExcluida(fakeHome.resolve("src")),
                    "src no debe excluirse");
        });

        Pruebas.caso("excluye subrutas multi-segmento de user.home y rutas de sistema sin afectar homonimas", () -> {
            Path fakeHome = Path.of("/tmp/fake-home-busqueda").toAbsolutePath().normalize();
            FiltroRutasBusqueda filtro = new FiltroRutasBusqueda(true, Optional.of(fakeHome));

            Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("go/pkg")),
                    "~/go/pkg debe excluirse");
            Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve(".local/share/Trash")),
                    "~/.local/share/Trash debe excluirse");
            Pruebas.afirmar(filtro.esCarpetaExcluida(fakeHome.resolve("Library/Caches")),
                    "~/Library/Caches debe excluirse");
            Pruebas.afirmar(!filtro.esCarpetaExcluida(fakeHome.resolve("proyecto/pkg")),
                    "pkg fuera de ~/go/pkg no debe excluirse");
            Pruebas.afirmar(filtro.esCarpetaExcluida(Path.of("/timeshift")),
                    "/timeshift debe excluirse");
            Pruebas.afirmar(filtro.esCarpetaExcluida(Path.of("/var/lib/docker")),
                    "/var/lib/docker debe excluirse");
        });

        Pruebas.caso("sinExclusiones y excluirCarpetasRuido=false nunca podan carpetas", () -> {
            Path fakeHome = Path.of("/tmp/fake-home-busqueda").toAbsolutePath().normalize();
            FiltroRutasBusqueda desactivado = new FiltroRutasBusqueda(false, Optional.of(fakeHome));
            FiltroRutasBusqueda singleton = FiltroRutasBusqueda.sinExclusiones();

            Pruebas.afirmar(!desactivado.esCarpetaExcluida(fakeHome.resolve("proyecto/node_modules")),
                    "Con excluirCarpetasRuido=false no debe excluir node_modules");
            Pruebas.afirmar(!desactivado.esCarpetaExcluida(fakeHome.resolve("go/pkg")),
                    "Con excluirCarpetasRuido=false no debe excluir ~/go/pkg");
            Pruebas.afirmar(!singleton.esCarpetaExcluida(Path.of("/timeshift")),
                    "sinExclusiones() no debe excluir /timeshift");
            Pruebas.afirmar(!singleton.esCarpetaExcluida(null),
                    "Debe tolerar null sin lanzar excepcion");
        });
    }
}

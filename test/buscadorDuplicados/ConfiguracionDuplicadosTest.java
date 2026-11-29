package buscadorDuplicados;

import java.nio.file.Files;
import java.nio.file.Path;
import soporte.Pruebas;

/** Pruebas unitarias de ConfiguracionDuplicados. */
public final class ConfiguracionDuplicadosTest {

    private ConfiguracionDuplicadosTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: ConfiguracionDuplicadosTest");

        Pruebas.caso("construye configuracion valida con valores por defecto", () -> {
            Path temp = Files.createTempDirectory("tidydesk-config-");
            try {
                ConfiguracionDuplicados config = ConfiguracionDuplicados.paraRuta(temp.toString(), true);
                Pruebas.afirmarIgual(temp.toAbsolutePath().normalize(), config.rutaInicial(),
                        "Debe normalizar la ruta inicial");
                Pruebas.afirmarIgual(1L, config.tamanoMinimoBytes(), "Tamano minimo por defecto debe ser 1 byte");
                Pruebas.afirmar(config.excluirCarpetasRuido(), "Debe respetar excluirCarpetasRuido");
                Pruebas.afirmar(config.hilosLecturaIo() >= 1 && config.hilosLecturaIo() <= 4,
                        "Hilos de lectura I/O por defecto deben estar entre 1 y 4");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("rechaza parametros invalidos en constructor compacto", () -> {
            Path temp = Files.createTempDirectory("tidydesk-config-inv-");
            try {
                Pruebas.afirmarLanza(IllegalArgumentException.class,
                        () -> new ConfiguracionDuplicados(null, 1L, true, 2),
                        "Debe rechazar rutaInicial nula");
                Pruebas.afirmarLanza(IllegalArgumentException.class,
                        () -> new ConfiguracionDuplicados(temp, 0L, true, 2),
                        "Debe rechazar tamanoMinimoBytes < 1");
                Pruebas.afirmarLanza(IllegalArgumentException.class,
                        () -> new ConfiguracionDuplicados(temp, 1L, true, 0),
                        "Debe rechazar hilosLecturaIo < 1");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("porDefecto falla si user.home no es valido", () -> {
            Path temp = Files.createTempDirectory("tidydesk-config-home-");
            String homeOriginal = System.getProperty("user.home");
            try {
                System.setProperty("user.home", temp.resolve("inexistente").toString());
                Pruebas.afirmarLanza(IllegalArgumentException.class,
                        ConfiguracionDuplicados::porDefecto,
                        "Debe exigir ruta explicita cuando user.home no es valido");
            } finally {
                if (homeOriginal != null) {
                    System.setProperty("user.home", homeOriginal);
                } else {
                    System.clearProperty("user.home");
                }
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

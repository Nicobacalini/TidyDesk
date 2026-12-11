package buscadorDuplicados;

import java.nio.file.Path;
import motor.ValidadorRuta;

/** Configuracion inmutable para una corrida del buscador de archivos duplicados. */
public record ConfiguracionDuplicados(
        Path rutaInicial,
        long tamanoMinimoBytes,
        boolean excluirCarpetasRuido,
        int hilosLecturaIo) {

    public static final long TAMANO_MINIMO_POR_DEFECTO = 1L;
    public static final int MAX_HILOS_LECTURA_IO_POR_DEFECTO = 4;

    public ConfiguracionDuplicados {
        if (rutaInicial == null) {
            throw new IllegalArgumentException("La ruta inicial no puede ser nula.");
        }
        rutaInicial = rutaInicial.toAbsolutePath().normalize();
        if (tamanoMinimoBytes < 1L) {
            throw new IllegalArgumentException(
                    "El tamano minimo debe ser al menos 1 byte: " + tamanoMinimoBytes);
        }
        if (hilosLecturaIo < 1) {
            throw new IllegalArgumentException(
                    "La cantidad de hilos de lectura I/O debe ser al menos 1: " + hilosLecturaIo);
        }
    }

    public static int hilosLecturaIoPorDefecto() {
        return Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), MAX_HILOS_LECTURA_IO_POR_DEFECTO));
    }

    /** Crea una configuracion por defecto sobre user.home; exige ruta explicita si no es valido. */
    public static ConfiguracionDuplicados porDefecto() {
        Path home = ValidadorRuta.obtenerUserHomeValido()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No se pudo determinar un directorio user.home valido; indique una ruta explicita."));
        return new ConfiguracionDuplicados(home, TAMANO_MINIMO_POR_DEFECTO, true, hilosLecturaIoPorDefecto());
    }

    /** Crea una configuracion validando una ruta explicita en texto. */
    public static ConfiguracionDuplicados paraRuta(String ruta, boolean excluirCarpetasRuido) {
        Path validada = ValidadorRuta.validarCarpeta(ruta);
        return new ConfiguracionDuplicados(
                validada, TAMANO_MINIMO_POR_DEFECTO, excluirCarpetasRuido, hilosLecturaIoPorDefecto());
    }
}

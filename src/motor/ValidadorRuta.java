package motor;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Optional;

/** Valida que una ruta sirva como punto de partida de una exploracion. */
public final class ValidadorRuta {

    private ValidadorRuta() {
    }

    private static String normalizarEntradaRuta(String ruta) {
        String limpia = ruta.trim();
        if (limpia.length() >= 2 && limpia.startsWith("\"") && limpia.endsWith("\"")) {
            limpia = limpia.substring(1, limpia.length() - 1).trim();
        }
        if (limpia.equals("~") || limpia.startsWith("~/") || limpia.startsWith("~\\")) {
            String userHome = System.getProperty("user.home");
            if (userHome == null || userHome.isBlank()) {
                throw new IllegalArgumentException(
                        "No se pudo expandir '~' porque la propiedad user.home no esta definida.");
            }
            if (limpia.length() == 1) {
                limpia = userHome;
            } else {
                String resto = limpia.substring(2);
                limpia = userHome + File.separator + resto;
            }
        }
        // En Windows, una letra de unidad sin separador (ej. "C:") es relativa al CWD
        // de esa unidad
        if (File.separatorChar == '\\'
                && limpia.length() == 2
                && Character.isLetter(limpia.charAt(0))
                && limpia.charAt(1) == ':') {
            limpia = limpia + '\\';
        }
        return limpia;
    }

    /**
     * Devuelve {@code user.home} validado y listable, o vacio si no esta definido o
     * no es accesible. Nunca cae en la raiz del disco.
     */
    public static Optional<Path> obtenerUserHomeValido() {
        String userHome = System.getProperty("user.home");
        if (userHome == null || userHome.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(validarCarpeta(userHome));
        } catch (IllegalArgumentException ignorada) {
            return Optional.empty();
        }
    }

    /**
     * Verifica que la ruta sea un directorio existente y listable; lanza
     * IllegalArgumentException si no lo es.
     */
    public static Path validarCarpeta(String ruta) {
        if (ruta == null || ruta.isBlank()) {
            throw new IllegalArgumentException("La ruta inicial no puede ser nula ni estar vacia.");
        }
        String rutaNormalizada = normalizarEntradaRuta(ruta);
        if (rutaNormalizada.isBlank()) {
            throw new IllegalArgumentException("La ruta inicial no puede ser nula ni estar vacia.");
        }
        try {
            Path carpeta = Path.of(rutaNormalizada).toAbsolutePath().normalize();

            if (!Files.isDirectory(carpeta)) {
                throw new IllegalArgumentException(
                        "La ruta inicial no es valida o no tienes permisos de lectura: " + carpeta);
            }

            try (DirectoryStream<Path> flujo = Files.newDirectoryStream(carpeta)) {
                // Verifica acceso real de listado sin depender del bit POSIX +x
                flujo.iterator().hasNext();
            } catch (IOException | DirectoryIteratorException | SecurityException excepcion) {
                throw new IllegalArgumentException(
                        "La ruta inicial no es valida o no tienes permisos de lectura: " + carpeta);
            }
            return carpeta;
        } catch (InvalidPathException excepcion) {
            throw new IllegalArgumentException("La ruta ingresada no tiene un formato valido: " + ruta);
        }
    }
}

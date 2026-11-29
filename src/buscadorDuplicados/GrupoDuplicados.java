package buscadorDuplicados;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/** Grupo confirmado de archivos duplicados con el mismo tamano y hash SHA-256. */
public record GrupoDuplicados(
        long tamanoBytes,
        String hashSha256Hex,
        List<Path> rutas) {

    public GrupoDuplicados {
        if (tamanoBytes < 1L) {
            throw new IllegalArgumentException("El tamano del grupo debe ser mayor a 0: " + tamanoBytes);
        }
        if (hashSha256Hex == null || hashSha256Hex.isBlank()) {
            throw new IllegalArgumentException("El hash SHA-256 no puede ser nulo ni vacio.");
        }
        if (rutas == null || rutas.size() < 2) {
            throw new IllegalArgumentException("Un grupo de duplicados debe contener al menos 2 rutas.");
        }
        rutas = rutas.stream()
                .sorted(Comparator.comparing(Path::toString))
                .toList();
    }

    /** Espacio recuperable conservando una sola copia del archivo. */
    public long espacioRecuperableBytes() {
        return (rutas.size() - 1L) * tamanoBytes;
    }
}

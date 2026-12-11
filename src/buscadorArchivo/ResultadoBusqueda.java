package buscadorArchivo;

import java.util.Collection;
import java.util.List;

/** Resultado inmutable de la busqueda. */
public record ResultadoBusqueda(
                Collection<String> rutasEncontradas,
                long duracionMs,
                boolean abortado,
                int carpetasInaccesibles) {

    public ResultadoBusqueda {
        rutasEncontradas = rutasEncontradas == null ? List.of() : List.copyOf(rutasEncontradas);
    }
}

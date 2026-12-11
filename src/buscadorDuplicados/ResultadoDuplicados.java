package buscadorDuplicados;

import java.util.List;

/** Resultado consolidado de una corrida del buscador de archivos duplicados. */
public record ResultadoDuplicados(
        List<GrupoDuplicados> grupos,
        long archivosEscaneados,
        long candidatosPorTamano,
        long candidatosEtapa2,
        long candidatosEtapa3,
        long archivosOmitidos,
        int carpetasInaccesibles,
        long bytesRecuperablesTotales,
        long duracionMs,
        boolean abortado) {

    public ResultadoDuplicados {
        grupos = grupos == null ? List.of() : List.copyOf(grupos);
    }
}

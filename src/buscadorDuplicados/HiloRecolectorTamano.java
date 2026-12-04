package buscadorDuplicados;

import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import motor.HiloExploradorBase;
import motor.SupervisorExploracion;

/**
 * Trabajador que agrupa archivos por tamano exacto en estado local al hilo
 * (sin contencion de bloqueos) para fusionarlos al finalizar la exploracion.
 */
public final class HiloRecolectorTamano extends HiloExploradorBase {

    /** Entrada minima recolectada durante la exploracion sin abrir el archivo. */
    public record CandidatoArchivo(Path ruta, long tamano, Object fileKey) {
    }

    private final FiltroExclusiones filtro;
    private final Map<Long, List<CandidatoArchivo>> candidatosPorTamano = new HashMap<>();
    private long archivosEvaluados = 0L;
    private long archivosDescartados = 0L;

    public HiloRecolectorTamano(SupervisorExploracion supervisor, FiltroExclusiones filtro) {
        super(supervisor);
        this.filtro = Objects.requireNonNull(filtro, "El filtro de exclusiones no puede ser nulo.");
    }

    @Override
    protected boolean debeExplorarDirectorio(Path directorio) {
        return !filtro.esCarpetaExcluida(directorio);
    }

    @Override
    protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) {
        archivosEvaluados++;
        if (filtro.esArchivoExcluido(archivo, attrs)) {
            archivosDescartados++;
            return;
        }
        long tamano = attrs.size();
        candidatosPorTamano
                .computeIfAbsent(tamano, clave -> new ArrayList<>())
                .add(new CandidatoArchivo(archivo, tamano, attrs.fileKey()));
    }

    public Map<Long, List<CandidatoArchivo>> getCandidatosPorTamano() {
        return candidatosPorTamano;
    }

    public long getArchivosEvaluados() {
        return archivosEvaluados;
    }

    public long getArchivosDescartados() {
        return archivosDescartados;
    }

    /**
     * Fusiona los mapas locales al finalizar los hilos, deduplica enlaces duros
     * POSIX por identidad de archivo y conserva solo tamanos con al menos 2 rutas.
     */
    public static Map<Long, List<Path>> fusionarCandidatos(List<HiloRecolectorTamano> trabajadores) {
        return fusionarCandidatos(trabajadores, null);
    }

    /**
     * Fusiona los mapas locales al finalizar los hilos, deduplica enlaces duros
     * POSIX y, solo en los grupos con tamano repetido, descarta marcadores en la
     * nube de Windows para evitar llamadas al sistema en archivos unicos.
     */
    public static Map<Long, List<Path>> fusionarCandidatos(
            List<HiloRecolectorTamano> trabajadores, FiltroExclusiones filtro) {
        Map<Long, List<Path>> agrupados = new HashMap<>();
        Set<Object> fileKeysVistas = new HashSet<>();

        for (HiloRecolectorTamano trabajador : trabajadores) {
            for (Map.Entry<Long, List<CandidatoArchivo>> entrada : trabajador.getCandidatosPorTamano().entrySet()) {
                Long tamano = entrada.getKey();
                for (CandidatoArchivo candidato : entrada.getValue()) {
                    Object fileKey = candidato.fileKey();
                    if (fileKey != null && !fileKeysVistas.add(fileKey)) {
                        continue;
                    }
                    agrupados.computeIfAbsent(tamano, clave -> new ArrayList<>()).add(candidato.ruta());
                }
            }
        }

        agrupados.entrySet().removeIf(entrada -> {
            List<Path> rutas = entrada.getValue();
            if (rutas.size() < 2) {
                return true;
            }
            if (filtro != null) {
                rutas.removeIf(filtro::esPlaceholderNube);
            }
            return rutas.size() < 2;
        });
        return agrupados;
    }
}

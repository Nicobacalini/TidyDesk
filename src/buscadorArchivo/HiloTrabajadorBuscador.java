package buscadorArchivo;

import java.nio.file.Path;
import java.util.Objects;
import motor.HiloExploradorBase;
import motor.SupervisorExploracion;

/**
 * Trabajador concreto que compara cada archivo regular contra el nombre
 * buscado y opcionalmente poda carpetas de ruido antes de apilarlas.
 */
public class HiloTrabajadorBuscador extends HiloExploradorBase {

    private final TableroBusqueda tablero;
    private final String nombreObjetivo;
    private final FiltroRutasBusqueda filtro;

    public HiloTrabajadorBuscador(SupervisorExploracion supervisor, TableroBusqueda tablero) {
        this(supervisor, tablero, FiltroRutasBusqueda.sinExclusiones());
    }

    public HiloTrabajadorBuscador(
            SupervisorExploracion supervisor, TableroBusqueda tablero, FiltroRutasBusqueda filtro) {
        super(supervisor);
        this.tablero = Objects.requireNonNull(tablero, "El tablero de busqueda no puede ser nulo.");
        this.nombreObjetivo = tablero.getNombreObjetivo();
        this.filtro = Objects.requireNonNull(filtro, "El filtro de rutas no puede ser nulo.");
    }

    @Override
    protected boolean debeExplorarDirectorio(Path directorio) {
        return !filtro.esCarpetaExcluida(directorio);
    }

    /**
     * Compara el nombre del archivo sin distinguir mayusculas y registra
     * coincidencias.
     */
    @Override
    protected void procesarArchivo(Path archivo) {
        Path nombreArchivo = archivo.getFileName();
        if (nombreArchivo != null && nombreArchivo.toString().equalsIgnoreCase(nombreObjetivo)) {
            tablero.registrarHallazgo(archivo);
        }
    }
}

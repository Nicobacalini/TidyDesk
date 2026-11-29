package buscadorArchivo;

import java.nio.file.Path;
import motor.SupervisorExploracion;
import motor.ValidadorRuta;

/**
 * Fachada que coordina la ejecucion multihilo de una busqueda local de
 * archivos.
 */
public class BuscadorLocal {

    /**
     * Valida la ruta inicial, lanza los hilos sin excluir carpetas de ruido y
     * devuelve el resultado de la busqueda.
     */
    public ResultadoBusqueda ejecutar(String archivoBuscado, String rutaInicialStr) {
        return ejecutar(archivoBuscado, rutaInicialStr, false);
    }

    /**
     * Valida la ruta inicial, lanza los hilos mediante
     * {@link SupervisorExploracion#ejecutarConTrabajadores} y devuelve el resultado.
     */
    public ResultadoBusqueda ejecutar(
            String archivoBuscado, String rutaInicialStr, boolean excluirCarpetasRuido) {
        TableroBusqueda tablero = new TableroBusqueda(archivoBuscado);
        Path rutaInicial = ValidadorRuta.validarCarpeta(rutaInicialStr);
        FiltroRutasBusqueda filtro = new FiltroRutasBusqueda(excluirCarpetasRuido);

        int numHilos = Math.max(1, Runtime.getRuntime().availableProcessors());
        SupervisorExploracion supervisor = new SupervisorExploracion(numHilos);

        long tiempoInicio = System.currentTimeMillis();
        supervisor.ejecutarConTrabajadores(
                rutaInicial, idx -> new HiloTrabajadorBuscador(supervisor, tablero, filtro));
        long tiempoFin = System.currentTimeMillis();

        return new ResultadoBusqueda(
                tablero.getRutasEncontradas(),
                tiempoFin - tiempoInicio,
                supervisor.huboAborto(),
                supervisor.getCarpetasInaccesibles());
    }
}

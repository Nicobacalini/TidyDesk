package buscadorDuplicados;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import motor.SupervisorExploracion;
import motor.ValidadorRuta;

/**
 * Fachada que detecta archivos duplicados mediante filtrado progresivo por
 * tamano e identidad de archivo, hash parcial de extremos y hash completo
 * SHA-256 por lectura secuencial.
 */
public final class BuscadorDuplicados {

    private record GrupoCandidato(long tamanoBytes, List<Path> rutas) {
    }

    private record ResultadoHashingArchivo(int indiceGrupo, Path ruta, Optional<FirmaHash> firma) {
    }

    /** Ejecuta la busqueda completa de duplicados sobre la carpeta configurada. */
    public ResultadoDuplicados ejecutar(ConfiguracionDuplicados config) {
        Objects.requireNonNull(config, "La configuracion no puede ser nula.");
        Path rutaValidada = ValidadorRuta.validarCarpeta(config.rutaInicial().toString());
        long tiempoInicio = System.currentTimeMillis();

        int numHilosExploracion = Math.max(1, Runtime.getRuntime().availableProcessors());
        FiltroExclusiones filtro = new FiltroExclusiones(config);
        SupervisorExploracion supervisor = new SupervisorExploracion(numHilosExploracion);

        List<HiloRecolectorTamano> trabajadores = supervisor.ejecutarConTrabajadores(
                rutaValidada, idx -> new HiloRecolectorTamano(supervisor, filtro));

        long archivosEscaneados = 0L;
        for (HiloRecolectorTamano trabajador : trabajadores) {
            archivosEscaneados += trabajador.getArchivosEvaluados();
        }
        int carpetasInaccesibles = supervisor.getCarpetasInaccesibles();

        if (supervisor.huboAborto() || Thread.currentThread().isInterrupted()) {
            long duracionMs = System.currentTimeMillis() - tiempoInicio;
            return new ResultadoDuplicados(
                    List.of(),
                    archivosEscaneados,
                    0L,
                    0L,
                    0L,
                    0L,
                    carpetasInaccesibles,
                    0L,
                    duracionMs,
                    true);
        }

        Map<Long, List<Path>> candidatosEtapa1 = HiloRecolectorTamano.fusionarCandidatos(trabajadores, filtro);
        return ejecutarDesdeCandidatos(
                config, candidatosEtapa1, archivosEscaneados, carpetasInaccesibles, tiempoInicio);
    }

    /**
     * Verifica duplicados por hash parcial y completo sobre un mapa ya recolectado
     * de candidatos por tamano, evitando recorrer nuevamente el disco.
     */
    public ResultadoDuplicados ejecutarDesdeCandidatos(
            ConfiguracionDuplicados config,
            Map<Long, List<Path>> candidatosEtapa1,
            long archivosEscaneados,
            int carpetasInaccesibles) {
        return ejecutarDesdeCandidatos(
                config, candidatosEtapa1, archivosEscaneados, carpetasInaccesibles, System.currentTimeMillis());
    }

    private ResultadoDuplicados ejecutarDesdeCandidatos(
            ConfiguracionDuplicados config,
            Map<Long, List<Path>> candidatosEtapa1,
            long archivosEscaneados,
            int carpetasInaccesibles,
            long tiempoInicio) {
        Objects.requireNonNull(config, "La configuracion no puede ser nula.");
        Objects.requireNonNull(candidatosEtapa1, "El mapa de candidatos no puede ser nulo.");

        if (Thread.currentThread().isInterrupted()) {
            long duracionMs = System.currentTimeMillis() - tiempoInicio;
            return new ResultadoDuplicados(
                    List.of(),
                    archivosEscaneados,
                    0L,
                    0L,
                    0L,
                    0L,
                    carpetasInaccesibles,
                    0L,
                    duracionMs,
                    true);
        }

        List<GrupoCandidato> chicos = new ArrayList<>();
        List<GrupoCandidato> grandes = new ArrayList<>();
        long candidatosPorTamano = 0L;
        long candidatosEtapa2 = 0L;

        for (Map.Entry<Long, List<Path>> entrada : candidatosEtapa1.entrySet()) {
            long tamano = entrada.getKey();
            List<Path> rutas = entrada.getValue();
            if (tamano < 1L || rutas == null || rutas.size() < 2) {
                continue;
            }
            candidatosPorTamano += rutas.size();
            if (tamano <= CalculadorHash.UMBRAL_HASH_PARCIAL) {
                chicos.add(new GrupoCandidato(tamano, List.copyOf(rutas)));
            } else {
                grandes.add(new GrupoCandidato(tamano, List.copyOf(rutas)));
                candidatosEtapa2 += rutas.size();
            }
        }

        if (chicos.isEmpty() && grandes.isEmpty()) {
            long duracionMs = System.currentTimeMillis() - tiempoInicio;
            return new ResultadoDuplicados(
                    List.of(),
                    archivosEscaneados,
                    candidatosPorTamano,
                    0L,
                    0L,
                    0L,
                    carpetasInaccesibles,
                    0L,
                    duracionMs,
                    false);
        }

        AtomicInteger secuenciaHilos = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(
                config.hilosLecturaIo(),
                tarea -> new Thread(() -> {
                    try {
                        tarea.run();
                    } finally {
                        CalculadorHash.limpiarRecursosHilo();
                    }
                }, "CalculadorHash-" + secuenciaHilos.getAndIncrement()));
        AtomicLong archivosOmitidos = new AtomicLong(0L);
        long candidatosEtapa3 = 0L;
        boolean detenerInmediato = false;

        try {
            List<GrupoCandidato> colaEtapa3 = new ArrayList<>(chicos);

            // Etapa 2: lote unico de hash parcial para todos los grupos > 16 KB
            if (!grandes.isEmpty()) {
                List<Map<FirmaHash, List<Path>>> empatadosPorGrupo = ejecutarLoteHashing(
                        pool, grandes, true, archivosOmitidos);
                for (int i = 0; i < grandes.size(); i++) {
                    long tamanoGrupo = grandes.get(i).tamanoBytes();
                    for (List<Path> rutasEmpatadas : empatadosPorGrupo.get(i).values()) {
                        if (rutasEmpatadas.size() >= 2) {
                            colaEtapa3.add(new GrupoCandidato(tamanoGrupo, rutasEmpatadas));
                        }
                    }
                }
            }

            for (GrupoCandidato grupo : colaEtapa3) {
                candidatosEtapa3 += grupo.rutas().size();
            }

            // Etapa 3: lote unico de hash completo SHA-256 por streaming
            List<GrupoDuplicados> gruposConfirmados = new ArrayList<>();
            if (!colaEtapa3.isEmpty()) {
                List<Map<FirmaHash, List<Path>>> confirmadosPorGrupo = ejecutarLoteHashing(
                        pool, colaEtapa3, false, archivosOmitidos);
                for (int i = 0; i < colaEtapa3.size(); i++) {
                    long tamanoGrupo = colaEtapa3.get(i).tamanoBytes();
                    for (Map.Entry<FirmaHash, List<Path>> entrada : confirmadosPorGrupo.get(i).entrySet()) {
                        if (entrada.getValue().size() >= 2) {
                            gruposConfirmados.add(new GrupoDuplicados(
                                    tamanoGrupo,
                                    entrada.getKey().aHexadecimal(),
                                    entrada.getValue()));
                        }
                    }
                }
            }

            gruposConfirmados.sort(Comparator
                    .comparingLong(GrupoDuplicados::espacioRecuperableBytes).reversed()
                    .thenComparing(Comparator.comparingLong(GrupoDuplicados::tamanoBytes).reversed())
                    .thenComparing(grupo -> grupo.rutas().get(0).toString()));

            long bytesRecuperablesTotales = 0L;
            for (GrupoDuplicados grupo : gruposConfirmados) {
                bytesRecuperablesTotales += grupo.espacioRecuperableBytes();
            }

            long duracionMs = System.currentTimeMillis() - tiempoInicio;
            return new ResultadoDuplicados(
                    gruposConfirmados,
                    archivosEscaneados,
                    candidatosPorTamano,
                    candidatosEtapa2,
                    candidatosEtapa3,
                    archivosOmitidos.get(),
                    carpetasInaccesibles,
                    bytesRecuperablesTotales,
                    duracionMs,
                    false);
        } catch (InterruptedException excepcion) {
            detenerInmediato = true;
            Thread.currentThread().interrupt();
            long duracionMs = System.currentTimeMillis() - tiempoInicio;
            return new ResultadoDuplicados(
                    List.of(),
                    archivosEscaneados,
                    candidatosPorTamano,
                    candidatosEtapa2,
                    candidatosEtapa3,
                    archivosOmitidos.get(),
                    carpetasInaccesibles,
                    0L,
                    duracionMs,
                    true);
        } catch (RuntimeException | Error excepcion) {
            detenerInmediato = true;
            throw excepcion;
        } finally {
            cerrarPool(pool, detenerInmediato);
        }
    }

    private static List<Map<FirmaHash, List<Path>>> ejecutarLoteHashing(
            ExecutorService pool,
            List<GrupoCandidato> grupos,
            boolean esParcial,
            AtomicLong archivosOmitidos) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Buscador de duplicados interrumpido antes de iniciar lote de hashing.");
        }

        int totalArchivos = 0;
        for (GrupoCandidato grupo : grupos) {
            totalArchivos += grupo.rutas().size();
        }

        List<Future<ResultadoHashingArchivo>> futuros = new ArrayList<>(totalArchivos);
        for (int indiceGrupo = 0; indiceGrupo < grupos.size(); indiceGrupo++) {
            final int indiceActual = indiceGrupo;
            GrupoCandidato grupo = grupos.get(indiceGrupo);
            final long tamano = grupo.tamanoBytes();
            for (Path ruta : grupo.rutas()) {
                futuros.add(pool.submit(() -> {
                    try {
                        Optional<FirmaHash> firma = esParcial
                                ? CalculadorHash.calcularHashParcial(ruta, tamano)
                                : CalculadorHash.calcularHashCompleto(ruta, tamano);
                        if (firma.isEmpty()) {
                            archivosOmitidos.incrementAndGet();
                        }
                        return new ResultadoHashingArchivo(indiceActual, ruta, firma);
                    } catch (IOException | SecurityException excepcion) {
                        archivosOmitidos.incrementAndGet();
                        return new ResultadoHashingArchivo(indiceActual, ruta, Optional.empty());
                    }
                }));
            }
        }

        List<Map<FirmaHash, List<Path>>> agrupadosPorGrupo = new ArrayList<>(grupos.size());
        for (int i = 0; i < grupos.size(); i++) {
            agrupadosPorGrupo.add(new HashMap<>());
        }

        try {
            for (Future<ResultadoHashingArchivo> futuro : futuros) {
                ResultadoHashingArchivo resultado = futuro.get();
                if (resultado.firma().isPresent()) {
                    agrupadosPorGrupo
                            .get(resultado.indiceGrupo())
                            .computeIfAbsent(resultado.firma().get(), k -> new ArrayList<>())
                            .add(resultado.ruta());
                }
            }
            return agrupadosPorGrupo;
        } catch (InterruptedException excepcion) {
            cancelarFuturos(futuros);
            throw excepcion;
        } catch (ExecutionException excepcion) {
            cancelarFuturos(futuros);
            Throwable causa = excepcion.getCause();
            if (causa instanceof InterruptedException interrumpida) {
                throw interrumpida;
            }
            if (causa instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (causa instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("Error inesperado calculando hash de archivo.", causa);
        }
    }

    private static void cancelarFuturos(List<Future<ResultadoHashingArchivo>> futuros) {
        for (Future<ResultadoHashingArchivo> futuro : futuros) {
            futuro.cancel(true);
        }
    }

    private static void cerrarPool(ExecutorService pool, boolean forzar) {
        if (forzar) {
            pool.shutdownNow();
        } else {
            pool.shutdown();
        }
        boolean interrumpidoPrevio = Thread.interrupted();
        try {
            if (!pool.awaitTermination(2L, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException ignorada) {
            pool.shutdownNow();
            interrumpidoPrevio = true;
        } finally {
            if (interrumpidoPrevio) {
                Thread.currentThread().interrupt();
            }
        }
    }
}

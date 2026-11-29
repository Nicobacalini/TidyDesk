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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import motor.SupervisorExploracion;
import motor.ValidadorRuta;

/**
 * Fachada que orquesta el embudo de 3 etapas para detectar archivos duplicados:
 * Etapa 1 (tamano + fileKey), Etapa 2 (hash parcial 4 KB + 4 KB) y Etapa 3
 * (hash completo SHA-256 por streaming).
 */
public final class BuscadorDuplicados {

    private record GrupoCandidato(long tamanoBytes, List<Path> rutas) {
    }

    private record ResultadoHashingArchivo(Path ruta, Optional<FirmaHash> firma) {
    }

    /** Ejecuta las 3 etapas completas sobre la carpeta configurada. */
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
     * Ejecuta las Etapas 2 y 3 sobre un mapa ya recolectado de candidatos por
     * tamano, evitando recorrer nuevamente el disco.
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
                tarea -> new Thread(tarea, "CalculadorHash-" + secuenciaHilos.getAndIncrement()));
        AtomicLong archivosOmitidos = new AtomicLong(0L);
        long candidatosEtapa3 = 0L;
        boolean abortado = false;

        try {
            List<GrupoCandidato> colaEtapa3 = new ArrayList<>(chicos);

            // Etapa 2: hash parcial para archivos > 16 KB
            for (GrupoCandidato grupo : grandes) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Buscador de duplicados interrumpido en Etapa 2.");
                }
                Map<FirmaHash, List<Path>> empatados = ejecutarRondaHashing(
                        pool, grupo, true, archivosOmitidos);
                for (List<Path> rutasEmpatadas : empatados.values()) {
                    if (rutasEmpatadas.size() >= 2) {
                        colaEtapa3.add(new GrupoCandidato(grupo.tamanoBytes(), rutasEmpatadas));
                    }
                }
            }

            for (GrupoCandidato grupo : colaEtapa3) {
                candidatosEtapa3 += grupo.rutas().size();
            }

            // Etapa 3: hash completo SHA-256 por streaming
            List<GrupoDuplicados> gruposConfirmados = new ArrayList<>();
            for (GrupoCandidato grupo : colaEtapa3) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Buscador de duplicados interrumpido en Etapa 3.");
                }
                Map<FirmaHash, List<Path>> confirmados = ejecutarRondaHashing(
                        pool, grupo, false, archivosOmitidos);
                for (Map.Entry<FirmaHash, List<Path>> entrada : confirmados.entrySet()) {
                    if (entrada.getValue().size() >= 2) {
                        gruposConfirmados.add(new GrupoDuplicados(
                                grupo.tamanoBytes(),
                                entrada.getKey().aHexadecimal(),
                                entrada.getValue()));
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
            abortado = true;
            pool.shutdownNow();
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
        } finally {
            if (abortado) {
                pool.shutdownNow();
            } else {
                pool.shutdown();
            }
        }
    }

    private static Map<FirmaHash, List<Path>> ejecutarRondaHashing(
            ExecutorService pool,
            GrupoCandidato grupo,
            boolean esParcial,
            AtomicLong archivosOmitidos) throws InterruptedException {
        List<Future<ResultadoHashingArchivo>> futuros = new ArrayList<>(grupo.rutas().size());
        long tamano = grupo.tamanoBytes();

        for (Path ruta : grupo.rutas()) {
            futuros.add(pool.submit(() -> {
                try {
                    Optional<FirmaHash> firma = esParcial
                            ? CalculadorHash.calcularHashParcial(ruta, tamano)
                            : CalculadorHash.calcularHashCompleto(ruta, tamano);
                    if (firma.isEmpty()) {
                        archivosOmitidos.incrementAndGet();
                    }
                    return new ResultadoHashingArchivo(ruta, firma);
                } catch (IOException | SecurityException excepcion) {
                    archivosOmitidos.incrementAndGet();
                    return new ResultadoHashingArchivo(ruta, Optional.empty());
                }
            }));
        }

        Map<FirmaHash, List<Path>> agrupados = new HashMap<>();
        try {
            for (Future<ResultadoHashingArchivo> futuro : futuros) {
                ResultadoHashingArchivo resultado = futuro.get();
                if (resultado.firma().isPresent()) {
                    agrupados.computeIfAbsent(resultado.firma().get(), k -> new ArrayList<>())
                            .add(resultado.ruta());
                }
            }
            return agrupados;
        } catch (InterruptedException excepcion) {
            for (Future<ResultadoHashingArchivo> futuro : futuros) {
                futuro.cancel(true);
            }
            throw excepcion;
        } catch (ExecutionException excepcion) {
            if (excepcion.getCause() instanceof InterruptedException interrumpida) {
                for (Future<ResultadoHashingArchivo> futuro : futuros) {
                    futuro.cancel(true);
                }
                throw interrumpida;
            }
            throw new IllegalStateException("Error inesperado calculando hash de archivo.", excepcion.getCause());
        }
    }
}

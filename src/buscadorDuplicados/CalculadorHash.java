package buscadorDuplicados;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;

/**
 * Calcula hashes SHA-256 parciales (Etapa 2: 4 KB inicio + 4 KB fin) y
 * completos por streaming (Etapa 3: buffer reutilizable de 64 KB) sin cargar
 * archivos completos en memoria y detectando mutaciones en vuelo.
 */
public final class CalculadorHash {

    public static final int BLOQUE_PARCIAL_BYTES = 4 * 1024;
    public static final long UMBRAL_HASH_PARCIAL = 16L * 1024;
    public static final int TAMANO_BUFFER_STREAMING = 64 * 1024;

    private static final String ALGORITMO_HASH = "SHA-256";

    private static final ThreadLocal<RecursosHilo> RECURSOS_LOCALES = ThreadLocal.withInitial(RecursosHilo::new);

    private static final class RecursosHilo {
        final MessageDigest digest = crearDigestSha256();
        final ByteBuffer bufferParcial = ByteBuffer.allocate(BLOQUE_PARCIAL_BYTES);
        final byte[] bufferStreaming = new byte[TAMANO_BUFFER_STREAMING];
    }

    private CalculadorHash() {
    }

    public static MessageDigest crearDigestSha256() {
        try {
            return MessageDigest.getInstance(ALGORITMO_HASH);
        } catch (NoSuchAlgorithmException excepcion) {
            throw new IllegalStateException("Algoritmo SHA-256 no disponible en la JVM.", excepcion);
        }
    }

    /** Libera los buffers reutilizables asociados al hilo actual. */
    public static void limpiarRecursosHilo() {
        RECURSOS_LOCALES.remove();
    }

    /**
     * Calcula el hash parcial reutilizando los buffers {@link ThreadLocal} del hilo
     * trabajador actual. Devuelve vacio si el archivo muto de tamano en vuelo.
     */
    public static Optional<FirmaHash> calcularHashParcial(Path archivo, long tamanoEsperado)
            throws IOException, InterruptedException {
        RecursosHilo recursos = RECURSOS_LOCALES.get();
        return calcularHashParcial(archivo, tamanoEsperado, recursos.digest, recursos.bufferParcial);
    }

    /**
     * Etapa 2: verifica {@code channel.size() == tamanoEsperado} y hashea los
     * primeros 4 KB y los ultimos 4 KB del archivo.
     */
    public static Optional<FirmaHash> calcularHashParcial(
            Path archivo, long tamanoEsperado, MessageDigest md, ByteBuffer buf)
            throws IOException, InterruptedException {
        if (tamanoEsperado < BLOQUE_PARCIAL_BYTES) {
            throw new IllegalArgumentException(
                    "El hash parcial requiere al menos " + BLOQUE_PARCIAL_BYTES + " bytes: " + tamanoEsperado);
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Calculo de hash parcial interrumpido.");
        }

        try (FileChannel canal = FileChannel.open(archivo, StandardOpenOption.READ)) {
            if (canal.size() != tamanoEsperado) {
                return Optional.empty();
            }

            md.reset();

            if (!leerBloqueExacto(canal, 0L, buf)) {
                return Optional.empty();
            }
            buf.flip();
            md.update(buf);

            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Calculo de hash parcial interrumpido.");
            }

            long posicionFinal = tamanoEsperado - BLOQUE_PARCIAL_BYTES;
            if (!leerBloqueExacto(canal, posicionFinal, buf)) {
                return Optional.empty();
            }
            buf.flip();
            md.update(buf);

            return Optional.of(new FirmaHash(md.digest()));
        }
    }

    private static boolean leerBloqueExacto(FileChannel canal, long posicionInicial, ByteBuffer buf)
            throws IOException {
        buf.clear();
        buf.limit(BLOQUE_PARCIAL_BYTES);
        int leidos = 0;
        while (leidos < BLOQUE_PARCIAL_BYTES) {
            int n = canal.read(buf, posicionInicial + leidos);
            if (n == -1) {
                return false;
            }
            leidos += n;
        }
        return true;
    }

    /**
     * Calcula el hash completo SHA-256 reutilizando los buffers {@link ThreadLocal}
     * del hilo trabajador actual. Devuelve vacio si el archivo muto en vuelo.
     */
    public static Optional<FirmaHash> calcularHashCompleto(Path archivo, long tamanoEsperado)
            throws IOException, InterruptedException {
        RecursosHilo recursos = RECURSOS_LOCALES.get();
        return calcularHashCompleto(archivo, tamanoEsperado, recursos.digest, recursos.bufferStreaming);
    }

    /**
     * Etapa 3: lee el archivo completo por streaming con buffer de 64 KB,
     * comprobando interrupciones en cada iteracion y validando que el total de
     * bytes leidos coincida con {@code tamanoEsperado}.
     */
    public static Optional<FirmaHash> calcularHashCompleto(
            Path archivo, long tamanoEsperado, MessageDigest md, byte[] buffer)
            throws IOException, InterruptedException {
        md.reset();
        long bytesLeidos = 0L;

        try (InputStream entrada = Files.newInputStream(archivo)) {
            int leidos;
            while ((leidos = entrada.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Calculo de hash completo interrumpido.");
                }
                bytesLeidos += leidos;
                if (bytesLeidos > tamanoEsperado) {
                    return Optional.empty();
                }
                md.update(buffer, 0, leidos);
            }
        }

        if (bytesLeidos != tamanoEsperado) {
            return Optional.empty();
        }
        return Optional.of(new FirmaHash(md.digest()));
    }
}

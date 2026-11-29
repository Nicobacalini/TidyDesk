package buscadorDuplicados;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * Clave de hash inmutable respaldada por {@code byte[]} para evitar crear
 * {@code String} hexadecimales intermedios durante las Etapas 2 y 3.
 */
public final class FirmaHash {

    private static final HexFormat FORMATO_HEX = HexFormat.of();

    private final byte[] bytes;
    private final int hashPrecalculado;

    public FirmaHash(byte[] digest) {
        if (digest == null || digest.length == 0) {
            throw new IllegalArgumentException("El digest de hash no puede ser nulo ni vacio.");
        }
        this.bytes = digest.clone();
        this.hashPrecalculado = Arrays.hashCode(this.bytes);
    }

    /** Convierte la firma a representacion hexadecimal en minusculas. */
    public String aHexadecimal() {
        return FORMATO_HEX.formatHex(bytes);
    }

    @Override
    public boolean equals(Object otro) {
        if (this == otro) {
            return true;
        }
        if (!(otro instanceof FirmaHash firma)) {
            return false;
        }
        return hashPrecalculado == firma.hashPrecalculado && Arrays.equals(bytes, firma.bytes);
    }

    @Override
    public int hashCode() {
        return hashPrecalculado;
    }

    @Override
    public String toString() {
        return aHexadecimal();
    }
}

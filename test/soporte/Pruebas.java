package soporte;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

/** Utilidades livianas de asercion y limpieza para la suite de pruebas sin dependencias externas. */
public final class Pruebas {

    private static int ejecutadas = 0;
    private static int fallidas = 0;

    private Pruebas() {
    }

    @FunctionalInterface
    public interface CasoPrueba {
        void ejecutar() throws Exception;
    }

    public static void caso(String nombre, CasoPrueba prueba) {
        ejecutadas++;
        try {
            prueba.ejecutar();
            System.out.println("  [OK] " + nombre);
        } catch (Throwable error) {
            fallidas++;
            System.err.println("  [FALLO] " + nombre + " -> " + error);
            error.printStackTrace(System.err);
        }
    }

    public static void afirmar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }

    public static void afirmarIgual(Object esperado, Object actual, String mensaje) {
        if (!Objects.equals(esperado, actual)) {
            throw new AssertionError(mensaje + " | esperado: <" + esperado + "> pero fue: <" + actual + ">");
        }
    }

    public static <T extends Throwable> T afirmarLanza(Class<T> tipoEsperado, CasoPrueba accion, String mensaje) {
        try {
            accion.ejecutar();
        } catch (Throwable lanzada) {
            if (tipoEsperado.isInstance(lanzada)) {
                return tipoEsperado.cast(lanzada);
            }
            throw new AssertionError(mensaje + " | se esperaba " + tipoEsperado.getName()
                    + " pero lanzo " + lanzada.getClass().getName(), lanzada);
        }
        throw new AssertionError(mensaje + " | no lanzo " + tipoEsperado.getName());
    }

    public static void borrarRecursivo(Path raiz) throws IOException {
        if (raiz == null || !Files.exists(raiz)) {
            return;
        }
        Files.walkFileTree(raiz, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path archivo, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(archivo);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static int totalEjecutadas() {
        return ejecutadas;
    }

    public static int totalFallidas() {
        return fallidas;
    }
}

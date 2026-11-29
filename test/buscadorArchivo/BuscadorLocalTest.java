package buscadorArchivo;

import java.nio.file.Files;
import java.nio.file.Path;
import soporte.Pruebas;

/** Pruebas base de regresion para BuscadorLocal. */
public final class BuscadorLocalTest {

    private BuscadorLocalTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: BuscadorLocalTest");

        Pruebas.caso("encuentra archivos coincidentes en subdirectorios anidados", () -> {
            Path temp = Files.createTempDirectory("tidydesk-buscador-");
            try {
                Path sub = Files.createDirectories(temp.resolve("a/b"));
                Path esperado1 = Files.writeString(temp.resolve("objetivo.txt"), "1");
                Path esperado2 = Files.writeString(sub.resolve("objetivo.txt"), "2");
                Files.writeString(sub.resolve("otro.txt"), "3");

                BuscadorLocal buscador = new BuscadorLocal();
                ResultadoBusqueda resultado = buscador.ejecutar("objetivo.txt", temp.toString());

                Pruebas.afirmar(!resultado.abortado(), "No debe reportar aborto");
                Pruebas.afirmarIgual(2, resultado.rutasEncontradas().size(),
                        "Debe encontrar exactamente 2 coincidencias");
                Pruebas.afirmar(resultado.rutasEncontradas().contains(esperado1.toAbsolutePath().normalize().toString()),
                        "Debe incluir la coincidencia en raiz");
                Pruebas.afirmar(resultado.rutasEncontradas().contains(esperado2.toAbsolutePath().normalize().toString()),
                        "Debe incluir la coincidencia en subcarpeta");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("ignora enlaces simbolicos sin entrar en ciclos", () -> {
            Path temp = Files.createTempDirectory("tidydesk-buscador-symlink-");
            try {
                Path sub = Files.createDirectories(temp.resolve("sub"));
                Files.writeString(sub.resolve("unico.txt"), "datos");
                try {
                    Files.createSymbolicLink(sub.resolve("ciclo"), temp);
                    Files.createSymbolicLink(temp.resolve("unico.txt"), sub.resolve("unico.txt"));
                } catch (UnsupportedOperationException | SecurityException | java.io.IOException ignorada) {
                    // En entornos sin privilegios de symlinks se omite la creacion
                    return;
                }

                BuscadorLocal buscador = new BuscadorLocal();
                ResultadoBusqueda resultado = buscador.ejecutar("unico.txt", temp.toString());

                Pruebas.afirmar(!resultado.abortado(), "No debe abortar con symlinks");
                Pruebas.afirmarIgual(1, resultado.rutasEncontradas().size(),
                        "Solo debe contar el archivo regular, no el enlace simbolico");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

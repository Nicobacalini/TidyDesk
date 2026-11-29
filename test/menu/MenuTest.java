package menu;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import soporte.Pruebas;

/** Pruebas unitarias y de flujo de consola para Menu (opcion 2). */
public final class MenuTest {

    private MenuTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: MenuTest");

        Pruebas.caso("formatearBytes muestra B, KB, MB y GB correctamente", () -> {
            Pruebas.afirmarIgual("512 B", Menu.formatearBytes(512L), "Menos de 1 KB debe quedar en B");
            Pruebas.afirmarIgual("1.00 KB", Menu.formatearBytes(1024L), "1024 B debe formatear a 1.00 KB");
            Pruebas.afirmarIgual("1.50 MB", Menu.formatearBytes(1536L * 1024L), "Debe formatear a MB");
            Pruebas.afirmarIgual("2.00 GB", Menu.formatearBytes(2L * 1024L * 1024L * 1024L), "Debe formatear a GB");
        });

        Pruebas.caso("opcion 2 en Menu ejecuta busqueda de duplicados y muestra metricas del embudo", () -> {
            Path temp = Files.createTempDirectory("tidydesk-menu-dup-");
            InputStream inOriginal = System.in;
            PrintStream outOriginal = System.out;
            try {
                Files.writeString(temp.resolve("a.txt"), "contenido-duplicado-menu");
                Files.writeString(temp.resolve("b.txt"), "contenido-duplicado-menu");

                String entradaSimulada = "2\n" + temp + "\n\n0\n";
                ByteArrayOutputStream salidaCapturada = new ByteArrayOutputStream();
                System.setIn(new ByteArrayInputStream(entradaSimulada.getBytes(StandardCharsets.UTF_8)));
                System.setOut(new PrintStream(salidaCapturada, true, StandardCharsets.UTF_8));

                new Menu().iniciar();

                String texto = salidaCapturada.toString(StandardCharsets.UTF_8);
                Pruebas.afirmar(texto.contains("2. Buscar archivos duplicados (por hash)"),
                        "El menu debe mostrar la opcion 2");
                Pruebas.afirmar(texto.contains("[Grupo 1] 2 copias"),
                        "Debe imprimir el grupo duplicado encontrado");
                Pruebas.afirmar(texto.contains("1 grupos confirmados"),
                        "Debe mostrar las metricas del embudo");
                Pruebas.afirmar(texto.contains("Espacio total recuperable: 24 B"),
                        "Debe mostrar el espacio total recuperable formateado");
            } finally {
                System.setIn(inOriginal);
                System.setOut(outOriginal);
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

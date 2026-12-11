package menu;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import soporte.Pruebas;

/** Pruebas unitarias y de flujo de consola para Menu (opciones 1 y 2). */
public final class MenuTest {

    private MenuTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: MenuTest");

        Pruebas.caso("formatearBytes muestra B, KB, MB y GB correctamente", () -> {
            Pruebas.afirmarIgual("512 B", Menu.formatearBytes(512L), "Menos de 1 KB debe quedar en B");
            Pruebas.afirmarIgual("1.00 KB", Menu.formatearBytes(1024L), "1024 B debe formatear a 1.00 KB");
            Pruebas.afirmarIgual("1.00 MB", Menu.formatearBytes(1024L * 1024L - 1L),
                    "1048575 B no debe redondearse como 1024.00 KB sino escalar a 1.00 MB");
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

        Pruebas.caso("Menu limita la impresion en consola a los primeros 50 grupos y avisa el truncado", () -> {
            Path temp = Files.createTempDirectory("tidydesk-menu-top50-");
            InputStream inOriginal = System.in;
            PrintStream outOriginal = System.out;
            try {
                for (int i = 1; i <= 55; i++) {
                    String contenido = "grupo-unico-numero-" + (1000 + i);
                    Files.writeString(temp.resolve("g" + i + "_a.txt"), contenido);
                    Files.writeString(temp.resolve("g" + i + "_b.txt"), contenido);
                }

                String entradaSimulada = "2\n" + temp + "\nS\n0\n";
                ByteArrayOutputStream salidaCapturada = new ByteArrayOutputStream();
                System.setIn(new ByteArrayInputStream(entradaSimulada.getBytes(StandardCharsets.UTF_8)));
                System.setOut(new PrintStream(salidaCapturada, true, StandardCharsets.UTF_8));

                new Menu().iniciar();

                String texto = salidaCapturada.toString(StandardCharsets.UTF_8);
                Pruebas.afirmar(texto.contains("[Grupo 50]"), "Debe mostrar hasta el grupo 50");
                Pruebas.afirmar(!texto.contains("[Grupo 51]"), "No debe inundar la consola con el grupo 51+");
                Pruebas.afirmar(texto.contains("5 grupos adicionales"),
                        "Debe informar cuantos grupos adicionales fueron omitidos en pantalla");
                Pruebas.afirmar(texto.contains("55 grupos confirmados"),
                        "El resumen del embudo debe conservar el total real de 55 grupos");
            } finally {
                System.setIn(inOriginal);
                System.setOut(outOriginal);
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("opcion 1 en Menu permite excluir carpetas de ruido con S/n", () -> {
            Path temp = Files.createTempDirectory("tidydesk-menu-busq-");
            InputStream inOriginal = System.in;
            PrintStream outOriginal = System.out;
            try {
                Path sub = Files.createDirectories(temp.resolve("docs"));
                Path ruido = Files.createDirectories(temp.resolve("node_modules"));
                Files.writeString(sub.resolve("guia.md"), "ok");
                Files.writeString(ruido.resolve("guia.md"), "ruido");

                String entradaSimulada = "1\nguia.md\n" + temp + "\nS\n0\n";
                ByteArrayOutputStream salidaCapturada = new ByteArrayOutputStream();
                System.setIn(new ByteArrayInputStream(entradaSimulada.getBytes(StandardCharsets.UTF_8)));
                System.setOut(new PrintStream(salidaCapturada, true, StandardCharsets.UTF_8));

                new Menu().iniciar();

                String texto = salidaCapturada.toString(StandardCharsets.UTF_8);
                Pruebas.afirmar(texto.contains("Excluir carpetas de desarrollo, cache y snapshots? (S/n):"),
                        "La opcion 1 debe preguntar si excluir carpetas de ruido");
                Pruebas.afirmar(texto.contains("Total de coincidencias halladas: 1"),
                        "Con S debe omitir la coincidencia dentro de node_modules");
            } finally {
                System.setIn(inOriginal);
                System.setOut(outOriginal);
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

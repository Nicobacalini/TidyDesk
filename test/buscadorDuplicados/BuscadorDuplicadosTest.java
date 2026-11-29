package buscadorDuplicados;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import soporte.Pruebas;

/** Pruebas de integracion del embudo completo de BuscadorDuplicados. */
public final class BuscadorDuplicadosTest {

    private BuscadorDuplicadosTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: BuscadorDuplicadosTest");

        Pruebas.caso("embudo completo: detecta duplicados chicos y grandes, descarta falsos empates y ordena por impacto",
                () -> {
                    Path temp = Files.createTempDirectory("tidydesk-dup-int-");
                    try {
                        Path sub = Files.createDirectories(temp.resolve("sub"));
                        Path ruido = Files.createDirectories(temp.resolve("node_modules"));

                        // Unicos y vacios
                        Files.writeString(temp.resolve("unico.txt"), "archivo-unico-12345");
                        Files.write(temp.resolve("vacio1.txt"), new byte[0]);
                        Files.write(temp.resolve("vacio2.txt"), new byte[0]);

                        // Ruido ignorado
                        Files.writeString(ruido.resolve("dup-ruido.txt"), "pequeno-dup");

                        // Duplicado pequeno (<= 16 KB -> directo a Etapa 3)
                        byte[] chico = "pequeno-dup".getBytes();
                        Path chico1 = Files.write(temp.resolve("c1.txt"), chico);
                        Path chico2 = Files.write(sub.resolve("c2.txt"), chico);

                        // Duplicado grande (> 32 KB -> Etapa 2 y Etapa 3)
                        byte[] grande = new byte[40 * 1024];
                        Arrays.fill(grande, (byte) 'G');
                        Path grande1 = Files.write(temp.resolve("g1.bin"), grande);
                        Path grande2 = Files.write(sub.resolve("g2.bin"), grande);
                        Path grande3 = Files.write(sub.resolve("g3.bin"), grande);

                        // Falso empate cabeza+cola (> 32 KB, distinto centro)
                        byte[] falsoEmpate = grande.clone();
                        falsoEmpate[20 * 1024] = (byte) 'Z';
                        Files.write(temp.resolve("falso.bin"), falsoEmpate);

                        // Hard link POSIX sobre archivo unico (no debe generar grupo)
                        Path unicoHard = Files.writeString(temp.resolve("hard-orig.txt"), "solo-un-inode-real");
                        try {
                            Files.createLink(sub.resolve("hard-link.txt"), unicoHard);
                        } catch (UnsupportedOperationException | SecurityException | IOException ignorada) {
                            // Opcional segun soporte del SO
                        }

                        ConfiguracionDuplicados config = ConfiguracionDuplicados.paraRuta(temp.toString(), true);
                        ResultadoDuplicados res = new BuscadorDuplicados().ejecutar(config);

                        Pruebas.afirmar(!res.abortado(), "La corrida no debe abortar");
                        Pruebas.afirmarIgual(2, res.grupos().size(), "Debe confirmar exactamente 2 grupos duplicados");

                        GrupoDuplicados primero = res.grupos().get(0);
                        Pruebas.afirmarIgual((long) grande.length, primero.tamanoBytes(),
                                "El grupo con mayor espacio recuperable debe ir primero");
                        Pruebas.afirmarIgual(3, primero.rutas().size(),
                                "El grupo grande debe tener 3 copias y excluir el falso empate");
                        Pruebas.afirmarIgual(2L * grande.length, primero.espacioRecuperableBytes(),
                                "Espacio recuperable del grupo grande debe ser 2 * tamano");
                        Pruebas.afirmar(primero.rutas().containsAll(List.of(grande1, grande2, grande3)),
                                "Debe contener las 3 copias grandes");

                        GrupoDuplicados segundo = res.grupos().get(1);
                        Pruebas.afirmarIgual((long) chico.length, segundo.tamanoBytes(),
                                "El segundo grupo debe ser el duplicado pequeno");
                        Pruebas.afirmar(segundo.rutas().containsAll(List.of(chico1, chico2)),
                                "Debe contener las 2 copias pequenas");

                        Pruebas.afirmarIgual(2L * grande.length + chico.length, res.bytesRecuperablesTotales(),
                                "Bytes recuperables totales debe sumar todos los grupos");
                        Pruebas.afirmar(res.candidatosEtapa2() == 4L,
                                "Solo los 4 archivos grandes deben pasar por Etapa 2");

                        // Verificar si el SO soporta fileKey para asegurar deduplicacion de hard links
                        Object fk = Files.readAttributes(unicoHard, BasicFileAttributes.class).fileKey();
                        if (fk != null) {
                            Pruebas.afirmar(res.grupos().stream()
                                    .noneMatch(g -> g.rutas().contains(unicoHard)),
                                    "Hard link del mismo inode no debe reportarse como duplicado");
                        }
                    } finally {
                        Pruebas.borrarRecursivo(temp);
                    }
                });

        Pruebas.caso("omite archivos mutados o eliminados entre Etapa 1 y Etapas 2/3 sin abortar", () -> {
            Path temp = Files.createTempDirectory("tidydesk-dup-mutado-");
            try {
                byte[] contenido = new byte[20 * 1024];
                Arrays.fill(contenido, (byte) 'K');
                Path a = Files.write(temp.resolve("a.bin"), contenido);
                Path b = Files.write(temp.resolve("b.bin"), contenido);
                Path eliminado = temp.resolve("eliminado.bin");

                // Simulamos que 'a' crecio despues de Etapa 1 y 'eliminado' desaparecio
                Files.write(a, new byte[21 * 1024]);

                ConfiguracionDuplicados config = ConfiguracionDuplicados.paraRuta(temp.toString(), true);
                Map<Long, List<Path>> candidatos = Map.of((long) contenido.length, List.of(a, b, eliminado));
                ResultadoDuplicados res = new BuscadorDuplicados().ejecutarDesdeCandidatos(config, candidatos, 3L, 0);

                Pruebas.afirmar(!res.abortado(), "No debe abortar por archivos mutados o faltantes");
                Pruebas.afirmar(res.grupos().isEmpty(), "No debe producir falsos duplicados");
                Pruebas.afirmarIgual(2L, res.archivosOmitidos(),
                        "Debe contabilizar 2 archivos omitidos (1 mutado + 1 inexistente)");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("explora carpeta raiz aunque su nombre coincida con una carpeta excluida", () -> {
            Path base = Files.createTempDirectory("tidydesk-dup-raiz-excluida-");
            try {
                Path raiz = Files.createDirectories(base.resolve("node_modules"));
                Files.writeString(raiz.resolve("a.txt"), "duplicado-en-raiz");
                Files.writeString(raiz.resolve("b.txt"), "duplicado-en-raiz");

                ConfiguracionDuplicados config = ConfiguracionDuplicados.paraRuta(raiz.toString(), true);
                ResultadoDuplicados res = new BuscadorDuplicados().ejecutar(config);

                Pruebas.afirmar(!res.abortado(), "No debe abortar");
                Pruebas.afirmarIgual(1, res.grupos().size(),
                        "Debe detectar duplicados dentro de la carpeta raiz elegida explicitamente");
            } finally {
                Pruebas.borrarRecursivo(base);
            }
        });

        Pruebas.caso("corte temprano ante interrupcion cooperativa devuelve abortado=true", () -> {
            Path temp = Files.createTempDirectory("tidydesk-dup-abort-");
            try {
                Files.writeString(temp.resolve("a.txt"), "mismo");
                Files.writeString(temp.resolve("b.txt"), "mismo");

                ConfiguracionDuplicados config = ConfiguracionDuplicados.paraRuta(temp.toString(), true);
                Thread.currentThread().interrupt();
                ResultadoDuplicados res;
                try {
                    res = new BuscadorDuplicados().ejecutar(config);
                } finally {
                    Thread.interrupted();
                }

                Pruebas.afirmar(res.abortado(), "Debe marcar abortado=true ante interrupcion");
                Pruebas.afirmar(res.grupos().isEmpty(), "No debe devolver grupos si fue abortado");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

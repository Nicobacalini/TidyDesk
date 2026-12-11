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

                        // Duplicado grande (> 16 KB -> Etapa 2 y Etapa 3)
                        byte[] grande = new byte[40 * 1024];
                        Arrays.fill(grande, (byte) 'G');
                        Path grande1 = Files.write(temp.resolve("g1.bin"), grande);
                        Path grande2 = Files.write(sub.resolve("g2.bin"), grande);
                        Path grande3 = Files.write(sub.resolve("g3.bin"), grande);

                        // Falso empate cabeza+cola (> 16 KB, distinto centro)
                        byte[] falsoEmpate = grande.clone();
                        falsoEmpate[20 * 1024] = (byte) 'Z';
                        Files.write(temp.resolve("falso.bin"), falsoEmpate);

                        // Hard link POSIX sobre archivo unico (no debe generar grupo cuando el SO expone fileKey)
                        Path unicoHard = Files.writeString(temp.resolve("hard-orig.txt"), "solo-un-inode-real");
                        Object fk = Files.readAttributes(unicoHard, BasicFileAttributes.class).fileKey();
                        if (fk != null) {
                            try {
                                Files.createLink(sub.resolve("hard-link.txt"), unicoHard);
                            } catch (UnsupportedOperationException | SecurityException | IOException ignorada) {
                                // Opcional segun soporte del SO
                            }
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

                        // Verificar deduplicacion de hard links cuando el SO expone fileKey (POSIX)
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

        Pruebas.caso("respeta frontera exacta de 16 KB para Etapa 2, desempate por tamano unitario e interrupcion en hashing",
                () -> {
                    Path temp = Files.createTempDirectory("tidydesk-dup-lote-");
                    try {
                        // Grupo A: 3 copias de 8 KB -> recuperable = 16 KB, <= 16 KB (salta Etapa 2)
                        byte[] ochoKb = new byte[8 * 1024];
                        Arrays.fill(ochoKb, (byte) '8');
                        Path a1 = Files.write(temp.resolve("a1.bin"), ochoKb);
                        Path a2 = Files.write(temp.resolve("a2.bin"), ochoKb);
                        Path a3 = Files.write(temp.resolve("a3.bin"), ochoKb);

                        // Grupo B: 2 copias de 16 KB exactos -> recuperable = 16 KB, <= 16 KB (salta Etapa 2)
                        byte[] dieciseisKb = new byte[16 * 1024];
                        Arrays.fill(dieciseisKb, (byte) '6');
                        Path b1 = Files.write(temp.resolve("b1.bin"), dieciseisKb);
                        Path b2 = Files.write(temp.resolve("b2.bin"), dieciseisKb);

                        // Grupo C: 2 copias de 16 KB + 1 B -> pasa por Etapa 2
                        byte[] masDe16Kb = new byte[16 * 1024 + 1];
                        Arrays.fill(masDe16Kb, (byte) 'M');
                        Path c1 = Files.write(temp.resolve("c1.bin"), masDe16Kb);
                        Path c2 = Files.write(temp.resolve("c2.bin"), masDe16Kb);

                        ConfiguracionDuplicados config = ConfiguracionDuplicados.paraRuta(temp.toString(), true);
                        Map<Long, List<Path>> candidatos = Map.of(
                                (long) ochoKb.length, List.of(a1, a2, a3),
                                (long) dieciseisKb.length, List.of(b1, b2),
                                (long) masDe16Kb.length, List.of(c1, c2));

                        ResultadoDuplicados res = new BuscadorDuplicados()
                                .ejecutarDesdeCandidatos(config, candidatos, 7L, 0);

                        Pruebas.afirmarIgual(2L, res.candidatosEtapa2(),
                                "Solo el grupo de 16 KB + 1 B debe pasar por Etapa 2");
                        Pruebas.afirmarIgual(3, res.grupos().size(), "Debe confirmar los 3 grupos");
                        // Grupo B y Grupo A empatan en recuperable (16 KB), pero Grupo B tiene mayor tamano unitario (16 KB > 8 KB)
                        Pruebas.afirmarIgual((long) dieciseisKb.length, res.grupos().get(1).tamanoBytes(),
                                "Ante igual espacio recuperable debe ordenar primero el de mayor tamano unitario");
                        Pruebas.afirmarIgual((long) ochoKb.length, res.grupos().get(2).tamanoBytes(),
                                "El de menor tamano unitario debe quedar despues en el desempate");

                        // Interrupcion cooperativa durante ejecutarDesdeCandidatos (Etapas 2/3)
                        Thread.currentThread().interrupt();
                        boolean seguiaInterrumpido;
                        ResultadoDuplicados abortado;
                        try {
                            abortado = new BuscadorDuplicados().ejecutarDesdeCandidatos(config, candidatos, 7L, 0);
                            seguiaInterrumpido = Thread.currentThread().isInterrupted();
                        } finally {
                            Thread.interrupted();
                        }
                        Pruebas.afirmar(abortado.abortado(),
                                "ejecutarDesdeCandidatos debe abortar limpiamente si el hilo coordinador se interrumpe");
                        Pruebas.afirmar(seguiaInterrumpido,
                                "Debe preservar la bandera de interrupcion del hilo coordinador");
                    } finally {
                        Pruebas.borrarRecursivo(temp);
                    }
                });
    }
}

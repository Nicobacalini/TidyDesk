package motor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import soporte.Pruebas;

/** Pruebas unitarias de los hooks de HiloExploradorBase. */
public final class HiloExploradorBaseTest {

    private HiloExploradorBaseTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: HiloExploradorBaseTest");

        Pruebas.caso("explora carpeta raiz aunque su nombre coincida con una regla de exclusion y poda subcarpetas",
                () -> {
                    Path base = Files.createTempDirectory("tidydesk-hooks-");
                    try {
                        Path raizExcluida = Files.createDirectories(base.resolve("node_modules"));
                        Path archivoEnRaiz = Files.writeString(raizExcluida.resolve("raiz.txt"), "contenido");
                        Path subExcluida = Files.createDirectories(raizExcluida.resolve("node_modules"));
                        Files.writeString(subExcluida.resolve("oculto.txt"), "ignorado");
                        Path subValida = Files.createDirectories(raizExcluida.resolve("src"));
                        Path archivoEnSub = Files.writeString(subValida.resolve("app.txt"), "codigo");

                        List<Path> vistos = new ArrayList<>();
                        List<Long> tamanos = new ArrayList<>();
                        AtomicInteger directoriosFinalizados = new AtomicInteger(0);

                        SupervisorExploracion supervisor = new SupervisorExploracion(1);
                        supervisor.encolar(raizExcluida);

                        HiloExploradorBase trabajador = new HiloExploradorBase(supervisor) {
                            @Override
                            protected boolean debeExplorarDirectorio(Path directorio) {
                                Path nombre = directorio.getFileName();
                                return nombre == null || !"node_modules".equals(nombre.toString());
                            }

                            @Override
                            protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) {
                                vistos.add(archivo);
                                tamanos.add(attrs.size());
                            }

                            @Override
                            protected void alFinalizarDirectorio(
                                    Path directorio, int subdirectoriosApilados, int archivosRegulares,
                                    int entradasOmitidas) {
                                directoriosFinalizados.incrementAndGet();
                            }
                        };

                        trabajador.run();

                        Pruebas.afirmarIgual(2, vistos.size(),
                                "Debe procesar archivos de la raiz y de src, pero podar subcarpeta node_modules");
                        Pruebas.afirmar(vistos.contains(archivoEnRaiz), "Debe visitar archivo en la raiz");
                        Pruebas.afirmar(vistos.contains(archivoEnSub), "Debe visitar archivo en subcarpeta valida");
                        Pruebas.afirmar(tamanos.stream().allMatch(t -> t > 0),
                                "Debe entregar BasicFileAttributes con tamano valido");
                        Pruebas.afirmarIgual(2, directoriosFinalizados.get(),
                                "Debe invocar alFinalizarDirectorio solo para los 2 directorios recorridos");
                    } finally {
                        Pruebas.borrarRecursivo(base);
                    }
                });

        Pruebas.caso("invoca procesarEnlaceSimbolico para symlinks sin seguirlos", () -> {
            Path temp = Files.createTempDirectory("tidydesk-hooks-symlink-");
            try {
                Path destino = Files.writeString(temp.resolve("real.txt"), "abc");
                Path enlace = temp.resolve("enlace.txt");
                try {
                    Files.createSymbolicLink(enlace, destino);
                } catch (UnsupportedOperationException | SecurityException | java.io.IOException ignorada) {
                    return;
                }

                List<Path> enlaces = new ArrayList<>();
                AtomicInteger omitidosReportados = new AtomicInteger(0);

                SupervisorExploracion supervisor = new SupervisorExploracion(1);
                supervisor.encolar(temp);

                HiloExploradorBase trabajador = new HiloExploradorBase(supervisor) {
                    @Override
                    protected void procesarEnlaceSimbolico(Path link, BasicFileAttributes attrs) {
                        Pruebas.afirmar(attrs.isSymbolicLink(), "attrs debe marcar enlace simbolico");
                        enlaces.add(link);
                    }

                    @Override
                    protected void alFinalizarDirectorio(
                            Path directorio, int subdirectoriosApilados, int archivosRegulares, int entradasOmitidas) {
                        omitidosReportados.addAndGet(entradasOmitidas);
                    }
                };

                trabajador.run();

                Pruebas.afirmarIgual(1, enlaces.size(), "Debe registrar exactamente un enlace simbolico");
                Pruebas.afirmarIgual(enlace, enlaces.get(0), "Debe pasar la ruta del enlace");
                Pruebas.afirmarIgual(1, omitidosReportados.get(),
                        "El enlace simbolico debe contabilizarse en entradasOmitidas");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("no invoca alFinalizarDirectorio si el recorrido se aborta a mitad de carpeta", () -> {
            Path temp = Files.createTempDirectory("tidydesk-hooks-abort-");
            try {
                Files.writeString(temp.resolve("a.txt"), "1");
                Files.writeString(temp.resolve("b.txt"), "2");

                AtomicInteger finalizados = new AtomicInteger(0);
                SupervisorExploracion supervisor = new SupervisorExploracion(1);
                supervisor.encolar(temp);

                HiloExploradorBase trabajador = new HiloExploradorBase(supervisor) {
                    @Override
                    protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) {
                        supervisor.abortar();
                    }

                    @Override
                    protected void alFinalizarDirectorio(
                            Path directorio, int subdirectoriosApilados, int archivosRegulares, int entradasOmitidas) {
                        finalizados.incrementAndGet();
                    }
                };

                trabajador.run();
                Pruebas.afirmarIgual(0, finalizados.get(),
                        "No debe llamar alFinalizarDirectorio tras un corte temprano por aborto");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("reconoce rutas virtuales y firmlinks criticos en Linux, macOS y Windows", () -> {
            Pruebas.afirmar(HiloExploradorBase.esRutaSistemaExcluida(Path.of("/proc"), "linux"),
                    "Debe excluir /proc en Linux");
            Pruebas.afirmar(HiloExploradorBase.esRutaSistemaExcluida(Path.of("/System/Volumes/Data"), "mac os x"),
                    "Debe excluir el firmlink APFS /System/Volumes/Data en macOS");
            Pruebas.afirmar(HiloExploradorBase.esRutaSistemaExcluida(Path.of("/dev"), "darwin"),
                    "Debe excluir /dev en macOS");
            Pruebas.afirmar(!HiloExploradorBase.esRutaSistemaExcluida(Path.of("/Users/ana"), "mac os x"),
                    "No debe excluir carpetas de usuario en macOS");
        });
    }
}

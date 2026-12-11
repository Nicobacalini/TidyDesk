package buscadorDuplicados;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import motor.SupervisorExploracion;
import soporte.Pruebas;

/** Pruebas unitarias de Etapa 1: HiloRecolectorTamano. */
public final class HiloRecolectorTamanoTest {

    private HiloRecolectorTamanoTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: HiloRecolectorTamanoTest");

        Pruebas.caso("agrupa duplicados por tamano, descarta unicos y archivos de 0 bytes", () -> {
            Path temp = Files.createTempDirectory("tidydesk-etapa1-");
            try {
                Path sub = Files.createDirectories(temp.resolve("sub"));
                Path ruido = Files.createDirectories(temp.resolve("node_modules"));

                Files.writeString(temp.resolve("unico.txt"), "contenido unico mas largo");
                Files.write(temp.resolve("vacio1.txt"), new byte[0]);
                Files.write(temp.resolve("vacio2.txt"), new byte[0]);
                Path dup1 = Files.writeString(temp.resolve("dup1.txt"), "123456");
                Path dup2 = Files.writeString(sub.resolve("dup2.txt"), "abcdef");
                Files.writeString(ruido.resolve("ignorado.txt"), "123456");

                FiltroExclusiones filtro = new FiltroExclusiones(1L, true, Optional.of(temp));
                SupervisorExploracion supervisor = new SupervisorExploracion(2);
                List<HiloRecolectorTamano> trabajadores = supervisor.ejecutarConTrabajadores(
                        temp, idx -> new HiloRecolectorTamano(supervisor, filtro));

                Map<Long, List<Path>> candidatos = HiloRecolectorTamano.fusionarCandidatos(trabajadores);
                long evaluados = trabajadores.stream().mapToLong(HiloRecolectorTamano::getArchivosEvaluados).sum();
                long descartados = trabajadores.stream().mapToLong(HiloRecolectorTamano::getArchivosDescartados).sum();

                Pruebas.afirmarIgual(5L, evaluados, "Debe evaluar los 5 archivos fuera de node_modules");
                Pruebas.afirmarIgual(2L, descartados, "Debe descartar los 2 archivos de 0 bytes");
                Pruebas.afirmarIgual(1, candidatos.size(), "Solo debe quedar 1 grupo de tamano con >= 2 archivos");
                List<Path> grupo = candidatos.get(6L);
                Pruebas.afirmar(grupo != null && grupo.size() == 2, "El grupo de 6 bytes debe tener 2 rutas");
                Pruebas.afirmar(grupo.contains(dup1) && grupo.contains(dup2),
                        "Debe incluir exactamente dup1 y dup2");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("deduplica hard links POSIX mediante fileKey para evitar falsos duplicados", () -> {
            Path temp = Files.createTempDirectory("tidydesk-etapa1-hardlink-");
            try {
                Path sub = Files.createDirectories(temp.resolve("otra"));
                Path original = Files.writeString(temp.resolve("original.bin"), "mismo-inode-1234");
                Path enlaceDuro = sub.resolve("hardlink.bin");
                try {
                    Files.createLink(enlaceDuro, original);
                } catch (UnsupportedOperationException | SecurityException | IOException ignorada) {
                    return;
                }

                Object fileKey = Files.readAttributes(original, java.nio.file.attribute.BasicFileAttributes.class)
                        .fileKey();
                if (fileKey == null) {
                    return;
                }

                FiltroExclusiones filtro = new FiltroExclusiones(1L, true, Optional.of(temp));
                SupervisorExploracion supervisor = new SupervisorExploracion(2);
                List<HiloRecolectorTamano> trabajadores = supervisor.ejecutarConTrabajadores(
                        temp, idx -> new HiloRecolectorTamano(supervisor, filtro));

                Map<Long, List<Path>> candidatos = HiloRecolectorTamano.fusionarCandidatos(trabajadores);
                Pruebas.afirmar(candidatos.isEmpty(),
                        "Dos hard links al mismo inode deben deduplicarse y producir 0 grupos candidatos");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

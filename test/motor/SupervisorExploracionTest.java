package motor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import soporte.Pruebas;

/** Pruebas unitarias de SupervisorExploracion.ejecutarConTrabajadores. */
public final class SupervisorExploracionTest {

    private SupervisorExploracionTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: SupervisorExploracionTest");

        Pruebas.caso("ejecutarConTrabajadores recorre el arbol y devuelve todos los trabajadores", () -> {
            Path temp = Files.createTempDirectory("tidydesk-supervisor-");
            try {
                Path sub = Files.createDirectories(temp.resolve("sub"));
                Files.writeString(temp.resolve("a.txt"), "1");
                Files.writeString(sub.resolve("b.txt"), "2");

                AtomicInteger totalVistos = new AtomicInteger(0);
                SupervisorExploracion supervisor = new SupervisorExploracion(2);

                List<HiloExploradorBase> trabajadores = supervisor.ejecutarConTrabajadores(
                        temp,
                        idx -> new HiloExploradorBase(supervisor) {
                            @Override
                            protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) {
                                totalVistos.incrementAndGet();
                            }
                        });

                Pruebas.afirmarIgual(2, trabajadores.size(), "Debe devolver la lista completa de trabajadores");
                Pruebas.afirmar(!supervisor.huboAborto(), "No debe reportar aborto");
                Pruebas.afirmarIgual(2, totalVistos.get(), "Debe procesar todos los archivos del arbol");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("ejecutarConTrabajadores aborta y preserva la interrupcion del hilo coordinador", () -> {
            Path temp = Files.createTempDirectory("tidydesk-supervisor-interrupt-");
            try {
                Files.writeString(temp.resolve("archivo.txt"), "datos");
                CountDownLatch dentroDeProceso = new CountDownLatch(1);
                SupervisorExploracion supervisor = new SupervisorExploracion(1);

                Thread coordinador = new Thread(() -> supervisor.ejecutarConTrabajadores(
                        temp,
                        idx -> new HiloExploradorBase(supervisor) {
                            @Override
                            protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) {
                                dentroDeProceso.countDown();
                                try {
                                    Thread.sleep(5_000);
                                } catch (InterruptedException ignorada) {
                                    Thread.currentThread().interrupt();
                                    supervisor.abortar();
                                }
                            }
                        }));

                coordinador.start();
                Pruebas.afirmar(dentroDeProceso.await(2, TimeUnit.SECONDS),
                        "El trabajador debio iniciar el procesamiento");
                coordinador.interrupt();
                coordinador.join(2_000);

                Pruebas.afirmar(!coordinador.isAlive(), "El coordinador debe terminar limpiamente tras interrupcion");
                Pruebas.afirmar(supervisor.huboAborto(), "El supervisor debe marcar aborto");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

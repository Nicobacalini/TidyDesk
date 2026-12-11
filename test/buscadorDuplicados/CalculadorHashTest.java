package buscadorDuplicados;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import soporte.Pruebas;

/** Pruebas unitarias de Etapa 2 y Etapa 3: CalculadorHash. */
public final class CalculadorHashTest {

    private CalculadorHashTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: CalculadorHashTest");

        Pruebas.caso("hash parcial distingue archivos > 16 KB con igual cabecera de 4 KB y distinto final", () -> {
            Path temp = Files.createTempDirectory("tidydesk-hash-parcial-");
            try {
                byte[] base = new byte[40 * 1024];
                Arrays.fill(base, (byte) 'A');
                byte[] distintoFinal = base.clone();
                distintoFinal[distintoFinal.length - 1] = (byte) 'Z';

                Path f1 = Files.write(temp.resolve("f1.bin"), base);
                Path f2 = Files.write(temp.resolve("f2.bin"), distintoFinal);

                Optional<FirmaHash> h1 = CalculadorHash.calcularHashParcial(f1, base.length);
                Optional<FirmaHash> h2 = CalculadorHash.calcularHashParcial(f2, distintoFinal.length);

                Pruebas.afirmar(h1.isPresent() && h2.isPresent(), "Ambos hashes parciales deben calcularse");
                Pruebas.afirmar(!h1.get().equals(h2.get()),
                        "Archivos con distinta cola deben producir distinto hash parcial");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("archivos > 16 KB con igual inicio y fin pero distinto centro empatan en Etapa 2 y se separan en Etapa 3",
                () -> {
                    Path temp = Files.createTempDirectory("tidydesk-hash-centro-");
                    try {
                        byte[] a = new byte[40 * 1024];
                        Arrays.fill(a, (byte) 'X');
                        byte[] b = a.clone();
                        b[20 * 1024] = (byte) 'Y';

                        Path f1 = Files.write(temp.resolve("a.bin"), a);
                        Path f2 = Files.write(temp.resolve("b.bin"), b);

                        Optional<FirmaHash> p1 = CalculadorHash.calcularHashParcial(f1, a.length);
                        Optional<FirmaHash> p2 = CalculadorHash.calcularHashParcial(f2, b.length);
                        Pruebas.afirmarIgual(p1, p2, "Deben empatar en hash parcial (cabeza + cola identicas)");

                        Optional<FirmaHash> c1 = CalculadorHash.calcularHashCompleto(f1, a.length);
                        Optional<FirmaHash> c2 = CalculadorHash.calcularHashCompleto(f2, b.length);
                        Pruebas.afirmar(c1.isPresent() && c2.isPresent(), "Ambos hashes completos deben calcularse");
                        Pruebas.afirmar(!c1.get().equals(c2.get()),
                                "Deben separarse en Etapa 3 al diferir en el centro");
                    } finally {
                        Pruebas.borrarRecursivo(temp);
                    }
                });

        Pruebas.caso("devuelve vacio si el archivo fue truncado o ampliado tras Etapa 1", () -> {
            Path temp = Files.createTempDirectory("tidydesk-hash-mutado-");
            try {
                byte[] datos = new byte[20 * 1024];
                Arrays.fill(datos, (byte) 'M');
                Path archivo = Files.write(temp.resolve("mutado.bin"), datos);

                Pruebas.afirmarIgual(Optional.empty(),
                        CalculadorHash.calcularHashParcial(archivo, datos.length + 100),
                        "Hash parcial debe devolver vacio si el tamano en disco difiere del esperado");
                Pruebas.afirmarIgual(Optional.empty(),
                        CalculadorHash.calcularHashCompleto(archivo, datos.length - 10),
                        "Hash completo debe devolver vacio si el archivo crecio respecto a Etapa 1");
                Pruebas.afirmarIgual(Optional.empty(),
                        CalculadorHash.calcularHashCompleto(archivo, datos.length + 10),
                        "Hash completo debe devolver vacio si el archivo se trunco respecto a Etapa 1");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("interrupcion del hilo cancela limpiamente el calculo de hash completo", () -> {
            Path temp = Files.createTempDirectory("tidydesk-hash-interrupt-");
            try {
                byte[] datos = new byte[128 * 1024];
                Path archivo = Files.write(temp.resolve("grande.bin"), datos);

                Thread.currentThread().interrupt();
                try {
                    Pruebas.afirmarLanza(InterruptedException.class,
                            () -> CalculadorHash.calcularHashCompleto(archivo, datos.length),
                            "Debe lanzar InterruptedException si el hilo fue interrumpido");
                } finally {
                    Thread.interrupted();
                }
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("limpiarRecursosHilo libera buffers ThreadLocal sin afectar calculos posteriores", () -> {
            Path temp = Files.createTempDirectory("tidydesk-hash-tl-");
            try {
                Path archivo = Files.writeString(temp.resolve("dato.txt"), "contenido-estable");
                Optional<FirmaHash> antes = CalculadorHash.calcularHashCompleto(archivo, Files.size(archivo));
                CalculadorHash.limpiarRecursosHilo();
                Optional<FirmaHash> despues = CalculadorHash.calcularHashCompleto(archivo, Files.size(archivo));
                CalculadorHash.limpiarRecursosHilo();
                Pruebas.afirmarIgual(antes, despues, "El hash debe ser identico tras limpiar ThreadLocal");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

package buscadorDuplicados;

import soporte.Pruebas;

/** Pruebas unitarias de FirmaHash. */
public final class FirmaHashTest {

    private FirmaHashTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: FirmaHashTest");

        Pruebas.caso("iguala firmas con mismos bytes y protege inmutabilidad con copia defensiva", () -> {
            byte[] origen = {0x0a, (byte) 0xff, 0x10};
            FirmaHash f1 = new FirmaHash(origen);
            FirmaHash f2 = new FirmaHash(new byte[] {0x0a, (byte) 0xff, 0x10});
            origen[0] = 0x00;

            Pruebas.afirmarIgual(f1, f2, "Firmas con mismos bytes deben ser iguales");
            Pruebas.afirmarIgual(f1.hashCode(), f2.hashCode(), "hashCode debe coincidir");
            Pruebas.afirmarIgual("0aff10", f1.aHexadecimal(),
                    "Mutar el arreglo original no debe alterar la firma ni su representacion hex");
        });

        Pruebas.caso("distingue firmas con distinto contenido y rechaza arreglos nulos o vacios", () -> {
            FirmaHash f1 = new FirmaHash(new byte[] {1, 2, 3});
            FirmaHash f2 = new FirmaHash(new byte[] {1, 2, 4});
            Pruebas.afirmar(!f1.equals(f2), "Firmas distintas no deben ser iguales");

            Pruebas.afirmarLanza(IllegalArgumentException.class,
                    () -> new FirmaHash(null),
                    "Debe rechazar digest nulo");
            Pruebas.afirmarLanza(IllegalArgumentException.class,
                    () -> new FirmaHash(new byte[0]),
                    "Debe rechazar digest vacio");
        });
    }
}

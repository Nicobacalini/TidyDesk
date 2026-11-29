package motor;

import java.nio.file.Files;
import java.nio.file.Path;
import soporte.Pruebas;

/** Pruebas base de regresion para ValidadorRuta. */
public final class ValidadorRutaTest {

    private ValidadorRutaTest() {
    }

    public static void ejecutarTodas() {
        System.out.println("Suite: ValidadorRutaTest");

        Pruebas.caso("valida carpeta existente y normaliza ruta", () -> {
            Path temp = Files.createTempDirectory("tidydesk-validador-");
            try {
                Path validada = ValidadorRuta.validarCarpeta(temp.toString());
                Pruebas.afirmarIgual(temp.toAbsolutePath().normalize(), validada,
                        "La ruta validada debe coincidir con el directorio normalizado");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("acepta ruta rodeada de comillas dobles y espacios", () -> {
            Path temp = Files.createTempDirectory("tidydesk-validador-comillas-");
            try {
                Path validada = ValidadorRuta.validarCarpeta("  \"" + temp + "\"  ");
                Pruebas.afirmarIgual(temp.toAbsolutePath().normalize(), validada,
                        "Debe recortar comillas y espacios");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });

        Pruebas.caso("rechaza ruta nula o vacia", () -> {
            Pruebas.afirmarLanza(IllegalArgumentException.class,
                    () -> ValidadorRuta.validarCarpeta(null),
                    "Debe rechazar null");
            Pruebas.afirmarLanza(IllegalArgumentException.class,
                    () -> ValidadorRuta.validarCarpeta("   "),
                    "Debe rechazar cadena en blanco");
            Pruebas.afirmarLanza(IllegalArgumentException.class,
                    () -> ValidadorRuta.validarCarpeta("\"\""),
                    "Debe rechazar comillas vacias");
        });

        Pruebas.caso("rechaza archivo regular o ruta inexistente", () -> {
            Path temp = Files.createTempDirectory("tidydesk-validador-invalida-");
            try {
                Path archivo = Files.writeString(temp.resolve("nota.txt"), "hola");
                Pruebas.afirmarLanza(IllegalArgumentException.class,
                        () -> ValidadorRuta.validarCarpeta(archivo.toString()),
                        "Debe rechazar un archivo regular");
                Pruebas.afirmarLanza(IllegalArgumentException.class,
                        () -> ValidadorRuta.validarCarpeta(temp.resolve("no-existe").toString()),
                        "Debe rechazar un directorio inexistente");
            } finally {
                Pruebas.borrarRecursivo(temp);
            }
        });
    }
}

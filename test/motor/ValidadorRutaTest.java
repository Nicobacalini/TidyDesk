package motor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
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

        Pruebas.caso("expande ~ y ~/subcarpeta usando user.home", () -> {
            Path fakeHome = Files.createTempDirectory("tidydesk-fake-home-");
            Path sub = Files.createDirectories(fakeHome.resolve("documentos"));
            String homeOriginal = System.getProperty("user.home");
            try {
                System.setProperty("user.home", fakeHome.toString());
                Pruebas.afirmarIgual(fakeHome.toAbsolutePath().normalize(),
                        ValidadorRuta.validarCarpeta("~"),
                        "Debe expandir ~ al directorio user.home");
                Pruebas.afirmarIgual(sub.toAbsolutePath().normalize(),
                        ValidadorRuta.validarCarpeta("~/documentos"),
                        "Debe expandir ~/subcarpeta respecto a user.home");
                Pruebas.afirmarIgual(sub.toAbsolutePath().normalize(),
                        ValidadorRuta.validarCarpeta("\"~/documentos\""),
                        "Debe expandir ~/subcarpeta tambien entre comillas");
            } finally {
                if (homeOriginal != null) {
                    System.setProperty("user.home", homeOriginal);
                } else {
                    System.clearProperty("user.home");
                }
                Pruebas.borrarRecursivo(fakeHome);
            }
        });

        Pruebas.caso("obtenerUserHomeValido devuelve Optional.empty si user.home es invalido", () -> {
            Path fakeHome = Files.createTempDirectory("tidydesk-home-check-");
            String homeOriginal = System.getProperty("user.home");
            try {
                System.setProperty("user.home", fakeHome.toString());
                Pruebas.afirmarIgual(Optional.of(fakeHome.toAbsolutePath().normalize()),
                        ValidadorRuta.obtenerUserHomeValido(),
                        "Debe devolver Optional presente para user.home valido");

                System.setProperty("user.home", fakeHome.resolve("inexistente").toString());
                Pruebas.afirmarIgual(Optional.empty(),
                        ValidadorRuta.obtenerUserHomeValido(),
                        "Debe devolver Optional.empty si user.home no existe");

                System.setProperty("user.home", "   ");
                Pruebas.afirmarIgual(Optional.empty(),
                        ValidadorRuta.obtenerUserHomeValido(),
                        "Debe devolver Optional.empty si user.home esta en blanco");

                IllegalArgumentException errorTilde = Pruebas.afirmarLanza(
                        IllegalArgumentException.class,
                        () -> ValidadorRuta.validarCarpeta("~"),
                        "Debe rechazar '~' si user.home no esta definido");
                Pruebas.afirmar(errorTilde.getMessage().contains("user.home"),
                        "El error debe explicar que user.home no esta disponible");
            } finally {
                if (homeOriginal != null) {
                    System.setProperty("user.home", homeOriginal);
                } else {
                    System.clearProperty("user.home");
                }
                Pruebas.borrarRecursivo(fakeHome);
            }
        });
    }
}

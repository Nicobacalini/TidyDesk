package menu;

import buscadorArchivo.BuscadorLocal;
import buscadorArchivo.ResultadoBusqueda;
import buscadorArchivo.TableroBusqueda;
import buscadorDuplicados.BuscadorDuplicados;
import buscadorDuplicados.ConfiguracionDuplicados;
import buscadorDuplicados.GrupoDuplicados;
import buscadorDuplicados.ResultadoDuplicados;
import java.io.Console;
import java.io.File;
import java.nio.charset.Charset;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.Scanner;
import motor.ValidadorRuta;

/** Menu interactivo por consola para configurar y lanzar busquedas. */
public class Menu {

    static final int MAX_GRUPOS_MOSTRADOS = 50;

    private final BuscadorLocal buscador;
    private final BuscadorDuplicados buscadorDuplicados;

    public Menu() {
        buscador = new BuscadorLocal();
        buscadorDuplicados = new BuscadorDuplicados();
    }

    private static Charset obtenerCharsetConsola() {
        Console consola = System.console();
        return consola != null ? consola.charset() : Charset.defaultCharset();
    }

    private static String obtenerRutaPorDefecto() {
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()) {
            try {
                Path raizHome = Path.of(userHome).toAbsolutePath().getRoot();
                if (raizHome != null && Files.isDirectory(raizHome)) {
                    return raizHome.toString();
                }
            } catch (InvalidPathException ignorada) {
                // Continua con los siguientes metodos de deteccion
            }
        }

        String systemDrive = System.getenv("SystemDrive");
        if (systemDrive != null && !systemDrive.isBlank()) {
            try {
                Path raizSistema = Path.of(systemDrive + File.separator);
                if (Files.isDirectory(raizSistema)) {
                    return raizSistema.toString();
                }
            } catch (InvalidPathException ignorada) {
                // Continua con los siguientes metodos de deteccion
            }
        }

        for (Path raiz : FileSystems.getDefault().getRootDirectories()) {
            if (Files.isDirectory(raiz)) {
                return raiz.toString();
            }
        }

        Path raizActual = Path.of("").toAbsolutePath().getRoot();
        return raizActual != null ? raizActual.toString() : File.separator;
    }

    private void mostrarMenu() {
        System.out.println();
        System.out.println("========== TidyDesk ==========");
        System.out.println("1. Buscar archivo");
        System.out.println("2. Buscar archivos duplicados (por hash)");
        System.out.println("0. Salir");
        System.out.print("Elige una opcion: ");
    }

    static String formatearBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double valor = bytes / 1024.0;
        String[] unidades = {"KB", "MB", "GB", "TB"};
        int indice = 0;
        while (Math.round(valor * 100.0) >= 102400L && indice < unidades.length - 1) {
            valor /= 1024.0;
            indice++;
        }
        return String.format(Locale.US, "%.2f %s", valor, unidades[indice]);
    }

    private void mostrarResultados(ResultadoBusqueda resultado) {
        for (String ruta : resultado.rutasEncontradas()) {
            System.out.printf("Coincidencia encontrada! -> %s%n", ruta);
        }

        System.out.println();
        System.out.println("------------------------------------------------");
        if (resultado.abortado()) {
            System.out.printf("Busqueda interrumpida en: %d ms%n", resultado.duracionMs());
            System.out.println("Advertencia: la busqueda se interrumpio y los resultados son parciales.");
        } else {
            System.out.printf("Busqueda completada en: %d ms%n", resultado.duracionMs());
        }
        System.out.printf("Total de coincidencias halladas: %d%n", resultado.rutasEncontradas().size());
        if (resultado.carpetasInaccesibles() > 0) {
            System.out.printf("Carpetas omitidas por permisos o E/S: %d%n",
                    resultado.carpetasInaccesibles());
        }
        System.out.println("------------------------------------------------");
    }

    private void ejecutarBusqueda(Scanner entrada) {
        System.out.print("Introduce el nombre del archivo: ");
        if (!entrada.hasNextLine()) {
            return;
        }
        String nombreArchivo = entrada.nextLine().trim();

        if (!TableroBusqueda.esNombreValido(nombreArchivo)) {
            System.out.println("El nombre del archivo no es valido (no puede estar vacio ni contener '/' o '\\').");
            return;
        }

        String rutaPorDefecto = obtenerRutaPorDefecto();
        System.out.printf("Introduce la ruta inicial (presiona Enter para usar '%s'): ", rutaPorDefecto);
        if (!entrada.hasNextLine()) {
            return;
        }
        String rutaInicial = entrada.nextLine().trim();

        if (rutaInicial.isEmpty()) {
            rutaInicial = rutaPorDefecto;
            System.out.println("No se especifico ruta. Buscando desde: " + rutaInicial);
        }

        System.out.print("Excluir carpetas de desarrollo, cache y snapshots? (S/n): ");
        if (!entrada.hasNextLine()) {
            return;
        }
        String respuestaExclusion = entrada.nextLine().trim().toLowerCase(Locale.ROOT);
        boolean excluirRuido = !(respuestaExclusion.equals("n") || respuestaExclusion.equals("no"));

        try {
            Path carpetaValidada = ValidadorRuta.validarCarpeta(rutaInicial);
            System.out.printf("Buscando '%s' en '%s' (excluir ruido: %s)...%n%n",
                    nombreArchivo, carpetaValidada, excluirRuido ? "si" : "no");
            ResultadoBusqueda resultado = buscador.ejecutar(nombreArchivo, carpetaValidada.toString(), excluirRuido);
            mostrarResultados(resultado);
        } catch (IllegalArgumentException excepcion) {
            System.err.println("Error: " + excepcion.getMessage());
        }
    }

    private void mostrarResultadosDuplicados(ResultadoDuplicados resultado) {
        int totalGrupos = resultado.grupos().size();
        if (!resultado.abortado() && totalGrupos == 0) {
            System.out.println();
            System.out.println("No se encontraron archivos duplicados.");
        } else {
            int limite = Math.min(totalGrupos, MAX_GRUPOS_MOSTRADOS);
            for (int i = 0; i < limite; i++) {
                GrupoDuplicados grupo = resultado.grupos().get(i);
                System.out.printf("%n[Grupo %d] %d copias | %s c/u | recuperable: %s | SHA-256: %s%n",
                        i + 1,
                        grupo.rutas().size(),
                        formatearBytes(grupo.tamanoBytes()),
                        formatearBytes(grupo.espacioRecuperableBytes()),
                        grupo.hashSha256Hex());
                for (Path ruta : grupo.rutas()) {
                    System.out.printf("  - %s%n", ruta);
                }
            }
            if (totalGrupos > limite) {
                System.out.printf(
                        "%n... y %d grupos adicionales omitidos en pantalla (se muestran los primeros %d de mayor impacto).%n",
                        totalGrupos - limite,
                        limite);
            }
        }

        System.out.println();
        System.out.println("------------------------------------------------");
        if (resultado.abortado()) {
            System.out.printf("Busqueda de duplicados interrumpida en: %d ms%n", resultado.duracionMs());
            System.out.println("Advertencia: la busqueda se interrumpio antes de completarse.");
        } else {
            System.out.printf("Busqueda de duplicados completada en: %d ms%n", resultado.duracionMs());
        }
        System.out.printf("Embudo: %d escaneados -> %d candidatos por tamano -> %d hash parcial -> %d hash completo -> %d grupos confirmados%n",
                resultado.archivosEscaneados(),
                resultado.candidatosPorTamano(),
                resultado.candidatosEtapa2(),
                resultado.candidatosEtapa3(),
                resultado.grupos().size());
        System.out.printf("Espacio total recuperable: %s%n",
                formatearBytes(resultado.bytesRecuperablesTotales()));
        if (resultado.archivosOmitidos() > 0) {
            System.out.printf("Archivos omitidos por E/S o mutacion en vuelo: %d%n",
                    resultado.archivosOmitidos());
        }
        if (resultado.carpetasInaccesibles() > 0) {
            System.out.printf("Carpetas omitidas por permisos o E/S: %d%n",
                    resultado.carpetasInaccesibles());
        }
        System.out.println("------------------------------------------------");
    }

    private void ejecutarBusquedaDuplicados(Scanner entrada) {
        Optional<Path> userHome = ValidadorRuta.obtenerUserHomeValido();
        String rutaInicial;

        if (userHome.isPresent()) {
            String sugerida = userHome.get().toString();
            System.out.printf("Introduce la ruta inicial (presiona Enter para usar '%s'): ", sugerida);
            if (!entrada.hasNextLine()) {
                return;
            }
            rutaInicial = entrada.nextLine().trim();
            if (rutaInicial.isEmpty()) {
                rutaInicial = sugerida;
                System.out.println("Usando carpeta de usuario: " + rutaInicial);
            }
        } else {
            System.out.print("No se pudo determinar user.home. Introduce la ruta inicial: ");
            if (!entrada.hasNextLine()) {
                return;
            }
            rutaInicial = entrada.nextLine().trim();
            if (rutaInicial.isEmpty()) {
                System.out.println("Debes especificar una ruta inicial valida.");
                return;
            }
        }

        System.out.print("Excluir carpetas de desarrollo y cache? (S/n): ");
        if (!entrada.hasNextLine()) {
            return;
        }
        String respuestaExclusion = entrada.nextLine().trim().toLowerCase(Locale.ROOT);
        boolean excluirRuido = !(respuestaExclusion.equals("n") || respuestaExclusion.equals("no"));

        try {
            ConfiguracionDuplicados config = ConfiguracionDuplicados.paraRuta(rutaInicial, excluirRuido);
            System.out.printf("Buscando duplicados en '%s' (excluir ruido: %s)...%n",
                    config.rutaInicial(), excluirRuido ? "si" : "no");
            ResultadoDuplicados resultado = buscadorDuplicados.ejecutar(config);
            mostrarResultadosDuplicados(resultado);
        } catch (IllegalArgumentException excepcion) {
            System.err.println("Error: " + excepcion.getMessage());
        }
    }

    public void iniciar() {
        try (Scanner entrada = new Scanner(System.in, obtenerCharsetConsola())) {
            boolean salir = false;

            while (!salir) {
                mostrarMenu();

                // Corta el ciclo si se cerro la entrada (Ctrl+D en Linux/macOS o Ctrl+Z en
                // Windows)
                if (!entrada.hasNextLine()) {
                    break;
                }
                String opcion = entrada.nextLine().trim();

                switch (opcion) {
                    case "1" -> ejecutarBusqueda(entrada);
                    case "2" -> ejecutarBusquedaDuplicados(entrada);
                    case "0" -> salir = true;
                    default -> System.out.println("Opcion no valida. Elige 1, 2 o 0.");
                }
            }

            System.out.println("Programa finalizado.");
        }
    }
}

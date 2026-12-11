import buscadorArchivo.BuscadorLocalTest;
import buscadorArchivo.FiltroRutasBusquedaTest;
import buscadorDuplicados.BuscadorDuplicadosTest;
import buscadorDuplicados.CalculadorHashTest;
import buscadorDuplicados.ConfiguracionDuplicadosTest;
import buscadorDuplicados.FiltroExclusionesTest;
import buscadorDuplicados.FirmaHashTest;
import buscadorDuplicados.HiloRecolectorTamanoTest;
import menu.MenuTest;
import motor.HiloExploradorBaseTest;
import motor.SupervisorExploracionTest;
import motor.ValidadorRutaTest;
import soporte.Pruebas;

/** Punto de entrada de la suite automatizada de TidyDesk. */
public final class EjecutorPruebas {

    private EjecutorPruebas() {
    }

    public static void main(String[] args) {
        ValidadorRutaTest.ejecutarTodas();
        HiloExploradorBaseTest.ejecutarTodas();
        SupervisorExploracionTest.ejecutarTodas();
        FiltroRutasBusquedaTest.ejecutarTodas();
        BuscadorLocalTest.ejecutarTodas();
        ConfiguracionDuplicadosTest.ejecutarTodas();
        FiltroExclusionesTest.ejecutarTodas();
        HiloRecolectorTamanoTest.ejecutarTodas();
        FirmaHashTest.ejecutarTodas();
        CalculadorHashTest.ejecutarTodas();
        BuscadorDuplicadosTest.ejecutarTodas();
        MenuTest.ejecutarTodas();

        System.out.println();
        System.out.printf("Resumen: %d ejecutadas, %d fallidas.%n",
                Pruebas.totalEjecutadas(), Pruebas.totalFallidas());
        if (Pruebas.totalFallidas() > 0) {
            System.exit(1);
        }
    }
}

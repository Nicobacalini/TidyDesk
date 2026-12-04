# 1. Arquitectura de Software y Patrones de Diseño

## Índice de Contenidos

1. [Patrones de Diseño y Filosofía Arquitectónica](#1-patrones-de-diseño-y-filosofía-arquitectónica)
   - [A. Template Method (`HiloExploradorBase`)](#a-template-method-hiloexploradorbase--patrón-de-comportamiento-ocp--lsp)
   - [B. Facade (Fachada) y Desacoplamiento con `record` de Resultados](#b-facade-fachada-y-desacoplamiento-con-record-de-resultados)
   - [C. Mediator (Mediador) y Orquestación por Fábrica (`SupervisorExploracion`)](#c-mediator-mediador-y-orquestación-por-fábrica-supervisorexploracion)
   - [D. El Patrón Blackboard frente a Map-Reduce Confinado al Hilo](#d-el-patrón-blackboard-frente-a-map-reduce-confinado-al-hilo)
   - [E. Pipeline por Etapas, Políticas de Exclusión y Value Object (`FirmaHash`)](#e-pipeline-por-etapas-políticas-de-exclusión-y-value-object-firmahash)
2. [Clases, Responsabilidades y Modificadores (UML)](#2-clases-responsabilidades-y-modificadores-uml)

---

## 1. Patrones de Diseño y Filosofía Arquitectónica

Siguiendo el principio de diseño de Alexander Shvets (*Dive Into Design Patterns* / *Refactoring.Guru*), la arquitectura **separa lo que permanece igual de lo que varía**:

* **Lo que permanece igual (`motor`)**: El recorrido concurrente en *streaming* con NIO.2, la lectura única de atributos por entrada (`NOFOLLOW_LINKS`), el filtrado de enlaces simbólicos y rutas virtuales del sistema operativo, el robo de trabajo entre hilos y la sincronización segura de arranque/parada.
* **Lo que varía (`buscadorArchivo`, `buscadorDuplicados`)**: Qué subcarpetas de ruido podar y qué hacer con cada archivo visitado (comparar su nombre en memoria o integrarlo en un embudo de tamaños y hashes criptográficos).

---

### A. Template Method (`HiloExploradorBase`) — *Patrón de Comportamiento (OCP / LSP)*

* **Problema**: Replicar la lógica de navegación DFS, control de errores de E/S y coordinación entre hilos en cada herramienta sería propenso a condiciones de carrera y ciclos por enlaces simbólicos.
* **Solución**:
  * `HiloExploradorBase` implementa `Runnable` y congela el esqueleto de ejecución declarando `public final void run()`. El modificador `final` garantiza que ninguna subclase pueda alterar por error el recorrido, el robo de trabajo ni el protocolo de parada.
  * Toda la navegación de carpetas queda encapsulada en el método privado `procesarDirectorio(Path dir)`.
  * Siguiendo el **Principio de Hollywood** ("no nos llames, nosotros te llamaremos") y cumpliendo con **Abierto/Cerrado (OCP)** y **Sustitución de Liskov (LSP)**, el motor expone cinco *hooks* protegidos con implementación por defecto:
    ```java
    protected void procesarArchivo(Path archivo) {}
    protected boolean debeExplorarDirectorio(Path directorio) { return true; }
    protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) { procesarArchivo(archivo); }
    protected void procesarEnlaceSimbolico(Path enlace, BasicFileAttributes attrs) {}
    protected void alFinalizarDirectorio(Path directorio, int subdirectoriosApilados,
            int archivosRegulares, int entradasOmitidas) {}
    ```
  * **Especialización sin acoplamiento ni *syscalls* redundantes**:
    * `HiloTrabajadorBuscador` sobrescribe `debeExplorarDirectorio(Path)` (poda opcional con `FiltroRutasBusqueda`) y `procesarArchivo(Path)` para comparar nombres.
    * `HiloRecolectorTamano` sobrescribe `debeExplorarDirectorio(Path)` (`FiltroExclusiones`) y la sobrecarga `procesarArchivo(Path, BasicFileAttributes)` para reutilizar `attrs.size()` y `attrs.fileKey()` ya obtenidos por el motor en la única llamada `Files.readAttributes`.
    * `debeExplorarDirectorio` se evalúa únicamente antes de apilar subcarpetas hijas (`colaLocal.push(entrada)`), garantizando que la carpeta raíz elegida explícitamente por el usuario siempre sea explorada aunque su nombre coincida con una regla de exclusión.

---

### B. Facade (Fachada) y Desacoplamiento con `record` de Resultados

* **El problema que quise evitar**: Permitir que `Menu` validara rutas, consultara núcleos (`availableProcessors()`), instanciara al supervisor, a los filtros o al `ExecutorService` de hashing, y sincronizara arreglos de `Thread` con `join()` habría acoplado la interfaz de consola al motor concurrente.
* **Mi decisión (`BuscadorLocal` y `BuscadorDuplicados` + `records` de configuración y salida)**: Cada caso de uso expone una fachada limpia que encapsula la concurrencia y no imprime ni lee de consola (`System.out` / `System.err`):
  ```java
  ResultadoBusqueda resultado = buscador.ejecutar(nombreArchivo, rutaInicial, excluirRuido);
  ResultadoDuplicados duplicados = buscadorDuplicados.ejecutar(config);
  ```
  Además, `BuscadorDuplicados` desacopla la recolección del cálculo criptográfico mediante `ejecutarDesdeCandidatos(...)`, permitiendo verificar y reutilizar las Etapas 2 y 3 directamente sobre un mapa de tamaños precalculado sin volver a recorrer el disco.
* **¿Por qué uso `record` (`ResultadoBusqueda`, `ConfiguracionDuplicados`, `GrupoDuplicados`, `ResultadoDuplicados`)?**:
  * Empaquetan parámetros validados, métricas del embudo, bytes recuperables, duración, omisiones y estado de aborto en portadores de datos inmutables con campos `final`.
  * En `ConfiguracionDuplicados` y `GrupoDuplicados`, los constructores compactos validan invariantes de dominio (`rutaInicial != null`, `tamanoMinimoBytes >= 1`, `hilosLecturaIo >= 1`, `rutas.size() >= 2`) en el momento de construir el objeto, mientras que `ResultadoDuplicados` normaliza la lista `grupos` a una copia inmutable (`List.copyOf`). Así `Menu.java` (o cualquier futura interfaz gráfica) solo formatea datos ya validados.

---

### C. Mediator (Mediador) y Orquestación por Fábrica (`SupervisorExploracion`)

* **El problema que quise evitar**: Si los $N$ hilos trabajadores tuvieran que comunicarse directamente entre sí para coordinar el robo de tareas y saber quién está activo o dormido, se generaría una red de referencias cruzadas propensa a carreras de datos y bloqueos mutuos.
* **Cómo lo implementé (`SupervisorExploracion`)**: Actúa como una mesa central con una bandeja (`Deque<Path>`) por trabajador:
  * Guarda las colas de todos los hilos (`colasDeHilos`), lleva la cuenta atómica de ociosidad (`hilosSinTrabajo`) y centraliza en `ejecutarConTrabajadores(Path rutaInicial, IntFunction<T> fabrica)` el encolado raíz, la creación tipada de trabajadores mediante una fábrica funcional, el nombrado diagnóstico de hilos (`<ClaseTrabajador>-<i+1>`), la espera `join()` y el corte cooperativo ante interrupción (`abortar()`).
  * Cada trabajador opera únicamente sobre su propia `colaLocal` y, cuando se vacía, solicita trabajo al mediador (`robarCarpeta(indiceCola)`).
* **El resultado**: Como `SupervisorExploracion` es un objeto compartido pasivo y no un hilo aparte, `robarCarpeta` corre directamente sobre el hilo solicitante sin cambios de contexto extra. *(Ver mecánica en [02_Diseño_decisiones_de_concurrencia_y_trabajo.md](02_Diseño_decisiones_de_concurrencia_y_trabajo.md#1-cómo-diseñé-el-rol-del-supervisor-frente-a-los-hilos-trabajadores) y espera pasiva en [03_decisiones_de_opti_SO_cache_Concurrencia.md](03_decisiones_de_opti_SO_cache_Concurrencia.md#c-espera-pasiva-y-sincronización-con-monitor-en-supervisorexploracion))*.

---

### D. El Patrón Blackboard frente a Map-Reduce Confinado al Hilo

* **Inspiración y criterio arquitectónico**: La idea inicial proviene de sistemas donde múltiples agentes colaboran sobre una pizarra común desacoplada (ver [este análisis de sistemas multiagente](https://youtu.be/FX9jOY8VJ18?t=308&si=Dwp91sYMyETxC_FW)). Al incorporar el buscador de duplicados, contrasté la frecuencia de escritura de ambos problemas para elegir el modelo de recolección óptimo en cada caso:
  * **Escrituras escasas → *Blackboard* compartido (`TableroBusqueda` en `buscadorArchivo`)**: Al buscar un nombre puntual, las coincidencias son pocas. Todos los `HiloTrabajadorBuscador` reciben una referencia compartida al mismo `TableroBusqueda` en el Heap y registran hallazgos sobre una `ConcurrentLinkedQueue<String>` libre de bloqueos.
  * **Escrituras masivas → Confinamiento por hilo + reducción post-`join` (`HiloRecolectorTamano` en `buscadorDuplicados`)**: En Etapa 1 cada archivo válido del disco debe clasificarse por tamaño. Escribir cientos de miles de entradas en un mapa concurrente global provocaría invalidación continua de líneas de caché entre núcleos. Por eso cada `HiloRecolectorTamano` acumula candidatos en su propio `HashMap<Long, List<CandidatoArchivo>>` privado (cero *locks* y cero operaciones CAS) y `HiloRecolectorTamano.fusionarCandidatos(...)` reduce los mapas en un único hilo recién después de `join()`.
* **Inmutabilidad defensiva de las colecciones de salida**:
  * `TableroBusqueda.getRutasEncontradas()` y el constructor compacto de `ResultadoDuplicados` aplican `List.copyOf(...)`, materializando una copia inmutable independiente en memoria contigua ($\mathcal{O}(1)$ en consulta de tamaño, sin vistas vivas sobre colas mutables).
  * El constructor compacto de `GrupoDuplicados` ordena lexicográficamente las rutas y materializa una lista inmodificable mediante `.stream().sorted(Comparator.comparing(Path::toString)).toList()`, garantizando orden determinista en reportes y pruebas sin importar el orden en que terminaron los hilos.

---

### E. Pipeline por Etapas, Políticas de Exclusión y Value Object (`FirmaHash`)

El paquete `buscadorDuplicados` descompone la detección por contenido en colaboradores cohesivos con responsabilidad única (**SRP**):

| Colaborador | Rol arquitectónico | Por qué está separado |
| :--- | :--- | :--- |
| **`BuscadorDuplicados` (Pipeline / Embudo)** | Orquesta secuencialmente Etapa 1 (tamaño), Etapa 2 (hash parcial) y Etapa 3 (`SHA-256` completo) con corte temprano si hubo aborto. | Separa la coordinación del ciclo de vida (`SupervisorExploracion` y `ExecutorService` de E/S) de los algoritmos de filtrado y hashing. |
| **`FiltroRutasBusqueda` y `FiltroExclusiones` (Objetos de Política)** | Encapsulan en conjuntos inmutables $\mathcal{O}(1)$ qué directorios y archivos omitir según el caso de uso. | La búsqueda por nombre conserva accesibles `~/.config`, `/mnt` o `C:\Windows`; la detección de duplicados aplica una política más estricta que poda *dotfiles* directos en `user.home`, `AppData`, `Library`, *bundles* `.app`, temporales y *placeholders* en la nube. |
| **`CalculadorHash` (Servicio Criptográfico sin Estado Compartido)** | Ejecuta lecturas posicionales (`FileChannel`) y *streaming* (`InputStream`) reutilizando buffers por `ThreadLocal`. | Aísla los detalles de bajo nivel de NIO.2, `MessageDigest` y detección de archivos mutados en vuelo respecto de la planificación de tareas. |
| **`FirmaHash` (*Value Object* Inmutable)** | Envuelve una copia defensiva del `byte[]` del digest con `hashCode` precalculado y `equals` por contenido (`Arrays.equals`). | Evita convertir decenas de miles de hashes intermedios de Etapa 2/3 a `String` hexadecimal en el Heap; `aHexadecimal()` (`HexFormat`) solo se invoca para los grupos duplicados finales. |

---

## 2. Clases, Responsabilidades y Modificadores (UML)

### Diagrama de Clases Actualizado (Arquitectura Completa)

```mermaid
classDiagram
    direction TB

    class Main {
        +main(String[] args)$ void
    }

    namespace menu {
        class Menu {
            ~int MAX_GRUPOS_MOSTRADOS$
            -BuscadorLocal buscador
            -BuscadorDuplicados buscadorDuplicados
            +Menu()
            +iniciar() void
            ~formatearBytes(long bytes)$ String
        }
    }

    namespace motor {
        class HiloExploradorBase {
            <<abstract>>
            #SupervisorExploracion supervisor
            -int indiceCola
            -Deque~Path~ colaLocal
            +HiloExploradorBase(SupervisorExploracion)
            +run() void
            #debeExplorarDirectorio(Path) boolean
            #procesarArchivo(Path) void
            #procesarArchivo(Path, BasicFileAttributes) void
            #procesarEnlaceSimbolico(Path, BasicFileAttributes) void
            #alFinalizarDirectorio(Path, int, int, int) void
            ~esRutaSistemaExcluida(Path, String)$ boolean
        }

        class SupervisorExploracion {
            -Deque~Path~[] colasDeHilos
            -AtomicInteger hilosSinTrabajo
            -AtomicInteger carpetasInaccesibles
            -boolean finalizado
            -boolean abortado
            -Object monitor
            +SupervisorExploracion(int totalHilos)
            +ejecutarConTrabajadores(Path, IntFunction~T~) List~T~
            +robarCarpeta(int indiceLadron) Path
            +abortar() void
            +estaFinalizado() boolean
            +huboAborto() boolean
        }

        class ValidadorRuta {
            -ValidadorRuta()
            +validarCarpeta(String ruta)$ Path
            +obtenerUserHomeValido()$ Optional~Path~
        }
    }

    namespace buscadorArchivo {
        class BuscadorLocal {
            +ejecutar(String, String) ResultadoBusqueda
            +ejecutar(String, String, boolean) ResultadoBusqueda
        }
        class FiltroRutasBusqueda {
            +FiltroRutasBusqueda(boolean)
            +sinExclusiones()$ FiltroRutasBusqueda
            +esCarpetaExcluida(Path) boolean
        }
        class HiloTrabajadorBuscador {
            -TableroBusqueda tablero
            -String nombreObjetivo
            -FiltroRutasBusqueda filtro
            #debeExplorarDirectorio(Path) boolean
            #procesarArchivo(Path) void
        }
        class TableroBusqueda {
            -String nombreObjetivo
            -Queue~String~ rutasEncontradas
            +registrarHallazgo(Path) void
            +getRutasEncontradas() Collection~String~
        }
        class ResultadoBusqueda {
            <<record>>
            +Collection~String~ rutasEncontradas
            +long duracionMs
            +boolean abortado
            +int carpetasInaccesibles
        }
    }

    namespace buscadorDuplicados {
        class BuscadorDuplicados {
            +ejecutar(ConfiguracionDuplicados) ResultadoDuplicados
            +ejecutarDesdeCandidatos(ConfiguracionDuplicados, Map, long, int) ResultadoDuplicados
        }
        class ConfiguracionDuplicados {
            <<record>>
            +Path rutaInicial
            +long tamanoMinimoBytes
            +boolean excluirCarpetasRuido
            +int hilosLecturaIo
            +porDefecto()$ ConfiguracionDuplicados
            +paraRuta(String, boolean)$ ConfiguracionDuplicados
        }
        class FiltroExclusiones {
            +FiltroExclusiones(ConfiguracionDuplicados)
            +FiltroExclusiones(long, boolean, Optional~Path~)
            +esCarpetaExcluida(Path) boolean
            +esArchivoExcluido(Path, BasicFileAttributes) boolean
            +esPlaceholderNube(Path) boolean
        }
        class HiloRecolectorTamano {
            -FiltroExclusiones filtro
            -Map~Long, List~ candidatosPorTamano
            #debeExplorarDirectorio(Path) boolean
            #procesarArchivo(Path, BasicFileAttributes) void
            +fusionarCandidatos(List, FiltroExclusiones)$ Map~Long, List~
        }
        class CalculadorHash {
            +calcularHashParcial(Path, long)$ Optional~FirmaHash~
            +calcularHashCompleto(Path, long)$ Optional~FirmaHash~
            +limpiarRecursosHilo()$ void
        }
        class FirmaHash {
            -byte[] bytes
            -int hashPrecalculado
            +aHexadecimal() String
        }
        class GrupoDuplicados {
            <<record>>
            +long tamanoBytes
            +String hashSha256Hex
            +List~Path~ rutas
            +espacioRecuperableBytes() long
        }
        class ResultadoDuplicados {
            <<record>>
            +List~GrupoDuplicados~ grupos
            +long archivosEscaneados
            +long candidatosPorTamano
            +long candidatosEtapa2
            +long candidatosEtapa3
            +long archivosOmitidos
            +int carpetasInaccesibles
            +long bytesRecuperablesTotales
            +long duracionMs
            +boolean abortado
        }
    }

    Main --> Menu : inicia
    Menu --> BuscadorLocal : usa
    Menu --> BuscadorDuplicados : usa
    BuscadorLocal --> SupervisorExploracion : orquesta
    BuscadorLocal --> ValidadorRuta : valida
    BuscadorLocal --> HiloTrabajadorBuscador : crea N
    BuscadorLocal --> TableroBusqueda : crea
    BuscadorLocal --> FiltroRutasBusqueda : configura
    BuscadorLocal --> ResultadoBusqueda : retorna
    HiloTrabajadorBuscador --|> HiloExploradorBase
    HiloTrabajadorBuscador --> TableroBusqueda : escribe
    HiloTrabajadorBuscador --> FiltroRutasBusqueda : consulta
    HiloExploradorBase --> SupervisorExploracion : coordina y roba
    BuscadorDuplicados --> SupervisorExploracion : Etapa 1
    BuscadorDuplicados --> ValidadorRuta : valida
    BuscadorDuplicados --> HiloRecolectorTamano : crea N
    BuscadorDuplicados --> FiltroExclusiones : configura
    BuscadorDuplicados --> CalculadorHash : Etapas 2 y 3
    BuscadorDuplicados --> ResultadoDuplicados : retorna
    ResultadoDuplicados *-- GrupoDuplicados
    CalculadorHash --> FirmaHash : produce
    HiloRecolectorTamano --|> HiloExploradorBase
    HiloRecolectorTamano --> FiltroExclusiones : consulta
```

> *Nota: el diagrama Mermaid superior refleja los 18 tipos actuales de producción (`Main`, `menu`, `motor`, `buscadorArchivo` y `buscadorDuplicados`).*

### Decisiones de Encapsulamiento, Inmutabilidad y Sincronización en las Clases

* **Clases cerradas a herencia accidental (`final`) y utilidades estáticas**: `ValidadorRuta` y `CalculadorHash` tienen constructor `private` y son `final`; del mismo modo, `FiltroRutasBusqueda`, `FiltroExclusiones`, `HiloRecolectorTamano`, `FirmaHash`, `BuscadorDuplicados` y todos los `record` son `final`, acotando la jerarquía polimórfica exclusivamente a `HiloExploradorBase`.
* **Publicación segura e inmutabilidad (`final`)**: `supervisor`, `tablero`, `nombreObjetivo`, `filtro`, `colaLocal`, `colasDeHilos`, `monitor`, `bytes` y `hashPrecalculado` son `private final` (o `protected final`), garantizando que ningún hilo observe referencias parcialmente inicializadas.
* **Patrón *Private Lock Object* (`private final Object monitor = new Object()`)**: El bloqueo para suspender y despertar hilos ociosos se acota a un objeto `monitor` privado en lugar de usar `synchronized (this)`. Esto impide que código externo adquiera accidentalmente el cerrojo del supervisor y bloquee la coordinación.
* **Visibilidad sin cerrojos (`volatile boolean`)**: `finalizado` y `abortado` en `SupervisorExploracion` comunican el corte global al instante en todos los núcleos sin adquirir monitores, mientras que `vistaDosSoportada` en `FiltroExclusiones` desactiva en una lectura volátil las consultas `dos:attributes` si el sistema de archivos no las soporta (ver detalle en [03_decisiones_de_opti_SO_cache_Concurrencia.md](03_decisiones_de_opti_SO_cache_Concurrencia.md#d-visibilidad-con-volatile)).

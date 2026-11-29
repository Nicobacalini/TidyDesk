# 1. Arquitectura de Software y Patrones de Diseño

## Índice de Contenidos

1. [Patrones de Diseño y Filosofía Arquitectónica](#1-patrones-de-diseño-y-filosofía-arquitectónica)
2. [Clases, Responsabilidades y Modificadores (UML)](#2-clases-responsabilidades-y-modificadores-uml)

---

## 1. Patrones de Diseño y Filosofía Arquitectónica

Siguiendo el principio de diseño de Alexander Shvets (*Dive Into Design Patterns* / *Refactoring.Guru*), la arquitectura **separa lo que permanece igual de lo que varía**:

* **Lo que permanece igual**: El recorrido concurrente en *streaming* con NIO.2, la lectura única de atributos por entrada, el filtrado de enlaces simbólicos y rutas virtuales del sistema operativo, y el robo de trabajo entre hilos.
* **Lo que varía**: Qué subcarpetas podar y qué hacer con cada archivo encontrado (buscar por nombre, detectar duplicados por hash, clasificar por extensión, auditar tamaños, etc.).

---

### A. Template Method (`HiloExploradorBase`) — *Patrón de Comportamiento (OCP / LSP)*

* **Problema**: Replicar la lógica de navegación DFS, control de errores y coordinación entre hilos en cada nueva herramienta sería complicado y propenso a condiciones de carrera.
* **Solución**:
  * `HiloExploradorBase` implementa `Runnable` y congela el esqueleto de ejecución declarando `public final void run()`. El modificador `final` garantiza que ninguna subclase pueda alterar por error el recorrido, el robo de trabajo ni el protocolo de parada.
  * Toda la navegación de carpetas queda encapsulada en el método privado `procesarDirectorio(Path dir)`.
  * Siguiendo el **Principio de Hollywood** ("no nos llames, nosotros te llamaremos") y cumpliendo con **Abierto/Cerrado (OCP)** y **Sustitución de Liskov (LSP)**, el motor está cerrado a la modificación pero abierto a que cualquier subclase sobrescriba únicamente los *hooks* protegidos que necesite:
    ```java
    protected void procesarArchivo(Path archivo) {}
    protected boolean debeExplorarDirectorio(Path directorio) { return true; }
    protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) { procesarArchivo(archivo); }
    protected void procesarEnlaceSimbolico(Path enlace, BasicFileAttributes attrs) {}
    protected void alFinalizarDirectorio(Path directorio, int subdirectoriosApilados,
            int archivosRegulares, int entradasOmitidas) {}
    ```
    * Ninguna subclase controla el recorrido ni invoca `run()` o `procesarDirectorio()`: `HiloTrabajadorBuscador` sobrescribe `debeExplorarDirectorio(Path)` (poda opcional con `FiltroRutasBusqueda`) y `procesarArchivo(Path)`, mientras que `HiloRecolectorTamano` sobrescribe `debeExplorarDirectorio(Path)` (`FiltroExclusiones`) y `procesarArchivo(Path, BasicFileAttributes)` para aprovechar `attrs.size()` y `attrs.fileKey()` sin emitir *syscalls* extra.

---

### B. Facade (Fachada) y Desacoplamiento con `record` de Resultados

* **El problema que quise evitar**: Permitir que `Menu` validara rutas, consultara núcleos (`availableProcessors()`), instanciara al supervisor, a los filtros o a los pools de hashing, y sincronizara el arreglo de `Thread` con `join()` habría acoplado la interfaz de usuario al motor concurrente.
* **Mi decisión (`BuscadorLocal` y `BuscadorDuplicados` + `records` de salida)**: Cada caso de uso expone una fachada limpia que delega el ciclo de vida de exploración en `SupervisorExploracion.ejecutarConTrabajadores(...)` y no imprime ni lee de consola (`System.out` / `System.err`):
  ```java
  ResultadoBusqueda resultado = buscador.ejecutar(nombreArchivo, rutaInicial, excluirRuido);
  ResultadoDuplicados duplicados = buscadorDuplicados.ejecutar(config);
  ```
* **¿Por qué retorno `record` (`ResultadoBusqueda`, `ResultadoDuplicados`, `GrupoDuplicados`, `ConfiguracionDuplicados`)?**: Empaquetan resultados, métricas del embudo, duración, estado de aborto y carpetas inaccesibles en clases inmutables con campos `final` (sin escribir *getters*, `equals`, `hashCode` ni `toString` a mano; la inmutabilidad real de las colecciones se detalla en la [sección 1.D](#d-el-patrón-blackboard-tablón-compartido--arquitectura-de-sistemas-concurrentes)). Así las fachadas no imprimen nada y `Menu.java` (o cualquier futura GUI) se encarga de presentar el resultado.

---

### C. Mediator (Mediador) — *Patrón de Comportamiento (SRP / DI)*

* **El problema que quise evitar**: Si los $N$ hilos trabajadores tuvieran que comunicarse directamente entre sí para coordinar el robo de tareas y ver quién está activo o dormido, se generaría caos de conexiones cruzadas. Esto también aumentaría el riesgo de condiciones de carrera y bloqueos mutuos.
* **Cómo lo implementé (`SupervisorExploracion`)**: Lo pensé como una mesa central con una bandeja para cada empleado: `SupervisorExploracion` (inyectado por constructor mediante **Inyección de Dependencias**) guarda las colas de todos los hilos (`colasDeHilos`), lleva la cuenta de cuántos hilos están sin trabajo (`hilosSinTrabajo`) y centraliza en `ejecutarConTrabajadores(rutaInicial, fabrica)` el encolado inicial, el arranque de hilos, la espera `join()` y el corte cooperativo ante interrupción (`abortar()`). Cada trabajador solo toca su propia bandeja (`colaLocal`), y si se queda sin trabajo no habla con ningún compañero, le pide una carpeta al supervisor (`robarCarpeta`) y este se encarga de buscarla en otra cola.
* **El resultado**: Como `SupervisorExploracion` es un objeto compartido pasivo y no un hilo aparte, `robarCarpeta(indiceCola)` corre directamente sobre el mismo hilo que pidió trabajo sin incurrir en cambios de contexto adicionales. *(Ver la mecánica del robo en [02_Diseño_decisiones_de_concurrencia_y_trabajo.md](02_Diseño_decisiones_de_concurrencia_y_trabajo.md#1-cómo-diseñé-el-rol-del-supervisor-frente-a-los-hilos-trabajadores), y su espera pasiva en [03_decisiones_de_opti_SO_cache_Concurrencia.md](03_decisiones_de_opti_SO_cache_Concurrencia.md#c-espera-pasiva-y-sincronización-con-monitor-en-supervisorexploracion))*.

---

### D. El Patrón Blackboard (Tablón Compartido) — *Arquitectura de Sistemas Concurrentes*

* **Inspiración y concepto**: Tomé esta idea a partir de la arquitectura donde múltiples agentes colaboran a través de una pizarra compartida (ver en [este análisis de sistemas multiagente](https://youtu.be/FX9jOY8VJ18?t=308&si=Dwp91sYMyETxC_FW)). Lo relacioné con que múltiples trabajadores independientes leen o registran sus avances en un espacio común desacoplado.
* **Aplicación en TidyDesk (`TableroBusqueda` frente a mapas locales en `HiloRecolectorTamano`)**:
  * En `buscadorArchivo`, donde las coincidencias puntuales son pocas, `TableroBusqueda` (inyectado por constructor en cada `HiloTrabajadorBuscador` como referencia compartida en el Heap, similar a un `Arc<T>` en Rust o `std::shared_ptr<T>` en C++ pero gestionada por el GC) actúa como tablero central sobre una `ConcurrentLinkedQueue<String>` (`rutasEncontradas`).
  * En cambio, en `buscadorDuplicados`, donde Etapa 1 evalúa todos los archivos del árbol, escribir en una estructura global causaría contención de caché; por eso `HiloRecolectorTamano` agrupa tamaños en un `HashMap` 100 % local al hilo y `BuscadorDuplicados` fusiona los mapas recién tras el `join()`.
* **Por qué devuelvo `List.copyOf()` al terminar**: Una vez que finalizan todos los hilos (`join()`), tanto `TableroBusqueda.getRutasEncontradas()` como `GrupoDuplicados` devuelven `List.copyOf(...)` en lugar de exponer colecciones mutables o usar `Collections.unmodifiableCollection()`, creando una copia inmutable e independiente en memoria contigua que permite consultar el tamaño en $\mathcal{O}(1)$ y comparar los elementos por su contenido.

---

## 2. Clases, Responsabilidades y Modificadores (UML)

![Diagrama UML de clases de TidyDesk](UML.png)

> *Nota: el diagrama `UML.png` representa el núcleo `motor` junto con la especialización inicial `buscadorArchivo`. El paquete `buscadorDuplicados` reutiliza exactamente el mismo contrato de `HiloExploradorBase` y `SupervisorExploracion` sin acoplamiento cruzado.*

### Decisiones de Encapsulamiento, Inmutabilidad y Sincronización en las Clases

* **Publicación segura e inmutabilidad (`final`)**: `supervisor`, `tablero`, `nombreObjetivo`, `filtro`, `colaLocal`, `colasDeHilos`, `monitor` son `private final` (o `protected final`), garantizando que una vez construidos ningún hilo pueda reasignarlos ni observar referencias parcialmente inicializadas.
* **Patrón *Private Lock Object* (`private final Object monitor = new Object()`)**: El bloqueo para suspender y despertar hilos ociosos se acota a un objeto `monitor` privado en lugar de usar `synchronized (this)`. Esto impide que código externo adquiera accidentalmente el cerrojo del supervisor y bloquee la coordinación.
* **Visibilidad sin cerrojos (`volatile boolean finalizado`, `abortado`)**: Garantiza que el corte global sea visible al instante en todos los núcleos sin adquirir monitores (ver detalle de barreras de memoria en [03_decisiones_de_opti_SO_cache_Concurrencia.md](03_decisiones_de_opti_SO_cache_Concurrencia.md#d-visibilidad-con-volatile)).

---

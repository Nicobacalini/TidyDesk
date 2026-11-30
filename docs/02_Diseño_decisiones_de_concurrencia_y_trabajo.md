# 2. Diseño, Decisiones de Concurrencia y Work-Stealing

## Índice de Contenidos

1. [Cómo diseñé el rol del Supervisor frente a los Hilos Trabajadores](#1-cómo-diseñé-el-rol-del-supervisor-frente-a-los-hilos-trabajadores)
2. [Modelo de Memoria: Heap vs. Stack, Referencias y Confinamiento por Hilo](#2-modelo-de-memoria-heap-vs-stack-referencias-y-confinamiento-por-hilo)
3. [Resumen de Estructuras de Datos y por qué las elegí](#3-resumen-de-estructuras-de-datos-y-por-qué-las-elegí)
4. [Algoritmos y Geometría del Disco: ¿Por qué DFS (Pila) y Deque de Doble Punta?](#4-algoritmos-y-geometría-del-disco-por-qué-dfs-pila-y-deque-de-doble-punta)
5. [Sincronización de Etapas: `join()`, Robo de Trabajo y Pool de Hashing](#5-sincronización-de-etapas-join-robo-de-trabajo-y-pool-de-hashing)

---

## 1. Cómo diseñé el rol del Supervisor frente a los Hilos Trabajadores

Para modelar la exploración pensé en un capataz y obreros con mochilas de doble punta:
* **Los Hilos Trabajadores (`HiloTrabajadorBuscador` y `HiloRecolectorTamano`)** abren carpetas en el disco y operan (insertan y extraen) por **ARRIBA** de su mochila (`push` / `pollFirst`), limitando el acceso al extremo inferior a la inspección de solo lectura `peekLast()`.
* **El Supervisor (`SupervisorExploracion`)** conoce todas las mochilas (`colasDeHilos`), coordina el robo por **ABAJO** (`pollLast`) cuando un obrero se queda sin trabajo y decreta el fin (`finalizado = true`) cuando todos están ociosos.

### Matriz de Distribución de Responsabilidades

| Responsabilidad en el Código | Trabajador | Supervisor | Por qué lo diseñé así |
| :--- | :---: | :---: | :--- |
| **Lectura física del disco (`newDirectoryStream` + `readAttributes`)** | **SÍ** | NO | Como el acceso a metadatos es intensivo en E/S, los $N$ hilos ejecutan las *syscalls* en paralelo. |
| **Ignorar symlinks (`isSymbolicLink()`), especiales (`isOther()`) y rutas virtuales** | **SÍ** | NO | Se filtra localmente en cada hilo antes de apilar (`push`) para evitar ciclos infinitos o nodos inútiles en las colas. |
| **Podar subcarpetas de ruido (`debeExplorarDirectorio`)** | **SÍ** | NO | Cada especialización consulta su filtro inmutable en $\mathcal{O}(1)$ antes de apilar subdirectorios hijos. |
| **Lógica de dominio por archivo (`equalsIgnoreCase` o registro por tamaño)** | **SÍ** | NO | Aísla qué se hace con cada archivo regular dentro de la subclase concreta. |
| **Trabajar por arriba de su cola (`push` / `pollFirst`)** | **SÍ** | NO | Operación sin bloqueos $\mathcal{O}(1)$ que preserva el recorrido DFS y mantiene calientes las líneas de caché L1/L2 del núcleo. |
| **Robar por abajo de otra cola (`pollLast`)** | *Solicita* | **Ejecuta** | El supervisor busca una carpeta en el fondo de las colas vecinas y la entrega al hilo ocioso (corriendo sobre ese mismo hilo, sin frenar a los demás). |
| **Monitorear ociosidad (`hilosSinTrabajo`)** | *Consulta* | **SÍ** | El supervisor centraliza el conteo atómico (`AtomicInteger`) y el trabajador consulta `hayHilosSinTrabajo()` para decidir cuándo emitir avisos. |
| **Orquestar arranque, `join()` y decretar el fin global** | *Consulta* | **Decide** | `ejecutarConTrabajadores` gestiona el ciclo de vida completo y solo el supervisor posee la visión global para confirmar `todosOciosos()` o ejecutar `abortar()`. |

---

## 2. Modelo de Memoria: Heap vs. Stack, Referencias y Confinamiento por Hilo

TidyDesk combina tres estrategias distintas de memoria según la tasa de escritura y el tamaño de los datos procesados en cada subsistema:

### A. Escrituras escasas: Referencia compartida en el Heap (`TableroBusqueda`)

En `BuscadorLocal`, donde las coincidencias de nombre suelen ser pocas frente al total de archivos visitados, instancio un único tablero central antes de lanzar los trabajadores:

```java
TableroBusqueda tablero = new TableroBusqueda(archivoBuscado);
FiltroRutasBusqueda filtro = new FiltroRutasBusqueda(excluirCarpetasRuido);
```

```java
public class HiloTrabajadorBuscador extends HiloExploradorBase {
    private final TableroBusqueda tablero;
    private final String nombreObjetivo;
    private final FiltroRutasBusqueda filtro;

    public HiloTrabajadorBuscador(
            SupervisorExploracion supervisor, TableroBusqueda tablero, FiltroRutasBusqueda filtro) {
        super(supervisor);
        this.tablero = Objects.requireNonNull(tablero);    // Referencia compartida al tablero
        this.nombreObjetivo = tablero.getNombreObjetivo(); // Referencia directa al String objetivo
        this.filtro = Objects.requireNonNull(filtro);      // Referencia inmutable al filtro O(1)
    }
}
```

* **Paso de referencias por valor y publicación segura (`private final`)**: Java copia la referencia (no el objeto) al *stack frame* del constructor. Al almacenarla en campos `private final`, el Modelo de Memoria de Java garantiza publicación segura (*safe publication*) hacia todos los núcleos y mantiene vivos `tablero` y `filtro` por alcanzabilidad mientras corren los trabajadores.
* **Cacheo directo de `nombreObjetivo`**: Guardar la referencia directa al `String` inmutable evita invocar `tablero.getNombreObjetivo()` en cada archivo inspeccionado; el hilo solo toca el `TableroBusqueda` compartido cuando encuentra una coincidencia real (`registrarHallazgo`).

### B. Escrituras masivas: Confinamiento al hilo y fusión post-`join` (`HiloRecolectorTamano`)

En la Etapa 1 de `BuscadorDuplicados` el patrón cambia por completo: **todo archivo elegible del árbol** debe clasificarse por tamaño. Si todos los hilos insertaran en un `ConcurrentHashMap` global en cada archivo, competirían constantemente por las mismas cubetas para tamaños frecuentes, invalidando líneas de caché L1/L2 entre núcleos.

* **Acumulación 100 % privada durante el recorrido**: Cada instancia de `HiloRecolectorTamano` mantiene su propio `HashMap<Long, List<CandidatoArchivo>> candidatosPorTamano` y contadores primitivos `long` (`archivosEvaluados`, `archivosDescartados`) sin un solo cerrojo ni operación atómica.
* **Reducción determinista tras `join()` (`fusionarCandidatos`)**: Una vez que `SupervisorExploracion.ejecutarConTrabajadores(...)` completa todos los `join()` (lo que establece una relación *happens-before*), el hilo coordinador fusiona los mapas locales en un único `Map<Long, List<Path>>`. Durante esa fusión:
  1. Deduplica globalmente cualquier `CandidatoArchivo` cuyo `fileKey` (`(dev, ino)` en Linux/macOS) ya haya aparecido en un `HashSet<Object> fileKeysVistas`, incluso si dos trabajadores distintos exploraron las carpetas donde vivían ambos *hard links*.
  2. Filtra *placeholders* en la nube de Windows (`filtro.esPlaceholderNube`) **únicamente** sobre los tamaños que quedaron con `>= 2` rutas candidatas.

### C. Buffers reutilizables con `ThreadLocal` y limpieza explícita (`CalculadorHash`)

Durante las Etapas 2 y 3 de `BuscadorDuplicados`, crear un `byte[65536]`, un `ByteBuffer` y una instancia de `MessageDigest.getInstance("SHA-256")` por cada archivo generaría cientos de megabytes de basura efímera en el Heap.

* **Reutilización por hilo trabajador de E/S**: `CalculadorHash` agrupa en un registro interno `RecursosHilo` el `MessageDigest`, un `ByteBuffer` de `4 KB` y un `byte[]` de `64 KB` dentro de un `ThreadLocal<RecursosHilo>`.
* **Liberación determinista al apagar el pool**: Para no retener memoria tras finalizar la corrida, el `ThreadFactory` de `BuscadorDuplicados` envuelve la ejecución de cada hilo del pool en un bloque `try / finally` que invoca `CalculadorHash.limpiarRecursosHilo()` (`RECURSOS_LOCALES.remove()`) apenas el trabajador termina.

---

## 3. Resumen de Estructuras de Datos y por qué las elegí

| Estructura | Ubicación | Por qué la elegí |
| :--- | :--- | :--- |
| `ConcurrentLinkedDeque<Path>` | `colaLocal` y `colasDeHilos` (`motor`) | Permite que el dueño opere por **arriba** (`push`/`pollFirst`) y los compañeros roben por **abajo** (`pollLast`) sin cerrojos. |
| `Deque<Path>[]` | `SupervisorExploracion` | Arreglo fijo contiguo sin envoltorios extra; inicializado íntegramente con `ConcurrentLinkedDeque<Path>`. |
| `ConcurrentLinkedQueue<String>` | `TableroBusqueda` (`buscadorArchivo`) | Pizarra *lock-free* óptima cuando las coincidencias registradas son escasas frente al total de archivos. |
| `HashMap<Long, List<CandidatoArchivo>>` | `HiloRecolectorTamano` (`buscadorDuplicados`) | Confinado a un solo hilo durante Etapa 1: cero bloqueos y máxima localidad de caché al agrupar miles de archivos. |
| `HashSet<Object>` | `fusionarCandidatos` (`HiloRecolectorTamano`) | Deduplica `attrs.fileKey()` en $\mathcal{O}(1)$ al fusionar los mapas locales tras `join()`. |
| `ExecutorService` fijo + `Future<T>` | `BuscadorDuplicados` (Etapas 2 y 3) | Acota la lectura concurrente de bloques de disco a `min(availableProcessors(), 4)` hilos y permite cancelar lotes en vuelo. |
| `ThreadLocal<RecursosHilo>` | `CalculadorHash` | Reutiliza `MessageDigest` (`SHA-256`), `ByteBuffer` (`4 KB`) y `byte[64 KB]` por hilo del pool sin presión sobre el GC. |
| `FirmaHash` (`byte[]` + `hashPrecalculado`) | Clave de agrupación en Etapas 2 y 3 | Evita alojar objetos `String` hexadecimales intermedios y resuelve `hashCode()` en $\mathcal{O}(1)$ precalculado. |
| `AtomicInteger` / `AtomicLong` | Contadores en `SupervisorExploracion` y `BuscadorDuplicados` | Incrementos atómicos sin `synchronized` para `hilosSinTrabajo`, `carpetasInaccesibles`, secuencia de hilos y `archivosOmitidos`. |
| `volatile boolean` | `finalizado`, `abortado` (`SupervisorExploracion`) y `vistaDosSoportada` (`FiltroExclusiones`) | Visibilidad inmediata entre núcleos para banderas monotónicas de estado sin el peso de un objeto `AtomicBoolean`. |
| `Object` (`monitor` + `ESPERA_POLL_MS = 50`) | `SupervisorExploracion` | Monitor privado usado solo en `wait(50)` / `notifyAll()` para suspender hilos sin trabajo con 0 % de CPU. |
| `Set<Path>` / `Set<String>` inmutables | `HiloExploradorBase`, `FiltroRutasBusqueda`, `FiltroExclusiones` | Tablas hash inmutables (`Set.of` / `Collections.unmodifiableSet`) para poda multiplataforma en $\mathcal{O}(1)$. |

---

## 4. Algoritmos y Geometría del Disco: ¿Por qué DFS (Pila) y Deque de Doble Punta?

### A. La elección de `Deque` (`ConcurrentLinkedDeque`) frente a la clase `Stack`

Al momento de elegir la estructura para las carpetas pendientes, surgió en clase con el profesor la comparación entre `Stack` (sincronizada con un cerrojo global en cada método desde JDK 1.0) y `Deque`. Investigar a fondo la definición de *Double-Ended Queue* (cola de dos puntas) fue el disparador del diseño: al disponer de dos extremos independientes sin cerrojos, no hacía falta una cola central intermedia ni obligar al hilo ocupado a detenerse para repartir trabajo; un extremo queda para el dueño y el opuesto para los ladrones.

### B. Por qué Búsqueda en Profundidad (DFS / Pila) ahorra memoria frente a Anchura (BFS / Cola)

* **El problema de buscar en anchura (BFS / Cola)**: Si un hilo explorara por niveles, debería mantener en memoria todas las subcarpetas de un nivel entero antes de descender al siguiente, haciendo crecer la cola proporcionalmente al ancho máximo del árbol.
* **La ventaja de buscar en profundidad (DFS / Pila)**: Al descender hasta el fondo de una rama y luego retroceder, cada hilo solo conserva en su mochila las subcarpetas hermanas pendientes a lo largo de la rama vertical activa, manteniendo el uso de memoria acotado a la profundidad del árbol sin importar si el disco contiene millones de archivos.

---

## 5. Sincronización de Etapas: `join()`, Robo de Trabajo y Pool de Hashing

### A. Sincronización del Hilo Coordinador (`join`) y Corte Temprano entre Etapas

En `SupervisorExploracion.ejecutarConTrabajadores(rutaInicial, fabrica)` —reutilizado tanto por `BuscadorLocal` como por la Etapa 1 de `BuscadorDuplicados`—, el hilo coordinador espera a que todos los trabajadores terminen antes de leer o fusionar resultados:

```java
boolean interrumpido = false;
for (Thread hilo : hilos) {
    while (true) {
        try {
            hilo.join();
            break;
        } catch (InterruptedException excepcion) {
            if (!interrumpido) {
                interrumpido = true;
                supervisor.abortar();
                for (Thread t : hilos) {
                    t.interrupt();
                }
            }
        }
    }
}
if (interrumpido) {
    Thread.currentThread().interrupt();
}
```

* **¿Por qué es indispensable reintentar `hilo.join()` tras una interrupción?**: Si el hilo coordinador recibe `InterruptedException`, propaga una sola vez `supervisor.abortar()` y `t.interrupt()` a todos los trabajadores, pero permanece en el `while (true)` esperando a que cada hilo muera realmente antes de restaurar `Thread.currentThread().interrupt()`. De lo contrario, los hilos quedarían leyendo el disco en segundo plano tras retornar al menú.
* **Compuerta de aborto antes de hashear en `BuscadorDuplicados`**: Si tras `ejecutarConTrabajadores` se detecta `supervisor.huboAborto()` o `Thread.currentThread().isInterrupted()`, `BuscadorDuplicados.ejecutar` retorna de inmediato un `ResultadoDuplicados` vacío con `abortado = true`, evitando iniciar las Etapas 2 y 3 sobre datos incompletos.

---

### B. Mecánica del Bucle de Exploración (`run`) y Aviso Temprano

Cada hilo ejecuta de forma autónoma su método `run()` consumiendo primero de su propia mochila y saliendo a robar solo cuando se queda vacío:

```java
@Override
public final void run() {
    try {
        while (!supervisor.estaFinalizado()) {
            Path carpeta = colaLocal.pollFirst();
            if (carpeta != null) {
                procesarDirectorio(carpeta);
                continue;
            }

            Path carpetaRobada = supervisor.robarCarpeta(indiceCola);
            if (carpetaRobada != null) {
                procesarDirectorio(carpetaRobada);
            }
        }
    } catch (InterruptedException excepcion) {
        Thread.currentThread().interrupt();
        supervisor.abortar();
    } catch (RuntimeException | Error excepcion) {
        // Fail-fast: evita que los demas hilos esperen indefinidamente si uno falla
        supervisor.abortar();
        throw excepcion;
    }
}
```

Al recorrer una carpeta y apilar nuevas subcarpetas, el motor aplica tres optimizaciones coordinadas:

* **Cancelación rápida (`if (supervisor.estaFinalizado()) return;`)**: Comprobar la bandera `volatile` en cada entrada del `DirectoryStream` permite salir de inmediato del `try-with-resources`, cerrando el descriptor del directorio sin disparar el hook `alFinalizarDirectorio` sobre un listado trunco.
* **Aviso temprano al encontrar carpetas**: En lugar de esperar a terminar un directorio con decenas de miles de entradas, `procesarDirectorio` invoca `supervisor.despertarHilosSinTrabajo()` apenas `colaLocal` acumula al menos dos subcarpetas (`!avisado && supervisor.hayHilosSinTrabajo()`), con una verificación final al cerrar el `DirectoryStream`.
* **Chequeo `peekFirst() != peekLast()` en $\mathcal{O}(1)$**: Como `ConcurrentLinkedDeque.size()` recorre toda la lista en $\mathcal{O}(N)$, comparar ambos extremos permite saber en $\mathcal{O}(1)$ si hay al menos dos carpetas (una para el dueño y otra robable). En el peor caso de carrera benigna, solo produce un `notifyAll()` adicional seguro.

#### En `SupervisorExploracion`: Robo aleatorio desde el fondo (`pollLast`) omitiendo la propia cola

```java
private Path intentarRobarDeCompanero(int indiceLadron) {
    if (totalHilos <= 1) {
        return null;
    }
    int inicio = ThreadLocalRandom.current().nextInt(totalHilos);
    for (int i = 0; i < totalHilos; i++) {
        int idx = (inicio + i) % totalHilos;
        if (idx == indiceLadron) {
            continue;
        }
        Path robada = colasDeHilos[idx].pollLast();
        if (robada != null) {
            return robada;
        }
    }
    return null;
}
```

#### ¿Por qué robar exactamente 1 carpeta por vez (`pollLast()`) en lugar de varias o la mitad?

1. **Evitar acaparar ramas grandes**: En el fondo de la cola están las carpetas más antiguas y cercanas a la raíz, que suelen encabezar subárboles enteros. Robando de a una, varios hilos libres obtienen ramas amplias sin que el primero deje vacíos a los demás.
2. **Particionar a la mitad costaría $\mathcal{O}(N)$**: Contar elementos con `.size()` en una `ConcurrentLinkedDeque` penalizaría cada intento de robo, mientras que `pollLast()` opera en $\mathcal{O}(1)$.
3. **Costo despreciable frente a la E/S**: Extraer una referencia en memoria toma nanosegundos frente a los microsegundos o milisegundos de abrir directorios en disco.

---

### C. Protocolo de Detección de Terminación y Consenso Global

Que la cola local de un hilo se vacíe no implica que la exploración haya terminado: otro hilo puede estar abriendo subárboles nuevos. `SupervisorExploracion.robarCarpeta(int indiceLadron)` detecta el cierre real mediante `todosOciosos()` ($\text{hilosSinTrabajo} == \text{totalHilos}$):

1. **Registro de ociosidad protegido por `try / finally`**: El trabajador entra a `robarCarpeta()` solo cuando `colaLocal` está vacía, incrementa `hilosSinTrabajo` y marca `contadoComoOcioso = true` (el `finally` garantiza descontarlo al salir, incluso por `InterruptedException`).
2. **Chequeo inicial de cierre**: En cada vuelta del bucle comprueba `if (finalizado) return null;` y, si `todosOciosos()` ya se cumple, ejecuta `terminar()` (`finalizado = true` + `despertarHilosSinTrabajo()`) y retorna `null`.
3. **Descuento previo al robo**: Antes de llamar a `intentarRobarDeCompanero(indiceLadron)`, el hilo descuenta `hilosSinTrabajo` (`contadoComoOcioso = false`), eliminando cualquier ventana donde una carpeta robada quede "en tránsito" con todos los hilos contados como ociosos.
4. **Cierre directo o suspensión pasiva tras fallo**: Si el robo devuelve `null`, vuelve a incrementarse en `hilosSinTrabajo` y reevalúa `todosOciosos()`; si llegó a `totalHilos`, llama a `terminar()` de inmediato, y si aún quedan compañeros activos se suspende en `dormirHastaHayaTrabajo()` (`monitor.wait(50)`).

La demostración formal de seguridad de este protocolo y de la cadena de etapas de duplicados se detalla en [05_complejidad_alg_y_Demostración_concurrente.md](05_complejidad_alg_y_Demostración_concurrente.md#a-seguridad).

---

### D. Concurrencia en Etapas 2 y 3: Lotes Planos, Cancelación y Cierre del Pool de E/S

Una vez terminada la Etapa 1, el problema deja de ser descubrir un árbol desconocido y pasa a ser **procesar una lista finita y conocida de archivos candidatos** con lecturas intensivas de bloques de disco:

1. **Pool fijo separado (`Executors.newFixedThreadPool(config.hilosLecturaIo(), ...)`)**: Se dimensiona por defecto en `Math.min(availableProcessors(), 4)` para no saturar el ancho de banda de almacenamiento ni provocar *thrashing* de cabezales en unidades mecánicas, nombrando cada hilo `CalculadorHash-<n>`.
2. **Envío en un único lote plano entre grupos (`ejecutarLoteHashing`)**: En lugar de enviar un grupo de tamaño empatado, esperar sus `Future` y recién pasar al siguiente —lo que introduciría miles de barreras secuenciales donde un archivo lento frena al resto del pool—, `BuscadorDuplicados` aplana todos los archivos candidatos de la etapa en una sola tanda de tareas `Future<ResultadoHashingArchivo>`, manteniendo ocupados todos los hilos de E/S de principio a fin y reagrupando luego por `(idGrupo, FirmaHash)`.
3. **Cancelación cooperativa y cierre garantizado (`cerrarPool`)**:
   * En archivos grandes, `CalculadorHash.calcularHashCompleto` comprueba `Thread.currentThread().isInterrupted()` en cada bloque de `64 KB` para cortar de inmediato sin terminar de leer gigabytes restantes.
   * Si el hilo coordinador es interrumpido mientras espera `futuro.get()`, invoca `cancelarFuturos(futuros)` (`cancel(true)`) y, en el bloque `finally` de `ejecutarDesdeCandidatos`, ejecuta `cerrarPool(pool, abortado)`: dispara `shutdownNow()` (o `shutdown()` en cierre normal), aguarda `awaitTermination(2, TimeUnit.SECONDS)` para que los hilos suelten descriptores de archivo abiertos y limpia los buffers `ThreadLocal`, restaurando el flag de interrupción del hilo llamador si corresponde.

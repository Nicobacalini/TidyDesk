# 5. Complejidad Algorítmica y Demostración Concurrente

## Índice de Contenidos

1. [Análisis Formal de Complejidad (*Big-O*: Tiempo, E/S y Memoria)](#1-análisis-formal-de-complejidad-big-o-tiempo-es-y-memoria)
   - [A. Motor de Exploración y Búsqueda por Nombre (`motor` + `buscadorArchivo`)](#a-motor-de-exploración-y-búsqueda-por-nombre-motor--buscadorarchivo)
   - [B. Embudo de 3 Etapas para Duplicados (`buscadorDuplicados`)](#b-embudo-de-3-etapas-para-duplicados-buscadorduplicados)
2. [Demostración de Seguridad Concurrente](#2-demostración-de-seguridad-concurrente)
   - [A. Seguridad](#a-seguridad)
   - [B. Prevención de *Deadlock* (Condiciones de Coffman)](#b-prevención-de-deadlock-condiciones-de-coffman)
   - [C. Vivacidad (*Liveness*), Cancelación Cooperativa y Liberación de Recursos](#c-vivacidad-liveness-cancelación-cooperativa-y-liberación-de-recursos)

---

## 1. Análisis Formal de Complejidad (*Big-O*: Tiempo, E/S y Memoria)

### A. Motor de Exploración y Búsqueda por Nombre (`motor` + `buscadorArchivo`)

Gracias a `NOFOLLOW_LINKS`, `attrs.isOther()`, `esRutaSistemaExcluida` (`RUTAS_VIRTUALES_LINUX`, `RUTAS_VIRTUALES_MAC` —incluido el *firmlink* `/System/Volumes/Data`— y `CARPETAS_RAIZ_EXCLUIDAS_WINDOWS`) y los filtros de poda temprana, el recorrido no entra en ciclos por enlaces simbólicos ni atraviesa árboles virtuales duplicados, visitando cada entrada alcanzable no podada **una sola vez**.

* **En un solo hilo**: $\mathcal{O}(V)$, donde $V$ es el total de directorios y archivos inspeccionados tras la poda.
* **Con $N$ hilos (*Work-Stealing*)**: $\mathcal{O}(V / N)$ en árboles equilibrados. En casos degenerados (una única carpeta plana con casi todos los archivos o una cadena lineal sin ramificación), domina la fracción secuencial y el tiempo tiende a $\mathcal{O}(V)$.
* **Memoria del recorrido DFS**: $\mathcal{O}(N \cdot D_{\max} \cdot b)$, proporcional a la profundidad máxima $D_{\max}$ y factor de ramificación local $b$ de las ramas activas, frente al $\mathcal{O}(W_{\max})$ de un recorrido en anchura (BFS).

| Operación en `motor` / `buscadorArchivo` | Implementación | Complejidad |
| :--- | :--- | :---: |
| **Colas de trabajo** | `push`, `pollFirst`, `pollLast` (`ConcurrentLinkedDeque`) | $\mathcal{O}(1)$ |
| **Chequeo de $\ge 2$ carpetas** | `peekFirst() != peekLast()` | $\mathcal{O}(1)$ |
| **Evaluación de exclusiones y poda** | `Set.contains` sobre `Set<String>` / `Set<Path>` | $\mathcal{O}(1)$ promedio |
| **Leer un directorio** | `Files.newDirectoryStream(dir)` ($K$ entradas) | $\mathcal{O}(K)$ tiempo / $\mathcal{O}(1)$ RAM extra |
| **Metadatos, comparación y registro** | `readAttributes`, `equalsIgnoreCase`, `registrarHallazgo` | $\mathcal{O}(1)$ |
| **Copia inmutable de hallazgos** | `List.copyOf(rutasEncontradas)` ($C$ coincidencias) | $\mathcal{O}(C)$ |
| **Intento de robo** | `intentarRobarDeCompanero()` | $\mathcal{O}(1)$ con trabajo / $\mathcal{O}(N)$ peor caso |

---

### B. Embudo de 3 Etapas para Duplicados (`buscadorDuplicados`)

Sean:
* $V$: entradas totales inspeccionadas en el árbol (tras podar carpetas excluidas).
* $F \le V$: archivos regulares aceptados por `FiltroExclusiones` en Etapa 1.
* $C_{\text{tam}} \le F$: archivos cuyo tamaño empata con al menos otro archivo ($\ge 2$ rutas).
* $C_2 \le C_{\text{tam}}$: candidatos con tamaño $> 16\text{ KB}$ evaluados en Etapa 2.
* $C_3 \le C_{\text{tam}}$: candidatos evaluados en Etapa 3 (archivos $\le 16\text{ KB}$ con tamaño repetido más los que empataron su hash parcial en Etapa 2), cada uno de tamaño $B_f$ bytes.
* $G$: cantidad final de grupos duplicados confirmados (con $k_g$ rutas en el grupo $g$), y $P = \min(\text{núcleos}, 4)$ la cantidad de hilos del pool de E/S.

| Fase del Embudo | Tiempo de CPU | Bytes de Contenido Leídos en Disco | Memoria en Heap |
| :--- | :--- | :--- | :--- |
| **Etapa 1 — Recolección local por tamaño** | $\mathcal{O}(V / N)$ (en árboles equilibrados) | **$0\text{ bytes}$** (reutiliza `attrs.size()` de `lstat`) | $\mathcal{O}(F)$ referencias `CandidatoArchivo` |
| **Fusión post-`join` + filtro cloud diferido** | $\mathcal{O}(F)$ en tabla hash + $\mathcal{O}(C_{\text{tam}})$ consultas `dos:attributes` (solo Windows) | **$0\text{ bytes}$** | $\mathcal{O}(F)$ (`fileKeysVistas` + mapa fusionado) |
| **Etapa 2 — Hash parcial (`> 16 KB`)** | $\mathcal{O}(C_2 / P)$ | $\le 8\text{ KB} \cdot C_2$ ($\mathcal{O}(1)$ por archivo respecto a su tamaño $B_f$) | Buffers fijos: $P \times 4\text{ KB}$ |
| **Etapa 3 — `SHA-256` en *streaming*** | $\mathcal{O}\!\left(\frac{1}{P}\sum_{f \in C_3} B_f\right)$ | $\sum_{f \in C_3} B_f$ | Buffers fijos: $P \times 64\text{ KB}$ |
| **Ordenamiento final de grupos** | $\mathcal{O}\!\left(G \log G + \sum_{g=1}^{G} k_g \log k_g\right)$ | **$0\text{ bytes}$** | $\mathcal{O}\!\left(\sum_{g=1}^{G} k_g\right)$ rutas finales |

* **Acotamiento estricto de RAM frente a archivos gigantes ($\mathcal{O}(1)$ respecto a $\max B_f$)**: Los buffers de lectura residen en `ThreadLocal<RecursosHilo>` dentro de los $P$ hilos del pool. Con la configuración por defecto ($P \le 4$), la memoria total dedicada a buffers de lectura es como máximo $4 \times (4\text{ KB} + 64\text{ KB}) = 272\text{ KB}$, tanto si se comparan textos de `20 KB` como imágenes ISO de `20 GB`.

---

## 2. Demostración de Seguridad Concurrente

### A. Seguridad

| Garantía | Cómo se cumple según el Modelo de Memoria de Java (JMM) |
| :--- | :--- |
| **Sin terminación prematura en exploración** | Un trabajador solo ingresa a `robarCarpeta()` cuando `colaLocal.pollFirst() == null`. Decrementa `hilosSinTrabajo` **antes** de ejecutar `intentarRobarDeCompanero()` y solo vuelve a sumarlo si el robo devuelve `null`; por lo tanto, `todosOciosos()` ($\text{hilosSinTrabajo} == \text{totalHilos}$) es verdadero únicamente cuando todas las colas están vacías y ningún hilo está procesando ni robando. |
| **Ausencia de carreras de datos en `buscadorArchivo`** | `supervisor.encolar(ruta)` ocurre antes de `hilo.start()` (*happens-before*), los hallazgos se insertan en `ConcurrentLinkedQueue` (*thread-safe*) y `TableroBusqueda.getRutasEncontradas()` se invoca después de `hilo.join()` (*happens-before*). |
| **Ausencia de carreras de datos en `buscadorDuplicados` (cadena *happens-before*)** | 1) Durante Etapa 1 cada `HiloRecolectorTamano` muta únicamente su `HashMap` privado.<br/>2) `hilo.join()` en `ejecutarConTrabajadores` establece *happens-before* entre todas las escrituras locales y `fusionarCandidatos(...)` en el hilo coordinador.<br/>3) `pool.submit(...)` establece *happens-before* hacia la lectura de parámetros en los hilos `CalculadorHash-n`, donde cada hilo usa su propio `ThreadLocal<RecursosHilo>` y el contador compartido `archivosOmitidos` es `AtomicLong`.<br/>4) `futuro.get()` establece *happens-before* antes de construir los `record` inmutables `GrupoDuplicados` y `ResultadoDuplicados`. |
| **Procesamiento único y consistencia ante mutaciones** | Cada subdirectorio apilado es extraído una única vez por `pollFirst` o `pollLast` (operación CAS atómica), y en Etapas 2/3 cualquier archivo cuyo tamaño cambie respecto a Etapa 1 (`canal.size() != tamanoEsperado` o `bytesLeidos != tamanoEsperado`) se descarta como omitido sin contaminar ningún grupo. |

---

### B. Prevención de *Deadlock* (Condiciones de Coffman)

El sistema carece de interbloqueos tanto en la exploración como en el pool de hashing:

1. **En `SupervisorExploracion`**: Las colas y contadores son *lock-free*. El único cerrojo intrínseco es el objeto privado `monitor`, donde se rompen **2 de las 4** condiciones de Coffman:
   * **Sin retención y espera**: dentro de `synchronized (monitor)` no se adquiere ningún otro recurso y `monitor.wait(50)` libera atómicamente el monitor al suspender al hilo.
   * **Sin espera circular**: al existir un único cerrojo en todo el paquete `motor`, es imposible formar un ciclo de adquisición entre dos hilos.
2. **En el `ExecutorService` fijo de `BuscadorDuplicados`**: Todas las tareas enviadas en `ejecutarLoteHashing` son **tareas hoja independientes** (leen un archivo y retornan `ResultadoHashingArchivo`; jamás encolan subtareas ni esperan otros `Future` dentro del mismo pool), eliminando de raíz el riesgo de *thread-pool starvation deadlock*.

---

### C. Vivacidad (*Liveness*), Cancelación Cooperativa y Liberación de Recursos

| Riesgo | Cómo se evita |
| :--- | :--- |
| **Bloqueo entre trabajadores al explorar** | Las colas (`ConcurrentLinkedDeque`) y contadores (`AtomicInteger`) operan con instrucciones CAS sin cerrojos mutuos. |
| **Contención al robar** | `ThreadLocalRandom` dispersa la cola inicial elegida por cada ladrón. |
| **Avisos perdidos (*lost wakeup*)** | Si un `notifyAll()` ocurre justo antes de entrar en `synchronized (monitor)`, `monitor.wait(50 ms)` despierta al hilo como máximo en `50 ms` para reevaluar `finalizado` o reintentar robo. |
| **Inanición por barreras de grupo en hashing** | `ejecutarLoteHashing` envía todos los archivos candidatos de la etapa en una sola tanda plana al pool, evitando que un archivo grande deje inactivos a los demás hilos entre grupos. |
| **Cuelgues o fugas ante fallo o interrupción** | En Etapa 1, `RuntimeException \| Error` o `InterruptedException` disparan `supervisor.abortar()`, `robarCarpeta()` descuenta `hilosSinTrabajo` en `finally`, `ejecutarConTrabajadores` completa todos los `join()` y `BuscadorDuplicados` corta antes de Etapas 2/3. En Etapas 2/3, el *streaming* verifica `isInterrupted()` cada `64 KB`, cancela `Future` pendientes (`cancel(true)`), cierra el pool con `awaitTermination(2s)` y libera los buffers `ThreadLocal` en el `finally` de cada hilo. |

# 4. Evolución de Diseño (v0 a v3) y el Porqué de cada Decisión

## Índice de Contenidos

1. [Decisiones Comparativas: ¿Por qué elegí estas herramientas?](#1-decisiones-comparativas-por-qué-elegí-estas-herramientas)
2. [Historia y Autocrítica: Cómo evolucioné mi Algoritmo desde `v0` hasta `v3`](#2-historia-y-autocrítica-cómo-evolucioné-mi-algoritmo-desde-v0-hasta-v3)
3. [Bitácora de Auditoría de Bajo Nivel y Optimización Empírica](#3-bitácora-de-auditoría-de-bajo-nivel-y-optimización-empírica)
4. [Limitaciones conscientes del diseño actual](#4-limitaciones-conscientes-del-diseño-actual)

---

## 1. Decisiones Comparativas: ¿Por qué elegí estas herramientas?

### 1. ¿Por qué usar un número fijo de hilos (`availableProcessors()`) y no crear un `Thread` por cada subcarpeta?
Lanzar un hilo nuevo por cada carpeta descubierta falla al escalar por dos motivos concretos:
* **Límite de descriptores del sistema operativo**: Cada llamada a `Files.newDirectoryStream` mantiene abierto un descriptor de directorio hasta cerrar el bloque. Si miles de hilos abren carpetas en paralelo, el proceso agota el límite del sistema (`Too many open files`). Con un trabajador por núcleo lógico, nunca hay más directorios abiertos en simultáneo que núcleos disponibles.
* **Consumo de RAM y saturación del planificador**: Cada hilo nativo reserva su propia pila y obliga al kernel a alternar contextos (ver [03_decisiones_de_opti_SO_cache_Concurrencia.md](03_decisiones_de_opti_SO_cache_Concurrencia.md#b-el-costo-de-sobrecargar-la-cpu-context-switch-y-cache-thrashing)), además de convertir implícitamente el recorrido en anchura (BFS).

### 2. ¿Por qué `monitor.wait()` / `notifyAll()` en vez de `Thread.sleep()`, `Thread.yield()` o `Semaphore`?
* **Por qué no `Thread.sleep(ms)`**: Duerme a ciegas todo el intervalo aunque aparezca trabajo un milisegundo después.
* **Por qué no `Thread.yield()` o espera activa**: Si no hay otros procesos listos, el planificador vuelve a asignarle CPU de inmediato, desperdiciando energía y compitiendo con los trabajadores activos.
* **Por qué no `Semaphore`**: Acumula permisos obsoletos aunque las carpetas ya hayan sido robadas y carece de una señal simple de difusión para despertar a todos los hilos al cerrar la búsqueda.
* **Por qué elegí `monitor.wait(ESPERA_POLL_MS)` + `notifyAll()`**: Suspende al hilo con 0 % de CPU y lo despierta al instante ante nuevo trabajo o cierre global, dejando los `50 ms` únicamente como red de seguridad ante un *lost wakeup* (ver [03_decisiones_de_opti_SO_cache_Concurrencia.md](03_decisiones_de_opti_SO_cache_Concurrencia.md#c-espera-pasiva-y-sincronización-con-monitor-en-supervisorexploracion)).

### 3. ¿Por qué `ConcurrentLinkedQueue` en `TableroBusqueda` pero `HashMap` local por hilo en `HiloRecolectorTamano`?
* **En búsqueda por nombre (`TableroBusqueda`)**: Las coincidencias son eventos raros frente al total de archivos; una `ConcurrentLinkedQueue<String>` permite insertarlas sin bloqueos (`lock-free`), superando tanto a `synchronizedList` (cerrojo global y realojamientos) como a `CopyOnWriteArrayList` (copia íntegra en cada inserción).
* **En detección de duplicados (`HiloRecolectorTamano`)**: Etapa 1 inserta cada archivo elegible del disco. Usar un `ConcurrentHashMap` compartido haría competir a todos los núcleos sobre los mismos tamaños pequeños frecuentes. Acumular en un `HashMap` privado por hilo y fusionar una sola vez tras `join()` elimina el 100 % de la sincronización durante el recorrido (ver [01_arquitectura_y_patrones.md](01_arquitectura_y_patrones.md#d-el-patrón-blackboard-frente-a-map-reduce-confinado-al-hilo)).

### 4. ¿Por qué un embudo de 3 etapas en vez de calcular el hash directo o comparar archivos byte a byte?
* **Por qué no hashear todo el disco directo**: En carpetas reales de usuario, ~85–95 % de los archivos tienen un tamaño único; leer su contenido completo desperdicia gigabytes de lectura física.
* **Por qué no comparación directa byte a byte**: Si $k$ archivos empatan en tamaño (por ejemplo, 50 archivos de plantilla), compararlos de a pares o en simultáneo requiere mantener $k$ archivos abiertos a la vez o releerlos en $\mathcal{O}(k^2)$, degradando drásticamente la E/S.
* **Por qué elegí el embudo (Tamaño → Hash parcial `4 KB + 4 KB` → `SHA-256` completo)**: Cada archivo candidato se abre de forma secuencial e independiente ($\mathcal{O}(k)$ lecturas), descartando falsos empates con apenas `8 KB` antes de leer el contenido íntegro.

### 5. ¿Por qué `SHA-256` nativo y `FirmaHash` (`byte[]`) en vez de `CRC32` / `MD5` o librerías externas?
* **Por qué no `CRC32` o `MD5`**: `CRC32` (32 bits) presenta colisiones frecuentes incluso sin intención maliciosa, y `MD5` está criptográficamente roto; ninguno es aceptable para afirmar que dos archivos son duplicados sin releerlos byte a byte.
* **Por qué no librerías externas (`xxHash`, Guava)**: Mantener **cero dependencias externas** simplifica la compilación directa con `javac` en cualquier SO, y en JDK 17+ `MessageDigest.getInstance("SHA-256")` utiliza instrucciones dedicadas del procesador (**SHA-NI** / **ARMv8 Crypto**), donde el cuello de botella real pasa a ser el almacenamiento y no la CPU.
* **Por qué `FirmaHash` sobre `byte[]` en vez de `String` hexadecimal**: Evita alojar objetos `String` de 64 caracteres para miles de candidatos descartados en Etapa 2, convirtiendo a hexadecimal recién los grupos duplicados finales.

### 6. ¿Por qué un `ExecutorService` fijo con un único lote plano en Etapas 2 y 3?
* **Por qué no reutilizar `SupervisorExploracion`**: El robo de trabajo con colas dobles resuelve el descubrimiento dinámico de árboles; cuando la Etapa 1 termina, ya existe una colección plana y finita de archivos candidatos donde un pool fijo de tareas independientes es más simple y acota los hilos de lectura física a `Math.min(availableProcessors(), 4)`.
* **Por qué un lote plano entre todos los grupos (`ejecutarLoteHashing`) en vez de esperar grupo por grupo**: Enviar un grupo de 2 archivos, bloquear en `Future.get()` y recién pasar al siguiente deja ociosos a los demás hilos del pool en cada frontera de grupo. Aplanar todas las tareas de la etapa en una sola tanda mantiene saturado el pool de principio a fin.

---

## 2. Historia y Autocrítica: Cómo evolucioné mi Algoritmo desde `v0` hasta `v3`

Para llegar a la arquitectura actual de TidyDesk, evalué varias alternativas en papel, pasé por una implementación previa en código (`v2`), rediseñé el núcleo *lock-free* (`v3`) y finalmente extendí el motor para soportar múltiples herramientas sobre la misma plantilla:

#### Línea de tiempo del diseño

| Versión | Estado | Estructuras de Datos | Cómo se repartía el trabajo | Por qué la descarté o evolucioné |
| :-: | :-: | :--- | :--- | :--- |
| **v0** | *En papel* | Una **única cola compartida** | Todos los hilos sacan carpetas y devuelven todas las subcarpetas a esa misma cola única. | **Descartada en papel**: todos los núcleos compiten por sincronizar la misma cola en cada operación y el recorrido se vuelve **BFS**, disparando la RAM. |
| **v1** | *En papel* | `ArrayDeque` privada por hilo, **sin comunicación** | Se reparten las subcarpetas de la raíz al inicio (*partición estática*) y cada hilo explora su rama por separado. | **Descartada en papel**: los sistemas de archivos reales son asimétricos; una sola rama (como `/home`) concentra casi todo el árbol mientras los demás hilos terminan enseguida y quedan ociosos. |
| **v2** | *Implementada en código* | `ArrayDeque` privada (`pilaLocal`) + **cola central de desborde** (`colaGlobal`) | Cada hilo explora en DFS y, cuando `colaGlobal` está vacía o hay hilos ociosos, conserva 1 subcarpeta y desborda el resto a `colaGlobal`. | **Funcionaba, pero fallaba al escalar**: al auditar el comportamiento detecté **7 problemas críticos** (detallados abajo). |
| **v2.5** | *En papel* | `ArrayDeque` por hilo protegida con `synchronized` | Robo de trabajo usando un cerrojo por cada cola en lugar de colas sin bloqueos. | **Descartada en papel**: obliga al dueño a adquirir el cerrojo en cada `push` y `pollFirst` y lo frena cuando un ladrón inspecciona su cola. |
| **v3** | *Implementada en código* | `ConcurrentLinkedDeque` por hilo, **sin cola central** | El dueño nunca se detiene a repartir: el hilo libre **roba** 1 carpeta del fondo de un compañero (*Work-Stealing* *lock-free*). | **Resuelve los 7 problemas de raíz**, elimina listas intermedias y evita la contención central. |
| **v3 extensible** | *Actual (`src/` + `test/`)* | `motor` con hooks OCP + mapas locales (`Etapa 1`) + `ExecutorService` acotado (`Etapas 2/3`) | Reutiliza el mismo recorrido *Work-Stealing* tanto para `buscadorArchivo` como para `buscadorDuplicados`, respaldado por 46 pruebas automatizadas y CI en Linux/Windows/macOS. | Demuestra en código real que `HiloExploradorBase` y `SupervisorExploracion` soportan nuevos casos de uso sin tocar la mecánica de robo ni romper compatibilidad. |

---

### 1. El motor previo en código (`v2`): pila local + cola central de desborde

En `v2`, cada hilo mantenía una `pilaLocal` (`ArrayDeque<File>`) privada y el supervisor administraba una `colaGlobal` de desborde:

1. Cada hilo tomaba una carpeta de `colaGlobal` y exploraba en profundidad (DFS) mientras su `pilaLocal` tuviera elementos, guardando las subcarpetas nuevas de cada directorio en un `List<File> subcarpetas` temporal.
2. Al terminar de leer el directorio, ejecutaba `repartirSubcarpetas(subcarpetas)`:
   * Consultaba `supervisor.convieneCompartirTrabajo()` (`hilosSinTrabajo.get() > 0 || colaGlobal.isEmpty()`).
   * Si daba `true`, conservaba la primera subcarpeta en `pilaLocal` y volcaba el resto (`subList`) a `colaGlobal`; si daba `false`, apilaba todas localmente.

### 2. Los 7 problemas de `v2` y cómo los resuelve `v3`

| # | Problema en `v2` | Qué pasaba | Cómo lo resuelve `v3` |
| :-: | :--- | :--- | :--- |
| **1** | **Reparto innecesario (`\|\| colaGlobal.isEmpty()`)** | Como `colaGlobal` quedaba vacía mientras los hilos bajaban por sus ramas, la condición daba `true` casi siempre y volcaba carpetas aunque nadie estuviera libre. | Se elimina `colaGlobal`; solo se transfiere trabajo cuando un hilo queda realmente libre y roba. |
| **2** | **Se compartían carpetas chicas** | Al desbordar desde niveles profundos, iban a `colaGlobal` hojas pequeñas mientras las ramas grandes quedaban al fondo de `pilaLocal`. | El ladrón extrae por el fondo (`pollLast`), llevándose las ramas más cercanas a la raíz. |
| **3** | **Carpetas atrapadas en una pila privada** | Si un hilo apilaba varias ramas y luego entraba a una carpeta vacía, ya no tenía forma de publicar las ramas acumuladas antes. | Las colas viven registradas en el supervisor y permanecen accesibles para cualquier ladrón. |
| **4** | **Costo de reparto en el hilo ocupado** | En cada directorio había que alojar un `ArrayList` temporal, consultar estado global y partir con `subList`. | El dueño solo ejecuta `push` y `pollFirst` sobre su propia cola en $\mathcal{O}(1)$. |
| **5** | **Cierre frágil entre dos niveles de colas** | Detectar el fin exigía coordinar `colaGlobal` y todas las `pilaLocal`, con riesgo de corte prematuro ante carpetas en tránsito. | Una sola cola por hilo y descuento de `hilosSinTrabajo` previo al robo (ver [02_Diseño_decisiones_de_concurrencia_y_trabajo.md](02_Diseño_decisiones_de_concurrencia_y_trabajo.md#c-protocolo-de-detección-de-terminación-y-consenso-global)). |
| **6** | **Contención sobre una única cola** | Al despertar, todos los hilos ociosos competían al mismo tiempo por `colaGlobal`. | Cada ladrón inicia la búsqueda desde un índice aleatorio (`ThreadLocalRandom`). |
| **7** | **Aviso tardío en carpetas grandes** | Como se repartía recién al terminar todo el directorio, los hilos libres esperaban durante miles de entradas. | Se notifica apenas `colaLocal` acumula 2 subcarpetas (`peekFirst() != peekLast()`). |

---

## 3. Bitácora de Auditoría de Bajo Nivel y Optimización Empírica

Durante el desarrollo y las pruebas sobre sistemas de archivos reales se detectaron y corrigieron cuellos de botella tanto en el motor base como en el buscador de duplicados:

| # | Componente | Qué ocurría antes | Mejora aplicada y referencia |
| :-: | :--- | :--- | :--- |
| 1 | **`HiloExploradorBase.run()`** | Si un hilo moría por `RuntimeException \| Error`, salía sin avisar y colgaba `join()`. | Captura el fallo e invoca `supervisor.abortar()` ([Ver estrategia Fail-Fast en Doc 03](03_decisiones_de_opti_SO_cache_Concurrencia.md#e-estrategia-de-manejo-de-errores-precondición-vs-fail-soft-vs-fail-fast)). |
| 2 | **`robarCarpeta()`** | El método entero estaba sincronizado con un cerrojo. | Robo concurrente sin cerrojos; `monitor` acotado solo a `wait`/`notifyAll` ([Ver Doc 01](01_arquitectura_y_patrones.md#decisiones-de-encapsulamiento-inmutabilidad-y-sincronización-en-las-clases)). |
| 3 | **Lectura de directorios y atributos** | `File.listFiles()` alojaba arreglos enteros y repetía *syscalls* por archivo. | Unificación a `Path`, `DirectoryStream` $\mathcal{O}(1)$ y una única `readAttributes` reutilizada en Etapa 1 ([Ver Doc 03](03_decisiones_de_opti_SO_cache_Concurrencia.md#c-de-filelistfiles-a-directorystreampath-menos-syscalls-streaming-o1-y-directoryiteratorexception)). |
| 4 | **Rutas multiplataforma (`motor`)** | En macOS el *firmlink* `/System/Volumes/Data` duplicaba `/Users`, y `~` sin `user.home` válido podía resolverse como ruta relativa. | Exclusión explícita de *firmlinks*/árboles virtuales de macOS y rechazo temprano de `~` no expandible en `ValidadorRuta`. |
| 5 | **Atributos DOS en Windows (`FiltroExclusiones`)** | Consultar `dos:attributes` en cada archivo visitado agregaba una *syscall* extra por archivo en Etapa 1. | Lectura diferida en `fusionarCandidatos` únicamente para tamaños con empate (`>= 2` rutas) y bandera `volatile vistaDosSoportada`. |
| 6 | **Ejecución de Etapas 2 y 3 (`BuscadorDuplicados`)** | Enviar tareas grupo por grupo introducía barreras secuenciales y cerrar el pool sin esperar dejaba hilos liberando buffers en paralelo. | Lote único plano (`ejecutarLoteHashing`), limpieza `ThreadLocal` en `ThreadFactory` y `awaitTermination(2s)` en `cerrarPool`. |
| 7 | **Salida y redondeo en `Menu`** | Miles de grupos saturaban la terminal y valores de borde como `1.048.575 B` se formateaban como `1024.00 KB`. | Tope visual Top-50 por impacto (`MAX_GRUPOS_MOSTRADOS`) y escalado de unidad al redondear (`1.00 MB`). |

### Impacto medido en un entorno real (`/home/nico` en Linux, `-Xmx512m`)

| Corrida sobre `user.home` | Archivos escaneados | Candidatos Etapa 3 | Grupos hallados | Tiempo total |
| :--- | :---: | :---: | :---: | :---: |
| **Primera versión (sin podar *dotfiles*, *sandboxes* Flatpak ni `go/pkg`, y con lotes por grupo)** | `785.246` | `439.750` (`56,0 %`) | `37.380` (`4,28 GB` contaminados por cachés/sandboxes) | `38.090 ms` |
| **Versión actual (poda ajustada + lote plano de hashing)** | `5.863` | `1.623` | **`222` grupos reales** (`41,91 MB` recuperables) | **`191 ms` (~`200x` más rápido)** |

---

## 4. Limitaciones conscientes del diseño actual

1. **Directorios planos gigantes en la exploración**: El robo de trabajo en `motor` opera a granularidad de **subcarpetas**, no de entradas individuales de un mismo `DirectoryStream`. Si una única carpeta contiene cientos de miles de archivos y cero subcarpetas, la Etapa 1 la recorre en un solo hilo para no sincronizar el iterador (en cambio, las Etapas 2 y 3 de `BuscadorDuplicados` sí paralelizan a nivel de archivo individual sobre el pool de E/S).
2. **Detección de duplicados en modo solo lectura (v1)**: `BuscadorDuplicados` audita y ordena los grupos por espacio recuperable, pero deliberadamente no elimina, mueve ni pone archivos en cuarentena para evitar pérdida accidental de datos sin confirmación interactiva ni verificación adicional.
3. ***Hard links* NTFS en Windows**: En Linux y macOS los enlaces duros se descartan en Etapa 1 mediante `attrs.fileKey()`. En Windows sobre OpenJDK, `BasicFileAttributes.fileKey()` devuelve `null`, por lo que dos *hard links* sobre un volumen NTFS se evalúan como archivos candidatos independientes.
4. **Confirmación criptográfica (`SHA-256`) sin comparación final byte a byte**: Para un reporte de solo lectura, la probabilidad de colisión accidental en `SHA-256` ($\approx 2^{-256}$) es despreciable frente a la tasa de errores no corregidos de RAM o disco, ahorrando una segunda lectura completa de los archivos confirmados.
5. **Cancelación cooperativa frente a `SIGINT` en terminal**: El motor garantiza parada limpia ante `Thread.interrupt()` entre etapas y cada `64 KB` de lectura; presionar `Ctrl+C` directamente en la consola envía `SIGINT` al proceso y finaliza la JVM por acción del sistema operativo.

# 3. Decisiones de Optimización: SO, Caché y Concurrencia

## Índice de Contenidos

1. [Manejo Eficiente de E/S y Errores en Hilos (NIO.2)](#1-manejo-eficiente-de-es-y-errores-en-hilos-nio2)
   - [A. Prevención de Bucles Infinitos por Enlaces Simbólicos y Entradas Especiales (`NOFOLLOW_LINKS`)](#a-prevención-de-bucles-infinitos-por-enlaces-simbólicos-y-entradas-especiales-nofollow_links)
   - [B. Exclusión Multiplataforma de Sistemas Virtuales, *Firmlinks* y Poda Temprana](#b-exclusión-multiplataforma-de-sistemas-virtuales-firmlinks-y-poda-temprana)
   - [C. De `File.listFiles()` a `DirectoryStream<Path>`: Menos *Syscalls*, *Streaming* O(1) y `DirectoryIteratorException`](#c-de-filelistfiles-a-directorystreampath-menos-syscalls-streaming-o1-y-directoryiteratorexception)
   - [D. Optimización de E/S en el Embudo de Hashing: Lectura Posicional y *Streaming* `SHA-256`](#d-optimización-de-es-en-el-embudo-de-hashing-lectura-posicional-y-streaming-sha-256)
   - [E. Estrategia de Manejo de Errores: Precondición vs. *Fail-Soft* vs. *Fail-Fast*](#e-estrategia-de-manejo-de-errores-precondición-vs-fail-soft-vs-fail-fast)
2. [Decisiones de Hardware, Memoria Caché y Concurrencia](#2-decisiones-de-hardware-memoria-caché-y-concurrencia)
   - [A. ¿Por qué `Runtime.getRuntime().availableProcessors()` y un Pool de E/S Acotado?](#a-por-qué-runtimegetruntimeavailableprocessors-y-un-pool-de-es-acotado)
   - [B. El costo de sobrecargar la CPU: *Context Switch* y *Cache Thrashing*](#b-el-costo-de-sobrecargar-la-cpu-context-switch-y-cache-thrashing)
   - [C. Espera Pasiva y Sincronización con `monitor` en `SupervisorExploracion`](#c-espera-pasiva-y-sincronización-con-monitor-en-supervisorexploracion)
   - [D. Visibilidad con `volatile`](#d-visibilidad-con-volatile)

---

## 1. Manejo Eficiente de E/S y Errores en Hilos (NIO.2)

Al diseñar `HiloExploradorBase` y las herramientas de búsqueda y detección de duplicados, utilicé **Java NIO.2 (`java.nio.file` y `java.nio.channels`)** de punta a punta. La forma de interactuar con el sistema de archivos determina cuántas transiciones usuario-kernel (*syscalls*) ejecuta cada hilo, cuánta basura recibe el *Garbage Collector* y cómo responde el motor ante enlaces simbólicos, montajes virtuales o archivos modificados en caliente.

### A. Prevención de Bucles Infinitos por Enlaces Simbólicos y Entradas Especiales (`NOFOLLOW_LINKS`)

* **El problema**: Un enlace simbólico POSIX o una *NTFS junction* en Windows puede apuntar a un directorio ancestro o a sí mismo, atrapando a un hilo en un ciclo infinito o duplicando ramas enteras.
* **Solución en `HiloExploradorBase`**: `Files.readAttributes(..., LinkOption.NOFOLLOW_LINKS)` consulta los atributos de la entrada (`lstat`) sin seguir su destino:
  * Si `attrs.isSymbolicLink()` es `true`, incrementa `entradasOmitidas`, notifica al hook `procesarEnlaceSimbolico(entrada, attrs)` (sin seguir el enlace) y ejecuta `continue`.
  * Si `attrs.isOther()` es `true`, descarta *reparse points*/*junctions* de NTFS, *named pipes* y dispositivos especiales antes de evaluar `isDirectory()` o `isRegularFile()`.

### B. Exclusión Multiplataforma de Sistemas Virtuales, *Firmlinks* y Poda Temprana

El filtrado opera en dos capas complementarias en $\mathcal{O}(1)$ antes de apilar subcarpetas:

1. **Protección estructural en el motor (`HiloExploradorBase.esRutaSistemaExcluida`)**:
   * **Linux**: `/proc` y `/sys` exponen estructuras dinámicas del kernel, `/dev` contiene nodos de dispositivos y `/run` almacena estado volátil en RAM.
   * **macOS**: `/System/Volumes/Data` es un *APFS firmlink* (`isSymbolicLink() == false`) que provocaría escanear `/Users` dos veces al partir desde `/`; también se excluyen `/dev`, `/.Spotlight-V100`, `/.fseventsd`, `/.DocumentRevisions-V100`, `/.Trashes` y `/private/var/vm`.
   * **Windows**: descarta en la raíz de cada unidad `$Recycle.Bin`, `System Volume Information` y `$WinREAgent`.
2. **Políticas de poda específicas por dominio (`debeExplorarDirectorio`)**:
   * **`FiltroRutasBusqueda` (búsqueda por nombre)**: cuando el usuario activa la poda (`S/n`), omite `node_modules`, `.git`, `target`, `build`, `venv`, cachés de navegadores, snapshots (`/timeshift`, `/.snapshots`), contenedores y cachés pesadas de `user.home`, pero **preserva accesibles** `~/.config`, `/mnt`, `/media` y `C:\Windows` por si el usuario busca un archivo de configuración o del sistema.
   * **`FiltroExclusiones` (detección de duplicados)**: aplica una poda más agresiva pensada para evitar falsos duplicados que romperían programas si se tocaran: excluye además *dotfiles* directos bajo `user.home` (`~/.config`, `~/.local`, `~/.var`, etc.), `~/AppData` completo en Windows, `~/Library` y paquetes `.app`/`.framework`/`.photoslibrary` en macOS, raíces del sistema y montajes externos (`/mnt`, `/media`).
   * **Resolución canónica dual y respeto por la raíz del usuario**: ambos filtros precalculan `user.home` tanto con `toAbsolutePath().normalize()` como con `toRealPath(NOFOLLOW_LINKS)` para cubrir enlaces simbólicos en la ruta de inicio, y `ValidadorRuta` expande `~` / `~/...` (rechazando tildes si `user.home` es inválido y normalizando `"C:"` a `"C:\\"` en Windows) sin caer jamás por accidente en `/` ni `C:\` al buscar duplicados. Como `debeExplorarDirectorio` solo se evalúa sobre subdirectorios hijos, el usuario siempre puede auditar explícitamente una carpeta llamada `build` o `.config` si la pasa como raíz.

### C. De `File.listFiles()` a `DirectoryStream<Path>`: Menos *Syscalls*, *Streaming* O(1) y `DirectoryIteratorException`

1. **Una sola llamada al sistema por entrada — reutilizada en Etapa 1**: Con `Files.readAttributes(..., NOFOLLOW_LINKS)`, el kernel devuelve tipo, tamaño e identificador físico en **una única llamada (`lstat`)** *(ver [Javadoc de `Files.readAttributes`](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/Files.html#readAttributes(java.nio.file.Path,java.lang.Class,java.nio.file.LinkOption...)))*. Al pasar ese mismo `BasicFileAttributes` al hook `procesarArchivo(entrada, attrs)`, `HiloRecolectorTamano` obtiene `attrs.size()` y `attrs.fileKey()` con **cero *syscalls* adicionales**:
   * **Deduplicación de *hard links* POSIX (`attrs.fileKey()`)**: en Linux y macOS, dos rutas que apuntan al mismo *inode* `(dev, ino)` comparten `fileKey`; deduplicarlas evita leer y reportar bloques físicos que no liberarían espacio en disco.
   * **Consulta diferida de *placeholders* en la nube en Windows (`dos:attributes`)**: abrir un archivo *Files On-Demand* de OneDrive en las Etapas 2 o 3 dispararía su descarga automática desde internet. Sin embargo, pedir `Files.getAttribute(archivo, "dos:attributes", NOFOLLOW_LINKS)` en cada archivo duplicaría las *syscalls* de la Etapa 1. Por eso `FiltroExclusiones.esPlaceholderNube` (máscara `OFFLINE 0x1000 | RECALL_ON_OPEN 0x40000 | UNPINNED 0x100000 | RECALL_ON_DATA_ACCESS 0x400000`) se ejecuta **recién en `fusionarCandidatos` y solo sobre tamaños con empate (`>= 2` archivos)**, manteniendo cero costo extra para el ~90 % de archivos de tamaño único.
2. **Lectura de directorios en *streaming* ($\mathcal{O}(1)$ en memoria)**: A diferencia de `dir.listFiles()`, que aloja un `File[]` completo en el Heap antes de iterar, `DirectoryStream<Path>` consume entradas bajo demanda y cierra el descriptor inmediatamente al salir del `try-with-resources`.
3. **Captura de `DirectoryIteratorException`**: `Files.newDirectoryStream(dir)` solo abre el descriptor; si ocurre un fallo de E/S al avanzar el iterador, NIO.2 envuelve la causa en `DirectoryIteratorException` (`RuntimeException`). Capturar `IOException | DirectoryIteratorException | SecurityException` y contabilizar `supervisor.registrarCarpetaInaccesible()` mantiene vivo al trabajador.

### D. Optimización de E/S en el Embudo de Hashing: Lectura Posicional y *Streaming* `SHA-256`

Leer el contenido completo de todo un disco es órdenes de magnitud más lento que consultar sus metadatos. `CalculadorHash` y `BuscadorDuplicados` minimizan los bytes leídos y las asignaciones de memoria mediante cuatro decisiones de bajo nivel:

1. **Umbral de corte para archivos pequeños (`UMBRAL_HASH_PARCIAL = 16 KB`)**: Si un candidato mide `<= 16.384 bytes` (4 páginas estándar de `4 KB`), salta directamente de Etapa 1 a Etapa 3. Abrir el archivo, hacer dos lecturas y cerrarlo en Etapa 2 para volver a abrirlo en Etapa 3 costaría más en *syscalls* (`open`/`close`) que hashear los `<= 16 KB` completos en una sola pasada.
2. **Lectura posicional sin *seek* global en Etapa 2 (`FileChannel`)**: Para candidatos `> 16 KB`, `calcularHashParcial` abre un `FileChannel` y lee exactamente `4 KB` en el desplazamiento `0` y `4 KB` en `tamanoEsperado - 4096` mediante `canal.read(ByteBuffer, posicion)` (en bucle `leerBloqueExacto` para cubrir lecturas parciales del SO). Combinar cabecera y pie descarta de inmediato archivos que comparten cabeceras idénticas de formato (PDF, ZIP, MP4, contenedores binarios) o relleno final, leyendo como máximo `8 KB` sin importar si el archivo pesa `10 GB`.
3. ***Streaming* de `64 KB` con `SHA-256` acelerado por hardware**: En Etapa 3, `calcularHashCompleto` lee secuencialmente en bloques de `64 KB` (tamaño que amortiza llamadas `read()` y aprovecha el *read-ahead* secuencial del kernel) alimentando `MessageDigest.getInstance("SHA-256")`, el cual aprovecha intrínsecos nativos **SHA-NI** / **ARMv8 Crypto** en OpenJDK 17+. Ningún archivo se carga entero en RAM (`Files.readAllBytes` nunca se usa).
4. **Cero `String` intermedios (`FirmaHash`) y codificación fiel en consola (`Console.charset()`)**: Los digests de 32 bytes se envuelven en `FirmaHash` (`byte[]` + `Arrays.hashCode` precalculado); la conversión a hexadecimal (`HexFormat.of()`) ocurre únicamente para los grupos duplicados finales, y `Menu` respeta `System.console().charset()` para leer rutas con tildes o caracteres no ASCII sin corrupción en terminales Windows o POSIX.

### E. Estrategia de Manejo de Errores: Precondición vs. *Fail-Soft* vs. *Fail-Fast*

Clasifiqué los fallos en tres niveles según si deben detener o no la ejecución concurrente:

1. **Errores de precondición (Rechazo síncrono antes de crear hilos)**: `ValidadorRuta` (que comprueba capacidad real de listado abriendo un `Files.newDirectoryStream(carpeta)` de prueba en vez de asumir bits POSIX `+x` sobre ACLs de Windows), `TableroBusqueda`, `ConfiguracionDuplicados` y `SupervisorExploracion` lanzan `IllegalArgumentException` antes de reservar trabajadores.
2. **Errores esperables de E/S y mutaciones en vuelo (*Fail-Soft*)**:
   * Durante la exploración, entradas desaparecidas (`ENOENT`) se omiten y directorios sin permisos (`EACCES`) incrementan `carpetasInaccesibles`.
   * Durante el hashing (Etapas 2 y 3), un archivo puede ser modificado, truncado, eliminado o bloqueado en exclusivo por otro proceso después de haber sido medido en Etapa 1. `CalculadorHash` verifica `canal.size() == tamanoEsperado` antes de leer extremos en Etapa 2 (evitando offsets negativos o desplazados) y comprueba `bytesLeidos == tamanoEsperado` al llegar a EOF en Etapa 3. Si el tamaño mutó o surge `IOException | SecurityException`, devuelve vacío e incrementa `archivosOmitidos` (`AtomicLong`), evitando falsos duplicados sin abortar la corrida.
3. **Fallos irrecuperables en un trabajador (*Fail-Fast* con `RuntimeException | Error`)**: Si una subclase o la JVM lanza un fallo grave (como `OutOfMemoryError`), `HiloExploradorBase.run()` captura `RuntimeException | Error`, invoca `supervisor.abortar()` (`abortado = true`, `finalizado = true` y `notifyAll()`) y relanza el error para no dejar colgado el `join()` del hilo coordinador.

---

## 2. Decisiones de Hardware, Memoria Caché y Concurrencia

### A. ¿Por qué `Runtime.getRuntime().availableProcessors()` y un Pool de E/S Acotado?

TidyDesk separa deliberadamente el paralelismo según el cuello de botella físico de cada fase:

* **Exploración de metadatos (`availableProcessors()`)**: En Etapa 1 y en `BuscadorLocal`, las llamadas `newDirectoryStream` y `readAttributes` consultan entradas pequeñas que suelen beneficiarse de la caché de *dentries/inodes* del sistema operativo. Escalar con los hilos lógicos de la CPU oculta latencias de kernel sin abrir miles de descriptores.
* **Lectura pesada de bloques (`Math.min(availableProcessors(), 4)`)**: En Etapas 2 y 3 de `BuscadorDuplicados` se leen datos reales de archivos potencialmente grandes. Limitar el pool por defecto a un máximo de `4` hilos concurrentes (con buffers `ThreadLocal` de `4 KB` + `64 KB`) evita saturar la cola de comandos de un SSD/NVMe, previene saltos constantes de cabezal en discos mecánicos (HDD) y mantiene el consumo total de buffers de lectura por debajo de `272 KB`.

---

### B. El costo de sobrecargar la CPU: *Context Switch* y *Cache Thrashing*

Lanzar cientos de hilos en una CPU de pocos núcleos degrada el rendimiento por dos efectos directos:

1. **Sobrecarga de Cambio de Contexto**: Cuando hay muchos más hilos ejecutables que núcleos lógicos, el planificador del kernel desaloja y restaura registros continuamente, gastando ciclos en administración en lugar de avanzar sobre el árbol.
2. **Contaminación de Caché y ajuste con SMT**: Mientras un trabajador recorre su rama en profundidad o procesa bloques de `64 KB`, su *working set* (nodos de `colaLocal`, mapas locales o buffers de `MessageDigest`) permanece caliente en las cachés L1/L2 del núcleo. Con un número acotado de hilos alineado a `availableProcessors()`, el procesador aprovecha SMT (*Hyper-Threading*) para solapar esperas de E/S con trabajo en memoria sin expulsar constantemente las líneas de caché.

---

### C. Espera Pasiva y Sincronización con `monitor` en `SupervisorExploracion`

Cuando un hilo vacía su cola local e intenta robar sin éxito de sus compañeros, pasa a espera pasiva sobre un monitor privado (`monitor.wait(ESPERA_POLL_MS)`):

```java
private void dormirHastaHayaTrabajo() throws InterruptedException {
    synchronized (monitor) {
        if (!finalizado) {
            monitor.wait(ESPERA_POLL_MS);
        }
    }
}
```

* **Consumo nulo de CPU en reposo**: En lugar de girar en espera activa (*busy-waiting*) cuando un árbol tiene pocas ramas iniciales, el hilo cede el núcleo al sistema operativo y consume 0 % de CPU mientras está suspendido.
* **Despertar inmediato (`notifyAll()`)**: En `procesarDirectorio()`, cuando hay hilos sin trabajo (`hayHilosSinTrabajo()`) y al menos dos carpetas apiladas (`peekFirst() != peekLast()`), se emite `despertarHilosSinTrabajo()` una vez por directorio (`avisado = true`), más un chequeo de respaldo al cerrar el `DirectoryStream`.
* **¿Por qué `wait(50 ms)` y no `wait()` infinito?**: Para el cierre definitivo basta `if (!finalizado)` dentro de `synchronized (monitor)`, ya que `terminar()` escribe `finalizado = true` antes de `notifyAll()`. El *timeout* de `50 ms` actúa como red de seguridad frente a un aviso perdido de **nuevo trabajo** si un hilo entra a dormir justo después de que otro emitió `notifyAll()`.

---

### D. Visibilidad con `volatile`

El código emplea `volatile boolean` en tres banderas monotónicas donde no se requiere lectura-modificación-escritura (CAS):

1. **`finalizado` y `abortado` en `SupervisorExploracion`**: solo transicionan de `false` a `true`. El modificador `volatile` establece barreras de memoria que hacen visible la señal de parada de forma inmediata en todos los núcleos sin alojar objetos `AtomicBoolean` adicionales ni adquirir cerrojos en cada iteración de `procesarDirectorio`.
2. **`vistaDosSoportada` en `FiltroExclusiones`**: comienza en `true` y, si el sistema de archivos lanza `UnsupportedOperationException` o `IllegalArgumentException` al consultar `dos:attributes`, pasa una única vez a `false` de forma idempotente, evitando repetir intentos fallidos y captura de excepciones en el resto de la ejecución.

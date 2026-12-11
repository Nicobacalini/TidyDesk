# 6. Plan de Implementación: Buscador de Archivos Duplicados por Hash

Guía técnica y hoja de ruta paso a paso para agregar detección de archivos duplicados en **TidyDesk** reutilizando el motor concurrente `motor`, apuntando por defecto a la carpeta de usuario (`user.home`), con compatibilidad Linux/Windows y mínimo I/O de disco.

> [!IMPORTANT]
> **Alcance y límites conocidos de la v1:**
> - **Solo lectura:** detección y reporte ordenado por espacio recuperable. El borrado o cuarentena queda fuera de esta versión hasta contar con confirmación interactiva y verificación byte a byte.
> - **Hard links por SO:** en Linux/macOS se deduplican mediante `attrs.fileKey()`. En Windows sobre OpenJDK `BasicFileAttributes.fileKey()` devuelve `null`, por lo que dos *hard links* NTFS se reportarán como candidatos independientes en v1.
> - **Cancelación:** se garantiza cancelación cooperativa limpia vía `Thread.interrupt()` entre etapas y dentro del *streaming* de lectura (`Ctrl+C` en terminal finaliza la JVM por `SIGINT` del sistema operativo).

---

## 1. Estrategia Central: Embudo de 3 Etapas

Calcular el hash completo de cada archivo exige leer el 100 % del disco. En carpetas de usuario, ~85–95 % de los archivos tienen un tamaño único y la mayoría de los empates restantes difieren en los primeros o últimos kilobytes. El diseño elimina candidatos de forma progresiva antes de leer contenido completo:

```mermaid
flowchart TD
    A["Inicio: user.home validado (poda temprana en subdirectorios)"] --> B["Etapa 1: Agrupar por tamaño exacto<br/>(0 bytes leídos, usa attrs.size() y attrs.fileKey())"]
    B --> C{"¿Abortado o < 2 archivos?"}
    C -- Sí --> X1["Cortar / Descartar (~90% de archivos)"]
    C -- No --> D{"¿Tamaño <= 16 KB?"}
    D -- Sí --> F["Etapa 3: Hash completo SHA-256<br/>(streaming 64 KB + verifica bytes leídos == tamaño)"]
    D -- No --> E["Etapa 2: Hash parcial<br/>(verifica channel.size() + 4 KB inicio + 4 KB fin)"]
    E --> G{"¿Empate en hash parcial?"}
    G -- No --> X2["Descartar falsos empates"]
    G -- Sí --> F
    F --> H{"¿Empate en SHA-256?"}
    H -- No --> X3["Descartar"]
    H -- Sí --> I["GrupoDuplicados ordenado por<br/>espacio recuperable descendente"]
```

---

## 2. Qué Ignorar y Por Qué (Poda Temprana)

Podar subdirectorios **antes** de apilarlos en la `Deque` de `HiloExploradorBase` evita millones de *syscalls* (`newDirectoryStream` / `readAttributes`) y elimina falsos duplicados que el usuario no debe manipular manualmente. La raíz elegida explícitamente por el usuario siempre se explora aunque su nombre coincida con una regla de exclusión.

### 2.1 Carpetas a excluir por defecto

| Categoría | Estrategia de coincidencia | Carpetas | Por qué excluirlas |
|-----------|----------------------------|----------|--------------------|
| **Dependencias JS/Node** | Nombre simple (`case-insensitive`) | `node_modules`, `.pnpm-store`, `.npm`, `.yarn`, `bower_components` | Contienen decenas de miles de archivos repetidos entre proyectos; borrar uno rompe instalaciones. |
| **Build y artefactos** | Nombre simple (`case-insensitive`) | `target`, `build`, `dist`, `out`, `.gradle`, `.m2`, `obj`, `.next`, `.nuxt`, `.turbo` | Artefactos generados automáticamente que se regeneran al compilar. |
| **Entornos Python / Go / otros** | Nombre simple (`case-insensitive`) | `venv`, `.venv`, `__pycache__`, `.pytest_cache`, `.mypy_cache`, `.tox`, `vendor`, `Pods`, `.cargo` | Librerías de terceros y bytecode compilado repetidos entre repositorios. |
| **Control de versiones e IDEs** | Nombre simple (`case-insensitive`) | `.git`, `.svn`, `.hg`, `.idea`, `.vs`, `.eclipse` | Objetos internos de control de versiones o índices de IDE que no son archivos del usuario. |
| **Cachés y almacenamiento interno** | Nombre simple (`case-insensitive`) | `.cache`, `.thumbnails`, `__MACOSX`, `IndexedDB`, `CacheStorage`, `Code Cache`, `GPUCache`, `DawnCache`, `ShaderCache` | Archivos volátiles, blobs de IndexedDB y cachés de navegadores/Electron. |
| **Dotfiles y subrutas sobre `user.home`** | Hijas ocultas directas (`.*`) + `Set<Path>` pre-resuelto (con alias `toRealPath()`) | Dotfiles directos en `user.home` (`~/.var`, `~/.config`, `~/.local`, `~/.nvm`, `~/.platformio`, `~/.rustup`, etc.) · Linux: `go/pkg`, `snap`, `miniconda3`, `.local/share/{Trash,flatpak,containers,Steam,Docker,JetBrains,lutris}` · Windows: `AppData` completo (`Local`, `LocalLow`, `Roaming`) · macOS: `Library` completo y paquetes `.app`/`.framework`/`.photoslibrary` | Evita escanear sandboxes Flatpak/Snap, contenedores, toolchains y perfiles de navegador sin bloquear carpetas legítimas del usuario. |
| **Rutas del sistema** | `HiloExploradorBase` (virtuales/firmlinks) + `FiltroExclusiones` (raíces del SO) | Linux: `/proc`, `/sys`, `/dev`, `/run`, `/mnt`, `/media`, `/timeshift`, `/.snapshots`, `/var/lib/{docker,containers,flatpak,snapd}` · macOS: `/dev`, `/System/Volumes/Data` (firmlink APFS), `/System`, `/Volumes`, `/private` · Windows: `System Volume Information`, `$Recycle.Bin`, `$WinREAgent`, `Windows`, `Program Files`, `Program Files (x86)`, `ProgramData`, `Recovery`, `PerfLogs` | Sistemas virtuales, firmlinks duplicados, snapshots Btrfs y binarios del SO. |

> [!TIP]
> **Perfiles de exclusión:** estas exclusiones vienen activas por defecto en `ConfiguracionDuplicados`, con opción interactiva en el menú para incluir carpetas de desarrollo y caché si el usuario requiere una auditoría completa.

### 2.2 Archivos y casos especiales a ignorar

| Caso | Cómo detectarlo | Por qué importa |
|------|-----------------|-----------------|
| **Archivos vacíos (`0 bytes`)** | `attrs.size() < tamanoMinimoBytes` (por defecto `1L`) | Todos los archivos vacíos comparten el mismo hash y eliminarlos recupera `0 bytes`. |
| **Hard links (POSIX)** | `attrs.fileKey() != null` en Linux/macOS | Dos rutas con el mismo *inode* apuntan a los mismos bloques físicos; no son copias independientes. En Windows (`fileKey() == null`) no aplica en v1. |
| **Metadatos del SO** | `Thumbs.db`, `desktop.ini`, `.DS_Store` (`case-insensitive`) | Archivos pequeños creados por el explorador de archivos que generan ruido masivo. |
| **Temporales y locks activos** | Extensiones `.tmp`, `.part`, `.partial`, `.crdownload`, `.opdownload`, `.aria2`, `.!qb`, `.lock`, `.swp`, `.swo` y prefijos `~$` (Office), `.~lock.` (LibreOffice), `._` (AppleDouble) | Archivos transitorios o en descarga que cambian durante el escaneo. |
| **Symlinks y NTFS junctions** | `attrs.isSymbolicLink() \|\| attrs.isOther()` | Ya filtrado en `HiloExploradorBase`; evita ciclos y alias. |
| **Placeholders en la nube (Windows OneDrive)** | Lectura diferida de `dos:attributes` (`OFFLINE` `0x1000`, `RECALL_ON_OPEN` `0x40000`, `UNPINNED` `0x100000`, `RECALL_ON_DATA_ACCESS` `0x400000`) solo sobre candidatos con tamaño repetido | Mantiene cero syscalls extra en archivos de tamaño único y evita que abrir *Files On-Demand* en Etapas 2/3 dispare descargas automáticas desde la nube. |
| **Archivos mutados en vuelo** | `channel.size() != tamanoEtapa1` en Etapa 2 o `bytesLeidos != tamanoEtapa1` en Etapa 3 | Si un archivo se trunca o crece entre Etapa 1 y el hashing, el offset final sería inválido o quedaría agrupado con un tamaño obsoleto; se descarta y contabiliza como omitido. |
| **Archivos bloqueados o borrados en vuelo** | `IOException` / `SecurityException` al abrir o leer en Etapas 2 y 3 | Archivos con bloqueo exclusivo en Windows (SQLite, navegador) o eliminados durante la corrida se omiten y contabilizan sin abortar la búsqueda. |

---

## 3. Decisiones Técnicas de Máxima Eficiencia

| Aspecto | Decisión | Justificación técnica |
|---------|----------|----------------------|
| **Cero syscalls extra en Etapa 1** | Pasar `BasicFileAttributes` al hook de `HiloExploradorBase` | `HiloExploradorBase` ya invoca `Files.readAttributes(..., NOFOLLOW_LINKS)`. Reutilizar `attrs.size()` y `attrs.fileKey()` evita consultar dos veces al kernel por archivo. |
| **Poda única antes de encolar** | Evaluar `debeExplorarDirectorio(entrada)` solo antes de `colaLocal.push(entrada)` | Descarta `node_modules`, `.git` o rutas del `Set<Path>` en `O(1)` con una sola evaluación por subdirectorio y respeta siempre la carpeta raíz elegida por el usuario. |
| **Resolución segura de rutas** | Expandir `~` / `~/...` en `ValidadorRuta` y no caer en `/` si `user.home` falla | En Linux/macOS `Path.of("~/...")` no expande el tilde; y a diferencia del buscador por nombre, caer silenciosamente en la raíz del disco (`/`) para hashear sería muy costoso. |
| **Cero contención en Etapa 1** | `HashMap<Long, List<CandidatoArchivo>>` local por hilo + fusión tras `join()` | Evita contención sobre un mapa concurrente global cuando miles de archivos pequeños coinciden en tamaño; maximiza localidad de caché. |
| **Umbral de hash parcial (`16 KB`)** | Si `size <= 16_384`, pasar directo a Etapa 3 | Abrir y cerrar el archivo dos veces cuesta más que leer `<= 16 KB` completos en una sola pasada. |
| **Ventana de hash parcial** | Verificar `channel.size() == tamano` + `4 KB` inicio + `4 KB` fin vía `FileChannel` | Descarta >99 % de falsos empates en formatos con cabeceras comunes (PDF, MP4, ZIP, PNG) y previene lecturas desplazadas si el archivo cambió de tamaño. |
| **Algoritmo de hash** | `SHA-256` (`MessageDigest.getInstance("SHA-256")`) | OpenJDK acelera `SHA-256` por hardware (**SHA-NI**), logrando alto rendimiento sin riesgo práctico de colisión. |
| **Memoria acotada y sin presión al GC** | Buffer reutilizable `byte[64 * 1024]` y `ByteBuffer` de `4 KB` por hilo trabajador | Evita `Files.readAllBytes()` y mantiene el consumo de heap constante sin importar si se procesan archivos de varios GB. |
| **Clave de hash sin `String` intermedios** | `final class FirmaHash` envolviendo `byte[]` (`Arrays.equals` / `Arrays.hashCode`) | Solo se convierte a hexadecimal el resultado final de los grupos duplicados confirmados. |
| **Pool de I/O acotado para Etapas 2 y 3** | `ExecutorService` fijo con `Math.min(availableProcessors(), 4)` hilos | Evita saturar discos mecánicos (HDD) o ancho de banda de memoria al hashear archivos grandes en paralelo. |
| **Ordenamiento por impacto** | Ordenar por `(rutas.size() - 1) * tamanoBytes` descendente | Prioriza en pantalla los grupos que más espacio real permiten recuperar. |

---

## 4. Encaje en la Arquitectura de TidyDesk

El diseño respeta el principio Abierto/Cerrado (OCP) definido en [01_arquitectura_y_patrones.md](../01_arquitectura_y_patrones.md): el paquete `motor` se extiende de forma mínima y retrocompatible, y toda la lógica de duplicados vive aislada en un paquete nuevo.

```text
TidyDesk/
├── src/
│   ├── Main.java
│   ├── menu/
│   │   └── Menu.java                        # Agrega opción "2. Buscar archivos duplicados (por hash)" y poda S/n en opción 1
│   ├── motor/
│   │   ├── HiloExploradorBase.java          # Agrega hooks (debeExplorarDirectorio, procesarArchivo con attrs, enlace y fin de directorio)
│   │   ├── SupervisorExploracion.java       # Agrega helper ejecutarConTrabajadores(...) para centralizar hilos y join()
│   │   └── ValidadorRuta.java               # Agrega expansión de '~' y resolución defensiva de user.home
│   ├── buscadorArchivo/                     # Reutiliza ejecutarConTrabajadores y suma FiltroRutasBusqueda (poda opcional O(1))
│   └── buscadorDuplicados/                  # Nuevo paquete
│       ├── ConfiguracionDuplicados.java     # record: ruta validada, tamaño mínimo, exclusiones, hilos I/O
│       ├── FiltroExclusiones.java           # Poda O(1) por nombre + Set<Path> sobre user.home + filtro cloud/temporales
│       ├── HiloRecolectorTamano.java        # Subclase de HiloExploradorBase (Etapa 1 sin contención)
│       ├── FirmaHash.java                   # Clave inmutable byte[] con equals/hashCode y aHexadecimal()
│       ├── CalculadorHash.java              # Etapa 2 (cabeza+cola con validación de tamaño) y Etapa 3 (SHA-256 streaming)
│       ├── GrupoDuplicados.java             # record: tamaño, hash hex, rutas inmutables, espacioRecuperableBytes()
│       ├── ResultadoDuplicados.java         # record: grupos ordenados, métricas del embudo, omitidos, duración, abortado
│       └── BuscadorDuplicados.java          # Fachada que orquesta las 3 etapas con corte temprano ante aborto
└── test/                                    # Suite de pruebas automatizadas para motor y buscadorDuplicados
```

---

## 5. Hoja de Ruta Paso a Paso

### Fase 0 — Base de pruebas automatizadas
1. Crear la estructura `test/` y configurar la ejecución reproducible de pruebas (JUnit 5 o arnés liviano con `javac` / `java -ea` sin dependencias pesadas, alineado con el resto del repositorio).
2. Agregar un test de regresión base sobre `BuscadorLocal` y `ValidadorRuta` para fijar el comportamiento actual antes de modificar `motor`.

### Fase 1 — Extender `HiloExploradorBase`, `SupervisorExploracion` y `ValidadorRuta` sin romper compatibilidad
1. En `HiloExploradorBase`, convertir `procesarArchivo(Path archivo)` de `abstract` a implementación vacía por defecto (`protected void procesarArchivo(Path archivo) {}`) para que las nuevas subclases puedan sobrescribir únicamente la sobrecarga con atributos sin dejar métodos muertos y manteniendo 100 % compatible a `HiloTrabajadorBuscador`.
2. Agregar los 4 *hooks* protegidos con implementación por defecto para modificar `HiloExploradorBase.java` una única vez para toda la suite (Planes 06–11):
   ```java
   protected boolean debeExplorarDirectorio(Path directorio) {
       return true;
   }

   protected void procesarArchivo(Path archivo, BasicFileAttributes attrs) {
       procesarArchivo(archivo);
   }

   protected void procesarEnlaceSimbolico(Path enlace, BasicFileAttributes attrs) {
   }

   protected void alFinalizarDirectorio(
           Path directorio, int subdirectoriosApilados, int archivosRegulares, int entradasOmitidas) {
   }
   ```
   - Invocar `debeExplorarDirectorio(entrada)` **únicamente** dentro de `if (attrs.isDirectory())` junto a `!esRutaExcluida(entrada)` antes de `colaLocal.push(entrada)` (nunca al inicio de `procesarDirectorio(dir)`), de modo que la carpeta raíz elegida por el usuario siempre sea explorada.
   - Separar `if (attrs.isSymbolicLink() || attrs.isOther())` en dos bloques para incrementar `entradasOmitidas` en ambos casos e invocar `procesarEnlaceSimbolico(entrada, attrs)` únicamente sobre enlaces simbólicos reales antes del `continue` (preservando la garantía anticiclos y excluyendo *junctions*/*pipes* de `isOther()`).
   - Invocar `procesarArchivo(entrada, attrs)` para archivos regulares y `alFinalizarDirectorio(...)` **únicamente** cuando el bucle del `DirectoryStream` concluya de forma normal (nunca tras un `return` temprano por `supervisor.estaFinalizado()` ni dentro del bloque `catch`).
3. En `SupervisorExploracion`, agregar el helper `<T extends HiloExploradorBase> List<T> ejecutarConTrabajadores(Path rutaInicial, IntFunction<T> fabrica)` que encapsule la creación del arreglo `Thread[]`, el arranque, el bucle `join()` y el manejo de `InterruptedException` (`supervisor.abortar()` + `t.interrupt()`), evitando replicar ese código en las 6 fachadas nuevas.
4. En `ValidadorRuta`:
   - Soportar expansión de `~` y `~/...` (o `~\...`) en `normalizarEntradaRuta` cuando `user.home` esté definido y no sea vacío.
   - Exponer un método auxiliar `obtenerUserHomeValido()` (`Optional<Path>` o equivalente) que verifique que `user.home` exista y sea directorio listable, sin caer en `/` ni `C:\`.
5. **Verificación:** pasar el test de regresión de `BuscadorLocal` y nuevos tests de `ValidadorRuta` (`~`, `~/subcarpeta`, comillas y rutas inválidas) y de exploración sobre una raíz cuyo nombre coincida con una carpeta excluida.

### Fase 2 — Configuración y `FiltroExclusiones`
1. Crear `ConfiguracionDuplicados` (`record`) con validaciones en su constructor compacto:
   - `rutaInicial`: `Path` o `String` (por defecto `ValidadorRuta.obtenerUserHomeValido()`; si no está disponible, exige ruta explícita).
   - `tamanoMinimoBytes`: `1L` (`>= 1L` por defecto para ignorar archivos vacíos).
   - `excluirCarpetasRuido`: `true`.
   - `hilosLecturaIo`: `Math.min(Runtime.getRuntime().availableProcessors(), 4)` (`>= 1`).
2. Crear `FiltroExclusiones`:
   - Precalcular en construcción un `Set<String>` con nombres simples en minúsculas (`Locale.ROOT`), las raíces de `user.home` (normalizada + `toRealPath()`) para podar dotfiles directos (`~/.var`, `~/.config`, `~/.local`, etc.) y un `Set<Path>` pre-resuelto para raíces del sistema y subrutas multi-segmento (`go/pkg`, `snap`, `AppData`, `Library`, `.local/share/{Trash,flatpak,containers,...}`).
   - `esCarpetaExcluida(Path dir)`: retorna `true` si pertenece a `rutasAbsolutasExcluidas`, si es un dotfile directo bajo `user.home`, si su nombre en minúsculas está en `NOMBRES_CARPETAS_EXCLUIDAS` o si corresponde a un paquete `.app`/`.framework`/`.photoslibrary` o raíz de Windows.
   - `esArchivoExcluido(Path archivo, BasicFileAttributes attrs)`: descarta en Etapa 1 (con cero *syscalls* extra) `attrs.size() < tamanoMinimoBytes`, metadatos (`thumbs.db`, `desktop.ini`, `.ds_store`), prefijos (`~$`, `.~lock.`, `._`) y extensiones temporales (`.tmp`, `.part`, `.partial`, `.crdownload`, `.opdownload`, `.aria2`, `.!qb`, `.lock`, `.swp`, `.swo`); `esPlaceholderNube(Path)` consulta `Files.getAttribute(archivo, "dos:attributes", NOFOLLOW_LINKS)` (bits `0x1000`, `0x40000`, `0x100000`, `0x400000`) de forma diferida en `fusionarCandidatos` únicamente sobre tamaños repetidos.
3. **Verificación:** tests unitarios para coincidencia `case-insensitive` (`NODE_MODULES`, `Thumbs.db`), exclusión exacta de `.local/share/Trash` y `AppData/Local/Temp` sin excluir una carpeta `/proyecto/Temp`, y descarte de archivos de `0 bytes`.

### Fase 3 — Etapa 1: `HiloRecolectorTamano` (Agrupación por tamaño)
1. Implementar `HiloRecolectorTamano extends HiloExploradorBase` con estado 100 % local al hilo (cero *locks*):
   - `record CandidatoArchivo(Path ruta, long tamano, Object fileKey)` almacenado en `Map<Long, List<CandidatoArchivo>>` local por hilo.
   - Contadores locales de archivos evaluados y archivos descartados por filtro o atributos.
2. Sobrescribir `debeExplorarDirectorio(Path)` delegando en `FiltroExclusiones` cuando `excluirCarpetasRuido` esté activo.
3. Sobrescribir `procesarArchivo(Path, BasicFileAttributes)`:
   - Si `filtro.esArchivoExcluido(archivo, attrs)` → contabilizar y retornar.
   - Registrar `new CandidatoArchivo(archivo, attrs.size(), attrs.fileKey())` en `candidatosPorTamano.computeIfAbsent(attrs.size(), ...)`.
4. Al finalizar el `join()` en `BuscadorDuplicados` (solo si `!supervisor.huboAborto()`):
   - Fusionar los mapas locales en un `Map<Long, List<Path>>`, deduplicando globalmente cualquier entrada con `fileKey != null` ya vista en un `Set<Object>` global (filtra *hard links* incluso si dos hilos distintos visitaron sus directorios).
   - Conservar únicamente los tamaños con `lista.size() >= 2`.
5. **Verificación:** test con archivos únicos, duplicados reales, archivos `0 bytes` y dos *hard links* POSIX al mismo archivo (en Linux/macOS debe quedar 1 solo candidato y 0 grupos duplicados).

### Fase 4 — Etapas 2 y 3: `CalculadorHash` y `FirmaHash`
1. Crear `FirmaHash` (envoltura inmutable sobre copia defensiva o arreglo interno `byte[]`, con `equals`, `hashCode` precalculado o `Arrays.hashCode`, y `aHexadecimal()` con `HexFormat.of()`).
2. Crear `CalculadorHash`:
   - Constantes: `BLOQUE_PARCIAL_BYTES = 4 * 1024`, `UMBRAL_HASH_PARCIAL = 16 * 1024`, `TAMANO_BUFFER_STREAMING = 64 * 1024`.
   - **`calcularHashParcial(Path archivo, long tamanoEsperado, MessageDigest md, ByteBuffer buf)`**:
     - Abre `FileChannel.open(archivo, StandardOpenOption.READ)`.
     - Verifica `channel.size() == tamanoEsperado`; si difiere, señaliza archivo mutado en vuelo para omitirlo.
     - `md.reset()`.
     - **Bloque inicial (`pos = 0`):** ejecuta `buf.clear()`, lee en bucle `channel.read(buf, leidos)` hasta completar `BLOQUE_PARCIAL_BYTES` (si `read` devuelve `-1` antes de llenar los `4 KB`, descarta como truncado en vuelo), llama a `buf.flip()` y luego a `md.update(buf)`.
     - **Bloque final (`pos = tamanoEsperado - BLOQUE_PARCIAL_BYTES`):** ejecuta `buf.clear()`, lee en bucle `channel.read(buf, pos + leidos)` hasta completar `BLOQUE_PARCIAL_BYTES` (misma guarda ante `-1`), llama a `buf.flip()` y luego a `md.update(buf)`.
     - Retorna `new FirmaHash(md.digest())`.
   - **`calcularHashCompleto(Path archivo, long tamanoEsperado, MessageDigest md, byte[] buffer)`**:
     - `md.reset()`, abre `Files.newInputStream(archivo)` y lee en bucle con `buffer` de `64 KB`, acumulando `bytesLeidos`.
     - Verifica `Thread.currentThread().isInterrupted()` en cada iteración para abortar rápido archivos de varios GB.
     - Verifica al llegar a EOF que `bytesLeidos == tamanoEsperado` (si mutó durante la lectura, se descarta como omitido).
     - Retorna `new FirmaHash(md.digest())`.
   - Reutilizar `MessageDigest`, `byte[64 * 1024]` y `ByteBuffer` mediante `ThreadLocal` dentro de los hilos del pool de I/O.
3. **Verificación:**
   - Dos archivos `> 32 KB` con igual cabecera de `4 KB` y distinto final → distinto hash parcial.
   - Dos archivos `> 32 KB` con igual inicio y fin pero distinto centro → empatan en Etapa 2 y se separan en Etapa 3.
   - Archivo truncado o ampliado tras Etapa 1 (`tamanoEsperado` distinto al tamaño actual) → se contabiliza como omitido sin lanzar excepción no controlada ni generar falso duplicado.

### Fase 5 — Fachada `BuscadorDuplicados` y Records de Resultado
1. Crear `GrupoDuplicados` (`record` con rutas ordenadas lexicográficamente en una lista inmodificable mediante `.stream().sorted(...).toList()` para salida determinista y `espacioRecuperableBytes()`).
2. Crear `ResultadoDuplicados` (`record` con grupos ordenados por impacto, archivos escaneados, candidatos por tamaño, candidatos Etapa 2, candidatos Etapa 3, archivos omitidos por E/S o mutación en vuelo, carpetas inaccesibles, bytes totales recuperables, duración en ms y `abortado`).
3. Implementar `BuscadorDuplicados.ejecutar(ConfiguracionDuplicados config)` y la sobrecarga reutilizable `ejecutarDesdeCandidatos(ConfiguracionDuplicados config, Map<Long, List<Path>> candidatosEtapa1, long archivosEscaneados, int carpetasInaccesibles)`:
   - Validar carpeta inicial con `ValidadorRuta.validarCarpeta(...)`.
   - Ejecutar **Etapa 1** con `SupervisorExploracion.ejecutarConTrabajadores(...)` + `HiloRecolectorTamano`.
   - **Corte temprano:** si `supervisor.huboAborto()` o el hilo coordinador fue interrumpido, devolver de inmediato `ResultadoDuplicados` con `abortado = true` y lista vacía, **sin iniciar Etapas 2 ni 3**.
   - Delegar en `ejecutarDesdeCandidatos(...)` la fase de hashing: dividir los grupos con `>= 2` rutas en `chicos` (`tamano <= 16 KB` → directo a Etapa 3) y `grandes` (`tamano > 16 KB` → Etapa 2 y luego Etapa 3 para los empates). Así el Diagnóstico Integral (Plan 11) puede confirmar duplicados reales sin volver a recorrer el disco.
   - Ejecutar Etapas 2 y 3 por lotes (`ejecutarLoteHashing`) en un `ExecutorService` fijo de `config.hilosLecturaIo()` hilos (liberando buffers `ThreadLocal` al cerrar cada hilo), capturando `IOException | SecurityException` por archivo (incrementando `archivosOmitidos`) y cerrando el pool en `finally` con `awaitTermination(2s)` y preservación de `Thread.currentThread().interrupt()`.
   - Ordenar los grupos finales por `espacioRecuperableBytes()` descendente (desempatando por tamaño unitario y primera ruta) y retornar `ResultadoDuplicados`.
4. **Verificación:** test de integración combinando únicos, vacíos, *hard links*, falsos empates cabeza+cola, duplicados reales, archivo mutado entre etapas, carpeta raíz con nombre excluido e interrupción cooperativa.

### Fase 6 — Integración en `Menu`
1. Agregar la opción `2. Buscar archivos duplicados (por hash)` en [Menu.java](../../src/menu/Menu.java).
2. Resolver la ruta sugerida con `ValidadorRuta.obtenerUserHomeValido()`:
   - Si existe, mostrarla como valor por defecto al presionar Enter.
   - Si no existe o no es listable, solicitar una ruta explícita al usuario (nunca usar `/` ni `C:\` por defecto).
3. Consultar si se desean excluir carpetas de desarrollo y caché (`S/n`, por defecto `S`).
4. Mostrar el reporte formateado con unidades legibles (`B`, `KB`, `MB`, `GB`), acotado en pantalla a los primeros `50` grupos de mayor impacto (`MAX_GRUPOS_MOSTRADOS`), métricas del embudo (escaneados → candidatos por tamaño → candidatos por hash parcial → hash completo → grupos confirmados), archivos/carpetas omitidos y espacio total recuperable.

---

## 6. Checklist de Aceptación y Benchmarks

- [x] Suite en `test/` verde (`43` pruebas, `0` fallos), pipeline CI multiplataforma ([.github/workflows/ci.yml](../../.github/workflows/ci.yml)) y `HiloExploradorBase` 100 % retrocompatible con `BuscadorLocal` / `HiloTrabajadorBuscador`.
- [x] Subcarpetas de ruido (`node_modules`, `.git`, `target`, `build`, `venv`, `.cache`), dotfiles directos en `user.home` y subrutas pre-resueltas (`go/pkg`, `AppData`, `Library`, `.local/share/flatpak`, etc.) se podan en `O(1)` antes de apilarse, sin impedir escanear una raíz elegida explícitamente por el usuario.
- [x] `ValidadorRuta` expande `~` / `~/...`, rechaza `~` no expandible si `user.home` no está definido, y el flujo de duplicados nunca cae silenciosamente en `/` ni `C:\`.
- [x] Archivos de `0 bytes`, *hard links* POSIX (`fileKey() != null`), symlinks, *NTFS junctions*, placeholders *offline* en Windows (`dos:attributes`) y metadatos/temporales (`Thumbs.db`, `.DS_Store`, `~$*`, `.~lock.*`, `._*`) no producen falsos duplicados ni descargas fantasma.
- [x] Archivos modificados, bloqueados o eliminados entre Etapa 1 y Etapas 2/3 (`channel.size() != tamanoEsperado` o `IOException`) se contabilizan como omitidos sin abortar la corrida.
- [x] Ningún archivo se carga completo en RAM (lectura por *streaming* con buffer reutilizable de `64 KB` por hilo y liberación de `ThreadLocal` al cerrar el pool).
- [x] `Thread.interrupt()` aborta limpiamente Etapa 1 (cortando antes de lanzar Etapas 2/3) y cancela en vuelo los lotes de hashing en Etapas 2/3 esperando la liberación de descriptores (`awaitTermination`).
- [ ] Benchmark medido sobre `user.home` real en **Linux** (completado) y **Windows** (pendiente en host Windows):
  - **Linux (`/home/nico`, `-Xmx512m`):**
    - Antes de podar sandboxes/toolchains/dotfiles: `38.090 ms` | `785.246` escaneados → `439.750` en Etapa 3 (`56,0 %`) → `37.380` grupos (`4,28 GB` contaminados por Flatpak, `go/pkg` e IndexedDB).
    - Con perfil de exclusión ajustado y hashing por lotes: **`191 ms` (`200x` más rápido)** | `5.863` escaneados → `191` en Etapa 2 → `1.623` en Etapa 3 → **`222` grupos reales** (`41,91 MB` recuperables, salida acotada a Top 50 en consola).

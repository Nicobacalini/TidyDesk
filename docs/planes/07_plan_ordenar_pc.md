# 7. Plan de Implementación: Organizador Inteligente de Archivos (`Ordenar PC`)

Guía técnica y hoja de ruta paso a paso para agregar clasificación y organización automática de archivos por categoría (`.pdf`, `.mp4`, `.mp3`, imágenes, comprimidos, etc.) en **TidyDesk**, reutilizando el motor concurrente `motor` con operaciones atómicas `O(1)` a nivel de sistema de archivos, vista previa obligatoria (*Dry-Run*) y reversión instantánea (*Undo*).

> [!IMPORTANT]
> **Dos modos de alcance seleccionables por el usuario:**
> 1. **Modo Carpeta Puntual:** organiza únicamente `Descargas`, `Escritorio` (resueltas automáticamente en Linux y Windows) o una ruta específica ingresada por el usuario, protegiendo cualquier proyecto contenido adentro.
> 2. **Modo Stock (`user.home` completo):** recorre toda la carpeta de usuario clasificando archivos sueltos hacia carpetas destino canónicas, aplicando un **Escudo de Integridad** que poda en `O(1)` carpetas ocultas, configuraciones de aplicaciones y árboles de proyectos de software o videojuegos.

> [!CAUTION]
> **Invariantes de seguridad de datos (innegociables en v1):**
> - **Prohibido barrer la raíz del sistema (`/` o `C:\`):** nunca se tocan binarios del sistema operativo, librerías ni `Program Files` / `/usr`.
> - **Cero sobrescrituras (`NO REPLACE_EXISTING`):** las colisiones de nombre se resuelven en memoria (`archivo (1).pdf`) y `Files.move` jamás reemplaza un archivo existente en disco.
> - **Simulación previa (*Dry-Run*) antes de mover:** el motor primero calcula y muestra el plan completo sin modificar el disco; solo ejecuta los movimientos tras confirmación explícita del usuario, registrando cada operación en un diario de reversión (*Undo Log*).

---

## 1. Estrategia Central: Arquitectura de 3 Fases (Separación Lectura / Escritura)

Mover archivos mientras múltiples hilos exploran el árbol en paralelo provoca condiciones de carrera al crear carpetas, choques de nombres no deterministas y el riesgo de que otro hilo vuelva a escanear la carpeta destino recién creada. Por eso el diseño separa estrictamente la **exploración concurrente** de la **planificación en RAM** y la **ejecución atómica por metadatos**:

```mermaid
flowchart TD
    A["Selección de alcance en Menu<br/>(Descargas / Escritorio / Ruta puntual / Stock user.home)"] --> B["Fase 1: Exploración concurrente lock-free<br/>(HiloRecolectorOrganizacion hereda de HiloExploradorBase)"]
    B --> C["Poda temprana O(1): ocultos, cachés,<br/>carpetas destino y raíces de proyectos (.git, package.json, pom.xml)"]
    C --> D["Filtro de archivo: extensión conocida,<br/>cooldown >= 60s sin escritura, no placeholder cloud"]
    D --> E["Fase 2: Planificación determinista en RAM (1 hilo tras join)<br/>Valida mismo FileStore, idempotencia y resuelve colisiones"]
    E --> F["Presenta Resumen Dry-Run al usuario<br/>(cantidad y peso por categoría, omitidos, colisiones renombradas)"]
    F --> G{"¿Usuario confirma ejecución?"}
    G -- No --> X["Cancelar (0 cambios en disco)"]
    G -- Sí --> H["Fase 3: Ejecución O(1) vía rename() atómico<br/>+ escritura incremental de Undo Log (.tsv)"]
    H --> I["ResultadoEjecucion + posibilidad de revertir en O(1)"]
```

---

## 2. Modos de Alcance y Escudo de Integridad

### 2.1 Comparativa de modos de ejecución

| Modo | Raíz explorada | Dónde crea las subcarpetas destino | Poda aplicada |
|------|----------------|------------------------------------|---------------|
| **1. Descargas** | Carpeta `Downloads` / `Descargas` del usuario (XDG en Linux, perfil en Windows) | Dentro de la misma carpeta (`Descargas/Documentos`, `Descargas/Videos`, etc.) | Carpetas destino del propio organizador + raíces de proyectos + carpetas de ruido |
| **2. Escritorio** | Carpeta `Desktop` / `Escritorio` del usuario | Dentro de `Escritorio/<Categoria>` | Igual al anterior |
| **3. Carpeta específica** | Ruta validada con `ValidadorRuta` (soporta `~`) | Dentro de `<RutaElegida>/<Categoria>` | Igual al anterior |
| **4. Stock (`user.home`)** | `ValidadorRuta.obtenerUserHomeValido()` | Directorio central `user.home/TidyDesk_Ordenado/<Categoria>` (o carpetas XDG equivalentes si residen en el mismo `FileStore`) | **Escudo completo de `user.home`** (sección 2.2) |

### 2.2 Qué proteger y por qué en Modo Stock (`user.home`)

Al barrer `user.home`, un archivo `.pdf`, `.mp4`, `.mp3` o `.png` solo debe moverse si es un archivo suelto del usuario, nunca si forma parte de una aplicación, configuración o repositorio.

| Barrera de poda | Cómo se detecta en `O(1)` antes de `colaLocal.push()` | Qué protege |
|-----------------|-------------------------------------------------------|-------------|
| **1. Directorios ocultos y de configuración** | `nombre.startsWith(".")` en Linux/macOS (`Locale.ROOT`) + atributo `attrs.isHidden()` o rutas `AppData`, `Saved Games`, `Searches`, `Contacts`, `Links` en Windows | Configuraciones (`.config`, `.local`, `.ssh`, `.mozilla`), cachés, perfiles de navegador y datos internos de apps. |
| **2. Raíces de proyectos y entornos de desarrollo** | Existencia (`Files.exists(..., NOFOLLOW_LINKS)`) de al menos un archivo centinela en el directorio: `.git`, `.svn`, `.hg`, `pom.xml`, `build.gradle`, `build.gradle.kts`, `package.json`, `Cargo.toml`, `go.mod`, `pyproject.toml`, `requirements.txt`, `Makefile`, `CMakeLists.txt`, `.sln`, `.idea`, `.vscode`, `.tidydesk-ignore` | Evita desarmar repositorios de código (ej. sacar `docs/manual.pdf` o `assets/intro.mp4` de un proyecto). Si da positivo, se poda el árbol completo. |
| **3. Librerías de terceros, juegos y contenedores** | Nombres de carpeta excluidos (compartidos con `FiltroExclusiones` del plan 06 + `Steam`, `Epic Games`, `Lutris`, `Snap`, `VirtualBox VMs`, `Docker`) | Impide romper instalaciones de juegos, máquinas virtuales o paquetes locales. |
| **4. Carpetas destino, bibliotecas estructuradas e historial de TidyDesk** | `Set<Path>` con las rutas destino de categorías, `~/.tidydesk` y, en modo `STOCK_USER_HOME`, las subcarpetas internas de bibliotecas estándar (`Documentos/<Subcarpeta>`, `Imagenes/<Album>`, `Videos/<Subcarpeta>`, `Musica/<Subcarpeta>`, `Ofimatica/<Subcarpeta>`, `Comprimidos/<Subcarpeta>`, `Instaladores/<Subcarpeta>`) | Garantiza **idempotencia** (ejecutar dos veces mueve `0` archivos, sin anidar `Documentos/Documentos`) y protege álbumes o carpetas temáticas ya organizadas por el usuario dentro de sus bibliotecas estándar, moviendo solo archivos sueltos dispersos en `user.home`, `Descargas`, `Escritorio` y carpetas no estructuradas. |
| **5. Cruce de partición / disco (`FileStore`)** | `Files.getFileStore(dir).equals(fileStoreDestino)` | En Linux es habitual montar otro disco dentro de `~/mnt` o `~/Datos`. Si cambia el `FileStore`, `rename()` `O(1)` es imposible; se omite y reporta para no disparar copias físicas masivas de varios GB. |

### 2.3 Archivos individuales que nunca deben moverse

| Caso | Regla de descarte | Justificación |
|------|-------------------|---------------|
| **Archivos en uso o descarga activa (*Cooldown*)** | `instanteInicio - attrs.lastModifiedTime().toMillis() < 60_000` o extensiones `.part`, `.crdownload`, `.tmp`, `.opdownload`, `.lock`, prefijo `~$` | Evita mover un `.mp4` que OBS está grabando en vivo o un `.pdf` que el navegador aún está escribiendo. |
| **Extensiones ejecutables, código o configuración suelta** | Solo se mueven extensiones presentes en el catálogo explícito (*whitelist*), nunca por descarte (*"Otros"* desactivado por defecto) | Mover un `.dll`, `.so`, `.jar`, `.sh`, `.bat`, `.env` o `.db` suelto rompe scripts o accesos directos del usuario. |
| **Placeholders en la nube (OneDrive / iCloud)** | Bits `dos:attributes` `OFFLINE` (`0x1000`) / `RECALL_ON_DATA_ACCESS` (`0x400000`) en Windows y `isSymbolicLink() \|\| isOther()` | Evita desincronizar carpetas respaldadas o disparar hidratación de archivos remotos. |
| **Archivos vacíos (`0 bytes`)** | `attrs.size() == 0` | Suelen ser *locks* o marcadores temporales vacíos. |

---

## 3. Catálogo de Categorías por Defecto (Extensible y `O(1)`)

La clasificación usa un `Map<String, CategoriaArchivo>` inmutable construido en el arranque (búsqueda en `O(1)` extrayendo el sufijo tras el último `.` en minúsculas con `Locale.ROOT`, sin expresiones regulares ni `split()`):

| Categoría (`enum CategoriaArchivo`) | Carpeta destino | Extensiones incluidas |
|-------------------------------------|-----------------|-----------------------|
| `DOCUMENTOS` | `Documentos` | `pdf`, `doc`, `docx`, `odt`, `txt`, `rtf`, `epub`, `mobi` |
| `HOJAS_Y_PRESENTACIONES` | `Ofimatica` | `xls`, `xlsx`, `ods`, `csv`, `ppt`, `pptx`, `odp` |
| `IMAGENES` | `Imagenes` | `jpg`, `jpeg`, `png`, `webp`, `gif`, `svg`, `bmp`, `heic`, `tiff`, `raw` |
| `VIDEOS` | `Videos` | `mp4`, `mkv`, `avi`, `mov`, `webm`, `flv`, `wmv`, `m4v` |
| `AUDIO` | `Audio` | `mp3`, `wav`, `flac`, `aac`, `ogg`, `m4a`, `opus`, `wma` |
| `COMPRIMIDOS` | `Comprimidos` | `zip`, `rar`, `7z`, `tar`, `gz`, `bz2`, `xz`, `zst` |
| `INSTALADORES` | `Instaladores` | `deb`, `rpm`, `appimage`, `exe`, `msi`, `dmg`, `iso` |

---

## 4. Decisiones Técnicas de Máxima Eficiencia

| Aspecto | Decisión | Justificación técnica |
|---------|----------|----------------------|
| **Movimiento en `O(1)` real (cero copia de bloques)** | Validar mismo `FileStore` y usar `Files.move` con `ATOMIC_MOVE` (con *fallback* local sin `REPLACE_EXISTING`) | En el mismo sistema de archivos (`ext4`, `btrfs`, `XFS`, `NTFS`), el kernel ejecuta `rename()`: actualiza únicamente las entradas de directorio manteniendo el mismo *inode*, moviendo un video de `10 GB` en microsegundos. |
| **Sinergia directa con el Plan 06 (`motor`)** | Reutilizar los mismos dos *hooks* de `HiloExploradorBase` (`debeExplorarDirectorio` y `procesarArchivo(Path, BasicFileAttributes)`) | No se duplica maquinaria concurrente ni se vuelve a modificar `SupervisorExploracion`. |
| **Cero contención en Fase 1** | `ArrayList<CandidatoMovimiento>` privado por cada `HiloRecolectorOrganizacion` | Ningún hilo compite por cerrojos ni colas compartidas mientras recorre el árbol de directorios. |
| **Resolución de colisiones en memoria (`O(1)` por destino)** | Precargar una sola vez los nombres existentes de cada carpeta destino en un `HashSet<String>` antes de asignar nombres finales | Evita invocar `Files.exists()` en un bucle en disco por cada `documento (1).pdf`, `documento (2).pdf` y previene condiciones de carrera *TOCTOU* entre hilos. |
| **Detección barata de raíces de proyecto** | Comprobar centinelas frecuentes primero (`.git`, `package.json`, `pom.xml`) en cortocircuito | En cuanto el primer centinela existe (`lstat`), corta la evaluación y poda miles de archivos e hijos de ese repositorio. |
| **Creación agrupada de directorios** | `Files.createDirectories` ejecutado una sola vez por categoría con al menos 1 movimiento | Evita crear carpetas vacías para categorías sin archivos y ahorra miles de *syscalls* redundantes antes de cada `Files.move`. |
| **Diario de reversión (*Undo Log*) append-only** | Archivo `~/.tidydesk/historial/undo-<epochMs>.tsv` escrito con `BufferedWriter` | Permite deshacer en milisegundos toda la corrida en orden inverso incluso si la ejecución se canceló a mitad de camino. |

---

## 5. Encaje en la Arquitectura de TidyDesk

```text
TidyDesk/
├── src/
│   ├── Main.java
│   ├── menu/
│   │   └── Menu.java                             # Agrega opción "3. Ordenar archivos de la PC" y "4. Deshacer último ordenamiento"
│   ├── motor/
│   │   ├── HiloExploradorBase.java               # Hooks ya previstos en Plan 06
│   │   ├── SupervisorExploracion.java            # Sin cambios
│   │   └── ValidadorRuta.java                    # Resolución de user.home, '~', Descargas y Escritorio (XDG / Windows)
│   ├── buscadorArchivo/                          # Sin cambios
│   ├── buscadorDuplicados/                       # Paquete del Plan 06 (independiente)
│   └── organizadorArchivos/                      # Nuevo paquete aislado
│       ├── ModoAlcance.java                      # enum: DESCARGAS, ESCRITORIO, CARPETA_ESPECIFICA, STOCK_USER_HOME
│       ├── CategoriaArchivo.java                 # enum y mapa inmutable O(1) extensión -> categoría
│       ├── ConfiguracionOrganizador.java         # record: modo, rutaRaiz, carpetaDestinoBase, cooldownMs
│       ├── EscudoIntegridad.java                 # Poda de ocultos, destinos, otro FileStore y detector de proyectos (.git, etc.)
│       ├── HiloRecolectorOrganizacion.java       # Subclase de HiloExploradorBase (Fase 1 sin locks)
│       ├── MovimientoPropuesto.java              # record: origen, destinoFinal, categoria, tamanoBytes, renombradoPorColision
│       ├── PlanOrganizacion.java                 # record (Dry-Run): lista inmutable de movimientos, métricas por categoría, omitidos
│       ├── RegistroReversion.java                # Escritura y lectura del Undo Log (.tsv) + reversión inversa segura
│       ├── ResultadoOrganizacion.java            # record: movidos, fallidos, bytesOrganizados, rutaUndoLog, duracionMs, abortado
│       └── OrganizadorLocal.java                 # Fachada: planificar(config) -> PlanOrganizacion y ejecutar(plan) -> ResultadoOrganizacion
└── test/                                         # Pruebas unitarias y de integración sobre árboles temporales
```

---

## 6. Hoja de Ruta Paso a Paso

### Fase 1 — Resolución multiplataforma de carpetas de usuario (`ValidadorRuta`)
1. Reutilizar los *hooks* de `HiloExploradorBase` ya implementados en la Fase 1 de [06_plan_buscador_duplicados.md](06_plan_buscador_duplicados.md#fase-1--extender-hiloexploradorbase-supervisorexploracion-y-validadorruta-sin-romper-compatibilidad).
2. Agregar en `ValidadorRuta` (o helper `RutasUsuario` en `motor`) la detección sin dependencias externas de `Descargas` y `Escritorio`:
   - **Linux:** leer `~/.config/user-dirs.dirs` (`XDG_DOWNLOAD_DIR`, `XDG_DESKTOP_DIR` expandiendo `$HOME`), con *fallback* a `~/Descargas`, `~/Downloads`, `~/Escritorio`, `~/Desktop` verificando `Files.isDirectory`.
   - **Windows:** resolver sobre `user.home` (`Downloads`, `Desktop`) y soporte de carpetas redirigidas en `OneDrive` si existen localmente.
3. **Verificación:** tests unitarios parseando un archivo `user-dirs.dirs` de prueba (con comillas y `$HOME`) y *fallbacks* cuando las entradas no existen.

### Fase 2 — `CategoriaArchivo`, `ConfiguracionOrganizador` y `EscudoIntegridad`
1. Implementar `CategoriaArchivo` con el `Map<String, CategoriaArchivo>` estático e inmutable y extracción rápida de extensión sin asignaciones innecesarias (ignorando archivos sin extensión o cuyo único punto sea el inicial, como `.bashrc`).
2. Implementar `EscudoIntegridad`:
   - `debeExplorarSubdirectorio(Path dir)`:
     - Excluye el conjunto `Set<Path>` de carpetas destino del organizador y `~/.tidydesk`.
     - En modo `STOCK_USER_HOME`, excluye directorios que comiencen con `.` o `AppData` y carpetas del sistema/juegos.
     - Verifica en ambos modos si `dir` contiene marcadores de raíz de proyecto (`.git`, `package.json`, `pom.xml`, `Cargo.toml`, `go.mod`, `pyproject.toml`, `.sln`, `.idea`, `.tidydesk-ignore`). Si contiene alguno, retorna `false` y contabiliza `proyectosProtegidos`.
     - Verifica que `Files.getFileStore(dir)` coincida con el `FileStore` de la carpeta destino base; si difiere, retorna `false` y contabiliza `particionesOmitidas`.
   - `esArchivoElegible(Path archivo, BasicFileAttributes attrs, long instanteInicioMs)`:
     - Verifica `attrs.size() > 0`, antigüedad de modificación `>= cooldownMs` (`60_000 ms` por defecto), ausencia de extensiones temporales y ausencia de bits *offline* en Windows.
3. **Verificación:** tests unitarios comprobando que un directorio con `.git` o `package.json` protege sus `.pdf` y `.mp4` internos, que `.bashrc` no se confunde con extensión, y que un archivo recién modificado (`< 60 s`) se omite.

### Fase 3 — Fase 1 Concurrente (`HiloRecolectorOrganizacion`) y Fase 2 en RAM (`PlanOrganizacion`)
1. Crear `HiloRecolectorOrganizacion extends HiloExploradorBase`:
   - Lista local `List<Candidato>` privada al hilo.
   - Sobrescribe `debeExplorarDirectorio` delegando en `EscudoIntegridad`.
   - Sobrescribe `procesarArchivo(Path, BasicFileAttributes)`: valida elegibilidad y categoría; si califica, agrega `(archivo, categoria, attrs.size())` a su lista local.
2. Implementar `OrganizadorLocal.planificar(ConfiguracionOrganizador config)`:
   - Ejecuta la exploración concurrente con `SupervisorExploracion`. Si `supervisor.huboAborto()`, corta y retorna plan marcado como abortado.
   - Fusiona las listas locales y las ordena por ruta de origen para garantizar resultados 100 % deterministas.
   - Descarta candidatos cuyo `archivo.getParent()` ya sea exactamente la carpeta destino de su categoría (idempotencia).
   - Para cada carpeta destino involucrada, lee una sola vez los nombres actuales en disco (en minúsculas en Windows para evitar colisiones `case-insensitive` de NTFS, exactos en Linux) y resuelve choques generando `nombre (1).ext`, `nombre (2).ext` en memoria.
   - Retorna `PlanOrganizacion` sin haber creado ni movido ningún archivo en disco.
3. **Verificación:** test de planificación sobre un árbol con colisiones múltiples (`a/foto.png`, `b/foto.png` y un `Imagenes/foto.png` preexistente → deben planificarse como `foto (1).png` y `foto (2).png`) y test de idempotencia (re-planificar después de ordenar produce `0` movimientos).

### Fase 4 — Fase 3 de Ejecución Atómica y `RegistroReversion` (*Undo*)
1. Implementar `RegistroReversion`:
   - Guarda en `~/.tidydesk/historial/undo-<timestamp>.tsv` pares `destino \t origen` escapando saltos de línea o tabuladores inusuales.
   - Expone `revertirUltimo()` (o `revertir(Path archivoLog)`): lee las entradas de abajo hacia arriba, verifica que el archivo siga en `destino` y que `origen` esté libre, ejecuta `Files.createDirectories(origen.getParent())` por si la carpeta original fue eliminada o quedó ausente, y luego ejecuta `Files.move(destino, origen)` sin `REPLACE_EXISTING`.
2. Implementar `OrganizadorLocal.ejecutar(PlanOrganizacion plan)`:
   - Crea únicamente las carpetas de categorías presentes en el plan (`Files.createDirectories`).
   - Abre el archivo de *Undo Log* y, por cada `MovimientoPropuesto`:
     - Respeta `Thread.currentThread().isInterrupted()` (si se interrumpe, cierra el log conservando lo ya registrado y marca `abortado = true`).
     - Intenta `Files.move(origen, destino, StandardCopyOption.ATOMIC_MOVE)`; si el proveedor local lanza `AtomicMoveNotSupportedException` dentro del mismo `FileStore`, ejecuta `Files.move(origen, destino)` (siempre **sin** `REPLACE_EXISTING`: si `FileAlreadyExistsException` ocurre, contabiliza como omitido sin pisar nada).
     - Registra la línea confirmada en el *Undo Log*.
3. **Verificación:** test completo de ida y vuelta (*round-trip*): planificar → ejecutar → comprobar que la estructura quedó clasificada por categorías → ejecutar `revertir` → comprobar que el árbol entero volvió exactamente a sus rutas originales byte por byte.

### Fase 5 — Integración Interactiva Segura en `Menu`
1. Agregar en [Menu.java](../../src/menu/Menu.java) dentro del menú unificado (`1` a `8` + `0`):
   - `3. Ordenar archivos de la PC (Dry-Run)`
   - `4. Deshacer último ordenamiento`
2. Al elegir la opción `3`:
   - Mostrar submenú de alcance con las rutas detectadas para `Descargas`, `Escritorio`, carpeta personalizada o `Stock (user.home con protección de proyectos)`.
   - Ejecutar `organizador.planificar(config)` y mostrar la tabla resumen de *Dry-Run*: cantidad de archivos y peso por categoría, proyectos protegidos, archivos en uso omitidos y colisiones renombradas.
   - Pedir confirmación explícita (`¿Aplicar estos movimientos? [s/N]: `, por defecto `N`).
   - Si confirma, llamar a `organizador.ejecutar(plan)` e imprimir tiempo en `ms` y ruta del comprobante de reversión.

---

## 7. Checklist de Aceptación y Eficiencia

- [ ] **Cero copia de datos:** todos los movimientos ocurren dentro del mismo `FileStore` mediante `rename()` en `O(1)`; particiones montadas aparte se omiten y reportan.
- [ ] **Proyectos intactos en Modo Stock:** ningún archivo dentro de carpetas con `.git`, `package.json`, `pom.xml`, `Cargo.toml`, `.idea`, `venv`, `node_modules` o directorios ocultos (`.config`, `AppData`) es movido jamás.
- [ ] **Protección de archivos vivos:** descargas en curso (`.crdownload`, `.part`) y archivos modificados en los últimos `60 s` permanecen intactos.
- [ ] **Cero pérdida de datos ante colisión:** dos archivos con el mismo nombre nunca se sobrescriben ni en Linux (`case-sensitive`) ni en Windows (`case-insensitive`); se renombran de forma determinista y sin `REPLACE_EXISTING`.
- [ ] **Idempotencia garantizada:** ejecutar el organizador por segunda vez consecutiva sobre el mismo alcance reporta `0` archivos por mover.
- [ ] **Reversión exacta:** la opción de deshacer restaura cada archivo a su carpeta y nombre original usando el último registro de `~/.tidydesk/historial/`.

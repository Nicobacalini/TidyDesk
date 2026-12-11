# 9. Plan de Implementación: Limpiador de Artefactos de Desarrollo Inactivos

Guía técnica y hoja de ruta paso a paso para agregar detección (y limpieza controlada opcional) de carpetas regenerables de desarrollo (`node_modules`, `target`, `build`, `.venv`, `.gradle`, etc.) en proyectos sin actividad reciente, inspirado en herramientas como `npkill` y `kondo`, aprovechando el motor concurrente de **TidyDesk**.

> [!IMPORTANT]
> **Filosofía de seguridad sobre proyectos del usuario:**
> - **Cero falsos positivos por nombre suelto:** una carpeta llamada `build`, `target` o `vendor` **solo** se clasifica como artefacto regenerable si su directorio proyecto contiene el archivo manifiesto que lo respalda (por ejemplo, `target` junto a `pom.xml` o `Cargo.toml`; `node_modules` junto a `package.json`; `.venv` con `pyvenv.cfg`). Una carpeta personal `~/Documentos/target` nunca es tocada.
> - **Alcance de la v1:** escaneo concurrente, cálculo de peso real, medición de días de inactividad del proyecto padre y reporte ordenado por espacio recuperable (*Dry-Run*). Si se habilita limpieza interactiva en v2, exigirá selección explícita por índice y nunca borrará código fuente ni archivos rastreados por Git.

---

## 1. Estrategia Central: Detección por Par `(Artefacto + Manifiesto)` y Pesaje sin Anidación

En los Planes 06 y 07 las carpetas `node_modules` o `target` se podan para ignorarlas; aquí la lógica **invierte el foco**: recorre el árbol de proyectos del usuario, detecta raíces de artefactos regenerables, mide la última actividad real del código fuente del proyecto y suma en paralelo el tamaño completo del artefacto sin duplicar artefactos anidados (como `node_modules/paquete/node_modules`).

```mermaid
flowchart TD
    A["Inicio: Carpeta de proyectos o user.home"] --> B["Exploración concurrente (HiloExploradorBase)"]
    B --> C{"¿Subcarpeta coincide con regla<br/>(Artefacto + Manifiesto padre)?"}
    C -- No --> D["Continúa exploración normal<br/>(registra última modificación de código del proyecto)"]
    C -- Sí --> E["Registra Raíz de Artefacto candidato<br/>(no dispara sub-detecciones adentro)"]
    E --> F["Pesaje rápido por metadatos (attrs.size())<br/>reutilizando robo de trabajo entre hilos"]
    D --> G["Cierre tras join(): cruza peso del artefacto<br/>con última actividad real del proyecto padre"]
    F --> G
    G --> H{"¿Inactividad del proyecto >= umbral<br/>(ej. 30 días, o 0 días en modo 'Todos')?"}
    H -- No --> X["Omitir (proyecto activo recientemente)"]
    H -- Sí --> I["ArtefactoDetectado ordenado por<br/>espacio recuperable descendente"]
```

---

## 2. Catálogo Estricto de Artefactos Regenerables

Para evitar clasificar por error carpetas legítimas del usuario, cada artefacto exige verificar en `O(1)` (`Files.exists(..., NOFOLLOW_LINKS)`) su manifiesto asociado en el directorio padre (o marcador interno en entornos virtuales Python):

| Ecosistema | Carpeta de artefacto | Condición obligatoria de validación | Comando con el que el usuario lo regenera |
|------------|----------------------|-------------------------------------|-------------------------------------------|
| **Node.js / Frontend** | `node_modules`, `.next`, `.nuxt`, `.turbo`, `.parcel-cache`, `.angular` | Existe `package.json` en el directorio padre | `npm install` / `pnpm install` / `npm run build` |
| **Java / Kotlin (Maven)** | `target` | Existe `pom.xml` en el directorio padre | `mvn compile` / `mvn package` |
| **Java / Android (Gradle)** | `build`, `.gradle` | Existe `build.gradle` o `build.gradle.kts` en el padre | `./gradlew build` |
| **Rust (Cargo)** | `target` | Existe `Cargo.toml` en el directorio padre | `cargo build` |
| **Python** | `venv`, `.venv`, `__pycache__`, `.pytest_cache`, `.mypy_cache`, `.ruff_cache`, `.tox` | Para `venv`/`.venv`: existe `pyvenv.cfg` adentro; para cachés: existe `.py` o `pyproject.toml`/`requirements.txt` | `python -m venv .venv && pip install -r ...` |
| **.NET / C#** | `bin`, `obj` | Existe al menos un archivo `*.csproj`, `*.fsproj` o `*.sln` en el padre (verificado vía `Files.newDirectoryStream(padre, "*.{csproj,fsproj,sln}")` en cortocircuito) | `dotnet build` |
| **PHP / Composer** | `vendor` | Existe `composer.json` y `composer.lock` en el directorio padre | `composer install` |

> [!WARNING]
> **Exclusión deliberada de cachés globales en el escaneo de proyectos:** carpetas globales como `~/.m2/repository`, `~/.cargo/registry` o `~/.npm` se mantienen fuera del escaneo de proyectos por defecto (solo se ofrecen como sección informativa separada), ya que borrarlas afecta a todos los proyectos activos a la vez.

---

## 3. Cómo Medir la Inactividad Real sin Falsos Indicadores

Mirar únicamente el `lastModifiedTime` de la carpeta `node_modules` es engañoso: un proyecto puede haberse instalado hace `6 meses` pero el desarrollador editó `src/index.ts` hoy mismo (en cuyo caso el proyecto está **activo** y borrarle `node_modules` interrumpe su trabajo diario).

La fecha de última actividad del proyecto se determina tomando el **máximo `lastModifiedTime`** entre:
1. Metadatos de actividad del repositorio si existe `.git`: `.git/index`, `.git/HEAD` y `.git/FETCH_HEAD`.
2. Los archivos regulares del proyecto fuera de la carpeta de artefactos visitados durante la misma pasada de exploración.

Si `ahoraMs - ultimaActividadProyectoMs >= umbralInactividadMs` (por defecto `30 días`, configurable a `0 días` para ver absolutamente todos los artefactos), el artefacto se incluye en el reporte.

---

## 4. Decisiones Técnicas de Máxima Eficiencia

| Aspecto | Decisión | Justificación técnica |
|---------|----------|----------------------|
| **Sin doble conteo en dependencias anidadas** | Al fusionar pesos tras `join()`, si una raíz de artefacto es descendiente de otra raíz de artefacto (`ruta.startsWith(artefactoPadre)`), se absorbe en el padre | En proyectos Node.js o monorepos existen decenas de `node_modules` internos; absorberlos por prefijo de `Path` mantiene el recorrido concurrente libre de sincronización y garantiza exactitud del 100 %. |
| **Paralelismo completo dentro de `node_modules` gigantes** | Permitir que `SupervisorExploracion` reparta subcarpetas de `node_modules` entre todos los hilos | Un solo `node_modules` puede contener `80.000` archivos pequeños; usar el robo de trabajo del motor mide su tamaño en una fracción de segundo en SSD/NVMe. |
| **Poda de objetos internos de `.git`** | Excluir `.git/objects` del recorrido profundo (leyendo solo `HEAD`/`index` en `O(1)`) | `.git` nunca es un artefacto borrable y recorrer miles de objetos internos de Git desperdicia *syscalls*. |
| **Cero contención por hilo** | Mapas locales `HashMap<Path, Long>` para peso por directorio y `HashMap<Path, Long>` para `maxMtime` de archivos de código | Reutiliza la misma reducción *bottom-up* del Plan 08 al finalizar el `join()`. |

---

## 5. Encaje en la Arquitectura de TidyDesk

```text
TidyDesk/
├── src/
│   ├── menu/
│   │   └── Menu.java                             # Agrega opción "6. Limpiador de entornos de desarrollo inactivos"
│   ├── motor/
│   │   ├── HiloExploradorBase.java               # Reutiliza hooks del Plan 06
│   │   ├── SupervisorExploracion.java            # Sin cambios
│   │   └── ValidadorRuta.java                    # Reutiliza validación de carpeta y '~'
│   └── limpiadorDev/                             # Nuevo paquete aislado
│       ├── TipoArtefactoDev.java                 # enum: NODE_MODULES, MAVEN_TARGET, CARGO_TARGET, PYTHON_VENV, etc.
│       ├── ReglaArtefactoDev.java                # Validador O(1) del par (nombreCarpeta + manifiestoPadre / pyvenv.cfg)
│       ├── ConfiguracionLimpiadorDev.java        # record: rutaRaiz, diasMinimosInactividad (default 30), incluirActivos
│       ├── HiloRecolectorDev.java                # Subclase de HiloExploradorBase (detecta raíces, pesa y registra mtime)
│       ├── ArtefactoDetectado.java               # record: rutaArtefacto, rutaProyecto, tipo, tamanoBytes, cantidadArchivos, diasInactivo
│       ├── ResultadoLimpiadorDev.java            # record: artefactosOrdenados, bytesRecuperablesTotales, proyectosActivosOmitidos, duracionMs, abortado
│       └── BuscadorArtefactosDev.java            # Fachada: coordina exploración, resuelve anidamiento y filtra por actividad
└── test/                                         # Pruebas con falsos 'target'/'build', node_modules anidados y proyectos activos vs inactivos
```

---

## 6. Hoja de Ruta Paso a Paso

### Fase 1 — `TipoArtefactoDev`, `ReglaArtefactoDev` y Configuración
1. Definir `TipoArtefactoDev` con etiqueta legible (ej. `"Node.js (node_modules)"`, `"Rust (target)"`) y comando orientativo de regeneración.
2. Implementar `ReglaArtefactoDev.detectar(Path directorio)`:
   - Evalúa `directorio.getFileName()` en minúsculas (`Locale.ROOT`) en `O(1)` contra un conjunto rápido de nombres candidatos.
   - Si coincide, verifica con `Files.exists(..., NOFOLLOW_LINKS)` el manifiesto requerido en `directorio.getParent()` (o `pyvenv.cfg` dentro de `directorio` para `venv`/`.venv`). Para `.NET / C#` (`bin`, `obj`), como `Files.exists` no expande comodines, usa `try (DirectoryStream<Path> s = Files.newDirectoryStream(padre, "*.{csproj,fsproj,sln}")) { return s.iterator().hasNext(); }` en `O(1)`.
   - Retorna `Optional<TipoArtefactoDev>`.
3. Crear `ConfiguracionLimpiadorDev` con valores por defecto (`rutaRaiz = user.home`, `diasMinimosInactividad = 30`).
4. **Verificación:** tests unitarios comprobando que `proyecto-maven/target` (con `pom.xml`) detecta `MAVEN_TARGET`, `proyecto-rust/target` (con `Cargo.toml`) detecta `CARGO_TARGET`, y `fotos/target` (sin manifiesto) devuelve `Optional.empty()`.

### Fase 2 — Recolección Concurrente (`HiloRecolectorDev`)
1. Implementar `HiloRecolectorDev extends HiloExploradorBase` con colecciones privadas al hilo:
   - `List<RaizArtefacto>` halladas por este hilo.
   - `Map<Path, EstadisticaDir> pesoDirectoPorCarpeta` (`bytes` y `cantidadArchivos`).
   - `Map<Path, Long> ultimaModificacionDirectaPorCarpeta` (`max(attrs.lastModifiedTime())`).
2. En `debeExplorarDirectorio(Path dir)`:
   - Podar carpetas del sistema (`AppData`, `.cache`, `.local`, `.git` — consultando antes el `lastModifiedTime` de `.git/index` si existe para alimentar la actividad del proyecto padre).
   - Mantener un `Set<Path> raicesArtefactosActivas = ConcurrentHashMap.newKeySet()` compartido: si `dir` ya cuelga de una raíz activa (comprobado primero con caché local del padre en el hilo o verificando ancestros/`startsWith`), **no** volver a ejecutar `ReglaArtefactoDev.detectar(dir)` dentro de ese subárbol; esto evita falsas detecciones internas (como un `build` o `dist` dentro de `node_modules`) y ahorra decenas de miles de *syscalls* `lstat`.
   - En caso contrario, evaluar `ReglaArtefactoDev.detectar(dir)`: si es positivo, añadir `dir` a `raicesArtefactosActivas` y a `raicesHalladas`, retornando `true` para que los hilos pesen su contenido en paralelo.
3. En `procesarArchivo(Path archivo, BasicFileAttributes attrs)`:
   - Sumar `attrs.size()` y contador en `pesoDirectoPorCarpeta` para `archivo.getParent()`.
   - Actualizar el máximo `attrs.lastModifiedTime().toMillis()` en `ultimaModificacionDirectaPorCarpeta` para `archivo.getParent()`.

### Fase 3 — Fusión, Descarte de Anidados y Filtro de Inactividad (`BuscadorArtefactosDev`)
1. Tras `join()` (cortando de inmediato si `supervisor.huboAborto()`), deduplicar raíces anidadas: ordenar las `RaizArtefacto` por `rutaArtefacto` y descartar toda raíz cuyo `Path` comience con (`startsWith`) otra `RaizArtefacto` ancestral ya aceptada.
2. Propagar *bottom-up*:
   - Los pesos (`bytes` y `cantidadArchivos`) desde las hojas hasta cada `rutaArtefacto`.
   - El `maxLastModified` del código fuente hacia cada `rutaProyecto`, **excluyendo** los subárboles que cuelgan de cualquier `rutaArtefacto` (para que cachés internos no alteren la fecha real de edición del código).
3. Filtrar las raíces cuyo proyecto cumpla `diasInactivo >= config.diasMinimosInactividad()`, ordenar por `tamanoBytes` descendente y construir `ResultadoLimpiadorDev`.
4. **Verificación:**
   - Un proyecto con `node_modules/libA/node_modules` reporta **1 solo** artefacto con la suma exacta de ambos niveles.
   - Un proyecto con `node_modules` viejo (`90 días`) pero con `src/App.java` editado hace `2 días` **no** aparece como inactivo cuando el umbral es `30 días`.

### Fase 4 — Integración en `Menu`
1. Agregar en [Menu.java](../../src/menu/Menu.java) la opción `6. Limpiador de entornos de desarrollo inactivos` pidiendo ruta inicial (`user.home` o carpeta de repositorios) y umbral de días de inactividad (`Enter` = `30 días`, `0` = mostrar todos).
2. Mostrar tabla ordenada por impacto: tamaño legible, días de inactividad del proyecto, ecosistema y ruta del artefacto, cerrando con el espacio total recuperable.

---

## 7. Checklist de Aceptación

- [ ] Ninguna carpeta llamada `build`, `target`, `bin`, `obj` o `vendor` sin su manifiesto de proyecto correspondiente es clasificada como artefacto.
- [ ] Artefactos anidados dentro de otro artefacto (`node_modules` transitivos) no se listan ni se suman por duplicado.
- [ ] La antigüedad de actividad refleja modificaciones reales en archivos del proyecto o `.git/index`, no la fecha de creación de la carpeta de dependencias.
- [ ] El recorrido dentro de carpetas `node_modules` masivas aprovecha el robo de trabajo entre los `N` hilos sin bloqueos compartidos.

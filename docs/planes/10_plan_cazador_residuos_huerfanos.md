# 10. Plan de Implementación: Cazador de Residuos Huérfanos e Instaladores Viejos

Guía técnica y hoja de ruta paso a paso para detectar basura residual olvidada en el equipo —descargas truncadas antiguas, archivos temporales abandonados, volcados de memoria (*crash dumps*), instaladores viejos en `Descargas`, enlaces simbólicos rotos y árboles de carpetas vacías— en **TidyDesk**, operando 100 % sobre metadatos.

> [!IMPORTANT]
> **Alcance y criterios de seguridad en la v1:**
> - **Solo lectura y clasificación por riesgo:** agrupa los hallazgos por categoría con su espacio recuperable y antigüedad exacta (*Dry-Run* de auditoría).
> - **Umbrales conservadores de antigüedad:** nunca marca una descarga `.part` / `.crdownload` reciente (exige `>= 7 días` sin modificación para descartar descargas pausadas) ni un instalador recién bajado (exige `>= 30 días` y ubicación en `Descargas`).
> - **Protección estructural en carpetas vacías:** nunca reporta carpetas vacías requeridas por herramientas o el sistema (`~/.ssh`, `.git/objects/info`, carpetas raíz XDG de usuario).

---

## 1. Estrategia Central: Clasificación `O(1)` por Metadatos + Poda *Bottom-Up* de Árboles Vacíos

Detectar residuos sueltos toma tiempo constante por entrada usando `BasicFileAttributes`. El desafío algorítmico real está en las **ramas de carpetas vacías en cascada**: si `A/B/C` no contiene archivos, durante la exploración `A` y `B` parecen no vacías porque tienen subcarpetas (`B` y `C`). Resolverlo bajo *work-stealing* exige contabilizar entradas directas por hilo y reducir de abajo hacia arriba tras el `join()`:

```mermaid
flowchart TD
    A["Inicio: user.home o carpeta elegida<br/>(Escudo de carpetas ocultas y proyectos)"] --> B["Etapa 1 Concurrente (HiloCazadorResiduos):<br/>0 bytes de contenido leídos"]
    B --> C["Archivos regulares:<br/>Evalúa reglas por extensión, prefijo, ruta y antigüedad"]
    B --> D["Enlaces simbólicos (hook opcional):<br/>Verifica Files.notExists(enlace) sin recorrer destino"]
    B --> E["Directorios:<br/>Registra hijos directos (archivos vs subcarpetas)"]
    C --> F["Cierre tras join()"]
    D --> F
    E --> F
    F --> G["Etapa 2 en RAM (Bottom-Up):<br/>Colapsa ramas donde archivosTotalesSubarbol == 0<br/>en la carpeta raíz vacía más alta"]
    G --> H["ResultadoResiduos:<br/>Desglose por tipo + espacio total recuperable"]
```

---

## 2. Taxonomía de Residuos Detectados y Reglas de Seguridad

| Categoría (`TipoResiduo`) | Qué detecta | Condición estricta para evitar falsos positivos |
|---------------------------|-------------|-------------------------------------------------|
| `DESCARGA_TRUNCADA` | `.crdownload`, `.part`, `.opdownload`, `.partial`, `.aria2` | `ahora - lastModifiedTime >= 7 días` (evita tocar descargas activas o pausadas en el día). |
| `TEMPORAL_HUERFANO` | `.tmp`, `.temp`, `.bak`, `.old`, prefijo `~$` (locks huérfanos de Office) y `.~lock.*` (LibreOffice) | `ahora - lastModifiedTime >= 7 días` y fuera de carpetas activas del sistema o repositorios `.git`. |
| `VOLCADO_FALLO` | `hs_err_pid*.log` (JVM), `*.dmp`, `*.mdmp` y `core.<pid>` (sufijo numérico; descarta el literal `core`) | Ubicados en carpetas de usuario (excluye diagnósticos internos del SO y evita falsos positivos con scripts o archivos llamados `core`). |
| `INSTALADOR_ANTIGUO` | `.iso`, `.dmg`, `.msi`, `.deb`, `.rpm`, `.pkg`, `.AppImage`, y `.exe` dentro de `Descargas` | Ubicado **únicamente** dentro de la carpeta `Descargas` del usuario y con `ahora - lastModifiedTime >= 30 días` (jamás marca un `.exe` portable fuera de `Descargas`). |
| `METADATO_AJENO_SO` | `.DS_Store` y `__MACOSX` en Linux/Windows; `Thumbs.db` en Linux | Residuos de archivos comprimidos o discos externos creados en otro sistema operativo. |
| `ENLACE_ROTO` | Enlaces simbólicos (`attrs.isSymbolicLink()`) cuyo destino ya no existe | `Files.notExists(enlace)` (sin `NOFOLLOW_LINKS`, evaluando solo la existencia del destino sin entrar a explorarlo). |
| `CARPETA_VACIA` | Directorios (o ramas enteras `A/B/C`) con `0` archivos regulares y `0` enlaces válidos en todo su subárbol | Excluye raíces estándar (`Descargas`, `Documentos`, `Escritorio`, `Videos`, `Imagenes`, `Musica`), carpetas ocultas `.` y proyectos con centinelas (`.git`, etc.). |

---

## 3. Extensión Mínima y Retrocompatible en `HiloExploradorBase`

En [HiloExploradorBase.java](../../src/motor/HiloExploradorBase.java), los enlaces simbólicos y archivos especiales (`isOther()`) ya se manejan en bloques separados para permitir detección de enlaces rotos y conteo exacto de entradas omitidas sin alterar a las demás herramientas, aprovechando los *hooks* incorporados en la **Fase 1 de [06_plan_buscador_duplicados.md](06_plan_buscador_duplicados.md)**:

1. Separación de `if (attrs.isSymbolicLink())` (incrementa `entradasOmitidas` e invoca `procesarEnlaceSimbolico(entrada, attrs)` antes del `continue`) respecto de `if (attrs.isOther())` (incrementa `entradasOmitidas` y hace `continue` sin disparar el hook de enlace):
   ```java
   protected void procesarEnlaceSimbolico(Path enlace, BasicFileAttributes attrs) {
       // Por defecto se ignora; nunca se apila en colaLocal para preservar ausencia de ciclos
   }
   ```
2. Invocación de `alFinalizarDirectorio` únicamente cuando el bucle del `DirectoryStream` termina normalmente (nunca tras un `return` temprano por aborto ni dentro del `catch`):
   ```java
   protected void alFinalizarDirectorio(
           Path directorio, int subdirectoriosApilados, int archivosRegulares, int entradasOmitidas) {
       // Sin operación por defecto (0 costo en BuscadorLocal, Duplicados, Ordenar y Radar)
   }
   ```
   De este modo `BuscadorLocal` y los demás paquetes mantienen exactamente el mismo comportamiento y cero sobrecarga.

---

## 4. Decisiones Técnicas de Máxima Eficiencia

| Aspecto | Decisión | Justificación técnica |
|---------|----------|----------------------|
| **Colapso de ramas vacías en `O(D)`** | Si `A/B/C` está completamente vacía, reportar `A` (indicando `3 carpetas anidadas vacías`) en vez de listar `C`, `B` y `A` por separado | Reduce el ruido visual para el usuario y refleja la raíz real que quedó huérfana tras mover o desinstalar archivos. |
| **Evaluación de `ENLACE_ROTO` acotada** | Solo llama `Files.exists(enlace)` cuando `attrs.isSymbolicLink()` es `true` | Los enlaces simbólicos representan `< 0,1 %` de las entradas de un usuario normal; el 99,9 % restante no ejecuta ninguna *syscall* extra. |
| **Sin lecturas de disco de bloques de datos** | Toda regla usa nombre, carpeta padre, `attrs.size()` y `attrs.lastModifiedTime()` | Escanea cientos de miles de entradas en pocos cientos de milisegundos. |
| **Poda compartida con `EscudoIntegridad`** | Ignora `.git`, `node_modules`, `AppData`, `.cache`, `.local` y entornos virtuales | Evita reportar archivos `.tmp`, `.bak` o carpetas vacías internas que pertenecen legítimamente a herramientas o dependencias. |

---

## 5. Encaje en la Arquitectura de TidyDesk

```text
TidyDesk/
├── src/
│   ├── menu/
│   │   └── Menu.java                              # Agrega opción "7. Cazador de residuos huérfanos, instaladores y carpetas vacías"
│   ├── motor/
│   │   ├── HiloExploradorBase.java                # Reutiliza hooks definidos en Fase 1 del Plan 06
│   │   ├── SupervisorExploracion.java             # Reutiliza helper ejecutarConTrabajadores(...) del Plan 06
│   │   └── ValidadorRuta.java                     # Reutiliza detección de Descargas y carpetas estándar XDG/Windows
│   └── cazadorResiduos/                           # Nuevo paquete aislado
│       ├── TipoResiduo.java                       # enum: DESCARGA_TRUNCADA, TEMPORAL_HUERFANO, VOLCADO_FALLO, INSTALADOR_ANTIGUO, etc.
│       ├── ConfiguracionResiduos.java             # record: rutaRaiz, diasDescargasTruncadas (7), diasInstaladores (30), detectarCarpetasVacias
│       ├── ReglaResiduo.java                      # Clasificador O(1) sin asignaciones innecesarias
│       ├── HiloCazadorResiduos.java               # Subclase de HiloExploradorBase (listas locales + registro de directorios)
│       ├── ResiduoDetectado.java                  # record: ruta, tipo, tamanoBytes, diasAntiguedad, subcarpetasIncluidas
│       ├── ResultadoResiduos.java                 # record: hallazgosPorTipo, bytesRecuperablesTotales, totalCarpetasVacias, duracionMs, abortado
│       └── CazadorResiduosLocal.java              # Fachada: ejecuta exploración y reducción bottom-up de ramas vacías
└── test/                                          # Pruebas con symlinks rotos, cascadas de carpetas vacías e instaladores recientes vs viejos
```

---

## 6. Hoja de Ruta Paso a Paso

### Fase 1 — Validación de *Hooks* en `HiloExploradorBase` y Modelos Base
1. Verificar que `HiloExploradorBase` ya cuente con `procesarEnlaceSimbolico(Path, BasicFileAttributes)` y `alFinalizarDirectorio(Path directorio, int subdirectoriosApilados, int archivosRegulares, int entradasOmitidas)` definidos en la Fase 1 del Plan 06 (separando `if (attrs.isSymbolicLink())` antes de `if (attrs.isOther())` y omitiendo la llamada ante excepciones del `DirectoryStream` o salida anticipada por aborto).
2. Definir `TipoResiduo` y `ConfiguracionResiduos` con sus valores por defecto seguros (`7 días` para temporales/truncados, `30 días` para instaladores).
3. **Verificación:** test crítico comprobando que una carpeta sin permisos de lectura (`chmod 000` en Linux o simulada) **jamás** se marca como `CARPETA_VACIA`.

### Fase 2 — `ReglaResiduo` y `HiloCazadorResiduos`
1. Implementar `ReglaResiduo.evaluarArchivo(Path archivo, BasicFileAttributes attrs, Path carpetaDescargas, long ahoraMs, ConfiguracionResiduos config)`:
   - Evalúa extensión y prefijo en `O(1)` (`Locale.ROOT`), restringiendo `VOLCADO_FALLO` a `hs_err_pid*.log`, `*.dmp`, `*.mdmp` y `core.<pid>` (dígitos tras `core.`).
   - Para `INSTALADOR_ANTIGUO`, verifica `carpetaDescargas != null && archivo.startsWith(carpetaDescargas)` y antigüedad `>= 30 días`.
   - Para `DESCARGA_TRUNCADA` y `TEMPORAL_HUERFANO`, verifica antigüedad `>= 7 días`.
2. Implementar `HiloCazadorResiduos extends HiloExploradorBase`:
   - Acumula `List<ResiduoDetectado>` local para archivos y enlaces simbólicos rotos (`!Files.exists(enlace)`).
   - En `alFinalizarDirectorio(dir, subdirsApilados, archivosRegulares, entradasOmitidas)`, registra esos tres contadores por directorio en un mapa local al hilo.
3. **Verificación:** tests unitarios verificando que un `.iso` de `40 días` en `Descargas` se detecta, un `.iso` en `~/Documentos/Backups` se ignora, un archivo llamado `core` sin sufijo numérico se ignora y un `.part` de hace `2 horas` se ignora.

### Fase 3 — Colapso *Bottom-Up* de Ramas Vacías (`CazadorResiduosLocal`)
1. Tras `join()` (con corte inmediato si `supervisor.huboAborto()`), fusionar los mapas de directorios visitados.
2. Si un subdirectorio de `dir` fue podado intencionalmente (porque era un `.git` o un proyecto protegido) o falló por permisos, marcar a `dir` y a todos sus ancestros como **no vacíos** (`contieneContenidoProtegido = true`) para no reportar jamás como vacía una carpeta que contiene un repositorio oculto adentro.
3. Ordenar los directorios por profundidad (`getNameCount()`) descendente:
   - Determinar que un directorio es candidato a vacío **únicamente** si `archivosRegulares == 0 && subdirectoriosApilados == 0 && entradasOmitidas == 0`, o bien si `archivosRegulares == 0 && entradasOmitidas == 0 && subdirectoriosApilados > 0` y **todos** sus subdirectorios apilados resultaron vacíos en la reducción *bottom-up* (sin contenido protegido ni inaccesible).
   - En la pasada final, emitir únicamente la **raíz más alta** de cada rama vacía (excluyendo `rutaRaiz` y las carpetas estándar de usuario como `~/Descargas` o `~/Escritorio`).
4. Ordenar los residuos por `tamanoBytes` descendente y retornar `ResultadoResiduos`.
5. **Verificación:** test con:
   - `vaciaA/vaciaB/vaciaC` → reporta una sola entrada `vaciaA` (`3 carpetas`).
   - `conRepo/.git/HEAD` → no reporta `conRepo` como vacía aunque `.git` haya sido podada.
   - Carpeta con un *symlink* válido o un pipe (`entradasOmitidas > 0`) → **no** se reporta como `CARPETA_VACIA`.
   - Enlace simbólico apuntando a un archivo inexistente → reportado como `ENLACE_ROTO` sin seguir ciclos.

### Fase 4 — Integración en `Menu`
1. Agregar en [Menu.java](../../src/menu/Menu.java) la opción `7. Cazador de residuos huérfanos, instaladores y carpetas vacías` ejecutando sobre `user.home` o una ruta puntual.
2. Mostrar resumen agrupado por `TipoResiduo` (cantidad de elementos y peso recuperable por grupo) seguido del detalle de los hallazgos más pesados.

---

## 7. Checklist de Aceptación

- [ ] Una carpeta inaccesible por permisos o que contiene subcarpetas podadas (como `.git`) **nunca** es reportada como carpeta vacía.
- [ ] Árboles anidados sin archivos (`A/B/C`) se colapsan en su raíz superior vacía (`A`) en lugar de inflar el listado.
- [ ] Descargas parciales recientes (`< 7 días`) e instaladores fuera de `Descargas` nunca son marcados como basura.
- [ ] Enlaces simbólicos rotos se detectan sin apilar directorios enlazados ni romper la garantía anticiclos de `HiloExploradorBase`.

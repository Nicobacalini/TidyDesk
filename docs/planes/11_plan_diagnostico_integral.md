# 11. Plan de Implementación: Diagnóstico Integral en Una Sola Pasada (*Health Check*)

Guía técnica y hoja de ruta paso a paso para coronar la arquitectura de **TidyDesk** con un **Diagnóstico Ejecutivo Unificado**: escanear `user.home` (o cualquier árbol elegido) en **una única pasada de disco**, alimentando simultáneamente los analizadores de espacio, artefactos de desarrollo, candidatos a duplicados, archivos desordenados y residuos huérfanos, con cero contención entre hilos.

> [!IMPORTANT]
> **Por qué esta funcionalidad es el diferencial arquitectónico del proyecto:**
> Si el usuario ejecutara por separado las herramientas de los Planes 06, 07, 08, 09 y 10, el sistema operativo tendría que recorrer el árbol de directorios y ejecutar `Files.readAttributes` **cinco veces seguidas** (`5x` *syscalls* `openat`/`getdents`/`lstat`). El Diagnóstico Integral amortiza **un solo recorrido NIO.2** para calcular toda la radiografía del equipo en pocos segundos, antes de realizar cualquier lectura pesada o movimiento.

---

## 1. El Desafío Arquitectónico: Políticas de Poda Contradictorias

Combinar todas las herramientas en un único recorrido plantea un problema de diseño interesante: cada dominio quiere ver distintas zonas del árbol:

- **Radar de Espacio (Plan 08):** necesita sumar el peso de **todo** el árbol dentro del mismo `FileStore`.
- **Limpiador Dev (Plan 09):** necesita **entrar** a `node_modules`, `target` y `.venv` para pesarlos, pero ignorar cachés del navegador.
- **Candidatos a Duplicados (Plan 06) y Cazador de Residuos (Plan 10):** necesitan **excluir** `node_modules`, `target` y `.git` para no reportar decenas de miles de falsos hallazgos.
- **Organizador de Archivos (Plan 07):** necesita **excluir** cualquier proyecto completo apenas ve un `.git` o `package.json`, además de directorios ocultos.

### Solución: Enrutamiento por `ZonaContexto` sin Tocar `SupervisorExploracion`

En lugar de podar físicamente `node_modules` del recorrido (lo cual dejaría ciego al Radar de Espacio y al Limpiador Dev), el hilo explorador recorre todo el `FileStore` (podando únicamente pseudo-sistemas `/proc`, `/sys` y objetos internos `.git/objects`), determina en `O(1)` la **`ZonaContexto`** de la carpeta actual y despacha cada archivo solo a las sondas locales que correspondan a esa zona:

```mermaid
flowchart TD
    A["Inicio: 1 sola pasada de SupervisorExploracion<br/>sobre user.home (mismo FileStore)"] --> B["HiloDiagnosticoIntegral lee directorio<br/>y determina ZonaContexto en O(1)"]
    B --> Z1["ZONA_USUARIO_LIBRE<br/>(Descargas, Escritorio, Documentos sueltos)"]
    B --> Z2["ZONA_PROYECTO_FUENTE<br/>(Dentro de repo con .git / pom.xml / package.json)"]
    B --> Z3["ZONA_ARTEFACTO_DEV<br/>(Dentro de node_modules / target / .venv)"]
    B --> Z4["ZONA_OCULTA_O_CACHE<br/>(.cache, .config, AppData)"]
    Z1 --> S_ALL["Notifica a las 5 sondas locales:<br/>Espacio + Duplicados(Etapa 1) + Ordenar + Residuos + Dev"]
    Z2 --> S_PROJ["Notifica solo a:<br/>Espacio + Actividad de Proyecto Dev"]
    Z3 --> S_ART["Notifica solo a:<br/>Espacio + Peso de Artefacto Dev"]
    Z4 --> S_SYS["Notifica solo a:<br/>Espacio (peso real en disco)"]
    S_ALL --> R["Reducción en RAM tras join() -> ReporteSaludPc<br/>(0 bytes de archivos leídos salvo confirmación de duplicados opcional)"]
    S_PROJ --> R
    S_ART --> R
    S_SYS --> R
```

---

## 2. Matriz de Despacho de Sondas por `ZonaContexto`

| Zona del árbol | Radar de Espacio (Plan 08) | Limpiador Dev (Plan 09) | Duplicados Potenciales (Plan 06 Etapa 1) | Archivos por Ordenar (Plan 07) | Residuos Huérfanos (Plan 10) |
|----------------|----------------------------|-------------------------|------------------------------------------|--------------------------------|------------------------------|
| `ZONA_USUARIO_LIBRE` | Suma peso + Top-K | Busca raíces dev | Agrupa tamaños | Clasifica extensión | Evalúa residuos y vacías |
| `ZONA_PROYECTO_FUENTE` | Suma peso + Top-K | Registra `maxMtime` y busca artefactos | Ignora | Ignora (protege repo) | Ignora |
| `ZONA_ARTEFACTO_DEV` | Suma peso + Top-K | Suma peso al artefacto | Ignora | Ignora | Ignora |
| `ZONA_OCULTA_O_CACHE` | Suma peso + Top-K | Ignora | Ignora | Ignora | Ignora |

> [!TIP]
> **Estimación instantánea de duplicados vs. verificación exacta:** en el Diagnóstico Integral rápido, la sonda de duplicados ejecuta inicialmente solo la **Etapa 1** (empates exactos de tamaño + filtro `fileKey`) o hasta la **Etapa 2** (`4 KB + 4 KB` acotado) para responder en pocos segundos con *"Hasta X GB potenciales en duplicados — elige la opción 2 para verificar por SHA-256"*, manteniendo el *Health Check* instantáneo incluso en discos mecánicos.

---

## 3. Cómo Resolver `ZonaContexto` en `O(1)` Amortizado bajo *Work-Stealing*

`SupervisorExploracion` almacena `Deque<Path>` (no objetos envolventes). Para saber si una carpeta robada `~/proyectos/app/node_modules/lodash/lib` está en `ZONA_ARTEFACTO_DEV` sin cambiar `SupervisorExploracion` ni caminar toda la ruta desde la raíz en cada archivo:

1. **Registro compartido con garantía *Happens-Before* (`ConcurrentHashMap<Path, ZonaContexto>` solo para raíces de cambio de zona):**
   - Solo se inserta una entrada cuando un hilo descubre la **raíz** de un proyecto (`ZONA_PROYECTO_FUENTE`), la **raíz** de un artefacto (`ZONA_ARTEFACTO_DEV`) o una carpeta oculta de primer nivel (`ZONA_OCULTA_O_CACHE`). En un `user.home` típico esto representa apenas decenas o pocos cientos de rutas, no cientos de miles.
   - **Garantía de concurrencia bajo *Work-Stealing*:** `ClasificadorZona` registra cualquier raíz de cambio de zona en el `ConcurrentHashMap` dentro de `debeExplorarDirectorio(entrada)` **antes** de que `HiloExploradorBase` ejecute `colaLocal.push(entrada)`. Por la semántica de memoria de `ConcurrentLinkedDeque`, existe una relación estricta *happens-before* entre `push(entrada)` y `pollLast()` en un hilo ladrón: cualquier trabajador que robe `entrada` o sus descendientes observa garantizadamente la zona de sus ancestros sin condiciones de carrera.
2. **Caché de último directorio por hilo:**
   - `procesarDirectorio(Path dir)` procesa todos los archivos de `dir` juntos en el mismo bucle. Por lo tanto, `ZonaContexto` se calcula **una sola vez al entrar a `dir`** (mirando primero si su `dir.getParent()` coincide con el último directorio evaluado por ese mismo hilo en DFS LIFO, o subiendo ancestros en memoria contra el mapa de raíces de zona) y se pasa como parámetro local a las sondas para los `M` archivos de esa carpeta. Costo por archivo: **`O(1)` puro, cero búsquedas en mapas**.
3. **Respeto de bibliotecas ya organizadas en modo Stock:**
   - Dentro de `ZONA_USUARIO_LIBRE`, cuando el diagnóstico evalúa archivos pendientes de ordenamiento (`SondaDesordenLocal`), aplica la misma protección de subcarpetas internas de bibliotecas estándar (`Documentos/<Subcarpeta>`, `Imagenes/<Album>`, etc.) definida en la sección 2.2 del Plan 07.

---

## 4. Patrón de Diseño: *Per-Thread Composite Collector* (Cero Contención)

Para mantener el código limpio y desacoplado (cumpliendo **SRP** y **OCP** de [01_arquitectura_y_patrones.md](../01_arquitectura_y_patrones.md)), cada paquete expone una sonda liviana no sincronizada que implementa una interfaz común:

```java
public interface SondaExploracionLocal {
    default void alEntrarDirectorio(Path dir, ZonaContexto zona) {}
    void alProcesarArchivo(Path archivo, BasicFileAttributes attrs, ZonaContexto zona);
    default void alProcesarEnlaceSimbolico(Path enlace, BasicFileAttributes attrs, ZonaContexto zona) {}
    default void alFinalizarDirectorio(
            Path dir, ZonaContexto zona, int subdirsApilados, int archivosRegulares, int entradasOmitidas) {}
}
```

Cada uno de los `N` hilos (`HiloDiagnosticoIntegral`) posee **su propio arreglo privado `SondaExploracionLocal[]`** (una instancia por hilo). Ninguna sonda usa `synchronized` ni `Atomic*`. Al terminar el `join()`, la fachada recolecta las `N` instancias de cada tipo de sonda y reutiliza exactamente las mismas funciones reductoras de los Planes 06–10.

---

## 5. Encaje en la Arquitectura de TidyDesk

```text
TidyDesk/
├── src/
│   ├── menu/
│   │   └── Menu.java                                # Agrega opción "8. Diagnóstico integral rápido (1 sola pasada)"
│   ├── motor/
│   │   ├── HiloExploradorBase.java                  # Reutiliza los 4 hooks definidos en Fase 1 del Plan 06
│   │   ├── SupervisorExploracion.java               # Reutiliza helper ejecutarConTrabajadores(...) del Plan 06
│   │   └── ValidadorRuta.java                       # Sin cambios extra
│   └── diagnosticoIntegral/                         # Paquete integrador de alto nivel
│       ├── ZonaContexto.java                        # enum: ZONA_USUARIO_LIBRE, ZONA_PROYECTO_FUENTE, ZONA_ARTEFACTO_DEV, ZONA_OCULTA_O_CACHE
│       ├── SondaExploracionLocal.java               # Interfaz sin locks para recolectores por hilo
│       ├── ClasificadorZona.java                    # Resuelve ZonaContexto una vez por directorio con caché local DFS
│       ├── HiloDiagnosticoIntegral.java             # Subclase de HiloExploradorBase que despacha a sus sondas locales
│       ├── ConfiguracionDiagnostico.java            # record: rutaRaiz (user.home), verificarHashParcialDuplicados
│       ├── ReporteSaludPc.java                      # record consolidado con métricas de las 5 dimensiones + candidatosDuplicadosEtapa1
│       └── DiagnosticoIntegralLocal.java            # Fachada: ejecuta 1 recorrido, reduce las 5 sondas y arma ReporteSaludPc
└── test/                                            # Test de equivalencia: 1 pasada integral == correr cada módulo por separado
```

---

## 6. Hoja de Ruta Paso a Paso

> [!NOTE]
> **Orden recomendado de construcción:** este plan actúa como capa integradora final, por lo que conviene implementarlo una vez completados los núcleos de dominio de los Planes 06 al 10 (o extraer sus recolectores locales implementando directamente `SondaExploracionLocal` desde el inicio para evitar refactorizaciones).

### Fase 1 — Contrato `SondaExploracionLocal` y `ClasificadorZona`
1. Definir `ZonaContexto` y `SondaExploracionLocal`.
2. Implementar `ClasificadorZona`:
   - Reutiliza `EscudoIntegridad` (Plan 07) para identificar ocultos/cachés y raíces de proyectos (`.git`, `package.json`, `pom.xml`, etc.).
   - Reutiliza `ReglaArtefactoDev` (Plan 09) para identificar la entrada en `node_modules`, `target`, `.venv`, etc.
   - Si un directorio hereda `ZONA_ARTEFACTO_DEV` de un ancestro, permanece en `ZONA_ARTEFACTO_DEV` para todos sus hijos sin volver a consultar manifiestos en disco.
3. **Verificación:** tests unitarios verificando las transiciones `user.home` (`LIBRE`) → `~/repo` (`PROYECTO_FUENTE`) → `~/repo/node_modules` (`ARTEFACTO_DEV`) → `~/repo/node_modules/pkg` (`ARTEFACTO_DEV`) y `~/.cache` (`OCULTA_O_CACHE`).

### Fase 2 — Adaptadores de Sondas Locales (Reutilización de Planes 06–10)
1. Conectar los acumuladores locales existentes de cada paquete como implementaciones de `SondaExploracionLocal`, filtrando por la matriz de la Sección 2:
   - `SondaEspacioLocal` (acepta las 4 zonas).
   - `SondaArtefactosDevLocal` (acepta `LIBRE`, `PROYECTO_FUENTE` y `ARTEFACTO_DEV`).
   - `SondaCandidatosDuplicadosLocal` (acepta `LIBRE`).
   - `SondaDesordenLocal` (acepta `LIBRE`).
   - `SondaResiduosLocal` (acepta `LIBRE`).
2. **Verificación:** test unitario inyectando eventos sintéticos de las 4 zonas y comprobando que ningún archivo de `ZONA_PROYECTO_FUENTE` ni `ZONA_ARTEFACTO_DEV` se filtra hacia `SondaDesordenLocal` o `SondaCandidatosDuplicadosLocal`.

### Fase 3 — `HiloDiagnosticoIntegral` y Fachada `DiagnosticoIntegralLocal`
1. Implementar `HiloDiagnosticoIntegral extends HiloExploradorBase`:
   - Resuelve `ZonaContexto` una sola vez por directorio (manteniendo `mismoFileStore = true`) y despacha `procesarArchivo`, `procesarEnlaceSimbolico` y `alFinalizarDirectorio` a su arreglo local de sondas.
2. Implementar `DiagnosticoIntegralLocal.ejecutar(ConfiguracionDiagnostico config)`:
   - Lanza **una única instancia** de `SupervisorExploracion.ejecutarConTrabajadores(...)` con `availableProcessors()` hilos.
   - Tras `join()` (respetando corte temprano si `supervisor.huboAborto()`), invoca a los 5 reductores en memoria (y opcionalmente Etapa 2 de hash parcial `4 KB + 4 KB` si `verificarHashParcialDuplicados` está activo) para construir `ReporteSaludPc`, incluyendo `Map<Long, List<Path>> candidatosDuplicadosEtapa1` para reutilizarlos sin re-escanear el disco.
3. **Verificación (Test de Equivalencia de Oro):** sobre un árbol de prueba completo (con archivos gigantes, un proyecto inactivo con `node_modules`, archivos duplicados en `Descargas`, `.pdf`/`.mp4` sueltos, un `.part` viejo, un symlink roto y una rama de carpetas vacías), verificar que los totales de `DiagnosticoIntegralLocal` coinciden **exactamente** con la ejecución individual de los Planes 06, 07, 08, 09 y 10.

### Fase 4 — Panel Ejecutivo en `Menu` y Navegación Directa a Acciones
1. Ubicar el Diagnóstico Integral como opción `8. Diagnóstico integral rápido (1 sola pasada)` dentro del mapa completo de [Menu.java](../../src/menu/Menu.java):
   - `1. Buscar archivo por nombre`
   - `2. Buscar archivos duplicados (por hash)` *(Plan 06)*
   - `3. Ordenar archivos de la PC (Dry-Run)` *(Plan 07)*
   - `4. Deshacer último ordenamiento` *(Plan 07)*
   - `5. Radar de espacio (Top carpetas y archivos gigantes)` *(Plan 08)*
   - `6. Limpiador de entornos de desarrollo inactivos` *(Plan 09)*
   - `7. Cazador de residuos huérfanos, instaladores y carpetas vacías` *(Plan 10)*
   - `8. Diagnóstico integral rápido (1 sola pasada)` *(Plan 11)*
   - `0. Salir`
   ```text
   ========== Diagnóstico Integral TidyDesk (1.420 ms) ==========
   Ruta analizada : /home/usuario (84.3 GB en 142.810 archivos)
   --------------------------------------------------------------
   [1] Espacio crítico      : Top 1 carpeta 'Videos' concentra 38.2 GB (45.3%)
   [2] Entornos dev muertos : 14.6 GB recuperables en 9 carpetas (node_modules / target > 30d)
   [3] Duplicados (estim.)  : Hasta 6.1 GB en 48 grupos candidatos por tamaño/hash parcial
   [4] Residuos e instalad. : 3.4 GB en 12 instaladores viejos, 4 .part y 7 carpetas vacías
   [5] Orden pendiente      : 183 archivos sueltos en Descargas / Escritorio (2.8 GB)
   ==============================================================
   Espacio potencialmente optimizable: ~24.1 GB
   ```
2. Permitir que el usuario salte desde ese resumen a ejecutar el módulo específico: en particular, al elegir confirmar duplicados, invocar directamente `BuscadorDuplicados.ejecutarDesdeCandidatos(config, reporte.candidatosDuplicadosEtapa1(), reporte.archivosEscaneados(), reporte.carpetasInaccesibles())` para correr Etapas 2/3 (`SHA-256`) sin volver a recorrer el árbol de directorios.

---

## 7. Checklist de Aceptación y Eficiencia

- [ ] **Recorrido único verificado:** cada directorio del árbol se abre con `Files.newDirectoryStream` una sola vez y cada entrada ejecuta un único `Files.readAttributes` para alimentar las 5 métricas.
- [ ] **Equivalencia matemática:** los conteos y bytes de cada dimensión coinciden 1 a 1 con los módulos individuales bajo el mismo alcance.
- [ ] **Cero contención por archivo:** la resolución de `ZonaContexto` ocurre a nivel de directorio con caché LIFO local por hilo y las 5 sondas operan en estructuras privadas sin `synchronized`.
- [ ] **Reutilización de candidatos Etapa 1:** pasar del Diagnóstico Integral al Buscador de Duplicados aprovecha los candidatos ya filtrados sin re-escanear `user.home`.

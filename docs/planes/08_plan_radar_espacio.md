# 8. Plan de Implementación: Radar de Espacio ("Top Gigantes")

Guía técnica y hoja de ruta paso a paso para agregar análisis de consumo de disco de alta velocidad en **TidyDesk** (estilo `ncdu` / `WizTree` por consola), identificando las carpetas y los archivos que más espacio real ocupan sin leer un solo byte del contenido de los archivos.

> [!IMPORTANT]
> **Alcance y garantías de la v1:**
> - **Solo lectura y cero lecturas de bloques de datos:** utiliza exclusivamente los metadatos (`attrs.size()` y `attrs.fileKey()`) ya obtenidos por la única llamada `lstat` de `HiloExploradorBase`.
> - **Memoria acotada `O(K)` para archivos:** mantiene únicamente los `K` archivos más pesados (por defecto `Top 20`) por hilo mediante un *Min-Heap* (`PriorityQueue`), descartando el 99,9 % de los archivos sin asignar objetos en el *Heap*.
> - **Exactitud bajo *Work-Stealing*:** el tamaño acumulado de cada subárbol se reconstruye de abajo hacia arriba tras el `join()`, evitando errores de conteo cuando distintos hilos roban subcarpetas de una misma rama.

---

## 1. Estrategia Central: Agregación sin Contención + Propagación *Bottom-Up*

En un recorrido secuencial clásico (un solo hilo), el tamaño de una carpeta se calcula sumando el retorno recursivo de sus hijos. En **TidyDesk**, `SupervisorExploracion` permite que el Hilo 2 robe una subcarpeta `A/B/C` mientras el Hilo 1 sigue procesando `A/B`, por lo que ningún hilo es dueño exclusivo de un subárbol.

Para conservar máxima velocidad sin usar `ConcurrentHashMap` ni `AtomicLong` por carpeta durante el escaneo, el diseño divide el cálculo en dos etapas:

```mermaid
flowchart TD
    A["Inicio: Ruta elegida o user.home<br/>(opcional: mantenerse en el mismo FileStore)"] --> B["Etapa 1 Concurrente (N hilos, cero locks):<br/>HiloRecolectorEspacio hereda de HiloExploradorBase"]
    B --> C["Por cada archivo regular:<br/>1. Suma attrs.size() al peso directo de archivo.getParent()<br/>2. Evalúa ingreso al Min-Heap local Top-K"]
    C --> D["Fin de exploración (join de los N hilos)"]
    D --> E["Etapa 2 en RAM (1 hilo, milisegundos):<br/>1. Deduplica hard links POSIX (fileKey)<br/>2. Fusiona mapas de peso directo y Min-Heaps Top-K"]
    E --> F["Propagación ancestral directa:<br/>acumula cada carpeta hacia todos sus ancestros hasta rutaRaiz"]
    F --> G["ResultadoRadarEspacio:<br/>Top-K carpetas + Top-K archivos + barras proporcionales ASCII"]
```

---

## 2. Problemas Sutiles de Sistemas de Archivos y Cómo se Resuelven

| Caso | Problema si se ignora | Solución en TidyDesk |
|------|-----------------------|----------------------|
| **Robo de subcarpetas (*Work-Stealing*)** | Un hilo termina `A` antes de que otro hilo termine `A/B/C`, reportando un tamaño incompleto para `A`. | Cada hilo solo registra el **peso directo** (`bytesPropios`) de los archivos inmediatos de cada carpeta; la suma jerárquica hacia los ancestros ocurre una sola vez después del `join()`. |
| **Doble conteo por *Hard Links* (POSIX)** | Dos rutas que apuntan al mismo *inode* duplican artificialmente los gigabytes reportados frente al espacio físico real (`du`). | Guardar `(tamano, carpetaPadre, fileKey)` para archivos con `nlink > 1` o filtrar globalmente `fileKey != null` al fusionar para contar cada *inode* físico una única vez. |
| **Puntos de montaje anidados (`/mnt`, `/media`, bind mounts)** | Escanear `/` o `user.home` con otro disco montado adentro mezcla el uso de dos particiones físicas distintas. | Opción `mismoSistemaArchivos = true` por defecto (equivalente a `du -x` / `ncdu -x`): compara `Files.getFileStore(subcarpeta)` antes de apilarla en `colaLocal`. |
| **Doble reporte padre/hijo en el Top de carpetas** | Si `/home/user/Videos` pesa `80 GB`, aparecen en el Top tanto `/home/user` (`95 GB`) como `/home/user/Videos` (`80 GB`), llenando la tabla de ancestros redundantes. | Reportar dos vistas claras: **hijos directos de la raíz analizada** (desglose de primer nivel) y **carpetas pesadas con alto peso propio o ramas terminales relevantes**. |
| **Presión sobre el *Garbage Collector*** | Crear un objeto `ArchivoPesado` por cada uno de los `500.000` archivos del disco genera megabytes de basura efímera. | Comparar el primitivo `long size = attrs.size()` contra el umbral `umbralMinimoHeap` (`heap.size() < K ? 0 : heap.peek().tamanoBytes()`) **antes** de instanciar cualquier objeto. |

---

## 3. Decisiones Técnicas de Máxima Eficiencia

| Aspecto | Decisión | Justificación técnica |
|---------|----------|----------------------|
| **Cero bytes leídos de contenido** | Usar únicamente `BasicFileAttributes.size()` provisto por `HiloExploradorBase` | Aprovecha el `lstat` ya ejecutado por el motor; la velocidad queda limitada solo por la caché de metadatos (*dentry/inode cache*) del kernel. |
| **Complejidad temporal y espacial de Top Archivos** | `PriorityQueue<EntradaPesada>` de tamaño máximo `K` por hilo (`O(N log K)` tiempo, `O(K)` espacio) | Para `K = 20` e `hilos = 8`, retiene como máximo `160` referencias en memoria sin importar si el disco tiene `10 millones` de archivos. |
| **Propagación jerárquica directa sin recursión** | Al fusionar cada `(carpeta, bytesPropios, archivosPropios)`, recorrer `for (Path p = carpeta; p != null && p.startsWith(rutaRaiz); p = p.getParent())` acumulando en el mapa global | Garantiza en `O(D * profundidadMedia)` que cualquier directorio intermedio con `0` archivos propios pero con subcarpetas pesadas exista en el mapa y acumule el peso exacto de todo su subárbol, evitando `StackOverflowError` y ordenamientos frágiles. |
| **Reutilización intacta del motor** | Usa los mismos *hooks* `debeExplorarDirectorio` y `procesarArchivo(Path, BasicFileAttributes)` introducidos en el Plan 06 | Cero cambios adicionales en `SupervisorExploracion` ni en `HiloExploradorBase`. |
| **Visualización sin dependencias externas** | Formateador de unidades binarias/decimales y barras ASCII de ancho fijo (`[████████░░] 78.4%`) en `Menu` | Lectura visual inmediata en cualquier terminal Linux o Windows (`cmd` / PowerShell / TTY). |

---

## 4. Encaje en la Arquitectura de TidyDesk

```text
TidyDesk/
├── src/
│   ├── menu/
│   │   └── Menu.java                          # Agrega opción "5. Radar de espacio (Top carpetas y archivos gigantes)"
│   ├── motor/
│   │   ├── HiloExploradorBase.java            # Reutiliza hooks del Plan 06
│   │   ├── SupervisorExploracion.java         # Sin cambios
│   │   └── ValidadorRuta.java                 # Reutiliza validación y expansión de '~'
│   └── radarEspacio/                          # Nuevo paquete aislado
│       ├── ConfiguracionRadar.java            # record: rutaRaiz, limiteTopK (default 20), mismoFileStore (default true)
│       ├── EntradaEspacio.java                # record: ruta, tamanoBytes, cantidadArchivos, porcentajeSobreRaiz
│       ├── TopKMinHeap.java                   # Estructura acotada O(K) libre de asignaciones para descartes
│       ├── HiloRecolectorEspacio.java         # Subclase de HiloExploradorBase (mapa local + TopKMinHeap local)
│       ├── ResultadoRadarEspacio.java         # record: bytesTotalesRaiz, desglosePrimerNivel, topCarpetas, topArchivos, omitidos, duracionMs, abortado
│       └── AnalizadorEspacioLocal.java        # Fachada: ejecuta Etapa 1 concurrente y Etapa 2 de propagación bottom-up
└── test/                                      # Pruebas de exactitud bajo concurrencia, hard links y corte por FileStore
```

---

## 5. Hoja de Ruta Paso a Paso

### Fase 1 — `TopKMinHeap` y Modelos de Datos (`ConfiguracionRadar`, `EntradaEspacio`)
1. Crear `ConfiguracionRadar` (`record`) validando `limiteTopK >= 1` (por defecto `20`) y `mismoFileStore` (por defecto `true`).
2. Implementar `TopKMinHeap`:
   - Envuelve un `PriorityQueue` ordenado por `tamanoBytes` ascendente (el menor del Top queda en la cima).
   - Método `ofrecer(Path ruta, long tamanoBytes)`: si `tamanoBytes <= 0` retorna; si la cola aún no llegó a `K`, inserta; si `tamanoBytes > cima.tamanoBytes()`, extrae la cima e inserta el nuevo candidato. En cualquier otro caso retorna inmediatamente sin crear objetos.
3. **Verificación:** test unitario insertando `100.000` tamaños sintéticos desordenados y comprobando que devuelve exactamente los `20` mayores en orden descendente.

### Fase 2 — Etapa 1 Concurrente (`HiloRecolectorEspacio`)
1. Crear `HiloRecolectorEspacio extends HiloExploradorBase` con estructuras 100 % privadas al hilo:
   - `Map<Path, EstadisticaLocalDir> pesoDirectoPorCarpeta = new HashMap<>()` (guarda `bytesPropios` y `archivosPropios` mutables sin *locks* para no encajonar `Long` en cada suma).
   - `TopKMinHeap topArchivosLocal`.
   - Lista o mapa liviano de archivos con `fileKey != null` candidatos a *hard link* (o registro local de `(fileKey, carpetaPadre, tamano)`).
2. Sobrescribir `debeExplorarDirectorio(Path dir)`:
   - Si `config.mismoFileStore()` es `true`, verificar `Files.getFileStore(dir).equals(fileStoreRaiz)` (en caso de `IOException`, omitir de forma segura).
3. Sobrescribir `procesarArchivo(Path archivo, BasicFileAttributes attrs)`:
   - Incrementar `archivosEscaneados` y ofrecer `(archivo, attrs.size())` a `topArchivosLocal`.
   - Acumular `attrs.size()` en `pesoDirectoPorCarpeta` para `archivo.getParent()`.
4. **Verificación:** test sobre un árbol multinivel con múltiples hilos verificando que la suma total de `bytesPropios` coincide byte por byte con el total real de archivos creados.

### Fase 3 — Etapa 2: Fusión, Deduplicación y Propagación Ancestral (`AnalizadorEspacioLocal`)
1. Validar la carpeta inicial con `ValidadorRuta.validarCarpeta(...)` y obtener su `FileStore`.
2. Lanzar `SupervisorExploracion.ejecutarConTrabajadores(...)` con `HiloRecolectorEspacio`. Si `supervisor.huboAborto()`, retornar resultado marcado como `abortado = true`.
3. Fusionar en un único `Map<Path, AcumuladorDir>` los mapas de los `N` hilos, descontando cualquier `fileKey != null` repetido en un `Set<Object>` global para reflejar el espacio físico real.
4. Por cada entrada fusionada `(carpeta, bytesPropios, archivosPropios)`, ejecutar la propagación ancestral directa:
   ```java
   for (Path p = carpeta; p != null && p.startsWith(rutaRaiz); p = p.getParent()) {
       AcumuladorDir acc = mapaGlobal.computeIfAbsent(p, k -> new AcumuladorDir());
       acc.bytesTotales += bytesPropios;
       acc.archivosTotales += archivosPropios;
   }
   ```
   De este modo toda carpeta intermedia sin archivos directos queda creada y recibe la suma exacta de sus descendientes en `O(D * profundidadMedia)`.
5. Extraer:
   - `desglosePrimerNivel`: hijos directos de `rutaRaiz` ordenados de mayor a menor peso.
   - `topCarpetas`: las `K` subcarpetas más pesadas excluyendo la propia `rutaRaiz` (priorizando nodos donde se concentra el peso para evitar listar cadenas triviales de carpetas de un solo hijo).
   - `topArchivos`: fusión de los `N` `TopKMinHeap` locales.
6. **Verificación:** test con ramas profundas (`8+` niveles) con carpetas intermedias vacías de archivos propios robadas entre hilos, *hard links* POSIX y un directorio vacío, validando que `bytesTotalesRaiz` y los porcentajes sean exactos.

### Fase 4 — Presentación Visual en `Menu`
1. Integrar en [Menu.java](../../src/menu/Menu.java) la opción `5. Radar de espacio (Top carpetas y archivos gigantes)` permitiendo analizar `user.home` por defecto o cualquier ruta indicada.
2. Renderizar tres bloques concisos:
   - Resumen general (ruta, peso total, archivos escaneados, carpetas omitidas por permisos o distinto disco y tiempo en `ms`).
   - Distribución de primer nivel con barra proporcional (`Documentos  [██████░░░░]  61.2 %   42.1 GB`).
   - Tabla de `Top K` archivos individuales más grandes con su ruta completa.

---

## 6. Checklist de Aceptación y Benchmarks

- [ ] **Cero lecturas de contenido:** solo consume `BasicFileAttributes` ya provistos por `HiloExploradorBase`.
- [ ] **Exactitud concurrente:** ejecutar el análisis con `1` hilo o con `availableProcessors()` hilos produce exactamente los mismos bytes totales y el mismo `Top K`.
- [ ] **Memoria constante en Top-K:** analizar un árbol con cientos de miles de archivos pequeños no incrementa la retención del *Min-Heap* más allá de `N * K` entradas.
- [ ] **Aislamiento de partición (`mismoFileStore`):** los puntos de montaje externos dentro del árbol no distorsionan el cálculo de la partición analizada.
- [ ] **Hard links POSIX deduplicados:** múltiples enlaces duros al mismo archivo suman su tamaño físico una sola vez al total de disco.

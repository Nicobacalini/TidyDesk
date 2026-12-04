# TidyDesk — Motor Multihilo de Búsqueda y Detección de Duplicados

**TidyDesk** es un motor concurrente de exploración de archivos y detección de duplicados en consola, que diseñé desde cero sin dependencias externas. Su objetivo es recorrer sistemas de archivos a máxima velocidad aplicando principios de Arquitectura de Computadoras y Sistemas Operativos: aprovechar los núcleos del procesador sin cuellos de botella por sincronización, minimizar llamadas al kernel (*syscalls*) y mantener un consumo de memoria acotado incluso frente a archivos de varios gigabytes.

Para evitar la contención de una cola compartida única y evitar que los hilos ocupados pierdan tiempo repartiendo tareas, TidyDesk resuelve el recorrido de directorios mediante un mecanismo propio de robo de trabajo (*work-stealing*) libre de cerrojos: cada hilo dueño opera por arriba de su propia cola en recorrido en profundidad (DFS), mientras que los hilos ociosos roban trabajo por el fondo a un compañero. De esta forma, el hilo activo mantiene calientes sus líneas de caché sin detenerse a coordinar y los ladrones toman las ramas más cercanas a la raíz. La evolución completa de este diseño desde `v0` hasta `v3` se detalla en [4. Evolución de Diseño (v0 a v3) y el Porqué de cada Decisión](docs/04_evolucion_y_el_porque.md).

---

## Decisiones y por qué lo diseñé así

1. **Algoritmo Asimétrico Libre de Cerrojos (`ConcurrentLinkedDeque<Path>`)**:
   * **El hilo dueño opera por arriba (`pollFirst`) en $\mathcal{O}(1)$**: Mantiene calientes las líneas de caché L1/L2 gracias a la localidad espacial y temporal del recorrido en profundidad y conserva en memoria únicamente la rama activa.
   * **Los hilos libres roban por abajo (`pollLast`) en $\mathcal{O}(1)$**: Extraen la carpeta más antigua del compañero, correspondiente a las ramas más cercanas a la raíz del disco, minimizando la cantidad de robos y evitando contención con la cabeza de la cola.
2. **Espera sin desperdiciar CPU**:
   * **Suspensión segura:** si al quedarse sin trabajo un hilo no logra robar de ninguna cola compañera, se marca inactivo y se suspende (`monitor.wait(ESPERA_POLL_MS)`) hasta que otro compañero avise que apiló trabajo nuevo (`notifyAll()`), consumiendo 0 % de CPU en reposo (con un sondeo de seguridad cada 50 ms).
3. **Eficiencia a Nivel de Sistema Operativo y Kernel (Java NIO.2)**:
   * En lugar de `File.listFiles()`, que carga todo el directorio de golpe en el *heap* y hace múltiples consultas al sistema operativo por archivo, uso `Files.newDirectoryStream` (lectura en *streaming*) junto con `Files.readAttributes(..., LinkOption.NOFOLLOW_LINKS)`, resolviendo tipo, tamaño e identificador físico (`fileKey`) en **una sola *syscall* por entrada**.
   * Descarte de enlaces simbólicos y entradas especiales (incluidas *NTFS junctions* en Windows) antes de apilar para prevenir ciclos infinitos, junto con exclusión nativa por SO: rutas virtuales en Linux (`/proc`, `/sys`, `/dev`, `/run`), *firmlinks* APFS y árboles virtuales en macOS (`/System/Volumes/Data`, `/dev`, `/.Spotlight-V100`, `/.fseventsd`, `/private/var/vm`) y metadatos protegidos de volumen en Windows (`System Volume Information`, `$Recycle.Bin`, `$WinREAgent`), más poda opcional en $\mathcal{O}(1)$ de carpetas de desarrollo, contenedores, *sandboxes* y cachés.
4. **Recolección sin contención (*Blackboard* y mapas locales por hilo)**:
   * En búsqueda por nombre (`buscadorArchivo`), los trabajadores anotan coincidencias en una `ConcurrentLinkedQueue<String>` libre de bloqueos (`TableroBusqueda`).
   * En detección de duplicados (`buscadorDuplicados`), cada hilo agrupa tamaños en su propio `HashMap` local (cero *locks* durante toda la exploración) y los resultados se fusionan recién tras `join()`, deduplicando *hard links* POSIX mediante `attrs.fileKey()`.
5. **Embudo de 3 Etapas para Archivos Duplicados (`SHA-256` en *streaming*)**:
   * **Etapa 1 (Tamaño exacto, 0 bytes leídos):** descarta ~90 % de archivos con tamaño único reutilizando los atributos ya leídos por `HiloExploradorBase` y difiere la consulta `dos:attributes` de *placeholders* en la nube de Windows solo a tamaños empatados.
   * **Etapa 2 (Hash parcial `4 KB` inicio + `4 KB` fin):** para candidatos `> 16 KB`, filtra falsos empates sin leer el archivo entero verificando el tamaño en vuelo vía `FileChannel`.
   * **Etapa 3 (`SHA-256` completo por bloques de `64 KB`):** lectura en *streaming* sobre un pool de E/S acotado (`Math.min(availableProcessors(), 4)`) que procesa todos los grupos en un único lote plano, reutiliza buffers `ThreadLocal` (liberados automáticamente al cerrar el pool) y mantiene el consumo de RAM constante sin importar el tamaño de los archivos.

> **Alcance de la detección de duplicados (v1):** modo estrictamente de **solo lectura** (reporta los grupos ordenados por espacio recuperable, acotando la vista en consola al Top 50, sin eliminar ni mover archivos). En Linux y macOS los *hard links* se deduplican vía `attrs.fileKey()`; en Windows sobre OpenJDK `fileKey()` devuelve `null`, por lo que dos *hard links* NTFS se evalúan como candidatos independientes.

---

## Demostración de Uso en Consola

```text
========== TidyDesk ==========
1. Buscar archivo
2. Buscar archivos duplicados (por hash)
0. Salir
Elige una opcion: 1
Introduce el nombre del archivo: 01_arquitectura_y_patrones.md
Introduce la ruta inicial (presiona Enter para usar '/'): ~/Escritorio/proyectos/TidyDesk
Excluir carpetas de desarrollo, cache y snapshots? (S/n): S
Buscando '01_arquitectura_y_patrones.md' en '/home/nico/Escritorio/proyectos/TidyDesk' (excluir ruido: si)...

Coincidencia encontrada! -> /home/nico/Escritorio/proyectos/TidyDesk/docs/01_arquitectura_y_patrones.md

------------------------------------------------
Busqueda completada en: 4 ms
Total de coincidencias halladas: 1
------------------------------------------------

========== TidyDesk ==========
1. Buscar archivo
2. Buscar archivos duplicados (por hash)
0. Salir
Elige una opcion: 2
Introduce la ruta inicial (presiona Enter para usar '/home/nico'): 
Usando carpeta de usuario: /home/nico
Excluir carpetas de desarrollo y cache? (S/n): S
Buscando duplicados en '/home/nico' (excluir ruido: si)...

[Grupo 1] 2 copias | 18.98 MB c/u | recuperable: 18.98 MB | SHA-256: 7cc00156c6bc4a8e910f2d3c4b5a69788e9d0c1b2a3f4e5d6c7b8a9f0e1d2c3b
  - /home/nico/Descargas/proyecto-a/lib/groovy.jar
  - /home/nico/Descargas/proyecto-b/lib/groovy.jar

------------------------------------------------
Busqueda de duplicados completada en: 191 ms
Embudo: 5863 escaneados -> 1683 candidatos por tamano -> 191 hash parcial -> 1623 hash completo -> 222 grupos confirmados
Espacio total recuperable: 41.91 MB
------------------------------------------------
```

---

## Estructura del Proyecto

```text
TidyDesk/
├── README.md                        # Resumen arquitectónico y guía rápida
├── .github/workflows/ci.yml         # Pipeline CI multiplataforma (Ubuntu, Windows, macOS × JDK 17/21)
├── docs/                            # Documentación técnica detallada
├── src/                             # Código fuente de producción
│   ├── Main.java                    # Punto de entrada de la aplicación
│   ├── menu/
│   │   └── Menu.java                # Interfaz interactiva CLI (búsqueda por nombre y duplicados Top-50)
│   ├── motor/                       # Motor genérico y extensible de exploración multihilo
│   │   ├── HiloExploradorBase.java        # Plantilla base (Template Method + hooks + DFS local + NIO.2)
│   │   ├── SupervisorExploracion.java     # Mediador, árbitro de parada y orquestador de trabajadores
│   │   └── ValidadorRuta.java             # Validación de directorios, expansión de '~' y user.home seguro
│   ├── buscadorArchivo/             # Especialización concreta: búsqueda por nombre
│   │   ├── BuscadorLocal.java             # Fachada de búsqueda por nombre
│   │   ├── FiltroRutasBusqueda.java       # Poda opcional O(1) de cachés, build y snapshots
│   │   ├── HiloTrabajadorBuscador.java    # Trabajador que filtra subcarpetas y compara nombres
│   │   ├── ResultadoBusqueda.java         # Record inmutable con el resultado de búsqueda
│   │   └── TableroBusqueda.java           # Pizarra concurrente sin bloqueos
│   └── buscadorDuplicados/          # Especialización concreta: duplicados por hash en 3 etapas
│       ├── BuscadorDuplicados.java        # Fachada que orquesta Etapa 1 y lotes paralelos de Etapas 2/3
│       ├── CalculadorHash.java            # Hash parcial (4 KB + 4 KB) y SHA-256 en streaming (64 KB)
│       ├── ConfiguracionDuplicados.java   # Record de configuración validada
│       ├── FiltroExclusiones.java         # Poda O(1) multiplataforma + filtro diferido dos:attributes
│       ├── FirmaHash.java                 # Envoltura inmutable byte[] sin Strings intermedios
│       ├── GrupoDuplicados.java           # Record de grupo confirmado y espacio recuperable
│       ├── HiloRecolectorTamano.java      # Trabajador Etapa 1 sin contención + deduplicación fileKey
│       └── ResultadoDuplicados.java       # Record con métricas del embudo y grupos ordenados por impacto
└── test/                            # Suite automatizada sin dependencias externas (43 pruebas)
    ├── EjecutorPruebas.java         # Punto de entrada de pruebas (javac / java -ea)
    ├── soporte/Pruebas.java         # Aserciones y limpieza recursiva de temporales
    ├── motor/                       # Pruebas de hooks, supervisor y validación de rutas
    ├── buscadorArchivo/             # Pruebas de búsqueda, symlinks y poda de ruido
    ├── buscadorDuplicados/          # Pruebas unitarias e integración del embudo completo
    └── menu/                        # Pruebas de formato de unidades y flujos interactivos CLI
```

---

## Requisitos, Compilación y Ejecución

* **Requisitos**: **Java JDK 17 o superior** (utiliza `record`, `HexFormat`, Java NIO.2 y `Console.charset()`). Sin dependencias externas.

### En Linux / macOS:

```bash
# 1. Crear el directorio de salida y compilar todos los paquetes
mkdir -p bin
javac -encoding UTF-8 -d bin src/Main.java src/menu/Menu.java src/motor/*.java src/buscadorArchivo/*.java src/buscadorDuplicados/*.java

# 2. Ejecutar TidyDesk
java -cp bin Main
```

### En Windows (PowerShell):

```powershell
# 1. Crear el directorio de salida y compilar todos los paquetes
New-Item -ItemType Directory -Force -Path bin | Out-Null
javac -encoding UTF-8 -d bin (Get-ChildItem -Recurse -Filter *.java src).FullName

# 2. Ejecutar TidyDesk
java -cp bin Main
```

### En Windows (CMD):

```cmd
:: 1. Crear el directorio de salida y compilar todos los paquetes
if not exist bin mkdir bin
javac -encoding UTF-8 -d bin src\Main.java src\menu\Menu.java src\motor\*.java src\buscadorArchivo\*.java src\buscadorDuplicados\*.java

:: 2. Ejecutar TidyDesk
java -cp bin Main
```

### Ejecutar la Suite de Pruebas Automatizadas

```bash
mkdir -p build/test
find src test -name '*.java' | sort > build/test-sources.txt
javac -encoding UTF-8 -d build/test @build/test-sources.txt
java -ea -Xmx512m -cp build/test EjecutorPruebas
```

En cada `push` o `pull_request`, el pipeline de GitHub Actions ([.github/workflows/ci.yml](.github/workflows/ci.yml)) valida automáticamente la compilación, las pruebas y el arranque CLI sobre **Ubuntu, Windows y macOS** en **JDK 17 y JDK 21**.

---

## Documentación Técnica Detallada

Consulta las siguientes guías para profundizar en las decisiones de diseño, los fundamentos de **Arquitectura de Computadoras y Sistemas Operativos**, la evolución del algoritmo (v0 a v3) y las demostraciones formales de concurrencia:

- [1. Arquitectura de Software y Patrones de Diseño](docs/01_arquitectura_y_patrones.md)
- [2. Diseño, Decisiones de Concurrencia y Work-Stealing](docs/02_Diseño_decisiones_de_concurrencia_y_trabajo.md)
- [3. Decisiones de Optimización: SO, Caché y Concurrencia](docs/03_decisiones_de_opti_SO_cache_Concurrencia.md)
- [4. Evolución de Diseño (v0 a v3) y el Porqué de cada Decisión](docs/04_evolucion_y_el_porque.md)
- [5. Complejidad Algorítmica y Demostración Concurrente](docs/05_complejidad_alg_y_Demostración_concurrente.md)

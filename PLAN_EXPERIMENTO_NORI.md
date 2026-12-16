# Plan de Implementación — Experimento Nori (v3: Estudio Móvil de Documentos + Hot-Swap Dual Gemma)

> **Estado:** Planificación auditada sobre `/home/kineyo/Documents/Experimento_Nori` (rama `experimento-nori` desde `Kofu_Mobile/main` @ `7c450ee`), `Proyecto_Kofu` (`v1.6.0`) y `Modelo_Kofu/Qwen3.5_4B_Base_Muda_A100.ipynb`. **Solo planificación: cero archivos de código modificados.**

---

## 1. Visión y Objetivo

Transformar **Experimento Nori** de una app de chat monolítica en un **generador móvil de documentos 100% offline** (`.docx` APA 7 / plantillas `.dotx`, `.xlsx` con fórmulas, `.pptx` 16:9, `.pdf` nativo y `.json`) impulsado por una **arquitectura de cambio de modelos en caliente (*hot-swap*)** de dos roles especializados:

1. **Slot Chat (`ModelRole.CHAT` — `Gemma IT`):** conversación fluida, natural, lluvia de ideas, aclaración de requisitos y revisión del documento ya generado.
2. **Slot Documentos (`ModelRole.DOCUMENT` — `Gemma Nori-Muda`):** variante entrenada con el protocolo **Modo Mudo (`MOTOR_DOCUMENTAL_MUDO_RAG_V1`)** de `Modelo_Kofu` (cero conversación, `<tool_call>` RAG-Only, JSON-First, APA 7, esquemas Office).

Un **enrutador dinámico (`NoriIntentRouter`)** y un **gestor de pool serializado (`ModelPoolManager`)** cambian automáticamente entre ambos modelos cuando el usuario pide crear o editar un documento (y regresan a `Gemma IT` al volver a platicar, con histéresis para evitar *thrashing*), manteniendo:
- **Alta velocidad estable** (`LiteRT-LM` en GPU Adreno prioritario + `llama.cpp` JNI fallback con `LoRA hot-swap` o `mmap`).
- **Supervivencia frente al Android Process Killer (`lmkd`)** (`ForegroundService`, `PARTIAL_WAKE_LOCK`, `onTrimMemory` corregido, *checkpointing* atómico con `AtomicFile` y `ExitReasonTracker`).
- **Control activo de *thermal throttling*** (`ThermalGovernor` predictivo con `PowerManager.getThermalHeadroom`, separación real de núcleos *Prime / Performance / Little* y *pacing* adaptativo).
- **Identidad visual propia** usando la imagen adjunta de **Nori** (`735×843` RGB JPEG) como icono adaptativo y avatar de la app.

### Referencia Base (Medida en CPU vs. Objetivo Móvil con Hot-Swap)

| Métrica | Referencia `Proyecto_Kofu` (CPU i5-8265U, `Qwen3.5-4B-Muda-Q4_K_M`) | Objetivo `Experimento Nori` (Adreno + LiteRT-LM / `llama.cpp`) |
|---|---|---|
| Documento de prueba | 15 págs (5,336 palabras, 14 secciones) | 15–17 págs (14–16 secciones, 0 truncamientos) |
| Tokens totales | 16,692 (8,781 *prompt* + 7,911 *completion*) | ~15,000–18,000 (ventana fija `n_ctx = 4096`) |
| Velocidad de *decode* | `6.64 tok/s` | `35–55+ tok/s` sostenidos (CV < 20%) |
| Pausa entre secciones (TTFT) | `17.6–25.5 s` | `1.0–3.5 s` (*prefix reuse* + *pacing*) |
| Latencia de *hot-swap* (`CHAT ↔ DOC`) | N/A (1 modelo) | `< 50 ms` (LoRA GGUF) · `0.3–1.5 s` (mmap GGUF) · `1.5–4 s` (LiteRT-LM con `cacheDir` cálido) |
| Tiempo total (15–17 págs) | `24 min 33 s` (`1,472.8 s`) | `~3.2–5.0 min` |

---

## 2. Auditoría Real del Repositorio Clonado (19 Fallos y Brechas)

Al revisar `/home/kineyo/Documents/Experimento_Nori` (`main` @ `7c450ee`) y compararlo con `Proyecto_Kofu`, se confirmaron **19 problemas/brechas concretos** que deben resolverse para que el estudio de documentos y el *hot-swap* funcionen sin fallos:

### A. Estabilidad, LMK, Térmica y UI
| # | Archivo / Ubicación | Fallo o brecha real | Impacto | Solución |
|---|---|---|---|---|
| 1 | `MainActivity.kt:108` | `onTrimMemory` compara `level >= TRIM_MEMORY_RUNNING_CRITICAL` (`15`). Como `TRIM_MEMORY_UI_HIDDEN` es `20`, `20 >= 15` siempre es `true`. | Cambiar de app o ir a Home **cancela la generación y borra el KV cache**. | Tratar `UI_HIDDEN (20)` solo para cachés visuales (`Coil`); jamás cancelar inferencia activa. |
| 2 | `MainActivity.kt:45` | `FLAG_KEEP_SCREEN_ON` activo permanentemente. | Añade `1.5–3 W` de calor de pantalla junto al SoC y acelera *throttling*. | Eliminarlo por defecto; usar `PARTIAL_WAKE_LOCK` en el servicio para generar con pantalla apagada. |
| 3 | `ChatScreen.kt:144, 207, 254` | `generateChatStream()` y `loadModel()` se lanzan con `rememberCoroutineScope()`. `MainActivity` no declara `configChanges`. | **Rotar la pantalla o usar pantalla dividida aborta la generación y el cambio de modelo.** | Mover el ciclo de vida de generación y *hot-swap* a `NoriInferenceService` + `ModelPoolManager` (`SupervisorJob` de app); la UI solo observa `StateFlow`. |
| 4 | `ChatScreen.kt:269, 330` | Concatena `accumulatedText += chunk`, actualiza `messages[index]` y ejecuta `scrollToItem` **en cada token**. | A `50 tok/s`, Compose/Skia consume CPU y GPU Adreno compitiendo con LiteRT-LM. | *Coalescing* en `StringBuilder` emitiendo a la UI cada **`50–80 ms`** (~12–16 fps para texto). |
| 5 | `kofu_engine.cpp:512-516` | `trim_memory()` cancela si `is_generating_` y retorna sin liberar KV cache ni distinguir severidad. | Destruye documentos largos ante avisos leves. | `trim_memory(int level)`: solo recortar en frontera de sección o en reposo; nunca abortar sin *checkpoint*. |
| 6 | `kofu_engine.cpp:159, 267-268` | Agrupa **Prime + Performance** y fija `strict_cpu = true`, `GGML_SCHED_PRIO_HIGH` y `poll` por defecto (`50`, *busy-wait*). | Satura el núcleo Prime y dispara `THERMAL_STATUS_SEVERE` en 45–60 s. | Separar 3 clústeres (`little`, `perf`, `prime`), bajar `poll` (`0–10`), `PRIO_NORMAL` en sostenido y excluir Prime al subir temperatura. |
| 7 | `kofu_engine.cpp:791` | `min_safe_ram = 120 MB` (`5nm`/`Frontier`) y `180 MB` (`7nm`). | `lmkd` con PSI en Android 10+ mata apps a `400–650 MB` en MIUI/HyperOS/OneUI. | Subir umbrales (`450 MB` / `300 MB`), leer `RssAnon`/`RssFile` en `/proc/self/status` y `ActivityManager.MemoryInfo.lowMemory`. |

### B. Motor de Inferencia, JNI y Hot-Swap
| # | Archivo / Ubicación | Fallo o brecha real | Impacto | Solución |
|---|---|---|---|---|
| 8 | `kofu_engine.cpp:94`, `LlamaRepository.kt:181`, `ModelDownloadService.kt:92` | Diseño **monolítico de 1 solo modelo**: 1 `KofuEngine` singleton, 1 `selectedModel`, 1 `downloadJob`. | No permite slots `CHAT` / `DOCUMENT`, ni *hot-swap* con estado, ni cola de descarga dual. | Introducir `ModelPoolManager` con `ModelRole` (`CHAT`, `DOCUMENT`), slots C++ / LoRA por handle y cola secuencial en `ModelDownloadService`. |
| 9 | `kofu_engine.cpp:250` | `swa_full = true` y KV cache `F16` por defecto. | En Gemma 3 (5:1 local:global) gasta 3–5× más RAM KV. | Habilitar KV cache `GGML_TYPE_Q8_0` (`type_k`/`type_v`) y `swa_full = false` en modo secciones (sin *shifting*). |
| 10 | `kofu_engine.cpp:631-646, 801-815` | Poda y *Context Shifting* usan `keep_prefix = 64`. | Trunca `MUDA_SYSTEM_PROMPT` (~400 tokens) y rompe JSON/APA7. | Fijar `keep_prefix` al tamaño exacto en tokens del `system_prompt`. |
| 11 | `kofu_engine.cpp:887` | `tokens_per_second` divide tokens generados entre tiempo total (incluyendo *prefill*/TTFT). | Oculta si el cuello es *prefill*, *decode* o *hot-swap*. | Reportar por separado `swap_ms`, `ttft_ms`, `prefill_tps`, `decode_tps` (EMA 32 tok), `kv_reused_tokens`. |
| 12 | `kofu_jni.cpp:130, 197` | `env->NewStringUTF(token.c_str())` exige *Modified UTF-8*. | **Crash `JNI FatalError`** en ART con cualquier emoji o carácter UTF-8 de 4 bytes. | Emitir `jbyteArray` (`onTokenBytes(ByteArray)`) y decodificar con `Charsets.UTF_8` en Kotlin (+ `proguard-rules.pro`). |
| 13 | `kofu_jni.cpp:23` | Símbolos JNI ligados a `com_kofu_assistant_repository_KofuNativeEngine_*`. | Cambiar `namespace` rompe JNI con `UnsatisfiedLinkError`. | Mantener `namespace = "com.kofu.assistant"` y cambiar solo `applicationId = "com.kofu.nori"` (instalación *side-by-side*). |
| 14 | `ModelDownloadService.kt:223`, `model_loader.cpp:154` | Validan `.litertlm` buscando `TFL3` en offset 4. Mutan `mutableStateOf` desde `Dispatchers.IO` (también `LlamaRepository.kt:670`). | **Elimina automáticamente** cualquier `.litertlm` descargado (su cabecera real es `LITERTLM` en offset 0) y causa *race conditions* en Compose. | Validar `LITERTLM` (`4C 49 54 45 52 54 4C 4D` offset 0), `TFL3` (`.tflite` offset 4), `PK\x03\x04` (`.task` offset 0), `GGUF` (offset 0). Migrar mutaciones a `Dispatchers.Main` / `MutableStateFlow`. |
| 15 | `LlamaRepository.kt:375, 852, 1042` | `loadModel()` envía `.litertlm` a `nativeLoadModelFd` (`llama.cpp`); `getExpectedMinSize()` exige `1.4 GB` por defecto; solo escanea `.gguf`. | Rechaza Gemma 1B (~600–850 MB) y adaptadores LoRA (~40 MB); ignora `.litertlm`/`.task`. | Ruteo por extensión a `NoriInferenceEngine`, campos `minBytes`, `sha256`, `role` y `isLoraAdapter` en `ModelOption`, escaneo de `.litertlm`/`.task`/`.gguf`. |
| 16 | `AndroidManifest.xml`, `network_security_config.xml`, `build.gradle.kts` | Faltan `<uses-native-library android:required="false"/>` (OpenCL/DSP), `WAKE_LOCK`, `FOREGROUND_SERVICE_SPECIAL_USE`, `FileProvider`. `cleartextTrafficPermitted="true"` global. Kotlin `1.9.22`, AGP `8.3.2`, `compileSdk = 34`, `node7nm` `minSdk = 21`. | En Android 12+, `dlopen("libOpenCL.so")` falla forzando CPU. `litertlm-android` (`0.20.x`) exige **Kotlin 2.3+** y **`minSdk >= 24`** (rompería `node7nm`). | Declarar `<uses-native-library>`, permisos FGS/`WAKE_LOCK`, `FileProvider`; restringir *cleartext* a `localhost`/`127.0.0.1`/`10.0.2.2`; subir Kotlin `2.3.x` + plugin Compose + AGP `8.7+` + `compileSdk = 35`; aislar `litertlm-android` en *flavors* `node5nm`/`frontierSub5nm` (con *stub* en `node7nm`). |
| 17 | `AppUpdateManager.kt:36` | Apunta a `Kineyo/Kofu_Mobile/releases` y elige el primer `.apk`. | Ofrecería instalar `Kofu_Mobile` o un APK de otra arquitectura/tier. | Apuntar a releases de `Experimento_Nori` (o filtrar por prefijo `nori-` y `BuildConfig.SILICON_TIER`). |

### C. Capacidades de Generador de Documentos y RAG
| # | Archivo / Ubicación | Fallo o brecha real | Impacto | Solución |
|---|---|---|---|---|
| 18 | `KofuRagDatabase.kt:260` | Re-escribe toda la tabla SQLite FTS4 en cada arranque (`replaceDocuments`) sin consultarla; solo lee `kofu_knowledge_shards.json` (53 docs). No ingesta archivos del usuario ni tiene `rag_sql_query`. | Arranque lento y RAG insuficiente para documentos largos APA 7. | Añadir `KbinReader` para `kofu_rag_wiki_alpaca.kbin` (518 docs), `style_guides.kbin` y `templates_catalog.kbin`; cachear SQLite por `crc32`; añadir `NoriFileIngest` (adjuntos por sesión + fusión RRF) y `executeReadOnlySql()`. |
| 19 | Brecha Office / Estudio | No existe escritor `.docx`/`.pptx`/`.xlsx`/`.pdf`, ni conversor `.dotx -> .docx`, ni `OfficeSnapshot` editable, ni pantalla de biblioteca/plantillas. `PromptFormatter` no sanitiza `<tool_call>`/`<tool_response>` en entradas de usuario. | No puede generar ni editar documentos reales ni protegerse contra inyección de herramientas. | Crear `NoriOoxmlWriter` (Kotlin puro `ZipOutputStream` + `.dotx -> .docx`), exportador `.pdf` nativo (`WebView`/`PrintDocumentAdapter` o `PdfDocument`), `NoriDocumentSnapshot` + `applyTargetPatch`, y UI de 4 pestañas (`Chat`, `Documentos`, `Plantillas`, `Modelos`) + `NoriEditorScreen`. |

---

## 3. Arquitectura General (Estudio Móvil + Hot-Swap Dual)

```mermaid
flowchart TD
    subgraph UI["Jetpack Compose — Estudio Móvil Nori (Coalescing 50-80ms)"]
        T1["Chat\n(Plática + Tarjetas Doc)"]
        T2["Documentos\n(Biblioteca + Reanudar)"]
        T3["Plantillas\n(APA7 / .dotx / .potx)"]
        T4["Modelos\n(2 Slots + Hot-Swap)"]
        ED["NoriEditorScreen\n(Snapshot + Parche targetId)"]
    end

    UI --> ROUTER["NoriIntentRouter\n(Chip explícito -> Léxico O(1) -> Handoff Gemma IT)"]
    ROUTER -- "CHAT" --> SVC["NoriInferenceService\n(ForegroundService specialUse + PARTIAL_WAKE_LOCK)"]
    ROUTER -- "DOC_GEN / DOC_PATCH" --> ORCH["NoriDocumentOrchestrator\n(Multi-turno tool_call + 14-16 secciones + AtomicFile)"]
    ORCH --> SVC

    SVC --> POOL["ModelPoolManager\n(Dispatcher serializado limitedParallelism=1 + SwapCooldown)"]
    SVC --> THERM["ThermalGovernor\n(getThermalHeadroom + Histéresis)"]
    SVC --> MEM["MemoryGuard\n(RssAnon/RssFile + MemAvailable + ExitReasons)"]

    POOL --> S1["Slot CHAT\nGemma IT"]
    POOL --> S2["Slot DOCUMENT\nGemma Nori-Muda (o LoRA)"]

    S1 & S2 --> ENG{"NoriInferenceEngine"}
    ENG -- "Prioridad #1 (.litertlm)\n1 solo Engine GPU activo" --> LITERT["LiteRtLmEngine\n(Backend.GPU + cacheDir/<modelId>/)"]
    ENG -- "Fallback (.gguf) / LoRA\no node7nm" --> LLAMA["LlamaCppEngine\n(libkofu_engine.so + mmap + llama_set_adapters_lora)"]

    ORCH --> RAG["NoriRagRepository\n(KBIN 518 docs + Adjuntos RRF + SQL RO)"]
    ORCH --> OOXML["NoriOoxmlWriter + NoriPdfExporter\n(.docx/.dotx, .xlsx, .pptx, .pdf nativo)"]
    OOXML --> FP["FileProvider -> Abrir / Compartir"]
```

---

## 4. Arquitectura de Cambio de Modelos en Caliente (*Hot-Swap*)

### Regla crítica de hardware descubierta (LiteRT-LM vs. `llama.cpp`)
- **En `LiteRT-LM` (`Backend.GPU()`):** inicializar **dos `Engine` GPU simultáneos** dentro del mismo proceso provoca conflictos de contexto OpenCL/WebGPU (`Failed to create input buffers`) y duplica la RAM nativa (muerte inmediata por `lmkd`). Por eso `LiteRtLmEngine` impone **exactamente 1 `Engine` activo**, cerrando el anterior (`conversation.close()` -> `engine.close()` -> `null` con `AtomicBoolean`) **antes** de inicializar el siguiente, usando **subdirectorios `cacheDir` aislados por modelo** (`cacheDir/litert/<modelId>/`) para que nunca se sobrescriban ni recompilen sus *shaders* OpenCL.
- **En `llama.cpp` (`libkofu_engine.so`):** el `llama.h` ya embebido en `Experimento_Nori` incluye `llama_adapter_lora_init` (l. 692), `llama_set_adapters_lora` (l. 730) y `llama_state_seq_get_data` (l. 891), además de `mmap` *file-backed*.

### Las 3 Estrategias de *Hot-Swap* (selección automática por `ModelPoolManager`)

| Estrategia | Cuándo se activa (`AUTO`) | Cómo funciona | RAM pico aprox. (1B) | Latencia estimada | Pros / Contras |
|---|---|---|---:|---:|---|
| **1. `LORA_HOT_SWAP`** *(Ultra-rápida, GGUF)* | Backend `llama.cpp` + Slot 1 = `Gemma IT` base + Slot 2 = `nori-muda-lora.gguf` del mismo checkpoint. | Mantiene `llama_model*` en RAM y alterna `llama_set_adapters_lora(ctx, &adapter, 1, &scale)` (`0.0f` chat / `1.0f` docs) limpiando KV cache. | `~1.4 GB` *(+50 MB LoRA)* | **`< 50 ms`** | Mitad de RAM y descarga; requiere validar 5/5 silencio Modo Mudo sobre base IT. |
| **2. `SEQUENTIAL_SWAP`** *(Principal para LiteRT-LM GPU)* | Backend `LiteRT-LM` (`.litertlm`/`.task`) o teléfonos con `< 10 GB RAM` usando 2 `.gguf` distintos. | Cierra `Conversation` y `Engine` actual -> espera drenado nativo -> inicializa nuevo `Engine` con su propio `cacheDir/litert/<modelId>/` (o `mmap` GGUF aprovechando *page cache* del kernel Linux). | `~1.5–1.9 GB` *(sin pico 2×)* | **`1.5–4.0 s`** (LiteRT) · **`0.3–1.2 s`** (GGUF *warm page cache*) | 100% compatible con GPU Adreno y modelos distintos (ej. `Gemma 3 1B-IT` + `Gemma 3 1B-PT-Muda` o `Gemma 4 E2B`). |
| **3. `DUAL_RESIDENT_CPU`** *(Opcional flagship)* | Solo `llama.cpp` CPU + `MemAvailable >= 4.5 GB` (12+ GB RAM) + 2 `.gguf` 1B distintos. | Mantiene 2 `llama_model*` `mmap` abiertos por `slotId` en C++, pero **solo 1 `llama_context*` (KV cache) activo** a la vez. | `~2.3 GB` | **`< 150 ms`** | Instantáneo entre modelos completamente distintos; prohibido en `LiteRT-LM GPU`. |
| **4. `SINGLE_MODEL_FALLBACK`** *(Día 1 / sin Slot 2)* | Solo 1 modelo descargado (`Gemma IT` o `Nori-Muda`). | Usa el modelo disponible con aviso en UI (`"Descarga Nori-Muda para generación APA 7 estricta"`). | `~1.4 GB` | `0 ms` | La app funciona de inmediato sin exigir doble descarga inicial. |

### Máquina de Estados del `ModelPoolManager` y Anti-Thrashing
- **Serialización estricta:** todas las transiciones (`acquire(role)`, `preload()`, `unload()`) pasan por un `Mutex` y `Dispatchers.IO.limitedParallelism(1)`. Si llega un nuevo `acquire` mientras otro corre, el anterior se cancela cooperativamente antes de tocar OpenCL/JNI.
- **Estados:** `EMPTY` -> `LOADING(role)` -> `READY(role)` -> `GENERATING(role)` -> `SWAPPING(from, to)` -> `COOLDOWN` -> `ERROR(reason)`.
- **Ventana de gracia (*SwapCooldown*, configurable `30 / 60 / 120 s`):** al terminar de generar un documento, `ModelPoolManager` **no** regresa automáticamente a `Gemma IT`. Mantiene `DOCUMENT` cargado durante la ventana de gracia por si el usuario edita una sección (`applyTargetPatch`) o pide `"ahora hazlo en PowerPoint"`. Solo vuelve a `CHAT` cuando el usuario envía un mensaje conversacional o vence el *cooldown* con presión de RAM.
- **Preservación de contexto entre cambios:**
  - Al pasar de `CHAT -> DOCUMENT`: se guarda el historial de chat en `ChatCacheManager` (y opcionalmente se extraen los últimos 2–4 turnos como `briefing` compacto del documento).
  - Al pasar de `DOCUMENT -> CHAT`: se inserta en la sesión una tarjeta de documento + un resumen breve (`documentSummary` con título, formato, secciones y fuentes RAG) para que `Gemma IT` pueda responder preguntas como *"¿qué le agregarías a la conclusión?"* sin haber estado cargado durante la redacción.
- **Reconstrucción de `kofu_engine.hpp`:** reemplazar el singleton único por un mapa de *slots* (`int slotId = 0` chat, `1` document) + `nativeLoadLoraAdapter(slotId, path)` + `nativeSetLoraScale(slotId, scale)` + `nativeSetThermalProfile(level)` + `nativeTrimMemory(level)`.

### Enrutador Dinámico de Intención (`NoriIntentRouter`, 0 modelos extra)
1. **Capa 1 — Selección explícita (prioridad absoluta):** chips en el *composer* (`Chat`, `Word APA7`, `Excel`, `PowerPoint`, `JSON`) o acciones desde `NoriEditorScreen` (`Reescribir sección`) y `+ Nuevo documento`.
2. **Capa 2 — Clasificador léxico O(1):** extiende `DynamicDomainRouter` detectando verbos de creación (`crea`, `genera`, `redacta`, `elabora`, `arma`, `exporta`, `convierte`) + artefacto (`documento`, `word`, `docx`, `informe`, `ensayo`, `tesis`, `reporte`, `pdf`, `presentacion`, `pptx`, `diapositivas`, `excel`, `xlsx`, `hoja de calculo`, `apa 7`) + extensión opcional (`"de 15 paginas"`, `"8 diapositivas"`). Si supera el umbral, dispara `acquire(DOCUMENT)` y abre la tarjeta de progreso.
3. **Capa 3 — *Handoff* asistido en peticiones ambiguas:** si la intención es ambigua (ej. *"tengo una tarea de IA"*), `Gemma IT` responde normalmente y ofrece una píldora de acción rápida (`"Crear Word APA 7 con esto"`). Al pulsarla —o si el usuario confirma explícitamente—, pasa el contexto al `NoriDocumentOrchestrator` en `Slot DOCUMENT`.

---

## 5. Diseño del Generador Móvil de Documentos

### 5.1 Navegación y Pantallas (Jetpack Compose + Material 3)
Reutilizando `KofuTheme.kt` (con `OLED_BLACK` recomendado para ahorro térmico en pantallas AMOLED) y `NavigationBar` compacta de 4 destinos:

1. **`Chat` (`ChatScreen` refactorizado):**
   - Encabezado con avatar `nori_avatar.png`, píldora de **slot activo** (`Gemma IT · Chat` / `Nori-Muda · Docs` / `Cambiando…`), y acceso al `DebugHud`.
   - *Composer* con chips rápidos (`Chat`, `Word`, `Excel`, `PPTX`), botón **Adjuntar fuente** (`.txt`, `.md`, `.csv`, `.docx`, `.pptx`, `.xlsx`, `.pdf`) y botón **Plantilla**.
   - **Tarjeta de Documento** embebida en el hilo (en vivo durante generación: barra de progreso `Sección 4/14`, `tok/s`, `°C`, `Pausar/Cancelar`; al finalizar: título, formato, páginas/palabras estimadas, fuentes RAG, botones `Editar`, `Abrir`, `PDF`, `Compartir`).
2. **`Documentos` (`DocumentsScreen`):**
   - Sección **"Recuperables / En progreso"** desde `NoriCheckpointStore` (reanudación exacta tras pausa térmica o muerte `lmkd`).
   - Biblioteca local (`filesDir/nori_docs/<docId>/snapshot.json` + exportaciones en `Documents/Nori/`), filtros por formato, búsqueda, renombrar, duplicar, eliminar y compartir.
   - FAB **`+ Nuevo documento`** -> modal *wizard* rápido: Formato, Tema, Plantilla/Guía editorial, Extensión (`Corto 2–4 págs` / `Medio 6–10 págs` / `Largo 15–17 págs`), Fuentes adjuntas.
3. **`Plantillas` (`TemplatesScreen` — Centro de Plantillas):**
   - Lee `templates_catalog.kbin` (11 paquetes de `Proyecto_Kofu/templates/packages/`, ~189 KB c/u) + `style_guides.kbin` (12 guías).
   - Incluye `Plantillas APA 7.zip` (191 KB) empaquetado en `assets/templates/` para uso 100% offline desde el primer inicio; el resto descargable en streaming con `ZipInputStream` (validación **anti-ZIP-bomb**: máx `1,000` entradas, máx `50 MB` descomprimidos, sin `..`, `/`, `\`, ni `\x00`).
   - Botón **Importar `.dotx` / `.potx`** propia.
4. **`Modelos` (`ModelsHubScreen`):**
   - Tarjetas separadas para **Slot 1 (Chat — Gemma IT)** y **Slot 2 (Documentos — Gemma Nori-Muda / LoRA)**.
   - Cola de descarga reanudable de 2 slots (`ModelDownloadService` refactorizado): permite pulsar `"Instalar par recomendado"` (descarga Chat primero para usar la app al instante, luego Documentos).
   - Selector de política (`Automático`, `Secuencial LiteRT/GGUF`, `LoRA Hot-Swap`, `1 modelo`), *slider* de `SwapCooldown` (`30–120 s`), botón `Benchmark Hot-Swap`, medidor de RAM (`RssAnon`, `RssFile`, `MemAvailable`) y `Limpiar caché de shaders`.
5. **`Visor / Mini-Editor` (`NoriEditorScreen`):**
   - Port directo de `Proyecto_Kofu/rust/kofu-core/src/office_snapshot.rs` (`DocxSnapshot`, `PptxSnapshot`, `XlsxSnapshot` con `block_<i>`, `slide_<i>`, `sheet_<i>` estables).
   - Edición táctil de cada bloque (texto, nivel de encabezado 1–5, listas, celdas de tabla, notas del orador), reordenar, eliminar y **Deshacer (Undo)**.
   - **Parche puntual con IA (`applyTargetPatch`):** tocar un bloque -> `"Reescribir / Expandir / Corregir a APA 7"` -> adquiere `ModelRole.DOCUMENT`, regenera **solo** ese `targetId` sin alterar hermanos y actualiza el snapshot.
   - Botones de exportación: **`.docx`**, **`.xlsx`**, **`.pptx`**, **`.pdf`**, **`.md`**, **`.json`**.

### 5.2 Pipeline Documental, Ingesta y Escritura OOXML Nativa
- **Protocolo Modo Mudo completo (`MudaProtocol.kt`):** usa el `MUDA_SYSTEM_PROMPT` completo de `Modelo_Kofu` (los 4 formatos: `docx`, `pptx`, `xlsx`, `json_tags`, y las 4 herramientas: `rag_vector_search`, `rag_sql_query`, `rag_hybrid_search`, `rag_get_citation_metadata`). En `PromptFormatter.cpp`, sanitizar `<tool_call>` y `<tool_response>` **solo** en entradas crudas del usuario (nunca en turnos `tool` generados por la app).
- **Pipeline secuencial para 15–17 páginas (`NoriDocumentOrchestrator.kt`):**
  - *Corto (2–4 págs):* `<tool_call>` RAG (máx 3) -> 1 JSON completo `docx_apa7` / `pptx_deck` / `xlsx_workbook` (`max_tokens = 2048`).
  - *Medio/Largo (6–17 págs):* Turno 1: `<tool_call>` RAG inicial -> `doc_blueprint` (portada, resumen, 12–16 secciones). Turnos 2..N: por sección, RAG local + *rolling summary* de las últimas 3 secciones (~250 tok) -> JSON de la sección (`max_tokens = 1024`, evitando los cortes a 700 tokens de la prueba de referencia) -> validación/reparación JSON (máx 1 reintento) -> *checkpoint* atómico (`AtomicFile`) -> evaluación de `ThermalGovernor` y `MemoryGuard`. Turno final: deduplicación de `references_apa7` y ensamblado `NoriDocumentSnapshot`.
- **Ingesta de fuentes del usuario (`NoriFileIngest.kt`):**
  - `.txt`, `.md`, `.csv`: lectura en streaming acotada.
  - `.docx`, `.pptx`, `.xlsx`: Kotlin puro `ZipInputStream` + `XmlPullParser` (anti-ZIP-bomb: `<= 1,000` entradas, `<= 50 MB`).
  - `.pdf`: en fase inicial, soporte opcional mediante `pdfbox-android` (~1.5 MB) o extracción básica marcada como fase incremental (sin bloatear el APK).
  - Fusión con `kofu_rag_wiki_alpaca.kbin` (518 docs) y `kofu_knowledge_shards.json` (53 docs) usando **RRF (Reciprocal Rank Fusion)** igual que `Proyecto_Kofu/rust/kofu-core/src/rag_engine.rs`.
- **Escritor OOXML puro en Kotlin (`NoriOoxmlWriter.kt`, sin `Apache POI`):**
  - **`.docx` desde cero (APA 7):** márgenes `2.54 cm` (`1440 twips`), interlineado `2.0` (`480`), sangría `1.27 cm` (`720 twips`), `Times New Roman 12pt`, portada, resumen, niveles 1–5, citas en bloque, listas, tablas con nota APA 7, referencias alfabéticas y escape XML estricto.
  - **`.docx` desde plantilla `.dotx`:** copia en streaming `styles.xml`, `theme1.xml`, `header*.xml`, `footer*.xml`, `fontTable.xml`, `settings.xml` y `_rels/`, cambia en `[Content_Types].xml` `wordprocessingml.template.main+xml` -> `wordprocessingml.document.main+xml`, e inyecta el `word/document.xml` generado.
  - **`.xlsx`:** hojas (`name <= 31` chars), tipos texto/número, fórmulas reales (`<f>SUM(...)</f>`), `freeze_panes` y hoja `Fuentes_APA7`.
  - **`.pptx`:** `16:9` (o preservando `slideMasters`/`theme` de `.potx`), diapositivas, viñetas y `notesSlide`.
  - **`.pdf` (`NoriPdfExporter.kt`):** renderizado HTML/CSS limpio del `NoriDocumentSnapshot` vía `PrintDocumentAdapter` / `android.graphics.pdf.PdfDocument` nativo de Android (**0 dependencias externas**).

---

## 6. Anti-Process Killer (`lmkd`) y Control de *Thermal Throttling*

### 6.1 Supervivencia contra `lmkd` y OEM Killers
1. **`NoriInferenceService` (`ForegroundService`):** `foregroundServiceType="specialUse"` con `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Local offline LLM document generation"/>` (evita el límite de 6 h/24 h de `dataSync` en Android 15). Implementar `onTimeout()` en `NoriInferenceService` y `ModelDownloadService` para guardar estado y llamar `stopSelf()` antes de `RemoteServiceException`. Notificación `IMPORTANCE_LOW` actualizada máx 1 vez/s (`Slot · Sec X/Y · tok/s · °C`) con botones **Pausar** y **Cancelar**. Eleva `oom_score_adj` de `~700–900` a `~200`.
2. **`PARTIAL_WAKE_LOCK` acotado (`45 min`)** dentro del servicio, liberado en `finally`/`onDestroy`; pantalla apagable libremente.
3. **`onTrimMemory` por nivel:** `UI_HIDDEN (20)` -> ignorar para inferencia (solo caché visual); `RUNNING_MODERATE/LOW (5/10)` -> reducir *prefill batch*; `RUNNING_CRITICAL (15)` -> recortar KV cache al terminar la sección actual + *checkpoint* + desactivar `DUAL_RESIDENT_CPU`; `BACKGROUND/MODERATE/COMPLETE (40/60/80)` -> solo si no hay inferencia activa, liberar KV cache o descargar el modelo inactivo/activo.
4. **Memoria nativa y `MemoryGuard`:** `MemAvailable >= 450 MB` (`5nm`/`Frontier`) / `300 MB` (`7nm`), lectura de `RssAnon`/`RssFile`, `LLAMA_LOAD_MODE_MMAP`, KV cache `Q8_0`, `swa_full = false` en modo secciones, y desactivar *repack* en RAM o bajar `n_ctx` a `2048` si `MemAvailable < 2.5 GB`.
5. **Checkpointing atómico y recuperación:** reutilizar `androidx.core.util.AtomicFile` (ya usado en `ChatCacheManager.kt:5`) en `NoriCheckpointStore` (`filesDir/nori_jobs/<jobId>.json`). Al iniciar, `ExitReasonTracker` (API 30+) consulta `ActivityManager.getHistoricalProcessExitReasons`; si detecta `REASON_LOW_MEMORY` o `REASON_EXCESSIVE_RESOURCE_USAGE`, muestra banner **"Reanudar documento (Sección X/Y)"** y degrada `n_ctx` / estrategia de *swap*.
6. **Guía OEM opcional:** aviso al lanzar documentos `> 5` secciones para abrir `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (sin usar el permiso restringido `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).

### 6.2 `ThermalGovernor` Predictivo (con histéresis)
- **Señales:** `PowerManager.getThermalHeadroom(10)` (API 30+, primario) + `addThermalStatusListener` (API 29+) + `BatteryManager.EXTRA_TEMPERATURE / 10f` (respaldo API 21–28). Registrado dentro de `NoriInferenceService` (no en `MainActivity`).

| Estado | Entrada (Headroom / Temp / Status) | Salida (histéresis) | `llama.cpp` CPU | `LiteRT-LM` GPU (Adreno) | Pausa inter-sección |
|---|---|---|---|---|---:|
| **`COOL`** | `< 0.72` / `< 38 °C` / `NONE` | — | `perf` + `prime` (hasta 4 hilos), `poll=10`, `prefill=256`, `PRIO_NORMAL` | Sin freno (`Backend.GPU()`) | `200 ms` |
| **`WARM_SUSTAINED`** | `>= 0.72` / `>= 38 °C` / `LIGHT` | `< 0.62` / `< 36.5 °C` | **Solo `perf`** (sin Prime, 3 hilos), `poll=5`, `prefill=192`, `PRIO_NORMAL` | Pausa breve entre secciones | `1,000 ms` |
| **`HOT_PACING`** | `>= 0.85` / `>= 40.5 °C` / `MODERATE` | `< 0.75` / `< 39 °C` | **Solo `perf`** (2 hilos), `poll=0`, `prefill=128`, pausa `2 ms/tok` | *Pacing* inter-sección + *checkpoint* | `3,500 ms` |
| **`CRITICAL_COOLDOWN`** | `>= 0.96` / `>= 43 °C` / `SEVERE+` | `< 0.80` / `< 40 °C` | `ggml_threadpool_pause` + *checkpoint* + espera | Cerrar `Conversation` (conservar `Engine`) + *checkpoint* | `15,000–25,000 ms` |

- Dos *threadpools* en C++ (`threadpool_` decode y `threadpool_batch_` prefill) + `ggml_threadpool_pause` en reposo (`0%` CPU entre turnos).
- *Sampler* GBNF opcional (`llama_sampler_init_grammar`) para garantizar sintaxis JSON/<tool_call> válida en `GGUF` con modelos 1B.

---

## 7. Notebook Colab (`Modelo_Nori/Gemma_Nori_Muda_A100.ipynb`)

Reproduce las 21 celdas de `/home/kineyo/Documents/Modelo_Kofu/Qwen3.5_4B_Base_Muda_A100.ipynb` con rutas en `/content/drive/MyDrive/Experimento_Nori_Gemma_Muda` y reutilización automática (`reuse_kofu_dataset = True`) de los 3,000 ejemplos ya validados en `/content/drive/MyDrive/Modelo_Kofu_Qwen35_Muda/datasets/`.

### Matriz de Variantes de Entrenamiento (diseñada para *Hot-Swap*)

| Variante (`CFG.training_variant`) | Modelo base | Modo | Artefactos exportados | Mejor para |
|---|---|---|---|---|
| **`A: it_lora_hotswap`** *(Recomendada si buscas mínimo tamaño y `< 50 ms` en GGUF)* | `google/gemma-3-1b-it` (o `gemma-4-E2B-it`) | LoRA BF16 (`r=64, alpha=128`) sobre `q,k,v,o,gate,up,down` | 1) `.litertlm` fusionado (INT4) para `SEQUENTIAL_SWAP` Adreno<br>2) `nori-muda-lora-f16.gguf` (~40–65 MB) vía `convert_lora_to_gguf.py` para `LORA_HOT_SWAP` sobre `Gemma IT` | 4–8 GB RAM, 1 sola descarga base en GGUF + opción LiteRT-LM fusionada |
| **`B: base_full_sft`** *(Máximo silencio Modo Mudo)* | `google/gemma-3-1b-pt` (o `gemma-3-4b-pt` con torre visual congelada) | Full SFT BF16 (`lr=2e-5` 1B / `1e-5` 4B, `adamw_bnb_8bit`) | `.litertlm` (INT4) + `.gguf` (`Q4_K_M` y opcional `Q4_0`) | `SEQUENTIAL_SWAP` (Slot Chat = `Gemma IT` oficial, Slot Doc = `Gemma PT-Muda`) |

### Ajustes Técnicos Clave del Notebook
1. **Licencia *gated*:** aceptar términos de `google/gemma-*` en Hugging Face con la cuenta de `HF_TOKEN` (`shebxyd`).
2. **Paridad exacta del *Chat Template*** con `PromptFormatter.cpp` (inyectando `MUDA_SYSTEM_PROMPT` completo al inicio del primer `user`, `role == "tool"` mapeado a `user`, y **sin doble `<bos>`**):
   - Gemma 3: `<start_of_turn>user\n` / `<end_of_turn>\n` / `<start_of_turn>model\n`, `eos_token_id = [106, 1]`, `pad_token_id = 0` (con `assert`).
   - Gemma 4: `<|turn>user\n` / `<turn|>\n` / `<|turn>model\n`, `enable_thinking = False` explícito (sin bloques `<|channel>thought` fantasma).
3. **`token_type_ids` / `mm_token_type_ids`:** inyectados en `MudaDataCollator` como tensores de ceros (`remove_unused_columns = False`) para evitar errores de `transformers >= 5` en Gemma 3/4.
4. **Cero truncamiento de JSON:** descartar y registrar muestras `> max_seq_length (4096)` en lugar de cortarlas a mitad del JSON.
5. **Extensión de dataset (`+400` ejemplos opcionales):** añadir `docx_section_chunk` (sección individual + *rolling summary*) y `docx_target_patch` (reescritura de un solo bloque `target_id`) para entrenar exactamente los flujos del estudio móvil.
6. **Evaluación automática (7 pruebas):** las 5 originales de `Modelo_Kofu` + Prueba 6 (`docx_section_chunk` `max_new_tokens=1024`) + Prueba 7 (`docx_target_patch` JSON puntual).
7. **Exportación aislada:**
   - `/opt/litert-env` (Python 3.11): `litert-torch export_hf` (`--quantization_recipe=dynamic_wi4_afp32`, `--prefill_lengths=128,512`, `--cache_length=4096`, `--externalize_embedder=true`, `--jinja_chat_template_override`) -> verificar magic bytes `b"LITERTLM"` en offset 0, `SHA-256`, `minBytes` y *smoke test* con `litert-lm run`.
   - `llama.cpp`: `convert_hf_to_gguf.py` + `llama-quantize` (`Q4_K_M` / `Q4_0`) + `convert_lora_to_gguf.py` (si Variante A) -> *smoke test* `llama-cli`.
   - Publicación en Hugging Face (`shebxyd/Nori-Gemma3-1B-Muda-RAG` o `Nori-Gemma4-E2B-Muda-RAG`) con `SHA256SUMS.txt` y Model Card.

---

## 8. Fases de Implementación (Incrementales)

### Fase 0 — Repositorio y Rama *(Completada)*
- [x] Clon completo de `https://github.com/Kineyo/Kofu_Mobile.git` en `/home/kineyo/Documents/Experimento_Nori`.
- [x] Rama `experimento-nori` creada desde `main` (`7c450ee`); `main` y `Proyecto_Kofu` intactos.
- [x] Plan guardado en `/home/kineyo/Documents/Experimento_Nori/PLAN_EXPERIMENTO_NORI.md` (sin *commit*).

> [!TIP]
> **Piezas reutilizables en ramas remotas de `Kofu_Mobile`:** `origin/dev-test` (`083cfae`) ya contiene `nativeUpdateThermalStatus()` y un micro-embedder GGUF (hacer *cherry-pick* selectivo moviendo el listener a `NoriInferenceService`, **sin** arrastrar el rebrand `kaze` ni su `onTrimMemory(RUNNING_MODERATE)`). `origin/kofu-go` (`1030cc8`, `1e655ef`) aporta referencia de runtime `<= 2 GB` y umbral coseno RAG.

### Fase 1 — Identidad Visual (Nori) y Coexistencia *Side-by-Side*
- Procesar `/home/kineyo/.gemini/antigravity-cli/brain/cafd6f26-994f-45fc-b574-12268287c27a/.user_uploaded/uploaded_media_1797384795653.jpg` (`735×843` RGB JPEG) a `mipmap-{mdpi..xxxhdpi}/ic_launcher*.png` + *Adaptive Icon* (`mipmap-anydpi-v26/`, zona segura `66/108 dp`, fondo `#C894AC`) + `drawable-nodpi/nori_avatar.png`.
- `applicationId = "com.kofu.nori"` (mantener `namespace = "com.kofu.assistant"`), `app_name = "Experimento Nori"`, acciones `com.kofu.nori.ACTION_CONSOLE_*`, actualizar `TermsDialog.kt` y `AppUpdateManager.kt`.

### Fase 2 — Toolchain Gradle/Kotlin + Motor Dual + `ModelPoolManager` (*Hot-Swap*)
- Subir AGP `8.3.2` -> `8.7.3+`, Kotlin `1.9.22` -> `2.3.x`, añadir plugin `org.jetbrains.kotlin.plugin.compose`, Gradle `8.11.1+`, `compileSdk = 35`, `targetSdk = 35`.
- Añadir `litertlm-android:0.20.1` (versión fija verificada) solo en `node5nmImplementation` y `frontierSub5nmImplementation`, con *source set* compartido `src/litert/java` y *stub* en `src/node7nm/java`.
- `AndroidManifest.xml`: `<uses-native-library>` (OpenCL/DSP), `WAKE_LOCK`, `FOREGROUND_SERVICE_SPECIAL_USE`, `FileProvider`; restringir *cleartext* en `network_security_config.xml`.
- Crear `NoriInferenceEngine.kt`, `LiteRtLmEngine.kt` (con `cacheDir/litert/<modelId>/` y cierre único), `LlamaCppEngine.kt`, `ModelPoolManager.kt` (3 estrategias + `SwapCooldown` + `StateFlow`) y `NoriIntentRouter.kt`.
- Refactorizar `kofu_engine.hpp/.cpp` y `kofu_jni.cpp` a *slots* por `slotId`, soporte LoRA (`llama_adapter_lora_init` / `llama_set_adapters_lora`), `onTokenBytes(ByteArray)` (UTF-8 seguro), y actualizar `proguard-rules.pro`.
- Corregir `ModelDownloadService.kt` (magic bytes `LITERTLM`/`TFL3`/`PK\x03\x04`/`GGUF`, cola dual de descarga, `Dispatchers.Main`, `onTimeout`), `model_loader.cpp` y `LlamaRepository.kt` (`minBytes`, `sha256`, `role`, `isLoraAdapter`, autodetección `.litertlm`/`.task`/`.gguf`).
- Actualizar `.github/workflows/release.yml` para `experimento-nori`.

### Fase 3 — Anti-LMK, `ThermalGovernor` y C++ Sostenido
- Crear `NoriInferenceService.kt`, `NoriCheckpointStore.kt` (reutilizando `AtomicFile`), `ThermalGovernor.kt`, `MemoryGuard.kt`, `ExitReasonTracker.kt`.
- Corregir `MainActivity.kt` (quitar `FLAG_KEEP_SCREEN_ON` global, arreglar `onTrimMemory`, banner de recuperación tras `REASON_LOW_MEMORY`).
- En `kofu_engine.cpp`: 3 clústeres de CPU, 2 *threadpools* + `ggml_threadpool_pause`, KV cache `Q8_0`, `swa_full` configurable, `keep_prefix` exacto, `min_safe_ram` actualizado, métricas separadas (`swap_ms`, `ttft_ms`, `prefill_tps`, `decode_tps`, `kv_reused`, `rss_anon_mb`, `rss_file_mb`) y *sampler* GBNF opcional.

### Fase 4 — RAG (`KBIN` + Adjuntos), Modo Mudo, OOXML/PDF y Snapshot
- Copiar `kofu_rag_wiki_alpaca.kbin` (445 KB), `style_guides.kbin` (6.6 KB), `templates_catalog.kbin` (3.5 KB) y `Plantillas APA 7.zip` (191 KB) desde `Proyecto_Kofu` a `assets/`.
- Crear `KbinReader.kt` (KBIN v1 + `CRC32`), `NoriFileIngest.kt` (anti-ZIP-bomb + fusión RRF), y actualizar `KofuRagDatabase.kt` (caché SQLite por `crc32` + `executeReadOnlySql()` + `citation`).
- Crear `MudaProtocol.kt`, `NoriDocumentOrchestrator.kt` (bucle multi-turno + 14–16 secciones `max_tokens = 1024` + `applyTargetPatch`), sanitización `<tool_call>`/`<tool_response>` en `PromptFormatter.cpp`.
- Crear `NoriDocumentSnapshot.kt`, `NoriOoxmlWriter.kt` (`.docx` APA 7 + `.dotx -> .docx`, `.xlsx` con fórmulas, `.pptx` 16:9), `NoriPdfExporter.kt` (nativo Android, 0 dependencias) y `TemplateCenterRepository.kt`.

### Fase 5 — UI de Estudio Móvil (4 Pestañas + Mini-Editor)
- Desacoplar `ChatScreen.kt` de `rememberCoroutineScope()`, aplicar *coalescing* de tokens (`50–80 ms`), añadir chips de formato, adjuntos, píldora de slot activo y tarjetas de documento.
- Crear `DocumentsScreen.kt`, `TemplatesScreen.kt`, `ModelsHubScreen.kt` (2 slots + *hot-swap* benchmark) y `NoriEditorScreen.kt` (edición + parche puntual `targetId` + Undo + exportar).
- Ampliar `DebugHud.kt` con `SLOT`, `SWAP ms`, `DEC/PRE t/s`, `TTFT`, `KV`, `HEADROOM/°C`, `AnonRSS/Avail`, `Sec X/Y`.

### Fase 6 — Notebook Colab y Catálogo de Modelos
- Crear `Modelo_Nori/Gemma_Nori_Muda_A100.ipynb` (Variante A `it_lora_hotswap` y Variante B `base_full_sft`), validar sintaxis offline y registrar los modelos publicados en `LlamaRepository.kt` (`AVAILABLE_MODELS`) con `minBytes` y `sha256` reales.

---

## 9. Plan de Verificación y KPIs de Aceptación

### 9.1 Pruebas Automatizadas (JVM / CI)
```bash
cd /home/kineyo/Documents/Experimento_Nori/Kofu_Assistant
./gradlew testNode5nmDebugUnitTest testNode7nmDebugUnitTest --no-daemon --stacktrace
./gradlew assembleNode7nmRelease assembleNode5nmRelease assembleFrontierSub5nmRelease assembleNode5nmDebug --no-daemon --stacktrace
```
Suites a mantener/añadir: `KofuLogicTest`, `KofuRagAnd500StressTest`, `KbinReaderTest`, `MudaProtocolTest`, `ReadOnlySqlTest`, `NoriIntentRouterTest`, `ModelPoolManagerTest` (serialización, `SwapCooldown`, fallback 1 modelo, no-concurrencia GPU), `ThermalGovernorTest` (histéresis), `NoriCheckpointStoreTest`, `NoriOoxmlWriterTest` (ZIP/XML válido + `.dotx -> .docx` + anti-ZIP-bomb), `ModelHeaderValidatorTest` (`LITERTLM`/`TFL3`/`PK\x03\x04`/`GGUF`). Verificar alineación 16 KB con `zipalign -c -P 16 4`.

### 9.2 Verificación en Dispositivo Snapdragon/Adreno (`adb`)
```bash
adb install -r Kofu_Assistant/app/build/outputs/apk/node5nm/release/app-node5nm-release.apk
adb shell dumpsys meminfo com.kofu.nori
adb shell dumpsys thermalservice
adb shell dumpsys activity exit-info com.kofu.nori
adb logcat -s ModelPool KofuEngine LiteRtEngine ThermalGovernor NoriService KofuConsole
```

### KPIs de Aceptación
- **Hot-swap fiable:** 10 ciclos seguidos `CHAT -> DOC -> CHAT` sin crashes OpenCL ni aumento acumulado de `RssAnon` (< 5% de deriva); `swap_ms` dentro de objetivo (`< 50 ms` LoRA GGUF, `<= 4 s` LiteRT-LM cálido).
- **Resiliencia UI/LMK:** **0** cancelaciones al rotar pantalla o ir a Home (`UI_HIDDEN`); tras `adb shell am kill com.kofu.nori`, la app reanuda desde la última sección guardada.
- **Estabilidad térmica (15–17 págs):** `decode tok/s` en el minuto 3 >= **80%** de `WARM_SUSTAINED` (CV < 20%).
- **Estudio documental:** **0** crashes `NewStringUTF`, **100%** JSON válido (0 truncamientos), `applyTargetPatch` modifica solo `targetId`, y `.docx`/`.xlsx`/`.pptx`/`.pdf` abren sin errores de reparación en Word, LibreOffice y Google Docs.

---

## 10. Riesgos y Mitigaciones

| Riesgo | Mitigación |
|---|---|
| `Gemma IT + LoRA` (Variante A) retiene trazas conversacionales frente a `Gemma PT` Full SFT | Validar con las 7 pruebas en Colab; si falla `1/7` (saludo -> `<tool_call>`), usar Variante B (`base_full_sft`) con `SEQUENTIAL_SWAP`. |
| Conflicto de versiones Kotlin `2.3.x` / AGP / `litertlm-android` | Fijar versión exacta verificada en Google Maven; mantener `LlamaCppEngine` desacoplado tras `NoriInferenceEngine`. |
| `litert-torch-nightly` cambia flags de `export_hf` o receta INT4 | Aislar en `/opt/litert-env`, verificar `--help` y mantener exportación GGUF (`Q4_K_M` / LoRA) garantizada. |
| Pico de RAM durante `SEQUENTIAL_SWAP` si el driver Adreno libera buffers con retraso | Cerrar `Conversation` + `Engine`, esperar brevemente/verificar `MemAvailable` en `ModelPoolManager` antes de llamar `initialize()` del nuevo slot. |

---

## 11. Decisiones para Confirmar Antes de Escribir Código

1. **Par de modelos inicial y estrategia de entrenamiento:**
   - **(A — Recomendado para 4–8 GB RAM):** `google/gemma-3-1b-it` (Chat) + LoRA Nori-Muda sobre el mismo `gemma-3-1b-it` (exporta `.litertlm` fusionado para `SEQUENTIAL_SWAP` en Adreno **y** `nori-muda-lora.gguf` para `< 50 ms` en `llama.cpp`).
   - **(B — Máximo silencio / 8+ GB RAM):** `google/gemma-3-1b-it` (o `gemma-4-E2B-it`) para Chat + `google/gemma-3-1b-pt` (o `gemma-3-4b-pt`) Full SFT para Documentos vía `SEQUENTIAL_SWAP`.
2. **Ingesta de PDFs adjuntos del usuario:** ¿Dejamos `.txt/.md/.csv/.docx/.pptx/.xlsx` en la primera entrega (0 dependencias) y `.pdf` de entrada con `pdfbox-android` (~1.5 MB) como opción posterior, o lo incluimos desde el inicio? *(La **exportación** a `.pdf` sí va desde el inicio con 0 dependencias).*
3. **Dataset de entrenamiento:** ¿Reutilizamos los 3,000 ejemplos de `Modelo_Kofu_Qwen35_Muda/datasets` en Drive + ~400 ejemplos nuevos de `docx_section_chunk` y `docx_target_patch`?

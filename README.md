# Experimento Nori 🌸

<p align="center">
  <img src="assets/images/banner.jpeg" alt="Experimento Nori Banner" width="90%" style="border-radius: 14px; box-shadow: 0 10px 30px rgba(0,0,0,0.15);">
</p>

<p align="center">
  <a href="https://huggingface.co/shebxyd/Nori-Gemma3-1B-Muda-RAG"><img src="https://img.shields.io/badge/🤗%20Hugging%20Face-shebxyd%2FNori--Gemma3--1B--Muda--RAG-yellow?style=for-the-badge" alt="Hugging Face Model"></a>
  <img src="https://img.shields.io/badge/Version-v3.0.0%20%5BNori%5D-brightgreen?style=for-the-badge" alt="Version 3.0.0">
  <img src="https://img.shields.io/badge/Backend-LiteRT--LM%20%7C%20C%2B%2B20%20NDK%20r26-00599C?style=for-the-badge&logo=cplusplus&logoColor=white" alt="LiteRT-LM and C++20 NDK">
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose">
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(7nm%205.0%2B)-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android">
  <img src="https://img.shields.io/badge/Office-DOCX%20APA7%20%7C%20XLSX%20%7C%20PPTX%20%7C%20PDF-FF6F00?style=for-the-badge" alt="Office Studio">
  <img src="https://img.shields.io/badge/Privacy-100%25%20On--Device-10B981?style=for-the-badge&logo=shield&logoColor=white" alt="Privacy">
  <img src="https://img.shields.io/badge/Architecture-ARM64--v8a-0091BD?style=for-the-badge&logo=arm&logoColor=white" alt="ARM64">
  <img src="https://img.shields.io/badge/License-MIT-00f5d4?style=for-the-badge&logoColor=black" alt="MIT License">
</p>

---

## ⚡ ¿Qué es Experimento Nori?

**Experimento Nori** (`com.kofu.nori`) es un **Estudio Móvil de Documentos y Asistente IA 100% offline para Android**. Está diseñado para ejecutarse de forma completamente autónoma dentro de tu dispositivo —sin servidores en la nube, sin cuentas y sin enviar archivos o conversaciones a internet— combinando conversación fluida con generación nativa de documentos profesionales (`.docx` APA 7 / plantillas `.dotx`, `.xlsx` con fórmulas, `.pptx` 16:9, `.pdf` nativo y `.json`).

---

## 🧠 Arquitectura Dual con *Hot-Swap* (`CHAT ↔ DOCUMENT`)

Experimento Nori coordina dos roles especializados a través de `ModelPoolManager` y el enrutador de intención `NoriIntentRouter`:

1. **Slot 1 — Chat (`ModelRole.CHAT`, Gemma 3 1B-IT):** Conversación fluida, lluvia de ideas, aclaración de requisitos y revisión de documentos.
2. **Slot 2 — Documentos (`ModelRole.DOCUMENT`, [`shebxyd/gemma-3-270m-muda-rag`](https://huggingface.co/shebxyd/gemma-3-270m-muda-rag)):** Modelo compacto (~170 MB Q4_K_M) entrenado como motor RAG mudo con formato `<ctx>...</ctx>\n<q>...</q>\n<ans>` — cero muletillas conversacionales, extracción directa, abstención estricta `NO_DATA` y salida JSON (con soporte opcional para modelos 1B Nori-Muda en [`shebxyd/Nori-Gemma3-1B-Muda-RAG`](https://huggingface.co/shebxyd/Nori-Gemma3-1B-Muda-RAG)).

### Motores y Estrategias de *Hot-Swap*
* **`LiteRT-LM` GPU (`Backend.GPU` Adreno):** Prioridad #1 en dispositivos `node5nm` y `frontierSub5nm`, con un único `Engine` GPU activo en el proceso y cachés aislados por modelo (`cacheDir/litert/<modelId>/`).
* **`llama.cpp` JNI (`libkofu_engine.so`):** Motor nativo C++20 multi-slot (`slotId`), soporte de adaptadores **LoRA Hot-Swap (`< 50 ms`)** sobre `Gemma 3 1B-IT`, mapeo *zero-copy* `mmap`, KV cache `Q8_0`, gramática GBNF opcional y *streaming* UTF-8 seguro vía `jbyteArray`.
* **Anti-LMK y Control Térmico:** `NoriInferenceService` (`ForegroundService` `specialUse` con `PARTIAL_WAKE_LOCK`), `NoriCheckpointStore` (`AtomicFile` para reanudación exacta por sección), `ExitReasonTracker`, `MemoryGuard` y `ThermalGovernor` predictivo (`getThermalHeadroom` + separación de clústeres CPU *Prime / Performance / Little*).

---

## 📄 Estudio Documental, RAG y Plantillas Offline

* **4 Pestañas + Mini-Editor (`NoriEditorScreen`):** `Chat`, `Documentos`, `Plantillas` y `Modelos`, más edición táctil por bloque/diapositiva/hoja con `Undo/Redo` y parche puntual con IA (`applyTargetPatch`).
* **RAG Híbrido Offline:** Lectura binaria `KBIN v1` (`nori_pure_knowledge_rag.kbin` compilado desde [`shebxyd/pure-knowledge-distilled`](https://huggingface.co/datasets/shebxyd/pure-knowledge-distilled) — 2,828 documentos de conocimiento puro sin plantillas de chat + `style_guides.kbin`, `templates_catalog.kbin`), SQLite FTS4 cacheado por `CRC32`, consultas SQL de solo lectura (`executeReadOnlySql`) e ingesta local de fuentes (`.txt`, `.md`, `.csv`, `.docx`, `.pptx`, `.xlsx`) fusionadas mediante RRF (*Reciprocal Rank Fusion*).
* **Escritura OOXML & PDF 100% Nativa:** `NoriOoxmlWriter` (Kotlin puro sobre `ZipOutputStream`, con conversión `.dotx -> .docx` y validación anti-ZIP-bomb) y `NoriPdfExporter` (`PdfDocument` / `PrintDocumentAdapter` sin dependencias externas).
* **Centro de Plantillas:** Incluye `Plantillas APA 7.zip` empaquetado offline + importación de `.dotx` / `.potx` propios.

---

## 📱 Compilación Universal ARM64 (GitHub Actions CI/CD)

**Experimento Nori** (`com.kofu.nori`, coexistencia *side-by-side* con Kofu Mobile) compila una **edición universal ARM64 (`arm64-v8a`, Android 8.0–16+)** optimizada para Adreno GPU + CPU ARM64 (`LiteRT-LM 0.19.1` + `llama.cpp` C++20 con alineación de página de `16 KB` para Android 15+) mediante `.github/workflows/nori-release.yml` y `.github/workflows/ci.yml`.

---

## 🛠️ Compilación y Desarrollo

### Requisitos Previos
* **Android Studio** o CLI con **Android SDK API 35** (`build-tools;35.0.0`)
* **Android NDK:** `26.1.10909125`
* **CMake:** `3.22.1`
* **JDK:** Java 17

### Pasos de Compilación
```bash
git clone -b experimento-nori https://github.com/Kineyo/Kofu_Mobile.git Experimento_Nori
cd Experimento_Nori/Kofu_Assistant

# Tests unitarios JVM (5nm LiteRT + 7nm Stub)
./gradlew testNode5nmDebugUnitTest testNode7nmDebugUnitTest --no-daemon

# Compilar APK Universal ARM64 Release
./gradlew assembleNode5nmRelease --no-daemon
```

El APK universal (`nori-v3.0.0-universal-arm64-v8a-release.apk`) y `SHA256SUMS.txt` se generan automáticamente en GitHub Actions al etiquetar con `nori-*` (ej. `nori-v3.0.0`).

---

## 📄 Licencia

Este proyecto está distribuido bajo la licencia **MIT**. Consulta el archivo [`LICENSE`](LICENSE) para más detalles.
Los pesos de los modelos Gemma se rigen por los [Términos de Uso de Google Gemma](https://ai.google.dev/gemma/terms).

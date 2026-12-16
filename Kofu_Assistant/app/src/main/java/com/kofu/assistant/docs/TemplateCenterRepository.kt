package com.kofu.assistant.docs

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.kofu.assistant.data.rag.KbinReader
import com.kofu.assistant.data.rag.NoriZipGuard
import com.kofu.assistant.data.rag.UnsafeArchiveException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class StyleSectionSpec(
    val title: String,
    val objective: String,
    val includeTable: Boolean = false
)

data class StyleGuide(
    val id: String,
    val label: String,
    val format: String,
    val tone: String,
    val requiredSections: List<StyleSectionSpec>,
    val rules: List<String>,
    val forbiddenPhrases: List<String>,
    val tableGuidance: String
)

data class TemplateItem(
    val type: String, // "word" | "powerpoint"
    val filename: String,
    val title: String,
    val zipEntry: String,
    val sizeKb: Double,
    val localPath: String? = null,
    val isInstalled: Boolean = false,
    val isCustom: Boolean = false
)

data class TemplatePackage(
    val filename: String,
    val title: String,
    val description: String,
    val icon: String,
    val colorHex: String,
    val sizeKb: Double,
    val templateCount: Int,
    val items: List<TemplateItem>,
    val isBundled: Boolean = false,
    val isInstalled: Boolean = false
)

/**
 * Centro de Plantillas y Guías Editoriales 100% offline-first.
 *
 * - Lee `assets/templates/templates_catalog.kbin` y `assets/rag/style_guides.kbin` vía [KbinReader].
 * - Desempaqueta automáticamente el paquete incluido `assets/templates/Plantillas APA 7.zip`
 *   aplicando límites anti-ZIP-bomb ([NoriZipGuard]).
 * - Permite descargar paquetes adicionales bajo demanda e importar plantillas propias `.dotx` / `.potx`.
 */
class TemplateCenterRepository(
    private val context: Context?,
    private val templatesRootDir: File,
    private val packageBaseUrl: String = DEFAULT_PACKAGE_BASE_URL
) {
    constructor(context: Context) : this(
        context = context.applicationContext,
        templatesRootDir = File(context.applicationContext.filesDir, "nori_templates")
    )

    private val lock = Any()
    private var cachedStyleGuides: List<StyleGuide>? = null
    private var cachedCatalog: List<TemplatePackage>? = null

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    companion object {
        private const val TAG = "TemplateCenter"
        const val CATALOG_ASSET_PATH = "templates/templates_catalog.kbin"
        const val STYLE_GUIDES_ASSET_PATH = "rag/style_guides.kbin"
        const val BUNDLED_APA7_ZIP_ASSET = "templates/Plantillas APA 7.zip"
        const val BUNDLED_APA7_FILENAME = "Plantillas APA 7.zip"
        const val DEFAULT_PACKAGE_BASE_URL =
            "https://raw.githubusercontent.com/Kineyo/Proyecto_Kofu/main/templates/packages/"

        /**
         * Parsea un `style_guides.kbin` desde bytes (útil también en pruebas JVM sin Android Context).
         */
        fun parseStyleGuidesKbin(bytes: ByteArray): List<StyleGuide> {
            val (_, jsonStr) = KbinReader.decodeJsonString(bytes)
            return parseStyleGuidesJson(jsonStr)
        }

        fun parseStyleGuidesJson(jsonStr: String): List<StyleGuide> {
            val arr = JSONArray(jsonStr)
            val result = ArrayList<StyleGuide>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val secArr = obj.optJSONArray("required_sections")
                val sections = mutableListOf<StyleSectionSpec>()
                if (secArr != null) {
                    for (j in 0 until secArr.length()) {
                        val s = secArr.optJSONObject(j) ?: continue
                        sections.add(
                            StyleSectionSpec(
                                title = s.optString("title", ""),
                                objective = s.optString("objective", ""),
                                includeTable = s.optBoolean("include_table", false)
                            )
                        )
                    }
                }
                result.add(
                    StyleGuide(
                        id = obj.optString("id", "generic_word"),
                        label = obj.optString("label", "Genérico"),
                        format = obj.optString("format", "docx"),
                        tone = obj.optString("tone", ""),
                        requiredSections = sections,
                        rules = jsonStrings(obj.optJSONArray("rules")),
                        forbiddenPhrases = jsonStrings(obj.optJSONArray("forbidden_phrases")),
                        tableGuidance = obj.optString("table_guidance", "")
                    )
                )
            }
            return result
        }

        /**
         * Parsea un `templates_catalog.kbin` desde bytes (útil también en pruebas JVM).
         */
        fun parseTemplatesCatalogKbin(bytes: ByteArray): List<TemplatePackage> {
            val (_, jsonStr) = KbinReader.decodeJsonString(bytes)
            return parseTemplatesCatalogJson(jsonStr)
        }

        fun parseTemplatesCatalogJson(jsonStr: String): List<TemplatePackage> {
            val arr = JSONArray(jsonStr)
            val result = ArrayList<TemplatePackage>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val filename = obj.optString("filename", "")
                val itemsArr = obj.optJSONArray("items")
                val items = mutableListOf<TemplateItem>()
                if (itemsArr != null) {
                    for (j in 0 until itemsArr.length()) {
                        val it = itemsArr.optJSONObject(j) ?: continue
                        items.add(
                            TemplateItem(
                                type = it.optString("type", "word"),
                                filename = it.optString("filename", ""),
                                title = it.optString("title", ""),
                                zipEntry = it.optString("zip_entry", ""),
                                sizeKb = it.optDouble("size_kb", 0.0)
                            )
                        )
                    }
                }
                result.add(
                    TemplatePackage(
                        filename = filename,
                        title = obj.optString("title", filename),
                        description = obj.optString("description", ""),
                        icon = obj.optString("icon", "📄"),
                        colorHex = obj.optString("color", "#1A365D"),
                        sizeKb = obj.optDouble("size_kb", 0.0),
                        templateCount = obj.optInt("template_count", items.size),
                        items = items,
                        isBundled = filename.equals(BUNDLED_APA7_FILENAME, ignoreCase = true)
                    )
                )
            }
            return result
        }

        private fun jsonStrings(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) out.add(s)
            }
            return out
        }
    }

    /**
     * Garantiza que las plantillas APA 7 incluidas en `assets/templates/Plantillas APA 7.zip`
     * estén desempaquetadas localmente con validación anti-ZIP-bomb.
     */
    fun ensureBundledApa7Installed(): List<File> = synchronized(lock) {
        val pkgDir = packageInstallDir(BUNDLED_APA7_FILENAME)
        val existing = listInstalledTemplateFiles(pkgDir)
        if (existing.isNotEmpty()) return existing

        val ctx = context ?: return emptyList()
        return try {
            ctx.assets.open(BUNDLED_APA7_ZIP_ASSET).use { stream ->
                NoriZipGuard.unpackZipToDirectory(
                    inputStream = stream,
                    destDir = pkgDir,
                    entryFilter = { name ->
                        val low = name.lowercase(Locale.US)
                        low.endsWith(".dotx") || low.endsWith(".potx") || low.endsWith(".docx") || low.endsWith(".pptx")
                    }
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo desempaquetar Plantillas APA 7.zip: ${e.message}")
            emptyList()
        }
    }

    /**
     * Carga todas las guías editoriales desde `style_guides.kbin`.
     */
    fun loadStyleGuides(): List<StyleGuide> = synchronized(lock) {
        cachedStyleGuides?.let { return it }
        val loaded = runCatching {
            val ctx = context ?: return@runCatching emptyList()
            ctx.assets.open(STYLE_GUIDES_ASSET_PATH).use { stream ->
                parseStyleGuidesKbin(stream.readBytes())
            }
        }.onFailure {
            Log.w(TAG, "Fallback a guía APA 7 mínima por error leyendo style_guides.kbin: ${it.message}")
        }.getOrDefault(emptyList())

        val finalList = loaded.ifEmpty { listOf(fallbackApa7Guide()) }
        cachedStyleGuides = finalList
        finalList
    }

    fun findStyleGuideById(id: String): StyleGuide? =
        loadStyleGuides().firstOrNull { it.id.equals(id, ignoreCase = true) }

    /**
     * Detecta la guía editorial óptima a partir del nombre de plantilla, tema y formato
     * (port directo de `Proyecto_Kofu/rust/kofu-core/src/style_guides.rs`).
     */
    fun detectStyleGuide(templateName: String?, topic: String, format: String): StyleGuide {
        val guides = loadStyleGuides()
        val isPptx = format.equals("pptx", ignoreCase = true) || format.equals("powerpoint", ignoreCase = true)
        val tplLow = foldLower(templateName.orEmpty())
        val topicLow = foldLower(topic)

        fun pick(id: String): StyleGuide =
            guides.firstOrNull { it.id.equals(id, ignoreCase = true) }
                ?: guides.firstOrNull { it.format.equals(if (isPptx) "pptx" else "docx", ignoreCase = true) }
                ?: guides.first()

        if (isPptx) {
            val pitchTpl = listOf("pitch", "startup", "corporativo", "ejecutiv", "negocio", "inversor", "comercial")
            val pitchTopic = listOf("pitch", "startup", "inversor", "plan de negocio", "junta directiva", "estrategia", "ventas")
            return if (pitchTpl.any { tplLow.contains(it) } || pitchTopic.any { topicLow.contains(it) }) {
                pick("pitch_deck")
            } else {
                pick("generic_pptx")
            }
        }

        if (tplLow.isNotEmpty()) {
            return when {
                tplLow.startsWith("apa7") || listOf("apa7", "apa_", "academico", "tesis", "monografia").any { tplLow.contains(it) } -> pick("apa7")
                tplLow.startsWith("tech_") || listOf("tecnic", "arquitectura", "software", "ingenieria", "devops").any { tplLow.contains(it) } -> pick("technical_arch")
                tplLow.startsWith("corporativo_") || listOf("corporativo", "corporate", "ejecutiv", "finanzas").any { tplLow.contains(it) } -> pick("corporate")
                tplLow.startsWith("legal_") || listOf("legal", "juridic", "contrato", "compliance").any { tplLow.contains(it) } -> pick("legal")
                tplLow.startsWith("marketing_") || listOf("marketing", "campana", "seo", "branding").any { tplLow.contains(it) } -> pick("marketing")
                tplLow.startsWith("edu_") || listOf("educa", "pedagog", "docente", "syllabus").any { tplLow.contains(it) } -> pick("education")
                tplLow.startsWith("institucional_") || listOf("institucional", "gobierno", "publico").any { tplLow.contains(it) } -> pick("institutional")
                tplLow.startsWith("creativo_") || listOf("creativo", "editorial", "literario", "narrativ").any { tplLow.contains(it) } -> pick("creative")
                tplLow.startsWith("hr_") || listOf("rrhh", "recursos_humanos", "talento", "onboarding").any { tplLow.contains(it) } -> pick("hr")
                else -> pick("generic_word")
            }
        }

        return when {
            listOf("apa", "tesis", "ensayo academico", "articulo cientifico", "monografia", "marco teorico", "investigacion").any { topicLow.contains(it) } -> pick("apa7")
            listOf("arquitectura", "microservicio", "software", "devops", "kubernetes", "base de datos", "ciberseguridad", "inteligencia artificial", "machine learning").any { topicLow.contains(it) } -> pick("technical_arch")
            listOf("contrato", "clausula", "legal", "juridic", "compliance", "reglamento", "gdpr").any { topicLow.contains(it) } -> pick("legal")
            listOf("marketing", "seo", "campana", "branding", "redes sociales", "publicidad").any { topicLow.contains(it) } -> pick("marketing")
            listOf("pedagog", "curriculo", "plan de clase", "didactica", "docente", "syllabus").any { topicLow.contains(it) } -> pick("education")
            listOf("institucional", "gobierno", "politica publica", "sector publico").any { topicLow.contains(it) } -> pick("institutional")
            listOf("creativo", "cuento", "novela", "guion", "cronica", "narrativa").any { topicLow.contains(it) } -> pick("creative")
            listOf("recursos humanos", "rrhh", "reclutamiento", "talento", "onboarding").any { topicLow.contains(it) } -> pick("hr")
            listOf("plan de negocio", "corporativo", "ejecutivo", "finanzas", "foda", "kpi", "roi", "auditoria").any { topicLow.contains(it) } -> pick("corporate")
            else -> pick("apa7")
        }
    }

    /**
     * Lista todos los paquetes del catálogo `templates_catalog.kbin` enriquecidos con su estado local instalado.
     */
    fun listPackages(): List<TemplatePackage> {
        ensureBundledApa7Installed()
        val baseCatalog = synchronized(lock) {
            cachedCatalog ?: run {
                val loaded = runCatching {
                    val ctx = context ?: return@runCatching emptyList()
                    ctx.assets.open(CATALOG_ASSET_PATH).use { stream ->
                        parseTemplatesCatalogKbin(stream.readBytes())
                    }
                }.onFailure {
                    Log.w(TAG, "Error leyendo templates_catalog.kbin: ${it.message}")
                }.getOrDefault(emptyList())
                cachedCatalog = loaded
                loaded
            }
        }

        return baseCatalog.map { pkg ->
            val pkgDir = packageInstallDir(pkg.filename)
            val resolvedItems = pkg.items.map { item ->
                val expectedFile = File(pkgDir, item.zipEntry)
                val altFile = File(pkgDir, item.filename)
                val found = when {
                    expectedFile.isFile -> expectedFile
                    altFile.isFile -> altFile
                    else -> null
                }
                item.copy(
                    localPath = found?.absolutePath,
                    isInstalled = found != null
                )
            }
            val anyInstalled = resolvedItems.any { it.isInstalled }
            pkg.copy(items = resolvedItems, isInstalled = anyInstalled)
        }
    }

    /**
     * Lista todas las plantillas listas para usar (paquetes instalados + plantillas personalizadas importadas).
     */
    fun listInstalledTemplates(formatFilter: NoriDocFormat? = null): List<TemplateItem> {
        val fromPackages = listPackages().flatMap { it.items }.filter { it.isInstalled }
        val custom = listCustomTemplates()
        val all = fromPackages + custom
        return when (formatFilter) {
            NoriDocFormat.DOCX -> all.filter { it.type == "word" }
            NoriDocFormat.PPTX -> all.filter { it.type == "powerpoint" }
            NoriDocFormat.XLSX -> emptyList()
            null -> all
        }
    }

    /**
     * Lista las plantillas `.dotx` y `.potx` importadas manualmente por el usuario.
     */
    fun listCustomTemplates(): List<TemplateItem> {
        val customDir = File(templatesRootDir, "custom")
        if (!customDir.isDirectory) return emptyList()
        return customDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".dotx", true) || f.name.endsWith(".potx", true))
        }?.sortedBy { it.name }?.map { f ->
            val isWord = f.name.endsWith(".dotx", true)
            TemplateItem(
                type = if (isWord) "word" else "powerpoint",
                filename = f.name,
                title = f.nameWithoutExtension.replace('_', ' '),
                zipEntry = f.name,
                sizeKb = f.length() / 1024.0,
                localPath = f.absolutePath,
                isInstalled = true,
                isCustom = true
            )
        } ?: emptyList()
    }

    /**
     * Descarga e instala en streaming un paquete adicional del catálogo aplicando protección anti-ZIP-bomb.
     */
    suspend fun downloadAndInstallPackage(
        pkg: TemplatePackage,
        customUrl: String? = null
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        runCatching {
            val encodedName = URLEncoder.encode(pkg.filename, "UTF-8").replace("+", "%20")
            val url = customUrl ?: "$packageBaseUrl$encodedName"
            val request = Request.Builder().url(url).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error("HTTP ${response.code} descargando paquete '${pkg.title}'")
                }
                val body = response.body ?: error("Respuesta vacía al descargar '${pkg.title}'")
                val pkgDir = packageInstallDir(pkg.filename)
                NoriZipGuard.unpackZipToDirectory(
                    inputStream = body.byteStream(),
                    destDir = pkgDir,
                    entryFilter = { name ->
                        val low = name.lowercase(Locale.US)
                        low.endsWith(".dotx") || low.endsWith(".potx") || low.endsWith(".docx") || low.endsWith(".pptx")
                    }
                )
            }
        }
    }

    /**
     * Importa una plantilla `.dotx` o `.potx` del usuario (desde bytes), validando magic ZIP,
     * estructura OOXML requerida y límites anti-ZIP-bomb.
     */
    fun importUserTemplate(filename: String, bytes: ByteArray): Result<TemplateItem> = runCatching {
        val safeName = NoriZipGuard.sanitizeSingleFilename(filename)
        val ext = safeName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext != "dotx" && ext != "potx") {
            throw IllegalArgumentException("Solo se admiten plantillas .dotx o .potx (recibido '.$ext')")
        }
        val requiredEntry = if (ext == "dotx") "word/document.xml" else "ppt/presentation.xml"
        NoriZipGuard.validateAndReadEntries(bytes = bytes, requiredEntry = requiredEntry)

        val customDir = File(templatesRootDir, "custom").apply { mkdirs() }
        val destFile = File(customDir, safeName)
        destFile.writeBytes(bytes)

        TemplateItem(
            type = if (ext == "dotx") "word" else "powerpoint",
            filename = safeName,
            title = destFile.nameWithoutExtension.replace('_', ' '),
            zipEntry = safeName,
            sizeKb = bytes.size / 1024.0,
            localPath = destFile.absolutePath,
            isInstalled = true,
            isCustom = true
        )
    }

    /**
     * Importa una plantilla `.dotx` o `.potx` seleccionada por SAF (`Uri`).
     */
    fun importUserTemplate(uri: Uri, displayName: String? = null): Result<TemplateItem> = runCatching {
        val ctx = context ?: error("Context requerido para importar desde Uri")
        val resolvedName = displayName?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(ctx, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "plantilla.dotx"
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { stream ->
            readBounded(stream, NoriZipGuard.MAX_ZIP_UNCOMPRESSED_BYTES)
        } ?: error("No se pudo leer el archivo seleccionado")
        importUserTemplate(resolvedName, bytes).getOrThrow()
    }

    private fun packageInstallDir(pkgFilename: String): File {
        val slug = pkgFilename
            .removeSuffix(".zip")
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifEmpty { "pkg" }
        return File(templatesRootDir, "packages/$slug")
    }

    private fun listInstalledTemplateFiles(dir: File): List<File> {
        if (!dir.exists()) return emptyList()
        return dir.walkTopDown().filter { f ->
            f.isFile && (f.name.endsWith(".dotx", true) || f.name.endsWith(".potx", true))
        }.toList()
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String? {
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun readBounded(stream: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw UnsafeArchiveException("La plantilla supera el límite de 50 MB")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun foldLower(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val mapped = KbinReader.foldLatinChar(ch) ?: continue
            sb.append(mapped)
        }
        return sb.toString().trim()
    }

    private fun fallbackApa7Guide(): StyleGuide = StyleGuide(
        id = "apa7",
        label = "Académico APA 7ma Edición",
        format = "docx",
        tone = "Académico riguroso, objetivo, en tercera persona y basado en evidencia verificable.",
        requiredSections = listOf(
            StyleSectionSpec("Introducción y Planteamiento", "Contextualizar el tema y objetivo central.", false),
            StyleSectionSpec("Marco Teórico y Estado del Arte", "Exponer fundamentos y antecedentes empíricos.", false),
            StyleSectionSpec("Metodología", "Detallar enfoque y criterios de validez.", true),
            StyleSectionSpec("Análisis y Resultados", "Desarrollar hallazgos con datos verificados.", true),
            StyleSectionSpec("Discusión", "Interpretar resultados y limitaciones.", false),
            StyleSectionSpec("Conclusiones", "Sintetizar aportes clave.", false)
        ),
        rules = listOf(
            "Redacción formal en tercera persona sin muletillas de asistente.",
            "No inventar autores, años, DOI ni cifras ausentes en la evidencia RAG."
        ),
        forbiddenPhrases = listOf("Claro, aquí tienes", "Como modelo de IA"),
        tableGuidance = "Tablas numeradas estilo APA 7 con título en cursiva y nota al pie."
    )
}

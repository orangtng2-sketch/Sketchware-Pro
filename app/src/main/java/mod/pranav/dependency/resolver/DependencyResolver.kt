package mod.pranav.dependency.resolver

import android.os.Environment
import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import mod.hey.studios.build.BuildSettings
import mod.hey.studios.util.Helper
import mod.jbk.build.BuiltInLibraries
import org.cosmic.ide.dependency.resolver.api.Artifact
import org.cosmic.ide.dependency.resolver.api.EventReciever
import org.cosmic.ide.dependency.resolver.api.Repository
import org.cosmic.ide.dependency.resolver.eventReciever
import org.cosmic.ide.dependency.resolver.initHost
import org.cosmic.ide.dependency.resolver.okHttpClient
import org.cosmic.ide.dependency.resolver.repositories
import pro.sketchware.utility.FileUtil
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.regex.Pattern
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

class DependencyResolver(
    private val groupId: String,
    private val artifactId: String,
    private val version: String,
    private val skipDependencies: Boolean,
    private val buildSettings: BuildSettings,
    /** The consuming project's minSdkVersion; drives D8 desugaring of library bytecode. */
    private val minApiLevel: Int = 21
) {
    companion object {
        private const val GOOGLE_MAVEN_URL = "https://dl.google.com/dl/android/maven2"

        private val DEFAULT_REPOS = """
          |[
          |    {"url": "$GOOGLE_MAVEN_URL", "name": "Google Maven"},
          |    {"url": "https://repo.hortonworks.com/content/repositories/releases", "name": "HortanWorks"},
          |    {"url": "https://maven.atlassian.com/content/repositories/atlassian-public", "name": "Atlassian"},
          |    {"url": "https://jcenter.bintray.com", "name": "JCenter"},
          |    {"url": "https://oss.sonatype.org/content/repositories/releases", "name": "Sonatype"},
          |    {"url": "https://repo.spring.io/plugins-release", "name": "Spring Plugins"},
          |    {"url": "https://repo.spring.io/libs-milestone", "name": "Spring Milestone"},
          |    {"url": "https://repo.maven.apache.org/maven2", "name": "Apache Maven"}
          |]
        """.trimMargin()
    }

    private val downloadPath: String =
        FileUtil.getExternalStorageDir() + "/.sketchware/libs/local_libs"

    private val repositoriesJson = Paths.get(
        Environment.getExternalStorageDirectory().absolutePath,
        ".sketchware",
        "libs",
        "repositories.json"
    )

    init {
        if (Files.notExists(repositoriesJson)) {
            Files.createDirectories(repositoriesJson.parent)
            repositoriesJson.writeText(DEFAULT_REPOS)
        }
        val configuredRepositories: ArrayList<HashMap<String, Any>> =
            Gson().fromJson(repositoriesJson.readText(), Helper.TYPE_MAP_LIST)
        if (configuredRepositories.none { it["url"] == GOOGLE_MAVEN_URL }) {
            configuredRepositories.add(
                hashMapOf("url" to GOOGLE_MAVEN_URL, "name" to "Google Maven")
            )
            repositoriesJson.writeText(Gson().toJson(configuredRepositories))
        }
        val mine = ArrayList<Repository>()
        configuredRepositories.forEach {
            val url = (it["url"] as String?)?.trimEnd('/') ?: return@forEach
            if (mine.none { r -> r.getURL() == url }) {
                mine.add(LookupRepo(it["name"] as? String ?: url, url))
            }
        }
        // Repository bawaan library (Maven Central, Jitpack, dll.) tetap dipakai sebagai cadangan.
        val others = repositories.filter { it !is LookupRepo }
        repositories.clear()
        mine.forEach { repositories.add(it) }
        others.forEach { o ->
            if (repositories.none { r -> r.getURL().trimEnd('/') == o.getURL().trimEnd('/') }) repositories.add(o)
        }
    }

    /** Hasil percobaan per repository, ditampilkan saat artifact tidak ditemukan. */
    private val attempts = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private fun httpGet(url: String): Int {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "Sketchware-Pro")
        try {
            return c.responseCode
        } finally {
            c.disconnect()
        }
    }

    /** Same as the library's getArtifact(), but without the `getPOM()!!` that crashed with a bare NPE. */
    private fun safeGetArtifact(): Artifact? {
        val artifact = initHost(Artifact(groupId, artifactId, version)) ?: return null
        val pom = artifact.getPOM() ?: throw IllegalStateException(
            "File POM ada di repository, tetapi tidak bisa dibaca: $groupId:$artifactId:$version\n\n" +
                    diagnosePom(groupId, artifactId, version)
        )
        val packaging = pom.packaging
        artifact.extension = if (packaging != null && packaging != "bundle") packaging else "jar"
        return artifact
    }

    private fun httpGetText(url: String): Pair<Int, String> {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "Sketchware-Pro")
        try {
            val code = c.responseCode
            val body = if (code in 200..299) c.inputStream.bufferedReader().use { it.readText() } else ""
            return code to body
        } finally {
            c.disconnect()
        }
    }

    /** Menjelaskan kenapa POM yang ada di repository tidak bisa dibaca oleh library (error aslinya ditelan library). */
    private fun diagnosePom(g: String, a: String, v: String): String {
        val sb = StringBuilder()
        for (repo in repositories.toList()) {
            val url = "${repo.getURL()}/${g.replace('.', '/')}/$a/$v/$a-$v.pom"
            try {
                val (code, text) = httpGetText(url)
                if (code !in 200..299) continue
                sb.append("POM: ").append(url).append("\nHTTP ").append(code).append(", ").append(text.length).append(" karakter\n")
                try {
                    okHttpClient.newCall(okhttp3.Request.Builder().url(url).build()).execute().use {
                        sb.append("OkHttp library: HTTP ").append(it.code).append("\n")
                    }
                } catch (e: Exception) {
                    sb.append("OkHttp library GAGAL: ").append(e).append("\n")
                }
                try {
                    val mapper = Class.forName("org.cosmic.ide.dependency.resolver.UtilsKt")
                        .getMethod("getXmlDeserializer").invoke(null)
                    val pomClass = Class.forName("org.cosmic.ide.dependency.resolver.api.ProjectObjectModel")
                    mapper.javaClass.getMethod("readValue", String::class.java, Class::class.java)
                        .invoke(mapper, text, pomClass)
                    sb.append("Parse XML: OK\n")
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    sb.append("Parse XML GAGAL: ").append(e.targetException).append("\n")
                } catch (e: Exception) {
                    sb.append("Diagnosa parse tidak bisa dijalankan: ").append(e).append("\n")
                }
                sb.append("\n--- awal POM ---\n").append(text.take(1800))
                return sb.toString()
            } catch (e: Exception) {
                sb.append(repo.getName()).append(": ").append(e).append("\n")
            }
        }
        return sb.toString()
    }

    /**
     * The library only checked that maven-metadata.xml exists (never the requested version) and
     * returned false on any parse error without trying the POM. Here the exact version's POM is
     * checked, and the failure reason is recorded for the error dialog.
     */
    private fun lookup(base: String, name: String, artifact: Artifact): Boolean {
        val dir = "$base/${artifact.groupId.replace('.', '/')}/${artifact.artifactId}"
        val v = artifact.version
        val url = "$dir/$v/${artifact.artifactId}-$v.pom"
        var reason = ""
        for (attempt in 1..2) {
            try {
                val code = httpGet(url)
                if (code in 200..299) return true
                reason = "HTTP $code"
                if (code < 500) break
            } catch (e: Exception) {
                reason = "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        attempts.add("- $name: $reason\n  $url")
        return false
    }

    private inner class LookupRepo(private val repoName: String, private val repoUrl: String) : Repository {
        override fun getName(): String = repoName
        override fun getURL(): String = repoUrl
        override fun checkExists(artifact: Artifact): Boolean {
            val v = artifact.version
            val concrete = v.isNotEmpty() && v != "latest" && v.none { it in "[](),+$" }
            // Versi rentang/kosong butuh maven-metadata.xml; biarkan logika library yang membacanya.
            return if (concrete) lookup(repoUrl, repoName, artifact) else super.checkExists(artifact)
        }
    }

    open class DependencyResolverCallback : EventReciever() {
        override fun artifactFound(artifact: Artifact) {}
        override fun onArtifactNotFound(artifact: Artifact) {}
        override fun onFetchingLatestVersion(artifact: Artifact) {}
        override fun onFetchedLatestVersion(artifact: Artifact, version: String) {}
        override fun onResolving(artifact: Artifact, dependency: Artifact) {}
        override fun onResolutionComplete(artifact: Artifact) {}
        override fun onSkippingResolution(artifact: Artifact) {}
        override fun onVersionNotFound(artifact: Artifact) {}
        override fun onDependenciesNotFound(artifact: Artifact) {}
        override fun onInvalidScope(artifact: Artifact, scope: String) {}
        override fun onInvalidPOM(artifact: Artifact) {}
        override fun onDownloadStart(artifact: Artifact) {}
        override fun onDownloadEnd(artifact: Artifact) {}
        override fun onDownloadError(artifact: Artifact, error: Throwable) {}
        open fun unzipping(artifact: Artifact) {}
        open fun dexing(artifact: Artifact) {}
        open fun onTaskCompleted(artifacts: List<String>) {}
        open fun dexingFailed(artifact: Artifact, e: Exception) {}
        open fun invalidPackaging(artifact: Artifact) {}
        open fun onResolutionError(error: Exception) {}
    }

    fun resolveDependency(callback: DependencyResolverCallback) = runBlocking {
        eventReciever = callback
        attempts.clear()
        if (repositories.none { it.checkExists(Artifact(groupId, artifactId, version)) }) {
            callback.onResolutionError(
                IllegalStateException(
                    "Tidak ditemukan: $groupId:$artifactId:$version\n\nHasil tiap repository:\n" +
                            attempts.joinToString("\n") +
                            "\n\nJika semuanya UnknownHostException/timeout, HP tidak bisa menjangkau repository " +
                            "(cek internet, VPN, atau DNS pribadi). HTTP 404 berarti artifact/versi itu memang tidak ada di repository tersebut."
                )
            )
            return@runBlocking
        }
        val dependency = try {
            safeGetArtifact()
        } catch (error: Exception) {
            callback.onResolutionError(
                if (error is NullPointerException) IllegalStateException(
                    "Artifact ditemukan di repository, tetapi file POM-nya tidak bisa diunduh atau dibaca: " +
                            "$groupId:$artifactId:$version\n\n" + diagnosePom(groupId, artifactId, version), error
                ) else error
            )
            return@runBlocking
        } ?: return@runBlocking

        if (dependency.extension != "jar" && dependency.extension != "aar") {
            callback.invalidPackaging(dependency)
            return@runBlocking
        }

        val libraryJars = listOf(
            BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH.toPath()
                .resolve("core-lambda-stubs.jar"), Paths.get(
                buildSettings.getValue(
                    BuildSettings.SETTING_ANDROID_JAR_PATH,
                    BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH.resolve("android.jar").absolutePath
                )
            )
        )
        val dependencyClasspath = mutableListOf<Path>()

        val classpath = buildSettings.getValue(BuildSettings.SETTING_CLASSPATH, "")

        classpath.split(":").forEach {
            if (it.isEmpty()) return@forEach
            dependencyClasspath.add(Paths.get(it))
        }

        val mainFile = File(downloadPath + "/${dirName(dependency)}/classes.${dependency.extension}")
            .apply { parentFile?.mkdirs() }
        if (!downloadVerified(dependency, mainFile, callback)) return@runBlocking

        if (dependency.extension == "aar") {
            callback.unzipping(dependency)
            unzip(
                Paths.get(
                    downloadPath,
                    "${dirName(dependency)}",
                    "classes.aar"
                )
            )
            Files.delete(
                Paths.get(
                    downloadPath,
                    "${dirName(dependency)}",
                    "classes.aar"
                )
            )
            val packageName = findPackageName(
                Paths.get(downloadPath, "${dirName(dependency)}")
                    .toAbsolutePath().toString(),
                dependency.groupId
            )
            Paths.get(downloadPath, "${dirName(dependency)}", "config")
                .writeText(packageName)
        }

        val jar = Paths.get(
            downloadPath,
            "${dirName(dependency)}",
            "classes.jar"
        )

        callback.dexing(dependency)
        try {
            compileJar(jar, dependencyClasspath, libraryJars)
            callback.onResolutionComplete(dependency)
        } catch (e: Exception) {
            callback.dexingFailed(dependency, e)
        }

        if (skipDependencies) {
            callback.onSkippingResolution(dependency)
            callback.onTaskCompleted(listOf("${dirName(dependency)}"))
            return@runBlocking
        }
        dependency.resolveDependencyTree()

        dependency.getAllDependencies().forEach { dep ->
            println("Resolving dependency: ${dep.artifactId} v${dep.version}")
            if (dep.extension != "jar" && dep.extension != "aar") {
                callback.invalidPackaging(dep)
                return@forEach
            }

            if (dep.version.isEmpty()) {
                callback.onVersionNotFound(dep)
                return@forEach
            }

            val path = Paths.get(
                downloadPath,
                "${dirName(dep)}",
                "classes.${dep.extension}"
            )

            Files.createDirectories(path.parent)

            if (!downloadVerified(dep, File(path.toString()), callback)) return@runBlocking

            if (dep.extension == "aar") {
                callback.unzipping(dep)
                unzip(path)
                Files.delete(path)
                val packageName =
                    findPackageName(path.parent.toAbsolutePath().toString(), dep.groupId)
                path.parent.resolve("config").writeText(packageName)
            }

            val jar = if (dep.extension == "jar") path else Paths.get(
                downloadPath, "${dirName(dep)}", "classes.jar"
            )
            if (Files.notExists(jar)) {
                callback.onDependenciesNotFound(dep)
                return@forEach
            }

            dependencyClasspath.add(jar)
        }

        dependency.getAllDependencies().forEach { dep ->
            val jar = Paths.get(downloadPath, "${dirName(dep)}", "classes.jar")

            callback.dexing(dep)
            try {
                compileJar(
                    jar, dependencyClasspath.toMutableList().apply { remove(jar) }, libraryJars
                )
                callback.onResolutionComplete(dep)
            } catch (e: Exception) {
                callback.dexingFailed(dep, e)
                return@forEach
            }
        }

        callback.onTaskCompleted(
            // dirName, not the bare name: downloads/compilation write into -api<min> dirs
            // since the DEX cache split; the completion callback must name the same dirs.
            dependency.getAllDependencies().map { dirName(it) })
    }

    private fun findPackageName(path: String, defaultValue: String): String {
        val manifest =
            File(path).walk().filter { it.isFile && it.name == "AndroidManifest.xml" }.firstOrNull()
        val content = manifest?.readText() ?: return defaultValue
        val p = Pattern.compile("<manifest.*package=\"(.*?)\"", Pattern.DOTALL)
        val m = p.matcher(content)
        if (m.find()) {
            return m.group(1)!!
        }

        return defaultValue
    }

    /**
     * Per-project directory name for a resolved artifact. The compiled classes.dex is
     * desugared for [minApiLevel] (the consuming project's minSdk), so the level must be
     * part of the cache path: otherwise a project with a higher minSdk overwrites the
     * DEX a lower-minSdk project still builds against (stale output = runtime crashes
     * on old devices).
     */
    private fun dirName(dep: Artifact) = "${dep.artifactId}-v${dep.version}-api$minApiLevel"

    private fun isValidArchive(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return file.inputStream().use { input ->
            val h = ByteArray(4)
            input.read(h) == 4 && h[0] == 0x50.toByte() && h[1] == 0x4B.toByte() &&
                    (h[2] == 3.toByte() || h[2] == 5.toByte())
        }
    }

    /**
     * Downloads with up to 3 attempts and validates the result. The resolver library swallows
     * download exceptions and leaves an empty file behind, which later crashed unzip/D8 and
     * left the dialog loading forever. Errors are reported once, after the last attempt.
     */
    private fun downloadVerified(dep: Artifact, file: File, callback: DependencyResolverCallback): Boolean {
        val quiet = object : DependencyResolverCallback() {
            var error: Throwable? = null
            override fun onDownloadStart(artifact: Artifact) = callback.onDownloadStart(artifact)
            override fun onDownloadEnd(artifact: Artifact) = callback.onDownloadEnd(artifact)
            override fun onDownloadError(artifact: Artifact, error: Throwable) {
                this.error = error
            }
        }
        var lastError: Throwable? = null
        try {
            for (attempt in 1..3) {
                file.delete()
                quiet.error = null
                eventReciever = quiet
                try {
                    dep.downloadTo(file)
                } catch (e: Exception) {
                    quiet.error = e
                }
                if (quiet.error == null && isValidArchive(file)) return true
                lastError = quiet.error
                    ?: java.io.IOException("File unduhan $dep kosong atau bukan arsip ${dep.extension} yang valid")
                if (attempt < 3) Thread.sleep(1000L * attempt)
            }
        } finally {
            eventReciever = callback
        }
        file.delete()
        callback.onDownloadError(dep, lastError!!)
        return false
    }

    private fun unzip(path: Path) {
        val root = path.parent.toAbsolutePath().normalize()
        val zipFile = ZipFile(path.toFile())
        zipFile.use { zip ->
            zip.entries().asSequence().forEach { entry ->
                val entryDestination = path.parent.resolve(entry.name)
                if (!entryDestination.toAbsolutePath().normalize().startsWith(root)) {
                    throw SecurityException("Entri arsip di luar folder tujuan: ${entry.name}")
                }
                if (entry.isDirectory) {
                    Files.createDirectories(entryDestination)
                } else {
                    Files.createDirectories(entryDestination.parent)
                    zip.getInputStream(entry).use { input ->
                        Files.newOutputStream(entryDestination).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
        }
    }

    private fun compileJar(jarFile: Path, jars: List<Path>, libraryJars: List<Path>) {
        Files.createDirectories(jarFile.parent)
        D8.run(
            D8Command.builder().setIntermediate(true).setMode(CompilationMode.RELEASE)
                .setMinApiLevel(minApiLevel)
                .addProgramFiles(jarFile).addLibraryFiles(libraryJars).addClasspathFiles(jars)
                .setOutput(jarFile.parent, OutputMode.DexIndexed).build()
        )
    }
}

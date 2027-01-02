//version 1.1.6
// This project uses the installed Gradle. Do not generate Wrapper files.
import org.apache.tools.ant.taskdefs.condition.Os
import java.io.File
import java.util.Properties
import java.io.FileReader
import java.io.FileWriter
import java.util.Date
import java.text.SimpleDateFormat
import java.lang.Math
import java.sql.Time
import java.util.zip.CRC32
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.io.FileInputStream
import java.time.Instant
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import groovy.json.JsonSlurper
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException
import javax.xml.parsers.DocumentBuilderFactory

import groovy.json.JsonOutput
import java.io.IOException
import java.util.Locale
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import javax.inject.Inject
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult

abstract class CrossBuildTaskTiming : BuildService<BuildServiceParameters.None>, OperationCompletionListener {
    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent) return
        val result = event.result
        val seconds = (result.endTime - result.startTime) / 1000.0
        val status = when (result) {
            is TaskFailureResult -> "FAILED"
            is TaskSkippedResult -> "SKIPPED"
            is TaskSuccessResult -> when {
                result.isFromCache -> "FROM-CACHE"
                result.isUpToDate -> "UP-TO-DATE"
                else -> "SUCCESS"
            }
            else -> "FINISHED"
        }
        println(String.format(Locale.ROOT, "[TIME] %s: %.2f s (%s)", event.descriptor.taskPath, seconds, status))
    }
}

abstract class CrossBuildTimingRegistry {
    @get:Inject abstract val registry: BuildEventsListenerRegistry
}

val taskTiming = gradle.sharedServices.registerIfAbsent("crossBuildTaskTiming", CrossBuildTaskTiming::class.java) {}
objects.newInstance(CrossBuildTimingRegistry::class.java).registry.onTaskCompletion(taskTiming)

// Child Gradle invocations have their own event registry. Keep their logger here too.
val androidTaskTimingInit = """
import javax.inject.Inject
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult

abstract class CrossBuildAndroidTiming implements BuildService<BuildServiceParameters.None>, OperationCompletionListener {
    void onFinish(org.gradle.tooling.events.FinishEvent event) {
        if (!(event instanceof TaskFinishEvent)) return
        def result = event.result
        def status = result instanceof TaskFailureResult ? 'FAILED' :
            result instanceof TaskSkippedResult ? 'SKIPPED' :
            result instanceof TaskSuccessResult && result.fromCache ? 'FROM-CACHE' :
            result instanceof TaskSuccessResult && result.upToDate ? 'UP-TO-DATE' : 'SUCCESS'
        println(String.format(java.util.Locale.ROOT, '[TIME] %s: %.2f s (%s)',
            event.descriptor.taskPath, (result.endTime - result.startTime) / 1000.0d, status))
    }
}
abstract class CrossBuildAndroidRegistry {
    @Inject abstract BuildEventsListenerRegistry getRegistry()
}
gradle.rootProject {
    def timing = gradle.sharedServices.registerIfAbsent('crossBuildAndroidTiming', CrossBuildAndroidTiming) {}
    objects.newInstance(CrossBuildAndroidRegistry).registry.onTaskCompletion(timing)
}
""".trimIndent()

var buildtime = java.text.SimpleDateFormat("HH:mm dd/MM/yy").format(java.util.Date())
var buildNumber = 1
var buildMajor = "1.1"
var localVersion = "$buildMajor.${buildNumber}"
val isWindows = Os.isFamily(Os.FAMILY_WINDOWS)
val BuildMess = ""

// Resolve from this build file, regardless of the caller's working directory.
val workspaceRoot = buildFile.parentFile.parentFile ?: rootDir
val androidProjectDir = workspaceRoot.resolve("android")

fun requireAndroidProjectDir(androidDir: File = androidProjectDir): File {
    check(androidDir.isDirectory) { "Android project directory does not exist: $androidDir" }
    return androidDir
}

fun incrementAndroidVersion(androidDir: File) {
    requireAndroidProjectDir(androidDir)
    val manifestFile = androidDir.resolve("manifest.json")
    val manifest = groovy.json.JsonSlurper().parse(manifestFile) as? Map<*, *> ?: error("Invalid Android manifest")
    val oldBuild = (manifest["build"] as? Number)?.toInt() ?: error("Missing Android build code")
    val next = Math.addExact(oldBuild, 1)
    val version = manifest["version"] as? String ?: error("Missing Android version")
    val components = version.split('.')
    check(components.size == 3 && components.all { it.isNotEmpty() && it.all(Char::isDigit) }) { "Invalid Android version: $version" }
    val updated = mutableMapOf<Any?, Any?>().apply { putAll(manifest) }
    updated["build"] = next
    updated["version"] = "${components[0]}.${components[1]}.$next"
    updated["time"] = SimpleDateFormat("HH:mm dd/MM/yy").format(Date())
    manifestFile.writeText(groovy.json.JsonBuilder(updated).toPrettyString(), Charsets.UTF_8)
    println("Android version: ${manifest["version"]} -> ${updated["version"]}")
}

fun runAndroidGradle(androidDir: File, vararg args: String) {
    requireAndroidProjectDir(androidDir)
    val windows = System.getProperty("os.name").startsWith("Windows", true)
    val wrapper = androidDir.resolve(if (windows) "gradlew.bat" else "gradlew")
    val gradle = if (wrapper.isFile) {
        if (windows) "gradlew.bat" else "./gradlew"
    } else {
        println("Android Gradle wrapper not found; using Gradle from PATH.")
        "gradle"
    }
    val timingScript = Files.createTempFile("crossbuild-task-timing-", ".gradle").toFile()
    try {
        timingScript.writeText(androidTaskTimingInit, Charsets.UTF_8)
        val timedArgs = args.toList() + listOf("--init-script", timingScript.absolutePath)
        val command = if (windows) listOf("cmd.exe", "/d", "/c", gradle) + timedArgs else listOf(gradle) + timedArgs
        val process = ProcessBuilder(command).directory(androidDir).redirectErrorStream(true).start()
        process.inputStream.bufferedReader().useLines { lines -> lines.forEach { println(it) } }
        check(process.waitFor() == 0) { "Android Gradle step failed: ${args.joinToString(" ")}" }
    } finally {
        if (!timingScript.delete()) timingScript.deleteOnExit()
    }
}

fun buildAndroidRelease(androidDir: File) {
    runAndroidGradle(androidDir, ":app:clean", ":app:assembleApkRelease", "--no-daemon")
}

/*** this is for wp ***/
data class VnappsUpload(val file: File, val token: String, val endpoint: String)

fun findUwpProject(root: File): Pair<File, File> {
    val uwpDir = root.resolve("uwp")
    val solution = uwpDir.listFiles()?.filter { it.isFile && it.extension.equals("sln", true) }?.sortedBy { it.name }?.firstOrNull()
        ?: error("No UWP solution (*.sln) found in $uwpDir")
    val projectDir = uwpDir.resolve(solution.nameWithoutExtension)
    check(projectDir.isDirectory) { "Missing UWP project folder matching ${solution.name}: $projectDir" }
    return solution to projectDir
}

fun findMsbuild2015(): File {
    val candidates = mutableListOf<File>()
    System.getenv("ProgramFiles(x86)")?.let { candidates.add(File(it, "MSBuild/14.0/Bin/MSBuild.exe")) }
    for (key in listOf(
        "HKLM\\SOFTWARE\\Microsoft\\MSBuild\\ToolsVersions\\14.0",
        "HKLM\\SOFTWARE\\WOW6432Node\\Microsoft\\MSBuild\\ToolsVersions\\14.0"
    )) {
        try {
            val process = ProcessBuilder("reg.exe", "query", key, "/v", "MSBuildToolsPath")
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            if (process.waitFor() == 0) {
                Regex("(?im)^\\s*MSBuildToolsPath\\s+REG_\\w+\\s+(.+?)\\s*$").find(output)
                    ?.groupValues?.get(1)?.let { candidates.add(File(it, "MSBuild.exe")) }
            }
        } catch (_: java.io.IOException) { }
    }
    return candidates.firstOrNull { it.isFile }
        ?: error("MSBuild 14.0 not found. Install Visual Studio 2015 with the required platform tools.")
}

fun checkedTree(directory: Path): List<Path> {
    check(Files.isDirectory(directory, NOFOLLOW_LINKS) && !Files.isSymbolicLink(directory)) {
        "Refusing redirected or invalid directory: $directory"
    }
    return Files.walk(directory).use { paths ->
        paths.toArray().map { it as Path }.also { entries ->
            entries.forEach { path ->
                check(!Files.isSymbolicLink(path) && path.toRealPath() == path.toAbsolutePath().normalize()) {
                    "Refusing redirected path: $path"
                }
            }
        }
    }
}

tasks.register("clean") {
    group = "build"
    description = "Remove generated Android and UWP build outputs."

    doLast {
        val workspace = workspaceRoot.toPath().toAbsolutePath().normalize()
        val android = listOf("Android", "android")
            .map { workspace.resolve(it) }
            .firstOrNull { Files.isDirectory(it) }
            ?: workspace.resolve("Android")
        val uwp = workspace.resolve("uwp")
        val androidModules = android.toFile().listFiles()?.filter { module ->
            module.isDirectory && listOf("build.gradle", "build.gradle.kts").any { module.resolve(it).isFile }
        }.orEmpty()
        val androidOutputs = listOf(android.resolve(".gradle"), android.resolve("build")) +
            androidModules.map { it.toPath().resolve("build") }
        val uwpProjects = uwp.toFile().listFiles()?.filter { project ->
            project.isDirectory && project.listFiles()?.any {
                it.isFile && (it.extension.equals("vcxproj", ignoreCase = true) ||
                    it.extension.equals("csproj", ignoreCase = true))
            } == true
        }.orEmpty()
        val uwpOutputs = uwpProjects.flatMap { project ->
            listOf("bin", "obj", "AppPackages").map { project.toPath().resolve(it) }
        }
        val outputTrees = (androidOutputs + uwpOutputs)
            .filterNot { Files.notExists(it, NOFOLLOW_LINKS) }
            .associateWith { output ->
                check(!Files.isSymbolicLink(output) && output.toRealPath() == output) {
                    "Refusing redirected build output: $output"
                }
                checkedTree(output).asReversed()
            }
        outputTrees.forEach { (output, entries) ->
            entries.forEach { Files.deleteIfExists(it) }
            logger.lifecycle("Removed ${workspace.relativize(output)}")
        }
        if (outputTrees.isEmpty()) {
            logger.lifecycle("No Android or UWP build outputs to remove.")
        }
    }
}

fun incrementUwpManifestVersion(root: File): Pair<String, String> {
    val manifest = root.resolve("uwp/manifest.json")
    check(manifest.isFile) { "Missing UWP manifest: $manifest" }
    val data = JsonSlurper().parse(manifest) as? Map<*, *> ?: error("Invalid UWP manifest: $manifest")
    val version = data["version"] as? String ?: error("UWP version is missing from $manifest")
    val parts = version.split('.').map { it.toIntOrNull() ?: error("Invalid UWP version: $version") }.toMutableList()
    check(parts.size == 3 && parts.all { it in 0..65535 } && parts[2] < 65535) {
        "UWP version must have three components and be incrementable: $version"
    }
    parts[2]++
    val updatedVersion = parts.joinToString(".")
    val updated = linkedMapOf<Any?, Any?>().apply { putAll(data) }
    updated["version"] = updatedVersion
    // UWP build code is the third version component.
    updated["build"] = parts[2]
    val now = Instant.now().toString()
    updated["time"] = now
    if (updated.containsKey("updatedAt")) updated["updatedAt"] = now
    val output = groovy.json.JsonBuilder(updated).toPrettyString() + "\n"
    val temporary = Files.createTempFile(manifest.toPath().parent, ".uwp-manifest-", ".tmp")
    try {
        Files.write(temporary, output.toByteArray(StandardCharsets.UTF_8))
        try { Files.move(temporary, manifest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, manifest.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    } finally { Files.deleteIfExists(temporary) }
    println("UWP manifest version: $version -> $updatedVersion")
    return version to updatedVersion
}

fun updateUwpPackageVersion(projectDir: Path, oldVersion: String, version: String): String {
    val manifest = projectDir.resolve("Package.appxmanifest")
    check(Files.isRegularFile(manifest, NOFOLLOW_LINKS) && !Files.isSymbolicLink(manifest)) {
        "Missing or redirected UWP package manifest: $manifest"
    }
    val text = String(Files.readAllBytes(manifest), StandardCharsets.UTF_8)
    val pattern = Regex("(<Identity\\b[^>]*?\\bVersion\\s*=\\s*\")([0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+)(\")")
    val match = pattern.findAll(text).toList().singleOrNull() ?: error("Expected exactly one UWP Identity version.")
    val packageParts = match.groupValues[2].split('.').map { it.toIntOrNull() ?: error("Invalid UWP package version") }
    val versionParts = version.split('.').map { it.toIntOrNull() ?: error("Invalid UWP manifest version") }
    check(packageParts.size == 4 && versionParts.size == 3 && packageParts.all { it in 0..65535 }) {
        "Invalid UWP package or manifest version."
    }
    val oldParts = oldVersion.split('.').map { it.toIntOrNull() ?: error("Invalid previous UWP manifest version") }
    check(oldParts.size == 3 && packageParts.take(3) == oldParts) {
        "UWP package and manifest versions do not match before increment: ${match.groupValues[2]} and $oldVersion"
    }
    val previousPackageVersion = match.groupValues[2]
    val parts = versionParts + packageParts[3]
    val newVersion = parts.joinToString(".")
    val versionRange = match.groups[2]!!.range
    val updated = text.replaceRange(versionRange, newVersion)
    val temporary = Files.createTempFile(projectDir, ".package-version-", ".tmp")
    try {
        Files.write(temporary, updated.toByteArray(StandardCharsets.UTF_8))
        try { Files.move(temporary, manifest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, manifest, StandardCopyOption.REPLACE_EXISTING) }
    } finally { Files.deleteIfExists(temporary) }
    println("UWP package version: $previousPackageVersion -> $newVersion")
    return newVersion
}

fun prepareUwpUploads(root: File): Pair<VnappsUpload, VnappsUpload> {
    val manifest = root.resolve("uwp/manifest.json")
    check(manifest.isFile) { "Missing UWP manifest: $manifest" }
    val data = JsonSlurper().parse(manifest) as? Map<*, *> ?: error("Invalid UWP manifest")
    val applicationId = data["applicationId"] as? String ?: error("UWP applicationId is missing")
    check(Regex("[A-Za-z0-9._-]+").matches(applicationId)) { "Invalid UWP applicationId" }
    val version3 = data["version"] as? String ?: error("UWP version is missing")
    check(Regex("\\d+\\.\\d+\\.\\d+").matches(version3)) { "Invalid UWP version: $version3" }

    val (solution, projectDir) = findUwpProject(root)
    val packageManifest = projectDir.resolve("Package.appxmanifest")
    println("UWP solution: $solution; project: $projectDir")
    check(packageManifest.isFile) { "Missing UWP package manifest: $packageManifest" }
    val factory = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        isExpandEntityReferences = false
    }
    val identity = factory.newDocumentBuilder().parse(packageManifest).getElementsByTagName("Identity").item(0)
        ?: error("UWP package identity is missing")
    val version = identity.attributes.getNamedItem("Version")?.nodeValue ?: error("UWP package version is missing")
    check(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+").matches(version)) { "Invalid UWP package version" }
    check(version.startsWith("$version3.")) { "Package version $version does not match UWP manifest version $version3." }

    println("UWP application: $applicationId; package version: $version")
    val packages = projectDir.resolve("AppPackages")
    println("Checking UWP package directory: $packages")
    check(packages.isDirectory) { "AppPackages does not exist: $packages. Create the UWP package first." }
    val zip = packages.resolve("$applicationId-$version3.zip")
    val bundle = packages.resolve("$applicationId-$version3.appxbundle")
    check(zip.isFile) { "Staged UWP ZIP not found: $zip" }
    check(bundle.isFile) { "Staged UWP APPXBUNDLE not found: $bundle" }
    for (file in listOf(zip, bundle)) {
        check(file.length() in 1..(1024L * 1024 * 1024)) { "Invalid file size: ${file.name}" }
        check(file.name.none { it == '\r' || it == '\n' || it == '"' || it == '\\' }) { "Invalid package filename" }
    }
    fun token(name: String): String {
        val file = root.resolve("deploy/$name")
        check(file.isFile) { "Missing deploy/$name" }
        return file.readText(Charsets.UTF_8).trim().also { check(it.isNotEmpty()) { "deploy/$name is empty" } }
    }
    println("Validated ZIP: ${zip.absolutePath} (${zip.length()} bytes)")
    println("Validated APPXBUNDLE: ${bundle.absolutePath} (${bundle.length()} bytes)")
    val base = "https://apps.vnapps.com/update/$applicationId/details/"
    return VnappsUpload(zip, token("uwpzip.txt"), base + "install") to
        VnappsUpload(bundle, token("uwp.txt"), base + "update")
}

fun uploadVnappsPackage(upload: VnappsUpload, applicationId: String) {
    val file = upload.file
    check(file.length() in 1..(1024L * 1024 * 1024)) { "Invalid file size: ${file.name}" }
    check(file.name.none { it == '\r' || it == '\n' || it == '"' || it == '\\' }) { "Invalid package filename" }
    val boundary = "CrossBuild-${UUID.randomUUID()}"
    val body = HttpRequest.BodyPublishers.concat(
        HttpRequest.BodyPublishers.ofString(
            "--$boundary\r\nContent-Disposition: form-data; name=\"package\"; filename=\"${file.name}\"\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n", StandardCharsets.UTF_8
        ),
        HttpRequest.BodyPublishers.ofFile(file.toPath()),
        HttpRequest.BodyPublishers.ofString("\r\n--$boundary--\r\n", StandardCharsets.UTF_8)
    )
    val request = HttpRequest.newBuilder(URI.create(upload.endpoint + "?t=" + URLEncoder.encode(upload.token, "UTF-8")))
        .timeout(Duration.ofMinutes(10))
        .header("Content-Type", "multipart/form-data; boundary=$boundary")
        .POST(body).build()
    println("Uploading ${file.name} (${file.length()} bytes) to ${upload.endpoint}")
    val response = try {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
            .send(request, HttpResponse.BodyHandlers.ofString())
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        error("Upload interrupted: ${file.name}")
    } catch (e: java.io.IOException) {
        error("Network error uploading ${file.name} (${e.javaClass.simpleName}). The server result may be unknown.")
    }
    println("Upload response for ${file.name}: HTTP ${response.statusCode()}")
    check(response.statusCode() == 200) { "Upload failed for ${file.name}: HTTP ${response.statusCode()}. Endpoint: ${upload.endpoint}" }
    val result = runCatching { JsonSlurper().parseText(response.body()) as? Map<*, *> }.getOrNull()
    check(result?.get("ok") == true && result["applicationId"] == applicationId) {
        "The server did not confirm upload of ${file.name}; expected ok=true and applicationId=$applicationId."
    }
    println("Uploaded ${file.name}")
}

/*** end of wp ***/

/** Windows build is delegated to windows/build.gradle.kts; this code only cleans and deploys its output. */
fun cleanWindowsDist(workspace: File): File {
    val root = workspace.toPath().toRealPath()
    val dist = root.resolve("dist").toAbsolutePath().normalize()
    check(dist.parent == root && dist.fileName.toString() == "dist") { "Invalid dist location." }
    if (Files.exists(dist, NOFOLLOW_LINKS)) {
        check(Files.isDirectory(dist, NOFOLLOW_LINKS)) { "dist is not a directory." }
        val entries = mutableListOf<Path>()
        fun validate(path: Path) {
            check(path.startsWith(dist) && !Files.isSymbolicLink(path) && path.toRealPath() == path.toAbsolutePath().normalize()) {
                "Refusing a redirected path in dist: " + path
            }
        }
        // Validate the whole tree before deleting anything; never follow junctions.
        Files.walkFileTree(dist, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                validate(dir); entries.add(dir); return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                validate(file); check(attrs.isRegularFile) { "Unexpected dist entry: " + file }
                entries.add(file); return FileVisitResult.CONTINUE
            }
        })
        entries.asReversed().forEach { Files.delete(it) }
    }
    Files.createDirectory(dist)
    return dist.toFile()
}

fun windowsDeployToken(workspace: File): String {
    val file = workspace.resolve("deploy/exe.txt")
    check(file.isFile) { "Missing deploy/exe.txt." }
    return file.readText(Charsets.UTF_8).trim().also { check(it.isNotEmpty()) { "deploy/exe.txt is empty." } }
}

fun resolveWindowsInstaller(workspace: File): File {
    val dist = workspace.resolve("dist")
    check(Files.isDirectory(dist.toPath(), NOFOLLOW_LINKS) && !Files.isSymbolicLink(dist.toPath())) {
        "Missing or redirected dist directory: $dist"
    }
    val installers = dist.listFiles()?.filter {
        Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) && !Files.isSymbolicLink(it.toPath()) &&
            it.extension.equals("exe", ignoreCase = true)
    }.orEmpty()
    check(installers.size == 1) { "Expected exactly one Windows installer in dist after the build; found ${installers.size}." }
    return installers.single()
}

fun windowsApplicationId(installer: File): String = Regex(
    "^([A-Za-z0-9][A-Za-z0-9._-]+)-[0-9]+\\.[0-9]+\\.[0-9]+(?:\\.[0-9]+)?\\.exe$",
    RegexOption.IGNORE_CASE
).matchEntire(installer.name)?.groupValues?.get(1)
    ?: error("Unexpected Windows installer filename: ${installer.name}")

fun deployWindowsDistribution(workspace: File, installer: File = resolveWindowsInstaller(workspace)) {
    val token = windowsDeployToken(workspace)
    val applicationId = windowsApplicationId(installer)
    println("Deploying Windows installer: ${installer.name}")
    uploadVnappsPackage(VnappsUpload(installer, token,
        "https://apps.vnapps.com/update/$applicationId/details/update"), applicationId)
}

// Task declarations
tasks.withType<org.gradle.api.tasks.wrapper.Wrapper>().configureEach {
    enabled = false
}

tasks.register("project-init") {
    group = "setup"
    description = "Remove root Gradle wrapper files and initialize deploy token files."
    doLast {
        val workspace = workspaceRoot
        listOf("gradle", "gradlew.bat", "gradlew").forEach { name ->
            val path = workspace.resolve(name)
            if (Files.exists(path.toPath(), NOFOLLOW_LINKS)) {
                check(project.delete(path)) { "Cannot delete ${path.absolutePath}" }
            }
        }

        val deployDir = workspace.resolve("deploy")
        check(deployDir.isDirectory || deployDir.mkdirs()) { "Cannot create ${deployDir.absolutePath}" }
        listOf(
            "exe.txt" to "Chưa có token deploy exe",
            "apk.txt" to "Chưa có token deploy APK",
            "uwp.txt" to "Chưa có token deploy UWP Update",
            "uwpzip.txt" to "Chưa có token deploy UWP Update"
        ).forEach { (name, warning) ->
            val tokenFile = deployDir.resolve(name)
            if (!tokenFile.exists() && tokenFile.createNewFile()) {
                logger.lifecycle("\u001B[31m${warning}\u001B[0m")
            }
            check(tokenFile.isFile) { "Not a file: ${tokenFile.absolutePath}" }
        }
    }
}

tasks.register("IncVersion") {
    doLast { incrementAndroidVersion(androidProjectDir) }
}

tasks.register("apk") {
    group = "distribution"
    description = "Increment the Android version, build the APK and upload it to VNApps."
    doLast {
        val androidDir = androidProjectDir
        val workspace = androidDir.parentFile
        check(androidDir.isDirectory && workspace.resolve("build-tools/build.gradle.kts").isFile) {
            "Run apk with build-tools/build.gradle.kts from the workspace root."
        }
        val keyFile = workspace.resolve("deploy/apk.txt")
        check(keyFile.isFile) { "Missing deploy/apk.txt" }
        val token = keyFile.readText(Charsets.UTF_8).trim()
        check(token.isNotEmpty()) { "deploy/apk.txt is empty" }
        val androidManifest = androidDir.resolve("manifest.json")
        fun readManifest(): Map<*, *> = groovy.json.JsonSlurper().parse(androidManifest) as? Map<*, *>
            ?: error("Invalid Android manifest")

        val original = readManifest()
        val previousBuild = (original["build"] as? Number)?.toInt() ?: error("Missing Android build code")
        logger.lifecycle("[1/3] Incrementing Android version")
        incrementAndroidVersion(androidDir)
        val current = readManifest()
        val appId = current["applicationId"] as? String ?: error("Missing Android applicationId")
        val version = current["version"] as? String ?: error("Missing Android version")
        val code = (current["build"] as? Number)?.toInt() ?: error("Missing Android build code")
        check(code == previousBuild + 1 && Regex("[A-Za-z0-9._-]+").matches(appId)) { "Android version increment failed." }
        logger.lifecycle("[2/3] Building Android release APK")
        buildAndroidRelease(androidDir)
        val outputDir = androidDir.resolve("app/build/outputs/apk/apk/release")
        val metadataFile = outputDir.resolve("output-metadata.json")
        check(metadataFile.isFile) { "APK output metadata not found." }
        val metadata = groovy.json.JsonSlurper().parse(metadataFile) as? Map<*, *> ?: error("Invalid APK metadata")
        check(metadata["applicationId"] == appId && metadata["variantName"] == "apkRelease") { "Unexpected APK metadata." }
        val elements = metadata["elements"] as? List<*> ?: error("Missing APK output")
        val element = elements.singleOrNull() as? Map<*, *> ?: error("Expected exactly one APK output")
        check((element["versionCode"] as? Number)?.toInt() == code && element["versionName"] == version) {
            "APK version does not match the incremented Android manifest."
        }
        val filename = element["outputFile"] as? String ?: error("Missing APK filename")
        check(filename == File(filename).name && filename.endsWith(".apk", true) &&
                filename.none { it == '\r' || it == '\n' || it == '"' || it == '\\' || it == '/' }) { "Invalid APK filename" }
        val apk = outputDir.resolve(filename)
        check(apk.isFile && apk.length() in 1..(1024L * 1024 * 1024)) { "APK missing or invalid: $filename" }
        val boundary = "CrossBuild-${UUID.randomUUID()}"
        val body = HttpRequest.BodyPublishers.concat(
            HttpRequest.BodyPublishers.ofString(
                "--$boundary\r\nContent-Disposition: form-data; name=\"package\"; filename=\"$filename\"\r\nContent-Type: application/octet-stream\r\n\r\n",
                StandardCharsets.UTF_8
            ),
            HttpRequest.BodyPublishers.ofFile(apk.toPath()),
            HttpRequest.BodyPublishers.ofString("\r\n--$boundary--\r\n", StandardCharsets.UTF_8)
        )
        val endpoint = "https://apps.vnapps.com/update/$appId/details/install?t=" + URLEncoder.encode(token, "UTF-8")
        val request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofMinutes(10))
            .header("Content-Type", "multipart/form-data; boundary=$boundary").POST(body).build()
        logger.lifecycle("[3/3] Uploading {}", filename)
        val response = try {
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
                .send(request, HttpResponse.BodyHandlers.ofString())
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); error("APK upload interrupted.")
        } catch (_: java.io.IOException) {
            error("APK upload failed; the server result may be unknown.")
        }
        check(response.statusCode() == 200) { "APK upload failed: HTTP ${response.statusCode()}." }
        val result = runCatching { groovy.json.JsonSlurper().parseText(response.body()) as? Map<*, *> }.getOrNull()
        check(result?.get("ok") == true && result["applicationId"] == appId) { "The server did not confirm APK upload." }
        logger.lifecycle("APK uploaded: {}", filename)
    }
}

tasks.register("Release") {
    doLast { buildAndroidRelease(androidProjectDir) }
}

tasks.register("Bundle") {
    doLast {
        runAndroidGradle(androidProjectDir, ":global:clean", ":global:bundleRelease", "--no-daemon")
        if (System.getProperty("os.name").startsWith("Windows", true)) {
            ProcessBuilder("explorer.exe", androidProjectDir.resolve("global/build/outputs/bundle/release").absolutePath).start()
        }
    }
}

tasks.register("build-apk") {
    group = "distribution"
    description = "Increment the Android version and build the release APK."
    doLast {
        incrementAndroidVersion(androidProjectDir)
        buildAndroidRelease(androidProjectDir)
    }
}

tasks.register("wear-bundle") {
    group = "distribution"
    description = "Build the Wear OS AAB and upload it to Google Play as a draft."
    doLast {
        val androidDir = androidProjectDir
        check(androidDir.resolve("wear").isDirectory) { "Wear OS module not found: ${androidDir.resolve("wear")}" }
        runAndroidGradle(androidDir, ":wear:clean", "--no-daemon", "--console=plain")
        incrementAndroidVersion(androidDir)
        runAndroidGradle(androidDir, ":wear:bundleGlobal", "--no-daemon", "--console=plain")
        val output = androidDir.resolve("wear/build/outputs/bundle/globalRelease")
        check(output.isDirectory) { "Wear OS bundle directory not found: $output" }
        logger.lifecycle("Wear OS bundle directory: {}", output)
        publishPlayBundle(this, wear = true)
    }
}

tasks.register("global-bundle") {
    group = "distribution"
    description = "Clean the global module, increment the Android version, build its bundle, and upload it to Google Play."
    finalizedBy("publishGooglePlay")
    doLast {
        prepareGlobalPlayEnv(workspaceRoot.canonicalFile, project.buildFile.parentFile)
        val androidDir = androidProjectDir
        check(androidDir.resolve("global").isDirectory) { "Global module not found: ${androidDir.resolve("global")}" }
        runAndroidGradle(androidDir, ":global:clean", "--no-daemon", "--console=plain")
        incrementAndroidVersion(androidDir)
        runAndroidGradle(androidDir, ":global:bundleRelease", "--no-daemon", "--console=plain")
    }
}

tasks.register("buildUwp") {
    group = "distribution"
    description = "Build the UWP sideload package, create its ZIP, and stage both files in AppPackages."
    doLast {
        val deployDir = workspaceRoot.resolve("deploy")
        check(deployDir.isDirectory || deployDir.mkdirs()) { "Cannot create ${deployDir.absolutePath}" }
        for (name in listOf("uwpzip.txt", "uwp.txt")) {
            val file = deployDir.resolve(name)
            if (file.createNewFile()) logger.lifecycle("Created empty deploy/$name")
            check(file.isFile) { "Not a file: ${file.absolutePath}" }
        }
        check(System.getProperty("os.name").startsWith("Windows", true)) { "UWP packaging requires Windows." }
        val msbuild = findMsbuild2015()
        val (solution, projectFolder) = findUwpProject(workspaceRoot)
        val root = workspaceRoot.toPath().toRealPath()
        val projectDir = projectFolder.toPath().toAbsolutePath().normalize()
        check(projectDir.startsWith(root) && projectDir.toRealPath() == projectDir) { "Redirected project directory: $projectDir" }
        val packages = projectDir.resolve("AppPackages")

        val appManifest = workspaceRoot.resolve("uwp/manifest.json")
        check(appManifest.isFile) { "Missing UWP manifest: $appManifest" }
        val manifestData = JsonSlurper().parse(appManifest) as? Map<*, *> ?: error("Invalid UWP manifest: $appManifest")
        val applicationId = manifestData["applicationId"] as? String ?: error("UWP applicationId is missing.")
        check(Regex("[A-Za-z0-9._-]+").matches(applicationId)) { "Invalid UWP applicationId: $applicationId" }
        val currentVersion = manifestData["version"] as? String ?: error("UWP version is missing.")
        val currentParts = currentVersion.split('.').map { it.toIntOrNull() ?: error("Invalid UWP version: $currentVersion") }
        check(currentParts.size == 3 && currentParts.all { it in 0..65535 } && currentParts[2] < 65535) {
            "UWP version must have three components and be incrementable: $currentVersion"
        }
        val packageReadmes = listOf(
            workspaceRoot.resolve("build-tools/res-uwp/readme.txt"),
            workspaceRoot.resolve("build-tools/res-uwp/huongdan.txt")
        )
        packageReadmes.forEach { file ->
            check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && !Files.isSymbolicLink(file.toPath())) {
                "Missing or redirected UWP readme: $file"
            }
        }
        val packageManifest = projectDir.resolve("Package.appxmanifest")
        check(Files.isRegularFile(packageManifest, NOFOLLOW_LINKS) && !Files.isSymbolicLink(packageManifest)) {
            "Missing or redirected UWP package manifest: $packageManifest"
        }
        val packageManifestText = String(Files.readAllBytes(packageManifest), StandardCharsets.UTF_8)
        val identityPattern = Regex("<Identity\\b[^>]*?\\bVersion\\s*=\\s*\"([0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+)\"")
        val packageVersion = identityPattern.findAll(packageManifestText).toList().singleOrNull()?.groupValues?.get(1)
            ?: error("Expected exactly one UWP Identity version in $packageManifest")
        val packageParts = packageVersion.split('.').map { it.toIntOrNull() ?: error("Invalid UWP package version: $packageVersion") }
        check(packageParts.take(3) == currentParts && packageParts.all { it in 0..65535 }) {
            "Package.appxmanifest version $packageVersion does not match uwp/manifest.json version $currentVersion"
        }

        if (Files.exists(packages, NOFOLLOW_LINKS)) {
            val entries = checkedTree(packages)
            logger.lifecycle("[1/4] Cleaning {}", packages)
            entries.asReversed().filter { it != packages }.forEach { Files.delete(it) }
        } else Files.createDirectory(packages)

        val (oldVersion, version) = incrementUwpManifestVersion(workspaceRoot)
        val version4 = updateUwpPackageVersion(projectDir, oldVersion, version)

        val process = ProcessBuilder(
            msbuild.absolutePath, solution.absolutePath,
            "/p:Configuration=Release", "/p:VisualStudioVersion=14.0", "/p:Platform=x86",
            "/p:AppxPackageDir=${packages.toString().replace('\\', '/')}/",
            "/p:AppxBundlePlatforms=x86|x64|ARM", "/p:AppxBundle=Always",
            "/p:UapAppxPackageBuildMode=SideloadOnly", "/p:AppxPackageSigningEnabled=true",
            "/p:GenerateAppxPackageOnBuild=true"
        ).directory(workspaceRoot).redirectErrorStream(true)
        if (process.environment()["NUGET_PACKAGES"].isNullOrBlank() && System.getenv("USERPROFILE") != null) {
            val defaultPackages = File(System.getenv("USERPROFILE"), ".nuget/packages")
            if (defaultPackages.isDirectory) process.environment()["NUGET_PACKAGES"] = defaultPackages.absolutePath
        }
        logger.lifecycle("[2/4] Creating signed UWP sideload package with {}", msbuild)
        val build = process.start()
        build.inputStream.bufferedReader().useLines { lines -> lines.forEach { logger.lifecycle(it) } }
        check(build.waitFor() == 0) { "UWP package build failed." }

        val expectedTestName = "${projectFolder.name}_${version4}_Test"
        val folder = packages.resolve(expectedTestName).toAbsolutePath().normalize()
        check(Files.isDirectory(folder, NOFOLLOW_LINKS) && !Files.isSymbolicLink(folder)) {
            "Expected sideload package folder: $folder"
        }
        check(folder.parent == packages) { "Unexpected package folder: $folder" }
        checkedTree(folder)
        val bundlePrefix = "${projectFolder.name}_${version4}_"
        val sourceBundles = folder.toFile().listFiles()?.filter {
            it.isFile && it.name.startsWith(bundlePrefix, true) && it.extension.equals("appxbundle", true)
        }.orEmpty()
        check(sourceBundles.size == 1) {
            "Expected one ${bundlePrefix}*.appxbundle in $folder; found ${sourceBundles.size}."
        }
        packageReadmes.forEach { source ->
            Files.copy(source.toPath(), folder.resolve(source.name), StandardCopyOption.REPLACE_EXISTING)
        }
        val entries = checkedTree(folder)
        check(entries.any { it.toFile() == sourceBundles.single() }) {
            "The APPXBUNDLE changed or disappeared while staging readmes in $folder."
        }
        val bundleName = "$applicationId-$version.appxbundle"
        val stagedBundle = packages.resolve(bundleName)
        Files.copy(sourceBundles.single().toPath(), stagedBundle, StandardCopyOption.REPLACE_EXISTING)
        val archive = packages.resolve("$applicationId-$version.zip")
        logger.lifecycle("[3/4] Creating ZIP: {}", archive)
        ZipOutputStream(Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW)).use { zip ->
            for (entry in entries) {
                if (entry == folder) continue
                val name = folder.relativize(entry).toString().replace('\\', '/')
                if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                    zip.putNextEntry(ZipEntry("$name/")); zip.closeEntry()
                } else {
                    check(Files.isRegularFile(entry, NOFOLLOW_LINKS)) { "Unexpected package entry: $entry" }
                    zip.putNextEntry(ZipEntry(name)); Files.copy(entry, zip); zip.closeEntry()
                }
            }
        }
        check(Files.isRegularFile(stagedBundle, NOFOLLOW_LINKS) && Files.size(stagedBundle) > 0L) {
            "Staged APPXBUNDLE is missing or empty: $stagedBundle"
        }
        check(Files.isRegularFile(archive, NOFOLLOW_LINKS) && Files.size(archive) > 0L) {
            "UWP ZIP is missing or empty: $archive"
        }
        val remainingEntries = checkedTree(folder)
        remainingEntries.asReversed().forEach { Files.delete(it) }
        val finalArtifacts = setOf(stagedBundle.toAbsolutePath().normalize(), archive.toAbsolutePath().normalize())
        val packageEntries = checkedTree(packages)
        packageEntries.asReversed().filter { it != packages && it.toAbsolutePath().normalize() !in finalArtifacts }
            .forEach { Files.delete(it) }
        check(packages.toFile().listFiles()?.map { it.toPath().toAbsolutePath().normalize() }?.toSet() == finalArtifacts) {
            "AppPackages must contain only the staged APPXBUNDLE and ZIP."
        }
        logger.lifecycle("UWP package ready: {} and {}", stagedBundle, archive)
    }
}

tasks.register("uwp-deploy") {
    group = "distribution"
    description = "Build the UWP sideload package and upload its ZIP and APPXBUNDLE to VNApps."
    dependsOn("buildUwp")
    doLast {
        val emptyTokens = listOf("uwpzip.txt", "uwp.txt").filter {
            workspaceRoot.resolve("deploy/$it").readText(Charsets.UTF_8).isBlank()
        }
        check(emptyTokens.isEmpty()) { "Missing UWP tokens: ${emptyTokens.joinToString { "deploy/$it" }}" }
        logger.lifecycle("[4/4] Uploading UWP ZIP and APPXBUNDLE")
        val (zip, bundle) = prepareUwpUploads(workspaceRoot)
        val appId = (JsonSlurper().parse(workspaceRoot.resolve("uwp/manifest.json")) as Map<*, *>)["applicationId"] as String
        uploadVnappsPackage(zip, appId)
        uploadVnappsPackage(bundle, appId)
    }
}

tasks.register("uwp") {
    group = "distribution"
    description = "Build the UWP sideload package and deploy it to VNApps."
    dependsOn("uwp-deploy")
}

tasks.register("flutter-windows") {
    group = "distribution"
    description = "Build and upload the Flutter Windows installer to VNApps."

    doLast {
        check(System.getProperty("os.name").startsWith("Windows")) {
            "This task requires Windows."
        }

        fun step(index: Int, description: String, action: () -> Unit) {
            val start = System.nanoTime()
            logger.lifecycle("")
            logger.lifecycle("[{}/8] {}", index, description)
            val result = runCatching(action)
            val seconds = String.format(Locale.ROOT, "%.1f", (System.nanoTime() - start) / 1e9)
            result.fold(
                onSuccess = { logger.lifecycle("[{}/8] Completed in {} s", index, seconds) },
                onFailure = { error ->
                    logger.error("[{}/8] FAILED after {} s: {}", index, seconds, error.message ?: error.javaClass.simpleName)
                    throw GradleException("Flutter Windows step $index failed: ${error.message ?: error.javaClass.simpleName}", error)
                },
            )
        }

        fun runAndLog(processBuilder: ProcessBuilder, name: String) {
            logger.lifecycle("  Working directory: {}", processBuilder.directory())
            logger.lifecycle("  Command: {}", processBuilder.command().joinToString(" "))
            logger.lifecycle("  Live output from {} follows:", name)
            val process = processBuilder.redirectErrorStream(true).start()
            process.inputStream.bufferedReader().use { reader ->
                val line = StringBuilder()
                while (true) {
                    val codePoint = reader.read()
                    if (codePoint < 0) break
                    when (codePoint.toChar()) {
                        '\r', '\n' -> {
                            if (line.isNotEmpty()) {
                                logger.lifecycle("    {}", line.toString())
                                line.setLength(0)
                            }
                        }
                        else -> line.append(codePoint.toChar())
                    }
                }
                if (line.isNotEmpty()) logger.lifecycle("    {}", line.toString())
            }
            val exitCode = process.waitFor()
            check(exitCode == 0) { "$name failed (exit code $exitCode)." }
            logger.lifecycle("  {} exited successfully (code 0).", name)
        }

        val deployKeyFile = workspaceRoot.resolve("deploy/exe.txt")
        logger.lifecycle("[Preflight] Checking VNApps upload token: {}", deployKeyFile.absolutePath)
        if (!deployKeyFile.isFile) {
            throw GradleException(
                "Flutter Windows release stopped before changing versions or building: " +
                    "VNApps upload token file is missing at ${deployKeyFile.absolutePath}. " +
                    "Create this file and add the upload token, then rerun :flutter-windows."
            )
        }
        val deployToken = deployKeyFile.readText().trim()
        if (deployToken.isEmpty()) {
            throw GradleException(
                "Flutter Windows release stopped before changing versions or building: " +
                    "VNApps upload token file is empty at ${deployKeyFile.absolutePath}. " +
                    "Add the upload token, then rerun :flutter-windows."
            )
        }

        val flutterProject = workspaceRoot.resolve("flutter")
        val windowsDir = flutterProject.resolve("windows")
        val installerScript = windowsDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("iss", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?.firstOrNull()
            ?: error("No Inno Setup (.iss) script found in $windowsDir.")
        val pubspecFile = flutterProject.resolve("pubspec.yaml")
        val manifestFile = flutterProject.resolve("windows/manifest.json")
        val releaseDir = flutterProject.resolve("build/windows/x64/runner/Release")
        val compilerCandidates = listOf(
            File("""C:\Program Files (x86)\Inno Setup 6\ISCC.exe"""),
            File("""C:\Program Files\Inno Setup 6\ISCC.exe"""),
        )
        val compiler = compilerCandidates.firstOrNull { it.isFile }
            ?: error("Inno Setup compiler not found. Checked: ${compilerCandidates.joinToString()}")
        check(manifestFile.isFile) { "Missing $manifestFile" }
        check(pubspecFile.isFile) { "Missing $pubspecFile" }

        val flutterBin = (
            listOfNotNull(System.getenv("FLUTTER_ROOT")?.let { File(it, "bin") }) +
                System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
                    .filter { it.isNotBlank() }.map { File(it.trim('"')) }
            ).firstOrNull { it.resolve("flutter.bat").isFile }
            ?: error("Cannot find flutter.bat. Set FLUTTER_ROOT or add Flutter to PATH.")

        val manifest = JsonSlurper().parse(manifestFile) as? Map<*, *>
            ?: error("Expected a JSON object in $manifestFile.")
        val applicationId = manifest["applicationId"] as? String
            ?: error("Missing applicationId in $manifestFile.")
        check(Regex("[A-Za-z0-9._-]+").matches(applicationId)) {
            "Invalid applicationId in $manifestFile."
        }
        val currentVersion = manifest["version"] as? String
            ?: error("Missing version in $manifestFile.")
        check(Regex("""\d+\.\d+\.\d+""").matches(currentVersion)) {
            "Expected a three-part version (major.minor.build) in $manifestFile."
        }
        val components = currentVersion.split('.').toMutableList()
        val nextBuild = Math.addExact(components[2].toInt(), 1)
        components[2] = nextBuild.toString()
        val nextVersion = components.joinToString(".")
        val flutterVersion = "$nextVersion+$nextBuild"
        logger.lifecycle("Flutter Windows release: {} -> {}", currentVersion, nextVersion)
        logger.lifecycle("Flutter project: {}", flutterProject.absolutePath)
        logger.lifecycle("Installer script: {}", installerScript.absolutePath)
        val pubspec = pubspecFile.readText()
        val pubspecVersionLine = Regex("""(?m)^version:[ \t]+(['"]?)(\d+\.\d+\.\d+(?:\+\d+)?)\1(?=[ \t]*(?:#|\r?$))""")
        val pubspecVersion = pubspecVersionLine.findAll(pubspec).toList().singleOrNull()?.groups?.get(2)
            ?: error("Expected exactly one version in $pubspecFile.")

        val original = installerScript.readText()
        val versionLine = Regex("""(?m)^([ \t]*#define[ \t]+AppVersion[ \t]+")(\d+\.\d+\.\d+)(")""")
        val version = versionLine.findAll(original).toList().singleOrNull()
            ?: error("Expected exactly one AppVersion definition in $installerScript.")

        val root = workspaceRoot.toPath().toRealPath()
        val dist = root.resolve("dist")
        logger.lifecycle("Installer output: {}", dist.toAbsolutePath())
        val distEntries = if (Files.exists(dist, NOFOLLOW_LINKS)) {
            check(Files.isDirectory(dist, NOFOLLOW_LINKS) && dist.toRealPath() == dist) {
                "Refusing to clean a redirected or invalid dist directory: $dist"
            }
            Files.walk(dist).use { paths ->
                paths.toList().also { entries ->
                    check(entries.all { it.startsWith(dist) && it.toRealPath() == it }) {
                        "Refusing to clean dist because it contains a redirected path."
                    }
                }
            }
        } else {
            emptyList()
        }

        step(1, "Update Windows manifest: $currentVersion -> $nextVersion") {
            val updated = manifest + mapOf("version" to nextVersion, "build" to nextBuild)
            manifestFile.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(updated)) + "\n")
        }
        step(2, "Sync Inno Setup AppVersion: ${version.groupValues[2]} -> $nextVersion") {
            installerScript.writeText(
                original.replaceRange(
                    version.range,
                    version.groupValues[1] + nextVersion + version.groupValues[3],
                ),
            )
        }
        step(3, "Sync Flutter pubspec version: ${pubspecVersion.value} -> $flutterVersion") {
            pubspecFile.writeText(pubspec.replaceRange(pubspecVersion.range, flutterVersion))
        }
        step(4, "Clean $dist") {
            distEntries.asReversed().filter { it != dist }.forEach { Files.delete(it) }
            Files.createDirectories(dist)
        }
        step(5, "Run flutter build windows --release") {
            val cmakeBuild = flutterProject.resolve("build/windows/x64")
            val cmakeCache = cmakeBuild.resolve("CMakeCache.txt")
            if (cmakeCache.isFile) {
                val entries = cmakeCache.readLines()
                    .filter { it.startsWith("CMAKE_CACHEFILE_DIR:INTERNAL=") || it.startsWith("CMAKE_HOME_DIRECTORY:INTERNAL=") }
                    .associate { it.substringBefore('=') to it.substringAfter('=') }
                fun matchesPath(value: String?, expected: File): Boolean =
                    value != null && File(value).absoluteFile.normalize().path
                        .equals(expected.absoluteFile.normalize().path, ignoreCase = true)

                if (!matchesPath(entries["CMAKE_CACHEFILE_DIR:INTERNAL"], cmakeBuild) ||
                    !matchesPath(entries["CMAKE_HOME_DIRECTORY:INTERNAL"], flutterProject.resolve("windows"))) {
                    val buildPath = cmakeBuild.toPath().toAbsolutePath().normalize()
                    check(Files.isDirectory(buildPath, NOFOLLOW_LINKS) && buildPath.toRealPath() == buildPath) {
                        "Refusing to clean a redirected CMake build directory: $buildPath"
                    }
                    val paths = Files.walk(buildPath).use { it.toList() }
                    check(paths.all { it.startsWith(buildPath) && it.toRealPath() == it }) {
                        "Refusing to clean CMake build directory because it contains a redirected path."
                    }
                    logger.lifecycle("Removing Windows CMake cache from another project location: {}", buildPath)
                    paths.asReversed().forEach { Files.delete(it) }
                }
            }
            val flutter = ProcessBuilder("cmd.exe", "/d", "/c", "flutter.bat", "build", "windows", "--release")
                .directory(flutterProject)
            flutter.environment()["PATH"] = flutterBin.absolutePath + File.pathSeparator +
                System.getenv("PATH").orEmpty()
            runAndLog(flutter, "Flutter build")
        }
        step(6, "Copy Windows manifest into $releaseDir") {
            manifestFile.copyTo(releaseDir.resolve("manifest.json"), overwrite = true)
        }
        step(7, "Run Inno Setup: ${installerScript.name}") {
            runAndLog(
                ProcessBuilder(compiler.absolutePath, installerScript.absolutePath, "/O" + dist.toAbsolutePath().toString()).directory(workspaceRoot),
                "Inno Setup",
            )
        }
        step(8, "Upload Windows installer to VNApps") {
            val installer = dist.resolve("$applicationId-$nextVersion.exe")
            check(Files.isRegularFile(installer)) { "Installer not found: $installer" }

            val boundary = "CrossBuild-${UUID.randomUUID()}"
            val body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofString(
                    "--$boundary\r\n" +
                        "Content-Disposition: form-data; name=\"package\"; filename=\"${installer.fileName}\"\r\n" +
                        "Content-Type: application/octet-stream\r\n\r\n",
                ),
                HttpRequest.BodyPublishers.ofFile(installer),
                HttpRequest.BodyPublishers.ofString("\r\n--$boundary--\r\n"),
            )
            val token = URLEncoder.encode(deployToken, Charsets.UTF_8)
            val request = HttpRequest.newBuilder(
                URI.create("https://apps.vnapps.com/update/$applicationId/details/update?t=$token"),
            )
                .timeout(Duration.ofMinutes(10))
                .header("Content-Type", "multipart/form-data; boundary=$boundary")
                .POST(body)
                .build()
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()
            val response = try {
                client.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (_: IOException) {
                error("VNApps upload failed: network or connection error.")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                error("VNApps upload was interrupted.")
            }
            check(response.statusCode() == 200) {
                "VNApps upload failed (HTTP ${response.statusCode()}): ${response.body().take(500)}"
            }
            val confirmation = runCatching {
                JsonSlurper().parseText(response.body()) as? Map<*, *>
            }.getOrNull()
            check(confirmation?.get("ok") == true && confirmation["applicationId"] == applicationId) {
                "VNApps did not confirm the upload."
            }
            logger.lifecycle("VNApps upload succeeded: {}", installer.fileName)
        }
        logger.lifecycle("")
        logger.lifecycle("Flutter Windows release completed successfully.")
        logger.lifecycle("Version: {}", nextVersion)
        logger.lifecycle("Installer: {}", dist.resolve("$applicationId-$nextVersion.exe"))
    }
}


var windowsUploadedInThisRun = false

val windowsDir = workspaceRoot.resolve("windows")

val windowsProjectBuild = windowsDir.resolve("build.gradle.kts").takeIf { it.isFile }
val windowsBuildOnly = providers.gradleProperty("windowsBuildOnly").orNull?.let {
    check(it == "true" || it == "false") { "windowsBuildOnly must be true or false." }
    it.toBoolean()
} ?: false

val windowsBuildPreflightTask = tasks.register("verifyWindowsBuildProject") {
    group = "distribution"
    description = "Check that the Windows project build script exists before cleaning dist."
    doLast {
        val projectBuild = windowsProjectBuild ?: error("Windows project does not exist: windows/build.gradle.kts was not found.")
        check(projectBuild.isFile && !Files.isSymbolicLink(projectBuild.toPath())) { "Invalid Windows project build file: $projectBuild" }
        if (!windowsBuildOnly) windowsDeployToken(workspaceRoot)
    }
}

val windowsDistCleanTask = tasks.register("cleanWindowsDist") {
    group = "distribution"
    description = "Remove the existing root dist contents before the Windows project build."
    dependsOn(windowsBuildPreflightTask)
    doLast { cleanWindowsDist(workspaceRoot) }
}

val windowsProjectBuildTask = tasks.register<GradleBuild>("windowsProjectBuild") {
    dependsOn(windowsDistCleanTask)
    doFirst {
        check(windowsProjectBuild != null) { "Windows project does not exist: windows/build.gradle.kts was not found." }
        dir = windowsDir
        tasks = listOf("build")
    }
}

val windowsTask = tasks.register("windows") {
    group = "distribution"
    description = "Clean dist, build the Windows project, and deploy the installer produced by that build."
    dependsOn(windowsProjectBuildTask)
    doLast {
        val installer = resolveWindowsInstaller(workspaceRoot)
        if (windowsBuildOnly) logger.lifecycle("Build-only requested; Windows deployment skipped.")
        else {
            deployWindowsDistribution(workspaceRoot, installer)
            windowsUploadedInThisRun = true
        }
    }
}

tasks.register("deploy") {
    group = "distribution"
    description = "Retry upload of the existing Windows installer in dist without rebuilding."
    mustRunAfter(windowsTask)
    doLast {
        if (windowsUploadedInThisRun) logger.lifecycle("Windows bundle was already deployed by the windows task.")
        else deployWindowsDistribution(workspaceRoot)
    }
}
fun globalPlayEnvFile(root: File, toolsDir: File): File =
    root.resolve(".env").takeIf { it.isFile } ?: toolsDir.resolve(".env")

fun prepareGlobalPlayEnv(root: File, toolsDir: File) {
    val envFile = globalPlayEnvFile(root, toolsDir)
    if (!envFile.exists()) {
        val sample = toolsDir.resolve(".env-sample")
        check(sample.isFile) { "Missing build-tools/.env-sample." }
        sample.copyTo(envFile)
    }
    val keyPath = playEnv(envFile)["GOOGLE_PLAY_KEY"]?.takeIf { it.isNotBlank() }
        ?: error("Missing Google Play key. Set GOOGLE_PLAY_KEY to the key file path in ${envFile.path}.")
    check(!keyPath.trimStart().startsWith("{")) {
        "GOOGLE_PLAY_KEY must be a key file path for global-bundle."
    }
    val keyFile = playFile(root, keyPath).canonicalFile
    check(keyFile.isFile) { "Missing Google Play key file: $keyFile." }
}

fun playEnv(file: File): Map<String, String> {
    check(file.isFile) { "Missing .env. See build-tools/.env-sample." }
    val lines = file.readText(Charsets.UTF_8).removePrefix("\uFEFF").lines()
    val values = mutableMapOf<String, String>()
    var index = 0
    while (index < lines.size) {
        val line = lines[index++].trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        val match = Regex("^(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*(.*)$").matchEntire(line)
            ?: error("Invalid .env assignment at line $index.")
        var value = match.groupValues[2].trim()
        if (value.startsWith('"') || value.startsWith('\'')) {
            val quote = value.first()
            while (value.length < 2 || value.last() != quote) {
                check(index < lines.size) { "Unclosed .env value for ${match.groupValues[1]}." }
                value += "\n" + lines[index++]
            }
            value = value.substring(1, value.length - 1)
        } else {
            value = value.replace(Regex("\\s+#.*$"), "").trimEnd()
        }
        values[match.groupValues[1]] = value
    }
    return values
}

fun playFile(root: File, path: String): File = File(path).let { if (it.isAbsolute) it else root.resolve(path) }

fun playTodayNote(text: String, today: LocalDate): String? {
    val lines = text.removePrefix("\uFEFF").lines()
    val headings = lines.indices.filter { lines[it].trim().startsWith("####") }
    val formats = listOf("uuuu-MM-dd", "dd-MM-uuuu").map {
        DateTimeFormatter.ofPattern(it).withResolverStyle(ResolverStyle.STRICT)
    }
    val matches = mutableListOf<Int>()
    for (index in headings) {
        val value = Regex("^####\\s+(\\d{4}-\\d{2}-\\d{2}|\\d{2}-\\d{2}-\\d{4})\\s*$")
            .matchEntire(lines[index].trim())?.groupValues?.get(1) ?: return null
        val date = formats.firstNotNullOfOrNull { format ->
            runCatching { LocalDate.parse(value, format) }.getOrNull()
        } ?: return null
        if (date == today) matches.add(index)
    }
    // Duplicate dates are ambiguous; never send an older day's notes as fallback.
    val start = matches.singleOrNull()?.plus(1) ?: return null
    val end = (start until lines.size).firstOrNull {
        Regex("^#{1,6}(?:\\s|$)").containsMatchIn(lines[it].trim())
    } ?: lines.size
    var note = lines.subList(start, end).joinToString("\n").trim()
    // Keep whole leading lines, including their newline characters in the limit.
    while (note.codePointCount(0, note.length) > 500) {
        note = note.substringBeforeLast("\n", "").trimEnd()
    }
    return note.takeIf { it.isNotBlank() }
}

fun playReleaseNotes(root: File, configured: String?, warn: (String) -> Unit): List<Map<String, String>> {
    if (configured.isNullOrBlank()) return emptyList()
    val entries = runCatching { JsonSlurper().parseText(configured) as? List<*> }.getOrNull()
    if (entries == null) {
        warn("RELEASE_NOTE skipped: expected a JSON array of language/file objects.")
        return emptyList()
    }
    val today = LocalDate.now() // Local date/time zone of the machine running Gradle.
    val notes = mutableListOf<Map<String, String>>()
    val languages = mutableSetOf<String>()
    for (entry in entries) {
        val item = entry as? Map<*, *>
        val language = item?.keys?.singleOrNull() as? String
        val path = if (language != null) item?.get(language) as? String else null
        if (language == null || !Regex("[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*").matches(language) || path.isNullOrBlank()) {
            warn("RELEASE_NOTE entry skipped: invalid language/file object.")
            continue
        }
        if (!languages.add(language.lowercase(Locale.ROOT))) {
            warn("RELEASE_NOTE skipped: duplicate language.")
            return emptyList()
        }
        val note = runCatching { playTodayNote(playFile(root, path).readText(Charsets.UTF_8), today) }.getOrNull()
        if (note == null) {
            warn("Release note for $language skipped: missing file, invalid date/section, no note for $today, or no complete leading line within 500 characters.")
        } else {
            notes.add(mapOf("language" to language, "text" to note))
        }
    }
    return notes
}

class GooglePlayUpload {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()
    private var accessToken: String? = null

    private fun request(step: String, method: String, url: String, body: HttpRequest.BodyPublisher? = null,
                contentType: String = "application/json"): Map<*, *> {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(10))
        accessToken?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", contentType)
        val request = builder.method(method, body ?: HttpRequest.BodyPublishers.noBody()).build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            error("Google Play $step interrupted.")
        } catch (_: IOException) {
            error("Google Play $step failed: network error or timeout.")
        }
        val responseBody = response.body()
        check(response.statusCode() in 200..299) {
            val detail = errorDetail(responseBody)?.let { " $it" }.orEmpty()
            "Google Play $step failed: HTTP ${response.statusCode()}.$detail"
        }
        if (responseBody.isBlank()) return emptyMap<String, Any>()
        return runCatching { JsonSlurper().parseText(responseBody) as? Map<*, *> }.getOrNull()
            ?: error("Google Play $step returned an invalid JSON response.")
    }

    private fun errorDetail(body: String): String? {
        val payload = runCatching { JsonSlurper().parseText(body) as? Map<*, *> }.getOrNull() ?: return null
        val error = payload["error"]
        val detail = when (error) {
            is Map<*, *> -> listOfNotNull(error["status"] as? String, error["message"] as? String)
            is String -> listOfNotNull(error, payload["error_description"] as? String)
            else -> return null
        }.joinToString(": ")
        val filtered = accessToken?.let { detail.replace(it, "[redacted]") } ?: detail
        return filtered
            .replace(Regex("(?is)-----BEGIN [^-]+-----.*?-----END [^-]+-----"), "[redacted]")
            .replace(Regex("(?i)\\bBearer\\s+[^\\s,;]+"), "Bearer [redacted]")
            .replace(Regex("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"), "[redacted]")
            .replace(Regex("[\\p{Cntrl}]+"), " ")
            .trim().take(1200).takeIf { it.isNotBlank() }
    }

    private fun json(step: String, method: String, url: String, value: Any? = null): Map<*, *> =
        request(step, method, url, value?.let { HttpRequest.BodyPublishers.ofString(JsonOutput.toJson(it), Charsets.UTF_8) })

    fun authenticate(email: String, privateKey: java.security.PrivateKey) {
        fun encoded(value: Any) = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(JsonOutput.toJson(value).toByteArray(Charsets.UTF_8))
        val now = Instant.now().epochSecond
        val header = encoded(mapOf("alg" to "RS256", "typ" to "JWT"))
        val claims = encoded(mapOf("iss" to email, "scope" to "https://www.googleapis.com/auth/androidpublisher",
            "aud" to "https://oauth2.googleapis.com/token", "iat" to now, "exp" to now + 3600))
        val input = "$header.$claims"
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(input.toByteArray(Charsets.UTF_8))
        val signature = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign())
        val form = mapOf("grant_type" to "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "assertion" to "$input.$signature").entries.joinToString("&") {
                URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
            }
        val result = request("OAuth token exchange", "POST", "https://oauth2.googleapis.com/token",
            HttpRequest.BodyPublishers.ofString(form), "application/x-www-form-urlencoded")
        accessToken = (result["access_token"] as? String)?.takeIf { it.isNotBlank() }
            ?: error("Google OAuth did not return an access token.")
    }

    fun upload(
        bundle: File,
        packageName: String,
        track: String,
        releaseNotes: List<Map<String, String>>,
        changesNotSentForReview: Boolean,
    ): Long {
        val app = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/$packageName/edits"
        val id = (json("create edit", "POST", app, emptyMap<String, Any>())["id"] as? String)?.takeIf { it.isNotBlank() }
            ?: error("Google Play did not return an edit ID.")
        val edit = "$app/${URLEncoder.encode(id, "UTF-8")}"
        var committing = false
        try {
            val uploaded = request("upload AAB", "POST",
                "https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications/$packageName/edits/${URLEncoder.encode(id, "UTF-8")}/bundles?uploadType=media",
                HttpRequest.BodyPublishers.ofFile(bundle.toPath()), "application/octet-stream")
            val code = (uploaded["versionCode"] as? Number)?.toLong()?.takeIf { it > 0 }
                ?: error("Upload response has no valid versionCode.")
            val trackUrl = "$edit/tracks/${URLEncoder.encode(track, "UTF-8")}"
            // Keep active releases; replace only the previous draft on this track.
            val current = json("read track", "GET", trackUrl)
            val releases = (current["releases"] as? List<*>)?.map {
                it as? Map<*, *> ?: error("Invalid Google Play track release.")
            }?.filter { it["status"] != "draft" }?.toMutableList() ?: mutableListOf<Map<*, *>>()
            val release = mutableMapOf<String, Any>("versionCodes" to listOf(code.toString()), "status" to "draft")
            if (releaseNotes.isNotEmpty()) release["releaseNotes"] = releaseNotes
            releases.add(release)
            json("update track", "PUT", trackUrl, mapOf("track" to track, "releases" to releases))
            if (!changesNotSentForReview) json("validate edit", "POST", "$edit:validate")
            val commitUrl = if (changesNotSentForReview) "$edit:commit?changesNotSentForReview=true" else "$edit:commit"
            committing = true
            json("commit edit", "POST", commitUrl)
            return code
        } catch (failure: Exception) {
            if (!committing && !Thread.currentThread().isInterrupted) {
                runCatching { json("discard edit", "DELETE", edit) }
            } else if (committing) {
                System.err.println("Commit was attempted. Check Play Console before retrying; it may have succeeded.")
            }
            throw failure
        }
    }
}

tasks.register("publishGooglePlay") {
    group = "distribution"
    description = "Upload the existing global-bundle AAB to Google Play as a draft, without rebuilding."
    mustRunAfter("global-bundle")
    onlyIf {
        val bundleTask = tasks.named("global-bundle").get()
        !gradle.taskGraph.hasTask(bundleTask) ||
            (bundleTask.state.executed && bundleTask.state.failure == null && !bundleTask.state.skipped)
    }
    doLast {
        publishPlayBundle(this, wear = false)
    }
}

fun publishPlayBundle(task: org.gradle.api.Task, wear: Boolean) {
    val root = workspaceRoot.canonicalFile
    val manifestFile = androidProjectDir.resolve(if (wear) "wear/manifest.json" else "manifest.json")
    check(manifestFile.isFile) { "Android manifest not found in project root." }
    val toolsDir = task.project.buildFile.parentFile
    val envFile = if (wear) toolsDir.resolve(".env") else globalPlayEnvFile(root, toolsDir)
    val env = playEnv(envFile)
    val changesNotSentForReview = env["GOOGLE_PLAY_CHANGES_NOT_SENT_FOR_REVIEW"]?.let {
        it.toBooleanStrictOrNull()
            ?: error("GOOGLE_PLAY_CHANGES_NOT_SENT_FOR_REVIEW must be true or false.")
    } ?: false
    val releaseNotes = playReleaseNotes(root, env["RELEASE_NOTE"]) { task.logger.warn(it) }
    val configuredKey = env["GOOGLE_PLAY_KEY"]?.takeIf { it.isNotBlank() }
        ?: error("Set GOOGLE_PLAY_KEY in .env to service-account JSON or a JSON file path.")
    val keyText = if (configuredKey.trimStart().startsWith("{")) configuredKey else {
        val keyFile = playFile(root, configuredKey.trim()).canonicalFile
        check(keyFile.isFile) {
            "Google Play key file not found: $keyFile (project root: $root; config: ${envFile.canonicalFile})."
        }
        try {
            keyFile.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            error("Google Play key file is not readable: $keyFile")
        }
    }
    val credentials = try {
        JsonSlurper().parseText(keyText.removePrefix("\uFEFF")) as? Map<*, *> ?: error("Invalid JSON")
    } catch (_: Exception) {
        error("GOOGLE_PLAY_KEY contains invalid JSON. Expected service-account JSON or a path relative to $root.")
    }
    check(credentials["type"] == "service_account") { "GOOGLE_PLAY_KEY must be a service account." }
    val email = (credentials["client_email"] as? String)?.takeIf { it.contains('@') }
        ?: error("Service-account client_email is missing.")
    val privateKey = try {
        val pem = credentials["private_key"] as? String ?: error("Missing private_key")
        check(pem.contains("-----BEGIN PRIVATE KEY-----"))
        val der = Base64.getDecoder().decode(pem.replace(Regex("-----[^-]+-----|\\s"), ""))
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
    } catch (_: Exception) {
        error("Invalid RSA PKCS#8 private_key in GOOGLE_PLAY_KEY.")
    }
    val manifest = JsonSlurper().parse(manifestFile) as Map<*, *>
    val packageOverride = if (wear) env["GOOGLE_PLAY_WEAR_PACKAGE_NAME"] else env["GOOGLE_PLAY_PACKAGE_NAME"]
    val packageName = packageOverride ?: manifest["applicationId"] as? String
        ?: error("Missing Android applicationId.")
    check(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(packageName)) { "Invalid applicationId." }
    val track = (if (wear) env["GOOGLE_PLAY_WEAR_TRACK"] else null) ?: env["GOOGLE_PLAY_TRACK"] ?: "internal"
    check(track.isNotBlank()) { "GOOGLE_PLAY_TRACK cannot be empty." }
    val bundle = if (wear) {
        val directory = androidProjectDir.resolve("wear/build/outputs/bundle/globalRelease")
        val candidates = directory.listFiles()?.filter { it.isFile && it.extension.equals("aab", true) }.orEmpty()
        check(candidates.size == 1) { "Expected one Wear OS AAB in $directory; found ${candidates.size}." }
        candidates.single()
    } else env["GOOGLE_PLAY_AAB"]?.takeIf { it.isNotBlank() }?.let { playFile(root, it) } ?: run {
        // Same primary/fallback output directories as the global-bundle task.
        val primary = root.resolve("android/global/build/outputs/bundle/release")
        val directory = primary.takeIf { it.isDirectory }
            ?: root.resolve("android/global/build/outputs/bundle/globalRelease")
        val candidates = directory.listFiles()?.filter { it.isFile && it.extension.equals("aab", true) }.orEmpty()
        check(candidates.size == 1) { "Expected one global-bundle AAB; found ${candidates.size}. Set GOOGLE_PLAY_AAB explicitly." }
        candidates.single()
    }
    check(bundle.isFile && bundle.extension.equals("aab", true) && bundle.length() > 0) { "AAB file is missing or empty." }
    task.logger.lifecycle("AAB: {}\nPackage: {}\nTrack: {}\nStatus: draft", bundle, packageName, track)
    val dryRun = task.project.providers.gradleProperty("publishDryRun").orNull ?: "false"
    check(dryRun == "true" || dryRun == "false") { "publishDryRun must be true or false." }
    if (dryRun == "true") {
        task.logger.lifecycle("Preflight OK. No network requests were made.")
    } else {
        val publisher = GooglePlayUpload()
        publisher.authenticate(email, privateKey)
        val code = publisher.upload(bundle, packageName, track, releaseNotes, changesNotSentForReview)
        task.logger.lifecycle("Uploaded versionCode {} to {} as a draft. Publish manually in Play Console.", code, track)
    }
}

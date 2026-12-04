//version 1.1.5
// Windows: gradle windows|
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
import java.io.RandomAccessFile
import java.security.MessageDigest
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

var buildtime = java.text.SimpleDateFormat("HH:mm dd/MM/yy").format(java.util.Date())
var buildNumber = 1
var buildMajor = "1.1"
var localVersion = "$buildMajor.${buildNumber}"
val isWindows = Os.isFamily(Os.FAMILY_WINDOWS)
val BuildMess = ""

val workspaceRoot = listOf(rootDir, rootDir.parentFile)
    .firstOrNull {
        it.resolve("windows/manifest.json").isFile ||
            it.resolve("flutter/windows/manifest.json").isFile ||
            it.resolve("uwp/manifest.json").isFile
    }
    ?: rootDir
val androidProjectDir = if (workspaceRoot.resolve("android/manifest.json").isFile) workspaceRoot.resolve("android") else workspaceRoot

fun incrementAndroidVersion(androidDir: File) {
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
    val windows = System.getProperty("os.name").startsWith("Windows", true)
    val wrapper = androidDir.resolve(if (windows) "gradlew.bat" else "gradlew")
    val gradle = if (wrapper.isFile) {
        if (windows) "gradlew.bat" else "./gradlew"
    } else {
        println("Android Gradle wrapper not found; using Gradle from PATH.")
        "gradle"
    }
    val command = if (windows) listOf("cmd.exe", "/d", "/c", gradle) + args else listOf(gradle) + args
    val process = ProcessBuilder(command).directory(androidDir).redirectErrorStream(true).start()
    process.inputStream.bufferedReader().useLines { lines -> lines.forEach { println(it) } }
    check(process.waitFor() == 0) { "Android Gradle step failed: ${args.joinToString(" ")}" }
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

/*** Windows C++ / VC14: all release automation lives in this file. ***/
data class WindowsManifest(
    val file: File, val data: MutableMap<String, Any?>,
    val applicationId: String, val version: String, val build: Long
)
data class WindowsBinary(val machine: Int, val fileVersion: String, val productVersion: String)

fun windowsVersionParts(value: String): List<Int> {
    val version = value.trim()
    check(Regex("\\d+\\.\\d+\\.\\d+(\\.\\d+)?").matches(version)) { "Invalid Windows version: " + version }
    val parts = version.split('.').map { it.toIntOrNull() ?: error("Windows version component overflow.") }
    check(parts.all { it in 0..65535 }) { "Windows version exceeds the PE resource limit." }
    return parts + List(4 - parts.size) { 0 }
}

fun regularWindowsFile(file: File): File {
    val path = file.toPath().toAbsolutePath().normalize()
    check(Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path) && path.toRealPath() == path) {
        "Missing or redirected file: " + file
    }
    return file
}

fun readWindowsManifest(file: File): WindowsManifest {
    regularWindowsFile(file)
    val parsed = JsonSlurper().parse(file) as? Map<*, *> ?: error("Invalid Windows manifest.")
    val data = linkedMapOf<String, Any?>()
    parsed.forEach { (key, value) -> data[key as? String ?: error("Invalid manifest key.")] = value }
    val appId = data["applicationId"] as? String ?: error("Missing Windows applicationId.")
    val version = data["version"] as? String ?: error("Missing Windows version.")
    check(Regex("[A-Za-z0-9][A-Za-z0-9._-]+").matches(appId)) { "Invalid Windows applicationId." }
    check(version == version.trim()) { "Whitespace in Windows manifest version." }
    windowsVersionParts(version)
    val build = data["build"]?.toString()?.toLongOrNull() ?: error("Invalid Windows build.")
    check(build in 0..0xffffffffL) { "Windows build is outside uint32 range." }
    return WindowsManifest(file, data, appId, version, build)
}

fun writeWindowsText(file: File, text: String) {
    val target = file.toPath().toAbsolutePath().normalize()
    val parent = target.parent
    check(parent.toRealPath() == parent && !Files.isSymbolicLink(target)) { "Redirected generated-file path." }
    if (Files.isRegularFile(target, NOFOLLOW_LINKS) &&
        file.readText(Charsets.UTF_8).replace("\r\n", "\n") == text.replace("\r\n", "\n")) return
    val temporary = Files.createTempFile(parent, ".windows-build-", ".tmp")
    try {
        Files.write(temporary, text.toByteArray(StandardCharsets.UTF_8))
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING) }
    } finally { Files.deleteIfExists(temporary) }
}

fun generateWindowsBuildInfo(workspace: File): WindowsManifest {
    val source = workspace.resolve("windows")
    val manifest = readWindowsManifest(source.resolve("manifest.json"))
    val comment = "// Generated from manifest.json by Gradle vc-innit."
    writeWindowsText(source.resolve("BuildInfo.h"), listOf(
        "#pragma once", comment, "namespace BuildInfo {",
        "static const wchar_t* const ApplicationId = L\"" + manifest.applicationId + "\";",
        "static const wchar_t* const Version = L\"" + manifest.version + "\";",
        "static const unsigned long Build = " + manifest.build + ";", "}", ""
    ).joinToString("\n"))
    writeWindowsText(source.resolve("BuildInfo.rc.h"), listOf(
        comment,
        "#define APP_FILE_VERSION " + windowsVersionParts(manifest.version).joinToString(","),
        "#define APP_VERSION_TEXT \"" + manifest.version + "\\0\"", ""
    ).joinToString("\n"))
    return manifest
}

fun cleanWindowsDist(workspace: File): File {
    val root = workspaceRoot.toPath().toRealPath()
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

fun incrementWindowsManifest(workspace: File): WindowsManifest {
    val manifest = readWindowsManifest(workspace.resolve("windows/manifest.json"))
    val parts = manifest.version.split('.').map { it.toInt() }.toMutableList()
    check(parts.last() < 65535 && manifest.build < 0xffffffffL) { "Windows version/build cannot be incremented." }
    parts[parts.lastIndex]++
    manifest.data["version"] = parts.joinToString(".")
    manifest.data["build"] = manifest.build + 1
    val now = Instant.now().toString()
    manifest.data["time"] = now
    if (manifest.data.containsKey("updatedAt")) manifest.data["updatedAt"] = now
    writeWindowsText(manifest.file, groovy.json.JsonBuilder(manifest.data).toPrettyString() + "\n")
    println("Windows version: " + manifest.version + " -> " + manifest.data["version"])
    return readWindowsManifest(manifest.file)
}

fun findWindowsInnoCompiler(override: String?): File {
    val candidates = mutableListOf<File>()
    if (override != null) {
        check(override.isNotBlank()) { "innoCompiler must be a file path." }
        return regularWindowsFile(File(override).absoluteFile)
    }
    for (key in listOf("ProgramFiles(x86)", "ProgramFiles")) {
        System.getenv(key)?.let { candidates.add(File(it, "Inno Setup 6/ISCC.exe")) }
    }
    System.getenv("PATH")?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.forEach {
        candidates.add(File(it.trim('"'), "ISCC.exe"))
    }
    return candidates.firstOrNull { it.isFile } ?: error("Install Inno Setup 6.3+ or set -PinnoCompiler=<ISCC.exe>.")
}

fun runWindowsTool(workspace: File, command: List<String>, description: String) {
    val process = ProcessBuilder(command).directory(workspace).redirectErrorStream(true).start()
    process.inputStream.bufferedReader().useLines { lines -> lines.forEach { println(it) } }
    check(process.waitFor() == 0) { description + " failed. Deployment was not started." }
}

// Read the PE version resource directly: no PowerShell, DLL loading or EXE execution.
fun readWindowsBinary(file: File): WindowsBinary {
    regularWindowsFile(file)
    RandomAccessFile(file, "r").use { input ->
        fun bounds(offset: Long, size: Long) {
            check(offset >= 0 && size >= 0 && offset <= input.length() - size) { "Invalid PE bounds: " + file.name }
        }
        fun u16(offset: Long): Int {
            bounds(offset, 2); input.seek(offset)
            return input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
        }
        fun u32(offset: Long): Long = u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)
        check(u16(0) == 0x5a4d) { "Missing MZ signature: " + file.name }
        val pe = u32(0x3c)
        check(u32(pe) == 0x4550L) { "Missing PE signature: " + file.name }
        val machine = u16(pe + 4)
        val sectionCount = u16(pe + 6)
        val optionalSize = u16(pe + 20)
        check(sectionCount in 1..96) { "Invalid PE section count." }
        val optional = pe + 24
        val directories = when (u16(optional)) {
            0x10b -> optional + 96
            0x20b -> optional + 112
            else -> error("Unsupported PE optional header.")
        }
        check(directories + 24 <= optional + optionalSize) { "Missing PE resource directory." }
        val resourceRva = u32(directories + 16)
        val resourceSize = u32(directories + 20)
        check(resourceRva > 0 && resourceSize >= 16) { "EXE has no resources: " + file.name }
        data class Section(val virtualAddress: Long, val rawSize: Long, val rawPointer: Long)
        val sections = (0 until sectionCount).map { index ->
            val offset = optional + optionalSize + index * 40L
            bounds(offset, 40)
            Section(u32(offset + 12), u32(offset + 16), u32(offset + 20))
        }
        fun rvaOffset(rva: Long): Long {
            val section = sections.firstOrNull { rva >= it.virtualAddress && rva - it.virtualAddress < it.rawSize }
                ?: error("Resource RVA is outside PE sections.")
            val offset = section.rawPointer + rva - section.virtualAddress
            bounds(offset, 1); return offset
        }
        val resourceBase = rvaOffset(resourceRva)
        fun directory(relative: Long): List<Pair<Long, Long>> {
            check(relative >= 0 && relative <= resourceSize - 16) { "Invalid resource directory offset." }
            val offset = resourceBase + relative
            val count = u16(offset + 12) + u16(offset + 14)
            check(count in 1..512 && relative + 16 + count * 8L <= resourceSize) { "Invalid resource directory size." }
            return (0 until count).map { index ->
                val item = offset + 16 + index * 8L
                u32(item) to u32(item + 4)
            }
        }
        fun resourceData(entry: Long, depth: Int): Pair<Long, Long> {
            check(depth <= 4) { "Resource tree is too deep." }
            val relative = entry and 0x7fffffffL
            if ((entry and 0x80000000L) != 0L) return resourceData(directory(relative).first().second, depth + 1)
            check(relative <= resourceSize - 16) { "Invalid resource data offset." }
            val offset = resourceBase + relative
            val data = rvaOffset(u32(offset))
            val size = u32(offset + 4)
            check(size in 6..1048576L) { "Invalid version resource length." }
            bounds(data, size); return data to size
        }
        val type = directory(0).firstOrNull { it.first == 16L } ?: error("EXE has no version resource: " + file.name)
        val (data, size) = resourceData(type.second, 0)
        val rootLength = u16(data).toLong()
        check(rootLength in 6..size && u16(data + 2) >= 52) { "Invalid VS_VERSIONINFO." }
        var cursor = data + 6
        val key = StringBuilder()
        while (true) {
            check(cursor + 2 <= data + rootLength && key.length <= 64) { "Invalid version resource key." }
            val character = u16(cursor); cursor += 2
            if (character == 0) break
            key.append(character.toChar())
        }
        check(key.toString() == "VS_VERSION_INFO") { "Unexpected version resource key." }
        val value = (cursor + 3) and -4L
        check(value + 52 <= data + rootLength && u32(value) == 0xfeef04bdL) { "Invalid fixed version info." }
        fun version(ms: Long, ls: Long): String = listOf(
            (ms ushr 16).toInt(), (ms and 0xffffL).toInt(), (ls ushr 16).toInt(), (ls and 0xffffL).toInt()
        ).joinToString(".")
        return WindowsBinary(machine, version(u32(value + 8), u32(value + 12)), version(u32(value + 16), u32(value + 20)))
    }
}

fun assertWindowsVersion(binary: WindowsBinary, expected: String) {
    val version = windowsVersionParts(expected)
    check(windowsVersionParts(binary.fileVersion) == version && windowsVersionParts(binary.productVersion) == version) {
        "Binary/Setup version differs from manifest: " + expected
    }
}

fun windowsSha256(file: File): String {
    regularWindowsFile(file)
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

fun verifyWindowsDistribution(workspace: File): File {
    val root = workspaceRoot.toPath().toRealPath()
    val dist = root.resolve("dist")
    check(Files.isDirectory(dist, NOFOLLOW_LINKS) && dist.toRealPath() == dist) { "Missing or redirected dist." }
    val source = readWindowsManifest(workspace.resolve("windows/manifest.json"))
    val staged = readWindowsManifest(dist.resolve("manifest.json").toFile())
    regularWindowsFile(dist.resolve("release.json").toFile())
    val release = JsonSlurper().parse(dist.resolve("release.json").toFile()) as? Map<*, *> ?: error("Invalid Windows release receipt.")
    check(staged.applicationId == source.applicationId && staged.version == source.version && staged.build == source.build &&
        release["applicationId"] == source.applicationId && release["version"] == source.version &&
        release["build"]?.toString()?.toLongOrNull() == source.build) { "dist identity differs from the Windows manifest." }
    val filename = source.applicationId + "-" + source.version + ".exe"
    check(release["package"] == filename) { "Unexpected Windows package filename." }
    val setup = regularWindowsFile(dist.resolve(filename).toFile())
    check(setup.length() in 1..(1024L * 1024 * 1024)) { "Invalid Windows Setup size." }
    assertWindowsVersion(readWindowsBinary(setup), source.version)
    for (field in listOf("x86Version", "x64Version", "setupVersion")) {
        check(windowsVersionParts(release[field] as? String ?: error("Missing release version: " + field)) == windowsVersionParts(source.version)) {
            "Release binary/Setup version mismatch."
        }
    }
    check(windowsSha256(setup).equals(release["sha256"] as? String, true)) { "Setup SHA-256 differs from the verified build." }
    println("Verified manifest, x86, x64 and Setup version " + source.version + ": " + filename)
    return setup
}

fun buildWindowsDistribution(workspace: File, compilerOverride: String?, increment: Boolean) {
    check(System.getProperty("os.name").startsWith("Windows", true)) { "Windows packaging requires Windows." }
    val source = workspace.resolve("windows")
    val original = readWindowsManifest(source.resolve("manifest.json"))
    if (increment) check(original.version.split('.').last().toInt() < 65535 && original.build < 0xffffffffL) { "Windows version cannot be incremented." }
    val msbuild = findMsbuild2015()
    val compiler = findWindowsInnoCompiler(compilerOverride)
    regularWindowsFile(source.resolve("RemoteKeys.vcxproj"))
    val installer = regularWindowsFile(source.resolve("installer/RemoteKeys.iss"))
    regularWindowsFile(source.resolve("installer/Vietnamese.isl"))

    println("[1/5] Cleaning " + workspace.resolve("dist"))
    val dist = cleanWindowsDist(workspace)
    val manifest = if (increment) incrementWindowsManifest(workspace) else original
    println("[2/5] Generating C++ version " + manifest.version)
    generateWindowsBuildInfo(workspace)
    println("[3/5] Building Release Win32 and x64 with VC14")
    for (platform in listOf("Win32", "x64")) {
        // The pre-build event uses vc-innit for direct Visual Studio builds.
        // Skip that nested Gradle invocation when this task already generated the headers.
        runWindowsTool(workspace, listOf(msbuild.absolutePath, source.resolve("RemoteKeys.vcxproj").absolutePath,
            "/p:Configuration=Release", "/p:Platform=" + platform, "/p:RemoteKeysVersionGenerated=true", "/v:minimal", "/nologo"), "VC14 " + platform)
    }
    val x86 = readWindowsBinary(source.resolve("Release/RemoteKeys.exe"))
    val x64 = readWindowsBinary(source.resolve("x64/Release/RemoteKeys.exe"))
    check(x86.machine == 0x14c && x64.machine == 0x8664) { "Wrong x86/x64 payload architecture." }
    assertWindowsVersion(x86, manifest.version); assertWindowsVersion(x64, manifest.version)
    val filename = manifest.applicationId + "-" + manifest.version + ".exe"
    println("[4/5] Creating common Inno Setup bundle " + filename)
    runWindowsTool(workspace, listOf(compiler.absolutePath, "/DAppVersion=" + manifest.version, "/O" + dist.absolutePath,
        "/F" + manifest.applicationId + "-" + manifest.version, installer.absolutePath), "Inno Setup")
    val setup = regularWindowsFile(dist.resolve(filename))
    val setupBinary = readWindowsBinary(setup)
    assertWindowsVersion(setupBinary, manifest.version)
    writeWindowsText(dist.resolve("manifest.json"), manifest.file.readText(Charsets.UTF_8))
    val receipt = linkedMapOf<String, Any>(
        "applicationId" to manifest.applicationId, "version" to manifest.version, "build" to manifest.build,
        "package" to filename, "sha256" to windowsSha256(setup),
        "x86Version" to x86.productVersion, "x64Version" to x64.productVersion, "setupVersion" to setupBinary.productVersion
    )
    writeWindowsText(dist.resolve("release.json"), groovy.json.JsonBuilder(receipt).toPrettyString() + "\n")
    println("[5/5] Verifying distribution")
    verifyWindowsDistribution(workspace)
}

fun windowsDeployToken(workspace: File): String {
    val file = workspace.resolve("deploy/exe.txt")
    check(file.isFile) { "Missing deploy/exe.txt." }
    return file.readText(Charsets.UTF_8).trim().also { check(it.isNotEmpty()) { "deploy/exe.txt is empty." } }
}

data class WindowsDeployPackage(val manifest: WindowsManifest, val setup: File)

fun resolveWindowsDeployPackage(workspace: File): WindowsDeployPackage {
    val manifest = readWindowsManifest(workspace.resolve("windows/manifest.json"))
    val setup = verifyWindowsDistribution(workspace)
    logger.lifecycle("Verified Windows installer: {} (version {}, build {})", setup, manifest.version, manifest.build)
    return WindowsDeployPackage(manifest, setup)
}

fun deployWindowsDistribution(workspace: File, artifact: WindowsDeployPackage = resolveWindowsDeployPackage(workspace)) {
    val token = windowsDeployToken(workspace)
    val setup = artifact.setup
    val manifest = artifact.manifest
    println("Deploying verified Windows bundle: " + setup.name)
    uploadVnappsPackage(VnappsUpload(setup, token,
        "https://apps.vnapps.com/update/" + manifest.applicationId + "/details/update"), manifest.applicationId)
}

fun deployLegacyWindowsDistribution(workspace: File) {
    val token = windowsDeployToken(workspace)
    val setup = verifyWindowsDistribution(workspace)
    val manifest = readWindowsManifest(workspace.resolve("windows/manifest.json"))
    println("Deploying verified Windows bundle: " + setup.name)
    uploadVnappsPackage(VnappsUpload(setup, token,
        "https://apps.vnapps.com/update/" + manifest.applicationId + "/details/update"), manifest.applicationId)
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
    description = "Clean Wear OS, increment the Android version, and create its global bundle."
    doLast {
        val androidDir = androidProjectDir
        check(androidDir.resolve("wear").isDirectory) { "Wear OS module not found: ${androidDir.resolve("wear")}" }
        runAndroidGradle(androidDir, ":wear:clean", "--no-daemon", "--console=plain")
        incrementAndroidVersion(androidDir)
        runAndroidGradle(androidDir, ":wear:bundleGlobal", "--no-daemon", "--console=plain")
        val output = androidDir.resolve("wear/build/outputs/bundle/globalRelease")
        check(output.isDirectory) { "Wear OS bundle directory not found: $output" }
        logger.lifecycle("Wear OS bundle directory: {}", output)
        if (isWindows) ProcessBuilder("explorer.exe", output.absolutePath).start()
    }
}

tasks.register("global-bundle") {
    group = "distribution"
    description = "Clean the global module, increment the Android version, and create its release bundle."
    doLast {
        val androidDir = androidProjectDir
        check(androidDir.resolve("global").isDirectory) { "Global module not found: ${androidDir.resolve("global")}" }
        runAndroidGradle(androidDir, ":global:clean", "--no-daemon", "--console=plain")
        incrementAndroidVersion(androidDir)
        runAndroidGradle(androidDir, ":global:bundleRelease", "--no-daemon", "--console=plain")
        var output = androidDir.resolve("global/build/outputs/bundle/release")
        if(!output.isDirectory) {
            output = androidDir.resolve("global/build/outputs/bundle/globalRelease")
        }
        if (isWindows) ProcessBuilder("explorer.exe", output.absolutePath).start()
    }
}

tasks.register("buildUwp") {
    group = "distribution"
    description = "Build the UWP sideload package, create its ZIP, and stage both files in AppPackages."
    doLast {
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

tasks.register("vc-innit") {
    group = "distribution"
    description = "Generate the C++ and RC version headers from the current Windows manifest without incrementing."
    doLast { generateWindowsBuildInfo(workspaceRoot) }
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


tasks.register("windows-version") {
    group = "distribution"
    description = "Compatibility alias for vc-innit."
    dependsOn("vc-innit")
}

tasks.register("windows-verify") {
    group = "distribution"
    description = "Verify the current root dist installer against windows/manifest.json without rebuilding or uploading."
    doLast {
        if (workspaceRoot.resolve("windows/manifest.json").isFile) resolveWindowsDeployPackage(workspaceRoot)
        else verifyWindowsDistribution(workspaceRoot)
    }
}

var windowsUploadedInThisRun = false

val windowsDir = workspaceRoot.resolve("windows")

val windowsProjectBuild = listOf("build.gradle.kts", "gradle.build.kts")
    .map { windowsDir.resolve(it) }.firstOrNull { it.isFile }

val windowsProjectBuildTask = tasks.register<GradleBuild>("windowsProjectBuild") {
    onlyIf { windowsProjectBuild != null }
    doFirst {
        val projectBuild = windowsProjectBuild ?: error("Windows project build not found.")
        regularWindowsFile(projectBuild)
        dir = windowsDir
        if (projectBuild.name != "build.gradle.kts") buildFile = projectBuild
        tasks = listOf("build")
    }
}

val windowsProjectSetupTask = tasks.register<GradleBuild>("windowsProjectSetup") {
    onlyIf { windowsProjectBuild != null }
    doFirst {
        val projectBuild = windowsProjectBuild ?: error("Windows project build not found.")
        regularWindowsFile(projectBuild)
        dir = windowsDir
        if (projectBuild.name != "build.gradle.kts") buildFile = projectBuild
        tasks = listOf("windows-setup")
    }
}

tasks.register("windows-setup") {
    group = "distribution"
    description = "Build and verify the current Windows installer without incrementing or deploying."
    if (windowsProjectBuild != null) dependsOn(windowsProjectSetupTask)
    else doLast { buildWindowsDistribution(workspaceRoot, providers.gradleProperty("innoCompiler").orNull, false) }
    if (windowsProjectBuild != null) doLast { resolveWindowsDeployPackage(workspaceRoot) }
}

val windowsTask = tasks.register("windows") {
    group = "distribution"
    description = "Build the Windows project, verify its installer, then deploy using deploy/exe.txt."
    dependsOn(windowsProjectBuildTask)
    doLast {
        val buildOnly = providers.gradleProperty("windowsBuildOnly").orNull?.let {
            check(it == "true" || it == "false") { "windowsBuildOnly must be true or false." }
            it.toBoolean()
        } ?: false
        if (windowsProjectBuild == null) {
            if (!buildOnly) windowsDeployToken(workspaceRoot)
            buildWindowsDistribution(workspaceRoot, providers.gradleProperty("innoCompiler").orNull, true)
            if (buildOnly) logger.lifecycle("Build-only verification requested; Windows deployment skipped.")
            else {
                deployLegacyWindowsDistribution(workspaceRoot)
                windowsUploadedInThisRun = true
            }
        } else {
            val artifact = resolveWindowsDeployPackage(workspaceRoot)
            if (buildOnly) logger.lifecycle("Build-only verification requested; Windows deployment skipped.")
            else {
                deployWindowsDistribution(workspaceRoot, artifact)
                windowsUploadedInThisRun = true
            }
        }
    }
}

tasks.register("deploy") {
    group = "distribution"
    description = "Retry upload of existing verified Windows dist without incrementing or rebuilding."
    mustRunAfter(windowsTask)
    doLast {
        if (windowsUploadedInThisRun) logger.lifecycle("Windows bundle was already deployed by the windows task.")
        else if (windowsProjectBuild == null) deployLegacyWindowsDistribution(workspaceRoot)
        else deployWindowsDistribution(workspaceRoot)
    }
}

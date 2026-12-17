package dev.jason.gboardpatches.patches.gboard.features.webclipboard

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

class GboardWebClipboardRuntimePreservationTest {
    private val repositoryRoot = repositoryRoot()

    @Test
    fun reviewed1853RuntimePermissionFixAndUnchangedPortalAssetsRemainPinned() {
        assertEquals(
            RUNTIME_JAVA_SHA256,
            treeDigest("extensions/extension/src/main/java/dev/jason/gboardpatches/extension/webclipboard"),
        )
        assertEquals(
            PORTAL_ASSETS_SHA256,
            treeDigest("patches/src/main/resources/web-clipboard-assets"),
        )
        assertEquals(
            RESOURCE_SHA256,
            treeDigest("patches/src/main/resources/web-clipboard-res"),
        )
        assertEquals(
            NON_CAPTURE_PATCHES_SHA256,
            filesDigest(
                listOf(
                    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/shared/" +
                        "GboardManifestXmlUtils.kt",
                    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/" +
                        "webclipboard/GboardWebClipboardAssetsPatch.kt",
                    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/" +
                        "webclipboard/GboardWebClipboardFeatureMarkerPatch.kt",
                    "patches/src/main/kotlin/dev/jason/gboardpatches/patches/gboard/features/" +
                        "webclipboard/GboardWebClipboardManifestPatch.kt",
                ),
            ),
        )
        assertEquals(
            SETTINGS_RUNTIME_SHA256,
            filesDigest(
                listOf(
                    "extensions/extension/src/main/java/dev/jason/gboardpatches/extension/" +
                        "clipboard/settings/GboardWebClipboardSettingsFeature.java",
                ),
            ),
        )
    }

    private fun treeDigest(relativeRoot: String): String {
        val root = repositoryRoot.resolve(relativeRoot)
        val files = Files.walk(root).use { paths ->
            paths.filter(Files::isRegularFile)
                .map { repositoryRoot.relativize(it).toString().replace('\\', '/') }
                .sorted()
                .toList()
        }
        return filesDigest(files)
    }

    private fun filesDigest(relativePaths: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        relativePaths.sorted().forEach { relativePath ->
            digest.update(relativePath.replace('\\', '/').toByteArray(StandardCharsets.UTF_8))
            digest.update(byteArrayOf(0))
            digest.update(normalizedContent(repositoryRoot.resolve(relativePath)))
            digest.update(byteArrayOf(0))
        }
        return digest.digest().joinToString("") { value -> "%02X".format(value) }
    }

    private fun normalizedContent(path: Path): ByteArray {
        val bytes = Files.readAllBytes(path)
        if (path.fileName.toString().substringAfterLast('.', "") !in TEXT_EXTENSIONS) {
            return bytes
        }
        return String(bytes, StandardCharsets.UTF_8)
            .replace("\r\n", "\n")
            .toByteArray(StandardCharsets.UTF_8)
    }

    private fun repositoryRoot(): Path {
        val workingDirectory = Path.of("").toAbsolutePath().normalize()
        return generateSequence(workingDirectory) { it.parent }
            .firstOrNull { candidate ->
                Files.isRegularFile(candidate.resolve("settings.gradle.kts")) &&
                    Files.isDirectory(candidate.resolve("extensions"))
            }
            ?: error("Could not locate repository root from $workingDirectory")
    }

    private companion object {
        // Includes GboardNativePasteChipBridge and direct SSE chip_sync handling without touching system clipboard.
        const val RUNTIME_JAVA_SHA256 =
            "2B81216F2F4B4A4E80EB5D1149E6F3B20D01DAA30E55A4FD118C61A7F94BDFE8"
        const val PORTAL_ASSETS_SHA256 =
            "3147017DAFD4EAD595D833C0746A0E0636ACD0CFC55990AF0663E8C9830146A0"
        const val RESOURCE_SHA256 =
            "1B00DBAC96C4A8C8F4DC2D8DFB3471C58606171717936E0231AF94C26146AED8"
        // Registers U32HubPairingActivity with u32clip://pair intent-filter.
        const val NON_CAPTURE_PATCHES_SHA256 =
            "45D0A135F8B59ADAEB074379E04DACBBB794F0219854F56CEDE9E8ED45586AF6"
        // Updated Clipboard Sync entry resources and zero-jargon copy.
        const val SETTINGS_RUNTIME_SHA256 =
            "1279604F40F8CF30F3A69D0D6A52676B37C0BCCDC08DBE7D1E7CC3F3E56D12AE"
        val TEXT_EXTENSIONS = setOf(
            "css", "html", "java", "js", "json", "kt", "svg", "txt", "xml",
        )
    }
}

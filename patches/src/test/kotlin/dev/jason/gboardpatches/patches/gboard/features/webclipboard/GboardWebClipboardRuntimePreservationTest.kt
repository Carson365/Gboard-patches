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
        // Includes WebClipboardPreferences.applyPairingBundle for 1-paste u32clip:// pairing.
        const val RUNTIME_JAVA_SHA256 =
            "415E09A46B2587AFD610BB937D401C43942E47912562865250EC0785690E58EF"
        const val PORTAL_ASSETS_SHA256 =
            "3147017DAFD4EAD595D833C0746A0E0636ACD0CFC55990AF0663E8C9830146A0"
        const val RESOURCE_SHA256 =
            "1B00DBAC96C4A8C8F4DC2D8DFB3471C58606171717936E0231AF94C26146AED8"
        const val NON_CAPTURE_PATCHES_SHA256 =
            "B668F5E6793D9E426FE89F86DC9CAB54A16CEFE70022FDF382A2C3B6628B41CE"
        // Updated fallback copy in GboardWebClipboardSettingsFeature for u32.top Hub Sync.
        const val SETTINGS_RUNTIME_SHA256 =
            "137CC4A0DAD7489D52303C66C4DC35D9A5A2385975ECBB047BC45D6725989570"
        val TEXT_EXTENSIONS = setOf(
            "css", "html", "java", "js", "json", "kt", "svg", "txt", "xml",
        )
    }
}

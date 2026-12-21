/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 *
 * Original hard forked code:
 * https://github.com/Jman-Github/Universal-ReVanced-Manager/blob/597b3173a004f5a9aae54326046dd7fd4c5b7777/app/src/main/java/app/revanced/manager/patcher/patch/PatchBundle.kt
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.manager.patcher.patch

import android.os.Build
import android.os.Parcelable
import app.morphe.manager.BuildConfig
import app.morphe.patcher.patch.compareVersions
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchBundleManifest
import app.morphe.patcher.patch.loadPatchesFromDex
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import java.io.File
import java.util.zip.ZipFile

@Parcelize
data class PatchBundle(val patchesJar: String) : Parcelable {
    /** On older Android releases JarFile can omit custom attributes. Unfold them from the raw entry. */
    @IgnoredOnParcel
    private val rawManifestAttributes: Map<String, String> by lazy {
        runCatching {
            ZipFile(patchesJar).use { zip ->
                val entry = zip.getEntry("META-INF/MANIFEST.MF")
                    ?: return@use emptyMap<String, String>()
                zip.getInputStream(entry).bufferedReader().useLines { lines ->
                    val unfolded = mutableListOf<String>()
                    lines.takeWhile { it.isNotEmpty() }.forEach { line ->
                        when {
                            line.startsWith(" ") && unfolded.isNotEmpty() -> {
                                val last = unfolded.lastIndex
                                unfolded[last] = unfolded[last] + line.drop(1)
                            }
                            else -> unfolded += line
                        }
                    }
                    unfolded.mapNotNull { line ->
                        val separator = line.indexOf(':')
                        if (separator <= 0) {
                            null
                        } else {
                            line.substring(0, separator).trim().lowercase() to
                                line.substring(separator + 1).trim().ifBlank { return@mapNotNull null }
                        }
                    }.toMap()
                }
            }
        }.getOrDefault(emptyMap())
    }

    @IgnoredOnParcel
    val manifest by lazy {
        val parsed = PatchBundleManifest.of(File(patchesJar))
        if (parsed == null && rawManifestAttributes.isEmpty()) return@lazy null
        val required = parsed?.patcherVersion ?: rawManifestAttributes["patcher-version"]
        ManifestAttributes(
            name = parsed?.name ?: rawManifestAttributes["name"],
            version = parsed?.version ?: rawManifestAttributes["version"],
            patcherVersion = required,
            needsUpgrade = parsed?.requiresNewerPatcher() == true ||
                (required != null && compareVersions(required, BuildConfig.PATCHER_VERSION) > 0)
        )
    }

    data class ManifestAttributes(
        val name: String?,
        val version: String?,
        val patcherVersion: String?,
        private val needsUpgrade: Boolean
    ) {
        fun requiresNewerPatcher() = needsUpgrade
    }

    object Loader {
        /** Every patch [bundle] declares, read from its dex into this process. */
        fun patches(bundle: PatchBundle): Collection<Patch> {
            val jarFile = File(bundle.patchesJar)
            requireDex(jarFile)
            val patchFiles = runCatching {
                loadPatchesFromDex(
                    setOf(jarFile),
                    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.O) {
                        null
                    } else {
                        // Must pass in any directory that exists.
                        // Directory is ignored with Android 8.0+, but is required
                        // for Android 8.0 otherwise NPE occurs.
                        jarFile.parentFile
                    }
                ).byPatchesFile
            }.getOrElse { error ->
                throw IllegalStateException("Patch bundle is corrupted or incomplete", error)
            }
            val entry = patchFiles.entries.singleOrNull()
                ?: throw IllegalStateException("Unexpected patch bundle load result for ${bundle.patchesJar}")

            return entry.value
        }

        private fun metadataFor(bundle: PatchBundle) = patches(bundle).map(::PatchInfo)

        fun metadata(bundles: Iterable<PatchBundle>) =
            bundles.associateWith(::metadataFor)

        fun metadata(bundle: PatchBundle) = metadataFor(bundle)
    }

    companion object {
        /**
         * Throws [PatchBundleIncompleteException] unless [jar] holds the dex its patches load from.
         * ART loads no class files, so a bundle built without dex cannot even list its patches here.
         */
        fun requireDex(jar: File) {
            // Only the central directory is read, the dex itself is not
            val dexSizes = ZipFile(jar).use { zip ->
                zip.entries().asSequence()
                    .filter { it.name.endsWith(".dex", ignoreCase = true) }
                    .map { it.size }
                    .toList()
            }
            val problem = when {
                dexSizes.isEmpty() -> "Patch bundle is missing dex entries"
                dexSizes.any { it <= 0L } -> "Patch bundle contains empty dex entries"
                else -> return
            }
            throw PatchBundleIncompleteException(problem)
        }
    }
}

/** A bundle built without what its patches load from here, which no retry of the same file fixes. */
class PatchBundleIncompleteException(message: String) : IllegalStateException(message)

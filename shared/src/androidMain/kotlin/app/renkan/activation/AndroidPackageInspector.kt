package app.renkan.activation

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import app.renkan.catalog.PackageFormat
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads package files with Android's own parser, which checks their signature. [PackageArchive] makes
 * sure beforehand that this signature covers the whole file. The certificates are asked for in both
 * ways Android offers, because some versions check a file only for the older one.
 */
class AndroidPackageInspector(private val packages: PackageManager) : PackageInspector {

    override suspend fun inspect(file: Path): InspectedPackage? = withContext(Dispatchers.IO) {
        if (!PackageArchive.mayBeParsed(file)) return@withContext null
        val info = packages.getPackageArchiveInfo(file.toString(), FLAGS) ?: return@withContext null
        info.manifest().describe(info.signers().mapTo(mutableSetOf()) { it.digest() }, digestOf(file), PackageFormat.Apk)
            ?.let { it.copy(usesRuntime = it.packageName != RuntimePackage.NAME && PackageArchive.codeContains(file, RuntimePackage.REGISTRATION)) }
    }

    private fun PackageInfo.manifest(): PackageManifest {
        val declared = applicationInfo?.metaData
        return PackageManifest(
            packageName = packageName,
            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else @Suppress("DEPRECATION") versionCode.toLong(),
            versionName = versionName,
            features = reqFeatures.orEmpty().mapNotNullTo(mutableSetOf()) { it.name },
            // Only the untyped getter returns every value as it was declared.
            metadata = declared?.keySet().orEmpty().associateWith { @Suppress("DEPRECATION") declared?.get(it) },
        )
    }

    private fun PackageInfo.signers(): List<Signature> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            signingInfo?.apkContentsSigners.orEmpty().toList()
        } else {
            @Suppress("DEPRECATION")
            signatures.orEmpty().toList()
        }

    private fun Signature.digest(): Sha256 = MessageDigest.getInstance("SHA-256").apply { update(toByteArray()) }.result()

    private companion object {
        @Suppress("DEPRECATION")
        val FLAGS = PackageManager.GET_META_DATA or PackageManager.GET_CONFIGURATIONS or PackageManager.GET_SIGNATURES or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0
    }
}

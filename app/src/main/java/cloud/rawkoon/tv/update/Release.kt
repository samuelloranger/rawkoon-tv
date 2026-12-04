package cloud.rawkoon.tv.update

import org.json.JSONArray
import org.json.JSONObject

/**
 * A published release: its version, the APK built for this device's ABI and the SHA-256 file that
 * vouches for it. [size] is the APK's byte count, for download progress (0 when GitHub gave none).
 */
class Release(val version: String, val apkName: String, val apkUrl: String, val checksumUrl: String, val size: Long) {
    /** Downloads only ever come over https. */
    private val secure: Boolean get() = apkUrl.startsWith("https://") && checksumUrl.startsWith("https://")

    fun serialize(): String = JSONObject()
        .put("version", version).put("name", apkName).put("apk", apkUrl).put("sha256", checksumUrl).put("size", size)
        .toString()

    companion object {
        /** The universal APK, and the fallback for an ABI the release has no split for. */
        const val UNIVERSAL_APK = "RawkoonTV.apk"

        /** `RawkoonTV-arm64-v8a.apk`: the names the first RawkoonTV's updater looks for as well. */
        fun apkNameFor(abi: String) = "RawkoonTV-$abi.apk"

        /**
         * The asset to install: the first of the device's ABIs (most preferred first) the release
         * has an APK for, else the universal one; null when neither is attached.
         */
        fun pickApk(assetNames: Set<String>, abis: List<String>): String? =
            abis.map(::apkNameFor).firstOrNull { it in assetNames } ?: UNIVERSAL_APK.takeIf { it in assetNames }

        /** True when [text] is a release object at all; HTML or garbage is a bad reply, not "no update". */
        fun isGitHubRelease(text: String): Boolean = runCatching { JSONObject(text).getString("tag_name") }.isSuccess

        /** True when [text] is a `/releases` answer at all: a JSON list. A rate-limit page or garbage is not. */
        fun isGitHubReleaseList(text: String): Boolean = runCatching { JSONArray(text).length() }.isSuccess

        /**
         * GitHub's release JSON, or null for drafts and for releases missing the APK or its checksum:
         * without a checksum there is nothing to verify, so nothing to offer. A pre-release is only
         * offered when [allowPrerelease], which the beta channel asks for.
         */
        fun fromGitHub(text: String, abis: List<String>, allowPrerelease: Boolean = false): Release? =
            runCatching { JSONObject(text) }.getOrNull()?.let { fromJson(it, abis, allowPrerelease) }

        /**
         * The first release of a `/releases` list answer ([text]) that [fromGitHub] would accept, in
         * GitHub's order (newest first), so the beta channel takes the newest pre-release; null when
         * the list has none or [text] isn't a list.
         */
        fun fromGitHubList(text: String, abis: List<String>, allowPrerelease: Boolean): Release? {
            val list = runCatching { JSONArray(text) }.getOrNull() ?: return null
            for (i in 0 until list.length()) {
                val json = list.optJSONObject(i) ?: continue
                fromJson(json, abis, allowPrerelease)?.let { return it }
            }
            return null
        }

        private fun fromJson(json: JSONObject, abis: List<String>, allowPrerelease: Boolean): Release? {
            return try {
                if (json.optBoolean("draft") || (json.optBoolean("prerelease") && !allowPrerelease)) return null
                val tag = json.getString("tag_name")
                val assets = json.getJSONArray("assets")
                val byName = (0 until assets.length()).map { assets.getJSONObject(it) }.associateBy { it.getString("name") }
                val apkName = pickApk(byName.keys, abis) ?: return null
                val checksum = byName["$apkName.sha256"] ?: return null
                val apk = byName.getValue(apkName)
                Release(
                    tag.removePrefix("v"), apkName,
                    apk.getString("browser_download_url"), checksum.getString("browser_download_url"), apk.optLong("size", 0L),
                ).takeIf { it.secure }
            } catch (e: Exception) {
                null
            }
        }

        fun parse(text: String): Release? {
            return try {
                val json = JSONObject(text)
                Release(
                    json.getString("version"), json.getString("name"), json.getString("apk"),
                    json.getString("sha256"), json.optLong("size", 0L),
                ).takeIf { it.secure }
            } catch (e: Exception) {
                null
            }
        }
    }
}

package io.nekohasekai.sagernet.utils

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.KryoConverters
import io.nekohasekai.sagernet.ktx.Logs
import libcore.Libcore
import moe.matsuri.nb4a.utils.Util
import org.json.JSONObject
import java.io.File

object GeoAssets {

    private val assetNames = arrayOf("geoip.db", "geosite.db")
    private const val PROVIDER_FILE = "geo_provider.txt"
    private const val DEFAULT_PROVIDER = 0 // SagerNet official (bundled in APK)
    private const val MIGRATION_FILE = "geo_migrated.txt"

    private data class RuleAssetsProvider(
        val repoByFileName: Map<String, String>
    ) {
        constructor(
            geoipRepo: String,
            geositeRepo: String = geoipRepo,
        ) : this(
            mapOf(
                "geoip.db" to geoipRepo,
                "geosite.db" to geositeRepo,
            )
        )
    }

    private val rulesProviders = listOf(
        RuleAssetsProvider(
            "SagerNet/sing-geoip",
            "SagerNet/sing-geosite",
        ),
        RuleAssetsProvider(
            "soffchen/sing-geoip",
            "soffchen/sing-geosite",
        ),
        RuleAssetsProvider(
            "Chocolate4U/Iran-sing-box-rules"
        ),
        RuleAssetsProvider(
            "savely-krasovsky/antizapret-sing-box"
        ),
    )

    /**
     * Migrate existing Yggdrasil profiles: replace "geosite:ru" with "geosite:category-ru".
     * Runs once (tracked by MIGRATION_FILE).
     */
    private fun migrateGeositeRu() {
        val assetsDir = SagerNet.application.externalAssets
        val migrationFile = File(assetsDir, MIGRATION_FILE)
        val currentVersion = 1
        val storedVersion = if (migrationFile.exists()) {
            migrationFile.readText().trim().toIntOrNull() ?: 0
        } else 0

        if (storedVersion >= currentVersion) return

        try {
            val dao = SagerDatabase.proxyDao
            val yggProxies = dao.getAll().filter { it.type == ProxyEntity.TYPE_YGGDRASIL }
            for (proxy in yggProxies) {
                proxy.requireBean()
                val bean = proxy.yggdrasilBean ?: continue
                if (bean.runetRules != null && bean.runetRules.contains("geosite:ru")) {
                    bean.runetRules = bean.runetRules
                        .replace("geosite:ru\n", "geosite:category-ru\n")
                        .replace("\ngeosite:ru", "\ngeosite:category-ru")
                    if (bean.runetRules == "geosite:ru") {
                        bean.runetRules = "geosite:category-ru"
                    }
                    proxy.putByteArray(KryoConverters.serialize(bean))
                    dao.updateProxy(proxy)
                    Logs.d("GeoAssets: migrated runetRules for profile ${proxy.id}")
                }
            }
        } catch (e: Exception) {
            Logs.w("GeoAssets: migration failed: ${e.message}")
        }

        migrationFile.writeText(currentVersion.toString())
    }

    suspend fun ensureAvailable() {
        migrateGeositeRu()

        val assetsDir = SagerNet.application.externalAssets
        val providerFile = File(assetsDir, PROVIDER_FILE)

        val previousProvider = if (providerFile.exists()) {
            providerFile.readText().trim().toIntOrNull()
        } else null

        val providerIndex: Int
        val toDownload: List<String>

        if (previousProvider == null) {
            // First run or upgrade from version without provider tracking.
            // Set DEFAULT_PROVIDER but keep files already extracted from APK by libcore.
            providerIndex = DEFAULT_PROVIDER
            DataStore.rulesProvider = providerIndex
            toDownload = assetNames.filter { !File(assetsDir, it).exists() }
            providerFile.writeText(providerIndex.toString())
            Logs.d("GeoAssets: first run, setting provider to $providerIndex, missing: $toDownload")
        } else {
            providerIndex = DataStore.rulesProvider
            if (previousProvider != providerIndex) {
                // Provider changed by user
                toDownload = assetNames.toList()
                Logs.d("GeoAssets: provider changed $previousProvider -> $providerIndex, re-downloading")
            } else {
                toDownload = assetNames.filter { !File(assetsDir, it).exists() }
            }
        }

        if (toDownload.isEmpty()) return

        Logs.d("GeoAssets: files to download: $toDownload (provider=$providerIndex)")

        val ruleProvider = rulesProviders.getOrElse(providerIndex) { rulesProviders[DEFAULT_PROVIDER] }
        val client = Libcore.newHttpClient().apply {
            modernTLS()
            keepAlive()
        }

        try {
            for (fileName in toDownload) {
                val repo = ruleProvider.repoByFileName[fileName]
                    ?: error("No repo configured for $fileName")

                val response = client.newRequest().apply {
                    setURL("https://api.github.com/repos/$repo/releases/latest")
                }.execute()

                val release = JSONObject(Util.getStringBox(response.contentString))
                val tagName = release.optString("tag_name")

                val assets = release.getJSONArray("assets")
                var browserDownloadUrl: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name") == fileName) {
                        browserDownloadUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                if (browserDownloadUrl.isNullOrEmpty()) {
                    error("File $fileName not found in release from $repo")
                }

                val downloadResponse = client.newRequest().apply {
                    setURL(browserDownloadUrl)
                }.execute()

                val targetFile = File(assetsDir, fileName)
                val cacheFile = File(assetsDir, "$fileName.tmp")
                cacheFile.parentFile?.mkdirs()

                downloadResponse.writeTo(cacheFile.canonicalPath)

                if (fileName.endsWith(".xz")) {
                    Libcore.unxz(cacheFile.absolutePath, targetFile.absolutePath)
                    cacheFile.delete()
                } else {
                    cacheFile.renameTo(targetFile)
                }

                File(assetsDir, "$fileName.version.txt").writeText(tagName)
                Logs.d("GeoAssets: downloaded $fileName ($tagName)")
            }

            providerFile.writeText(providerIndex.toString())
        } finally {
            client.close()
        }
    }
}

package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity

class UrlTest {

    val link = DataStore.connectionTestURL
    private val defaultTimeout = 5000
    private val yggdrasilTimeout = 30000

    suspend fun doTest(profile: ProxyEntity): Int {
        val timeout = if (profile.type == ProxyEntity.TYPE_YGGDRASIL) yggdrasilTimeout else defaultTimeout
        return TestInstance(profile, link, timeout).doTest()
    }

}
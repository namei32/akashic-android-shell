package com.akashic.shell

object ServerListSelfTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val parsed = ServerListHelper.parse(null, "https://mobile.huashen258.cc")
        check(parsed == listOf("https://mobile.huashen258.cc")) { "fallback parse failed" }
        val added = ServerListHelper.add(parsed, "https://jp.huashen258.cc:25487")
        check(added.size == 2) { "add failed" }
        val dedup = ServerListHelper.add(added, "https://mobile.huashen258.cc")
        check(dedup.size == 2) { "dedup failed" }
        val removed = ServerListHelper.remove(dedup, "https://mobile.huashen258.cc")
        check(removed == listOf("https://jp.huashen258.cc:25487")) { "remove failed" }
        println("ServerListSelfTest: all 4 assertions passed")
    }
}

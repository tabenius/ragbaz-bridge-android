package com.ragbaz.bridge

/** Driven in callback order on one executor. Ignore late events from a displaced default. */
internal class NetworkState<N : Any>(private val emit: (online: Boolean, initial: Boolean) -> Unit) {
    private var current: N? = null
    private var validated: Boolean? = null

    val initialized get() = current != null || validated != null

    fun available(network: N) { current = network }
    fun capabilities(network: N, online: Boolean) {
        if (network == current) report(online)
    }
    fun lost(network: N) {
        if (network == current) snapshot(null, false)
    }
    fun snapshot(network: N?, online: Boolean) {
        current = network
        report(online)
    }
    private fun report(online: Boolean) {
        if (validated == online) return
        emit(online, validated == null)
        validated = online
    }
}

internal fun startServiceAtBoot(api: Int) = api < 35

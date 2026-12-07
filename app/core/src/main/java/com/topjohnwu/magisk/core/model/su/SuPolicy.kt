package com.topjohnwu.magisk.core.model.su

data class SuPolicy(
    val uid: Int,
    val policy: Int = QUERY,
    val until: Long = -1L,
    val logging: Boolean = true,
    val notification: Boolean = true,
) {
    companion object {
        const val QUERY = 0
        const val DENY = 1
        const val ALLOW = 2
        const val RESTRICT = 3
    }

    fun toMap(): MutableMap<String, Any> {
        return mutableMapOf(
            "uid" to uid,
            "policy" to policy,
            "until" to until,
            "logging" to logging,
            "notification" to notification
        )
    }
}

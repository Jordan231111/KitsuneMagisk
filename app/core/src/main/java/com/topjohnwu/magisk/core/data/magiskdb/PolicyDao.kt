package com.topjohnwu.magisk.core.data.magiskdb

import com.topjohnwu.magisk.core.AppContext
import com.topjohnwu.magisk.core.Const
import com.topjohnwu.magisk.core.model.su.SuPolicy

private const val ACTIVE = "(until=0 OR until>strftime(\"%s\", \"now\"))"

class PolicyDao : MagiskDB() {

    class StalePolicyException : java.io.IOException("The superuser policy has changed")

    suspend fun deleteOutdated() {
        val query = "DELETE FROM ${Table.POLICY} WHERE NOT $ACTIVE"
        exec(query)
    }

    suspend fun delete(uid: Int) {
        val query = "DELETE FROM ${Table.POLICY} WHERE uid=$uid"
        exec(query)
        val count = exec("SELECT count(*) AS remaining FROM ${Table.POLICY} WHERE uid=$uid") {
            it["remaining"]?.toIntOrNull()
        }.singleOrNull()
        if (count != 0) throw java.io.IOException("Could not confirm policy removal")
    }

    suspend fun fetch(uid: Int): SuPolicy? {
        val query = "SELECT * FROM ${Table.POLICY} WHERE uid=$uid LIMIT 1"
        return exec(query, ::toPolicy).firstOrNull()
    }

    suspend fun replace(policy: SuPolicy) {
        val map = policy.toMap()
        if (!Const.Version.atLeast_25_0()) {
            // Put in package_name for old database
            map["package_name"] = AppContext.packageManager.getNameForUid(policy.uid)!!
        }
        val query = "REPLACE INTO ${Table.POLICY} ${map.toQuery()}"
        exec(query)
        if (fetch(policy.uid) != policy) {
            throw java.io.IOException("Could not confirm policy update")
        }
    }

    internal fun editStatement(current: SuPolicy, updated: SuPolicy): String {
        require(current.uid == updated.uid && current.until == updated.until)
        // A stale screen must never resurrect a revoked or expired authorization.
        return "UPDATE ${Table.POLICY} SET ${updated.fields(", ")} " +
            "WHERE uid=${current.uid} AND until=${current.until} AND $ACTIVE " +
            "AND ${current.fields(" AND ")}"
    }

    suspend fun edit(current: SuPolicy, updated: SuPolicy) {
        val query = editStatement(current, updated) + "; SELECT changes() AS changed"
        when (exec(query) { it["changed"] }.singleOrNull()) {
            "1" -> return
            "0" -> throw StalePolicyException()
            else -> throw java.io.IOException("The superuser policy could not be updated")
        }
    }

    private fun SuPolicy.fields(separator: String) = listOf(
        "policy=$policy",
        "logging=${if (logging) 1 else 0}",
        "notification=${if (notification) 1 else 0}",
    ).joinToString(separator)

    suspend fun fetchAll(): List<SuPolicy> {
        val query = "SELECT * FROM ${Table.POLICY} WHERE uid/100000=${Const.USER_ID} " +
            "AND $ACTIVE"
        return exec(query, ::toPolicy).filterNotNull()
    }

    private fun toPolicy(map: Map<String, String>): SuPolicy? {
        return SuPolicy(
            uid = map["uid"]?.toIntOrNull() ?: return null,
            policy = map["policy"]?.toIntOrNull() ?: return null,
            until = map["until"]?.toLongOrNull() ?: return null,
            logging = map["logging"]?.toIntOrNull()?.let { it != 0 } ?: return null,
            notification = map["notification"]?.toIntOrNull()?.let { it != 0 } ?: return null,
        )
    }
}

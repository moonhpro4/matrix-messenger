package com.moonlight.matrixmessenger

/**
 * Finds who someone means when they type a subdomain or a full address:
 *
 *  - "bob@matrix.fun"  -> that person, if the account exists
 *  - "davesonly.xyz"   -> a PRIVATE subdomain has only its owner, so this
 *                         finds them from the subdomain alone
 *  - "matrix.fun"      -> a PUBLIC subdomain has many people, so the app
 *                         asks "please specify this person"
 */
class PeopleFinder(private val kv: CloudflareKvClient) {

    sealed class Result {
        data class Person(val identity: String) : Result()
        data class PrivateOwners(val subdomain: String, val people: List<String>) : Result()
        data class PublicSubdomain(val subdomain: String) : Result()
        data class NotFound(val message: String) : Result()
    }

    private val subdomains = SubdomainService(kv)

    fun userExists(identity: String): Boolean {
        val id = Identity.parse(identity) ?: return false
        return kv.get("user:${id.keyPrefix()}") != null
    }

    /** True if [text] is shaped like a subdomain rather than a name. */
    fun looksLikeSubdomain(text: String): Boolean {
        val t = text.trim().lowercase()
        return !t.contains("@") && !t.contains(" ") && t.contains(".") && !t.startsWith(".") && !t.endsWith(".")
    }

    fun resolve(query: String): Result {
        val q = query.trim().lowercase().removePrefix("@")
        if (q.isBlank()) return Result.NotFound("Type a subdomain or username@subdomain.")

        if (q.contains("@")) {
            val id = Identity.parse(q) ?: return Result.NotFound("Use the form username@subdomain, e.g. bob@matrix.fun.")
            return if (userExists(id.full())) Result.Person(id.full())
            else Result.NotFound("No one is called ${id.username} on ${id.subdomain}.")
        }

        val isPreset = q in SubdomainService.PRESET_SUBDOMAINS || q == SubdomainService.OFFICIAL_SUBDOMAIN
        if (isPreset) return Result.PublicSubdomain(q)

        val record = subdomains.get(q)
        if (record == null) {
            // Not a known subdomain: maybe a username they half-remember.
            return Result.NotFound("There's no subdomain called \"$q\".")
        }
        return when (record.visibility) {
            SubdomainVisibility.PUBLIC -> Result.PublicSubdomain(q)
            SubdomainVisibility.PRIVATE -> {
                val people = kv.subdomainMembers(q)
                if (people.isEmpty()) Result.NotFound("No one has an account on $q yet.")
                else Result.PrivateOwners(q, people)
            }
        }
    }
}

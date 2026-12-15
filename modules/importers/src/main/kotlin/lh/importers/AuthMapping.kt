package lh.importers

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.model.AuthSpec

/**
 * Digest, AWS Signature v4, OAuth 1.0a, NTLM and Hawk in the vocabularies of Postman, Insomnia and Bruno (both ways).
 * Server-issued values that tools store alongside the credentials (Digest realm/nonce, NTLM handshake state) are not
 * imported: Lighthouse obtains them from the server's challenge.
 */
internal object AuthMapping {
    private fun truthy(s: String?) = s.equals("true", ignoreCase = true)
    private fun sigMethod(s: String?) = s?.takeIf { it.isNotBlank() }?.uppercase() ?: "HMAC-SHA1"

    // ------------------------------------------------------------------ Postman

    /** @return null when [type] is not one of the schemes handled here. */
    fun fromPostman(type: String, p: Map<String, String>, where: String, d: Diagnostics): AuthSpec? = when (type) {
        "digest" -> {
            if (truthy(p["disableRetryRequest"])) d.info(where, "Digest 'disable retrying the request' is not supported; the challenge is always answered")
            AuthSpec.Digest(p["username"].orEmpty(), p["password"].orEmpty())
        }
        "awsv4" -> AuthSpec.AwsV4(
            p["accessKey"].orEmpty(), p["secretKey"].orEmpty(), p["sessionToken"].orEmpty(), p["region"]?.takeIf { it.isNotEmpty() } ?: "us-east-1",
            p["service"].orEmpty(), if (truthy(p["addAuthDataToQuery"])) "query" else "header",
        )
        "oauth1" -> {
            val header = p["addParamsToHeader"]?.let(::truthy) ?: true
            if (!header) d.info(where, "OAuth 1.0 'add params to body/URL' imported as query placement; set placement to 'body' for form requests")
            if (truthy(p["addEmptyParamsToSign"])) d.info(where, "OAuth 1.0 'add empty parameters to signature' is not supported and was ignored")
            AuthSpec.OAuth1(
                p["consumerKey"].orEmpty(), p["consumerSecret"].orEmpty(), p["token"].orEmpty(), p["tokenSecret"].orEmpty(), sigMethod(p["signatureMethod"]),
                p["privateKey"].orEmpty(), if (header) "header" else "query", p["realm"].orEmpty(), p["callback"].orEmpty(), p["verifier"].orEmpty(),
                p["timestamp"].orEmpty(), p["nonce"].orEmpty(), p["version"]?.takeIf { it.isNotEmpty() } ?: "1.0", truthy(p["includeBodyHash"]),
            )
        }
        "ntlm" -> AuthSpec.Ntlm(p["username"].orEmpty(), p["password"].orEmpty(), p["domain"].orEmpty(), p["workstation"].orEmpty())
        "hawk" -> {
            if (!p["user"].isNullOrEmpty()) d.info(where, "Hawk 'user' has no effect on the signature and was not imported")
            AuthSpec.Hawk(
                p["authId"].orEmpty(), p["authKey"].orEmpty(), p["algorithm"]?.takeIf { it.isNotEmpty() } ?: "sha256", p["extraData"].orEmpty(),
                p["app"].orEmpty(), p["delegation"].orEmpty(), p["nonce"].orEmpty(), p["timestamp"].orEmpty(), truthy(p["includePayloadHash"]),
            )
        }
        "edgegrid" -> {
            if (!p["baseURi"].isNullOrEmpty()) d.info(where, "EdgeGrid 'base URI' is not needed: the request URL is used")
            AuthSpec.EdgeGrid(p["clientToken"].orEmpty(), p["clientSecret"].orEmpty(), p["accessToken"].orEmpty(), p["headersToSign"].orEmpty(),
                timestamp = p["timestamp"].orEmpty(), nonce = p["nonce"].orEmpty())
        }
        "asap" -> {
            if (!p["additionalClaims"].isNullOrBlank()) d.warn(where, "ASAP additional claims are not supported and were not imported")
            AuthSpec.Asap(p["issuer"].orEmpty(), p["audience"].orEmpty(), p["kid"].orEmpty(), p["privateKey"].orEmpty(), p["algorithm"]?.takeIf { it.isNotEmpty() } ?: "RS256",
                p["subject"].orEmpty(), p["expiry"]?.toIntOrNull() ?: 3600)
        }
        else -> null
    }

    private fun postman(type: String, vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
        put("type", type)
        put(type, buildJsonArray {
            pairs.filter { it.second != "" }.forEach { (k, v) ->
                add(buildJsonObject {
                    put("key", k)
                    if (v is Boolean) { put("value", v); put("type", "boolean") } else { put("value", v.toString()); put("type", "string") }
                })
            }
        })
    }

    /** @return null when [a] is not one of the schemes handled here. */
    fun toPostman(a: AuthSpec, where: String, d: Diagnostics): JsonObject? = when (a) {
        is AuthSpec.Digest -> postman("digest", "username" to a.username, "password" to a.password, "algorithm" to "MD5")
        is AuthSpec.AwsV4 -> {
            if (a.unsignedPayload) d.warn(where, "AWS Signature 'unsigned payload' has no Postman equivalent and was not exported")
            postman("awsv4", "accessKey" to a.accessKey, "secretKey" to a.secretKey, "region" to a.region, "service" to a.service,
                "sessionToken" to a.sessionToken, "addAuthDataToQuery" to (a.placement == "query"))
        }
        is AuthSpec.OAuth1 -> postman("oauth1", "consumerKey" to a.consumerKey, "consumerSecret" to a.consumerSecret, "token" to a.token,
            "tokenSecret" to a.tokenSecret, "signatureMethod" to a.signatureMethod, "privateKey" to a.privateKey, "version" to a.version,
            "realm" to a.realm, "callback" to a.callback, "verifier" to a.verifier, "timestamp" to a.timestamp, "nonce" to a.nonce,
            "addParamsToHeader" to (a.placement == "header"), "includeBodyHash" to a.includeBodyHash)
        is AuthSpec.Ntlm -> postman("ntlm", "username" to a.username, "password" to a.password, "domain" to a.domain, "workstation" to a.workstation)
        is AuthSpec.Hawk -> postman("hawk", "authId" to a.id, "authKey" to a.key, "algorithm" to a.algorithm, "extraData" to a.ext, "app" to a.app,
            "delegation" to a.dlg, "nonce" to a.nonce, "timestamp" to a.timestamp, "includePayloadHash" to a.includePayloadHash)
        is AuthSpec.EdgeGrid -> {
            if (a.maxBody != 131072) d.warn(where, "EdgeGrid max body has no Postman equivalent and was not exported")
            postman("edgegrid", "accessToken" to a.accessToken, "clientToken" to a.clientToken, "clientSecret" to a.clientSecret, "nonce" to a.nonce,
                "timestamp" to a.timestamp, "headersToSign" to a.headersToSign)
        }
        is AuthSpec.Asap -> postman("asap", "algorithm" to a.algorithm, "issuer" to a.issuer, "audience" to a.audience, "subject" to a.subject,
            "kid" to a.keyId, "privateKey" to a.privateKey, "expiry" to a.lifetimeSeconds.toString())
        else -> null
    }

    // ------------------------------------------------------------------ Insomnia

    /** [p] holds the already interpolated string fields of Insomnia's `authentication` object. */
    fun fromInsomnia(type: String, p: Map<String, String>, where: String, d: Diagnostics): AuthSpec? = when (type) {
        "digest" -> AuthSpec.Digest(p["username"].orEmpty(), p["password"].orEmpty())
        "ntlm" -> AuthSpec.Ntlm(p["username"].orEmpty(), p["password"].orEmpty())
        "iam" -> AuthSpec.AwsV4(
            p["accessKeyId"].orEmpty(), p["secretAccessKey"].orEmpty(), p["sessionToken"].orEmpty(),
            p["region"]?.takeIf { it.isNotEmpty() } ?: "us-east-1", p["service"].orEmpty(),
        )
        "oauth1" -> AuthSpec.OAuth1(
            p["consumerKey"].orEmpty(), p["consumerSecret"].orEmpty(), p["tokenKey"].orEmpty(), p["tokenSecret"].orEmpty(), sigMethod(p["signatureMethod"]),
            p["privateKey"].orEmpty(), "header", p["realm"].orEmpty(), p["callback"].orEmpty(), p["verifier"].orEmpty(), p["timestamp"].orEmpty(),
            p["nonce"].orEmpty(), p["version"]?.takeIf { it.isNotEmpty() } ?: "1.0", truthy(p["includeBodyHash"]),
        )
        "asap" -> {
            if (!p["additionalClaims"].isNullOrBlank() && p["additionalClaims"] != "{}") d.warn(where, "ASAP additional claims are not supported and were not imported")
            AuthSpec.Asap(p["issuer"].orEmpty(), p["audience"].orEmpty(), p["keyId"].orEmpty(), p["privateKey"].orEmpty(), "RS256", p["subject"].orEmpty())
        }
        "hawk" -> AuthSpec.Hawk(
            p["id"].orEmpty(), p["key"].orEmpty(), p["algorithm"]?.takeIf { it.isNotEmpty() } ?: "sha256", p["ext"].orEmpty(),
            includePayloadHash = truthy(p["validatePayload"]),
        )
        else -> null
    }

    // ------------------------------------------------------------------ Bruno

    fun fromBruno(mode: String, block: Map<String, String>, where: String, d: Diagnostics): AuthSpec? = when (mode) {
        "digest" -> AuthSpec.Digest(block["username"].orEmpty(), block["password"].orEmpty())
        "ntlm" -> AuthSpec.Ntlm(block["username"].orEmpty(), block["password"].orEmpty(), block["domain"].orEmpty())
        "awsv4" -> {
            if (!block["profileName"].isNullOrEmpty()) d.warn(where, "AWS profile '${block["profileName"]}' is not read; set the access key and secret key")
            AuthSpec.AwsV4(
                block["accessKeyId"].orEmpty(), block["secretAccessKey"].orEmpty(), block["sessionToken"].orEmpty(),
                block["region"]?.takeIf { it.isNotEmpty() } ?: "us-east-1", block["service"].orEmpty(),
            )
        }
        else -> null
    }

    /** Bruno auth mode name and its `auth:<mode>` block; null when Bruno has no such scheme (OAuth 1.0, Hawk). */
    fun toBruno(a: AuthSpec, where: String, d: Diagnostics): Pair<String, String>? = when (a) {
        is AuthSpec.Digest -> "digest" to "auth:digest {\n  username: ${a.username}\n  password: ${a.password}\n}\n\n"
        is AuthSpec.Ntlm -> {
            if (a.workstation.isNotEmpty()) d.warn(where, "NTLM workstation has no Bruno equivalent and was not exported")
            "ntlm" to "auth:ntlm {\n  username: ${a.username}\n  password: ${a.password}\n  domain: ${a.domain}\n}\n\n"
        }
        is AuthSpec.AwsV4 -> {
            if (a.placement == "query") d.warn(where, "AWS Signature query (presigned URL) placement has no Bruno equivalent; exported as header signing")
            if (a.unsignedPayload) d.warn(where, "AWS Signature 'unsigned payload' has no Bruno equivalent and was not exported")
            "awsv4" to "auth:awsv4 {\n  accessKeyId: ${a.accessKey}\n  secretAccessKey: ${a.secretKey}\n  sessionToken: ${a.sessionToken}\n  service: ${a.service}\n  region: ${a.region}\n  profileName: \n}\n\n"
        }
        is AuthSpec.OAuth1 -> { d.warn(where, "OAuth 1.0 authentication has no Bruno equivalent; exported as 'inherit'"); null }
        is AuthSpec.Hawk -> { d.warn(where, "Hawk authentication has no Bruno equivalent; exported as 'inherit'"); null }
        is AuthSpec.EdgeGrid -> { d.warn(where, "EdgeGrid authentication has no Bruno equivalent; exported as 'inherit'"); null }
        is AuthSpec.Asap -> { d.warn(where, "ASAP authentication has no Bruno equivalent; exported as 'inherit'"); null }
        else -> null
    }

    // ------------------------------------------------------------------ Insomnia export

    /** The `authentication` object of an Insomnia request; null (with a warning) when Insomnia has no such scheme. */
    fun toInsomnia(a: AuthSpec, where: String, d: Diagnostics): JsonObject? = when (a) {
        is AuthSpec.Digest -> buildJsonObject { put("type", "digest"); put("username", a.username); put("password", a.password); put("disabled", false) }
        is AuthSpec.Ntlm -> buildJsonObject { put("type", "ntlm"); put("username", a.username); put("password", a.password); put("disabled", false) }
        is AuthSpec.AwsV4 -> {
            if (a.placement == "query") d.warn(where, "AWS Signature query (presigned URL) placement has no Insomnia equivalent; exported as header signing")
            if (a.algorithm != "AWS4-HMAC-SHA256") d.warn(where, "SigV4A (AWS4-ECDSA-P256-SHA256) has no Insomnia equivalent; exported as SigV4")
            buildJsonObject { put("type", "iam"); put("accessKeyId", a.accessKey); put("secretAccessKey", a.secretKey); put("sessionToken", a.sessionToken); put("region", a.region); put("service", a.service); put("disabled", false) }
        }
        is AuthSpec.OAuth1 -> buildJsonObject {
            put("type", "oauth1"); put("signatureMethod", a.signatureMethod); put("consumerKey", a.consumerKey); put("consumerSecret", a.consumerSecret)
            put("tokenKey", a.token); put("tokenSecret", a.tokenSecret); put("privateKey", a.privateKey); put("callback", a.callback); put("realm", a.realm)
            put("verifier", a.verifier); put("timestamp", a.timestamp); put("nonce", a.nonce); put("version", a.version); put("disabled", false)
        }
        is AuthSpec.Hawk -> buildJsonObject { put("type", "hawk"); put("id", a.id); put("key", a.key); put("algorithm", a.algorithm); put("ext", a.ext); put("validatePayload", a.includePayloadHash); put("disabled", false) }
        is AuthSpec.Asap -> {
            if (a.algorithm != "RS256") d.warn(where, "ASAP algorithm ${a.algorithm} cannot be expressed in Insomnia (RS256 only)")
            buildJsonObject { put("type", "asap"); put("issuer", a.issuer); put("subject", a.subject); put("audience", a.audience); put("additionalClaims", "{}"); put("keyId", a.keyId); put("privateKey", a.privateKey); put("disabled", false) }
        }
        is AuthSpec.EdgeGrid -> { d.warn(where, "EdgeGrid authentication has no Insomnia equivalent; exported without auth"); null }
        else -> null
    }
}

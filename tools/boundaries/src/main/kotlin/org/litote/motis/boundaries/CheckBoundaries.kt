/**
 * Checks that the permissions boundaries of the roles of a Terraform plan allow their inline policies.
 *
 * The roles of infra/ have a permissions boundary created by bootstrap/: an action that a role policy allows but its
 * boundary does not is denied at run time, silently (an AccessDenied in the logs of the function). This tool reads the
 * plan (`terraform show -json <plan>`, on its standard input), and for each role with a boundary, the boundary as
 * applied in AWS (bootstrap/ as last applied, not as committed): every action of an Allow statement of its inline
 * policies, on each of its resources, must be allowed by an Allow statement of the boundary, and denied by none of its
 * Deny statements.
 *
 * A resource with a wildcard (e.g. `*`) needs the boundary to allow the action on part of it only: the boundary
 * narrowing a broad grant is its purpose. A policy not known until apply (its document citing a resource changed by the
 * plan, e.g. the ARN of a function updated by each deploy) is checked as applied, its value before the plan, and
 * reported: the ARNs it cites do not change. Not checked, and reported: the managed policies attached (an AWS managed
 * policy grants on `*`, narrowed by the boundary), the new policies not known until apply, the roles not known until
 * apply, and the statements with NotAction or NotResource. The conditions of the statements are ignored: a conditional
 * Allow of the boundary counts as an Allow.
 *
 * Usage: `terraform show -json <plan> | java -jar boundaries.jar`; the boundaries are read with the AWS CLI
 * (iam:GetPolicy, iam:GetPolicyVersion). Exit status 1 when an action is not allowed by its boundary.
 */
package org.litote.motis.boundaries

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.PrintStream
import java.io.Reader
import java.util.concurrent.CompletableFuture
import kotlin.system.exitProcess

/** A statement of a policy: [unsupported] lists its keys not checked (NotAction, NotResource, NotPrincipal). */
data class Statement(
    val effect: String,
    val actions: List<String>,
    val resources: List<String>,
    val unsupported: String = "",
)

/** What a check found: the permissions not allowed, the policies not checked, and those checked as applied. */
class Report {
    val errors: MutableList<String> = mutableListOf()
    val skipped: MutableList<String> = mutableListOf()
    val asApplied: MutableList<String> = mutableListOf()
    var checked: Int = 0
}

/** A boundary that the AWS CLI could not read: its error output. */
class BoundaryNotRead(message: String) : Exception(message)

private val EMPTY: JsonObject = JsonObject(emptyMap())

private fun JsonElement?.asList(): List<JsonElement> = when (this) {
    null, JsonNull -> emptyList()
    is JsonArray -> this
    else -> listOf(this)
}

private fun JsonElement?.asObject(): JsonObject = this as? JsonObject ?: EMPTY

/** The string at [key], null when missing, null or empty (falsy in the JSON of Terraform). */
private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

/** The statements of a policy [document]: an object, or its JSON as a string. */
fun statements(document: JsonElement): List<Statement> {
    val parsed = if (document is JsonPrimitive && document.isString) Json.parseToJsonElement(document.content) else document
    return parsed.jsonObject["Statement"].asList().map { element ->
        val s = element.jsonObject
        Statement(
            effect = s.string("Effect") ?: "Allow",
            actions = s["Action"].asList().map { it.jsonPrimitive.content },
            resources = s["Resource"].asList().map { it.jsonPrimitive.content },
            unsupported = listOf("NotAction", "NotResource", "NotPrincipal").filter { it in s }.joinToString(", "),
        )
    }
}

private val patterns: MutableMap<Pair<String, Boolean>, Regex> = HashMap()

private fun pattern(glob: String, ignoreCase: Boolean): Regex = patterns.getOrPut(glob to ignoreCase) {
    val regex = buildString {
        for (c in glob) {
            when (c) {
                '*' -> append(".*")
                '?' -> append('.')
                else -> append(Regex.escape(c.toString()))
            }
        }
    }
    if (ignoreCase) Regex(regex, RegexOption.IGNORE_CASE) else Regex(regex)
}

/** True when the IAM wildcard pattern [glob] (`*`, `?`) matches [value] (the actions ignore case, not the ARNs). */
fun matches(glob: String, value: String, ignoreCase: Boolean = false): Boolean = pattern(glob, ignoreCase).matches(value)

private fun isPattern(value: String): Boolean = '*' in value || '?' in value

/** True when [glob] matches [value], or [value], a pattern itself, matches part of what [glob] matches. */
fun overlaps(glob: String, value: String, ignoreCase: Boolean = false): Boolean =
    matches(glob, value, ignoreCase) || isPattern(value) && matches(value, glob, ignoreCase)

private fun denies(statement: Statement, action: String, resource: String): Boolean =
    statement.effect == "Deny" && statement.unsupported.isEmpty() &&
        statement.actions.any { matches(it, action, ignoreCase = true) } &&
        statement.resources.any { matches(it, resource) }

private fun allows(statement: Statement, action: String, resource: String): Boolean {
    if (statement.effect != "Allow" || statement.unsupported.isNotEmpty()) return false
    if (statement.actions.none { overlaps(it, action, ignoreCase = true) }) return false
    return statement.resources.any { if (isPattern(resource)) overlaps(it, resource) else matches(it, resource) }
}

/** True when the [boundary] statements allow [action] on [resource]: a broad [resource] on part of it. */
fun allowed(boundary: List<Statement>, action: String, resource: String): Boolean =
    boundary.none { denies(it, action, resource) } && boundary.any { allows(it, action, resource) }

private fun configResources(module: JsonObject, prefix: String = ""): Sequence<Pair<String, JsonObject>> = sequence {
    for (r in module["resources"].asList()) {
        val resource = r.jsonObject
        yield(prefix + resource.getValue("address").jsonPrimitive.content to resource)
    }
    for ((name, call) in module["module_calls"].asObject()) {
        yieldAll(configResources(call.jsonObject["module"].asObject(), "${prefix}module.$name."))
    }
}

private val JsonObject.address: String get() = getValue("address").jsonPrimitive.content
private val JsonObject.type: String get() = getValue("type").jsonPrimitive.content
private val JsonObject.change: JsonObject get() = getValue("change").jsonObject
private val JsonObject.after: JsonObject get() = change["after"].asObject()

/** The roles of a plan, and the role of a policy or of an attachment. */
private class Plan(plan: JsonObject) {
    val changes: List<JsonObject> = plan["resource_changes"].asList().map { it.jsonObject }.filter { c ->
        c.change["actions"].asList().map { it.jsonPrimitive.content } != listOf("delete") && c.string("mode") == "managed"
    }
    val roles: Map<String, JsonObject> = changes.filter { it.type == "aws_iam_role" }.associateBy { it.address }
    val rolesByName: Map<String, JsonObject> =
        roles.values.mapNotNull { c -> c.after.string("name")?.let { it to c } }.toMap()
    val config: Map<String, JsonObject> =
        configResources(plan["configuration"].asObject()["root_module"].asObject()).toMap()

    fun roleOf(change: JsonObject): JsonObject? {
        change.after.string("role")?.let(rolesByName::get)?.let { return it }
        // a role created by the plan: its name not known yet, its reference in the configuration
        val address = change.address.substringBefore('[')
        val references = config[address]?.get("expressions").asObject()["role"].asObject()["references"].asList()
        return references.firstNotNullOfOrNull { roles[it.jsonPrimitive.content] }
    }
}

/** The inline policy of [change] to check: as applied when not known until apply, null (reported) when it was not. */
private fun policyToCheck(change: JsonObject, report: Report): String? {
    change.after.string("policy")?.let { return it }
    // not known until apply: as applied, if it was
    val applied = change.change["before"].asObject().string("policy")
    if (applied == null) {
        report.skipped += "${change.address}: policy not known until apply"
    } else {
        report.asApplied += "${change.address}: policy not known until apply, checked as applied"
    }
    return applied
}

/** Checks the inline policy of [change], of [role] with a boundary, against it. */
private fun checkPolicy(change: JsonObject, role: JsonObject, readBoundary: (String) -> JsonElement, report: Report) {
    val policy = policyToCheck(change, report) ?: return
    val boundaryArn = role.after.string("permissions_boundary")!!
    val boundary = statements(readBoundary(boundaryArn))
    for (s in statements(JsonPrimitive(policy))) {
        if (s.unsupported.isNotEmpty()) {
            report.skipped += "${change.address}: a statement with ${s.unsupported} not checked"
            continue
        }
        if (s.effect != "Allow") continue
        for ((action, resource) in s.actions.flatMap { a -> s.resources.map { a to it } }) {
            report.checked++
            if (!allowed(boundary, action, resource)) {
                report.errors += "${change.address} (${role.address}): $action on $resource not allowed by $boundaryArn"
            }
        }
    }
}

/** Checks the roles of [plan] (the JSON of `terraform show -json`) against their boundaries, read by [readBoundary]. */
fun check(plan: JsonObject, readBoundary: (String) -> JsonElement): Report {
    val report = Report()
    val roles = Plan(plan)
    for (change in roles.changes) {
        if (change.type != "aws_iam_role_policy" && change.type != "aws_iam_role_policy_attachment") continue
        val role = roles.roleOf(change)
        when {
            role == null -> report.skipped += "${change.address}: role not known until apply"
            role.after.string("permissions_boundary") == null -> continue
            change.type == "aws_iam_role_policy_attachment" ->
                report.skipped += "${change.address}: managed policy ${change.after.string("policy_arn")} not checked"
            else -> checkPolicy(change, role, readBoundary, report)
        }
    }
    return report
}

/** The default version of the policy [arn], read with the AWS CLI. */
fun readBoundaryWithCli(arn: String): JsonElement {
    fun aws(vararg args: String): JsonObject {
        val process = ProcessBuilder("aws", "iam", *args, "--output", "json").start()
        val error = CompletableFuture.supplyAsync { process.errorStream.bufferedReader().readText() }
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor() != 0) throw BoundaryNotRead(error.get().trim())
        return Json.parseToJsonElement(output).jsonObject
    }

    val version = aws("get-policy", "--policy-arn", arn)
        .getValue("Policy").jsonObject.getValue("DefaultVersionId").jsonPrimitive.content
    return aws("get-policy-version", "--policy-arn", arn, "--version-id", version)
        .getValue("PolicyVersion").jsonObject.getValue("Document")
}

/** Checks the plan read from [planInput], printing the report on [out]: the exit status. */
fun run(planInput: Reader, readBoundary: (String) -> JsonElement, out: PrintStream = System.out): Int {
    val plan = Json.parseToJsonElement(planInput.readText()).jsonObject
    val boundaries = HashMap<String, JsonElement>()
    val report = try {
        check(plan) { arn -> boundaries.getOrPut(arn) { readBoundary(arn) } }
    } catch (e: BoundaryNotRead) {
        out.println("::error::boundary not read: ${e.message}")
        return 1
    }
    report.asApplied.forEach { out.println("as applied: $it") }
    report.skipped.forEach { out.println("skipped: $it") }
    report.errors.forEach { out.println("::error::$it") }
    if (report.errors.isNotEmpty()) {
        out.println(
            "${report.errors.size} permissions not allowed by the boundaries applied: add them to bootstrap/ and run " +
                "`make bootstrap` (docs/AWS-DEPLOYMENT.md) before the deploy.",
        )
        return 1
    }
    out.println("${report.checked} permissions of the role policies allowed by their boundaries.")
    return 0
}

fun main() {
    exitProcess(run(System.`in`.reader(), ::readBoundaryWithCli))
}

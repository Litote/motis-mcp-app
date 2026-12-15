package org.litote.motis.boundaries

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val TABLE = "arn:aws:dynamodb:eu-west-3:123:table/app-sncf-trains"
private const val BOUNDARY_ARN = "arn:aws:iam::123:policy/app-feeds-boundary"

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

private val BOUNDARY: JsonObject = json(
    """
    {"Version": "2012-10-17", "Statement": [
      {"Sid": "WriteSncfTrains", "Effect": "Allow", "Action": ["dynamodb:UpdateItem"], "Resource": "$TABLE"},
      {"Sid": "Logs", "Effect": "Allow", "Action": ["logs:CreateLogStream", "logs:PutLogEvents"],
       "Resource": "arn:aws:logs:eu-west-3:123:log-group:/aws/lambda/app-feeds:*"}
    ]}
    """,
)

private fun statement(effect: String = "Allow", action: String = "Action", actions: String, resource: String): String =
    """{"Effect": "$effect", "$action": $actions, "Resource": "$resource"}"""

private fun allow(action: String, resource: String = TABLE): String = statement(actions = "\"$action\"", resource = resource)

/** A policy of [statements] (their JSON), as a string: the policy of a plan. */
private fun policy(vararg statements: String): String =
    """{"Version": "2012-10-17", "Statement": [${statements.joinToString()}]}"""

/** A plan of a role with [boundary], its inline [policies] (null: not known until apply), and the managed policies of [attachments]. */
private fun plan(
    vararg policies: String?,
    boundary: String? = BOUNDARY_ARN,
    attachments: List<String> = emptyList(),
): JsonObject {
    fun change(address: String, type: String, after: JsonObject) = buildJsonObject {
        put("address", address)
        put("mode", "managed")
        put("type", type)
        put("change", buildJsonObject {
            put("actions", buildJsonArray { add(JsonPrimitive(if (type == "aws_iam_role") "update" else "create")) })
            put("after", after)
        })
    }
    val changes = buildList {
        add(change("aws_iam_role.feeds", "aws_iam_role", buildJsonObject {
            put("name", "app-feeds")
            put("permissions_boundary", boundary)
        }))
        policies.forEachIndexed { i, p ->
            add(change("aws_iam_role_policy.p$i", "aws_iam_role_policy", buildJsonObject {
                put("role", "app-feeds")
                put("policy", p)
            }))
        }
        attachments.forEachIndexed { i, arn ->
            add(change("aws_iam_role_policy_attachment.a$i", "aws_iam_role_policy_attachment", buildJsonObject {
                put("role", "app-feeds")
                put("policy_arn", arn)
            }))
        }
    }
    return JsonObject(mapOf("resource_changes" to JsonArray(changes)))
}

private fun boundaries(document: JsonObject = BOUNDARY): (String) -> JsonElement =
    { arn -> if (arn == BOUNDARY_ARN) document else json("""{"Statement": []}""") }

/** [plan] with [path] (keys, then the index of a change) set to [value]. */
private fun JsonElement.with(path: List<Any>, value: JsonElement): JsonElement {
    if (path.isEmpty()) return value
    val key = path.first()
    return when (key) {
        is Int -> JsonArray(jsonArray.mapIndexed { i, e -> if (i == key) e.with(path.drop(1), value) else e })
        else -> {
            val obj = this as? JsonObject ?: JsonObject(emptyMap())
            JsonObject(obj + (key as String to (obj[key] ?: JsonNull).with(path.drop(1), value)))
        }
    }
}

private fun JsonObject.with(vararg path: Any, value: JsonElement): JsonObject =
    (this as JsonElement).with(path.toList(), value).jsonObject

private fun JsonObject.with(vararg path: Any, value: String?): JsonObject = with(*path, value = JsonPrimitive(value))

class CheckBoundariesTest {
    @Test
    fun `a policy within its boundary passes`() {
        val report = check(plan(policy(allow("dynamodb:UpdateItem"))), boundaries())

        assertEquals(emptyList(), report.errors)
        assertEquals(1, report.checked)
    }

    @Test
    fun `an action missing from the boundary fails`() {
        val p = policy(statement(actions = """["dynamodb:UpdateItem", "dynamodb:GetItem"]""", resource = TABLE))

        val report = check(plan(p), boundaries())

        assertEquals(1, report.errors.size)
        assertContains(report.errors[0], "dynamodb:GetItem on $TABLE")
    }

    @Test
    fun `a resource outside the boundary fails`() {
        val report = check(plan(policy(allow("dynamodb:UpdateItem", "$TABLE-other"))), boundaries())

        assertEquals(1, report.errors.size)
    }

    @Test
    fun `a wildcard resource of the policy needs part of it allowed`() {
        val logs = allow("logs:PutLogEvents", "arn:aws:logs:eu-west-3:123:log-group:/aws/lambda/app-feeds:*")
        val broad = allow("logs:CreateLogStream", "*")

        assertEquals(emptyList(), check(plan(policy(logs, broad)), boundaries()).errors)
    }

    @Test
    fun `a deny of the boundary wins`() {
        val deny = json(statement(effect = "Deny", actions = "\"dynamodb:*\"", resource = "*"))
        val denying = JsonObject(mapOf("Statement" to JsonArray(BOUNDARY.getValue("Statement").jsonArray + deny)))

        val report = check(plan(policy(allow("dynamodb:UpdateItem"))), boundaries(denying))

        assertEquals(1, report.errors.size)
    }

    @Test
    fun `a role without boundary and the deny statements are not checked`() {
        val allowAll = policy(allow("s3:*", "*"))
        assertEquals(emptyList(), check(plan(allowAll, boundary = null), boundaries()).errors)
        val deny = policy(statement(effect = "Deny", actions = "\"s3:*\"", resource = "*"))
        assertEquals(0, check(plan(deny), boundaries()).checked)
    }

    @Test
    fun `the managed policies and the unknown policies are reported not checked`() {
        val p = plan(null, attachments = listOf("arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"))

        val report = check(p, boundaries())

        assertEquals(emptyList(), report.errors)
        assertEquals(2, report.skipped.size)
    }

    @Test
    fun `a policy not known until apply is checked as applied`() {
        val before = buildJsonObject {
            put("role", "app-feeds")
            put("policy", policy(allow("dynamodb:GetItem")))
        }
        val p = plan(null).with("resource_changes", 1, "change", "before", value = before)

        val report = check(p, boundaries())

        assertEquals(1, report.errors.size)
        assertEquals(emptyList(), report.skipped)
        assertContains(report.asApplied[0], "checked as applied")
    }

    @Test
    fun `a role created by the plan is found by its reference`() {
        val p = plan(policy(allow("dynamodb:GetItem")))
            .with("resource_changes", 1, "change", "after", "role", value = null as String?)
            .with(
                "configuration",
                value = json(
                    """{"root_module": {"resources": [{"address": "aws_iam_role_policy.p0",
                    "expressions": {"role": {"references": ["aws_iam_role.feeds.id", "aws_iam_role.feeds"]}}}]}}""",
                ),
            )

        assertEquals(1, check(p, boundaries()).errors.size)
    }

    @Test
    fun `the actions ignore case and the wildcards match`() {
        assertTrue(matches("dynamodb:Get*", "DynamoDB:GetItem", ignoreCase = true))
        assertFalse(matches("arn:aws:s3:::bucket/*", "arn:aws:s3:::bucket"))
        assertTrue(matches("arn:aws:s3:::b?cket.x", "arn:aws:s3:::bucket.x"))
        assertFalse(matches("arn:aws:s3:::bucket.x", "arn:aws:s3:::bucketyx"))
        val boundary = statements(json("""{"Statement": [${allow("s3:*", "arn:aws:s3:::b/*")}]}"""))
        assertTrue(allowed(boundary, "s3:PutObject", "arn:aws:s3:::b/reports/*"))
        assertFalse(allowed(boundary, "s3:PutObject", "arn:aws:s3:::other/x"))
    }

    @Test
    fun `a role of a module is found by its reference`() {
        val p = plan(policy(allow("dynamodb:GetItem")))
            .with("resource_changes", 0, "address", value = "module.feeds.aws_iam_role.feeds")
            .with("resource_changes", 1, "address", value = "module.feeds.aws_iam_role_policy.p0")
            .with("resource_changes", 1, "change", "after", "role", value = null as String?)
            .with(
                "configuration",
                value = json(
                    """{"root_module": {"module_calls": {"feeds": {"module": {"resources": [
                    {"address": "aws_iam_role_policy.p0",
                     "expressions": {"role": {"references": ["module.feeds.aws_iam_role.feeds"]}}}]}}}}}""",
                ),
            )

        assertEquals(1, check(p, boundaries()).errors.size)
    }

    @Test
    fun `a policy of a role unknown and a not action statement are reported`() {
        val p = plan(policy(statement(action = "NotAction", actions = "\"iam:*\"", resource = "*")))
        assertEquals(1, check(p, boundaries()).skipped.size)
        val unknown = p.with("resource_changes", 1, "change", "after", "role", value = "another-role")
        assertContains(check(unknown, boundaries()).skipped[0], "role not known until apply")
    }

    @Test
    fun `a policy deleted by the plan is not checked`() {
        val p = plan(policy(allow("s3:*", "*")))
            .with("resource_changes", 1, "change", "actions", value = buildJsonArray { add(JsonPrimitive("delete")) })

        assertEquals(0, check(p, boundaries()).checked)
    }
}

class RunTest {
    private fun run(plan: JsonObject, readBoundary: (String) -> JsonElement): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val status = run(StringReader(plan.toString()), readBoundary, PrintStream(out, true, Charsets.UTF_8))
        return status to out.toString(Charsets.UTF_8)
    }

    @Test
    fun `the plan read from the input passes or fails`() {
        var (status, out) = run(plan(policy(allow("dynamodb:UpdateItem"))), boundaries())
        assertEquals(0, status, out)
        assertContains(out, "1 permissions of the role policies allowed")

        val beyond = plan(policy(allow("dynamodb:GetItem")), attachments = listOf("arn:aws:iam::aws:policy/x"))
        run(beyond, boundaries()).let { (s, o) -> status = s; out = o }
        assertEquals(1, status)
        assertContains(out, "::error::aws_iam_role_policy.p0")
        assertContains(out, "skipped: aws_iam_role_policy_attachment.a0")
        assertContains(out, "make bootstrap")

        val applied = plan(null)
            .with("resource_changes", 1, "change", "before", "policy", value = policy(allow("dynamodb:UpdateItem")))
        run(applied, boundaries()).let { (s, o) -> status = s; out = o }
        assertEquals(0, status, out)
        assertContains(out, "as applied: aws_iam_role_policy.p0")
    }

    @Test
    fun `a boundary not read fails`() {
        val (status, out) = run(plan(policy(allow("s3:GetObject", "*")))) { throw BoundaryNotRead("AccessDenied") }

        assertEquals(1, status)
        assertContains(out, "::error::boundary not read: AccessDenied")
    }

    @Test
    fun `a boundary is read once per role`() {
        var reads = 0
        val (status, _) = run(plan(policy(allow("dynamodb:UpdateItem")), policy(allow("dynamodb:UpdateItem")))) {
            reads++
            boundaries()(it)
        }

        assertEquals(0, status)
        assertEquals(1, reads)
    }
}

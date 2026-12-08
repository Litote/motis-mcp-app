"""Tests of check_boundaries.py: python3 -m unittest discover -s infra/scripts"""

import io
import json
import subprocess
import unittest
from contextlib import redirect_stdout

from check_boundaries import allowed, check, main, matches, statements

TABLE = "arn:aws:dynamodb:eu-west-3:123:table/app-sncf-trains"
BOUNDARY_ARN = "arn:aws:iam::123:policy/app-feeds-boundary"
BOUNDARY = {
    "Version": "2012-10-17",
    "Statement": [
        {"Sid": "WriteSncfTrains", "Effect": "Allow", "Action": ["dynamodb:UpdateItem"], "Resource": TABLE},
        {"Sid": "Logs", "Effect": "Allow", "Action": ["logs:CreateLogStream", "logs:PutLogEvents"],
         "Resource": "arn:aws:logs:eu-west-3:123:log-group:/aws/lambda/app-feeds:*"},
    ],
}


def policy(*statements):
    return json.dumps({"Version": "2012-10-17", "Statement": list(statements)})


def plan(*policies, role_name="app-feeds", boundary=BOUNDARY_ARN, attachments=()):
    """A plan of a role with [boundary], its inline [policies], and the managed policies of [attachments]."""
    changes = [{"address": "aws_iam_role.feeds", "mode": "managed", "type": "aws_iam_role",
                "change": {"actions": ["update"], "after": {"name": role_name, "permissions_boundary": boundary}}}]
    for i, p in enumerate(policies):
        changes.append({"address": f"aws_iam_role_policy.p{i}", "mode": "managed", "type": "aws_iam_role_policy",
                        "change": {"actions": ["create"], "after": {"role": role_name, "policy": p}}})
    for i, arn in enumerate(attachments):
        changes.append({"address": f"aws_iam_role_policy_attachment.a{i}", "mode": "managed",
                        "type": "aws_iam_role_policy_attachment",
                        "change": {"actions": ["create"], "after": {"role": role_name, "policy_arn": arn}}})
    return {"resource_changes": changes}


def boundaries(document=BOUNDARY):
    return lambda arn: document if arn == BOUNDARY_ARN else {"Statement": []}


class CheckBoundariesTest(unittest.TestCase):
    def test_a_policy_within_its_boundary_passes(self):
        report = check(plan(policy({"Effect": "Allow", "Action": "dynamodb:UpdateItem", "Resource": TABLE})), boundaries())

        self.assertEqual([], report.errors)
        self.assertEqual(1, report.checked)

    def test_an_action_missing_from_the_boundary_fails(self):
        report = check(plan(policy({"Effect": "Allow", "Action": ["dynamodb:UpdateItem", "dynamodb:GetItem"], "Resource": TABLE})), boundaries())

        self.assertEqual(1, len(report.errors))
        self.assertIn("dynamodb:GetItem on " + TABLE, report.errors[0])

    def test_a_resource_outside_the_boundary_fails(self):
        report = check(plan(policy({"Effect": "Allow", "Action": "dynamodb:UpdateItem", "Resource": TABLE + "-other"})), boundaries())

        self.assertEqual(1, len(report.errors))

    def test_a_wildcard_resource_of_the_policy_needs_part_of_it_allowed(self):
        logs = {"Effect": "Allow", "Action": "logs:PutLogEvents", "Resource": "arn:aws:logs:eu-west-3:123:log-group:/aws/lambda/app-feeds:*"}
        broad = {"Effect": "Allow", "Action": "logs:CreateLogStream", "Resource": "*"}

        self.assertEqual([], check(plan(policy(logs, broad)), boundaries()).errors)

    def test_a_deny_of_the_boundary_wins(self):
        denying = {"Statement": BOUNDARY["Statement"] + [{"Effect": "Deny", "Action": "dynamodb:*", "Resource": "*"}]}

        report = check(plan(policy({"Effect": "Allow", "Action": "dynamodb:UpdateItem", "Resource": TABLE})), boundaries(denying))

        self.assertEqual(1, len(report.errors))

    def test_a_role_without_boundary_and_the_deny_statements_are_not_checked(self):
        allow_all = policy({"Effect": "Allow", "Action": "s3:*", "Resource": "*"})
        self.assertEqual([], check(plan(allow_all, boundary=None), boundaries()).errors)
        deny = policy({"Effect": "Deny", "Action": "s3:*", "Resource": "*"})
        self.assertEqual(0, check(plan(deny), boundaries()).checked)

    def test_the_managed_policies_and_the_unknown_policies_are_reported_not_checked(self):
        report = check(plan(None, attachments=["arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole"]), boundaries())

        self.assertEqual([], report.errors)
        self.assertEqual(2, len(report.skipped))

    def test_a_policy_not_known_until_apply_is_checked_as_applied(self):
        p = plan(None)
        p["resource_changes"][1]["change"]["before"] = {
            "role": "app-feeds", "policy": policy({"Effect": "Allow", "Action": "dynamodb:GetItem", "Resource": TABLE}),
        }

        report = check(p, boundaries())

        self.assertEqual(1, len(report.errors))
        self.assertEqual([], report.skipped)
        self.assertIn("checked as applied", report.as_applied[0])

    def test_a_role_created_by_the_plan_is_found_by_its_reference(self):
        p = plan(policy({"Effect": "Allow", "Action": "dynamodb:GetItem", "Resource": TABLE}))
        p["resource_changes"][1]["change"]["after"]["role"] = None
        p["configuration"] = {"root_module": {"resources": [
            {"address": "aws_iam_role_policy.p0", "expressions": {"role": {"references": ["aws_iam_role.feeds.id", "aws_iam_role.feeds"]}}},
        ]}}

        self.assertEqual(1, len(check(p, boundaries()).errors))

    def test_the_actions_ignore_case_and_the_wildcards_match(self):
        self.assertTrue(matches("dynamodb:Get*", "DynamoDB:GetItem", ignore_case=True))
        self.assertFalse(matches("arn:aws:s3:::bucket/*", "arn:aws:s3:::bucket"))
        boundary = statements({"Statement": [{"Effect": "Allow", "Action": "s3:*", "Resource": "arn:aws:s3:::b/*"}]})
        self.assertTrue(allowed(boundary, "s3:PutObject", "arn:aws:s3:::b/reports/*"))
        self.assertFalse(allowed(boundary, "s3:PutObject", "arn:aws:s3:::other/x"))

    def test_a_role_of_a_module_is_found_by_its_reference(self):
        p = plan(policy({"Effect": "Allow", "Action": "dynamodb:GetItem", "Resource": TABLE}))
        p["resource_changes"][0]["address"] = "module.feeds.aws_iam_role.feeds"
        p["resource_changes"][1]["address"] = "module.feeds.aws_iam_role_policy.p0"
        p["resource_changes"][1]["change"]["after"]["role"] = None
        p["configuration"] = {"root_module": {"module_calls": {"feeds": {"module": {"resources": [
            {"address": "aws_iam_role_policy.p0", "expressions": {"role": {"references": ["module.feeds.aws_iam_role.feeds"]}}},
        ]}}}}}

        self.assertEqual(1, len(check(p, boundaries()).errors))

    def test_a_policy_of_a_role_unknown_and_a_not_action_statement_are_reported(self):
        p = plan(policy({"Effect": "Allow", "NotAction": "iam:*", "Resource": "*"}))
        self.assertEqual(1, len(check(p, boundaries()).skipped))
        p["resource_changes"][1]["change"]["after"]["role"] = "another-role"
        self.assertIn("role not known until apply", check(p, boundaries()).skipped[0])

    def test_a_policy_is_deleted_by_the_plan_is_not_checked(self):
        p = plan(policy({"Effect": "Allow", "Action": "s3:*", "Resource": "*"}))
        p["resource_changes"][1]["change"]["actions"] = ["delete"]

        self.assertEqual(0, check(p, boundaries()).checked)


class MainTest(unittest.TestCase):
    def run_main(self, plan_document, read_boundary):
        out = io.StringIO()
        with redirect_stdout(out):
            status = main(io.StringIO(json.dumps(plan_document)), read_boundary)
        return status, out.getvalue()

    def test_the_plan_read_from_the_input_passes_or_fails(self):
        within = plan(policy({"Effect": "Allow", "Action": "dynamodb:UpdateItem", "Resource": TABLE}))
        status, out = self.run_main(within, boundaries())
        self.assertEqual(0, status, out)
        self.assertIn("1 permissions of the role policies allowed", out)

        beyond = plan(policy({"Effect": "Allow", "Action": "dynamodb:GetItem", "Resource": TABLE}), attachments=["arn:aws:iam::aws:policy/x"])
        status, out = self.run_main(beyond, boundaries())
        self.assertEqual(1, status)
        self.assertIn("::error::aws_iam_role_policy.p0", out)
        self.assertIn("skipped: aws_iam_role_policy_attachment.a0", out)
        self.assertIn("make bootstrap", out)

        applied = plan(None)
        applied["resource_changes"][1]["change"]["before"] = {"policy": policy({"Effect": "Allow", "Action": "dynamodb:UpdateItem", "Resource": TABLE})}
        status, out = self.run_main(applied, boundaries())
        self.assertEqual(0, status, out)
        self.assertIn("as applied: aws_iam_role_policy.p0", out)

    def test_a_boundary_not_read_fails(self):
        def denied(arn):
            raise subprocess.CalledProcessError(254, ["aws"], stderr="AccessDenied\n")

        status, out = self.run_main(plan(policy({"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"})), denied)

        self.assertEqual(1, status)
        self.assertIn("::error::boundary not read: AccessDenied", out)


if __name__ == "__main__":
    unittest.main()

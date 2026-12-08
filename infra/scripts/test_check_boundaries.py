"""Tests of check_boundaries.py: python3 -m unittest discover -s infra/scripts"""

import json
import unittest

from check_boundaries import allowed, check, matches, statements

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


if __name__ == "__main__":
    unittest.main()

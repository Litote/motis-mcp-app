#!/usr/bin/env python3
"""Checks that the permissions boundaries of the roles of a Terraform plan allow their inline policies.

The roles of infra/ have a permissions boundary created by bootstrap/: an action that a role policy allows but its
boundary does not is denied at run time, silently (an AccessDenied in the logs of the function). This script reads the
plan (`terraform show -json <plan>`, on its standard input), and for each role with a boundary, the boundary as applied in AWS (bootstrap/ as
last applied, not as committed): every action of an Allow statement of its inline policies, on each of its resources,
must be allowed by an Allow statement of the boundary, and denied by none of its Deny statements.

A resource with a wildcard (e.g. `*`) needs the boundary to allow the action on part of it only: the boundary narrowing
a broad grant is its purpose. A policy not known until apply (its document citing a resource changed by the plan, e.g.
the ARN of a function updated by each deploy) is checked as applied, its value before the plan, and reported: the ARNs
it cites do not change. Not checked, and reported: the managed policies attached (an AWS managed policy grants on `*`,
narrowed by the boundary), the new policies not known until apply, the roles not known until apply, and the statements
with NotAction or NotResource. The conditions of the statements are ignored: a conditional Allow of the boundary counts as an Allow.

Usage: terraform show -json <plan> | check_boundaries.py; the boundaries are read with the AWS CLI (iam:GetPolicy,
iam:GetPolicyVersion).
Exit status 1 when an action is not allowed by its boundary.
"""

import json
import re
import subprocess
import sys
from dataclasses import dataclass, field
from functools import lru_cache


@dataclass
class Statement:
    effect: str
    actions: list
    resources: list
    unsupported: str = ""


@dataclass
class Report:
    errors: list = field(default_factory=list)
    skipped: list = field(default_factory=list)
    as_applied: list = field(default_factory=list)
    checked: int = 0


def _as_list(value):
    if value is None:
        return []
    return value if isinstance(value, list) else [value]


def statements(document):
    """The statements of a policy [document] (a dict, or its JSON)."""
    if isinstance(document, str):
        document = json.loads(document)
    result = []
    for s in _as_list(document.get("Statement")):
        unsupported = ", ".join(k for k in ("NotAction", "NotResource", "NotPrincipal") if k in s)
        result.append(Statement(s.get("Effect", "Allow"), _as_list(s.get("Action")), _as_list(s.get("Resource")), unsupported))
    return result


@lru_cache(maxsize=None)
def _pattern(glob, ignore_case):
    regex = "".join(".*" if c == "*" else "." if c == "?" else re.escape(c) for c in glob)
    return re.compile(regex, re.IGNORECASE if ignore_case else 0)


def matches(glob, value, ignore_case=False):
    """True when the IAM wildcard pattern [glob] (`*`, `?`) matches [value] (the actions ignore case, not the ARNs)."""
    return _pattern(glob, ignore_case).fullmatch(value) is not None


def overlaps(glob, value, ignore_case=False):
    """True when [glob] matches [value], or [value], a pattern itself, matches part of what [glob] matches."""
    return matches(glob, value, ignore_case) or ("*" in value or "?" in value) and matches(value, glob, ignore_case)


def _is_pattern(value):
    return "*" in value or "?" in value


def _denies(statement, action, resource):
    return (statement.effect == "Deny" and not statement.unsupported
            and any(matches(a, action, ignore_case=True) for a in statement.actions)
            and any(matches(r, resource) for r in statement.resources))


def _allows(statement, action, resource):
    if statement.effect != "Allow" or statement.unsupported:
        return False
    if not any(overlaps(a, action, ignore_case=True) for a in statement.actions):
        return False
    resource_matches = overlaps if _is_pattern(resource) else matches
    return any(resource_matches(r, resource) for r in statement.resources)


def allowed(boundary, action, resource):
    """True when the [boundary] statements allow [action] on [resource]: a broad [resource] on part of it."""
    if any(_denies(s, action, resource) for s in boundary):
        return False
    return any(_allows(s, action, resource) for s in boundary)


def _config_resources(module, prefix=""):
    for r in module.get("resources", []):
        yield prefix + r["address"], r
    for name, call in module.get("module_calls", {}).items():
        yield from _config_resources(call.get("module", {}), f"{prefix}module.{name}.")


class _Plan:
    """The roles of a plan, and the role of a policy or of an attachment."""

    def __init__(self, plan):
        self.changes = [
            c for c in plan.get("resource_changes", []) if c["change"]["actions"] != ["delete"] and c.get("mode") == "managed"
        ]
        self.roles = {c["address"]: c for c in self.changes if c["type"] == "aws_iam_role"}
        self.roles_by_name = {_after(c).get("name"): c for c in self.roles.values() if _after(c).get("name")}
        self.config = dict(_config_resources(plan.get("configuration", {}).get("root_module", {})))

    def role_of(self, change):
        name = _after(change).get("role")
        if name in self.roles_by_name:
            return self.roles_by_name[name]
        # a role created by the plan: its name not known yet, its reference in the configuration
        address = change["address"].split("[")[0]
        references = self.config.get(address, {}).get("expressions", {}).get("role", {}).get("references", [])
        return next((self.roles[r] for r in references if r in self.roles), None)


def _after(change):
    return change["change"]["after"] or {}


def _check_policy(change, role, read_boundary, report):
    """Checks the inline policy of [change], of [role] with a boundary, against it."""
    boundary_arn = _after(role)["permissions_boundary"]
    policy = _after(change).get("policy")
    if not policy:
        # not known until apply: as applied, if it was
        policy = (change["change"].get("before") or {}).get("policy")
        if not policy:
            report.skipped.append(f"{change['address']}: policy not known until apply")
            return
        report.as_applied.append(f"{change['address']}: policy not known until apply, checked as applied")
    boundary = statements(read_boundary(boundary_arn))
    for s in statements(policy):
        if s.unsupported:
            report.skipped.append(f"{change['address']}: a statement with {s.unsupported} not checked")
        elif s.effect == "Allow":
            for action, resource in ((a, r) for a in s.actions for r in s.resources):
                report.checked += 1
                if not allowed(boundary, action, resource):
                    report.errors.append(f"{change['address']} ({role['address']}): {action} on {resource} not allowed by {boundary_arn}")


def check(plan, read_boundary):
    """Checks the roles of [plan] (the JSON of `terraform show -json`) against their boundaries, read by [read_boundary]."""
    report = Report()
    roles = _Plan(plan)
    for change in roles.changes:
        if change["type"] not in ("aws_iam_role_policy", "aws_iam_role_policy_attachment"):
            continue
        role = roles.role_of(change)
        if role is None:
            report.skipped.append(f"{change['address']}: role not known until apply")
        elif not _after(role).get("permissions_boundary"):
            continue
        elif change["type"] == "aws_iam_role_policy_attachment":
            report.skipped.append(f"{change['address']}: managed policy {_after(change).get('policy_arn')} not checked")
        else:
            _check_policy(change, role, read_boundary, report)
    return report


def read_boundary_with_cli(arn):
    """The default version of the policy [arn], read with the AWS CLI."""

    def aws(*args):
        return subprocess.run(["aws", "iam", *args, "--output", "json"], check=True, capture_output=True, text=True).stdout

    version = json.loads(aws("get-policy", "--policy-arn", arn))["Policy"]["DefaultVersionId"]
    return json.loads(aws("get-policy-version", "--policy-arn", arn, "--version-id", version))["PolicyVersion"]["Document"]


def main(plan_input=sys.stdin, read_boundary=read_boundary_with_cli):
    """Checks the plan read from [plan_input]: the exit status."""
    plan = json.load(plan_input)
    try:
        report = check(plan, lru_cache(maxsize=None)(read_boundary))
    except subprocess.CalledProcessError as e:
        print(f"::error::boundary not read: {e.stderr.strip()}")
        return 1
    for as_applied in report.as_applied:
        print(f"as applied: {as_applied}")
    for skipped in report.skipped:
        print(f"skipped: {skipped}")
    for error in report.errors:
        print(f"::error::{error}")
    if report.errors:
        print(f"{len(report.errors)} permissions not allowed by the boundaries applied: add them to bootstrap/ and run "
              "`make bootstrap` (docs/AWS-DEPLOYMENT.md) before the deploy.")
        return 1
    print(f"{report.checked} permissions of the role policies allowed by their boundaries.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

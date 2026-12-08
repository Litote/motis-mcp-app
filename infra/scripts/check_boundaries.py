#!/usr/bin/env python3
"""Checks that the permissions boundaries of the roles of a Terraform plan allow their inline policies.

The roles of infra/ have a permissions boundary created by bootstrap/: an action that a role policy allows but its
boundary does not is denied at run time, silently (an AccessDenied in the logs of the function). This script reads the
plan (`terraform show -json <plan>`), and for each role with a boundary, the boundary as applied in AWS (bootstrap/ as
last applied, not as committed): every action of an Allow statement of its inline policies, on each of its resources,
must be allowed by an Allow statement of the boundary, and denied by none of its Deny statements.

A resource with a wildcard (e.g. `*`) needs the boundary to allow the action on part of it only: the boundary narrowing
a broad grant is its purpose. Not checked, and reported: the managed policies attached (an AWS managed policy grants on
`*`, narrowed by the boundary), the policies or roles not known until apply, and the statements with NotAction or
NotResource. The conditions of the statements are ignored: a conditional Allow of the boundary counts as an Allow.

Usage: check_boundaries.py <plan.json>; the boundaries are read with the AWS CLI (iam:GetPolicy, iam:GetPolicyVersion).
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


def allowed(boundary, action, resource):
    """True when the [boundary] statements allow [action] on [resource]: a broad [resource] on part of it."""
    wildcard = "*" in resource or "?" in resource

    def applies(s):
        if s.unsupported:
            return False
        if not any(overlaps(a, action, ignore_case=True) for a in s.actions):
            return False
        return any((overlaps if wildcard else matches)(r, resource) for r in s.resources)

    if any(s.effect == "Deny" and not s.unsupported and any(matches(a, action, True) for a in s.actions)
           and any(matches(r, resource) for r in s.resources) for s in boundary):
        return False
    return any(s.effect == "Allow" and applies(s) for s in boundary)


def _resources(module):
    yield from module.get("resources", [])
    for child in module.get("child_modules", []):
        yield from _resources(child)


def _config_resources(module, prefix=""):
    for r in module.get("resources", []):
        yield prefix + r["address"], r
    for name, call in module.get("module_calls", {}).items():
        yield from _config_resources(call.get("module", {}), f"{prefix}module.{name}.")


def check(plan, read_boundary):
    """Checks the roles of [plan] (the JSON of `terraform show -json`) against their boundaries, read by [read_boundary]."""
    report = Report()
    changes = [c for c in plan.get("resource_changes", []) if c["change"]["actions"] != ["delete"] and c.get("mode") == "managed"]
    roles = {c["address"]: c for c in changes if c["type"] == "aws_iam_role"}
    roles_by_name = {c["change"]["after"].get("name"): c for c in roles.values() if c["change"]["after"].get("name")}
    config = dict(_config_resources(plan.get("configuration", {}).get("root_module", {})))

    def role_of(change):
        name = change["change"]["after"].get("role")
        if name in roles_by_name:
            return roles_by_name[name]
        # a role created by the plan: its name not known yet, its reference in the configuration
        address = change["address"].split("[")[0]
        references = config.get(address, {}).get("expressions", {}).get("role", {}).get("references", [])
        return next((roles[r] for r in references if r in roles), None)

    for change in changes:
        if change["type"] == "aws_iam_role_policy_attachment":
            role = role_of(change)
            if role and role["change"]["after"].get("permissions_boundary"):
                report.skipped.append(f"{change['address']}: managed policy {change['change']['after'].get('policy_arn')} not checked")
            continue
        if change["type"] != "aws_iam_role_policy":
            continue
        role = role_of(change)
        if role is None:
            report.skipped.append(f"{change['address']}: role not known until apply")
            continue
        boundary_arn = role["change"]["after"].get("permissions_boundary")
        if not boundary_arn:
            continue
        policy = change["change"]["after"].get("policy")
        if not policy:
            report.skipped.append(f"{change['address']}: policy not known until apply")
            continue
        boundary = statements(read_boundary(boundary_arn))
        for s in statements(policy):
            if s.unsupported:
                report.skipped.append(f"{change['address']}: a statement with {s.unsupported} not checked")
                continue
            if s.effect != "Allow":
                continue
            for action in s.actions:
                for resource in s.resources:
                    report.checked += 1
                    if not allowed(boundary, action, resource):
                        report.errors.append(f"{change['address']} ({role['address']}): {action} on {resource} not allowed by {boundary_arn}")
    return report


def read_boundary_with_cli(arn):
    """The default version of the policy [arn], read with the AWS CLI."""

    def aws(*args):
        return subprocess.run(["aws", "iam", *args, "--output", "json"], check=True, capture_output=True, text=True).stdout

    version = json.loads(aws("get-policy", "--policy-arn", arn))["Policy"]["DefaultVersionId"]
    return json.loads(aws("get-policy-version", "--policy-arn", arn, "--version-id", version))["PolicyVersion"]["Document"]


def main(argv):
    if len(argv) != 2:
        print(__doc__.strip().splitlines()[-2], file=sys.stderr)
        return 2
    with open(argv[1]) as f:
        plan = json.load(f)
    try:
        report = check(plan, lru_cache(maxsize=None)(read_boundary_with_cli))
    except subprocess.CalledProcessError as e:
        print(f"::error::boundary not read: {e.stderr.strip()}")
        return 1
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
    sys.exit(main(sys.argv))

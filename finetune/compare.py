"""The answers of two models to the same cases (cases.jsonl of two generations, web/eval/finetune), in Markdown.

    python3 compare.py A B TITLE

First the figures of each: the cases kept, the tries, the time, and the defects of the answers kept that the checks of
the generator let through. Then the answers for a blind review: 1 and 2 in an order drawn for each case, the key at the
end. Only the cases with the same question in both.
"""
import json
import pathlib
import random
import re
import statistics
import sys

DEFECTS = {
    # REGIONAL_RAIL, HIGHSPEED_RAIL: the modes of MOTIS, not words for a user
    "raw mode": re.compile(r"\b[A-Z]+_[A-Z_]+\b"),
    # 294 minutes: 4 h 54
    "long minutes": re.compile(r"\b(?:9[1-9]|[1-9]\d{2,})\s?(?:min\b|minut)", re.I),
    "markdown bold": re.compile(r"\*\*"),
}


def load(folder):
    with open(pathlib.Path(folder) / "cases.jsonl", encoding="utf-8") as file:
        return {case["id"]: case for case in map(json.loads, file)}


def row(name, cases):
    kept = [c for c in cases if c["status"] == "ok"]
    asked = [c for c in cases if c.get("tries")]
    tries = sum(c["tries"] for c in asked)
    cells = [
        name,
        f"{len(kept)} of {len(cases)}",
        sum(c["status"].startswith("refused") for c in cases),
        f"{tries / len(asked):.2f}" if asked else "-",
        f"{statistics.median(c['ms'] / c['tries'] for c in asked) / 1000:.1f}" if asked else "-",
        f"{sum(c['ms'] for c in asked) / len(cases) / 1000:.1f}" if asked else "-",
        round(statistics.mean(len(c["answer"]) for c in kept)) if kept else "-",
        *(sum(bool(p.search(c["answer"])) for c in kept) for p in DEFECTS.values()),
    ]
    return "| " + " | ".join(map(str, cells)) + " |"


def main(a, b, title):
    names = [pathlib.Path(a).name, pathlib.Path(b).name]
    first, second = load(a), load(b)
    same = [i for i in first if i in second and first[i]["prompt"] == second[i]["prompt"]]
    print(f"## {title}\n")
    print(f"{len(same)} cases with the same question, of {len(first)} and {len(second)}.\n")
    head = ["model", "kept", "refused", "tries per case", "s per try (median)", "s per case", "chars", *DEFECTS]
    print("| " + " | ".join(head) + " |\n|" + "---|" * len(head))
    print(row(names[0], [first[i] for i in same]))
    print(row(names[1], [second[i] for i in same]))
    print("\n## Blind review\n")
    draw, key = random.Random(1), []
    for i in same:
        pair = [(names[0], first[i]), (names[1], second[i])]
        # nothing to compare: neither model asked (tool error...)
        if not any(case.get("tries") for _, case in pair):
            continue
        draw.shuffle(pair)
        key.append(f"{i}: 1 = {pair[0][0]}")
        print(f"### {i}\n\n> {first[i]['prompt']}\n")
        for n, (_, case) in enumerate(pair, 1):
            print(f"**{n}.** {case.get('answer') or '_' + case['status'] + '_'}\n")
    print("<details><summary>Key</summary>\n\n" + "\n".join(f"- {k}" for k in key) + "\n\n</details>")


if __name__ == "__main__":
    main(*sys.argv[1:4])

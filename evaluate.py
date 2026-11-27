"""Compare two analyzers on the same synthetic fixtures."""

import argparse
import json
import sys
from collections import Counter
from pathlib import Path
from statistics import median
from time import perf_counter

from analyze import AnalysisError, infer


FIELDS = ("date", "time", "location", "status", "userRelated")


def match_events(expected, candidates):
    """Find a one-to-one maximum matching based on annotated anchor messages."""
    eligible = [
        [i for i, candidate in enumerate(candidates) if event["anchorId"] in candidate["evidenceIds"]]
        for event in expected
    ]
    owners = {}

    def assign(event_index, visited):
        for candidate_index in eligible[event_index]:
            if candidate_index in visited:
                continue
            visited.add(candidate_index)
            if candidate_index not in owners or assign(owners[candidate_index], visited):
                owners[candidate_index] = event_index
                return True
        return False

    for index in range(len(expected)):
        assign(index, set())
    duplicate_count = len(set().union(*map(set, eligible)) - owners.keys())
    return owners, duplicate_count


def score(fixtures, results):
    by_id = {run["id"]: run for run in results}
    counts = Counter(tp=0, fp=0, fn=0, duplicates=0, errors=0, exactEvents=0, caseCount=len(fixtures))
    fields = Counter({field: 0 for field in FIELDS})
    latencies, details = [], []
    for case in fixtures:
        run = by_id[case["id"]]
        expected = case["expected"]
        candidates = run.get("candidates", [])
        owners, duplicates = match_events(expected, candidates)
        counts.update(tp=len(owners), fp=len(candidates) - len(owners),
                      fn=len(expected) - len(owners), duplicates=duplicates)
        if run["status"] == "ok":
            latencies.append(run["latencyMs"])
        else:
            counts["errors"] += 1
        errors = []
        for candidate_index, event_index in owners.items():
            actual, target = candidates[candidate_index], expected[event_index]
            mismatches = []
            for field in FIELDS:
                if actual[field] == target[field]:
                    fields[field] += 1
                else:
                    mismatches.append({"field": field, "expected": target[field], "actual": actual[field]})
            counts["exactEvents"] += not mismatches
            errors.extend(mismatches)
        details.append({
            "id": case["id"], "expected": len(expected), "candidates": len(candidates),
            "matched": len(owners), "fieldErrors": errors, **({} if run["status"] == "ok" else {"error": run["error"]}),
        })
    return {
        **counts, "expectedEvents": counts["tp"] + counts["fn"],
        "fieldMatches": {field: {"correct": fields[field], "matchedEvents": counts["tp"]} for field in FIELDS},
        "medianMs": round(median(latencies), 2) if latencies else None, "cases": details,
    }


def main():
    parser = argparse.ArgumentParser(description="합성 대화로 일정 AI를 비교합니다.")
    parser.add_argument("fixtures", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--port", type=int, default=18081)
    args = parser.parse_args()
    dataset = json.loads(args.fixtures.read_text(encoding="utf-8-sig"))
    fixtures = dataset["cases"]
    results = []
    for case in fixtures:
        start = perf_counter()
        try:
            result = infer({"schemaVersion": dataset["schemaVersion"], "messages": case["messages"]}, args.port, 120)
        except AnalysisError as error:
            result = {"status": "error", "error": str(error)}
        results.append({"id": case["id"], "latencyMs": (perf_counter() - start) * 1000, **result})
        print(f'{case["id"]}: {result["status"]}', file=sys.stderr, flush=True)
    report = {"dataset": args.fixtures.name, "llm": score(fixtures, results), "llmResults": results}
    if args.baseline:
        baseline = json.loads(args.baseline.read_text(encoding="utf-8-sig"))
        report["currentAi"] = score(fixtures, baseline["results"])
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 1 if report["llm"]["errors"] else 0


if __name__ == "__main__":
    sys.exit(main())

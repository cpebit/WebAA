#!/usr/bin/env python3
"""Audit the existing Gradle runtime/test reports using public Maven coordinates.

No source, credentials, project paths, or unknown/private group coordinates
leave the runner. This advisory lookup is not a comprehensive security proof.
"""
import datetime
import json
import pathlib
import re
import sys
import urllib.request

# Reviewed public dependency namespaces in the existing resolved inventories.
PUBLIC_GROUPS = (
    "androidx.", "com.google.", "com.github.topjohnwu.libsu",
    "com.jakewharton.android.repackaged", "com.joaomgcd", "com.linkedin.dexmaker",
    "com.almworks.sqlite4java", "com.ibm.icu", "javax.annotation", "javax.inject",
    "junit", "org.bouncycastle", "org.conscrypt", "org.greenrobot", "org.hamcrest",
    "org.java-websocket", "org.jetbrains", "org.jspecify", "org.mockito",
    "org.objenesis", "org.ow2.asm", "org.robolectric", "org.slf4j", "org.yaml",
)
COORD = re.compile(r"([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+):([A-Za-z0-9_.+-]+)")


def parse_report(path):
    coordinates, excluded = set(), set()
    for line in path.read_text(encoding="utf-8").splitlines():
        entry = re.search(r"(?:\+---|\\---) (.*)$", line)
        if not entry:
            continue
        value = entry.group(1)
        if "FAILED" in value or value.endswith(" (n)"):
            raise ValueError(f"Unresolved dependency in {path.name}")
        if value.startswith("project ") or value.endswith(" (c)"):
            continue
        value = re.sub(r" \(\*\)$", "", value)
        if " -> " in value:
            requested, selected = value.split(" -> ", 1)
            value = selected if ":" in selected else ":".join(requested.split(":")[:2]) + ":" + selected
        match = COORD.fullmatch(value)
        if not match:
            raise ValueError(f"Unsupported Gradle report entry in {path.name}: {value}")
        group, artifact, version = match.groups()
        if not any(group == p or group.startswith(p if p.endswith(".") else p + ".") for p in PUBLIC_GROUPS):
            excluded.add(value)
            continue
        coordinates.add((f"{group}:{artifact}", version))
    if not coordinates:
        raise ValueError(f"No resolved public dependencies in {path.name}")
    return coordinates, excluded


def lookup(coordinates):
    results = {coordinate: set() for coordinate in coordinates}
    pending = [(coordinate, None) for coordinate in sorted(coordinates)]
    # OSV returns ordered results; handle per-query pagination explicitly.
    seen_pages = set()
    while pending:
        batch, pending = pending[:100], pending[100:]
        queries = []
        for (name, version), token in batch:
            query = {"package": {"ecosystem": "Maven", "name": name}, "version": version}
            if token:
                query["page_token"] = token
            queries.append(query)
        request = urllib.request.Request(
            "https://api.osv.dev/v1/querybatch",
            data=json.dumps({"queries": queries}).encode(),
            headers={"Content-Type": "application/json"},
        )
        with urllib.request.urlopen(request, timeout=45) as response:
            data = json.load(response)["results"]
        if len(data) != len(batch):
            raise RuntimeError("OSV result count mismatch")
        for (coordinate, _), result in zip(batch, data):
            if "error" in result:
                raise RuntimeError("OSV query returned an error")
            results[coordinate].update(v["id"] for v in result.get("vulns", []))
            token = result.get("next_page_token")
            if token:
                key = (coordinate, token)
                if key in seen_pages:
                    raise RuntimeError("Repeated OSV pagination token")
                seen_pages.add(key)
                pending.append(key)
    return results


def main(directory):
    runtime, runtime_excluded = parse_report(directory / "runtime.txt")
    tests, test_excluded = parse_report(directory / "tests.txt")
    result = {
        "queried_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "source": "OSV Maven querybatch",
        "runtime_count": len(runtime),
        "test_count": len(tests),
        "excluded_runtime": sorted(runtime_excluded),
        "excluded_tests": sorted(test_excluded),
    }
    target = directory / "osv-advisories.json"
    try:
        advisories = lookup(runtime | tests)
        result["status"] = "completed"
        result["packages"] = [
            {"package": name, "version": version, "runtime": (name, version) in runtime,
             "test": (name, version) in tests, "advisories": sorted(advisories[(name, version)])}
            for name, version in sorted(runtime | tests)
        ]
        print(f"OSV queried {len(advisories)} unique public coordinates; "
              f"{sum(bool(ids) for ids in advisories.values())} matched advisories")
    except Exception as error:
        result["status"] = "failed"
        result["error"] = str(error)
        raise
    finally:
        target.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main(pathlib.Path(sys.argv[1]))

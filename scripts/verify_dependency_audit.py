#!/usr/bin/env python3
"""Compare real Gradle dependency graphs with the reviewed dependency inventory."""
import argparse
from collections import defaultdict
import difflib
import json
from pathlib import Path


def grouped_entries(by_classpath):
    """Store each entry once, grouped by the classpaths in which it occurs."""
    memberships = defaultdict(list)
    for classpath, entries in sorted(by_classpath.items()):
        for entry in sorted(entries):
            memberships[entry].append(classpath)
    groups = defaultdict(list)
    for entry, classpaths in sorted(memberships.items()):
        groups[tuple(classpaths)].append(entry)
    return [
        {"classpaths": list(classpaths), "entries": entries}
        for classpaths, entries in sorted(groups.items())
    ]


def shared_version_errors(versions, reference, consumers, modules):
    errors = []
    for module in modules:
        expected = versions.get(reference, {}).get(module)
        for consumer in consumers:
            actual = versions.get(consumer, {}).get(module)
            if expected is None or actual != expected:
                errors.append(
                    f"{consumer} / {reference}: {module} selects {actual} / {expected}"
                )
    return errors


def inventory(report):
    classpaths = report["classpaths"]
    if not classpaths:
        raise ValueError("No resolvable dependency classpaths were reported")
    components = {}
    versions = {}
    selections = {}
    errors = []
    for name, graph in sorted(classpaths.items()):
        components[name] = set()
        versions[name] = {}
        selections[name] = set()
        for component in graph["components"]:
            components[name].add(component["id"])
            module = component["module"]
            if module is not None:
                version = component["version"]
                previous = versions[name].setdefault(module, version)
                if previous != version:
                    errors.append(f"{name}: {module} has versions {previous} and {version}")
        for edge in graph["edges"]:
            if edge["selected"] is None:
                errors.append(f"{name}: {edge['from']} -> {edge['requested']}: {edge['failure']}")
                continue
            if (
                edge["module"] is not None
                and edge["module"] == edge["selectedModule"]
                and edge["version"]
                and edge["version"] != edge["selectedVersion"]
            ):
                selections[name].add(f"{edge['requested']} -> {edge['selected']}")
                if edge["from"] == graph["root"] and not edge["constraint"]:
                    errors.append(
                        f"{name}: direct request {edge['requested']} "
                        f"resolves to {edge['selected']}"
                    )

    # Android compile/runtime classpaths intentionally contain different sets
    # of modules, but common modules must agree on the version.
    for name, compile_versions in versions.items():
        if not name.endswith("CompileClasspath"):
            continue
        runtime_name = name.removesuffix("CompileClasspath") + "RuntimeClasspath"
        if runtime_name not in versions:
            errors.append(f"{name}: corresponding runtime classpath is missing")
            continue
        runtime_versions = versions[runtime_name]
        for module in sorted(compile_versions.keys() & runtime_versions.keys()):
            if compile_versions[module] != runtime_versions[module]:
                errors.append(
                    f"{name} / {runtime_name}: {module} selects "
                    f"{compile_versions[module]} / {runtime_versions[module]}"
                )

    # The shared HTTP client is tested in infrared and runs in both APKs.
    app_debug = ":app:standardDebugRuntimeClasspath"
    app_release = ":app:standardReleaseRuntimeClasspath"
    if ":infrared:debugRuntimeClasspath" in versions:
        errors.extend(shared_version_errors(
            versions, app_debug,
            (app_release, ":infrared:debugRuntimeClasspath", ":infrared:releaseRuntimeClasspath",
             ":remo-test:debugRuntimeClasspath", ":remo-test:releaseRuntimeClasspath"),
            ("com.squareup.okhttp3:okhttp", "com.squareup.okio:okio", "com.squareup.okio:okio-jvm"),
        ))

    # remo-test includes maintenance instrumentation that runs in LAMI's
    # process; these classes can be supplied by the instrumentation APK first.
    remo_test = ":remo-test:debugAndroidTestRuntimeClasspath"
    if remo_test in versions:
        for app in (app_debug, app_release):
            errors.extend(shared_version_errors(
                versions, app, (remo_test,),
                ("androidx.lifecycle:lifecycle-common", "androidx.lifecycle:lifecycle-common-jvm",
                 "org.jetbrains.kotlinx:kotlinx-coroutines-core", "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm"),
            ))
    if errors:
        raise ValueError("\n".join(errors))

    return {
        "schema_version": 1,
        "classpaths": sorted(classpaths),
        "declarations": {name: sorted(entries) for name, entries in sorted(report["declarations"].items())},
        "resolved": grouped_entries(components),
        # Include version requests overridden by conflict resolution, platform
        # constraints, or the tested app. A new request is reviewable even
        # when Gradle still selects the previously approved version.
        "version_selections": grouped_entries(selections),
    }


def formatted(value):
    return json.dumps(value, indent=2, ensure_ascii=False) + "\n"


def verify(actual, expected):
    if actual == expected:
        return
    diff = difflib.unified_diff(
        formatted(expected).splitlines(),
        formatted(actual).splitlines(),
        fromfile="reviewed inventory",
        tofile="resolved inventory",
        lineterm="",
    )
    output = "\n".join(line for _, line in zip(range(240), diff))
    raise ValueError(
        "Dependency inventory changed. Review the graph and dependencyInsight before updating it.\n"
        + output
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--graph", required=True, type=Path)
    parser.add_argument("--baseline", required=True, type=Path)
    parser.add_argument("--write-baseline", action="store_true", help="Save a deliberately reviewed inventory")
    args = parser.parse_args()
    try:
        actual = inventory(json.loads(args.graph.read_text()))
        if args.write_baseline:
            args.baseline.write_text(formatted(actual))
        else:
            verify(actual, json.loads(args.baseline.read_text()))
        print(f"Dependency audit: {len(actual['classpaths'])} classpaths verified")
    except (OSError, ValueError, KeyError) as exc:
        parser.exit(1, f"Dependency audit failed: {exc}\n")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Verify published KMP Maven coordinates (.pom, .module, artifacts, and Android .so)."""

from __future__ import annotations

import argparse
import json
import pathlib
import sys
import xml.etree.ElementTree as ET
import zipfile

TARGET_SUFFIX = {
    "android": "android",
    "jvm": "jvm",
    "iosArm64": "iosarm64",
    "iosSimulatorArm64": "iossimulatorarm64",
    "wasmJs": "wasm-js",
}


def fail(msg: str) -> None:
    print(f"ERROR: {msg}", file=sys.stderr)
    sys.exit(1)


def verify_bom(repo: pathlib.Path, version: str) -> None:
    bom_dir = repo / "weft-bom" / version
    pom = bom_dir / f"weft-bom-{version}.pom"
    module = bom_dir / f"weft-bom-{version}.module"
    if not pom.is_file():
        fail(f"Missing BOM pom: {pom}")
    if not module.is_file():
        fail(f"Missing BOM module metadata: {module}")
    root = ET.parse(pom).getroot()
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    deps = {
        (
            d.findtext("m:groupId", default="", namespaces=ns),
            d.findtext("m:artifactId", default="", namespaces=ns),
            d.findtext("m:version", default="", namespaces=ns),
        )
        for d in root.findall(".//m:dependencyManagement//m:dependency", ns)
    }
    for artifact in ("weft-core", "weft-compose"):
        if ("dev.weft", artifact, version) not in deps:
            fail(f"BOM {pom} missing constraint dev.weft:{artifact}:{version}")


def verify_kmp_module(repo: pathlib.Path, artifact: str, version: str, targets: list[str]) -> None:
    root_dir = repo / artifact / version
    module_path = root_dir / f"{artifact}-{version}.module"
    pom_path = root_dir / f"{artifact}-{version}.pom"
    if not pom_path.is_file():
        fail(f"Missing root pom: {pom_path}")
    if not module_path.is_file():
        fail(f"Missing root module metadata: {module_path}")

    meta = json.loads(module_path.read_text(encoding="utf-8"))
    if meta.get("formatVersion") != "1.1":
        fail(f"Unexpected .module formatVersion in {module_path}: {meta.get('formatVersion')}")

    available_urls = {
        v["available-at"]["url"]
        for v in meta.get("variants", [])
        if "available-at" in v and "url" in v["available-at"]
    }

    for t in targets:
        suffix = TARGET_SUFFIX.get(t)
        if suffix is None:
            fail(f"Unknown target name: {t}")
        sub_artifact = f"{artifact}-{suffix}"
        expected_url = f"../../{sub_artifact}/{version}/{sub_artifact}-{version}.module"
        if expected_url not in available_urls:
            fail(f"{module_path} missing available-at entry for target '{t}': {expected_url}")

        sub_dir = repo / sub_artifact / version
        sub_module = sub_dir / f"{sub_artifact}-{version}.module"
        sub_pom = sub_dir / f"{sub_artifact}-{version}.pom"
        if not sub_module.is_file() or not sub_pom.is_file():
            fail(f"Missing target metadata for {sub_artifact}:{version} in {sub_dir}")

        if t == "android":
            aar = sub_dir / f"{sub_artifact}-{version}.aar"
            if not aar.is_file() or aar.stat().st_size == 0:
                fail(f"Missing or empty Android AAR: {aar}")
            if artifact == "weft-core":
                with zipfile.ZipFile(aar) as zf:
                    if "jni/arm64-v8a/libweft_core.so" not in zf.namelist():
                        fail(f"{aar} missing jni/arm64-v8a/libweft_core.so")
        elif t == "jvm":
            jar = sub_dir / f"{sub_artifact}-{version}.jar"
            if not jar.is_file() or jar.stat().st_size == 0:
                fail(f"Missing or empty JVM JAR: {jar}")
        else:
            klib = sub_dir / f"{sub_artifact}-{version}.klib"
            if not klib.is_file() or klib.stat().st_size == 0:
                fail(f"Missing or empty KLIB: {klib}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Verify Weft KMP Maven metadata")
    parser.add_argument("--version", required=True, help="Published artifact version")
    parser.add_argument(
        "--targets",
        default="android,jvm,iosArm64,iosSimulatorArm64,wasmJs",
        help="Comma-separated KMP targets to verify",
    )
    parser.add_argument(
        "--m2-repo",
        default=str(pathlib.Path.home() / ".m2" / "repository" / "dev" / "weft"),
        help="Path to dev/weft in Maven repository",
    )
    args = parser.parse_args()
    repo = pathlib.Path(args.m2_repo)
    targets = [t.strip() for t in args.targets.split(",") if t.strip()]

    verify_bom(repo, args.version)
    verify_kmp_module(repo, "weft-core", args.version, targets)
    verify_kmp_module(repo, "weft-compose", args.version, targets)
    print(f"verify_maven_metadata: OK (version={args.version}, targets={','.join(targets)})")


if __name__ == "__main__":
    main()

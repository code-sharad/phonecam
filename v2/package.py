"""Build a portable PhoneCam v2 preview archive for a supported native target."""

import argparse
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[1]
TARGETS = {
    "x86_64-unknown-linux-gnu": ("linux-x86_64", "", "gztar"),
    "x86_64-pc-windows-msvc": ("windows-x86_64", ".exe", "zip"),
}
PACKAGES = {"phonecam-cli": "phonecam-v2", "phonecam-ui": "phonecam-ui"}


def make_archive(stage, archive_format):
    if archive_format == "zip":
        path = stage.with_suffix(".zip")
        # Cargo registry archives can give notices a Unix epoch timestamp.
        # Clamp those timestamps to the range that ZIP can represent.
        with zipfile.ZipFile(
            path, "w", compression=zipfile.ZIP_DEFLATED, strict_timestamps=False
        ) as archive:
            for file in sorted(stage.rglob("*")):
                if file.is_file():
                    archive.write(file, file.relative_to(stage.parent))
        return path
    return Path(shutil.make_archive(str(stage), archive_format, stage.parent, stage.name))


def write_dependency_inventory(stage, metadata):
    packages = {package["id"]: package for package in metadata["packages"]}
    nodes = {node["id"]: node for node in metadata["resolve"]["nodes"]}
    pending = [
        package_id for package_id in metadata["workspace_members"]
        if packages[package_id]["name"] in PACKAGES
    ]
    dependencies = {}
    components = []
    while pending:
        package_id = pending.pop()
        if package_id in dependencies:
            continue
        required = sorted({
            dep["pkg"] for dep in nodes[package_id]["deps"]
            if any(kind["kind"] != "dev" for kind in dep["dep_kinds"])
        })
        pending.extend(required)
        dependencies[package_id] = required
        package = packages[package_id]
        name = package["name"]
        version = package["version"]
        component = {
            "type": "application" if name in PACKAGES else "library",
            "bom-ref": package_id,
            "name": name,
            "version": version,
        }
        if package["license"]:
            component["licenses"] = [{"expression": package["license"].replace("/", " OR ")}]
        components.append(component)
        if package["source"] is None:
            continue
        source_dir = Path(package["manifest_path"]).parent
        notices = {
            file for pattern in ("LICENSE*", "LICENCE*", "COPYING*", "NOTICE*", "COPYRIGHT*")
            for file in source_dir.glob(pattern) if file.is_file()
        }
        if package["license_file"]:
            notices.add(source_dir / package["license_file"])
        if package["source"].startswith("git+https://github.com/anomalyco/rune"):
            rune_root = next(
                directory for directory in (source_dir, *source_dir.parents)
                if (directory / ".git").exists()
            )
            notices.add(rune_root / "LICENSE")
            if name == "rune":
                notices.add(rune_root / "THIRD_PARTY_NOTICES.md")
            if name == "rune-text-fonts":
                notices.update((source_dir / "assets").glob("*-LICENSE.txt"))
        if notices:
            license_dir = stage / "licenses" / f"{name}-{version}"
            license_dir.mkdir(parents=True, exist_ok=True)
            for file in sorted(notices):
                shutil.copy2(file, license_dir / file.name)

    sbom = {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "version": 1,
        "components": sorted(components, key=lambda component: component["bom-ref"]),
        "dependencies": [
            {"ref": ref, "dependsOn": required} for ref, required in sorted(dependencies.items())
        ],
    }
    (stage / "sbom.cdx.json").write_text(json.dumps(sbom, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=TARGETS)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    platform, extension, archive_format = TARGETS[args.target]
    workspace = ROOT / "v2"
    cargo_flags = ["--locked", "--offline"] if args.offline else ["--locked"]
    metadata = json.loads(subprocess.check_output(
        ["cargo", "metadata", "--format-version", "1", "--filter-platform", args.target, *cargo_flags],
        cwd=workspace,
    ))
    subprocess.run(
        ["cargo", "build", "--release", "--target", args.target, *cargo_flags,
         "-p", "phonecam-cli", "-p", "phonecam-ui"],
        cwd=workspace,
        check=True,
    )

    binaries = Path(metadata["target_directory"]) / args.target / "release"
    dist = ROOT / "dist"
    dist.mkdir(exist_ok=True)
    archive_name = f"PhoneCam-v2-preview-{platform}"
    with tempfile.TemporaryDirectory(dir=dist) as temp:
        stage = Path(temp) / archive_name
        stage.mkdir()
        for binary in PACKAGES.values():
            shutil.copy2(binaries / f"{binary}{extension}", stage)
        for path in (ROOT / "LICENSE", ROOT / "NOTICE", workspace / "README.md"):
            shutil.copy2(path, stage)
        write_dependency_inventory(stage, metadata)
        archive = make_archive(stage, archive_format)
        output = dist / archive.name
        archive.replace(output)
        print(output)


if __name__ == "__main__":
    main()

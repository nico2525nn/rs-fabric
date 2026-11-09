#!/usr/bin/env python3
"""Fetch and launch the official Minecraft 1.20.1 client with an offline profile."""

from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import urllib.parse
import urllib.request
import zipfile


GAME_VERSION = "1.20.1"
VERSION_MANIFEST_URL = "https://launchermeta.mojang.com/mc/game/version_manifest_v2.json"
ALLOWED_DOWNLOAD_HOSTS = {
    "launchermeta.mojang.com",
    "piston-meta.mojang.com",
    "piston-data.mojang.com",
    "libraries.minecraft.net",
    "resources.download.minecraft.net",
}
MAX_MANIFEST_BYTES = 8 * 1024 * 1024
MAX_ASSET_BYTES = 1024 * 1024 * 1024
MAX_NATIVE_UNPACKED_BYTES = 512 * 1024 * 1024
DOWNLOAD_WORKERS = 8
DOWNLOAD_BLOCK_BYTES = 1024 * 1024
PLACEHOLDER = re.compile(r"\$\{([^}]+)\}")


def persistent_directory(path, label):
    path = Path(path).expanduser()
    if path.is_symlink():
        raise ValueError(f"{label} must not be a symlink: {path}")
    path = path.resolve()
    if path == Path("/tmp") or Path("/tmp") in path.parents:
        raise ValueError(f"{label} must remain on persistent storage: {path}")
    path.mkdir(parents=True, exist_ok=True)
    return path


def checked_url(url):
    parsed = urllib.parse.urlparse(url)
    if (
        parsed.scheme != "https"
        or parsed.hostname not in ALLOWED_DOWNLOAD_HOSTS
        or parsed.username is not None
        or parsed.password is not None
        or parsed.port not in (None, 443)
        or parsed.fragment
    ):
        raise ValueError(f"refusing untrusted Minecraft artifact URL: {url!r}")
    return url


def safe_relative_path(root, relative):
    relative = PurePosixPath(str(relative))
    if relative.is_absolute() or not relative.parts or any(part in ("", ".", "..") for part in relative.parts):
        raise ValueError(f"unsafe relative artifact path: {str(relative)!r}")
    root = Path(root).resolve()
    path = root.joinpath(*relative.parts)
    if root not in path.resolve(strict=False).parents:
        raise ValueError(f"artifact path escaped its cache root: {relative}")
    return path


def sha1_file(path):
    digest = hashlib.sha1()
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(DOWNLOAD_BLOCK_BYTES), b""):
            digest.update(block)
    return digest.hexdigest()


def sha256_file(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(DOWNLOAD_BLOCK_BYTES), b""):
            digest.update(block)
    return digest.hexdigest()


def _verify_file(path, expected_sha1, expected_size):
    path = Path(path)
    if path.is_symlink() or not path.is_file():
        return False
    if expected_size is not None and path.stat().st_size != expected_size:
        return False
    if expected_sha1 is not None and sha1_file(path) != expected_sha1.lower():
        return False
    return True


def download_checked(url, destination, *, expected_sha1=None, expected_size=None, max_bytes=None):
    url = checked_url(url)
    if expected_sha1 is not None and re.fullmatch(r"[0-9a-fA-F]{40}", expected_sha1) is None:
        raise ValueError("expected Minecraft artifact SHA-1 must contain 40 hexadecimal digits")
    if expected_size is not None and (type(expected_size) is not int or expected_size < 0):
        raise ValueError("expected Minecraft artifact size must be a nonnegative integer")
    if max_bytes is not None and (type(max_bytes) is not int or max_bytes < 0):
        raise ValueError("Minecraft artifact size bound must be a nonnegative integer")
    destination = Path(destination)
    if destination.is_symlink():
        raise ValueError(f"refusing a symlinked cache artifact: {destination}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists():
        if _verify_file(destination, expected_sha1, expected_size):
            return destination
        raise RuntimeError(f"cached official artifact failed its recorded digest: {destination}")

    partial = destination.with_name(destination.name + ".download-part")
    if partial.is_symlink():
        raise ValueError(f"refusing a symlinked partial artifact: {partial}")
    partial.unlink(missing_ok=True)
    request = urllib.request.Request(
        url,
        headers={"User-Agent": "rs-fabric-m2-headless-client/1.0"},
    )
    digest = hashlib.sha1()
    total = 0
    try:
        with urllib.request.urlopen(request, timeout=45) as response, partial.open("xb") as output:
            checked_url(response.geturl())
            declared = response.headers.get("Content-Length")
            if declared is not None and expected_size is not None and int(declared) != expected_size:
                raise RuntimeError(f"download length header mismatch for {url}")
            while True:
                block = response.read(DOWNLOAD_BLOCK_BYTES)
                if not block:
                    break
                total += len(block)
                if max_bytes is not None and total > max_bytes:
                    raise RuntimeError(f"official asset exceeded its size bound: {url}")
                if expected_size is not None and total > expected_size:
                    raise RuntimeError(f"official artifact exceeded its declared size: {url}")
                digest.update(block)
                output.write(block)
            output.flush()
            os.fsync(output.fileno())
        if expected_size is not None and total != expected_size:
            raise RuntimeError(f"downloaded size mismatch for {url}: {total} != {expected_size}")
        actual_sha1 = digest.hexdigest()
        if expected_sha1 is not None and actual_sha1 != expected_sha1.lower():
            raise RuntimeError(f"downloaded SHA-1 mismatch for {url}")
        os.replace(partial, destination)
    except BaseException:
        partial.unlink(missing_ok=True)
        raise
    return destination


def official_metadata(cache_root, progress=None):
    cache_root = persistent_directory(cache_root, "Minecraft client cache")
    metadata_root = cache_root / "metadata"
    manifest_path = metadata_root / "version_manifest_v2.json"
    if not manifest_path.is_file():
        download_checked(
            VERSION_MANIFEST_URL,
            manifest_path,
            max_bytes=MAX_MANIFEST_BYTES,
        )
    elif manifest_path.is_symlink() or manifest_path.stat().st_size > MAX_MANIFEST_BYTES:
        raise RuntimeError(f"invalid cached version manifest: {manifest_path}")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    versions = [entry for entry in manifest.get("versions", []) if entry.get("id") == GAME_VERSION]
    if len(versions) != 1 or versions[0].get("type") != "release":
        raise RuntimeError("the official launcher manifest has no unique Minecraft 1.20.1 release")
    version_entry = versions[0]
    version_path = metadata_root / "1.20.1.json"
    if not version_path.is_file():
        download_checked(
            version_entry["url"],
            version_path,
            expected_sha1=version_entry["sha1"],
            max_bytes=MAX_MANIFEST_BYTES,
        )
    elif not _verify_file(version_path, version_entry["sha1"], None):
        raise RuntimeError("cached Minecraft 1.20.1 metadata failed the official manifest SHA-1")
    version = json.loads(version_path.read_text(encoding="utf-8"))
    if version.get("id") != GAME_VERSION or version.get("mainClass") != "net.minecraft.client.main.Main":
        raise RuntimeError("official Minecraft metadata has an unexpected version or main class")
    if progress:
        progress("official-version-metadata-verified")
    return cache_root, manifest_path, version_path, version


def os_rule_matches(rule, *, os_name="linux", os_arch="x86_64", os_version=None):
    selected = rule.get("os")
    if not selected:
        return True
    if selected.get("name") not in (None, os_name):
        return False
    if selected.get("arch") and re.fullmatch(selected["arch"], os_arch) is None:
        return False
    if selected.get("version"):
        if os_version is None or re.search(selected["version"], os_version) is None:
            return False
    return True


def rules_allow(rules, features, *, os_name="linux", os_arch="x86_64", os_version=None):
    if not rules:
        return True
    allowed = False
    for rule in rules:
        if not os_rule_matches(rule, os_name=os_name, os_arch=os_arch, os_version=os_version):
            continue
        rule_features = rule.get("features", {})
        if any(features.get(name, False) is not required for name, required in rule_features.items()):
            continue
        action = rule.get("action")
        if action not in ("allow", "disallow"):
            raise ValueError(f"unsupported Minecraft launcher rule action: {action!r}")
        allowed = action == "allow"
    return allowed


def _flatten_argument_value(value):
    if isinstance(value, str):
        return [value]
    if isinstance(value, list) and all(isinstance(item, str) for item in value):
        return value
    raise ValueError(f"unsupported Minecraft launch argument: {value!r}")


def select_arguments(items, features, *, os_name="linux", os_arch="x86_64", os_version=None):
    result = []
    for item in items:
        if isinstance(item, str):
            result.append(item)
        elif isinstance(item, dict):
            if rules_allow(
                item.get("rules"),
                features,
                os_name=os_name,
                os_arch=os_arch,
                os_version=os_version,
            ):
                result.extend(_flatten_argument_value(item["value"]))
        else:
            raise ValueError(f"unsupported Minecraft launch argument record: {item!r}")
    return result


def substitute_arguments(arguments, values):
    result = []
    for argument in arguments:
        def substitute(match):
            name = match.group(1)
            if name not in values:
                raise ValueError(f"unrecognized Minecraft launch placeholder: {name}")
            return str(values[name])

        result.append(PLACEHOLDER.sub(substitute, argument))
    if any("${" in argument for argument in result):
        raise ValueError("Minecraft launch arguments contain an unresolved placeholder")
    return result


def offline_player_uuid(username):
    digest = bytearray(hashlib.md5(("OfflinePlayer:" + username).encode("utf-8")).digest())
    digest[6] = (digest[6] & 0x0F) | 0x30
    digest[8] = (digest[8] & 0x3F) | 0x80
    import uuid

    return str(uuid.UUID(bytes=bytes(digest)))


def download_libraries(cache_root, version, progress=None):
    library_root = cache_root / "libraries"
    artifact_paths = []
    native_archives = []
    seen_artifacts = set()
    seen_native_archives = set()
    libraries = version.get("libraries", [])
    for index, library in enumerate(libraries):
        if not rules_allow(library.get("rules"), {}):
            continue
        downloads = library.get("downloads", {})
        artifact = downloads.get("artifact")
        name_parts = library.get("name", "").split(":")
        classifier = name_parts[3] if len(name_parts) > 3 else None
        supported_linux_native = classifier in (
            "natives-linux",
            "natives-linux-x86_64",
            "natives-linux-x64",
        )
        if artifact and (not classifier or not classifier.startswith("natives-") or supported_linux_native):
            path = safe_relative_path(library_root, artifact["path"])
            downloaded = download_checked(
                artifact["url"],
                path,
                expected_sha1=artifact["sha1"],
                expected_size=artifact["size"],
            )
            if classifier and classifier.startswith("natives-"):
                if downloaded not in seen_native_archives:
                    native_archives.append(downloaded)
                    seen_native_archives.add(downloaded)
            elif downloaded not in seen_artifacts:
                artifact_paths.append(downloaded)
                seen_artifacts.add(downloaded)
        natives = library.get("natives", {})
        classifier_template = natives.get("linux")
        if classifier_template:
            classifier = classifier_template.replace("${arch}", "64")
            native = downloads.get("classifiers", {}).get(classifier)
            if native is None:
                raise RuntimeError(f"missing official Linux native classifier for {library.get('name')}")
            path = safe_relative_path(library_root, native["path"])
            downloaded = download_checked(
                native["url"],
                path,
                expected_sha1=native["sha1"],
                expected_size=native["size"],
            )
            if downloaded not in seen_native_archives:
                native_archives.append(downloaded)
                seen_native_archives.add(downloaded)
        if progress and (index + 1 == len(libraries) or (index + 1) % 20 == 0):
            progress(f"official-libraries-verified={index + 1}/{len(libraries)}")
    client = version.get("downloads", {}).get("client")
    if not client:
        raise RuntimeError("official Minecraft metadata has no client JAR download")
    client_jar = download_checked(
        client["url"],
        cache_root / "versions" / GAME_VERSION / f"{GAME_VERSION}.jar",
        expected_sha1=client["sha1"],
        expected_size=client["size"],
    )
    return artifact_paths, native_archives, client_jar


def prepare_assets(cache_root, version, progress=None):
    descriptor = version.get("assetIndex")
    if not descriptor:
        raise RuntimeError("official Minecraft metadata has no asset index")
    if int(descriptor.get("totalSize", 0)) > MAX_ASSET_BYTES:
        raise RuntimeError("official Minecraft 1.20.1 asset bundle exceeds the configured 1 GiB bound")
    index_path = cache_root / "assets" / "indexes" / f"{descriptor['id']}.json"
    download_checked(
        descriptor["url"],
        index_path,
        expected_sha1=descriptor["sha1"],
        expected_size=descriptor["size"],
        max_bytes=MAX_MANIFEST_BYTES,
    )
    index = json.loads(index_path.read_text(encoding="utf-8"))
    objects = index.get("objects")
    if not isinstance(objects, dict) or not objects:
        raise RuntimeError("official Minecraft asset index contains no objects")
    total_declared = sum(item.get("size", 0) for item in objects.values())
    if total_declared > MAX_ASSET_BYTES:
        raise RuntimeError("official Minecraft asset objects exceed the configured 1 GiB bound")

    def fetch_asset(item):
        digest = item.get("hash")
        size = item.get("size")
        if not isinstance(digest, str) or re.fullmatch(r"[0-9a-f]{40}", digest) is None:
            raise ValueError("official asset index contains an invalid SHA-1")
        if type(size) is not int or size < 0:
            raise ValueError("official asset index contains an invalid size")
        url = f"https://resources.download.minecraft.net/{digest[:2]}/{digest}"
        path = cache_root / "assets" / "objects" / digest[:2] / digest
        return download_checked(url, path, expected_sha1=digest, expected_size=size, max_bytes=MAX_ASSET_BYTES)

    assets_by_hash = {}
    for item in objects.values():
        digest = item.get("hash")
        size = item.get("size")
        if not isinstance(digest, str) or re.fullmatch(r"[0-9a-f]{40}", digest) is None:
            raise ValueError("official asset index contains an invalid SHA-1")
        if type(size) is not int or size < 0:
            raise ValueError("official asset index contains an invalid size")
        previous = assets_by_hash.setdefault(digest, size)
        if previous != size:
            raise ValueError(f"official asset index assigns conflicting sizes to {digest}")

    completed = 0
    with ThreadPoolExecutor(max_workers=DOWNLOAD_WORKERS) as executor:
        futures = [
            executor.submit(fetch_asset, {"hash": digest, "size": size})
            for digest, size in assets_by_hash.items()
        ]
        for future in as_completed(futures):
            future.result()
            completed += 1
            if progress and (completed % 500 == 0 or completed == len(futures)):
                progress(f"official-assets-verified={completed}/{len(futures)}")

    if index.get("virtual") or index.get("map_to_resources"):
        virtual_root = cache_root / "assets" / "virtual" / descriptor["id"]
        virtual_root.mkdir(parents=True, exist_ok=True)
        for logical_name, item in objects.items():
            source = cache_root / "assets" / "objects" / item["hash"][:2] / item["hash"]
            target = safe_relative_path(virtual_root, logical_name)
            target.parent.mkdir(parents=True, exist_ok=True)
            if target.exists() or target.is_symlink():
                if target.is_symlink() or not _verify_file(target, item["hash"], item["size"]):
                    raise RuntimeError(f"invalid virtual Minecraft asset already exists: {target}")
                continue
            shutil.copyfile(source, target)
    if progress:
        progress(f"official-asset-index={descriptor['id']}-verified")
    return descriptor["id"], index_path, len(objects)


def extract_natives(native_archives, native_directory):
    native_directory = persistent_directory(native_directory, "Minecraft native library directory")
    unpacked = 0
    for archive in native_archives:
        with zipfile.ZipFile(archive) as jar:
            for entry in jar.infolist():
                if entry.is_dir() or not entry.filename.endswith(".so"):
                    continue
                relative = PurePosixPath(entry.filename)
                if relative.is_absolute() or any(part in ("", ".", "..") for part in relative.parts):
                    raise RuntimeError(f"unsafe native path in official library: {entry.filename!r}")
                unpacked += entry.file_size
                if unpacked > MAX_NATIVE_UNPACKED_BYTES:
                    raise RuntimeError("official Minecraft native libraries exceed the 512 MiB bound")
                destination = native_directory / relative.name
                content = jar.read(entry)
                if destination.is_symlink():
                    raise RuntimeError(f"refusing a symlinked official native library: {destination}")
                if destination.exists():
                    if destination.is_symlink() or destination.read_bytes() != content:
                        raise RuntimeError(f"conflicting official native library: {destination.name}")
                    continue
                destination.write_bytes(content)
    if not any(native_directory.glob("*.so")):
        raise RuntimeError("official Minecraft client has no extracted Linux shared libraries")
    return native_directory


def launch_command(
    *,
    jdk17_home,
    cache_root,
    game_directory,
    temp_directory,
    native_directory,
    version,
    artifact_paths,
    client_jar,
    username,
    host,
    port,
    width=1280,
    height=720,
):
    if not re.fullmatch(r"[A-Za-z0-9_]{1,16}", username):
        raise ValueError("offline Minecraft username must be 1–16 ASCII letters, digits, or underscores")
    if host != "127.0.0.1" or type(port) is not int or not 1 <= port <= 65535:
        raise ValueError("headless official-client probe is restricted to a valid loopback endpoint")
    if not (64 <= width <= 16384 and 64 <= height <= 16384):
        raise ValueError("Minecraft client window dimensions are outside the safe bounds")
    jdk17_home = Path(jdk17_home).resolve(strict=True)
    java = jdk17_home / "bin" / "java"
    if not java.is_file() or not os.access(java, os.X_OK):
        raise ValueError(f"pinned Java 17 executable is unavailable: {java}")
    cache_root = Path(cache_root).resolve(strict=True)
    game_directory = persistent_directory(game_directory, "Minecraft disposable game directory")
    temp_directory = persistent_directory(temp_directory, "Minecraft client TMPDIR")
    native_directory = Path(native_directory).resolve(strict=True)
    classpath = os.pathsep.join(str(path) for path in [*artifact_paths, client_jar])
    values = {
        "auth_player_name": username,
        "version_name": GAME_VERSION,
        "game_directory": str(game_directory),
        "assets_root": str(cache_root / "assets"),
        "assets_index_name": version["assetIndex"]["id"],
        "auth_uuid": offline_player_uuid(username),
        "auth_access_token": "0",
        "clientid": "00000000-0000-0000-0000-000000000000",
        "auth_xuid": "0",
        "user_type": "legacy",
        "version_type": "release",
        "resolution_width": str(width),
        "resolution_height": str(height),
        "natives_directory": str(native_directory),
        "launcher_name": "RS-Fabric headless client validation",
        "launcher_version": "1.0",
        "classpath": classpath,
        "quickPlayPath": str(game_directory / "quickPlayLog.json"),
        "quickPlayMultiplayer": f"{host}:{port}",
    }
    features = {
        "is_demo_user": False,
        "has_custom_resolution": True,
        "has_quick_plays_support": True,
        "is_quick_play_singleplayer": False,
        "is_quick_play_multiplayer": True,
        "is_quick_play_realms": False,
    }
    jvm = select_arguments(version.get("arguments", {}).get("jvm", []), features)
    game = select_arguments(version.get("arguments", {}).get("game", []), features)
    logging = version.get("logging", {}).get("client")
    if logging:
        descriptor = logging["file"]
        log_config = download_checked(
            descriptor["url"],
            cache_root / "assets" / "log_configs" / descriptor["id"],
            expected_sha1=descriptor["sha1"],
            expected_size=descriptor["size"],
        )
        values["path"] = str(log_config)
        jvm.append(logging["argument"])

    jvm = substitute_arguments(jvm, values)
    game = substitute_arguments(game, values)
    if game.count("--quickPlayPath") != 1 or game.count("--quickPlayMultiplayer") != 1:
        raise RuntimeError("official Minecraft metadata did not provide direct multiplayer quick-play arguments")
    if "--server" in game or "--port" in game:
        raise RuntimeError("unsupported legacy server arguments appeared in the official Minecraft metadata")
    return [
        str(java),
        "-Xms512m",
        "-Xmx2g",
        f"-Djava.io.tmpdir={temp_directory}",
        f"-Djna.tmpdir={temp_directory}",
        f"-Dorg.lwjgl.system.SharedLibraryExtractPath={native_directory}",
        *jvm,
        version["mainClass"],
        *game,
    ]


def prepare_official_client(cache_root, native_directory, progress=None):
    cache_root, manifest_path, version_path, version = official_metadata(cache_root, progress)
    artifact_paths, native_archives, client_jar = download_libraries(cache_root, version, progress)
    asset_index, asset_index_path, asset_count = prepare_assets(cache_root, version, progress)
    native_directory = extract_natives(native_archives, native_directory)
    return {
        "cacheRoot": str(cache_root),
        "versionManifest": str(manifest_path),
        "versionManifestSha256": sha256_file(manifest_path),
        "versionMetadata": str(version_path),
        "versionMetadataSha1": sha1_file(version_path),
        "clientJar": str(client_jar),
        "clientJarSha1": sha1_file(client_jar),
        "clientJarSha256": sha256_file(client_jar),
        "libraryCount": len(artifact_paths),
        "nativeLibraryCount": len(native_archives),
        "assetIndex": asset_index,
        "assetIndexPath": str(asset_index_path),
        "assetCount": asset_count,
        "nativeDirectory": str(native_directory),
        "mainClass": version["mainClass"],
        "version": version,
        "artifactPaths": artifact_paths,
        "clientJarPath": client_jar,
    }


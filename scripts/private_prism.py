"""Stage a private Prism data root so CLI launches cannot reach a running UI."""

import json
import os
from pathlib import Path
import shutil

USER_GAME_DATA = frozenset(
    {
        "saves",
        "backups",
        "screenshots",
        "logs",
        "crash-reports",
        "server-resource-packs",
        "resourcepacks",
        "shaderpacks",
        "options.txt",
        "optionsof.txt",
        "optionsshaders.txt",
        "servers.dat",
        "servers.dat_old",
        "usercache.json",
        "usernamecache.json",
    }
)
PRIVATE_LAUNCHER_SETTINGS = (
    "[General]\n"
    "ApplicationTheme=system\n"
    "AutomaticJavaDownload=false\n"
    "AutomaticJavaSwitch=false\n"
    "IconTheme=pe_colored\n"
    "IgnoreJavaWizard=true\n"
    "Language=en_US\n"
    "PastebinURL=\n"
    "UserAskedAboutAutomaticJavaDownload=true\n"
)


def _is_within(path, parent):
    return path == parent or parent in path.parents


def _copied_instance_has_symlink(instance_source):
    game_data_directory = instance_source / "minecraft"
    for directory, subdirectories, filenames in os.walk(instance_source, followlinks=False):
        current = Path(directory)
        if current == game_data_directory:
            subdirectories[:] = [name for name in subdirectories if name not in USER_GAME_DATA]
            filenames = [name for name in filenames if name not in USER_GAME_DATA]
        if any((current / name).is_symlink() for name in (*subdirectories, *filenames)):
            return True
    return False


def _ignore_user_game_data(instance_source, directory, names):
    if Path(directory) != instance_source / "minecraft":
        return []
    return [name for name in names if name in USER_GAME_DATA]


def _write_private_launcher_settings(target_root):
    settings_path = target_root / "prismlauncher.cfg"
    descriptor = os.open(settings_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8") as output:
        output.write(PRIVATE_LAUNCHER_SETTINGS)
    os.chmod(settings_path, 0o600)


def _stage_shared_cache_view(source, target, *, writable_subdirectory=None):
    """Link immutable cache files into private directories and copy mutable metadata."""
    source = Path(source)
    target = Path(target)
    target.mkdir(mode=0o700)
    for directory, subdirectories, filenames in os.walk(source, followlinks=False):
        current = Path(directory)
        relative = current.relative_to(source)
        destination_directory = target / relative
        destination_directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        subdirectories.sort()
        filenames.sort()
        for name in subdirectories:
            source_directory = current / name
            if source_directory.is_symlink():
                raise RuntimeError(f"shared Prism cache contains a symlink: {source_directory}")
            (destination_directory / name).mkdir(mode=0o700, exist_ok=True)
        for name in filenames:
            source_file = current / name
            if source_file.is_symlink() or not source_file.is_file():
                raise RuntimeError(f"shared Prism cache contains an unsafe file: {source_file}")
            destination_file = destination_directory / name
            if writable_subdirectory is not None and writable_subdirectory in relative.parts:
                shutil.copy2(source_file, destination_file)
                os.chmod(destination_file, source_file.stat().st_mode & 0o777 | 0o200)
            else:
                destination_file.symlink_to(source_file)
    if writable_subdirectory is not None:
        (target / writable_subdirectory).mkdir(mode=0o700, parents=True, exist_ok=True)


def _assert_cache_tree_is_regular(path):
    """Reject links and special files before a writable cache directory is copied."""
    with os.scandir(path) as entries:
        for entry in entries:
            entry_path = Path(entry.path)
            if entry.is_symlink():
                raise RuntimeError(f"writable Prism cache contains a symlink: {entry_path}")
            if entry.is_dir(follow_symlinks=False):
                _assert_cache_tree_is_regular(entry_path)
            elif not entry.is_file(follow_symlinks=False):
                raise RuntimeError(f"writable Prism cache contains an unsupported entry: {entry_path}")


def stage_private_prism_root(source_root, instance_id, target_root, expected_profile_name):
    """Copy only the active account and marked test instance into a new data root.

    Prism forwards CLI launch requests to an existing process when both use the
    same data path. A distinct root gives the private-display test its own
    Prism process. Asset and library cache files are linked individually into
    private writable directory trees while their source paths remain read-only in
    Flatpak. Asset indexes are copied writable, and the smaller meta, cache, and
    metacache entries are copied separately. Existing worlds, backups, screenshots, logs,
    server lists, resource packs, shader packs, and window options are not copied.
    """
    source_root = Path(source_root).resolve(strict=True)
    target_root = Path(target_root).resolve()
    if target_root == source_root or _is_within(target_root, source_root):
        raise ValueError("private Prism data root must be outside the source Prism root")
    if target_root.exists() or target_root.is_symlink():
        raise FileExistsError(f"private Prism data root already exists: {target_root}")
    if Path("/tmp") == target_root or _is_within(target_root, Path("/tmp")):
        raise ValueError("private Prism data root must be on persistent storage, not /tmp")
    if not instance_id or Path(instance_id).name != instance_id or instance_id in {".", ".."}:
        raise ValueError("Prism instance ID must be one directory name")

    accounts_path = source_root / "accounts.json"
    source_instances = source_root / "instances"
    instance_source = source_instances / instance_id
    if (
        not accounts_path.is_file()
        or accounts_path.is_symlink()
        or not source_instances.is_dir()
        or source_instances.is_symlink()
        or not instance_source.is_dir()
        or instance_source.is_symlink()
    ):
        raise RuntimeError("source Prism root is missing accounts or the dedicated test instance")
    if _copied_instance_has_symlink(instance_source):
        raise RuntimeError("dedicated Prism test instance must not contain symlinks")

    try:
        account_document = json.loads(accounts_path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise RuntimeError("cannot read Prism account data for the isolated test root") from error
    if not isinstance(account_document, dict) or not isinstance(account_document.get("accounts"), list):
        raise RuntimeError("Prism account data has an unsupported structure")
    active_accounts = [
        account
        for account in account_document["accounts"]
        if isinstance(account, dict) and account.get("active") is True
    ]
    if (
        len(active_accounts) != 1
        or active_accounts[0].get("type") != "MSA"
        or not isinstance(active_accounts[0].get("profile"), dict)
        or active_accounts[0]["profile"].get("name") != expected_profile_name
    ):
        raise RuntimeError("Prism account data does not match the validated active Microsoft profile")

    shared_caches = {}
    for name in ("assets", "libraries"):
        cache = source_root / name
        if not cache.is_dir() or cache.is_symlink():
            raise RuntimeError(f"Prism shared cache directory is missing or unsafe: {name}")
        shared_caches[name] = cache
    writable_caches = {}
    for name in ("meta", "metacache", "cache"):
        cache = source_root / name
        if cache.is_symlink():
            raise RuntimeError(f"Prism writable cache path is unsafe: {name}")
        if cache.exists() and not (cache.is_dir() or cache.is_file()):
            raise RuntimeError(f"Prism writable cache path has an unsupported type: {name}")
        if cache.is_dir():
            _assert_cache_tree_is_regular(cache)
        writable_caches[name] = cache if cache.exists() else None

    target_root.parent.mkdir(parents=True, exist_ok=True)
    target_root.mkdir(mode=0o700)
    try:
        isolated_accounts = dict(account_document)
        isolated_accounts["accounts"] = active_accounts
        accounts_output = target_root / "accounts.json"
        descriptor = os.open(accounts_output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, "w", encoding="utf-8") as output:
            json.dump(isolated_accounts, output, separators=(",", ":"))
            output.write("\n")
        os.chmod(accounts_output, 0o600)
        _write_private_launcher_settings(target_root)

        instances_directory = target_root / "instances"
        instances_directory.mkdir(mode=0o700)
        instance_target = instances_directory / instance_id
        shutil.copytree(
            instance_source,
            instance_target,
            ignore=lambda directory, names: _ignore_user_game_data(
                instance_source, directory, names
            ),
            symlinks=True,
        )
        if _copied_instance_has_symlink(instance_target):
            raise RuntimeError("copied Prism test instance unexpectedly contains symlinks")
        for name, cache in shared_caches.items():
            _stage_shared_cache_view(
                cache,
                target_root / name,
                writable_subdirectory="indexes" if name == "assets" else None,
            )
        for name, cache in writable_caches.items():
            if cache is None:
                if name == "metacache":
                    (target_root / name).touch(mode=0o600)
                else:
                    (target_root / name).mkdir(mode=0o700)
            elif cache.is_dir():
                copied_cache = target_root / name
                shutil.copytree(cache, copied_cache, symlinks=True)
                _assert_cache_tree_is_regular(copied_cache)
            else:
                shutil.copy2(cache, target_root / name)
                os.chmod(target_root / name, 0o600)
    except BaseException:
        shutil.rmtree(target_root, ignore_errors=True)
        raise

    return target_root


def prism_filesystem_options(source_root, private_root):
    """Expose read-only cache backing paths and the private writable cache view."""
    source_root = Path(source_root).resolve(strict=True)
    return (
        f"--filesystem={source_root / 'assets'}:ro",
        f"--filesystem={source_root / 'libraries'}:ro",
        f"--filesystem={Path(private_root).resolve(strict=True)}",
    )

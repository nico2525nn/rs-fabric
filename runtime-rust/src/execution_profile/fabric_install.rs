use std::{
    collections::BTreeMap,
    ffi::OsStr,
    fs,
    io::Read,
    path::{Component, Path, PathBuf},
};

use serde_json::Value;
use sha2::{Digest, Sha256};
use zip::ZipArchive;

use super::{encode_hex, launch_agent_sha256};
use crate::bounded_io::open_regular_file;

const MAX_LAUNCH_JAR_BYTES: u64 = 64 * 1024 * 1024;
const MAX_SERVER_JAR_BYTES: u64 = 64 * 1024 * 1024;
const MAX_ARCHIVE_ENTRIES: usize = 65_536;
const MAX_MANIFEST_BYTES: u64 = 128 * 1024;
const MAX_LAUNCH_PROPERTIES_BYTES: u64 = 64 * 1024;
const MAX_INSTALLER_SETTINGS_BYTES: u64 = 16 * 1024;
const MAX_MOD_DESCRIPTOR_BYTES: u64 = 512 * 1024;
const MINECRAFT_1_20_1_SERVER_SHA256: &str =
    "3af73a9dc5a102e38147946360dd27d4d70bae7055bf91cf2151cd5d121b79e0";
const PINNED_FABRIC_LOADER_VERSION: &str = "0.19.5";
const PINNED_FABRIC_LOADER_SHA256: &str =
    "93044e4dd46de5d8136701292f05e868da096d2c9fddb4793e4fdbcc63efc695";
// These hashes bind the M3 pre-bind properties override, player-session bridge, Java authorization
// bridge, inventory callback thread boundary, separate player-action and durable world-receipt
// deadlines, durable playerdata readback and crash recovery,
// verified canonical/`.dat_old` recovery-source provenance without trusting numeric temps,
// recovery-only Rust authority restoration, callback-failure latch, and installed-session world
// readiness identity, plus receipt-gate preservation when a client disconnects during a durable
// world commit and Java-owned revision-only same-world startup recovery, to the reviewed runtime
// implementation. The frontend pin also binds asynchronous StorageIoWorker completion and the
// process-local exact-region M3 tick fence, and the bounded asynchronous playerdata force/readback
// worker with its combined durable-I/O tick fence, post-force duplicate-save suppression, and player
// close deferral through the matching durable receipt. It also binds opt-in save timing diagnostics
// to the exact durable action through synchronous server and chunk-batch save paths. It also binds
// asynchronous region-force failure injection to the exact durability worker. It binds final M3
// participant file and parent forcing plus persisted NBT readback to a bounded worker and the
// combined durable-I/O tick fence. It binds Vanilla's bounded Stone placement to the Rust world
// permit and exact playerdata transition and post-receipt packet release. It also binds exact
// participant readback to the committed and pending authority-owner provenance persisted in that
// participant. It also binds an exact Rust-authorized player START that is cancelled and replanned
// to the existing Java fallback when AFTER callback interest is registered before its STOP commit.
// Update these hashes only with a reviewed frontend/bridge build. The frontend digest binds the
// per-generation Java player connections, post-acknowledged fallback-crash baseline forcing, and
// safe loaded-air view selection for sequential cross-cell action fixtures, server raycast yaw
// synchronization, callback-interest Java fallback with tracked-cell write fencing, and the
// exact START/STOP fallback replan, test-only shared view for concurrent action starts,
// matched-ABORT clearing of observed START accounting before the next serialized generation,
// and durable-receipt promotion with an Air-target START restricted to ABORT without requiring
// its now-stale target to remain the player's current view-ray hit, and the exact vanilla
// dimension binding, explicit player-chunk loading, and dimension-local durable region force/readback
// for Nether and End actions, including the pre-mutation Glass baseline force/readback and
// explicit dirty marking for the exact target chunk before each durable action save, plus the
// End-only safe fixture position passed through the verified JVM option channel with a
// dimension-local clear-forward-cell check for the second sequential durable action;
// the digest also binds the opt-in transport-only Overworld-to-Nether-to-End fixture, whose
// post-Rust-ACK teleports preserve one exact Java player and network handler while a headless
// Protocol 763 client verifies both vanilla Respawn identities and performs ordered durable
// Glass-to-Air actions at the same coordinate in Nether and End on one connection. The
// exact one-cell Fabric callback profile binds the Glass-to-Gold callback implementation
// to that same traveled session; the separate headless smoke verifies Fabric restart and
// Protocol 763 Chunk Data readback; the post-region-force crash probe is also pinned to its
// exact dimension-scoped callback target and the End Gold durable-recovery readback gate;
// the bridge digest binds the generation-scoped bounded mailboxes and their exact player-dimension
// permit projection used by the M3 Rust-to-Fabric session transport.
const PINNED_M3_FRONTEND_MOD_SHA256: &str =
    "cb7c0bbf59d307124a19598f063414fd558bb93104be4addad86cdfd58915891";
const PINNED_M3_BRIDGE_JAR_SHA256: &str =
    "6e2bbf40ff6ac500f3d128ed0509c6eb4774d0f277d6a73d6514a4c861402219";
const MAX_M3_RUNTIME_ARTIFACT_BYTES: u64 = 64 * 1024 * 1024;

const FABRIC_SERVER_MAIN: &str = "net.fabricmc.loader.impl.launch.knot.KnotServer";
const FABRIC_INSTALLER_WRAPPER_MAIN: &str =
    "net.fabricmc.loader.impl.launch.server.FabricServerLauncher";

#[derive(Debug)]
pub(super) struct FabricServerInstallation {
    pub(super) classpath: String,
    pub(super) main_class: String,
    pub(super) minecraft_version: String,
    pub(super) fabric_loader_version: String,
    pub(super) fabric_api_version: String,
    pub(super) server_jar: PathBuf,
    pub(super) server_jar_sha256: String,
}

pub(super) fn inspect(game_directory: &Path) -> Result<FabricServerInstallation, String> {
    let game_directory = game_directory
        .canonicalize()
        .map_err(|error| format!("cannot resolve Fabric server directory: {error}"))?;
    let launcher_jar = game_directory.join("fabric-server-launch.jar");
    let launcher_manifest = read_zip_entry(
        &launcher_jar,
        "META-INF/MANIFEST.MF",
        MAX_MANIFEST_BYTES,
        "Fabric installer launcher manifest",
        MAX_LAUNCH_JAR_BYTES,
    )?;
    let manifest = parse_manifest(&launcher_manifest)?;
    let main_class = manifest
        .get("main-class")
        .ok_or_else(|| "Fabric installer launcher manifest has no Main-Class".to_string())?;
    if main_class != FABRIC_INSTALLER_WRAPPER_MAIN {
        return Err(format!(
            "unsupported Fabric installer server launcher class: expected {FABRIC_INSTALLER_WRAPPER_MAIN:?}, got {main_class:?}"
        ));
    }
    let classpath_attribute = manifest
        .get("class-path")
        .ok_or_else(|| "Fabric installer launcher manifest has no Class-Path".to_string())?;
    let classpath_entries =
        resolve_manifest_classpath(&game_directory, &launcher_jar, classpath_attribute)?;
    let classpath = std::env::join_paths(&classpath_entries)
        .map_err(|error| format!("cannot encode Fabric installer classpath: {error}"))?
        .into_string()
        .map_err(|_| "Fabric installer classpath contains a non-UTF-8 path".to_string())?;
    let launch_properties = read_zip_entry(
        &launcher_jar,
        "fabric-server-launch.properties",
        MAX_LAUNCH_PROPERTIES_BYTES,
        "Fabric installer launch properties",
        MAX_LAUNCH_JAR_BYTES,
    )?;
    let launch_properties = parse_properties(&launch_properties)?;
    let configured_main = launch_properties
        .get("launch.mainClass")
        .ok_or_else(|| "Fabric installer launch properties have no launch.mainClass".to_string())?;
    if configured_main != FABRIC_SERVER_MAIN {
        return Err(format!(
            "Fabric installer selects an unsupported server main class: expected {FABRIC_SERVER_MAIN:?}, got {configured_main:?}"
        ));
    }

    let loader_jars = classpath_entries
        .iter()
        .filter_map(|entry| {
            entry
                .file_name()
                .and_then(|name| name.to_str())
                .filter(|name| name.starts_with("fabric-loader-") && name.ends_with(".jar"))
                .map(|_| entry)
        })
        .collect::<Vec<_>>();
    let loader_jar = match loader_jars.as_slice() {
        [loader_jar] => *loader_jar,
        [] => return Err("Fabric installer classpath does not contain Fabric Loader".into()),
        _ => return Err("Fabric installer classpath contains multiple Fabric Loaders".into()),
    };
    let expected_loader_filename = format!("fabric-loader-{PINNED_FABRIC_LOADER_VERSION}.jar");
    if loader_jar.file_name().and_then(|name| name.to_str())
        != Some(expected_loader_filename.as_str())
    {
        return Err(format!(
            "unsupported Fabric Loader artifact; expected {expected_loader_filename:?}, got {}",
            loader_jar.display()
        ));
    }
    let loader_digest = launch_agent_sha256(loader_jar, "pinned Fabric Loader artifact")?;
    if loader_digest != PINNED_FABRIC_LOADER_SHA256 {
        return Err(format!(
            "Fabric Loader {PINNED_FABRIC_LOADER_VERSION} has an unexpected SHA-256: {loader_digest}"
        ));
    }
    let descriptor = read_zip_entry(
        loader_jar,
        "fabric.mod.json",
        MAX_MOD_DESCRIPTOR_BYTES,
        "Fabric Loader metadata",
        MAX_LAUNCH_JAR_BYTES,
    )?;
    let (loader_id, fabric_loader_version) = read_mod_identity(&descriptor, loader_jar)?;
    if loader_id != "fabricloader" || fabric_loader_version != PINNED_FABRIC_LOADER_VERSION {
        return Err(format!(
            "Fabric Loader artifact metadata mismatch: expected fabricloader {PINNED_FABRIC_LOADER_VERSION}, got {loader_id} {fabric_loader_version}"
        ));
    }

    let server_jar = configured_server_jar(&game_directory)?;
    let server_jar_bytes = read_regular_artifact(
        &server_jar,
        MAX_SERVER_JAR_BYTES,
        "Mojang Minecraft server bundle",
    )?;
    let server_jar_sha256 = encode_hex(&Sha256::digest(&server_jar_bytes));
    if server_jar_sha256 != MINECRAFT_1_20_1_SERVER_SHA256 {
        return Err(format!(
            "Mojang server.jar is not the pinned Minecraft 1.20.1 artifact: SHA-256 {server_jar_sha256}"
        ));
    }

    Ok(FabricServerInstallation {
        classpath,
        // Start KnotServer directly. The installer wrapper's manifest uses
        // paths relative to its original install directory, while the Rust
        // runtime relocates every classpath artifact into a private snapshot.
        // Its only setup effect is supplying fabric.gameJarPath, which the
        // runtime sets to the pinned server bundle snapshot itself.
        main_class: configured_main.clone(),
        minecraft_version: "1.20.1".into(),
        fabric_loader_version,
        fabric_api_version: discover_fabric_api_version(&game_directory.join("mods"))?,
        server_jar,
        server_jar_sha256,
    })
}

fn configured_server_jar(game_directory: &Path) -> Result<PathBuf, String> {
    let settings_path = game_directory.join("fabric-server-launcher.properties");
    let settings_path = require_regular_install_file(
        game_directory,
        &settings_path,
        "Fabric server launcher settings",
    )?;
    let settings_bytes = read_regular_artifact(
        &settings_path,
        MAX_INSTALLER_SETTINGS_BYTES,
        "Fabric server launcher settings",
    )?;
    let settings = parse_properties(&settings_bytes)?;
    validate_server_jar_setting(&settings)?;
    Ok(game_directory.join("server.jar"))
}

fn validate_server_jar_setting(settings: &BTreeMap<String, String>) -> Result<(), String> {
    match settings.get("serverJar").map(String::as_str) {
        Some("server.jar") => Ok(()),
        Some(other) => Err(format!(
            "Fabric Installer must select the pinned server.jar, got {other:?}"
        )),
        None => Err(
            "Fabric Installer settings must explicitly name the pinned server.jar; refusing an implicit launcher write"
                .into(),
        ),
    }
}

fn resolve_manifest_classpath(
    game_directory: &Path,
    launcher_jar: &Path,
    value: &str,
) -> Result<Vec<PathBuf>, String> {
    if value.trim().is_empty() {
        return Err("Fabric installer launcher classpath is empty".into());
    }
    require_regular_install_file(game_directory, launcher_jar, "Fabric installer launch JAR")?;
    let mut result = Vec::new();
    for reference in value.split_ascii_whitespace() {
        if reference.contains(['%', '\\', ':', '\0']) {
            return Err(format!(
                "Fabric installer classpath entry has unsupported URL encoding or separators: {reference:?}"
            ));
        }
        let relative = Path::new(reference);
        if relative.as_os_str().is_empty()
            || relative.is_absolute()
            || relative
                .components()
                .any(|component| !matches!(component, Component::Normal(_)))
        {
            return Err(format!(
                "Fabric installer classpath entry is not a safe relative path: {reference:?}"
            ));
        }
        result.push(require_regular_install_file(
            game_directory,
            &game_directory.join(relative),
            "Fabric installer library",
        )?);
        if result.len() > super::MAX_CLASSPATH_ENTRIES {
            return Err(format!(
                "Fabric installer classpath exceeds the {}-entry limit",
                super::MAX_CLASSPATH_ENTRIES
            ));
        }
    }
    let mut unique = result.clone();
    unique.sort();
    unique.dedup();
    if unique.len() != result.len() {
        return Err("Fabric installer classpath contains duplicate artifacts".into());
    }
    Ok(result)
}

fn require_regular_install_file(
    game_directory: &Path,
    path: &Path,
    description: &str,
) -> Result<PathBuf, String> {
    let relative = path.strip_prefix(game_directory).map_err(|_| {
        format!(
            "{description} escapes the selected Fabric server directory: {}",
            path.display()
        )
    })?;
    let mut cursor = game_directory.to_path_buf();
    for component in relative.components() {
        let Component::Normal(name) = component else {
            return Err(format!(
                "{description} has an unsafe path: {}",
                path.display()
            ));
        };
        cursor.push(name);
        let metadata = fs::symlink_metadata(&cursor).map_err(|error| {
            format!("cannot inspect {description} {}: {error}", cursor.display())
        })?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "{description} must not be a symbolic link: {}",
                cursor.display()
            ));
        }
    }
    let metadata = fs::metadata(path)
        .map_err(|error| format!("cannot inspect {description} {}: {error}", path.display()))?;
    if !metadata.is_file() {
        return Err(format!(
            "{description} is not a regular file: {}",
            path.display()
        ));
    }
    path.canonicalize()
        .map_err(|error| format!("cannot resolve {description} {}: {error}", path.display()))
}

fn read_regular_artifact(
    path: &Path,
    maximum_bytes: u64,
    description: &str,
) -> Result<Vec<u8>, String> {
    let mut file = open_regular_file(path, description)?;
    let metadata = file
        .metadata()
        .map_err(|error| format!("cannot inspect {description} {}: {error}", path.display()))?;
    if metadata.len() > maximum_bytes {
        return Err(format!(
            "{description} exceeds the {maximum_bytes}-byte limit: {}",
            path.display()
        ));
    }
    let mut bytes = Vec::with_capacity(metadata.len() as usize);
    file.read_to_end(&mut bytes)
        .map_err(|error| format!("cannot read {description} {}: {error}", path.display()))?;
    if bytes.len() as u64 != metadata.len() {
        return Err(format!(
            "{description} changed while it was read: {}",
            path.display()
        ));
    }
    Ok(bytes)
}

fn read_zip_entry(
    path: &Path,
    name: &str,
    maximum_bytes: u64,
    description: &str,
    maximum_archive_bytes: u64,
) -> Result<Vec<u8>, String> {
    read_optional_zip_entry(
        path,
        name,
        maximum_bytes,
        description,
        maximum_archive_bytes,
    )?
    .ok_or_else(|| {
        format!(
            "{description} archive does not contain {name:?}: {}",
            path.display()
        )
    })
}

fn read_optional_zip_entry(
    path: &Path,
    name: &str,
    maximum_bytes: u64,
    description: &str,
    maximum_archive_bytes: u64,
) -> Result<Option<Vec<u8>>, String> {
    let file = open_regular_file(path, description)?;
    let metadata = file
        .metadata()
        .map_err(|error| format!("cannot inspect {description} {}: {error}", path.display()))?;
    if metadata.len() > maximum_archive_bytes {
        return Err(format!(
            "{description} archive exceeds the {maximum_archive_bytes}-byte limit: {}",
            path.display()
        ));
    }
    let mut archive = ZipArchive::new(file)
        .map_err(|error| format!("invalid {description} archive {}: {error}", path.display()))?;
    if archive.len() > MAX_ARCHIVE_ENTRIES {
        return Err(format!(
            "{description} archive exceeds the {MAX_ARCHIVE_ENTRIES}-entry metadata limit"
        ));
    }
    let mut matches = 0_usize;
    for entry in archive.file_names() {
        let entry = entry.map_err(|error| {
            format!(
                "invalid {description} archive entry name in {}: {error}",
                path.display()
            )
        })?;
        if entry == name {
            matches += 1;
        }
    }
    if matches == 0 {
        return Ok(None);
    }
    if matches != 1 {
        return Err(format!(
            "{description} archive must contain exactly one {name:?} entry, found {matches}"
        ));
    }
    let entry = archive
        .by_name(name)
        .map_err(|error| format!("cannot open {description} entry {name:?}: {error}"))?;
    if entry.size() > maximum_bytes {
        return Err(format!(
            "{description} entry {name:?} exceeds the {maximum_bytes}-byte limit"
        ));
    }
    let mut bytes = Vec::with_capacity(entry.size() as usize);
    entry
        .take(maximum_bytes + 1)
        .read_to_end(&mut bytes)
        .map_err(|error| format!("cannot read {description} entry {name:?}: {error}"))?;
    if bytes.len() as u64 > maximum_bytes {
        return Err(format!(
            "{description} entry {name:?} exceeds the {maximum_bytes}-byte limit"
        ));
    }
    Ok(Some(bytes))
}

fn parse_manifest(bytes: &[u8]) -> Result<BTreeMap<String, String>, String> {
    let text = std::str::from_utf8(bytes)
        .map_err(|error| format!("Fabric installer manifest is not UTF-8: {error}"))?;
    let mut logical_lines: Vec<String> = Vec::new();
    for line in text.lines() {
        let line = line.trim_end_matches('\r');
        if let Some(continuation) = line.strip_prefix(' ') {
            let previous = logical_lines.last_mut().ok_or_else(|| {
                "Fabric installer manifest begins with a continuation".to_string()
            })?;
            previous.push_str(continuation);
        } else if line.is_empty() {
            break;
        } else {
            logical_lines.push(line.to_owned());
        }
    }
    let mut attributes = BTreeMap::new();
    for line in logical_lines {
        let (name, value) = line.split_once(':').ok_or_else(|| {
            format!("Fabric installer manifest has a malformed attribute: {line:?}")
        })?;
        let key = name.to_ascii_lowercase();
        let value = value.strip_prefix(' ').unwrap_or(value).to_owned();
        if key.is_empty() || attributes.insert(key.clone(), value).is_some() {
            return Err(format!(
                "Fabric installer manifest repeats or omits attribute {name:?}"
            ));
        }
    }
    Ok(attributes)
}

fn parse_properties(bytes: &[u8]) -> Result<BTreeMap<String, String>, String> {
    let text = std::str::from_utf8(bytes)
        .map_err(|error| format!("Fabric installer launch properties are not UTF-8: {error}"))?;
    let mut properties = BTreeMap::new();
    for line in text.lines().map(|line| line.trim_end_matches('\r')) {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with('!') {
            continue;
        }
        let (key, value) = line.split_once('=').ok_or_else(|| {
            format!("Fabric installer launch properties contain a malformed row: {line:?}")
        })?;
        let key = key.trim();
        let value = value.trim();
        if key.is_empty()
            || properties
                .insert(key.to_owned(), value.to_owned())
                .is_some()
        {
            return Err(format!(
                "Fabric installer launch properties repeat or omit {key:?}"
            ));
        }
    }
    Ok(properties)
}

fn read_mod_identity(bytes: &[u8], path: &Path) -> Result<(String, String), String> {
    let value: Value = serde_json::from_slice(bytes)
        .map_err(|error| format!("invalid Fabric mod metadata in {}: {error}", path.display()))?;
    let id = value
        .get("id")
        .and_then(Value::as_str)
        .ok_or_else(|| format!("Fabric mod metadata has no string id: {}", path.display()))?;
    let version = value
        .get("version")
        .and_then(Value::as_str)
        .ok_or_else(|| {
            format!(
                "Fabric mod metadata has no string version: {}",
                path.display()
            )
        })?;
    Ok((id.to_owned(), version.to_owned()))
}

pub(super) fn discover_fabric_api_version(mods_directory: &Path) -> Result<String, String> {
    let mods_metadata = match fs::symlink_metadata(mods_directory) {
        Ok(metadata) if metadata.file_type().is_symlink() => {
            return Err(format!(
                "Mod directory must not be a symbolic link: {}",
                mods_directory.display()
            ));
        }
        Ok(metadata) if !metadata.is_dir() => {
            return Err(format!(
                "Mod directory is not a real directory: {}",
                mods_directory.display()
            ));
        }
        Ok(metadata) => Some(metadata),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(error) => return Err(format!("cannot inspect Mod directory: {error}")),
    };
    if mods_metadata.is_none() {
        return Ok("not-installed".into());
    }

    let mut candidates = Vec::new();
    for (index, entry) in fs::read_dir(mods_directory)
        .map_err(|error| format!("cannot enumerate Mod directory: {error}"))?
        .enumerate()
    {
        if index >= super::MAX_MOD_DIRECTORY_ENTRIES {
            return Err(format!(
                "Mod directory exceeds the {}-entry metadata scan limit",
                super::MAX_MOD_DIRECTORY_ENTRIES
            ));
        }
        let entry = entry.map_err(|error| format!("cannot enumerate Mod directory: {error}"))?;
        let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        if !name.ends_with(".jar") {
            continue;
        }
        let path = entry.path();
        let descriptor = match read_optional_zip_entry(
            &path,
            "fabric.mod.json",
            MAX_MOD_DESCRIPTOR_BYTES,
            "Fabric Mod metadata",
            super::MAX_MOD_FILE_BYTES,
        ) {
            Ok(Some(descriptor)) => descriptor,
            Ok(None) => continue,
            Err(error) if name.starts_with("fabric-api-") => return Err(error),
            Err(_) => continue,
        };
        let (id, version) = read_mod_identity(&descriptor, &path)?;
        if id == "fabric" || id == "fabric-api" {
            candidates.push(version);
        }
    }
    candidates.sort();
    candidates.dedup();
    match candidates.as_slice() {
        [] => Ok("not-installed".into()),
        [version] => Ok(version.clone()),
        _ => Err("Mod directory contains conflicting Fabric API versions".into()),
    }
}

#[cfg(feature = "jvm-callback")]
pub(super) fn require_m3_frontend_mod(mods_directory: &Path) -> Result<PathBuf, String> {
    require_m3_frontend_mod_with_sha256(mods_directory, PINNED_M3_FRONTEND_MOD_SHA256)
}

#[cfg(feature = "jvm-callback")]
pub(super) fn require_m3_frontend_mod_with_sha256(
    mods_directory: &Path,
    expected_sha256: &str,
) -> Result<PathBuf, String> {
    let metadata = fs::symlink_metadata(mods_directory).map_err(|error| {
        format!(
            "cannot inspect the installed Fabric Mod directory {}: {error}",
            mods_directory.display()
        )
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(format!(
            "installed Fabric Mod directory must be a real directory: {}",
            mods_directory.display()
        ));
    }

    let mut matches = Vec::new();
    for (index, entry) in fs::read_dir(mods_directory)
        .map_err(|error| format!("cannot enumerate installed Fabric Mods: {error}"))?
        .enumerate()
    {
        if index >= super::MAX_MOD_DIRECTORY_ENTRIES {
            return Err(format!(
                "installed Fabric Mod directory exceeds the {}-entry metadata scan limit",
                super::MAX_MOD_DIRECTORY_ENTRIES
            ));
        }
        let entry =
            entry.map_err(|error| format!("cannot enumerate installed Fabric Mods: {error}"))?;
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        if !name.ends_with(".jar") {
            continue;
        }

        let path = entry.path();
        let descriptor = match read_optional_zip_entry(
            &path,
            "fabric.mod.json",
            MAX_MOD_DESCRIPTOR_BYTES,
            "Fabric Mod metadata",
            super::MAX_MOD_FILE_BYTES,
        ) {
            Ok(Some(descriptor)) => descriptor,
            Ok(None) => continue,
            Err(error) if name.starts_with("rs-fabric-frontend-") => return Err(error),
            Err(_) => continue,
        };
        let value: Value = serde_json::from_slice(&descriptor).map_err(|error| {
            format!("invalid Fabric Mod metadata in {}: {error}", path.display())
        })?;
        if value.get("id").and_then(Value::as_str) != Some("rs_fabric_frontend_probe") {
            continue;
        }

        let main_entrypoint = value
            .get("entrypoints")
            .and_then(|entrypoints| entrypoints.get("main"))
            .and_then(Value::as_array)
            .is_some_and(|entrypoints| {
                entrypoints.iter().any(|entrypoint| {
                    entrypoint.as_str() == Some("dev.rsfabric.frontend.Phase4EventProbeMod")
                        || entrypoint.get("value").and_then(Value::as_str)
                            == Some("dev.rsfabric.frontend.Phase4EventProbeMod")
                })
            });
        let mixin_config_present =
            value
                .get("mixins")
                .and_then(Value::as_array)
                .is_some_and(|mixins| {
                    mixins.iter().any(|mixin| {
                        mixin.as_str() == Some("rs-fabric-frontend.mixins.json")
                            || mixin.get("config").and_then(Value::as_str)
                                == Some("rs-fabric-frontend.mixins.json")
                    })
                });
        if !main_entrypoint || !mixin_config_present {
            return Err(format!(
                "installed RS-Fabric frontend Mod lacks the M3 lifecycle entrypoint or Mixin config: {}",
                path.display()
            ));
        }

        let mixin_descriptor = read_zip_entry(
            &path,
            "rs-fabric-frontend.mixins.json",
            MAX_MOD_DESCRIPTOR_BYTES,
            "RS-Fabric frontend Mixin metadata",
            super::MAX_MOD_FILE_BYTES,
        )?;
        let mixins: Value = serde_json::from_slice(&mixin_descriptor).map_err(|error| {
            format!(
                "invalid RS-Fabric frontend Mixin metadata in {}: {error}",
                path.display()
            )
        })?;
        let required_mixins = [
            "MinecraftServerTickGateMixin",
            "PlayerManagerSaveGuardMixin",
            "ServerWorldTickGateMixin",
            "M3PlayerActionWorldWriteIntentMixin",
            "M3ServerPropertiesSnapshotMixin",
        ];
        let installed_mixins = mixins
            .get("mixins")
            .and_then(Value::as_array)
            .ok_or_else(|| {
                format!(
                    "RS-Fabric frontend Mixin metadata has no mixin list: {}",
                    path.display()
                )
            })?;
        if required_mixins.iter().any(|required| {
            !installed_mixins
                .iter()
                .any(|installed| installed.as_str() == Some(required))
        }) {
            return Err(format!(
                "installed RS-Fabric frontend Mod omits one or more required M3 Mixins: {}",
                path.display()
            ));
        }
        for class_entry in [
            "dev/rsfabric/frontend/mixin/M3ServerPropertiesSnapshotMixin.class",
            "dev/rsfabric/frontend/mixin/M3ServerPropertiesBridge.class",
        ] {
            let class_bytes = read_zip_entry(
                &path,
                class_entry,
                MAX_MOD_DESCRIPTOR_BYTES,
                "RS-Fabric pre-bind server-properties Mixin class",
                super::MAX_MOD_FILE_BYTES,
            )?;
            if !class_bytes.starts_with(&[0xca, 0xfe, 0xba, 0xbe]) {
                return Err(format!(
                    "installed RS-Fabric frontend Mod has an invalid pre-bind server-properties Mixin class: {}",
                    path.display()
                ));
            }
        }
        matches.push(path);
    }

    match matches.as_slice() {
        [frontend] => {
            let actual_sha256 = m3_runtime_artifact_sha256(frontend, "installed M3 frontend Mod")?;
            if actual_sha256 != expected_sha256 {
                return Err(format!(
                    "installed RS-Fabric frontend Mod is not the pinned M3 pre-bind artifact: expected {expected_sha256}, found {actual_sha256} ({})",
                    frontend.display()
                ));
            }
            Ok(frontend.clone())
        }
        [] => Err(format!(
            "installed Fabric Mod directory must contain the RS-Fabric M3 frontend Mod: {}",
            mods_directory.display()
        )),
        _ => Err(format!(
            "installed Fabric Mod directory contains more than one RS-Fabric M3 frontend Mod: {}",
            mods_directory.display()
        )),
    }
}

#[cfg(feature = "jvm-callback")]
pub(super) fn require_m3_bridge_artifact(classpath: &str) -> Result<PathBuf, String> {
    require_m3_bridge_artifact_with_sha256(classpath, PINNED_M3_BRIDGE_JAR_SHA256)
}

#[cfg(feature = "jvm-callback")]
fn require_m3_bridge_artifact_with_sha256(
    classpath: &str,
    expected_sha256: &str,
) -> Result<PathBuf, String> {
    let classpath_entries = std::env::split_paths(OsStr::new(classpath)).collect::<Vec<_>>();
    let bridge_positions = classpath_entries
        .iter()
        .enumerate()
        .filter_map(|(index, path)| {
            (path.file_name().and_then(OsStr::to_str) == Some("rs-fabric-bridge.jar"))
                .then_some(index)
        })
        .collect::<Vec<_>>();
    match bridge_positions.as_slice() {
        [0] => {}
        [position] => {
            return Err(format!(
                "installed M3 runtime classpath must begin with the pinned RS-Fabric bridge jar to prevent class shadowing; found it at position {position}"
            ));
        }
        _ => {
            return Err(format!(
                "installed M3 runtime classpath must contain exactly one RS-Fabric bridge jar, found {}",
                bridge_positions.len()
            ));
        }
    }
    let bridge_path = &classpath_entries[0];
    let actual_sha256 =
        m3_runtime_artifact_sha256(bridge_path, "installed M3 authorization bridge")?;
    if actual_sha256 != expected_sha256 {
        return Err(format!(
            "installed M3 authorization bridge is not the pinned pre-bind artifact: expected {expected_sha256}, found {actual_sha256} ({})",
            bridge_path.display()
        ));
    }
    Ok(bridge_path.clone())
}

#[cfg(feature = "jvm-callback")]
pub(super) fn m3_runtime_artifact_sha256(path: &Path, description: &str) -> Result<String, String> {
    let bytes = super::read_regular_file(path, MAX_M3_RUNTIME_ARTIFACT_BYTES, description)?;
    Ok(encode_hex(&Sha256::digest(&bytes)))
}

#[cfg(test)]
mod tests {
    #[cfg(feature = "jvm-callback")]
    use std::path::Path;
    use std::{fs, io::Write};

    use crate::test_support::TestDirectory;

    use super::{
        parse_manifest, parse_properties, validate_server_jar_setting,
        MINECRAFT_1_20_1_SERVER_SHA256, PINNED_M3_BRIDGE_JAR_SHA256, PINNED_M3_FRONTEND_MOD_SHA256,
    };

    #[test]
    fn parses_continuation_lines_in_fabric_installer_manifests() {
        let manifest = b"Manifest-Version: 1.0\r\nMain-Class: net.fabricmc.loader.impl.launch.server.FabricServerLauncher\r\nClass-Path: libraries/org/ow2/asm/asm/9.10.1/asm-9.10.1.jar libraries/org/ow2/asm/asm-analysis/9.10.1/asm-analysis-9.10.1.jar\r\n\r\n";
        let parsed = parse_manifest(manifest).unwrap();
        assert_eq!(
            parsed.get("main-class").unwrap(),
            "net.fabricmc.loader.impl.launch.server.FabricServerLauncher"
        );
        assert_eq!(
            parsed.get("class-path").unwrap(),
            "libraries/org/ow2/asm/asm/9.10.1/asm-9.10.1.jar libraries/org/ow2/asm/asm-analysis/9.10.1/asm-analysis-9.10.1.jar"
        );
    }

    #[test]
    fn rejects_duplicate_installer_manifest_attributes() {
        let error = parse_manifest(b"Main-Class: one\nmain-class: two\n\n").unwrap_err();
        assert!(error.contains("repeats"));
    }

    #[test]
    fn parses_fabric_installer_properties_without_accepting_duplicates() {
        let parsed = parse_properties(
            b"# comment\nlaunch.mainClass=net.fabricmc.loader.impl.launch.knot.KnotServer\n",
        )
        .unwrap();
        assert_eq!(
            parsed.get("launch.mainClass").unwrap(),
            "net.fabricmc.loader.impl.launch.knot.KnotServer"
        );
        assert!(parse_properties(b"launch.mainClass=one\nlaunch.mainClass=two\n").is_err());
    }

    #[test]
    fn pins_the_minecraft_1_20_1_server_bundle_digest() {
        assert_eq!(MINECRAFT_1_20_1_SERVER_SHA256.len(), 64);
        assert!(MINECRAFT_1_20_1_SERVER_SHA256
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit() && !byte.is_ascii_uppercase()));
    }

    #[test]
    fn pins_the_reviewed_m3_frontend_mod_artifact_digest() {
        assert_eq!(
            PINNED_M3_FRONTEND_MOD_SHA256,
            "cb7c0bbf59d307124a19598f063414fd558bb93104be4addad86cdfd58915891"
        );
    }

    #[test]
    fn pins_the_reviewed_m3_authorization_bridge_artifact_digest() {
        assert_eq!(
            PINNED_M3_BRIDGE_JAR_SHA256,
            "6e2bbf40ff6ac500f3d128ed0509c6eb4774d0f277d6a73d6514a4c861402219"
        );
    }

    #[test]
    fn installer_settings_must_explicitly_select_the_pinned_server_bundle() {
        let accepted = parse_properties(b"serverJar=server.jar\n").unwrap();
        validate_server_jar_setting(&accepted).unwrap();

        for bytes in [
            b"serverJar=../other.jar\n".as_slice(),
            b"serverJar=/tmp/other.jar\n".as_slice(),
            b"".as_slice(),
        ] {
            let settings = parse_properties(bytes).unwrap();
            assert!(validate_server_jar_setting(&settings).is_err());
        }
    }

    #[test]
    fn discovers_fabric_api_metadata_from_renamed_mod_jars() {
        let mods = unique_test_directory();
        let mut jar = zip::ZipWriter::new(fs::File::create(mods.join("renamed-api.jar")).unwrap());
        jar.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        jar.write_all(br#"{"id":"fabric","version":"0.92.12+1.20.1"}"#)
            .unwrap();
        jar.finish().unwrap();

        assert_eq!(
            super::discover_fabric_api_version(&mods).unwrap(),
            "0.92.12+1.20.1"
        );
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_installed_profile_requires_the_real_lifecycle_mod_and_guard_mixins() {
        let mods = unique_test_directory();
        let frontend = mods.join("rs-fabric-frontend-0.1.0.jar");
        write_m3_frontend_mod(&frontend, true, true, true);
        let expected_sha256 =
            super::m3_runtime_artifact_sha256(&frontend, "test frontend").unwrap();

        assert_eq!(
            super::require_m3_frontend_mod_with_sha256(&mods, &expected_sha256).unwrap(),
            frontend
        );

        let duplicate = mods.join("duplicate-frontend.jar");
        write_m3_frontend_mod(&duplicate, true, true, true);
        let error =
            super::require_m3_frontend_mod_with_sha256(&mods, &expected_sha256).unwrap_err();
        assert!(error.contains("more than one"));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_installed_profile_rejects_a_frontend_mod_without_player_write_guards() {
        let mods = unique_test_directory();
        write_m3_frontend_mod(
            mods.join("rs-fabric-frontend-0.1.0.jar").as_path(),
            false,
            true,
            true,
        );

        let frontend = mods.join("rs-fabric-frontend-0.1.0.jar");
        let expected_sha256 =
            super::m3_runtime_artifact_sha256(&frontend, "test frontend").unwrap();
        let error =
            super::require_m3_frontend_mod_with_sha256(&mods, &expected_sha256).unwrap_err();
        assert!(error.contains("omits one or more required M3 Mixins"));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_installed_profile_rejects_a_stale_frontend_without_the_pre_bind_snapshot_mixin() {
        let mods = unique_test_directory();
        let frontend = mods.join("rs-fabric-frontend-old.jar");
        write_m3_frontend_mod(&frontend, true, false, false);

        let expected_sha256 =
            super::m3_runtime_artifact_sha256(&frontend, "test frontend").unwrap();
        let error =
            super::require_m3_frontend_mod_with_sha256(&mods, &expected_sha256).unwrap_err();
        assert!(error.contains("omits one or more required M3 Mixins"));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_installed_profile_rejects_the_pre_bind_snapshot_mixin_without_its_class_bytes() {
        let mods = unique_test_directory();
        let frontend = mods.join("rs-fabric-frontend-incomplete.jar");
        write_m3_frontend_mod(&frontend, true, true, false);

        let expected_sha256 =
            super::m3_runtime_artifact_sha256(&frontend, "test frontend").unwrap();
        let error =
            super::require_m3_frontend_mod_with_sha256(&mods, &expected_sha256).unwrap_err();
        assert!(error.contains("does not contain \"dev/rsfabric/frontend/mixin/M3ServerPropertiesSnapshotMixin.class\""));
    }

    #[cfg(all(feature = "jvm-callback", target_os = "linux"))]
    #[test]
    fn m3_preflight_rejects_a_valid_noop_properties_mixin_before_launch() {
        let server = unique_test_directory();
        fs::write(server.join("eula.txt"), "eula=true\n").unwrap();
        fs::write(
            server.join("server.properties"),
            "server-ip=0.0.0.0\nserver-port=45679\nonline-mode=false\n",
        )
        .unwrap();
        fs::create_dir(server.join("mods")).unwrap();

        let frontend = server.join("mods/rs-fabric-frontend-0.1.0.jar");
        write_m3_frontend_mod_with_snapshot_class(
            &frontend,
            true,
            true,
            true,
            include_bytes!("testdata/M3ServerPropertiesSnapshotMixin.class"),
        );

        let error =
            match super::super::inspect_m3_embedded_fabric_installation_linux(&server, false) {
                Ok(_) => panic!("the unpinned no-op Mixin unexpectedly produced a launch plan"),
                Err(error) => error,
            };
        assert!(
            error.contains("not the pinned M3 pre-bind artifact"),
            "{error}"
        );
        assert!(error.contains(&format!(
            "expected {}",
            super::PINNED_M3_FRONTEND_MOD_SHA256
        )));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_runtime_bridge_must_match_its_pinned_authorization_artifact() {
        let directory = unique_test_directory();
        let bridge = directory.join("rs-fabric-bridge.jar");
        fs::write(&bridge, b"stale authorization bridge").unwrap();
        let expected_sha256 = super::m3_runtime_artifact_sha256(&bridge, "test bridge").unwrap();
        let classpath = bridge.to_str().unwrap();

        assert_eq!(
            super::require_m3_bridge_artifact_with_sha256(classpath, &expected_sha256).unwrap(),
            bridge
        );
        let error = super::require_m3_bridge_artifact(classpath).unwrap_err();
        assert!(error.contains("not the pinned pre-bind artifact"));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_bridge_pin_rejects_a_manifest_shadow_before_the_trusted_jar() {
        let directory = unique_test_directory();
        let shadow = directory.join("manifest-shadow-bridge.jar");
        let mut shadow_jar = zip::ZipWriter::new(fs::File::create(&shadow).unwrap());
        shadow_jar
            .start_file(
                "dev/rsfabric/bridge/Phase4NativeEventBridge.class",
                zip::write::SimpleFileOptions::default(),
            )
            .unwrap();
        shadow_jar
            .write_all(include_bytes!(
                "testdata/M3Phase4NativeEventBridgeShadow.class"
            ))
            .unwrap();
        shadow_jar.finish().unwrap();

        let bridge = directory.join("rs-fabric-bridge.jar");
        fs::write(&bridge, b"pinned authorization bridge fixture").unwrap();
        let expected_sha256 = super::m3_runtime_artifact_sha256(&bridge, "test bridge").unwrap();
        let shadowed_classpath = std::env::join_paths([&shadow, &bridge])
            .unwrap()
            .into_string()
            .unwrap();

        let error =
            super::require_m3_bridge_artifact_with_sha256(&shadowed_classpath, &expected_sha256)
                .unwrap_err();
        assert!(error.contains("must begin with the pinned RS-Fabric bridge jar"));

        let trusted_first_classpath = std::env::join_paths([&bridge, &shadow])
            .unwrap()
            .into_string()
            .unwrap();
        assert_eq!(
            super::require_m3_bridge_artifact_with_sha256(
                &trusted_first_classpath,
                &expected_sha256
            )
            .unwrap(),
            bridge
        );
    }

    #[cfg(feature = "jvm-callback")]
    fn write_m3_frontend_mod(
        path: &Path,
        include_player_write_guard: bool,
        include_snapshot_mixin: bool,
        include_snapshot_classes: bool,
    ) {
        write_m3_frontend_mod_with_snapshot_class(
            path,
            include_player_write_guard,
            include_snapshot_mixin,
            include_snapshot_classes,
            &[0xca, 0xfe, 0xba, 0xbe],
        );
    }

    #[cfg(feature = "jvm-callback")]
    fn write_m3_frontend_mod_with_snapshot_class(
        path: &Path,
        include_player_write_guard: bool,
        include_snapshot_mixin: bool,
        include_snapshot_classes: bool,
        snapshot_mixin_class: &[u8],
    ) {
        let mut jar = zip::ZipWriter::new(fs::File::create(path).unwrap());
        jar.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        jar.write_all(
            br#"{"id":"rs_fabric_frontend_probe","version":"0.1.0","entrypoints":{"main":["dev.rsfabric.frontend.Phase4EventProbeMod"]},"mixins":["rs-fabric-frontend.mixins.json"]}"#,
        )
        .unwrap();
        jar.start_file(
            "rs-fabric-frontend.mixins.json",
            zip::write::SimpleFileOptions::default(),
        )
        .unwrap();
        let mut mixins = vec![
            "MinecraftServerTickGateMixin",
            "PlayerManagerSaveGuardMixin",
            "ServerWorldTickGateMixin",
        ];
        if include_player_write_guard {
            mixins.push("M3PlayerActionWorldWriteIntentMixin");
        }
        if include_snapshot_mixin {
            mixins.push("M3ServerPropertiesSnapshotMixin");
        }
        jar.write_all(
            serde_json::json!({
                "required": true,
                "minVersion": "0.8",
                "package": "dev.rsfabric.frontend.mixin",
                "plugin": "dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin",
                "compatibilityLevel": "JAVA_17",
                "mixins": mixins,
                "injectors": { "defaultRequire": 1 }
            })
            .to_string()
            .as_bytes(),
        )
        .unwrap();
        if include_snapshot_classes {
            jar.start_file(
                "dev/rsfabric/frontend/mixin/M3ServerPropertiesSnapshotMixin.class",
                zip::write::SimpleFileOptions::default(),
            )
            .unwrap();
            jar.write_all(snapshot_mixin_class).unwrap();
            jar.start_file(
                "dev/rsfabric/frontend/mixin/M3ServerPropertiesBridge.class",
                zip::write::SimpleFileOptions::default(),
            )
            .unwrap();
            jar.write_all(&[0xca, 0xfe, 0xba, 0xbe]).unwrap();
        }
        jar.finish().unwrap();
    }

    fn unique_test_directory() -> TestDirectory {
        TestDirectory::new("fabric-install-test")
    }
}

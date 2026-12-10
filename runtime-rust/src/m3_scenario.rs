//! Typed fixture scenarios for the installed M3 player-session profile.
//!
//! `--m3-scenario <file>` reads one JSON [`ScenarioSpec`]. It replaces the
//! former per-profile `--m3-player-*` flags and every `RS_FABRIC_M3_*` probe
//! variable. The profile tag keeps the old profile name so that the runtime
//! markers checked by the live harness stay byte-identical.

use std::{
    collections::{BTreeMap, BTreeSet},
    path::{Path, PathBuf},
};

use serde::Deserialize;

pub type BlockPos = (i32, i32, i32);

const MAX_SPEC_BYTES: u64 = 64 * 1024;
const MAX_FIXTURE_DELAY_MS: u64 = 120_000;
const FIRST_END_ACTION_POSITION: BlockPos = (100, 200, 0);

/// One installed fixture run.
#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct ScenarioSpec {
    pub server_directory: PathBuf,
    pub profile: Profile,
    #[serde(default)]
    pub fixture: Fixture,
}

/// The installed profile. Variant names are the runtime marker names.
#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub enum Profile {
    TransportOnly,
    ConcurrentTransportOnly,
    OnlineTransportOnly,
    OnlineGlassBreak,
    OnlineDurableGlassBreak,
    OnlineDurableFabricCallbackGlassBreak,
    OnlineDurableFabricCallbackAfterWriteCrash,
    OfflineDurableFabricCallbackAfterTravel,
    OnlineInventoryCallback,
    OnlineDurableInventoryCallback,
    OfflineDurableInventoryCallback,
    OfflineDurableSequentialBlockBreak,
    OfflineDurableJavaFallbackBlockBreak,
    OfflineDurableStonePlacement { support_position: BlockPos },
    OfflineDurableStonePlacementAfterPlayerDataForceCrash { support_position: BlockPos },
    OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure,
    OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection,
    OfflineDurableInventoryCallbackAfterPlayerDataForceCrash,
    OnlineDurableInventoryCallbackAfterPlayerDataForceCrash,
    OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash,
    OnlineVerifySavedAir { position: BlockPos },
    OnlineVerifySavedAirDurableRecovery { position: BlockPos },
    OnlineVerifySavedAirAndInventory { position: BlockPos },
    OnlineVerifySavedAirAndInventoryDurableRecovery { position: BlockPos },
    VerifySavedAirAndInventoryDurableRecovery { position: BlockPos },
    VerifySavedAirWithStoneInventoryDurableRecovery { position: BlockPos },
    OnlineVerifySavedGlass { position: BlockPos },
    OnlineVerifySavedGold { position: BlockPos },
    OnlineVerifySavedGoldDurableRecovery { position: BlockPos },
    VerifySavedEndGoldDurableRecovery { position: BlockPos },
    VerifySavedGlassDurableRecovery { position: BlockPos },
    VerifySavedJavaOwnerGoldDurableRecovery { position: BlockPos },
    VerifySavedSequentialAirDurableRecovery { position: BlockPos },
    VerifySavedStoneDurableRecovery { position: BlockPos },
    GlassBreak,
    GlassBreakThenReconnect,
    InventoryCallback,
    InventoryCallbackOffThreadFault,
    InventoryCallbackPostAckReplayFault,
    PrepareSavedGlass,
    VerifySavedAir { position: BlockPos },
    VerifySavedAirReadbackOnly { position: BlockPos },
    VerifySavedGlass { position: BlockPos },
    VerifySavedGlassReadbackOnly { position: BlockPos },
    VerifySavedAirAndInventory { position: BlockPos },
}

/// Optional fault and probe inputs. Probes a profile always needs are implied
/// by the profile and are not repeated here.
#[derive(Clone, Debug, Default, Deserialize, PartialEq, Eq)]
#[serde(default, deny_unknown_fields, rename_all = "kebab-case")]
pub struct Fixture {
    pub switches: BTreeSet<Switch>,
    pub region_write_delay: Option<RegionWriteDelay>,
    pub force_failure: Option<ForceFailure>,
    pub playerdata_force_delay_ms: Option<u64>,
    pub region_durability_delay_ms: Option<u64>,
    pub participant_durability_delay_ms: Option<u64>,
    pub action_dimension: Option<Dimension>,
    pub prepare_position: Option<BlockPos>,
    pub cross_target_position: Option<BlockPos>,
    pub dimension_scoped_recovery_expectations: Option<String>,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq, PartialOrd, Ord)]
#[serde(rename_all = "kebab-case")]
pub enum Switch {
    DurableReceiptReplay,
    HoldStoppedServerThread,
    FullJavaHandoff,
    DimensionTravel,
    DimensionScopedRecoveryCapture,
    ConcurrentActionStartOverlap,
    CrashAfterJavaFallbackWrite,
    ChunkRegionWriteCrash,
    SaveTiming,
}

#[derive(Clone, Debug, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields, rename_all = "kebab-case")]
pub struct RegionWriteDelay {
    pub delay_ms: u64,
    pub arm_file: PathBuf,
    pub active_file: PathBuf,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "kebab-case")]
pub enum ForceFailure {
    RegionFile,
    RegionDirectory,
    ParticipantFile,
    ParticipantDirectory,
    ParticipantPublishedDirectory,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
pub enum Dimension {
    #[serde(rename = "minecraft:the_nether")]
    Nether,
    #[serde(rename = "minecraft:the_end")]
    End,
}

/// Persisted block state required by a saved-world readback.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ReloadExpectation {
    Air,
    AirReadbackOnly,
    Glass,
    GlassReadbackOnly,
    Gold,
    GoldReadbackOnly,
    Stone,
}

impl ReloadExpectation {
    pub fn persistence_mode(self) -> &'static str {
        match self {
            Self::Air => "reload-air",
            Self::AirReadbackOnly => "reload-air-readback",
            Self::Glass => "reload-glass",
            Self::GlassReadbackOnly => "reload-glass-readback",
            Self::Gold => "reload-gold",
            Self::GoldReadbackOnly => "reload-gold-readback",
            Self::Stone => "reload-stone",
        }
    }

    pub fn expects_air_state(self) -> bool {
        matches!(self, Self::Air | Self::AirReadbackOnly)
    }

    pub fn requires_empty_inventory_verification(self) -> bool {
        !self.expects_air_state()
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Auth {
    Online,
    Offline,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Activity {
    Transport,
    PrepareSavedGlass,
    Action {
        kind: ActionKind,
        durable: bool,
        crash: Option<Crash>,
    },
    Reload {
        position: BlockPos,
        expect: ReloadExpectation,
        inventory: InventoryCheck,
        recovery: bool,
    },
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ActionKind {
    GlassBreak,
    TwoCellGlassBreak,
    FabricCallback,
    Inventory(InventoryFault),
    StonePlacement { support: BlockPos },
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum InventoryFault {
    None,
    OffThread,
    PostAckReplay,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Crash {
    AfterFabricCallbackWrite,
    PlayerDataForceBeforeRegionForce,
    VanillaPlayerDataBackup,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum InventoryCheck {
    None,
    Empty,
    Stone,
    CallbackReload,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Sessions {
    One,
    Concurrent,
    Reconnect,
}

/// What a scenario asks the Rust player transport to observe.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Observation {
    Disabled,
    WorldReceipts { gold: bool, count: u64 },
    StonePlacement,
    InventoryCallback { max_operations: Option<u64> },
}

/// How the Rust transport loop ends.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Runner {
    RequiredSessions { required: u64, max_active: usize },
    PlayerDataFileForceFailure,
    PlayerDataReceiptRejection,
    ParticipantForceFailure,
    RegionForceFailure,
}

/// The resolved meaning of a profile.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Plan {
    pub name: &'static str,
    pub auth: Auth,
    pub activity: Activity,
    pub sessions: Sessions,
    /// Probe inputs the profile cannot run without, as `(variable, value)`.
    pub implied: &'static [(&'static str, &'static str)],
}

impl Profile {
    pub fn plan(self) -> Plan {
        use ActionKind as K;
        use Auth::{Offline, Online};
        use InventoryCheck as I;
        use ReloadExpectation as R;
        let one = |name, auth, activity| Plan {
            name,
            auth,
            activity,
            sessions: Sessions::One,
            implied: &[],
        };
        let act = |kind, durable, crash| Activity::Action {
            kind,
            durable,
            crash,
        };
        let reload = |position, expect, inventory, recovery| Activity::Reload {
            position,
            expect,
            inventory,
            recovery,
        };
        let inventory = K::Inventory(InventoryFault::None);
        let pd_crash = Some(Crash::PlayerDataForceBeforeRegionForce);
        match self {
            Self::TransportOnly => one("transport-only", Offline, Activity::Transport),
            Self::ConcurrentTransportOnly => Plan {
                sessions: Sessions::Concurrent,
                ..one("concurrent-transport-only", Offline, Activity::Transport)
            },
            Self::OnlineTransportOnly => one(
                "online-authenticated-transport-only",
                Online,
                Activity::Transport,
            ),
            Self::OnlineGlassBreak => one(
                "online-authenticated-one-glass-break-with-rust-receipt",
                Online,
                act(K::GlassBreak, false, None),
            ),
            Self::OnlineDurableGlassBreak => one(
                "online-authenticated-durable-one-glass-break-with-rust-receipt",
                Online,
                act(K::GlassBreak, true, None),
            ),
            Self::OnlineDurableFabricCallbackGlassBreak => one(
                "online-authenticated-durable-fabric-callback-glass-break-with-rust-receipt",
                Online,
                act(K::FabricCallback, true, None),
            ),
            Self::OnlineDurableFabricCallbackAfterWriteCrash => one(
                "online-authenticated-durable-fabric-callback-after-write-crash",
                Online,
                act(
                    K::FabricCallback,
                    true,
                    Some(Crash::AfterFabricCallbackWrite),
                ),
            ),
            Self::OfflineDurableFabricCallbackAfterTravel => Plan { implied: &[("RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL", "overworld-nether-end"), ("RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION", "minecraft:the_end")], ..one(
                "offline-durable-fabric-block-callback-after-dimension-travel-with-rust-receipt",
                Offline,
                act(K::FabricCallback, true, None),
            ) },
            Self::OnlineInventoryCallback => one(
                "online-authenticated-fabric-inventory-callback-with-rust-receipt",
                Online,
                act(inventory, false, None),
            ),
            Self::OnlineDurableInventoryCallback => one(
                "online-authenticated-durable-fabric-inventory-callback-with-rust-receipt",
                Online,
                act(inventory, true, None),
            ),
            Self::OfflineDurableInventoryCallback => one(
                "offline-durable-fabric-inventory-callback-with-rust-receipt",
                Offline,
                act(inventory, true, None),
            ),
            Self::OfflineDurableSequentialBlockBreak => Plan { implied: &[("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE", "1")], ..one(
                "offline-durable-sequential-two-cell-glass-break-with-rust-receipts",
                Offline,
                act(K::TwoCellGlassBreak, true, None),
            ) },
            Self::OfflineDurableJavaFallbackBlockBreak => Plan { implied: &[("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE", "1"), ("RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE", "1")], ..one(
                "offline-durable-glass-callback-java-gold-fallback-break-with-rust-receipts",
                Offline,
                act(K::TwoCellGlassBreak, true, None),
            ) },
            Self::OfflineDurableStonePlacement { support_position } => one(
                "offline-durable-single-stone-placement-with-rust-receipts",
                Offline,
                act(
                    K::StonePlacement {
                        support: support_position,
                    },
                    true,
                    None,
                ),
            ),
            Self::OfflineDurableStonePlacementAfterPlayerDataForceCrash { support_position } => {
                one(
                    "offline-durable-stone-placement-playerdata-force-before-region-crash",
                    Offline,
                    act(
                        K::StonePlacement {
                            support: support_position,
                        },
                        true,
                        pd_crash,
                    ),
                )
            }
            Self::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure => Plan { implied: &[("RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE", "playerdata-file")], ..one(
                "offline-playerdata-file-force-failure",
                Offline,
                act(inventory, true, None),
            ) },
            Self::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection => Plan { implied: &[("RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT", "operation-sequence")], ..one(
                "offline-playerdata-readback-receipt-rejection",
                Offline,
                act(inventory, true, None),
            ) },
            Self::OfflineDurableInventoryCallbackAfterPlayerDataForceCrash => one(
                "offline-playerdata-force-before-region-force-crash",
                Offline,
                act(inventory, true, pd_crash),
            ),
            Self::OnlineDurableInventoryCallbackAfterPlayerDataForceCrash => one(
                "online-authenticated-playerdata-force-before-region-force-crash",
                Online,
                act(inventory, true, pd_crash),
            ),
            Self::OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash => one(
                "online-authenticated-vanilla-playerdata-backup-before-install-crash",
                Online,
                act(inventory, true, Some(Crash::VanillaPlayerDataBackup)),
            ),
            Self::OnlineVerifySavedAir { position } => one(
                "online-authenticated-transport-only",
                Online,
                reload(position, R::Air, I::None, false),
            ),
            Self::OnlineVerifySavedAirDurableRecovery { position } => one(
                "online-authenticated-air-durable-recovery",
                Online,
                reload(position, R::Air, I::Empty, true),
            ),
            Self::OnlineVerifySavedAirAndInventory { position } => one(
                "online-authenticated-saved-air-and-player-inventory-readback",
                Online,
                reload(position, R::Air, I::CallbackReload, false),
            ),
            Self::OnlineVerifySavedAirAndInventoryDurableRecovery { position } => one(
                "online-authenticated-durable-callback-recovery",
                Online,
                reload(position, R::Air, I::CallbackReload, true),
            ),
            Self::VerifySavedAirAndInventoryDurableRecovery { position } => one(
                "offline-durable-callback-recovery",
                Offline,
                reload(position, R::Air, I::CallbackReload, true),
            ),
            Self::VerifySavedAirWithStoneInventoryDurableRecovery { position } => one(
                "offline-durable-stone-placement-pre-region-crash-recovery",
                Offline,
                reload(position, R::AirReadbackOnly, I::Stone, true),
            ),
            Self::OnlineVerifySavedGlass { position } => one(
                "online-authenticated-transport-only",
                Online,
                reload(position, R::GlassReadbackOnly, I::Empty, false),
            ),
            Self::OnlineVerifySavedGold { position } => one(
                "online-authenticated-transport-only",
                Online,
                reload(position, R::Gold, I::Empty, false),
            ),
            Self::OnlineVerifySavedGoldDurableRecovery { position } => one(
                "online-authenticated-gold-durable-recovery",
                Online,
                reload(position, R::Gold, I::Empty, true),
            ),
            Self::VerifySavedEndGoldDurableRecovery { position } => Plan { implied: &[("RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION", "minecraft:the_end")], ..one(
                "offline-end-gold-durable-recovery",
                Offline,
                reload(position, R::Gold, I::Empty, true),
            ) },
            Self::VerifySavedGlassDurableRecovery { position } => one(
                "offline-playerdata-force-durable-recovery",
                Offline,
                reload(position, R::Glass, I::Empty, true),
            ),
            Self::VerifySavedJavaOwnerGoldDurableRecovery { position } => one(
                "offline-java-owner-gold-durable-recovery",
                Offline,
                reload(position, R::GoldReadbackOnly, I::Empty, true),
            ),
            Self::VerifySavedSequentialAirDurableRecovery { position } => Plan { implied: &[("RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE", "1")], ..one(
                "offline-sequential-two-cell-durable-recovery",
                Offline,
                reload(position, R::Air, I::Empty, true),
            ) },
            Self::VerifySavedStoneDurableRecovery { position } => one(
                "offline-stone-placement-durable-recovery",
                Offline,
                reload(position, R::Stone, I::Empty, true),
            ),
            Self::GlassBreak => one(
                "one-glass-break-with-rust-receipt",
                Offline,
                act(K::GlassBreak, false, None),
            ),
            Self::GlassBreakThenReconnect => Plan {
                sessions: Sessions::Reconnect,
                ..one(
                    "glass-break-then-same-player-reconnect",
                    Offline,
                    act(K::GlassBreak, false, None),
                )
            },
            Self::InventoryCallback => one(
                "one-fabric-inventory-callback-with-rust-receipt",
                Offline,
                act(inventory, false, None),
            ),
            Self::InventoryCallbackOffThreadFault => one(
                "off-thread-fabric-inventory-callback-rejection",
                Offline,
                act(K::Inventory(InventoryFault::OffThread), false, None),
            ),
            Self::InventoryCallbackPostAckReplayFault => one(
                "post-ack-deferred-replay-fabric-inventory-callback-rejection",
                Offline,
                act(K::Inventory(InventoryFault::PostAckReplay), false, None),
            ),
            Self::PrepareSavedGlass => one(
                "prepare-saved-glass-and-empty-inventory",
                Offline,
                Activity::PrepareSavedGlass,
            ),
            Self::VerifySavedAir { position } => one(
                "saved-air-readback",
                Offline,
                reload(position, R::Air, I::None, false),
            ),
            Self::VerifySavedAirReadbackOnly { position } => one(
                "saved-air-readback-only",
                Offline,
                reload(position, R::AirReadbackOnly, I::None, true),
            ),
            Self::VerifySavedGlass { position } => one(
                "saved-glass-readback",
                Offline,
                reload(position, R::Glass, I::Empty, false),
            ),
            Self::VerifySavedGlassReadbackOnly { position } => one(
                "saved-glass-readback-only",
                Offline,
                reload(position, R::GlassReadbackOnly, I::Empty, true),
            ),
            Self::VerifySavedAirAndInventory { position } => one(
                "saved-air-and-player-inventory-readback",
                Offline,
                reload(position, R::Air, I::CallbackReload, false),
            ),
        }
    }

    /// The `profile=` value of `RS_FABRIC_M3_INSTALLED_PLAYER_AUTH_MODE`.
    pub fn auth_marker(self) -> String {
        let debug = format!("{self:?}");
        match self.plan().auth {
            Auth::Online => debug
                .split_once(' ')
                .map_or(debug.clone(), |(name, _)| name.to_owned()),
            Auth::Offline => debug,
        }
    }
}

impl Plan {
    pub fn observation(&self, overlap: bool) -> Observation {
        match self.activity {
            Activity::Transport | Activity::PrepareSavedGlass | Activity::Reload { .. } => {
                Observation::Disabled
            }
            Activity::Action { kind, .. } => match kind {
                ActionKind::GlassBreak => Observation::WorldReceipts {
                    gold: false,
                    count: 1,
                },
                ActionKind::TwoCellGlassBreak => Observation::WorldReceipts {
                    gold: false,
                    count: 2,
                },
                ActionKind::FabricCallback => Observation::WorldReceipts {
                    gold: true,
                    count: 1,
                },
                ActionKind::StonePlacement { .. } => Observation::StonePlacement,
                ActionKind::Inventory(_) => Observation::InventoryCallback {
                    max_operations: overlap.then_some(2),
                },
            },
        }
    }
}

/// Environment variables the native region-write delay shim reads itself.
pub const NATIVE_SHIM_INPUTS: [&str; 4] = [
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
    "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
    "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
];

impl ScenarioSpec {
    /// Reads and validates one scenario file.
    pub fn load(path: &Path) -> Result<Self, String> {
        if !path.is_absolute() {
            return Err(format!(
                "--m3-scenario requires an absolute path, got {}",
                path.display()
            ));
        }
        let mut options = std::fs::OpenOptions::new();
        options.read(true);
        // Open once and check that same descriptor. `O_NOFOLLOW` refuses a symlink as the
        // final component only; the parent directories are trusted like any other absolute
        // path the caller passes. `O_NONBLOCK` makes a FIFO or device open return at once, so
        // the regular-file check below refuses it instead of the open waiting for a writer.
        #[cfg(unix)]
        std::os::unix::fs::OpenOptionsExt::custom_flags(
            &mut options,
            libc::O_NOFOLLOW | libc::O_NONBLOCK,
        );
        let file = options
            .open(path)
            .map_err(|error| format!("cannot open M3 scenario {}: {error}", path.display()))?;
        let metadata = file
            .metadata()
            .map_err(|error| format!("cannot inspect M3 scenario {}: {error}", path.display()))?;
        if !metadata.is_file() || metadata.len() > MAX_SPEC_BYTES {
            return Err(format!(
                "M3 scenario {} must be a regular file of at most {MAX_SPEC_BYTES} bytes",
                path.display()
            ));
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            if metadata.uid() != unsafe { libc::geteuid() } || metadata.mode() & 0o022 != 0 {
                return Err(format!(
                    "M3 scenario {} must be owned by this user and writable by no one else",
                    path.display()
                ));
            }
        }
        let mut bytes = Vec::new();
        std::io::Read::read_to_end(
            &mut std::io::Read::take(file, MAX_SPEC_BYTES + 1),
            &mut bytes,
        )
        .map_err(|error| format!("cannot read M3 scenario {}: {error}", path.display()))?;
        if bytes.len() as u64 > MAX_SPEC_BYTES {
            return Err(format!(
                "M3 scenario {} grew while it was read",
                path.display()
            ));
        }
        let spec: Self = serde_json::from_slice(&bytes)
            .map_err(|error| format!("invalid M3 scenario {}: {error}", path.display()))?;
        spec.validate()?;
        Ok(spec)
    }

    pub fn plan(&self) -> Plan {
        self.profile.plan()
    }

    pub fn has(&self, switch: Switch) -> bool {
        self.fixture.switches.contains(&switch)
    }

    pub fn runner(&self) -> Runner {
        let overlap = self.has(Switch::ConcurrentActionStartOverlap);
        match (self.profile, self.fixture.force_failure) {
            (Profile::OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure, _) => {
                Runner::PlayerDataFileForceFailure
            }
            (Profile::OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection, _) => {
                Runner::PlayerDataReceiptRejection
            }
            (
                _,
                Some(
                    ForceFailure::ParticipantFile
                    | ForceFailure::ParticipantDirectory
                    | ForceFailure::ParticipantPublishedDirectory,
                ),
            ) => Runner::ParticipantForceFailure,
            (_, Some(ForceFailure::RegionFile | ForceFailure::RegionDirectory)) => {
                Runner::RegionForceFailure
            }
            (_, None) => match (self.plan().sessions, overlap) {
                (Sessions::Concurrent, _) | (Sessions::One, true) => Runner::RequiredSessions {
                    required: 2,
                    max_active: 2,
                },
                (Sessions::Reconnect, _) => Runner::RequiredSessions {
                    required: 2,
                    max_active: 1,
                },
                (Sessions::One, false) => Runner::RequiredSessions {
                    required: 1,
                    max_active: 1,
                },
            },
        }
    }

    /// Fail-closed validation: absolute paths, bounded delays and positions,
    /// and each fault scoped to the offline profile that can absorb it.
    pub fn validate(&self) -> Result<(), String> {
        use Profile as P;
        if !self.server_directory.is_absolute() {
            return Err("M3 scenario server_directory must be absolute".into());
        }
        let profile = self.profile;
        let fixture = &self.fixture;
        let inventory_durability = profile == P::OfflineDurableInventoryCallback;
        let sequential = profile == P::OfflineDurableSequentialBlockBreak;
        let java_fallback = profile == P::OfflineDurableJavaFallbackBlockBreak;
        let after_travel = profile == P::OfflineDurableFabricCallbackAfterTravel;
        let sequential_recovery =
            matches!(profile, P::VerifySavedSequentialAirDurableRecovery { .. });
        let end_gold_recovery = matches!(profile, P::VerifySavedEndGoldDurableRecovery { .. });
        for switch in &fixture.switches {
            let allowed = match switch {
                Switch::DurableReceiptReplay
                | Switch::HoldStoppedServerThread
                | Switch::FullJavaHandoff => inventory_durability,
                Switch::DimensionTravel => {
                    profile == P::TransportOnly
                        || (sequential && fixture.action_dimension == Some(Dimension::End))
                }
                Switch::DimensionScopedRecoveryCapture => {
                    after_travel && fixture.prepare_position.is_some()
                }
                Switch::ConcurrentActionStartOverlap => {
                    profile == P::GlassBreak || inventory_durability
                }
                Switch::CrashAfterJavaFallbackWrite => java_fallback,
                Switch::ChunkRegionWriteCrash => after_travel,
                Switch::SaveTiming => true,
            };
            if !allowed {
                return Err(format!(
                    "M3 scenario switch {switch:?} is not valid for {profile:?}"
                ));
            }
        }
        let fixture_inputs = [
            (
                "region-write-delay",
                fixture.region_write_delay.is_some(),
                inventory_durability,
            ),
            (
                "force-failure",
                fixture.force_failure.is_some(),
                inventory_durability,
            ),
            (
                "playerdata-force-delay-ms",
                fixture.playerdata_force_delay_ms.is_some(),
                inventory_durability,
            ),
            (
                "region-durability-delay-ms",
                fixture.region_durability_delay_ms.is_some(),
                inventory_durability,
            ),
            (
                "participant-durability-delay-ms",
                fixture.participant_durability_delay_ms.is_some(),
                inventory_durability,
            ),
            (
                "action-dimension",
                fixture.action_dimension.is_some(),
                sequential || java_fallback || sequential_recovery,
            ),
            (
                "prepare-position",
                fixture.prepare_position.is_some(),
                after_travel || (sequential && fixture.action_dimension == Some(Dimension::End)),
            ),
            (
                "cross-target-position",
                fixture.cross_target_position.is_some(),
                sequential_recovery,
            ),
            (
                "dimension-scoped-recovery-expectations",
                fixture.dimension_scoped_recovery_expectations.is_some(),
                profile
                    == (P::VerifySavedEndGoldDurableRecovery {
                        position: FIRST_END_ACTION_POSITION,
                    }),
            ),
        ];
        for (name, present, allowed) in fixture_inputs {
            if present && !allowed {
                return Err(format!(
                    "M3 scenario fixture {name} is not valid for {profile:?}"
                ));
            }
        }
        if sequential_recovery && fixture.cross_target_position.is_none() {
            return Err("the cross-target recovery profile requires cross-target-position".into());
        }
        for delay in [
            fixture.playerdata_force_delay_ms,
            fixture.region_durability_delay_ms,
            fixture.participant_durability_delay_ms,
        ]
        .into_iter()
        .flatten()
        {
            if !(1..=MAX_FIXTURE_DELAY_MS).contains(&delay) {
                return Err(format!(
                    "M3 scenario durability delays must be 1 to {MAX_FIXTURE_DELAY_MS} ms"
                ));
            }
        }
        if let Some(delay) = &fixture.region_write_delay {
            delay.validate()?;
        }
        if fixture
            .prepare_position
            .is_some_and(|position| position != FIRST_END_ACTION_POSITION)
        {
            return Err(
                "M3 scenario prepare-position is restricted to the End action fixture 100,200,0"
                    .into(),
            );
        }
        for position in [
            fixture.cross_target_position,
            fixture.prepare_position,
            Some(self.position_or_origin()),
        ]
        .into_iter()
        .flatten()
        {
            if !in_world_bounds(position) {
                return Err(format!(
                    "M3 scenario position {position:?} is outside the world"
                ));
            }
        }
        if end_gold_recovery
            && fixture
                .dimension_scoped_recovery_expectations
                .as_ref()
                .is_some_and(|value| value.is_empty() || value.len() > 512)
        {
            return Err("M3 dimension-scoped recovery expectations must be 1 to 512 bytes".into());
        }
        Ok(())
    }

    fn position_or_origin(&self) -> BlockPos {
        match self.plan().activity {
            Activity::Reload { position, .. } => position,
            Activity::Action {
                kind: ActionKind::StonePlacement { support },
                ..
            } => support,
            Activity::Transport | Activity::PrepareSavedGlass | Activity::Action { .. } => {
                (0, 0, 0)
            }
        }
    }

    /// The inputs of the native `LD_PRELOAD` region-write delay shim
    /// (`scripts/test/m3-region-write-enospc-preload.c`). That shim runs inside this process
    /// and reads them with `getenv`, so a scenario that asks for the delay must also find
    /// them, with exactly these values, in the process environment.
    pub fn native_shim_environment(&self) -> BTreeMap<&'static str, String> {
        let mut inputs = self.probe_inputs();
        inputs.retain(|name, _| NATIVE_SHIM_INPUTS.contains(name));
        inputs
    }

    /// The probe inputs in the shape the shared embedded-launch code reads.
    /// Profiles imply the probes they cannot run without.
    pub fn probe_inputs(&self) -> BTreeMap<&'static str, String> {
        let fixture = &self.fixture;
        let mut inputs = BTreeMap::new();
        let mut set = |name: &'static str, value: String| {
            inputs.insert(name, value);
        };
        for (name, value) in self.plan().implied {
            set(name, (*value).to_owned());
        }
        for switch in &fixture.switches {
            let name = match switch {
                Switch::DurableReceiptReplay => "RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAY",
                Switch::HoldStoppedServerThread => "RS_FABRIC_M3_TEST_HOLD_STOPPED_SERVER_THREAD",
                Switch::FullJavaHandoff => "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF",
                Switch::DimensionTravel => {
                    set(
                        "RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL",
                        "overworld-nether-end".into(),
                    );
                    continue;
                }
                Switch::DimensionScopedRecoveryCapture => {
                    "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_CAPTURE"
                }
                Switch::ConcurrentActionStartOverlap => {
                    "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP"
                }
                Switch::CrashAfterJavaFallbackWrite => {
                    "RS_FABRIC_M3_TEST_CRASH_AFTER_JAVA_FALLBACK_WRITE"
                }
                Switch::ChunkRegionWriteCrash => "RS_FABRIC_M3_CHUNK_REGION_WRITE_CRASH",
                Switch::SaveTiming => "RS_FABRIC_M3_SAVE_TIMING_PROBE",
            };
            set(name, "1".into());
        }
        if let Some(delay) = &fixture.region_write_delay {
            set("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT", "delay".into());
            set(
                "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
                delay.delay_ms.to_string(),
            );
            set(
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
                delay.arm_file.display().to_string(),
            );
            set(
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
                delay.active_file.display().to_string(),
            );
        }
        if let Some(failure) = fixture.force_failure {
            let (name, value) = match failure {
                ForceFailure::RegionFile => (
                    "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE",
                    "region-file",
                ),
                ForceFailure::RegionDirectory => (
                    "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE",
                    "region-directory",
                ),
                ForceFailure::ParticipantFile => (
                    "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE",
                    "participant-file",
                ),
                ForceFailure::ParticipantDirectory => (
                    "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE",
                    "participant-directory",
                ),
                ForceFailure::ParticipantPublishedDirectory => (
                    "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE",
                    "participant-published-directory",
                ),
            };
            set(name, value.into());
        }
        let delays = [
            (
                "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS",
                fixture.playerdata_force_delay_ms,
            ),
            (
                "RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS",
                fixture.region_durability_delay_ms,
            ),
            (
                "RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS",
                fixture.participant_durability_delay_ms,
            ),
        ];
        for (name, delay) in delays {
            if let Some(delay) = delay {
                set(name, delay.to_string());
            }
        }
        if let Some(dimension) = fixture.action_dimension {
            set(
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION",
                match dimension {
                    Dimension::Nether => "minecraft:the_nether",
                    Dimension::End => "minecraft:the_end",
                }
                .into(),
            );
        }
        let positions = [
            (
                "RS_FABRIC_M3_TEST_PLAYER_ACTION_PREPARE_POSITION",
                fixture.prepare_position,
            ),
            (
                "RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION",
                fixture.cross_target_position,
            ),
        ];
        for (name, position) in positions {
            if let Some((x, y, z)) = position {
                set(name, format!("{x},{y},{z}"));
            }
        }
        if let Some(expectations) = &fixture.dimension_scoped_recovery_expectations {
            set(
                "RS_FABRIC_M3_TEST_DIMENSION_SCOPED_RECOVERY_EXPECTATIONS",
                expectations.clone(),
            );
        }
        inputs
    }
}

impl RegionWriteDelay {
    fn validate(&self) -> Result<(), String> {
        // The short delay exercises a successful transaction. The long delay
        // exercises expiration of the production transaction save deadline.
        if !matches!(self.delay_ms, 7_000 | 52_000) {
            return Err("M3 region-write delay probe requires 7000 or 52000 ms".into());
        }
        let (arm, active) = (self.arm_file.as_path(), self.active_file.as_path());
        let no_line_breaks = |path: &Path| {
            !path
                .as_os_str()
                .as_encoded_bytes()
                .iter()
                .any(|byte| matches!(byte, b'\n' | b'\r'))
        };
        if !arm.is_absolute()
            || !active.is_absolute()
            || arm == active
            || !no_line_breaks(arm)
            || !no_line_breaks(active)
            || arm.parent().is_none()
            || arm.parent() != active.parent()
            || !arm.parent().is_some_and(Path::is_dir)
        {
            return Err("M3 region-write delay arm paths must be distinct absolute files in one existing directory".into());
        }
        Ok(())
    }
}

fn in_world_bounds((x, y, z): BlockPos) -> bool {
    (-29_999_984..=29_999_984).contains(&x)
        && (-64..=319).contains(&y)
        && (-29_999_984..=29_999_984).contains(&z)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn spec(json: &str) -> Result<ScenarioSpec, String> {
        let spec: ScenarioSpec = serde_json::from_str(json).map_err(|error| error.to_string())?;
        spec.validate()?;
        Ok(spec)
    }

    fn with(profile: &str, fixture: &str) -> Result<ScenarioSpec, String> {
        spec(&format!(
            r#"{{"server_directory":"/fixture","profile":{profile},"fixture":{fixture}}}"#
        ))
    }

    #[test]
    fn profile_tag_is_the_runtime_marker_name() {
        let parsed = with(r#"{"VerifySavedAir":{"position":[1,80,-2]}}"#, "{}")
            .expect("valid reload scenario");
        assert_eq!(
            parsed.profile,
            Profile::VerifySavedAir {
                position: (1, 80, -2)
            }
        );
        assert_eq!(
            parsed.profile.auth_marker(),
            "VerifySavedAir { position: (1, 80, -2) }"
        );
        assert_eq!(
            Profile::OnlineVerifySavedGold {
                position: (1, 2, 3)
            }
            .auth_marker(),
            "OnlineVerifySavedGold"
        );
        assert_eq!(parsed.plan().name, "saved-air-readback");
    }

    #[cfg(unix)]
    #[test]
    fn scenario_files_must_be_private_regular_files() {
        use std::os::unix::fs::PermissionsExt;
        let directory =
            std::env::temp_dir().join(format!("rs-fabric-m3-scenario-load-{}", std::process::id()));
        std::fs::create_dir_all(&directory).unwrap();
        let path = directory.join("scenario.json");
        std::fs::write(
            &path,
            r#"{"server_directory":"/fixture","profile":"GlassBreak"}"#,
        )
        .unwrap();
        for (mode, accepted) in [(0o600, true), (0o644, true), (0o620, false), (0o666, false)] {
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(mode)).unwrap();
            assert_eq!(ScenarioSpec::load(&path).is_ok(), accepted, "mode {mode:o}");
        }
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600)).unwrap();
        let link = directory.join("link.json");
        std::os::unix::fs::symlink(&path, &link).unwrap();
        assert!(ScenarioSpec::load(&link).is_err());
        assert!(ScenarioSpec::load(&directory).is_err());
        // A FIFO is refused at once rather than blocking the open until a writer appears.
        let fifo = directory.join("fifo.json");
        let made = std::process::Command::new("mkfifo")
            .arg("-m")
            .arg("600")
            .arg(&fifo)
            .status()
            .unwrap();
        assert!(made.success());
        assert!(ScenarioSpec::load(&fifo)
            .unwrap_err()
            .contains("must be a regular file"));
        std::fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn unknown_fields_profiles_and_relative_paths_are_rejected() {
        assert!(with(r#""VerifyEmptyInventory""#, "{}").is_err());
        assert!(with(r#"{"GlassBreak":{"extra":1}}"#, "{}").is_err());
        assert!(with(r#""GlassBreak""#, r#"{"unknown":1}"#).is_err());
        assert!(spec(r#"{"server_directory":"fixture","profile":"GlassBreak"}"#).is_err());
        assert!(with(r#"{"VerifySavedAir":{"position":[1,400,0]}}"#, "{}").is_err());
    }

    #[test]
    fn durability_faults_are_scoped_to_the_offline_durable_inventory_profile() {
        let faults = [
            r#"{"force-failure":"region-file"}"#,
            r#"{"force-failure":"participant-published-directory"}"#,
            r#"{"playerdata-force-delay-ms":120000}"#,
            r#"{"region-durability-delay-ms":1}"#,
            r#"{"participant-durability-delay-ms":5}"#,
            r#"{"switches":["durable-receipt-replay","hold-stopped-server-thread","full-java-handoff"]}"#,
            r#"{"switches":["concurrent-action-start-overlap"]}"#,
        ];
        for fixture in faults {
            with(r#""OfflineDurableInventoryCallback""#, fixture)
                .unwrap_or_else(|error| panic!("{fixture}: {error}"));
            assert!(with(r#""OnlineDurableInventoryCallback""#, fixture).is_err());
        }
        for delay in [0, 120_001] {
            let fixture = format!(r#"{{"playerdata-force-delay-ms":{delay}}}"#);
            assert!(with(r#""OfflineDurableInventoryCallback""#, &fixture).is_err());
        }
        assert!(with(
            r#""OfflineDurableInventoryCallback""#,
            r#"{"force-failure":"playerdata-file"}"#
        )
        .is_err());
    }

    #[test]
    fn region_write_delay_requires_allowed_delays_and_sibling_absolute_files() {
        let directory = std::env::temp_dir();
        let arm = directory.join("arm");
        let active = directory.join("active");
        let fixture = |delay: u64, arm: &Path, active: &Path| {
            format!(
                r#"{{"region-write-delay":{{"delay-ms":{delay},"arm-file":{:?},"active-file":{:?}}}}}"#,
                arm.display().to_string(),
                active.display().to_string()
            )
        };
        let profile = r#""OfflineDurableInventoryCallback""#;
        for delay in [7_000, 52_000] {
            with(profile, &fixture(delay, &arm, &active)).expect("allowed delay");
        }
        assert!(with(profile, &fixture(8_000, &arm, &active)).is_err());
        assert!(with(profile, &fixture(7_000, &arm, &arm)).is_err());
        assert!(with(profile, &fixture(7_000, Path::new("arm"), &active)).is_err());
        assert!(with(
            profile,
            &fixture(7_000, &arm, &directory.join("x").join("active"))
        )
        .is_err());
    }

    #[test]
    fn dimension_probes_are_limited_to_the_exact_end_and_sequential_profiles() {
        let sequential = r#""OfflineDurableSequentialBlockBreak""#;
        with(sequential, r#"{"action-dimension":"minecraft:the_nether"}"#).expect("nether");
        with(
            sequential,
            r#"{"action-dimension":"minecraft:the_end","switches":["dimension-travel"],"prepare-position":[100,200,0]}"#,
        )
        .expect("end travel");
        assert!(with(
            sequential,
            r#"{"action-dimension":"minecraft:the_nether","switches":["dimension-travel"]}"#
        )
        .is_err());
        assert!(with(
            sequential,
            r#"{"action-dimension":"minecraft:the_end","prepare-position":[1,2,3]}"#
        )
        .is_err());
        assert!(with(sequential, r#"{"cross-target-position":[1,2,3]}"#).is_err());
        with(r#""TransportOnly""#, r#"{"switches":["dimension-travel"]}"#).expect("travel");
        assert!(with(r#""GlassBreak""#, r#"{"switches":["dimension-travel"]}"#).is_err());

        let travel = r#""OfflineDurableFabricCallbackAfterTravel""#;
        with(
            travel,
            r#"{"prepare-position":[100,200,0],"switches":["dimension-scoped-recovery-capture","chunk-region-write-crash"]}"#,
        )
        .expect("capture");
        assert!(with(
            travel,
            r#"{"switches":["dimension-scoped-recovery-capture"]}"#
        )
        .is_err());
        assert!(with(travel, r#"{"action-dimension":"minecraft:the_end"}"#).is_err());

        let first_end = r#"{"VerifySavedEndGoldDurableRecovery":{"position":[100,200,0]}}"#;
        let other_end = r#"{"VerifySavedEndGoldDurableRecovery":{"position":[101,200,0]}}"#;
        let expectations = r#"{"dimension-scoped-recovery-expectations":"minecraft:overworld=minecraft:air|0,minecraft:the_nether=minecraft:air|0"}"#;
        with(first_end, expectations).expect("first End expectations");
        assert!(with(other_end, expectations).is_err());
        assert!(with(
            first_end,
            r#"{"dimension-scoped-recovery-expectations":""}"#
        )
        .is_err());
    }

    #[test]
    fn cross_target_recovery_requires_its_position() {
        let profile = r#"{"VerifySavedSequentialAirDurableRecovery":{"position":[1,80,2]}}"#;
        assert!(with(profile, "{}").is_err());
        let parsed = with(profile, r#"{"cross-target-position":[2,80,2]}"#).expect("recovery");
        let inputs = parsed.probe_inputs();
        assert_eq!(inputs["RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_PROBE"], "1");
        assert_eq!(
            inputs["RS_FABRIC_M3_PLAYER_ACTION_CROSS_TARGET_POSITION"],
            "2,80,2"
        );
    }

    #[test]
    fn profiles_imply_their_required_probes() {
        let probes = |profile: &str| with(profile, "{}").expect("profile").probe_inputs();
        assert_eq!(
            probes(r#""OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure""#)
                ["RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE"],
            "playerdata-file"
        );
        assert_eq!(
            probes(r#""OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection""#)
                ["RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT"],
            "operation-sequence"
        );
        let travel = probes(r#""OfflineDurableFabricCallbackAfterTravel""#);
        assert_eq!(
            travel["RS_FABRIC_M3_TEST_PLAYER_DIMENSION_TRAVEL"],
            "overworld-nether-end"
        );
        assert_eq!(
            travel["RS_FABRIC_M3_TEST_PLAYER_ACTION_DIMENSION"],
            "minecraft:the_end"
        );
        let fallback = probes(r#""OfflineDurableJavaFallbackBlockBreak""#);
        assert_eq!(
            fallback["RS_FABRIC_M3_PLAYER_ACTION_SAME_CELL_JAVA_FALLBACK_PROBE"],
            "1"
        );
        assert!(probes(r#""GlassBreak""#).is_empty());
    }

    #[test]
    fn runner_and_session_limits_follow_the_profile_and_fault() {
        let runner =
            |profile: &str, fixture: &str| with(profile, fixture).expect("scenario").runner();
        let sessions = |required, max_active| Runner::RequiredSessions {
            required,
            max_active,
        };
        assert_eq!(runner(r#""GlassBreak""#, "{}"), sessions(1, 1));
        assert_eq!(
            runner(
                r#""GlassBreak""#,
                r#"{"switches":["concurrent-action-start-overlap"]}"#
            ),
            sessions(2, 2)
        );
        assert_eq!(runner(r#""ConcurrentTransportOnly""#, "{}"), sessions(2, 2));
        assert_eq!(runner(r#""GlassBreakThenReconnect""#, "{}"), sessions(2, 1));
        let inventory = r#""OfflineDurableInventoryCallback""#;
        assert_eq!(
            runner(inventory, r#"{"force-failure":"participant-file"}"#),
            Runner::ParticipantForceFailure
        );
        assert_eq!(
            runner(inventory, r#"{"force-failure":"region-directory"}"#),
            Runner::RegionForceFailure
        );
        assert_eq!(
            runner(
                r#""OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure""#,
                "{}"
            ),
            Runner::PlayerDataFileForceFailure
        );
        let overlap = with(
            inventory,
            r#"{"switches":["concurrent-action-start-overlap"]}"#,
        )
        .expect("overlap");
        assert_eq!(
            overlap.plan().observation(true),
            Observation::InventoryCallback {
                max_operations: Some(2)
            }
        );
    }

    /// Every `.rs` file under `directory`.
    fn rust_sources(directory: &Path) -> Vec<PathBuf> {
        let (directories, files): (Vec<_>, Vec<_>) = std::fs::read_dir(directory)
            .expect("source directory")
            .map(|entry| entry.expect("source entry").path())
            .partition(|path| path.is_dir());
        files
            .into_iter()
            .filter(|path| path.extension().is_some_and(|extension| extension == "rs"))
            .chain(directories.iter().flat_map(|child| rust_sources(child)))
            .collect()
    }

    /// The forms of environment access the guard accounts for.
    const ENVIRONMENT_ACCESSES: [&str; 3] = ["env::var", "env::{", "ProbeInputs::Environment"];

    /// `source` without its `#[cfg(test)] mod name { ... }` blocks. rustfmt closes a
    /// top-level module with `}` at column 0, so the first such line ends the block.
    fn production_source(source: &str) -> String {
        const TEST_MODULE: &str = "\n#[cfg(test)]\nmod ";
        let mut rest = source;
        let mut production = String::new();
        while let Some(start) = rest.find(TEST_MODULE) {
            let (before, block) = rest.split_at(start);
            production.push_str(before);
            let inline = block
                .lines()
                .nth(2)
                .is_some_and(|header| header.ends_with('{'));
            let end = block.find("\n}\n").filter(|_| inline);
            let kept = if end.is_some() { 0 } else { TEST_MODULE.len() };
            production.push_str(&block[..kept]);
            rest = &block[end.map_or(kept, |end| end + 2)..];
        }
        production.push_str(rest);
        production
    }

    /// The `fn` that encloses byte `index`, or `<item>` outside any function.
    fn enclosing_function(source: &str, index: usize) -> String {
        source[..index]
            .lines()
            .rev()
            .find_map(declared_function)
            .unwrap_or_else(|| "<item>".to_owned())
    }

    /// The name a line declares with `fn`, after any of its qualifiers.
    fn declared_function(line: &str) -> Option<String> {
        let (qualifiers, rest) = line.split_once("fn ")?;
        let declaration = qualifiers.split_whitespace().all(|word| {
            matches!(
                word,
                "pub" | "pub(crate)" | "pub(super)" | "const" | "async" | "unsafe" | "extern"
            ) || word.starts_with('"')
        });
        let name = rest
            .split(|c: char| !(c.is_alphanumeric() || c == '_'))
            .next()?;
        (declaration && !name.is_empty()).then(|| name.to_owned())
    }

    /// The literal a same-file `const` or `static` `&str` holds.
    fn constant(source: &str, name: &str) -> Option<String> {
        if !name
            .chars()
            .all(|c| c.is_ascii_uppercase() || c.is_ascii_digit() || c == '_')
        {
            return None;
        }
        ["const", "static"].into_iter().find_map(|keyword| {
            let start = source.find(&format!("{keyword} {name}: &"))?;
            let declaration = source[start..].split(';').next()?;
            let (kind, value) = declaration.split_once('=')?;
            let literal = value.trim().strip_prefix('"')?.strip_suffix('"')?;
            (kind.ends_with("str ") && !literal.contains('"')).then(|| literal.to_owned())
        })
    }

    /// What one access reads: the `RS_FABRIC_M3_*` name of a literal or same-file constant
    /// argument, `None` for any other literal name, or else the access form itself, so
    /// that `vars()`, a computed or foreign argument, a forwarded name, an imported or
    /// passed `env::var` and `ProbeInputs::Environment` all need an allowlisted function.
    fn environment_read(source: &str, access: &str, rest: &str) -> Option<String> {
        if access != "env::var" {
            return Some(access.to_owned());
        }
        let Some(argument) = ["(", "_os("]
            .into_iter()
            .find_map(|call| rest.strip_prefix(call))
        else {
            let suffix = rest
                .split(|c: char| !(c.is_alphanumeric() || c == '_'))
                .next();
            return Some(format!("env::var{}", suffix.unwrap_or_default()));
        };
        let argument = argument.split([')', ',']).next()?.trim();
        let name = match argument.strip_prefix('"') {
            Some(literal) => literal.strip_suffix('"').map(str::to_owned),
            None => constant(source, argument),
        };
        match name {
            Some(name) => name.starts_with("RS_FABRIC_M3_").then_some(name),
            None => Some(format!("env::var({argument})")),
        }
    }

    /// `(function, read)` for every environment access in one file's production code.
    fn environment_sites(source: &str) -> Vec<(String, String)> {
        let source = production_source(source);
        ENVIRONMENT_ACCESSES
            .into_iter()
            .flat_map(|access| source.match_indices(access))
            .filter_map(|(index, access)| {
                let read = environment_read(&source, access, &source[index + access.len()..])?;
                Some((enclosing_function(&source, index), read))
            })
            .collect()
    }

    /// Numbers repeated `(file, function, read)` sites, so a second identical read in an
    /// allowlisted function is still a new site.
    fn numbered(sites: impl IntoIterator<Item = Site>) -> BTreeSet<(Site, usize)> {
        let mut seen = BTreeMap::<Site, usize>::new();
        sites
            .into_iter()
            .map(|site| {
                let count = seen.entry(site.clone()).or_default();
                *count += 1;
                (site, *count)
            })
            .collect()
    }

    type Site = (String, String, String);

    /// `(file, function, read)` for every environment access in `src/`, skipping the
    /// files that are only declared as `#[cfg(test)] mod name;`.
    fn environment_probe_reads() -> BTreeSet<(Site, usize)> {
        let sources = rust_sources(&Path::new(env!("CARGO_MANIFEST_DIR")).join("src"))
            .into_iter()
            .map(|path| {
                let source = std::fs::read_to_string(&path).expect("source file");
                (path, source)
            })
            .collect::<Vec<_>>();
        let is_test_module = |path: &Path| {
            let stem = path.file_stem().expect("file stem").to_string_lossy();
            sources
                .iter()
                .any(|(_, source)| source.contains(&format!("#[cfg(test)]\nmod {stem};")))
        };
        numbered(
            sources
                .iter()
                .filter(|(path, _)| !is_test_module(path))
                .flat_map(|(path, source)| {
                    let file = path.file_name().expect("file name").to_string_lossy();
                    environment_sites(source)
                        .into_iter()
                        .map(move |(function, read)| (file.to_string(), function, read))
                }),
        )
    }

    /// Every environment access production code may make, by file and function, once per
    /// site. Installed scenario runs refuse every `RS_FABRIC_M3_*` variable and pass their
    /// probes through `ProbeInputs`, so no JNI callback and no scenario path is listed.
    const ALLOWED_ENVIRONMENT_READS: [(&str, &str, &[&str]); 13] = [
        // Each launch sheds inherited Java launcher options.
        (
            "execution_profile.rs",
            "clear_java_launcher_injection_environment",
            &["env::vars_os"; 2],
        ),
        // ProbeInputs::Environment itself, Phase 8 promotion, and the Phase 4 and Hybrid
        // entries (with the player-break fallback names refused next to dimension travel).
        ("java_bridge.rs", "get", &["env::var(name)"]),
        ("java_bridge.rs", "required", &["env::var(name)"]),
        (
            "java_bridge.rs",
            "start_embedded_fabric",
            &["ProbeInputs::Environment"],
        ),
        (
            "java_bridge.rs",
            "start_m3_installed",
            &[
                "ProbeInputs::Environment",
                "ProbeInputs::Environment",
                "env::var(name)",
            ],
        ),
        // The Phase 4 outbound block-update trace.
        (
            "m3_player_transport.rs",
            "transfer_java_packets_to_rust_generation",
            &["RS_FABRIC_M3_TRACE_OUTBOUND_BLOCK_UPDATES"],
        ),
        (
            "phase8.rs",
            "inherited_snapshot_descriptor",
            &["env::var(name)"],
        ),
        (
            "phase8.rs",
            "validate_phase8_promotion_worker_environment",
            &["env::var(name)", "env::vars_os"],
        ),
        // The Hybrid one-shot force-failure runner.
        (
            "main.rs",
            "main",
            &[
                "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE",
                "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE",
            ],
        ),
        // Ambient JVM options and probe variables for Hybrid and scenario runs, and the
        // Phase 4 embedded player session.
        (
            "main.rs",
            "preflight_m3_player_session",
            &[
                "env::var(name)",
                "env::var(name)",
                "env::vars_os",
                "RS_FABRIC_M3_PLAYER_ACTION_PROBE",
                "RS_FABRIC_M3_PLAYER_ACTION_TRANSACTION_PROBE",
                "RS_FABRIC_M3_PLAYER_FABRIC_MOD_MUTATION",
            ],
        ),
        (
            "main.rs",
            "reject_m3_hybrid_test_environment",
            &["env::vars_os"],
        ),
        // The Phase 4 embedded world-time and authority selection.
        (
            "main.rs",
            "start_optional_java_runtime",
            &[
                "RS_FABRIC_M3_JAVA_WORLD_AUTHORITY",
                "RS_FABRIC_M3_RUST_WORLD_TIME",
                "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE",
            ],
        ),
        // A build without jvm-callback refuses these.
        (
            "main.rs",
            "reject_jvm_options_without_feature",
            &[
                "RS_FABRIC_M3_JAVA_WORLD_AUTHORITY",
                "RS_FABRIC_M3_RUST_WORLD_TIME",
                "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_DISCONNECT_SAVE_SEQUENCE",
                "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_FINISH_FAILURE_SEQUENCE",
                "RS_FABRIC_M3_TEST_INJECT_WORLD_TIME_STATE_DIVERGENCE_SEQUENCE",
                "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS",
                "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE",
                "RS_FABRIC_M3_TEST_REJECT_PLAYERDATA_READBACK_RECEIPT",
                "RS_FABRIC_M3_TEST_SCHEDULE_WORLD_TIME_FAILURE_EVENT_SEQUENCE",
                "RS_FABRIC_M3_TEST_VERIFY_FAILURE_BLOCK_AIR",
            ],
        ),
    ];

    fn allowed_environment_reads() -> BTreeSet<(Site, usize)> {
        numbered(
            ALLOWED_ENVIRONMENT_READS
                .into_iter()
                .flat_map(|(file, function, reads)| {
                    reads
                        .iter()
                        .map(move |read| (file.to_owned(), function.to_owned(), (*read).to_owned()))
                }),
        )
    }

    #[test]
    fn only_environment_driven_entry_points_read_m3_probes_from_the_environment() {
        let found = environment_probe_reads();
        assert!(found.len() > 30, "the scan found too little: {found:#?}");
        let allowed = allowed_environment_reads();
        assert!(
            found == allowed,
            "unlisted environment reads: {:#?}\nstale allowlist entries: {:#?}",
            found.difference(&allowed).collect::<Vec<_>>(),
            allowed.difference(&found).collect::<Vec<_>>()
        );
    }

    #[test]
    fn the_environment_guard_flags_every_known_bypass() {
        let bypasses = [
            r#"fn bypass() { std::env::var(concat!("RS_FABRIC_M3_", "TEST_FULL_JAVA_HANDOFF")) }"#,
            r#"fn bypass() { env::var(format!("RS_FABRIC_M3_{}", "TEST_FULL_JAVA_HANDOFF")) }"#,
            r#"fn bypass() { env::var(crate::m3_scenario::FULL_JAVA_HANDOFF) }"#,
            "const HANDOFF: &'static str = \"RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF\";\n\
             fn bypass() { std::env::var_os(HANDOFF) }",
            r#"fn bypass() { env::vars().find(|(k, _)| k == "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF") }"#,
            "fn probe_flag(name: &str) -> bool { std::env::var(name).is_ok() }\n\
             fn bypass() { probe_flag(\"RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF\") }",
            r#"fn bypass() { ProbeInputs::Environment.is("RS_FABRIC_M3_TEST_HOLD_STOPPED_SERVER_THREAD", "1") }"#,
            "use std::env::var;\nfn bypass() { var(\"RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF\") }",
            r#"fn bypass() { std::env::var("RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF") }"#,
        ];
        let allowed = allowed_environment_reads();
        for bypass in bypasses {
            // Inside a real JNI callback, after any listed read of the same file.
            let source = format!(
                "extern \"system\" fn phase4_launch_failed() {{}}\n{}",
                bypass.replace("fn bypass()", "extern \"system\" fn phase4_launch_failed()")
            );
            let sites = environment_sites(&source)
                .into_iter()
                .map(|(function, read)| ("java_bridge.rs".to_owned(), function, read));
            let flagged = numbered(sites).difference(&allowed).count();
            assert!(flagged > 0, "the guard missed: {bypass}");
        }
        assert!(environment_sites(r#"fn f() { env::var("HOME") }"#).is_empty());
    }

    /// The JSON form of one `Profile` variant line, with a placeholder position.
    fn profile_json(line: &str) -> String {
        let name = line.split([' ', ',']).next().expect("variant name");
        let Some((_, field)) = line.split_once("{ ") else {
            return format!(r#""{name}""#);
        };
        let field = field.split(':').next().expect("field name");
        format!(r#"{{"{name}":{{"{field}":[0,64,0]}}}}"#)
    }

    /// Every profile, read from the enum's source so the list cannot drift.
    fn all_profiles() -> Vec<Profile> {
        let source = include_str!("m3_scenario.rs");
        let start = source.find("pub enum Profile {").expect("Profile enum");
        let body = &source[start..start + source[start..].find("\n}\n").expect("enum end")];
        body.lines()
            .filter_map(|line| line.strip_prefix("    "))
            .filter(|line| line.starts_with(|first: char| first.is_ascii_uppercase()))
            .map(|line| serde_json::from_str(&profile_json(line)).expect("variant deserializes"))
            .collect()
    }

    /// A durable action ends at Java's durable receipt; a non-durable one at the live receipt.
    /// Moving a profile between these lists changes when Rust releases action ownership.
    #[test]
    fn every_profile_has_a_pinned_durable_commit_classification() {
        const DURABLE: [&str; 15] = [
            "OfflineDurableFabricCallbackAfterTravel",
            "OfflineDurableInventoryCallback",
            "OfflineDurableInventoryCallbackAfterPlayerDataForceCrash",
            "OfflineDurableInventoryCallbackWithPlayerDataFileForceFailure",
            "OfflineDurableInventoryCallbackWithPlayerDataReceiptRejection",
            "OfflineDurableJavaFallbackBlockBreak",
            "OfflineDurableSequentialBlockBreak",
            "OfflineDurableStonePlacement",
            "OfflineDurableStonePlacementAfterPlayerDataForceCrash",
            "OnlineDurableFabricCallbackAfterWriteCrash",
            "OnlineDurableFabricCallbackGlassBreak",
            "OnlineDurableGlassBreak",
            "OnlineDurableInventoryCallback",
            "OnlineDurableInventoryCallbackAfterPlayerDataForceCrash",
            "OnlineDurableInventoryCallbackAfterVanillaPlayerDataBackupCrash",
        ];
        const NON_DURABLE: [&str; 7] = [
            "GlassBreak",
            "GlassBreakThenReconnect",
            "InventoryCallback",
            "InventoryCallbackOffThreadFault",
            "InventoryCallbackPostAckReplayFault",
            "OnlineGlassBreak",
            "OnlineInventoryCallback",
        ];
        for profile in all_profiles() {
            let debug = format!("{profile:?}");
            let name = debug.split(' ').next().expect("variant name");
            let expected = if DURABLE.contains(&name) {
                Some(true)
            } else if NON_DURABLE.contains(&name) {
                Some(false)
            } else {
                None
            };
            let actual = match profile.plan().activity {
                Activity::Action { durable, .. } => Some(durable),
                Activity::Transport | Activity::PrepareSavedGlass | Activity::Reload { .. } => None,
            };
            assert_eq!(actual, expected, "{name}");
        }
    }

    #[test]
    fn every_profile_has_a_consistent_plan() {
        let all = all_profiles();
        assert_eq!(all.len(), 45);
        for profile in all {
            let plan = profile.plan();
            let named_online = format!("{profile:?}").starts_with("Online");
            assert_eq!(named_online, plan.auth == Auth::Online, "{profile:?}");
            if let Activity::Reload {
                expect,
                inventory,
                recovery,
                ..
            } = plan.activity
            {
                // Saved non-Air blocks are only read back with an empty inventory.
                let empty_inventory_required = matches!(
                    expect,
                    ReloadExpectation::Glass
                        | ReloadExpectation::GlassReadbackOnly
                        | ReloadExpectation::Gold
                        | ReloadExpectation::GoldReadbackOnly
                        | ReloadExpectation::Stone
                );
                assert!(
                    !empty_inventory_required || inventory == InventoryCheck::Empty,
                    "{profile:?}"
                );
                if inventory == InventoryCheck::Stone {
                    assert!(recovery && expect == ReloadExpectation::AirReadbackOnly);
                }
            }
        }
    }
}

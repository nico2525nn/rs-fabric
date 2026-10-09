use std::{env, net::SocketAddr, str::FromStr};

#[cfg(feature = "jvm-callback")]
use std::{
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
};

#[cfg(feature = "jvm-callback")]
use rs_fabric_runtime::event_dispatch::DispatchMode;
use rs_fabric_runtime::{
    event_dispatch::GuardedEventDispatcher,
    pumpkin_adapter::{initialize_clients, stream_visible_chunks, PumpkinChunkWorker},
    tick::{advance_runtime_tick, FixedTickClock, RuntimeTick},
};
use valence::{
    network::{ConnectionMode, NetworkSettings},
    prelude::{App, DefaultPlugins, IntoSystemConfigs, Update},
};

#[cfg(feature = "jvm-callback")]
use valence::prelude::AppExit;

#[cfg(feature = "jvm-callback")]
const PHASE4_TICK_DISPATCH_READY_COUNT: u64 = 40;

fn main() {
    #[cfg(feature = "jvm-callback")]
    let (java_callback, phase4_harness) = start_optional_java_runtime().unwrap_or_else(|error| {
        eprintln!("JVM callback startup failed: {error}");
        std::process::exit(1);
    });
    #[cfg(not(feature = "jvm-callback"))]
    reject_jvm_options_without_feature().unwrap_or_else(|error| {
        eprintln!("JVM callback startup failed: {error}");
        std::process::exit(1);
    });

    let network = network_settings();
    let mut app = App::new();
    #[cfg(feature = "jvm-callback")]
    let mut full_java_restart_launch = None;
    #[cfg(feature = "jvm-callback")]
    let full_java_restart_requested = Arc::new(AtomicBool::new(false));
    #[cfg(feature = "jvm-callback")]
    let full_java_restart_requires_saved_world = Arc::new(AtomicBool::new(true));
    #[cfg(feature = "jvm-callback")]
    let full_java_restart_world_directory = Arc::new(Mutex::new(None));
    #[cfg(feature = "jvm-callback")]
    let embedded_jvm_destroyed = Arc::new(AtomicBool::new(false));
    app.insert_resource(network)
        .insert_resource(PumpkinChunkWorker::default())
        .insert_resource(FixedTickClock::default())
        .insert_resource(GuardedEventDispatcher::default())
        .add_plugins(DefaultPlugins)
        .add_event::<RuntimeTick>()
        .add_systems(
            Update,
            (
                initialize_clients,
                stream_visible_chunks.after(initialize_clients),
                advance_runtime_tick,
            ),
        );

    #[cfg(feature = "jvm-callback")]
    app.add_systems(
        Update,
        update_guarded_event_dispatch.after(advance_runtime_tick),
    );

    #[cfg(feature = "jvm-callback")]
    if let Some(runtime) = java_callback
        .as_ref()
        .filter(|runtime| runtime.is_fabric_server())
    {
        let launch = runtime
            .full_java_launch_configuration()
            .expect("embedded Fabric runtime retains its standalone Java launch config");
        full_java_restart_launch = Some(launch.clone());
        app.insert_resource(RuntimeDeoptimizationSupervisor::new(
            Arc::clone(&full_java_restart_requested),
            Arc::clone(&full_java_restart_requires_saved_world),
            Arc::clone(&full_java_restart_world_directory),
            Arc::clone(&embedded_jvm_destroyed),
        ));
        app.add_systems(
            Update,
            supervise_runtime_deoptimization.after(drive_phase4_harness),
        );
    }

    #[cfg(feature = "jvm-callback")]
    if let Some(java_callback) = java_callback {
        app.insert_resource(java_callback);
    }
    #[cfg(feature = "jvm-callback")]
    if let Some(phase4_harness) = phase4_harness {
        app.insert_resource(phase4_harness);
        app.add_systems(
            Update,
            drive_phase4_harness.after(update_guarded_event_dispatch),
        );
    }

    app.run();

    #[cfg(feature = "jvm-callback")]
    if full_java_restart_requested.load(Ordering::Acquire) {
        let launch = full_java_restart_launch
            .expect("a requested FULL_JAVA restart retains its standalone launch configuration");
        if !embedded_jvm_destroyed.load(Ordering::Acquire) {
            eprintln!("RS_FABRIC_PHASE8_FULL_JAVA_RESTART_FAILED embedded compatibility JVM was not destroyed");
            std::process::exit(1);
        }
        let requires_saved_world = full_java_restart_requires_saved_world.load(Ordering::Acquire);
        let saved_world_directory = if requires_saved_world {
            full_java_restart_world_directory
                .lock()
                .ok()
                .and_then(|directory| directory.clone())
                .unwrap_or_else(|| {
                    eprintln!("RS_FABRIC_PHASE8_FULL_JAVA_RESTART_FAILED saved world path was not captured");
                    std::process::exit(1);
                })
                .into()
        } else {
            None
        };
        drop(app);
        println!("RS_FABRIC_PHASE8_FULL_JAVA_RESTART_START same_configuration=true");
        rs_fabric_runtime::java_bridge::run_full_java_server(
            &launch,
            saved_world_directory.as_deref(),
        )
        .unwrap_or_else(|error| {
            eprintln!("RS_FABRIC_PHASE8_FULL_JAVA_RESTART_FAILED {error}");
            std::process::exit(1);
        });
    }
}

#[cfg(feature = "jvm-callback")]
type OptionalJavaCallback = Option<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>;

#[cfg(feature = "jvm-callback")]
fn start_optional_java_runtime(
) -> Result<(OptionalJavaCallback, Option<Phase4SmokeHarness>), String> {
    let embedded_config = env::var_os("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG");
    let callback_jar = env::var_os("RS_FABRIC_JVM_CALLBACK_JAR");
    if embedded_config.is_some() && callback_jar.is_some() {
        return Err(
            "RS_FABRIC_EMBEDDED_RUNTIME_CONFIG and RS_FABRIC_JVM_CALLBACK_JAR are mutually exclusive"
                .into(),
        );
    }

    if let Some(config_path) = embedded_config {
        let mode = match env::var("RS_FABRIC_PHASE4_MODE").as_deref() {
            Ok("noop") => Phase4SmokeMode::Noop,
            Ok("tick") => Phase4SmokeMode::Tick,
            Ok("phase5") => Phase4SmokeMode::Phase5,
            Ok("phase6") => Phase4SmokeMode::Phase6,
            Ok("phase7") => Phase4SmokeMode::Phase7,
            Ok("phase8-class") => Phase4SmokeMode::Phase8Class,
            Ok("phase8-hidden") => Phase4SmokeMode::Phase8Hidden,
            Ok("phase8-retransform") => Phase4SmokeMode::Phase8Retransform,
            Ok("phase8-thread") => Phase4SmokeMode::Phase8Thread,
            Ok("phase8-mixin-thread") => Phase4SmokeMode::Phase8MixinThread,
            Ok("phase8-mixin-provenance") => Phase4SmokeMode::Phase8MixinProvenance,
            Ok("phase8-thread-init-failure") => Phase4SmokeMode::Phase8ThreadStartupFailure,
            Ok("phase8-session-init-failure") => Phase4SmokeMode::Phase8SessionStartupFailure,
            Ok("phase8-save-failure") => Phase4SmokeMode::Phase8SaveFailure,
            Ok("phase8-dispatch-race") => Phase4SmokeMode::Phase8DispatchRace,
            Ok("phase8-world-drift") => Phase4SmokeMode::Phase8WorldDrift,
            Ok(mode) => {
                return Err(format!(
                    "unknown RS_FABRIC_PHASE4_MODE {mode:?}; expected `noop`, `tick`, `phase5`, `phase6`, `phase7`, `phase8-class`, `phase8-hidden`, `phase8-retransform`, `phase8-thread`, `phase8-mixin-thread`, `phase8-mixin-provenance`, `phase8-thread-init-failure`, `phase8-session-init-failure`, `phase8-save-failure`, `phase8-dispatch-race`, or `phase8-world-drift`"
                ));
            }
            Err(_) => {
                return Err("RS_FABRIC_PHASE4_MODE is required for an embedded Fabric run".into())
            }
        };
        let game_directory = env::var_os("RS_FABRIC_GAME_DIRECTORY").map(std::path::PathBuf::from);
        let java_callback =
            rs_fabric_runtime::java_bridge::JavaCallbackRuntime::start_embedded_fabric(
                &std::path::PathBuf::from(config_path),
                game_directory.as_deref(),
                mode != Phase4SmokeMode::Noop,
                matches!(
                    mode,
                    Phase4SmokeMode::Phase5 | Phase4SmokeMode::Phase6 | Phase4SmokeMode::Phase7
                ),
                mode == Phase4SmokeMode::Phase6,
                mode == Phase4SmokeMode::Phase7,
                mode.phase8_probe(),
            )?;
        println!("RS_FABRIC_PHASE4_JVM_STARTED mode={}", mode.as_str());
        return Ok((Some(java_callback), Some(Phase4SmokeHarness::new(mode))));
    }

    let Some(callback_jar) = callback_jar else {
        return Ok((None, None));
    };

    let callback_jar = std::path::PathBuf::from(callback_jar);
    let payload = "from-rust-server-雪🚀";
    let runtime = rs_fabric_runtime::java_bridge::JavaCallbackRuntime::start(&callback_jar)?;
    let response = runtime.invoke_once(payload)?;
    let expected = format!("17|jvm-callback:{payload}");
    if response != expected {
        return Err(format!(
            "expected Java 17 callback response {expected:?}, received {response:?}"
        ));
    }
    println!("RS_FABRIC_PHASE3_JVM_CALLBACK_OK response={response}");
    Ok((Some(runtime), None))
}

#[cfg(not(feature = "jvm-callback"))]
fn reject_jvm_options_without_feature() -> Result<(), String> {
    if env::var_os("RS_FABRIC_JVM_CALLBACK_JAR").is_some()
        || env::var_os("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG").is_some()
    {
        Err("JVM runtime variables require the `jvm-callback` Cargo feature".into())
    } else {
        Ok(())
    }
}

#[cfg(feature = "jvm-callback")]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase4SmokeMode {
    Noop,
    Tick,
    Phase5,
    Phase6,
    Phase7,
    Phase8Class,
    Phase8Hidden,
    Phase8Retransform,
    Phase8Thread,
    Phase8MixinThread,
    Phase8MixinProvenance,
    Phase8ThreadStartupFailure,
    Phase8SessionStartupFailure,
    Phase8SaveFailure,
    Phase8DispatchRace,
    Phase8WorldDrift,
}

#[cfg(feature = "jvm-callback")]
impl Phase4SmokeMode {
    fn as_str(self) -> &'static str {
        match self {
            Self::Noop => "noop",
            Self::Tick => "tick",
            Self::Phase5 => "phase5",
            Self::Phase6 => "phase6",
            Self::Phase7 => "phase7",
            Self::Phase8Class => "phase8-class",
            Self::Phase8Hidden => "phase8-hidden",
            Self::Phase8Retransform => "phase8-retransform",
            Self::Phase8Thread => "phase8-thread",
            Self::Phase8MixinThread => "phase8-mixin-thread",
            Self::Phase8MixinProvenance => "phase8-mixin-provenance",
            Self::Phase8ThreadStartupFailure => "phase8-thread-init-failure",
            Self::Phase8SessionStartupFailure => "phase8-session-init-failure",
            Self::Phase8SaveFailure => "phase8-save-failure",
            Self::Phase8DispatchRace => "phase8-dispatch-race",
            Self::Phase8WorldDrift => "phase8-world-drift",
        }
    }

    fn uses_tick_dispatch(self) -> bool {
        matches!(
            self,
            Self::Tick
                | Self::Phase5
                | Self::Phase6
                | Self::Phase7
                | Self::Phase8Class
                | Self::Phase8Hidden
                | Self::Phase8Retransform
                | Self::Phase8Thread
                | Self::Phase8MixinThread
                | Self::Phase8MixinProvenance
                | Self::Phase8SaveFailure
                | Self::Phase8ThreadStartupFailure
                | Self::Phase8DispatchRace
                | Self::Phase8WorldDrift
        )
    }

    fn phase8_probe(self) -> Option<&'static str> {
        match self {
            Self::Phase8Class => Some("class"),
            Self::Phase8Hidden => Some("hidden"),
            Self::Phase8Retransform => Some("retransform"),
            Self::Phase8Thread => Some("thread"),
            Self::Phase8MixinThread => Some("mixin-thread"),
            Self::Phase8MixinProvenance => Some("mixin-provenance"),
            Self::Phase8ThreadStartupFailure => Some("thread-init-failure"),
            Self::Phase8SessionStartupFailure => Some("session-init-failure"),
            Self::Phase8SaveFailure => Some("save-failure"),
            Self::Phase8DispatchRace => Some("dispatch-race"),
            Self::Phase8WorldDrift => Some("world-drift"),
            _ => None,
        }
    }

    fn is_phase8(self) -> bool {
        self.phase8_probe().is_some()
    }

    fn startup_timeout_ticks(self) -> u64 {
        // Every smoke mode boots the complete Fabric development classpath.
        // The observer authenticates that Mixin-heavy startup synchronously, so
        // a two-minute deadline can expire during normal class transformation.
        6000
    }
}

#[cfg(feature = "jvm-callback")]
#[derive(bevy_ecs::prelude::Resource)]
struct Phase4SmokeHarness {
    mode: Phase4SmokeMode,
    started_at_tick: Option<u64>,
    stop_requested_at_tick: Option<u64>,
    protocol_gate: Option<PathBuf>,
    protocol_ready_at_tick: Option<u64>,
    last_protocol_gate_check_tick: Option<u64>,
    stop_requested: bool,
    phase8_requirement_seen: bool,
    complete: bool,
}

#[cfg(feature = "jvm-callback")]
impl Phase4SmokeHarness {
    fn new(mode: Phase4SmokeMode) -> Self {
        Self {
            mode,
            started_at_tick: None,
            stop_requested_at_tick: None,
            protocol_gate: env::var_os("RS_FABRIC_PHASE4_PROTOCOL_GATE").map(PathBuf::from),
            protocol_ready_at_tick: None,
            last_protocol_gate_check_tick: None,
            stop_requested: false,
            phase8_requirement_seen: false,
            complete: false,
        }
    }

    fn wait_for_protocol_gate(&mut self, tick: u64) -> bool {
        let Some(gate) = self.protocol_gate.as_ref() else {
            return false;
        };
        let ready_at = *self.protocol_ready_at_tick.get_or_insert(tick);
        if tick.saturating_sub(ready_at) > 7200 {
            phase4_smoke_failure(
                "protocol smoke did not release the Phase 4 gate within 360 seconds".into(),
            );
        }
        if self
            .last_protocol_gate_check_tick
            .is_some_and(|last| tick.saturating_sub(last) < 20)
        {
            return true;
        }
        self.last_protocol_gate_check_tick = Some(tick);
        !gate.is_file()
    }

    fn publish_phase8_protocol_ready(
        &mut self,
        tick: u64,
        dispatches: u64,
        mode: DispatchMode,
        startup_failed: bool,
    ) {
        if self.protocol_gate.is_none() || self.protocol_ready_at_tick.is_some() {
            return;
        }
        self.protocol_ready_at_tick = Some(tick);
        println!(
            "RS_FABRIC_PHASE8_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} mode={:?} startup_failed={}",
            tick, dispatches, mode, startup_failed
        );
    }
}

#[cfg(feature = "jvm-callback")]
#[derive(bevy_ecs::prelude::Resource)]
struct RuntimeDeoptimizationSupervisor {
    restart_requested: Arc<AtomicBool>,
    restart_requires_saved_world: Arc<AtomicBool>,
    restart_world_directory: Arc<Mutex<Option<PathBuf>>>,
    embedded_jvm_destroyed: Arc<AtomicBool>,
    transition_started_at_tick: Option<u64>,
    stop_requested_at_tick: Option<u64>,
}

#[cfg(feature = "jvm-callback")]
impl RuntimeDeoptimizationSupervisor {
    fn new(
        restart_requested: Arc<AtomicBool>,
        restart_requires_saved_world: Arc<AtomicBool>,
        restart_world_directory: Arc<Mutex<Option<PathBuf>>>,
        embedded_jvm_destroyed: Arc<AtomicBool>,
    ) -> Self {
        Self {
            restart_requested,
            restart_requires_saved_world,
            restart_world_directory,
            embedded_jvm_destroyed,
            transition_started_at_tick: None,
            stop_requested_at_tick: None,
        }
    }
}

#[cfg(feature = "jvm-callback")]
fn supervise_runtime_deoptimization(
    mut runtime: bevy_ecs::prelude::ResMut<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>,
    clock: bevy_ecs::prelude::Res<FixedTickClock>,
    mut dispatcher: bevy_ecs::prelude::ResMut<GuardedEventDispatcher>,
    mut supervisor: bevy_ecs::prelude::ResMut<RuntimeDeoptimizationSupervisor>,
    harness: bevy_ecs::prelude::Res<Phase4SmokeHarness>,
    mut app_exit: bevy_ecs::prelude::EventWriter<AppExit>,
) {
    if let Some(world_directory) = runtime.phase4_server_world_directory() {
        let mut cached_directory = supervisor
            .restart_world_directory
            .lock()
            .unwrap_or_else(|_| {
                phase4_smoke_failure("saved world-directory cache is poisoned".into())
            });
        if cached_directory
            .as_ref()
            .is_some_and(|previous| previous != &world_directory)
        {
            phase4_smoke_failure("active Minecraft world directory changed before fallback".into());
        }
        if cached_directory.is_none() {
            println!(
                "RS_FABRIC_PHASE8_SAVED_WORLD_PATH_CAPTURED path={}",
                world_directory.display()
            );
            *cached_directory = Some(world_directory);
        }
    }
    let Some(requirement) = runtime.phase8_runtime_requirement() else {
        return;
    };
    dispatcher.quiesce();
    let transition_started_at = *supervisor
        .transition_started_at_tick
        .get_or_insert(clock.tick());
    if harness
        .protocol_gate
        .as_ref()
        .is_some_and(|gate| !gate.is_file())
    {
        return;
    }

    if runtime.phase4_server_stopped() {
        runtime
            .await_fabric_server_exit(30_000)
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        if let Some(failure) = runtime.phase4_world_save_failure() {
            println!("RS_FABRIC_PHASE8_WORLD_SAVE_FAILURE_ABORT restart=false");
            phase4_smoke_failure(format!(
                "Minecraft reported a world-save or storage-flush failure; refusing FULL_JAVA restart: {failure}"
            ));
        }
        println!("RS_FABRIC_PHASE8_SERVER_SAVE_AND_EXIT_CONFIRMED");
        runtime
            .destroy_embedded_jvm()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        supervisor
            .embedded_jvm_destroyed
            .store(true, Ordering::Release);
        supervisor
            .restart_requires_saved_world
            .store(true, Ordering::Release);
        supervisor.restart_requested.store(true, Ordering::Release);
        app_exit.send(AppExit::Success);
        return;
    }

    if supervisor.stop_requested_at_tick.is_some() {
        if let Some(failure) = runtime.phase4_failure() {
            phase4_smoke_failure(format!(
                "embedded Fabric server stop callback failed before SERVER_STOPPED: {failure}"
            ));
        }
    }

    if runtime.phase4_server_started() {
        if supervisor.stop_requested_at_tick.is_none() {
            eprintln!(
                "RS_FABRIC_PHASE8_SUPERVISOR_QUIESCING kind={} subject={:?}",
                requirement.kind.as_str(),
                requirement.subject
            );
            runtime
                .request_fabric_server_stop()
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            supervisor.stop_requested_at_tick = Some(clock.tick());
            return;
        }
        if supervisor
            .stop_requested_at_tick
            .is_some_and(|tick| clock.tick().saturating_sub(tick) > 1200)
        {
            phase4_smoke_failure(
                "runtime deoptimization could not reach saved SERVER_STOPPED state within 60 seconds"
                    .into(),
            );
        }
        return;
    }

    if let Some(failure) = runtime.phase4_failure() {
        if runtime.phase4_world_session_opening() {
            runtime
                .await_failed_fabric_startup_after_world_session(30_000)
                .unwrap_or_else(|error| phase4_smoke_failure(error));
            println!("RS_FABRIC_PHASE8_SESSION_OPENED_NO_UNSAVED_FALLBACK");
            phase4_smoke_failure(format!(
                "Fabric startup failed after LevelStorage opened the world session; refusing unsaved FULL_JAVA fallback: {failure}"
            ));
        }
        if runtime.phase4_server_run_loop_entered() {
            phase4_smoke_failure(format!(
                "Fabric startup failed after entering Minecraft world loading; refusing unsaved FULL_JAVA fallback: {failure}"
            ));
        }
        runtime
            .await_failed_fabric_startup_before_world_open(30_000)
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        println!(
            "PHASE8_RUNTIME_DEOPTIMIZATION_OK kind={} subject={:?} dispatch=quiesced server_saved=false startup_failed_before_world_open=true",
            requirement.kind.as_str(),
            requirement.subject
        );
        runtime
            .destroy_embedded_jvm()
            .unwrap_or_else(|error| phase4_smoke_failure(error));
        supervisor
            .embedded_jvm_destroyed
            .store(true, Ordering::Release);
        supervisor
            .restart_requires_saved_world
            .store(false, Ordering::Release);
        supervisor.restart_requested.store(true, Ordering::Release);
        app_exit.send(AppExit::Success);
        return;
    }

    let startup_timeout_ticks = harness.mode.startup_timeout_ticks();
    if clock.tick().saturating_sub(transition_started_at) > startup_timeout_ticks {
        phase4_smoke_failure(
            format!(
                "runtime deoptimization did not reach SERVER_STARTED or a pre-world startup failure within {} seconds",
                startup_timeout_ticks / 20
            ),
        );
    }
}

#[cfg(feature = "jvm-callback")]
fn update_guarded_event_dispatch(
    runtime: Option<bevy_ecs::prelude::Res<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>>,
    clock: bevy_ecs::prelude::Res<FixedTickClock>,
    mut dispatcher: bevy_ecs::prelude::ResMut<GuardedEventDispatcher>,
) {
    let current_tick = clock.tick();
    let last_tick = dispatcher.last_runtime_tick();
    if current_tick <= last_tick {
        return;
    }

    if runtime
        .as_ref()
        .is_some_and(|runtime| runtime.phase8_runtime_requirement().is_some())
    {
        dispatcher.quiesce();
        dispatcher.advance_to(current_tick);
        return;
    }

    let listener_interest = runtime
        .as_ref()
        .map(|runtime| runtime.phase4_listener_interest())
        .unwrap_or(0);
    let dispatch_enabled = runtime
        .as_ref()
        .is_some_and(|runtime| runtime.is_fabric_server() && runtime.phase4_dispatch_enabled());

    for runtime_tick in (last_tick + 1)..=current_tick {
        if dispatch_enabled {
            let runtime = runtime
                .as_ref()
                .expect("enabled dispatch has an embedded runtime");
            let sequence = runtime.phase4_event_dispatches() + 1;
            let dispatched = dispatch_with_guard_recheck(
                || runtime.dispatch_phase4_fabric_tick(sequence),
                || runtime.phase8_runtime_requirement().is_some(),
            )
            .unwrap_or_else(|error| phase4_smoke_failure(error));
            if dispatched.is_none() {
                dispatcher.quiesce();
                dispatcher.advance_to(runtime_tick);
                return;
            }
            if runtime.phase8_runtime_requirement().is_some() {
                dispatcher.quiesce();
                dispatcher.advance_to(runtime_tick);
                return;
            }
            dispatcher.advance_to(runtime_tick);
            dispatcher.observe_interest(listener_interest);
        } else {
            dispatcher.advance_to(runtime_tick);
        }
    }
}

#[cfg(feature = "jvm-callback")]
fn dispatch_with_guard_recheck(
    dispatch: impl FnOnce() -> Result<u64, String>,
    requirement_invalidated: impl FnOnce() -> bool,
) -> Result<Option<u64>, String> {
    match dispatch() {
        Ok(sequence) => Ok(Some(sequence)),
        Err(_error) if requirement_invalidated() => Ok(None),
        Err(error) => Err(error),
    }
}

#[cfg(feature = "jvm-callback")]
fn drive_phase4_harness(
    runtime: bevy_ecs::prelude::Res<rs_fabric_runtime::java_bridge::JavaCallbackRuntime>,
    clock: bevy_ecs::prelude::Res<FixedTickClock>,
    dispatcher: bevy_ecs::prelude::Res<GuardedEventDispatcher>,
    mut harness: bevy_ecs::prelude::ResMut<Phase4SmokeHarness>,
) {
    if harness.complete {
        return;
    }
    let requirement = runtime.phase8_runtime_requirement();
    if let Some(failure) = runtime.phase4_failure() {
        if requirement.is_none() {
            phase4_smoke_failure(format!("Rust Fabric event callback failed: {failure}"));
        }
    }
    if let Some(requirement) = requirement {
        if !harness.mode.is_phase8() {
            phase4_smoke_failure(format!(
                "unexpected runtime requirement during {} smoke: kind={} subject={:?}",
                harness.mode.as_str(),
                requirement.kind.as_str(),
                requirement.subject
            ));
        }
        if !harness.phase8_requirement_seen {
            println!(
                "RS_FABRIC_PHASE8_ASSUMPTION_INVALIDATED kind={} subject={:?}",
                requirement.kind.as_str(),
                requirement.subject
            );
            harness.phase8_requirement_seen = true;
        }
    }
    let started = runtime.phase4_server_started();
    let stopped = runtime.phase4_server_stopped();

    if started && !stopped && harness.mode.is_phase8() && harness.phase8_requirement_seen {
        if matches!(
            harness.mode,
            Phase4SmokeMode::Phase8Thread
                | Phase4SmokeMode::Phase8MixinThread
                | Phase4SmokeMode::Phase8MixinProvenance
                | Phase4SmokeMode::Phase8DispatchRace
        ) {
            harness.publish_phase8_protocol_ready(
                clock.tick(),
                runtime.phase4_event_dispatches(),
                dispatcher.mode(),
                false,
            );
            if harness.wait_for_protocol_gate(clock.tick()) {
                return;
            }
        }
        return;
    }

    if !started
        && matches!(
            harness.mode,
            Phase4SmokeMode::Phase8ThreadStartupFailure
                | Phase4SmokeMode::Phase8SessionStartupFailure
        )
        && harness.phase8_requirement_seen
        && runtime.phase4_failure().is_some()
    {
        harness.publish_phase8_protocol_ready(
            clock.tick(),
            runtime.phase4_event_dispatches(),
            dispatcher.mode(),
            true,
        );
        harness.wait_for_protocol_gate(clock.tick());
        return;
    }

    if started {
        let started_at_tick = *harness.started_at_tick.get_or_insert(clock.tick());
        if harness.mode == Phase4SmokeMode::Noop && !harness.stop_requested {
            if runtime.phase4_listener_interest() != 0 || runtime.phase4_event_dispatches() != 0 {
                phase4_smoke_failure("no-op Mod activated a Rust Fabric tick callback".into());
            }
            if clock.tick().saturating_sub(started_at_tick) >= 60 {
                if dispatcher.mode() != DispatchMode::Native
                    || dispatcher.generation() != 0
                    || dispatcher.native_ticks() == 0
                {
                    phase4_smoke_failure(format!(
                        "no-op Mod left the Rust fast path: mode={:?}, generation={}, native_ticks={}",
                        dispatcher.mode(),
                        dispatcher.generation(),
                        dispatcher.native_ticks()
                    ));
                }
                if harness.protocol_gate.is_some() && harness.protocol_ready_at_tick.is_none() {
                    harness.protocol_ready_at_tick = Some(clock.tick());
                    println!(
                        "RS_FABRIC_PHASE4_NOOP_PROTOCOL_READY runtime_tick={} native_ticks={}",
                        clock.tick(),
                        dispatcher.native_ticks()
                    );
                }
                if harness.wait_for_protocol_gate(clock.tick()) {
                    return;
                }
                if harness.mode.is_phase8() {
                    return;
                }
                runtime
                    .request_fabric_server_stop()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                harness.stop_requested = true;
                harness.stop_requested_at_tick = Some(clock.tick());
                println!("RS_FABRIC_PHASE4_NOOP_STOP_REQUESTED event_jni_entries=0");
            }
        } else if harness.mode.uses_tick_dispatch() && !harness.stop_requested {
            let dispatches = runtime.phase4_event_dispatches();
            if dispatches >= PHASE4_TICK_DISPATCH_READY_COUNT {
                if dispatcher.mode() != DispatchMode::Hybrid
                    || dispatcher.generation() != 1
                    || runtime.phase4_server_class().as_deref()
                        != Some("net.minecraft.server.dedicated.MinecraftDedicatedServer")
                    || runtime.phase4_server_identity().is_none()
                {
                    phase4_smoke_failure(format!(
                        "Rust-originated Fabric dispatch did not activate the guarded path: dispatches={dispatches}, mode={:?}, generation={}, class={:?}, identity={:?}",
                        dispatcher.mode(),
                        dispatcher.generation(),
                        runtime.phase4_server_class(),
                        runtime.phase4_server_identity()
                    ));
                }
                let phase5_status = if harness.mode == Phase4SmokeMode::Phase5 {
                    let status = runtime
                        .phase5_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    if status != (1, 1) {
                        phase4_smoke_failure(format!(
                            "Phase 5 requires exactly one declared type and one live Java instance observation, got {status:?}"
                        ));
                    }
                    Some(status)
                } else {
                    None
                };
                let phase6_status = if harness.mode == Phase4SmokeMode::Phase6 {
                    let ownership = runtime
                        .phase5_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    let status = runtime
                        .phase6_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    if ownership != (1, 2)
                        || status.materializations != 2
                        || status.duplicate_requests != 1
                        || status.releases != 1
                        || status.stale_resolutions != 1
                        || status.slot_reuses != 1
                        || status.active_handles != 1
                        || status.objects_without_handles != 1
                        || status.closed
                    {
                        phase4_smoke_failure(format!(
                            "Phase 6 Java handle proof did not reach the expected live state: ownership={ownership:?}, handles={status:?}"
                        ));
                    }
                    Some(status)
                } else {
                    None
                };
                let phase7_status = if harness.mode == Phase4SmokeMode::Phase7 {
                    let ownership = runtime
                        .phase5_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    let handles = runtime
                        .phase6_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    let contamination = runtime
                        .phase7_probe_status()
                        .unwrap_or_else(|error| phase4_smoke_failure(error));
                    if ownership != (1, 3)
                        || handles.materializations != 3
                        || handles.duplicate_requests != 0
                        || handles.releases != 3
                        || handles.stale_resolutions != 2
                        || handles.slot_reuses != 1
                        || handles.active_handles != 0
                        || handles.objects_without_handles != 3
                        || handles.closed
                        || contamination.checkpoints != 6
                        || contamination.active_objects != 0
                        || contamination.active_chunks != 0
                    {
                        phase4_smoke_failure(format!(
                            "Phase 7 contamination proof did not reach its clean terminal state: ownership={ownership:?}, handles={handles:?}, contamination={contamination:?}"
                        ));
                    }
                    Some((handles, contamination))
                } else {
                    None
                };
                if harness.protocol_gate.is_some() && harness.protocol_ready_at_tick.is_none() {
                    harness.protocol_ready_at_tick = Some(clock.tick());
                    if let Some((registrations, observations)) = phase5_status {
                        println!(
                            "RS_FABRIC_PHASE5_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} registered_types={} observed_live_instances={}",
                            clock.tick(), dispatches, registrations, observations
                        );
                    } else if let Some(status) = phase6_status {
                        println!(
                            "RS_FABRIC_PHASE6_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} materializations={} duplicate_requests={} releases={} stale_resolutions={} slot_reuses={} active_handles={}",
                            clock.tick(),
                            dispatches,
                            status.materializations,
                            status.duplicate_requests,
                            status.releases,
                            status.stale_resolutions,
                            status.slot_reuses,
                            status.active_handles
                        );
                    } else if let Some((handles, contamination)) = phase7_status {
                        println!(
                            "RS_FABRIC_PHASE7_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} checkpoints={} active_objects={} active_chunks={} materializations={} releases={} stale_resolutions={} slot_reuses={}",
                            clock.tick(),
                            dispatches,
                            contamination.checkpoints,
                            contamination.active_objects,
                            contamination.active_chunks,
                            handles.materializations,
                            handles.releases,
                            handles.stale_resolutions,
                            handles.slot_reuses
                        );
                    } else if harness.mode.is_phase8() {
                        println!(
                            "RS_FABRIC_PHASE8_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} mode={:?}",
                            clock.tick(), dispatches, dispatcher.mode()
                        );
                    } else {
                        println!(
                            "RS_FABRIC_PHASE4_TICK_PROTOCOL_READY runtime_tick={} rust_event_dispatches={} hybrid_ticks={}",
                            clock.tick(), dispatches, dispatcher.hybrid_ticks()
                        );
                    }
                }
                if harness.wait_for_protocol_gate(clock.tick()) {
                    return;
                }
                runtime
                    .request_fabric_server_stop()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                harness.stop_requested = true;
                harness.stop_requested_at_tick = Some(clock.tick());
                println!("RS_FABRIC_PHASE4_TICK_STOP_REQUESTED rust_event_dispatches={dispatches}");
            }
        }
    } else if harness.started_at_tick.is_none()
        && clock.tick() > harness.mode.startup_timeout_ticks()
    {
        phase4_smoke_failure(format!(
            "embedded Fabric server did not reach SERVER_STARTED within {} Rust ticks ({} seconds)",
            harness.mode.startup_timeout_ticks(),
            harness.mode.startup_timeout_ticks() / 20
        ));
    }

    if !stopped {
        if let Some(stop_tick) = harness.stop_requested_at_tick {
            if clock.tick().saturating_sub(stop_tick) > 600 {
                phase4_smoke_failure(
                    "embedded Fabric server did not reach SERVER_STOPPED within 600 Rust ticks"
                        .into(),
                );
            }
        }
        return;
    }
    match harness.mode {
        Phase4SmokeMode::Noop => {
            if !harness.stop_requested
                || runtime.phase4_listener_interest() != 0
                || runtime.phase4_event_dispatches() != 0
            {
                phase4_smoke_failure(format!(
                    "no-op Fabric server stopped unexpectedly: stop_requested={}, interest={}, event_jni_entries={}",
                    harness.stop_requested,
                    runtime.phase4_listener_interest(),
                    runtime.phase4_event_dispatches()
                ));
            }
            if dispatcher.mode() != DispatchMode::Native || dispatcher.generation() != 0 {
                phase4_smoke_failure("no-op Mod changed the Rust dispatcher mode".into());
            }
            println!(
                "PHASE4_NOOP_GUARD_OK mode=native generation={} rust_event_dispatches=0 rust_to_java_event_calls=0 native_ticks={}",
                dispatcher.generation(),
                dispatcher.native_ticks()
            );
        }
        Phase4SmokeMode::Phase8Class
        | Phase4SmokeMode::Phase8Hidden
        | Phase4SmokeMode::Phase8Retransform
        | Phase4SmokeMode::Phase8Thread
        | Phase4SmokeMode::Phase8MixinThread
        | Phase4SmokeMode::Phase8MixinProvenance
        | Phase4SmokeMode::Phase8ThreadStartupFailure
        | Phase4SmokeMode::Phase8SessionStartupFailure
        | Phase4SmokeMode::Phase8SaveFailure
        | Phase4SmokeMode::Phase8DispatchRace
        | Phase4SmokeMode::Phase8WorldDrift => {
            let requirement = runtime.phase8_runtime_requirement().unwrap_or_else(|| {
                phase4_smoke_failure(
                    "Phase 8 server stopped without an invalidated assumption".into(),
                )
            });
            if !harness.phase8_requirement_seen
                || dispatcher.mode() != DispatchMode::Quiescing
                || !runtime.phase4_server_stopped()
                || harness.protocol_gate.is_none()
            {
                phase4_smoke_failure(format!(
                    "Phase 8 did not quiesce and save before fallback: requirement={requirement:?}, mode={:?}, stopped={}, observed={}, protocol_gate={:?}",
                    dispatcher.mode(),
                    runtime.phase4_server_stopped(),
                    harness.phase8_requirement_seen,
                    harness.protocol_gate
                ));
            }
            println!(
                "PHASE8_RUNTIME_DEOPTIMIZATION_OK kind={} subject={:?} dispatch=quiesced server_saved=true",
                requirement.kind.as_str(),
                requirement.subject
            );
        }
        Phase4SmokeMode::Tick
        | Phase4SmokeMode::Phase5
        | Phase4SmokeMode::Phase6
        | Phase4SmokeMode::Phase7 => {
            let dispatches = runtime.phase4_event_dispatches();
            if !harness.stop_requested
                || dispatches < PHASE4_TICK_DISPATCH_READY_COUNT
                || dispatcher.mode() != DispatchMode::Hybrid
                || dispatcher.generation() != 1
                || dispatcher.hybrid_ticks() < dispatches.saturating_sub(1)
                || runtime.phase4_server_class().as_deref()
                    != Some("net.minecraft.server.dedicated.MinecraftDedicatedServer")
                || runtime.phase4_server_identity().is_none()
            {
                phase4_smoke_failure(format!(
                    "Rust-originated Fabric dispatch did not activate the guarded path: dispatches={dispatches}, mode={:?}, generation={}, hybrid_ticks={}, class={:?}, identity={:?}",
                    dispatcher.mode(),
                    dispatcher.generation(),
                    dispatcher.hybrid_ticks(),
                    runtime.phase4_server_class(),
                    runtime.phase4_server_identity()
                ));
            }
            if harness.mode == Phase4SmokeMode::Phase5 {
                let (registrations, observations) = runtime
                    .phase5_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                if registrations != 1 || observations != 1 {
                    phase4_smoke_failure(format!(
                        "Phase 5 ownership proof ended with registered_types={registrations}, observed_live_instances={observations}"
                    ));
                }
                println!(
                    "PHASE5_JAVA_OWNERSHIP_OK mode=hybrid generation={} registered_types={} observed_live_instances={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    registrations,
                    observations,
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            } else if harness.mode == Phase4SmokeMode::Phase6 {
                let ownership = runtime
                    .phase5_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                let status = runtime
                    .phase6_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                if ownership != (1, 2)
                    || status.materializations != 2
                    || status.duplicate_requests != 1
                    || status.releases != 1
                    || status.stale_resolutions != 1
                    || status.slot_reuses != 1
                    || status.active_handles != 0
                    || status.objects_without_handles != 2
                    || status.handles_released_on_server_stop != 1
                    || !status.closed
                {
                    phase4_smoke_failure(format!(
                        "Phase 6 server shutdown did not release every Java object reference: ownership={ownership:?}, handles={status:?}"
                    ));
                }
                println!(
                    "PHASE6_STABLE_HANDLE_OK mode=hybrid generation={} materializations={} duplicate_requests={} releases={} stale_resolutions={} slot_reuses={} active_handles={} server_stop_released={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    status.materializations,
                    status.duplicate_requests,
                    status.releases,
                    status.stale_resolutions,
                    status.slot_reuses,
                    status.active_handles,
                    status.handles_released_on_server_stop,
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            } else if harness.mode == Phase4SmokeMode::Phase7 {
                let ownership = runtime
                    .phase5_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                let handles = runtime
                    .phase6_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                let contamination = runtime
                    .phase7_probe_status()
                    .unwrap_or_else(|error| phase4_smoke_failure(error));
                if ownership != (1, 3)
                    || handles.materializations != 3
                    || handles.duplicate_requests != 0
                    || handles.releases != 3
                    || handles.stale_resolutions != 2
                    || handles.slot_reuses != 1
                    || handles.active_handles != 0
                    || handles.objects_without_handles != 3
                    || handles.handles_released_on_server_stop != 0
                    || !handles.closed
                    || contamination.checkpoints != 6
                    || contamination.active_objects != 0
                    || contamination.active_chunks != 0
                {
                    phase4_smoke_failure(format!(
                        "Phase 7 cleanup did not preserve the validated empty contamination state: ownership={ownership:?}, handles={handles:?}, contamination={contamination:?}"
                    ));
                }
                println!(
                    "PHASE7_CONTAMINATION_OK mode=hybrid generation={} checkpoints={} materializations={} releases={} stale_resolutions={} slot_reuses={} active_objects={} active_chunks={} registered_types={} observed_live_instances={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    contamination.checkpoints,
                    handles.materializations,
                    handles.releases,
                    handles.stale_resolutions,
                    handles.slot_reuses,
                    contamination.active_objects,
                    contamination.active_chunks,
                    ownership.0,
                    ownership.1,
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            } else {
                println!(
                    "PHASE4_TICK_CALLBACK_OK mode=hybrid generation={} rust_event_dispatches={} rust_to_java_event_calls={} runtime_class=net.minecraft.server.dedicated.MinecraftDedicatedServer base_class=net.minecraft.server.MinecraftServer identity={} hybrid_ticks={} native_ticks={}",
                    dispatcher.generation(),
                    dispatches,
                    dispatches,
                    runtime.phase4_server_identity().unwrap_or_default(),
                    dispatcher.hybrid_ticks(),
                    dispatcher.native_ticks()
                );
            }
        }
    }
    harness.complete = true;
}

#[cfg(feature = "jvm-callback")]
fn phase4_smoke_failure(message: String) -> ! {
    eprintln!("PHASE4_SMOKE_FAILED {message}");
    std::process::exit(1)
}

fn network_settings() -> NetworkSettings {
    let bind = env::var("RS_FABRIC_BIND").ok();
    let offline_auth = env::var("RS_FABRIC_OFFLINE_AUTH").is_ok_and(|value| value == "1");
    make_network_settings(bind.as_deref(), offline_auth)
        .unwrap_or_else(|error| panic!("invalid network configuration: {error}"))
}

fn make_network_settings(
    bind: Option<&str>,
    offline_auth: bool,
) -> Result<NetworkSettings, String> {
    let mut settings = NetworkSettings::default();

    let address = match bind {
        Some(address) => SocketAddr::from_str(address)
            .map_err(|error| format!("invalid RS_FABRIC_BIND {address:?}: {error}"))?,
        None if offline_auth => SocketAddr::from(([127, 0, 0, 1], settings.address.port())),
        None => settings.address,
    };

    if offline_auth && !address.ip().is_loopback() {
        return Err(format!(
            "RS_FABRIC_OFFLINE_AUTH=1 requires a loopback RS_FABRIC_BIND address, got {address}"
        ));
    }
    if offline_auth {
        settings.connection_mode = ConnectionMode::Offline;
    }
    settings.address = address;

    Ok(settings)
}

#[cfg(test)]
mod tests {
    use std::net::SocketAddr;

    use valence::network::{ConnectionMode, NetworkSettings};

    use super::make_network_settings;
    #[cfg(feature = "jvm-callback")]
    use super::{dispatch_with_guard_recheck, Phase4SmokeMode};

    #[test]
    fn online_auth_preserves_valence_default_bind() {
        let settings = make_network_settings(None, false).unwrap();
        assert_eq!(settings.address, NetworkSettings::default().address);
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn embedded_server_smokes_allow_the_bounded_full_fabric_startup() {
        assert_eq!(Phase4SmokeMode::Noop.startup_timeout_ticks(), 6000);
        assert_eq!(Phase4SmokeMode::Tick.startup_timeout_ticks(), 6000);
        assert_eq!(Phase4SmokeMode::Phase8Class.startup_timeout_ticks(), 6000);
        assert_eq!(
            Phase4SmokeMode::Phase8ThreadStartupFailure.startup_timeout_ticks(),
            6000
        );
    }

    #[test]
    fn offline_auth_defaults_to_loopback() {
        let settings = make_network_settings(None, true).unwrap();
        assert!(settings.address.ip().is_loopback());
        assert!(matches!(settings.connection_mode, ConnectionMode::Offline));
    }

    #[test]
    fn offline_auth_rejects_external_bind_addresses() {
        let error = make_network_settings(Some("0.0.0.0:25565"), true)
            .err()
            .expect("offline auth must reject non-loopback addresses");
        assert!(error.contains("requires a loopback"));
    }

    #[test]
    fn offline_auth_accepts_explicit_loopback_bind() {
        let settings = make_network_settings(Some("127.0.0.1:25566"), true).unwrap();
        assert_eq!(
            settings.address,
            "127.0.0.1:25566".parse::<SocketAddr>().unwrap()
        );
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn invalidation_between_dispatch_precheck_and_jni_entry_quiesces_instead_of_exiting() {
        use std::sync::atomic::{AtomicBool, Ordering};

        let invalidated = AtomicBool::new(false);
        assert!(!invalidated.load(Ordering::Acquire));

        let outcome = dispatch_with_guard_recheck(
            || {
                invalidated.store(true, Ordering::Release);
                Err("embedded Fabric runtime guard is closed".into())
            },
            || invalidated.load(Ordering::Acquire),
        )
        .expect("a concurrent runtime invalidation is a normal deoptimization transition");

        assert_eq!(outcome, None);
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn unrelated_fabric_dispatch_errors_still_fail() {
        let error =
            dispatch_with_guard_recheck(|| Err("listener registration was lost".into()), || false)
                .expect_err("unrelated dispatch failures remain fatal");
        assert_eq!(error, "listener registration was lost");
    }
}

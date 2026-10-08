use std::{env, net::SocketAddr, str::FromStr};

use rs_fabric_runtime::{
    pumpkin_adapter::{initialize_clients, stream_visible_chunks, PumpkinChunkWorker},
    tick::{advance_runtime_tick, FixedTickClock, RuntimeTick},
};
use valence::{
    network::{ConnectionMode, NetworkSettings},
    prelude::{App, DefaultPlugins, IntoSystemConfigs, Update},
};

fn main() {
    let network = network_settings();
    App::new()
        .insert_resource(network)
        .insert_resource(PumpkinChunkWorker::default())
        .insert_resource(FixedTickClock::default())
        .add_plugins(DefaultPlugins)
        .add_event::<RuntimeTick>()
        .add_systems(
            Update,
            (
                initialize_clients,
                stream_visible_chunks.after(initialize_clients),
                advance_runtime_tick,
            ),
        )
        .run();
}

fn network_settings() -> NetworkSettings {
    let mut settings = NetworkSettings::default();
    if let Ok(address) = env::var("RS_FABRIC_BIND") {
        settings.address = SocketAddr::from_str(&address)
            .unwrap_or_else(|error| panic!("invalid RS_FABRIC_BIND {address:?}: {error}"));
    }
    if env::var("RS_FABRIC_OFFLINE_AUTH").is_ok_and(|value| value == "1") {
        settings.connection_mode = ConnectionMode::Offline;
    }
    settings
}

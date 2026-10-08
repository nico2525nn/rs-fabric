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

    #[test]
    fn online_auth_preserves_valence_default_bind() {
        let settings = make_network_settings(None, false).unwrap();
        assert_eq!(settings.address, NetworkSettings::default().address);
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
}

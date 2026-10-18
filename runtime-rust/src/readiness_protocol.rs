use std::collections::BTreeSet;

use serde::{Deserialize, Serialize};

const AUTHENTICATED_V2_REQUIRED_CAPABILITIES: [ReadinessCapability; 4] = [
    ReadinessCapability::SessionPath,
    ReadinessCapability::EffectiveProperties,
    ReadinessCapability::AuthenticatedBind,
    ReadinessCapability::ServerSetup,
];
const READINESS_PROTOCOL_FIXTURE: &str =
    include_str!("../../protocol/full-java-readiness.properties");
pub const AUTHENTICATED_V2_MAGIC: [u8; 5] = [b'R', b'S', b'F', b'R', 2];
pub const AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES: usize = 128;
pub const AUTHENTICATED_V2_BIND_PAYLOAD_BYTES: usize = 27;

pub fn encode_authenticated_v2_properties_payload(
    loaded_properties_digest: [u8; 32],
    raw_server_properties_digest: [u8; 32],
) -> [u8; AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES] {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut payload = [0; AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES];
    for (index, byte) in loaded_properties_digest
        .into_iter()
        .chain(raw_server_properties_digest)
        .enumerate()
    {
        payload[index * 2] = HEX[usize::from(byte >> 4)];
        payload[index * 2 + 1] = HEX[usize::from(byte & 0x0f)];
    }
    payload
}

pub fn encode_authenticated_v2_bind_payload(
    family: u8,
    port: u16,
    address: [u8; 16],
    socket_inode: u64,
) -> Result<[u8; AUTHENTICATED_V2_BIND_PAYLOAD_BYTES], String> {
    if !matches!(family, 4 | 6) {
        return Err(format!(
            "unsupported authenticated bind address family: {family}"
        ));
    }
    if family == 4 && address[4..].iter().any(|byte| *byte != 0) {
        return Err("IPv4 bind addresses must have twelve zero padding bytes".into());
    }

    let mut payload = [0; AUTHENTICATED_V2_BIND_PAYLOAD_BYTES];
    payload[0] = family;
    payload[1..3].copy_from_slice(&port.to_be_bytes());
    payload[3..19].copy_from_slice(&address);
    payload[19..27].copy_from_slice(&socket_inode.to_be_bytes());
    Ok(payload)
}

fn registered_capabilities() -> Result<Vec<ReadinessCapability>, String> {
    let fixture = crate::java_properties::parse_properties(READINESS_PROTOCOL_FIXTURE.as_bytes())?;
    let value = fixture.get("authenticated.providers")?.ok_or_else(|| {
        "readiness provider registry is missing authenticated.providers".to_owned()
    })?;
    parse_registered_capabilities(&value)
}

fn parse_registered_capabilities(value: &str) -> Result<Vec<ReadinessCapability>, String> {
    if value.is_empty() {
        return Ok(Vec::new());
    }
    let mut capabilities = Vec::new();
    for registration in value.split(',') {
        if registration.matches('=').count() != 1 {
            return Err(format!(
                "readiness provider registration must be capability=class: {registration}"
            ));
        }
        let (name, provider_class) = registration.split_once('=').ok_or_else(|| {
            format!("readiness provider registration must be capability=class: {registration}")
        })?;
        if !valid_java_class_name(provider_class) {
            return Err(format!(
                "invalid registered readiness provider class: {provider_class:?}"
            ));
        }
        let capability = match name {
            "session-path" => ReadinessCapability::SessionPath,
            "effective-properties" => ReadinessCapability::EffectiveProperties,
            "authenticated-bind" => ReadinessCapability::AuthenticatedBind,
            "server-setup" => ReadinessCapability::ServerSetup,
            _ => return Err(format!("unknown registered readiness capability: {name}")),
        };
        if capabilities.contains(&capability) {
            return Err(format!("duplicate registered readiness capability: {name}"));
        }
        capabilities.push(capability);
    }
    Ok(capabilities)
}

fn valid_java_class_name(value: &str) -> bool {
    !value.is_empty()
        && value.split('.').all(|part| {
            let mut characters = part.chars();
            matches!(characters.next(), Some('A'..='Z' | 'a'..='z' | '_' | '$'))
                && characters.all(
                    |character| matches!(character, 'A'..='Z' | 'a'..='z' | '0'..='9' | '_' | '$'),
                )
        })
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ReadinessRecord {
    SessionHook,
    SessionPath,
    EffectiveProperties,
    AuthenticatedBind,
    ServerSetup,
    StartupStopRequested,
}

impl ReadinessRecord {
    pub const fn wire_byte(self) -> u8 {
        match self {
            Self::SessionHook => b'H',
            Self::SessionPath => b'R',
            Self::EffectiveProperties => b'C',
            Self::AuthenticatedBind => b'B',
            Self::ServerSetup => b'D',
            Self::StartupStopRequested => b'S',
        }
    }
}

pub const AUTHENTICATED_V2_RECORD_ORDER: [ReadinessRecord; 5] = [
    ReadinessRecord::SessionHook,
    ReadinessRecord::SessionPath,
    ReadinessRecord::EffectiveProperties,
    ReadinessRecord::AuthenticatedBind,
    ReadinessRecord::ServerSetup,
];

#[derive(Clone, Copy, Debug, Default, Deserialize, Eq, PartialEq, Serialize)]
pub enum ReadinessProtocolVersion {
    #[default]
    #[serde(rename = "legacy-v1")]
    LegacyV1,
    #[serde(rename = "authenticated-v2")]
    AuthenticatedV2,
}

#[derive(Clone, Copy, Debug, Deserialize, Eq, Ord, PartialEq, PartialOrd, Serialize)]
pub enum ReadinessCapability {
    #[serde(rename = "session-path")]
    SessionPath,
    #[serde(rename = "effective-properties")]
    EffectiveProperties,
    #[serde(rename = "authenticated-bind")]
    AuthenticatedBind,
    #[serde(rename = "server-setup")]
    ServerSetup,
}

impl ReadinessCapability {
    fn config_value(self) -> &'static str {
        match self {
            Self::SessionPath => "session-path",
            Self::EffectiveProperties => "effective-properties",
            Self::AuthenticatedBind => "authenticated-bind",
            Self::ServerSetup => "server-setup",
        }
    }
}

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct ReadinessProtocolManifest {
    #[serde(default)]
    pub version: ReadinessProtocolVersion,
    #[serde(default)]
    pub capabilities: Vec<ReadinessCapability>,
}

impl Default for ReadinessProtocolManifest {
    fn default() -> Self {
        Self {
            version: ReadinessProtocolVersion::LegacyV1,
            capabilities: Vec::new(),
        }
    }
}

impl ReadinessProtocolManifest {
    pub fn validate_for_current_build(&self) -> Result<(), String> {
        let registered = registered_capabilities()?;
        self.validate(&registered)
    }

    pub fn validate(&self, available: &[ReadinessCapability]) -> Result<(), String> {
        let declared = self.capabilities.iter().copied().collect::<BTreeSet<_>>();
        if declared.len() != self.capabilities.len() {
            return Err("readiness protocol manifest contains duplicate capabilities".into());
        }

        match self.version {
            ReadinessProtocolVersion::LegacyV1 => {
                if !self.capabilities.is_empty() {
                    return Err("legacy-v1 must not declare authenticated capabilities".into());
                }
            }
            ReadinessProtocolVersion::AuthenticatedV2 => {
                let required = AUTHENTICATED_V2_REQUIRED_CAPABILITIES
                    .iter()
                    .copied()
                    .collect::<BTreeSet<_>>();
                let missing = required.difference(&declared).copied().collect::<Vec<_>>();
                if !missing.is_empty() {
                    return Err(format!(
                        "authenticated-v2 readiness manifest is missing capabilities: {}",
                        missing
                            .iter()
                            .map(|capability| capability.config_value())
                            .collect::<Vec<_>>()
                            .join(", ")
                    ));
                }

                let available = available.iter().copied().collect::<BTreeSet<_>>();
                let unavailable = declared.difference(&available).copied().collect::<Vec<_>>();
                if !unavailable.is_empty() {
                    return Err(format!(
                        "authenticated-v2 readiness capabilities are unavailable in this build: {}",
                        unavailable
                            .iter()
                            .map(|capability| capability.config_value())
                            .collect::<Vec<_>>()
                            .join(", ")
                    ));
                }
            }
        }

        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::{
        encode_authenticated_v2_bind_payload, encode_authenticated_v2_properties_payload,
        parse_registered_capabilities, registered_capabilities, ReadinessCapability,
        ReadinessProtocolManifest, ReadinessProtocolVersion, ReadinessRecord,
        AUTHENTICATED_V2_BIND_PAYLOAD_BYTES, AUTHENTICATED_V2_MAGIC,
        AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES, AUTHENTICATED_V2_RECORD_ORDER,
        AUTHENTICATED_V2_REQUIRED_CAPABILITIES,
    };

    #[test]
    fn omitted_manifest_defaults_to_the_unchanged_legacy_protocol() {
        let manifest: ReadinessProtocolManifest = serde_json::from_str("{}").unwrap();
        assert_eq!(
            manifest,
            ReadinessProtocolManifest {
                version: ReadinessProtocolVersion::LegacyV1,
                capabilities: Vec::new(),
            }
        );
        manifest.validate_for_current_build().unwrap();
    }

    #[test]
    fn authenticated_v2_requires_complete_capabilities_available_in_this_build() {
        let incomplete = ReadinessProtocolManifest {
            version: ReadinessProtocolVersion::AuthenticatedV2,
            capabilities: Vec::new(),
        };
        assert!(incomplete
            .validate(&registered_capabilities().unwrap())
            .unwrap_err()
            .contains("missing capabilities"));

        let complete = ReadinessProtocolManifest {
            version: ReadinessProtocolVersion::AuthenticatedV2,
            capabilities: AUTHENTICATED_V2_REQUIRED_CAPABILITIES.to_vec(),
        };
        assert!(complete
            .validate_for_current_build()
            .unwrap_err()
            .contains("unavailable in this build"));

        complete
            .validate(&AUTHENTICATED_V2_REQUIRED_CAPABILITIES)
            .unwrap();
    }

    #[test]
    fn legacy_manifest_rejects_authenticated_capabilities_and_duplicates() {
        let unexpected = ReadinessProtocolManifest {
            version: ReadinessProtocolVersion::LegacyV1,
            capabilities: vec![ReadinessCapability::SessionPath],
        };
        assert!(unexpected.validate(&[]).unwrap_err().contains("legacy-v1"));

        let duplicate = ReadinessProtocolManifest {
            version: ReadinessProtocolVersion::AuthenticatedV2,
            capabilities: vec![
                ReadinessCapability::SessionPath,
                ReadinessCapability::SessionPath,
            ],
        };
        assert!(duplicate.validate(&[]).unwrap_err().contains("duplicate"));
    }

    #[test]
    fn unknown_protocol_versions_and_capabilities_are_rejected() {
        assert!(serde_json::from_str::<ReadinessProtocolManifest>(
            r#"{"version":"authenticated-v3","capabilities":[]}"#
        )
        .is_err());
        assert!(serde_json::from_str::<ReadinessProtocolManifest>(
            r#"{"version":"authenticated-v2","capabilities":["unknown"]}"#
        )
        .is_err());
    }

    #[test]
    fn rust_contract_matches_the_shared_java_fixture() {
        let fixture = crate::java_properties::parse_properties(
            include_str!("../../protocol/full-java-readiness.properties").as_bytes(),
        )
        .unwrap();

        assert_eq!(
            fixture.get("legacy.version").unwrap().as_deref(),
            Some("legacy-v1")
        );
        assert_eq!(
            fixture.get("authenticated.version").unwrap().as_deref(),
            Some("authenticated-v2")
        );
        assert_eq!(
            fixture
                .get("authenticated.capabilities")
                .unwrap()
                .as_deref(),
            Some("session-path,effective-properties,authenticated-bind,server-setup")
        );
        let magic_hex = hex(&AUTHENTICATED_V2_MAGIC);
        assert_eq!(
            fixture.get("authenticated.magic.hex").unwrap().as_deref(),
            Some(magic_hex.as_str())
        );
        assert_eq!(AUTHENTICATED_V2_REQUIRED_CAPABILITIES.len(), 4);
        assert_eq!(registered_capabilities().unwrap(), []);
        let record_order = AUTHENTICATED_V2_RECORD_ORDER
            .iter()
            .map(|record| char::from(record.wire_byte()).to_string())
            .collect::<Vec<_>>()
            .join(",");
        let record_order = format!(
            "{record_order}|{}",
            char::from(ReadinessRecord::StartupStopRequested.wire_byte())
        );
        assert_eq!(
            fixture
                .get("authenticated.record-order")
                .unwrap()
                .as_deref(),
            Some(record_order.as_str())
        );
        assert_eq!(
            fixture
                .get("authenticated.properties-payload-bytes")
                .unwrap()
                .as_deref(),
            Some(
                AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES
                    .to_string()
                    .as_str()
            )
        );
        assert_eq!(
            fixture
                .get("authenticated.bind-payload-bytes")
                .unwrap()
                .as_deref(),
            Some(AUTHENTICATED_V2_BIND_PAYLOAD_BYTES.to_string().as_str())
        );
        let capability_names = AUTHENTICATED_V2_REQUIRED_CAPABILITIES
            .iter()
            .map(|capability| serde_json::to_string(capability).unwrap())
            .collect::<Vec<_>>()
            .join(",");
        let capability_names = capability_names.replace('"', "");
        assert_eq!(
            fixture
                .get("authenticated.capabilities")
                .unwrap()
                .as_deref(),
            Some(capability_names.as_str())
        );
        let provider_names = registered_capabilities()
            .unwrap()
            .iter()
            .map(|capability| capability.config_value())
            .collect::<Vec<_>>()
            .join(",");
        assert_eq!(
            fixture.get("authenticated.providers").unwrap().as_deref(),
            Some(provider_names.as_str())
        );
    }

    #[test]
    fn authenticated_v2_payload_encoders_match_shared_golden_vectors() {
        let fixture = crate::java_properties::parse_properties(
            include_str!("../../protocol/full-java-readiness.properties").as_bytes(),
        )
        .unwrap();
        let loaded_digest: [u8; 32] = decode_hex(
            fixture
                .get("authenticated.properties.vector.loaded-digest.hex")
                .unwrap()
                .as_deref()
                .unwrap(),
        )
        .try_into()
        .unwrap();
        let raw_digest: [u8; 32] = decode_hex(
            fixture
                .get("authenticated.properties.vector.raw-digest.hex")
                .unwrap()
                .as_deref()
                .unwrap(),
        )
        .try_into()
        .unwrap();
        let properties_payload =
            encode_authenticated_v2_properties_payload(loaded_digest, raw_digest);
        assert_eq!(
            hex(&properties_payload),
            fixture
                .get("authenticated.properties.vector.payload.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );
        assert_eq!(
            hex(&record(
                ReadinessRecord::EffectiveProperties,
                &properties_payload
            )),
            fixture
                .get("authenticated.properties.vector.record.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );

        let ipv4 = [127, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
        let ipv4_payload = encode_authenticated_v2_bind_payload(4, 25565, ipv4, 1).unwrap();
        assert_eq!(
            hex(&ipv4_payload),
            fixture
                .get("authenticated.bind.vector.ipv4-loopback.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );
        assert_eq!(
            hex(&record(ReadinessRecord::AuthenticatedBind, &ipv4_payload)),
            fixture
                .get("authenticated.bind.vector.ipv4-loopback.record.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );
        let ipv6_payload = encode_authenticated_v2_bind_payload(
            6,
            25565,
            [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1],
            1,
        )
        .unwrap();
        assert_eq!(
            hex(&ipv6_payload),
            fixture
                .get("authenticated.bind.vector.ipv6-loopback.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );
        assert_eq!(
            hex(&record(ReadinessRecord::AuthenticatedBind, &ipv6_payload)),
            fixture
                .get("authenticated.bind.vector.ipv6-loopback.record.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );
        let mapped_ipv6_payload = encode_authenticated_v2_bind_payload(
            6,
            25565,
            [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 255, 255, 192, 0, 2, 1],
            1,
        )
        .unwrap();
        assert_eq!(
            hex(&mapped_ipv6_payload),
            fixture
                .get("authenticated.bind.vector.ipv4-mapped-ipv6.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );
        assert_eq!(
            hex(&record(
                ReadinessRecord::AuthenticatedBind,
                &mapped_ipv6_payload
            )),
            fixture
                .get("authenticated.bind.vector.ipv4-mapped-ipv6.record.hex")
                .unwrap()
                .as_deref()
                .unwrap()
        );
    }

    #[test]
    fn authenticated_v2_bind_payload_rejects_noncanonical_ipv4_and_unknown_families() {
        let mut ipv4 = [0; 16];
        ipv4[0] = 127;
        ipv4[4] = 1;
        assert!(encode_authenticated_v2_bind_payload(4, 25565, ipv4, 1).is_err());
        assert!(encode_authenticated_v2_bind_payload(5, 25565, [0; 16], 1).is_err());
    }

    #[test]
    fn readiness_provider_registry_rejects_malformed_duplicate_and_unknown_entries() {
        assert_eq!(
            parse_registered_capabilities("session-path=dev.rsfabric.bridge.SessionPathProvider")
                .unwrap(),
            vec![ReadinessCapability::SessionPath]
        );
        assert!(parse_registered_capabilities("session-path=invalid class").is_err());
        assert!(parse_registered_capabilities("unknown=dev.rsfabric.bridge.Provider").is_err());
        assert!(parse_registered_capabilities(
            "session-path=dev.rsfabric.bridge.A,session-path=dev.rsfabric.bridge.B"
        )
        .is_err());
    }

    fn hex(bytes: &[u8]) -> String {
        bytes.iter().map(|byte| format!("{byte:02x}")).collect()
    }

    fn record(record: ReadinessRecord, payload: &[u8]) -> Vec<u8> {
        let mut bytes = Vec::with_capacity(payload.len() + 1);
        bytes.push(record.wire_byte());
        bytes.extend_from_slice(payload);
        bytes
    }

    fn decode_hex(value: &str) -> Vec<u8> {
        value
            .as_bytes()
            .chunks_exact(2)
            .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
            .collect()
    }
}

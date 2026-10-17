use std::{collections::HashMap, fmt::Write as _};

use sha2::{Digest, Sha256};

use crate::bounded_io::read_regular_file;

const MAX_PROPERTIES_BYTES: u64 = 1024 * 1024;
pub(crate) const MINECRAFT_1_20_1_DEFAULTS: &[u8] = br#"enable-jmx-monitoring=false
rcon.port=25575
level-seed=
gamemode=survival
enable-command-block=false
enable-query=false
generator-settings={}
enforce-secure-profile=true
level-name=world
motd=A Minecraft Server
query.port=25565
pvp=true
spawn-animals=true
generate-structures=true
max-chained-neighbor-updates=1000000
difficulty=easy
network-compression-threshold=256
max-tick-time=60000
require-resource-pack=false
use-native-transport=true
max-players=20
online-mode=true
enable-status=true
allow-flight=false
initial-disabled-packs=
broadcast-rcon-to-ops=true
view-distance=10
server-ip=
resource-pack-prompt=
allow-nether=true
server-port=25565
enable-rcon=false
sync-chunk-writes=true
op-permission-level=4
prevent-proxy-connections=false
hide-online-players=false
resource-pack=
entity-broadcast-range-percentage=100
simulation-distance=10
rcon.password=
player-idle-timeout=0
force-gamemode=false
rate-limit=0
hardcore=false
white-list=false
broadcast-console-to-ops=true
spawn-npcs=true
function-permission-level=2
initial-enabled-packs=vanilla,fabric
level-type=minecraft\:normal
text-filtering-config=
spawn-monsters=true
enforce-whitelist=false
spawn-protection=16
resource-pack-sha1=
max-world-size=29999984
"#;

/// Java's properties strings are UTF-16 code-unit sequences, which can include
/// unpaired surrogates. Preserve those values until a caller asks for a Rust
/// string, so an unrelated property cannot prevent reading `level-name`.
#[derive(Clone, Default)]
pub struct JavaProperties {
    values: HashMap<Vec<u16>, Vec<u16>>,
    minecraft_semantics: Option<MinecraftServerPropertiesSemantics>,
}

#[derive(Clone, PartialEq, Eq)]
struct MinecraftServerPropertiesSemantics {
    announce_player_achievements: Option<bool>,
    effective_resource_pack_sha1: Vec<u16>,
}

impl JavaProperties {
    pub fn get(&self, key: &str) -> Result<Option<String>, String> {
        self.values
            .get(&key.encode_utf16().collect::<Vec<_>>())
            .map(|value| {
                String::from_utf16(value)
                    .map_err(|_| format!("property {key:?} contains an unpaired UTF-16 surrogate"))
            })
            .transpose()
    }

    /// Requires the exact pinned Minecraft 1.20.1/Fabric map after the
    /// normalization performed by its server-properties handler.
    pub fn matches_minecraft_1_20_1_startup(&self, original: &Self) -> bool {
        let defaults = parse_properties(MINECRAFT_1_20_1_DEFAULTS)
            .expect("the pinned Minecraft 1.20.1 defaults are valid properties");
        let Some(expected) = normalized_with_defaults(original, &defaults) else {
            return false;
        };
        let Some(observed) = normalized_with_defaults(self, &defaults) else {
            return false;
        };
        observed.values == expected.values
    }

    /// Produces Minecraft's effective 1.20.1 map from an on-disk properties
    /// snapshot, including materialized defaults and canonicalized values.
    pub fn minecraft_1_20_1_effective_map(&self) -> Option<Self> {
        let defaults = parse_properties(MINECRAFT_1_20_1_DEFAULTS).ok()?;
        normalized_with_defaults(self, &defaults)
    }

    /// Hashes the effective Properties map with a stable UTF-16 representation
    /// shared with the Java readiness bridge.
    pub fn canonical_digest(&self) -> String {
        let mut entries = self.values.iter().collect::<Vec<_>>();
        entries.sort_by(|(left, _), (right, _)| left.cmp(right));

        let mut hasher = Sha256::new();
        hasher.update(b"rs-fabric-phase8-loaded-server-properties-v2\0");
        hasher.update((entries.len() as u64).to_le_bytes());
        for (key, value) in entries {
            hash_utf16_field(&mut hasher, key);
            hash_utf16_field(&mut hasher, value);
        }
        match &self.minecraft_semantics {
            None => hasher.update([0]),
            Some(semantics) => {
                hasher.update([1]);
                hasher.update([match semantics.announce_player_achievements {
                    None => 0,
                    Some(false) => 1,
                    Some(true) => 2,
                }]);
                hash_utf16_field(&mut hasher, &semantics.effective_resource_pack_sha1);
            }
        }

        let mut encoded = String::with_capacity(64);
        for byte in hasher.finalize() {
            write!(encoded, "{byte:02x}").expect("writing to a String cannot fail");
        }
        encoded
    }
}

fn normalized_with_defaults(
    properties: &JavaProperties,
    defaults: &JavaProperties,
) -> Option<JavaProperties> {
    let mut normalized = defaults.clone();
    normalized.values.extend(properties.values.clone());
    normalize_minecraft_1_20_1_properties(&mut normalized, defaults).then_some(normalized)
}

fn hash_utf16_field(hasher: &mut Sha256, value: &[u16]) {
    hasher.update((value.len() as u64).to_le_bytes());
    for unit in value {
        hasher.update(unit.to_le_bytes());
    }
}

fn normalize_minecraft_1_20_1_properties(
    expected: &mut JavaProperties,
    defaults: &JavaProperties,
) -> bool {
    let announce_player_achievements = expected
        .values
        .remove(&utf16("announce-player-achievements"))
        .map(|value| java_boolean_parse(&value));
    let legacy_resource_pack_hash = expected.values.remove(&utf16("resource-pack-hash"));

    const BOOLEAN_PROPERTIES: &[&str] = &[
        "allow-flight",
        "allow-nether",
        "broadcast-console-to-ops",
        "broadcast-rcon-to-ops",
        "enable-command-block",
        "enable-jmx-monitoring",
        "enable-query",
        "enable-rcon",
        "enable-status",
        "enforce-secure-profile",
        "enforce-whitelist",
        "force-gamemode",
        "generate-structures",
        "hardcore",
        "hide-online-players",
        "online-mode",
        "prevent-proxy-connections",
        "pvp",
        "require-resource-pack",
        "spawn-animals",
        "spawn-monsters",
        "spawn-npcs",
        "sync-chunk-writes",
        "use-native-transport",
        "white-list",
    ];
    for key in BOOLEAN_PROPERTIES {
        if let Some(value) = expected.values.get_mut(&utf16(key)) {
            let enabled = value.as_slice() == utf16("true").as_slice()
                || value
                    .as_slice()
                    .iter()
                    .map(|unit| char::from_u32(u32::from(*unit)).unwrap_or('\0'))
                    .collect::<String>()
                    .eq_ignore_ascii_case("true");
            *value = utf16(if enabled { "true" } else { "false" });
        }
    }

    const INTEGER_PROPERTIES: &[&str] = &[
        "entity-broadcast-range-percentage",
        "function-permission-level",
        "max-chained-neighbor-updates",
        "max-players",
        "network-compression-threshold",
        "op-permission-level",
        "player-idle-timeout",
        "query.port",
        "rate-limit",
        "rcon.port",
        "server-port",
        "simulation-distance",
        "spawn-protection",
        "view-distance",
    ];
    for key in INTEGER_PROPERTIES {
        normalize_integer_property(
            expected,
            defaults,
            key,
            i32::MIN.into(),
            i32::MAX.into(),
            false,
        );
    }
    normalize_integer_property(
        expected,
        defaults,
        "max-tick-time",
        i64::MIN,
        i64::MAX,
        true,
    );
    normalize_integer_property(expected, defaults, "max-world-size", 1, 29_999_984, false);
    normalize_integer_property(
        expected,
        defaults,
        "entity-broadcast-range-percentage",
        10,
        1_000,
        false,
    );

    normalize_enum_property(
        expected,
        defaults,
        "difficulty",
        &["peaceful", "easy", "normal", "hard"],
        NumericEnumId::Wrap,
    );
    normalize_enum_property(
        expected,
        defaults,
        "gamemode",
        &["survival", "creative", "adventure", "spectator"],
        NumericEnumId::Clamp,
    );

    if let Some(value) = expected.values.get_mut(&utf16("level-type")) {
        let Ok(value) = String::from_utf16(value) else {
            return false;
        };
        *expected
            .values
            .get_mut(&utf16("level-type"))
            .expect("key was present") = value.to_lowercase().encode_utf16().collect();
    }

    if let Some(value) = expected.values.get(&utf16("generator-settings")) {
        let Ok(value) = String::from_utf16(value) else {
            return false;
        };
        let compact = if value.is_empty() {
            "{}".to_owned()
        } else if let Ok(compact) = compact_gson_json_object(&value) {
            compact
        } else {
            return false;
        };
        expected.values.insert(
            utf16("generator-settings"),
            compact.encode_utf16().collect(),
        );
    }

    let resource_pack = expected
        .values
        .get(&utf16("resource-pack"))
        .map(Vec::as_slice)
        .unwrap_or_default();
    let resource_pack_sha1 = expected
        .values
        .get(&utf16("resource-pack-sha1"))
        .map(Vec::as_slice)
        .unwrap_or_default();
    let effective_resource_pack_sha1 = if resource_pack.is_empty() {
        Vec::new()
    } else if !resource_pack_sha1.is_empty() {
        resource_pack_sha1.to_vec()
    } else {
        legacy_resource_pack_hash
            .filter(|value| !value.is_empty())
            .unwrap_or_default()
    };
    expected.minecraft_semantics = Some(MinecraftServerPropertiesSemantics {
        announce_player_achievements,
        effective_resource_pack_sha1,
    });

    true
}

fn java_boolean_parse(value: &[u16]) -> bool {
    value.len() == 4
        && value
            .iter()
            .zip([b't', b'r', b'u', b'e'])
            .all(|(unit, expected)| {
                let unit = *unit;
                unit == u16::from(expected) || unit == u16::from(expected.to_ascii_uppercase())
            })
}

fn compact_gson_json_object(input: &str) -> Result<String, ()> {
    let mut parser = GsonJsonParser { input, offset: 0 };
    let value = parser.parse_value(0)?;
    if !matches!(&value, GsonJsonValue::Object(_)) {
        return Err(());
    }
    let mut compact = String::with_capacity(input.len());
    value.write_gson(&mut compact);
    Ok(compact)
}

enum GsonJsonValue {
    Object(Vec<(String, GsonJsonValue)>),
    Array(Vec<GsonJsonValue>),
    String(String),
    Number(String),
    Boolean(bool),
    Null,
}

impl GsonJsonValue {
    fn write_gson(&self, output: &mut String) {
        match self {
            Self::Object(entries) => {
                output.push('{');
                for (index, (key, value)) in entries.iter().enumerate() {
                    if index != 0 {
                        output.push(',');
                    }
                    write_gson_string(key, output);
                    output.push(':');
                    value.write_gson(output);
                }
                output.push('}');
            }
            Self::Array(values) => {
                output.push('[');
                for (index, value) in values.iter().enumerate() {
                    if index != 0 {
                        output.push(',');
                    }
                    value.write_gson(output);
                }
                output.push(']');
            }
            Self::String(value) => write_gson_string(value, output),
            Self::Number(value) => output.push_str(value),
            Self::Boolean(value) => output.push_str(if *value { "true" } else { "false" }),
            Self::Null => output.push_str("null"),
        }
    }
}

fn write_gson_string(value: &str, output: &mut String) {
    output.push('"');
    for character in value.chars() {
        match character {
            '"' => output.push_str("\\\""),
            '\\' => output.push_str("\\\\"),
            '\u{0008}' => output.push_str("\\b"),
            '\u{000c}' => output.push_str("\\f"),
            '\n' => output.push_str("\\n"),
            '\r' => output.push_str("\\r"),
            '\t' => output.push_str("\\t"),
            '\u{2028}' => output.push_str("\\u2028"),
            '\u{2029}' => output.push_str("\\u2029"),
            character if character <= '\u{001f}' => {
                write!(output, "\\u{:04x}", character as u32)
                    .expect("writing JSON escapes to a String cannot fail");
            }
            character => output.push(character),
        }
    }
    output.push('"');
}

struct GsonJsonParser<'a> {
    input: &'a str,
    offset: usize,
}

impl GsonJsonParser<'_> {
    fn parse_value(&mut self, depth: usize) -> Result<GsonJsonValue, ()> {
        if depth > 128 {
            return Err(());
        }
        self.skip_whitespace();
        match self.peek_byte().ok_or(())? {
            b'{' => self.parse_object(depth),
            b'[' => self.parse_array(depth),
            b'"' => self.parse_string().map(GsonJsonValue::String),
            b't' if self.consume_literal("true") => Ok(GsonJsonValue::Boolean(true)),
            b'f' if self.consume_literal("false") => Ok(GsonJsonValue::Boolean(false)),
            b'n' if self.consume_literal("null") => Ok(GsonJsonValue::Null),
            b'-' | b'0'..=b'9' => self.parse_number(),
            _ => Err(()),
        }
    }

    fn parse_object(&mut self, depth: usize) -> Result<GsonJsonValue, ()> {
        self.expect_byte(b'{')?;
        self.skip_whitespace();
        let mut entries = Vec::<(String, GsonJsonValue)>::new();
        let mut indexes = HashMap::<String, usize>::new();
        if self.consume_byte(b'}') {
            return Ok(GsonJsonValue::Object(entries));
        }
        loop {
            self.skip_whitespace();
            let key = self.parse_string()?;
            self.skip_whitespace();
            self.expect_byte(b':')?;
            let value = self.parse_value(depth + 1)?;
            if let Some(index) = indexes.get(&key).copied() {
                entries[index].1 = value;
            } else {
                indexes.insert(key.clone(), entries.len());
                entries.push((key, value));
            }
            self.skip_whitespace();
            if self.consume_byte(b'}') {
                return Ok(GsonJsonValue::Object(entries));
            }
            self.expect_byte(b',')?;
        }
    }

    fn parse_array(&mut self, depth: usize) -> Result<GsonJsonValue, ()> {
        self.expect_byte(b'[')?;
        self.skip_whitespace();
        let mut values = Vec::new();
        if self.consume_byte(b']') {
            return Ok(GsonJsonValue::Array(values));
        }
        loop {
            values.push(self.parse_value(depth + 1)?);
            self.skip_whitespace();
            if self.consume_byte(b']') {
                return Ok(GsonJsonValue::Array(values));
            }
            self.expect_byte(b',')?;
        }
    }

    fn parse_string(&mut self) -> Result<String, ()> {
        self.skip_whitespace();
        let start = self.offset;
        self.expect_byte(b'"')?;
        loop {
            match self.peek_byte().ok_or(())? {
                b'"' => {
                    self.offset += 1;
                    return serde_json::from_str(&self.input[start..self.offset]).map_err(|_| ());
                }
                b'\\' => {
                    self.offset += 1;
                    self.offset += self.input[self.offset..]
                        .chars()
                        .next()
                        .ok_or(())?
                        .len_utf8();
                }
                byte if byte < 0x20 => return Err(()),
                _ => {
                    self.offset += self.input[self.offset..]
                        .chars()
                        .next()
                        .ok_or(())?
                        .len_utf8()
                }
            }
        }
    }

    fn parse_number(&mut self) -> Result<GsonJsonValue, ()> {
        let start = self.offset;
        while let Some(byte) = self.peek_byte() {
            if byte.is_ascii_whitespace() || matches!(byte, b',' | b']' | b'}') {
                break;
            }
            self.offset += 1;
        }
        let token = &self.input[start..self.offset];
        if !is_json_number(token) {
            return Err(());
        }
        Ok(GsonJsonValue::Number(token.to_owned()))
    }

    fn consume_literal(&mut self, literal: &str) -> bool {
        if self.input[self.offset..].starts_with(literal) {
            self.offset += literal.len();
            true
        } else {
            false
        }
    }

    fn skip_whitespace(&mut self) {
        while matches!(self.peek_byte(), Some(b' ' | b'\t' | b'\r' | b'\n')) {
            self.offset += 1;
        }
    }

    fn expect_byte(&mut self, expected: u8) -> Result<(), ()> {
        if self.consume_byte(expected) {
            Ok(())
        } else {
            Err(())
        }
    }

    fn consume_byte(&mut self, expected: u8) -> bool {
        if self.peek_byte() == Some(expected) {
            self.offset += 1;
            true
        } else {
            false
        }
    }

    fn peek_byte(&self) -> Option<u8> {
        self.input.as_bytes().get(self.offset).copied()
    }
}

fn is_json_number(input: &str) -> bool {
    let bytes = input.as_bytes();
    let mut index = 0;
    if bytes.get(index) == Some(&b'-') {
        index += 1;
    }
    match bytes.get(index) {
        Some(b'0') => index += 1,
        Some(b'1'..=b'9') => {
            index += 1;
            while bytes.get(index).is_some_and(u8::is_ascii_digit) {
                index += 1;
            }
        }
        _ => return false,
    }
    if bytes.get(index) == Some(&b'.') {
        index += 1;
        let first_fraction_digit = index;
        while bytes.get(index).is_some_and(u8::is_ascii_digit) {
            index += 1;
        }
        if index == first_fraction_digit {
            return false;
        }
    }
    if matches!(bytes.get(index), Some(b'e' | b'E')) {
        index += 1;
        if matches!(bytes.get(index), Some(b'+' | b'-')) {
            index += 1;
        }
        let first_exponent_digit = index;
        while bytes.get(index).is_some_and(u8::is_ascii_digit) {
            index += 1;
        }
        if index == first_exponent_digit {
            return false;
        }
    }
    index == bytes.len()
}

fn normalize_integer_property(
    expected: &mut JavaProperties,
    defaults: &JavaProperties,
    key: &str,
    minimum: i64,
    maximum: i64,
    is_long: bool,
) {
    let property_key = utf16(key);
    let fallback = defaults
        .values
        .get(&property_key)
        .cloned()
        .unwrap_or_default();
    let parsed = expected
        .values
        .get(&property_key)
        .and_then(|value| parse_java_integer(value, is_long));
    let value = parsed
        .map(|value| {
            value
                .clamp(minimum, maximum)
                .to_string()
                .encode_utf16()
                .collect()
        })
        .unwrap_or(fallback);
    expected.values.insert(property_key, value);
}

#[derive(Clone, Copy)]
enum NumericEnumId {
    Wrap,
    Clamp,
}

// `Integer.parseInt` and `Long.parseLong` on the pinned Java 17 runtime use
// `Character.digit(char, 10)`, which accepts these BMP decimal digit blocks.
// Supplementary characters are UTF-16 surrogate pairs and are rejected by the
// Java parser's char-by-char loop as well.
const JAVA_17_DECIMAL_DIGIT_ZEROES: &[u16] = &[
    0x0030, 0x0660, 0x06f0, 0x07c0, 0x0966, 0x09e6, 0x0a66, 0x0ae6, 0x0b66, 0x0be6, 0x0c66, 0x0ce6,
    0x0d66, 0x0de6, 0x0e50, 0x0ed0, 0x0f20, 0x1040, 0x1090, 0x17e0, 0x1810, 0x1946, 0x19d0, 0x1a80,
    0x1a90, 0x1b50, 0x1bb0, 0x1c40, 0x1c50, 0xa620, 0xa8d0, 0xa900, 0xa9d0, 0xa9f0, 0xaa50, 0xabf0,
    0xff10,
];

fn java_decimal_digit(unit: u16) -> Option<u8> {
    JAVA_17_DECIMAL_DIGIT_ZEROES
        .iter()
        .find_map(|zero| unit.checked_sub(*zero).filter(|digit| *digit < 10))
        .map(|digit| digit as u8)
}

fn parse_java_integer(value: &[u16], is_long: bool) -> Option<i64> {
    let (negative, first_digit) = match value.first()? {
        0x002d => (true, 1),
        0x002b => (false, 1),
        _ => (false, 0),
    };
    if first_digit == value.len() {
        return None;
    }

    let (minimum, maximum) = if is_long {
        (i64::MIN, i64::MAX)
    } else {
        (i32::MIN as i64, i32::MAX as i64)
    };
    let magnitude_limit = if negative {
        -(minimum as i128)
    } else {
        maximum as i128
    };
    let mut magnitude = 0_i128;
    for unit in &value[first_digit..] {
        let digit = java_decimal_digit(*unit)? as i128;
        magnitude = magnitude.checked_mul(10)?.checked_add(digit)?;
        if magnitude > magnitude_limit {
            return None;
        }
    }
    let parsed = if negative { -magnitude } else { magnitude };
    Some(parsed as i64)
}

fn normalize_enum_property(
    expected: &mut JavaProperties,
    defaults: &JavaProperties,
    key: &str,
    allowed: &[&str],
    numeric_id: NumericEnumId,
) {
    let property_key = utf16(key);
    let Some(default) = defaults.values.get(&property_key).cloned() else {
        return;
    };
    let normalized = expected
        .values
        .get(&property_key)
        .and_then(|value| {
            if let Some(id) = parse_java_integer(value, false) {
                let index = match numeric_id {
                    NumericEnumId::Wrap => id.rem_euclid(allowed.len() as i64) as usize,
                    NumericEnumId::Clamp => id.clamp(0, allowed.len() as i64 - 1) as usize,
                };
                Some(utf16(allowed[index]))
            } else {
                let value = String::from_utf16(value).ok()?;
                allowed.contains(&value.as_str()).then(|| utf16(&value))
            }
        })
        .unwrap_or(default);
    expected.values.insert(property_key, normalized);
}

fn utf16(value: &str) -> Vec<u16> {
    value.encode_utf16().collect()
}

/// Loads Minecraft 1.20.1 server properties using
/// `AbstractPropertiesHandler.loadProperties`: strict UTF-8 with ISO-8859-1
/// fallback, followed by the `java.util.Properties.load(Reader)` grammar.
pub fn load_properties_file(path: &std::path::Path) -> Result<JavaProperties, String> {
    let bytes = read_regular_file(path, MAX_PROPERTIES_BYTES, "server properties")?;
    parse_properties(&bytes)
}

pub fn parse_properties(bytes: &[u8]) -> Result<JavaProperties, String> {
    if bytes.len() as u64 > MAX_PROPERTIES_BYTES {
        return Err(format!(
            "properties input exceeds {MAX_PROPERTIES_BYTES} bytes"
        ));
    }
    let input = match std::str::from_utf8(bytes) {
        Ok(text) => text.chars().collect::<Vec<_>>(),
        Err(_) => bytes.iter().map(|byte| char::from(*byte)).collect(),
    };
    let mut properties = HashMap::new();
    let mut logical_line = String::new();
    let mut continuing = false;
    let mut offset = 0;

    while offset < input.len() {
        let start = offset;
        while offset < input.len() && input[offset] != '\n' && input[offset] != '\r' {
            offset += 1;
        }
        let line = &input[start..offset];
        if offset < input.len() {
            let terminator = input[offset];
            offset += 1;
            if terminator == '\r' && offset < input.len() && input[offset] == '\n' {
                offset += 1;
            }
        }

        let line = if continuing {
            let first = line
                .iter()
                .position(|character| !is_property_whitespace(*character));
            first.map_or(&line[line.len()..], |first| &line[first..])
        } else {
            line
        };
        logical_line.extend(line);

        let trailing_backslashes = logical_line
            .chars()
            .rev()
            .take_while(|character| *character == '\\')
            .count();
        if trailing_backslashes % 2 == 1 {
            logical_line.pop();
            continuing = true;
            continue;
        }

        parse_logical_line(&logical_line, &mut properties)?;
        logical_line.clear();
        continuing = false;
    }

    if !logical_line.is_empty() || continuing {
        parse_logical_line(&logical_line, &mut properties)?;
    }
    Ok(JavaProperties {
        values: properties,
        minecraft_semantics: None,
    })
}

fn parse_logical_line(
    line: &str,
    properties: &mut HashMap<Vec<u16>, Vec<u16>>,
) -> Result<(), String> {
    let leading = line
        .char_indices()
        .find(|(_, character)| !is_property_whitespace(*character))
        .map_or(line.len(), |(index, _)| index);
    let line = &line[leading..];
    if line.is_empty() || line.starts_with('#') || line.starts_with('!') {
        return Ok(());
    }

    let mut escaped = false;
    let mut separator = None;
    for (index, character) in line.char_indices() {
        if escaped {
            escaped = false;
            continue;
        }
        if character == '\\' {
            escaped = true;
            continue;
        }
        if character == '=' || character == ':' || is_property_whitespace(character) {
            separator = Some((index, character));
            break;
        }
    }

    let (key_end, value_start) = if let Some((index, separator_character)) = separator {
        let mut value_start = index + separator_character.len_utf8();
        while value_start < line.len() {
            let character = line[value_start..].chars().next().unwrap();
            if !is_property_whitespace(character) {
                break;
            }
            value_start += character.len_utf8();
        }
        if is_property_whitespace(separator_character)
            && value_start < line.len()
            && matches!(line[value_start..].chars().next(), Some('=' | ':'))
        {
            value_start += line[value_start..].chars().next().unwrap().len_utf8();
        }
        while value_start < line.len() {
            let character = line[value_start..].chars().next().unwrap();
            if !is_property_whitespace(character) {
                break;
            }
            value_start += character.len_utf8();
        }
        (index, value_start)
    } else {
        (line.len(), line.len())
    };

    let key = convert_property_escapes(&line[..key_end])?;
    let value = convert_property_escapes(&line[value_start..])?;
    properties.insert(key, value);
    Ok(())
}

fn convert_property_escapes(input: &str) -> Result<Vec<u16>, String> {
    let characters = input.chars().collect::<Vec<_>>();
    let mut utf16 = Vec::with_capacity(characters.len());
    let mut index = 0;
    while index < characters.len() {
        let character = characters[index];
        if character != '\\' {
            push_utf16_character(&mut utf16, character);
            index += 1;
            continue;
        }

        index += 1;
        if index == characters.len() {
            // A terminal backslash is consumed by Java's continuation rule.
            continue;
        }
        match characters[index] {
            't' => utf16.push('\t' as u16),
            'r' => utf16.push('\r' as u16),
            'n' => utf16.push('\n' as u16),
            'f' => utf16.push('\u{000c}' as u16),
            'u' => {
                if index + 4 >= characters.len() {
                    return Err("malformed Unicode escape in server properties".into());
                }
                let mut value = 0_u16;
                for digit in &characters[index + 1..index + 5] {
                    value = value
                        .checked_mul(16)
                        .and_then(|value| digit.to_digit(16).map(|digit| value + digit as u16))
                        .ok_or_else(|| {
                            "malformed Unicode escape in server properties".to_string()
                        })?;
                }
                utf16.push(value);
                index += 4;
            }
            other => push_utf16_character(&mut utf16, other),
        }
        index += 1;
    }

    Ok(utf16)
}

fn push_utf16_character(output: &mut Vec<u16>, character: char) {
    let mut encoded = [0; 2];
    output.extend_from_slice(character.encode_utf16(&mut encoded));
}

fn is_property_whitespace(character: char) -> bool {
    matches!(character, ' ' | '\t' | '\u{000c}')
}

#[cfg(test)]
mod tests {
    use super::{
        compact_gson_json_object, normalize_minecraft_1_20_1_properties, parse_properties,
        MinecraftServerPropertiesSemantics, MINECRAFT_1_20_1_DEFAULTS,
    };

    #[test]
    fn parses_java_properties_syntax_and_raw_utf8_written_by_minecraft() {
        let mut input = b" # comment\nlevel\\u002dname : phase8\\u0020world\\u002d".to_vec();
        input.extend_from_slice(b"\\u96ea\nlatin1=");
        input.extend_from_slice("é雪".as_bytes());
        input.extend_from_slice(b"\nliteral=rocket-");
        input.extend_from_slice("🚀".as_bytes());
        input.extend_from_slice(b"\nescaped=\\uD83D\\uDE80\nescaped\\ key\\:part=value\\=tail\n");
        let properties = parse_properties(&input).unwrap();

        assert_eq!(
            properties.get("level-name").unwrap().as_deref(),
            Some("phase8 world-雪")
        );
        assert_eq!(properties.get("latin1").unwrap().as_deref(), Some("é雪"));
        assert_eq!(
            properties.get("literal").unwrap().as_deref(),
            Some("rocket-🚀")
        );
        assert_eq!(properties.get("escaped").unwrap().as_deref(), Some("🚀"));
        assert_eq!(
            properties.get("escaped key:part").unwrap().as_deref(),
            Some("value=tail")
        );
    }

    #[test]
    fn falls_back_to_iso_8859_1_when_the_file_is_not_valid_utf8() {
        let mut input = b"level-name=phase8 world-".to_vec();
        input.push(0xe9);
        let properties = parse_properties(&input).unwrap();
        assert_eq!(
            properties.get("level-name").unwrap().as_deref(),
            Some("phase8 world-é")
        );
    }

    #[test]
    fn joins_continuation_lines_and_last_duplicate_property_wins() {
        let properties =
            parse_properties(b"level-name=first\\\n    continued\r\nlevel-name=last\nempty\n")
                .unwrap();
        assert_eq!(
            properties.get("level-name").unwrap().as_deref(),
            Some("last")
        );
        assert_eq!(properties.get("empty").unwrap().as_deref(), Some(""));

        let continued = parse_properties(b"value=left\\\n   right\n").unwrap();
        assert_eq!(
            continued.get("value").unwrap().as_deref(),
            Some("leftright")
        );
    }

    #[test]
    fn malformed_unicode_fails_and_unpaired_unrelated_values_are_preserved() {
        assert!(parse_properties(b"level-name=bad\\u12xz\n").is_err());

        let properties = parse_properties(b"motd=\\uD800\nlevel-name=safe-world\n").unwrap();
        assert_eq!(
            properties.get("level-name").unwrap().as_deref(),
            Some("safe-world")
        );
        assert!(properties.get("motd").is_err());
        let malformed_world = parse_properties(b"level-name=\\uD800\n").unwrap();
        assert!(malformed_world.get("level-name").is_err());
    }

    #[test]
    fn startup_accepts_only_pinned_defaults_and_immutable_launch_overrides() {
        let original = parse_properties(b"online-mode=false\nlevel-name=world\n").unwrap();
        let mut normalized = parse_properties(MINECRAFT_1_20_1_DEFAULTS).unwrap();
        normalized.values.extend(original.values.clone());
        let mut changed_default = normalized.clone();
        changed_default.values.insert(
            "enable-command-block".encode_utf16().collect(),
            "true".encode_utf16().collect(),
        );
        let mut unknown_addition = normalized.clone();
        unknown_addition.values.insert(
            "mod-added-setting".encode_utf16().collect(),
            "enabled".encode_utf16().collect(),
        );
        let changed_original = parse_properties(b"online-mode=true\nlevel-name=world\n").unwrap();

        assert!(normalized.matches_minecraft_1_20_1_startup(&original));
        assert!(!changed_default.matches_minecraft_1_20_1_startup(&original));
        assert!(!unknown_addition.matches_minecraft_1_20_1_startup(&original));
        assert!(!normalized.matches_minecraft_1_20_1_startup(&changed_original));
    }

    #[test]
    fn startup_applies_only_pinned_minecraft_normalization_rules() {
        let defaults = parse_properties(MINECRAFT_1_20_1_DEFAULTS).unwrap();
        let original = parse_properties(
            b"view-distance=010\nmax-world-size=-20\nentity-broadcast-range-percentage=2000\nannounce-player-achievements=true\nresource-pack-hash=old\ngenerator-settings={ \"seed\" : 1e2, \"html<\" : \"<&='\\u96ea\" }\nlevel-type=Minecraft:Normal\n",
        )
        .unwrap();
        let mut normalized = defaults.clone();
        normalized.values.extend(original.values.clone());
        assert!(normalize_minecraft_1_20_1_properties(
            &mut normalized,
            &defaults
        ));

        assert_eq!(
            normalized.get("view-distance").unwrap().as_deref(),
            Some("10")
        );
        assert_eq!(
            normalized.get("max-world-size").unwrap().as_deref(),
            Some("1")
        );
        assert_eq!(
            normalized
                .get("entity-broadcast-range-percentage")
                .unwrap()
                .as_deref(),
            Some("1000")
        );
        assert_eq!(
            normalized.get("generator-settings").unwrap().as_deref(),
            Some("{\"seed\":1e2,\"html<\":\"<&='雪\"}")
        );
        assert_eq!(
            normalized.get("level-type").unwrap().as_deref(),
            Some("minecraft:normal")
        );
        assert_eq!(
            normalized.get("announce-player-achievements").unwrap(),
            None
        );
        assert_eq!(normalized.get("resource-pack-hash").unwrap(), None);
        assert!(normalized.matches_minecraft_1_20_1_startup(&original));

        let mut unauthorized = normalized.clone();
        unauthorized
            .values
            .insert(utf16("enable-command-block"), utf16("true"));
        assert!(!unauthorized.matches_minecraft_1_20_1_startup(&original));
    }

    #[test]
    fn deprecated_achievement_setting_preserves_minecraft_tristate_semantics() {
        let absent = parse_properties(b"online-mode=false\n")
            .unwrap()
            .minecraft_1_20_1_effective_map()
            .unwrap();
        let explicit_false =
            parse_properties(b"online-mode=false\nannounce-player-achievements=false\n")
                .unwrap()
                .minecraft_1_20_1_effective_map()
                .unwrap();
        let invalid =
            parse_properties(b"online-mode=false\nannounce-player-achievements=not-a-boolean\n")
                .unwrap()
                .minecraft_1_20_1_effective_map()
                .unwrap();
        let explicit_true =
            parse_properties(b"online-mode=false\nannounce-player-achievements=TRUE\n")
                .unwrap()
                .minecraft_1_20_1_effective_map()
                .unwrap();

        assert_ne!(absent.canonical_digest(), explicit_false.canonical_digest());
        assert_eq!(
            explicit_false.canonical_digest(),
            invalid.canonical_digest()
        );
        assert_ne!(
            explicit_false.canonical_digest(),
            explicit_true.canonical_digest()
        );
    }

    #[test]
    fn deprecated_resource_pack_hash_uses_only_minecrafts_selected_hash() {
        let legacy = |hash: &str| {
            parse_properties(
                format!("resource-pack=https://example.test/pack.zip\nresource-pack-hash={hash}\n")
                    .as_bytes(),
            )
            .unwrap()
            .minecraft_1_20_1_effective_map()
            .unwrap()
        };
        let modern = |sha1: &str, legacy_hash: &str| {
            parse_properties(
                format!(
                    "resource-pack=https://example.test/pack.zip\nresource-pack-sha1={sha1}\nresource-pack-hash={legacy_hash}\n"
                )
                .as_bytes(),
            )
            .unwrap()
            .minecraft_1_20_1_effective_map()
            .unwrap()
        };
        let no_pack = |hash: &str| {
            parse_properties(format!("resource-pack-hash={hash}\n").as_bytes())
                .unwrap()
                .minecraft_1_20_1_effective_map()
                .unwrap()
        };

        assert_ne!(
            legacy("old-one").canonical_digest(),
            legacy("old-two").canonical_digest()
        );
        assert_eq!(
            modern("new-hash", "old-one").canonical_digest(),
            modern("new-hash", "old-two").canonical_digest()
        );
        assert_eq!(
            no_pack("old-one").canonical_digest(),
            no_pack("old-two").canonical_digest()
        );
    }

    #[test]
    fn empty_generator_settings_matches_minecrafts_empty_object_default() {
        let empty = parse_properties(b"generator-settings=\n").unwrap();
        let object = parse_properties(b"generator-settings={}\n").unwrap();
        let empty_effective = empty.minecraft_1_20_1_effective_map().unwrap();
        let object_effective = object.minecraft_1_20_1_effective_map().unwrap();

        assert_eq!(
            empty_effective
                .get("generator-settings")
                .unwrap()
                .as_deref(),
            Some("{}")
        );
        assert_eq!(
            empty_effective.canonical_digest(),
            object_effective.canonical_digest()
        );
        assert!(empty_effective.matches_minecraft_1_20_1_startup(&empty));
    }

    #[test]
    fn generator_settings_match_gson_compaction_and_number_lexemes() {
        let compact = compact_gson_json_object(
            r#"{ "first" : 1e2, "second":1E+2, "negative-zero":-0, "escaped":"\\/\\u2028", "first":3 }"#,
        )
        .unwrap();
        assert_eq!(
            compact,
            r#"{"first":3,"second":1E+2,"negative-zero":-0,"escaped":"\\/\\u2028"}"#
        );
        assert_eq!(
            compact_gson_json_object(r#"{"z":1,"a":{"z":2,"a":3},"z":4}"#).unwrap(),
            r#"{"z":4,"a":{"z":2,"a":3}}"#
        );
        assert_eq!(
            compact_gson_json_object(r#"{"\uE000":1,"\uD800\uDC00":2}"#).unwrap(),
            r#"{"":1,"𐀀":2}"#
        );
        assert!(compact_gson_json_object("[1, 2]").is_err());
        assert!(compact_gson_json_object("{\"invalid\":NaN}").is_err());
        assert_eq!(
            compact_gson_json_object(r#"{"x":1}trailing bytes are ignored by Gson 2.8.9"#).unwrap(),
            r#"{"x":1}"#
        );
        assert_eq!(
            compact_gson_json_object("{\"large\":1e400}").unwrap(),
            "{\"large\":1e400}"
        );
    }

    #[test]
    fn startup_boolean_and_invalid_integer_values_follow_pinned_serializers() {
        let defaults = parse_properties(MINECRAFT_1_20_1_DEFAULTS).unwrap();
        let original = parse_properties(b"online-mode=TRUE\nview-distance=not-a-number\n").unwrap();
        let mut normalized = defaults.clone();
        normalized.values.extend(original.values.clone());
        assert!(normalize_minecraft_1_20_1_properties(
            &mut normalized,
            &defaults
        ));

        assert_eq!(
            normalized.get("online-mode").unwrap().as_deref(),
            Some("true")
        );
        assert_eq!(
            normalized.get("view-distance").unwrap().as_deref(),
            Some("10")
        );
        assert!(normalized.matches_minecraft_1_20_1_startup(&original));
    }

    #[test]
    fn numeric_difficulty_and_gamemode_ids_follow_minecraft_enum_parsers() {
        let cases = [
            (
                b"difficulty=0\ngamemode=0\n".as_slice(),
                "peaceful",
                "survival",
            ),
            (b"difficulty=1\ngamemode=1\n", "easy", "creative"),
            (b"difficulty=2\ngamemode=2\n", "normal", "adventure"),
            (b"difficulty=3\ngamemode=3\n", "hard", "spectator"),
            (b"difficulty=4\ngamemode=4\n", "peaceful", "spectator"),
            (b"difficulty=-1\ngamemode=-1\n", "hard", "survival"),
            (b"difficulty=+03\ngamemode=+03\n", "hard", "spectator"),
            (b"difficulty=99\ngamemode=99\n", "hard", "spectator"),
            (b"difficulty=-99\ngamemode=-99\n", "easy", "survival"),
        ];
        for (source, expected_difficulty, expected_gamemode) in cases {
            let parsed = parse_properties(source).unwrap();
            let effective = parsed.minecraft_1_20_1_effective_map().unwrap();
            assert_eq!(
                effective.get("difficulty").unwrap().as_deref(),
                Some(expected_difficulty)
            );
            assert_eq!(
                effective.get("gamemode").unwrap().as_deref(),
                Some(expected_gamemode)
            );
            assert!(effective.matches_minecraft_1_20_1_startup(&parsed));
        }
    }

    #[test]
    fn enum_text_names_are_case_sensitive_like_minecraft_codecs() {
        let properties = parse_properties(b"difficulty=HARD\ngamemode=CREATIVE\n").unwrap();
        let effective = properties.minecraft_1_20_1_effective_map().unwrap();

        assert_eq!(
            effective.get("difficulty").unwrap().as_deref(),
            Some("easy")
        );
        assert_eq!(
            effective.get("gamemode").unwrap().as_deref(),
            Some("survival")
        );
        assert!(effective.matches_minecraft_1_20_1_startup(&properties));
    }

    #[test]
    fn integer_properties_accept_java_17_bmp_decimal_digits() {
        let properties =
            parse_properties("max-players=٢١\ndifficulty=٣\ngamemode=３\n".as_bytes()).unwrap();
        let effective = properties.minecraft_1_20_1_effective_map().unwrap();

        assert_eq!(effective.get("max-players").unwrap().as_deref(), Some("21"));
        assert_eq!(
            effective.get("difficulty").unwrap().as_deref(),
            Some("hard")
        );
        assert_eq!(
            effective.get("gamemode").unwrap().as_deref(),
            Some("spectator")
        );
        assert!(effective.matches_minecraft_1_20_1_startup(&properties));

        let invalid = parse_properties("max-players=²¹\ndifficulty=𝟛\n".as_bytes()).unwrap();
        let invalid_effective = invalid.minecraft_1_20_1_effective_map().unwrap();
        assert_eq!(
            invalid_effective.get("max-players").unwrap().as_deref(),
            Some("20")
        );
        assert_eq!(
            invalid_effective.get("difficulty").unwrap().as_deref(),
            Some("easy")
        );
    }

    fn utf16(value: &str) -> Vec<u16> {
        value.encode_utf16().collect()
    }

    #[test]
    fn canonical_digest_is_order_independent_and_preserves_utf16_values() {
        let first = parse_properties(b"z=last\na=phase8\\u96ea\n").unwrap();
        let reordered = parse_properties(b"a=phase8\\u96ea\nz=last\n").unwrap();
        let changed = parse_properties(b"a=phase8\\u96ea\nz=changed\n").unwrap();

        assert_eq!(
            first.canonical_digest(),
            "f4d3d9af4b838cab2ebad8a1c7ed7bda39b9c18b80ec2261d892e281611680d1"
        );
        assert_eq!(first.canonical_digest(), reordered.canonical_digest());
        assert_ne!(first.canonical_digest(), changed.canonical_digest());
    }

    #[test]
    fn canonical_digest_matches_the_java_readiness_receipt_contract() {
        let mut properties = parse_properties(b"z=last\na=phase8\\u96ea\n").unwrap();
        properties.minecraft_semantics = Some(MinecraftServerPropertiesSemantics {
            announce_player_achievements: Some(false),
            effective_resource_pack_sha1: utf16("abc"),
        });

        assert_eq!(
            properties.canonical_digest(),
            "7a0cb4489b788158a15039a9fe739d5449537158bf3dcca93b0a2680f0b70841"
        );
    }
}

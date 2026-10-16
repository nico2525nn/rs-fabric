use std::collections::HashMap;

use sha2::{Digest, Sha256};

use crate::bounded_io::read_regular_file;

const MAX_PROPERTIES_BYTES: u64 = 1024 * 1024;

/// Java's properties strings are UTF-16 code-unit sequences, which can include
/// unpaired surrogates. Preserve those values until a caller asks for a Rust
/// string, so an unrelated property cannot prevent reading `level-name`.
#[derive(Clone)]
pub struct JavaProperties {
    values: HashMap<Vec<u16>, Vec<u16>>,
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

    /// Returns whether a later server.properties snapshot still contains every
    /// setting that was present in the launch input. Minecraft
    /// writes its default values back during startup, so additional entries are
    /// expected while the original user supplied settings must stay fixed.
    pub fn preserves(&self, original: &Self) -> bool {
        original
            .values
            .iter()
            .all(|(key, value)| self.values.get(key) == Some(value))
    }

    /// Returns a stable digest of the complete Java properties map. Keys and
    /// values are sorted and encoded as UTF-16 code units so the result matches
    /// the Minecraft JVM's loaded properties even when a value contains an
    /// escaped surrogate pair.
    pub fn canonical_digest(&self) -> String {
        let mut entries = self.values.iter().collect::<Vec<_>>();
        entries.sort_by(|(left, _), (right, _)| left.cmp(right));

        let mut hasher = Sha256::new();
        hasher.update(b"rs-fabric-phase8-loaded-server-properties-v1\0");
        hasher.update((entries.len() as u64).to_le_bytes());
        for (key, value) in entries {
            hash_utf16_field(&mut hasher, key);
            hash_utf16_field(&mut hasher, value);
        }

        let digest = hasher.finalize();
        let mut encoded = String::with_capacity(digest.len() * 2);
        for byte in digest {
            use std::fmt::Write as _;
            write!(encoded, "{byte:02x}").expect("writing to a String cannot fail");
        }
        encoded
    }
}

fn hash_utf16_field(hasher: &mut Sha256, value: &[u16]) {
    hasher.update((value.len() as u64).to_le_bytes());
    for unit in value {
        hasher.update(unit.to_le_bytes());
    }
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
    Ok(JavaProperties { values: properties })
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
    use super::parse_properties;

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
    fn minecraft_startup_defaults_may_be_added_but_original_settings_must_remain() {
        let original = parse_properties(b"online-mode=false\nlevel-name=world\n").unwrap();
        let normalized =
            parse_properties(b"online-mode=false\nlevel-name=world\nview-distance=10\n").unwrap();
        let changed =
            parse_properties(b"online-mode=true\nlevel-name=world\nview-distance=10\n").unwrap();

        assert!(normalized.preserves(&original));
        assert!(!changed.preserves(&original));
    }

    #[test]
    fn canonical_digest_sorts_keys_and_includes_utf16_values() {
        let first = parse_properties(b"z=last\na=phase8\\u96ea\n").unwrap();
        let reordered = parse_properties(b"a=phase8\\u96ea\nz=last\n").unwrap();
        let changed = parse_properties(b"a=phase8\\u96ea\nz=changed\n").unwrap();

        assert_eq!(first.canonical_digest(), reordered.canonical_digest());
        assert_ne!(first.canonical_digest(), changed.canonical_digest());
    }
}

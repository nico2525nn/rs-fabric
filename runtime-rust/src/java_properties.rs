use std::collections::HashMap;

use crate::bounded_io::read_regular_file;

pub(crate) const MAX_PROPERTIES_BYTES: u64 = 1024 * 1024;

/// Java's properties strings are UTF-16 code-unit sequences, which can include
/// unpaired surrogates. Preserve those values until a caller asks for a Rust
/// string, so an unrelated property cannot prevent reading `level-name`.
pub struct JavaProperties {
    values: HashMap<Vec<u16>, Vec<u16>>,
}

impl JavaProperties {
    #[cfg(all(feature = "jvm-callback", target_os = "linux"))]
    pub(crate) fn contains_all(&self, expected: &Self) -> bool {
        expected
            .values
            .iter()
            .all(|(key, value)| self.values.get(key) == Some(value))
    }

    pub fn get(&self, key: &str) -> Result<Option<String>, String> {
        self.values
            .get(&key.encode_utf16().collect::<Vec<_>>())
            .map(|value| {
                String::from_utf16(value)
                    .map_err(|_| format!("property {key:?} contains an unpaired UTF-16 surrogate"))
            })
            .transpose()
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
    #[cfg(all(feature = "jvm-callback", target_os = "linux"))]
    #[test]
    fn m3_handoff_accepts_vanilla_defaults_without_changing_authorized_properties() {
        let authorized =
            super::parse_properties(b"online-mode=false\nserver-port=25565\n").unwrap();
        let normalized = super::parse_properties(
            b"#Minecraft server properties\nserver-port=25565\nonline-mode=false\nenable-status=true\n",
        ).unwrap();
        let changed = super::parse_properties(b"online-mode=true\nserver-port=25565\n").unwrap();
        let missing = super::parse_properties(b"server-port=25565\n").unwrap();
        assert!(normalized.contains_all(&authorized));
        assert!(!changed.contains_all(&authorized));
        assert!(!missing.contains_all(&authorized));
    }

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
}

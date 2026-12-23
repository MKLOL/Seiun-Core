//! Reads text files as people save them: UTF-8, UTF-16 with a byte order mark, or Shift_JIS.

/// Two-byte characters of Windows code page 932. Written by `tools/shift-jis/make.py`.
static CP932: &[u8] = include_bytes!("cp932.bin");

pub(crate) fn decode(bytes: Vec<u8>, utf8_only: bool) -> Option<String> {
    let text = match bytes.get(..2) {
        Some([0xff, 0xfe]) if !utf8_only => utf16(&bytes, u16::from_le_bytes),
        Some([0xfe, 0xff]) if !utf8_only => utf16(&bytes, u16::from_be_bytes),
        _ => match String::from_utf8(bytes) {
            Ok(text) => Some(text),
            Err(_) if utf8_only => None,
            Err(error) => shift_jis(error.as_bytes()),
        },
    }?;
    // Joined files also carry the mark between their parts.
    Some(if text.contains('\u{feff}') {
        text.replace('\u{feff}', "")
    } else {
        text
    })
}

fn utf16(bytes: &[u8], unit: fn([u8; 2]) -> u16) -> Option<String> {
    let units = bytes.chunks_exact(2).map(|pair| unit([pair[0], pair[1]]));
    char::decode_utf16(units).collect::<Result<_, _>>().ok()
}

fn shift_jis(bytes: &[u8]) -> Option<String> {
    let mut text = String::with_capacity(bytes.len() + bytes.len() / 2);
    let mut bytes = bytes.iter().copied();
    while let Some(lead) = bytes.next() {
        text.push(match lead {
            0..=0x7f => lead as char,
            0xa1..=0xdf => char::from_u32(0xff61 + u32::from(lead - 0xa1))?,
            _ => {
                let cell = match bytes.next()? {
                    trail @ 0x40..=0x7e => trail - 0x40,
                    trail @ 0x80..=0xfc => trail - 0x41,
                    _ => return None,
                } as usize;
                let row = match lead {
                    0x81..=0x9f => lead - 0x81,
                    0xe0..=0xef => lead - 0xe0 + 31,
                    0xfa..=0xfc => lead - 0xfa + 47,
                    // Characters that users define themselves. Every platform maps them to the private area.
                    0xf0..=0xf9 => {
                        let index = u32::from(lead - 0xf0) * 188 + cell as u32;
                        text.push(char::from_u32(0xe000 + index)?);
                        continue;
                    }
                    _ => return None,
                } as usize;
                let at = (row * 188 + cell) * 2;
                match u16::from_be_bytes([CP932[at], CP932[at + 1]]) {
                    0 => return None,
                    unit => char::from_u32(unit.into())?,
                }
            }
        });
    }
    Some(text)
}

/// Standard Base64 with padding, as `java.util.Base64` and Foundation write it.
pub(crate) fn base64(text: &str) -> Option<Vec<u8>> {
    let bytes = text.as_bytes();
    if bytes.len() % 4 != 0 {
        return None;
    }
    let padding = bytes
        .iter()
        .rev()
        .take(2)
        .take_while(|b| **b == b'=')
        .count();
    let mut decoded = Vec::with_capacity(bytes.len() / 4 * 3);
    for (index, group) in bytes.chunks_exact(4).enumerate() {
        let missing = if (index + 1) * 4 == bytes.len() {
            padding
        } else {
            0
        };
        let mut value = 0u32;
        for (place, byte) in group.iter().enumerate() {
            let digit = match byte {
                b'A'..=b'Z' => byte - b'A',
                b'a'..=b'z' => byte - b'a' + 26,
                b'0'..=b'9' => byte - b'0' + 52,
                b'+' => 62,
                b'/' => 63,
                b'=' if place >= 4 - missing => 0,
                _ => return None,
            };
            value = value << 6 | u32::from(digit);
        }
        decoded.extend_from_slice(&value.to_be_bytes()[1..4 - missing]);
    }
    Some(decoded)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_each_encoding_and_drops_marks() {
        let text = "日本語 ｶﾅ ① 髙 ～ \\";
        let utf16 = |unit: fn(u16) -> [u8; 2]| {
            "\u{feff}"
                .encode_utf16()
                .chain(text.encode_utf16())
                .flat_map(unit)
                .collect::<Vec<u8>>()
        };
        let shift_jis = b"\x93\xfa\x96\x7b\x8c\xea \xb6\xc5 \x87\x40 \xfb\xfc \x81\x60 \\".to_vec();
        for bytes in [
            text.into(),
            format!("\u{feff}{text}\u{feff}").into(),
            utf16(u16::to_le_bytes),
            utf16(u16::to_be_bytes),
            shift_jis,
        ] {
            assert_eq!(decode(bytes, false).as_deref(), Some(text));
        }
        assert_eq!(
            decode(vec![0xf0, 0x40, 0xf9, 0xfc], false).as_deref(),
            Some("\u{e000}\u{e757}")
        );
    }

    #[test]
    fn refuses_what_no_encoding_explains() {
        for bytes in [
            &b"a\x93"[..],
            b"\x81\x7f",
            b"\x85\x40",
            b"\x80",
            b"\xa0",
            b"\xfd\x40",
            b"\x81\x20",
            b"\xff\xfe\x00\xd8",
        ] {
            assert_eq!(decode(bytes.to_vec(), false), None, "{bytes:?}");
        }
        assert_eq!(decode(b"\x93\xfa".to_vec(), true), None);
    }

    #[test]
    fn base64_is_strict() {
        for (text, bytes) in [
            ("", &b""[..]),
            ("AA==", b"\0"),
            ("AAE=", b"\0\x01"),
            ("/+8A", b"\xff\xef\0"),
        ] {
            assert_eq!(base64(text).as_deref(), Some(bytes));
        }
        for text in ["A", "A===", "=AAA", "AA=A", "AA==AAAA", "A A=", "AAAé"] {
            assert_eq!(base64(text), None, "{text}");
        }
    }
}

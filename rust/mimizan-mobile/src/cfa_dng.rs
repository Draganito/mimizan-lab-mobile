//! A Bayer RAW_SENSOR buffer as one uncompressed CFA DNG.
//!
//! The file is what a desktop converter opens: little-endian, 16-bit,
//! photometric CFA, the 2×2 black tile, the white level, the active area,
//! the as-shot neutral, the colour matrix, and the exposure in an Exif
//! IFD. Android writes it into `Pictures/Mimizan Lab` and reads it back
//! with [`read_cfa_dng`] into the same `RawInput` the capture held.
//! iOS does not use this writer; AVFoundation already hands over a DNG.
//!
//! The host is little-endian, as are the phones. The `tiff` encoder stores
//! integers in the machine's order and records that order in the header,
//! so a big-endian host would describe the bytes honestly and still not
//! match the packed buffer Android keeps. Refuse that host.

use std::borrow::Cow;
use std::collections::HashMap;
use std::fs::File;
use std::io::{BufWriter, Read, Seek, SeekFrom};

use tiff::encoder::colortype::Gray16;
use tiff::encoder::{Rational, SRational, TiffEncoder, TiffValue};
use tiff::tags::{Tag, Type};

use crate::frame::as_shot_from_gains;
use crate::types::{BayerPattern, ExposureInfo, MimizanError, RawInput, RawRect, Result};

const CFA: u16 = 32803;
const DNG_VERSION: u16 = 50706;
const DNG_BACKWARD: u16 = 50707;
const UNIQUE_CAMERA_MODEL: u16 = 50708;
const CFA_PLANE_COLOR: u16 = 50710;
const CFA_LAYOUT: u16 = 50711;
const BLACK_REPEAT: u16 = 50713;
const BLACK_LEVEL: u16 = 50714;
const WHITE_LEVEL: u16 = 50717;
const COLOR_MATRIX_1: u16 = 50721;
const AS_SHOT_NEUTRAL: u16 = 50728;
const CALIBRATION_ILLUMINANT_1: u16 = 50778;
const CFA_REPEAT: u16 = 33421;
const CFA_PATTERN: u16 = 33422;
const ACTIVE_AREA: u16 = 50829;
const EXIF_IFD: u16 = 34665;
const EXPOSURE_TIME: u16 = 33434;
const F_NUMBER: u16 = 33437;
const ISO: u16 = 34855;
const DATE_TIME_ORIGINAL: u16 = 36867;
const OFFSET_TIME: u16 = 36880;
const OFFSET_TIME_ORIGINAL: u16 = 36881;
const FOCAL_LENGTH: u16 = 37386;
const SUB_SEC_ORIGINAL: u16 = 37521;
const LENS_MODEL: u16 = 42036;

const DENOM: i32 = 1_000_000;

struct Rationals(Vec<Rational>);

impl TiffValue for Rationals {
    const BYTE_LEN: u8 = 8;
    const FIELD_TYPE: Type = Type::RATIONAL;

    fn count(&self) -> usize {
        self.0.len()
    }

    fn data(&self) -> Cow<'_, [u8]> {
        let mut out = Vec::with_capacity(8 * self.0.len());
        for r in &self.0 {
            out.extend_from_slice(&r.n.to_ne_bytes());
            out.extend_from_slice(&r.d.to_ne_bytes());
        }
        Cow::Owned(out)
    }
}

struct Shorts(Vec<u16>);

impl TiffValue for Shorts {
    const BYTE_LEN: u8 = 2;
    const FIELD_TYPE: Type = Type::SHORT;

    fn count(&self) -> usize {
        self.0.len()
    }

    fn data(&self) -> Cow<'_, [u8]> {
        let mut out = Vec::with_capacity(2 * self.0.len());
        for n in &self.0 {
            out.extend_from_slice(&n.to_ne_bytes());
        }
        Cow::Owned(out)
    }
}

struct SRationals(Vec<SRational>);

impl TiffValue for SRationals {
    const BYTE_LEN: u8 = 8;
    const FIELD_TYPE: Type = Type::SRATIONAL;

    fn count(&self) -> usize {
        self.0.len()
    }

    fn data(&self) -> Cow<'_, [u8]> {
        let mut out = Vec::with_capacity(8 * self.0.len());
        for r in &self.0 {
            out.extend_from_slice(&r.n.to_ne_bytes());
            out.extend_from_slice(&r.d.to_ne_bytes());
        }
        Cow::Owned(out)
    }
}

fn rational(v: f64) -> Rational {
    Rational { n: (v.max(0.0) * f64::from(DENOM)).round() as u32, d: DENOM as u32 }
}

fn srational(v: f64) -> SRational {
    SRational { n: (v * f64::from(DENOM)).round() as i32, d: DENOM }
}

/// TIFF ASCII, even length including the NUL the encoder adds, accents
/// replaced: the same rule as the linear DNG writer.
fn ascii_even(s: &str) -> Cow<'_, str> {
    let clean = if s.is_ascii() && !s.bytes().any(|b| b == 0) {
        Cow::Borrowed(s)
    } else {
        Cow::Owned(s.chars().filter(|&c| c != '\0').map(|c| if c.is_ascii() { c } else { '?' }).collect())
    };
    if (clean.len() + 1).is_multiple_of(2) {
        clean
    } else {
        Cow::Owned(format!("{clean} "))
    }
}

fn cfa_bytes(p: BayerPattern) -> [u8; 4] {
    match p {
        BayerPattern::Rggb => [0, 1, 1, 2],
        BayerPattern::Grbg => [1, 0, 2, 1],
        BayerPattern::Gbrg => [1, 2, 0, 1],
        BayerPattern::Bggr => [2, 1, 1, 0],
    }
}

fn pattern_of(bytes: &[u8]) -> Result<BayerPattern> {
    match bytes {
        [0, 1, 1, 2] => Ok(BayerPattern::Rggb),
        [1, 0, 2, 1] => Ok(BayerPattern::Grbg),
        [1, 2, 0, 1] => Ok(BayerPattern::Gbrg),
        [2, 1, 1, 0] => Ok(BayerPattern::Bggr),
        other => {
            Err(MimizanError::Unsupported { msg: format!("CFA pattern {other:?} is not a 2x2 Bayer tile") })
        }
    }
}

fn samples_of(input: &RawInput) -> Result<Vec<u16>> {
    let n = (input.width as usize).checked_mul(input.height as usize).ok_or_else(|| {
        MimizanError::Invalid { msg: format!("frame {}x{} overflows", input.width, input.height) }
    })?;
    if input.data.len() != n * 2 {
        return Err(MimizanError::Invalid {
            msg: format!("data has {} bytes, expected {}x{}x2", input.data.len(), input.width, input.height),
        });
    }
    Ok(input.data.as_chunks::<2>().0.iter().map(|p| u16::from_le_bytes(*p)).collect())
}

fn exposure_rational(ns: u64) -> (u32, u32) {
    if ns == 0 {
        return (0, 1);
    }
    if ns >= 1_000_000_000 {
        let ms = ns / 1_000_000;
        return (ms.min(u32::MAX as u64) as u32, 1000);
    }
    let d = (1e9 / ns as f64).round().max(1.0);
    (1, d.min(u32::MAX as f64) as u32)
}

/// Unix seconds, any sign, to a civil date. Howard Hinnant's algorithm.
fn civil(unix_secs: i64) -> (i32, u32, u32, u32, u32, u32) {
    let tod = unix_secs.rem_euclid(86_400) as u32;
    let (hh, mm, ss) = (tod / 3600, (tod % 3600) / 60, tod % 60);
    let z = unix_secs.div_euclid(86_400) + 719_468;
    let era = z.div_euclid(146_097);
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = (if mp < 10 { mp + 3 } else { mp - 9 }) as u32;
    let y = (if m <= 2 { y + 1 } else { y }) as i32;
    (y, m, d, hh, mm, ss)
}

fn exif_datetime(epoch_ms: i64, offset_minutes: i32) -> (String, String, String) {
    let local = epoch_ms.div_euclid(1000) + offset_minutes as i64 * 60;
    let (y, m, d, hh, mm, ss) = civil(local);
    let sub = epoch_ms.rem_euclid(1000) as u32;
    let off = offset_minutes.abs();
    let sign = if offset_minutes < 0 { '-' } else { '+' };
    (
        format!("{y:04}:{m:02}:{d:02} {hh:02}:{mm:02}:{ss:02}"),
        format!("{sub:03}"),
        format!("{sign}{:02}:{:02}", off / 60, off % 60),
    )
}

/// Write `input` as a CFA DNG at `path`.
///
/// `illuminant` is the EXIF LightSource code of `xyz_to_cam` (21 is D65);
/// 0 omits the tag. `captured_at_ms` is the shutter instant; with
/// `offset_minutes` it becomes `DateTimeOriginal` and `OffsetTime`.
/// A zero instant omits the clock.
#[uniffi::export]
pub fn write_cfa_dng(
    path: String,
    input: RawInput,
    illuminant: u16,
    captured_at_ms: i64,
    offset_minutes: i32,
) -> Result<()> {
    if cfg!(target_endian = "big") {
        return Err(MimizanError::Unsupported {
            msg: "the CFA DNG writer runs on a little-endian host".into(),
        });
    }
    if input.width < 2 || input.height < 2 {
        return Err(MimizanError::Invalid {
            msg: format!("frame {}x{} is too small", input.width, input.height),
        });
    }
    let samples = samples_of(&input)?;
    let file = File::create(&path).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
    let mut enc =
        TiffEncoder::new(BufWriter::new(file)).map_err(|e| MimizanError::Io { msg: e.to_string() })?;

    let clock = (captured_at_ms != 0).then(|| exif_datetime(captured_at_ms, offset_minutes));
    let exif_at = {
        let mut exif = enc.extra_directory().map_err(|e| MimizanError::Io { msg: e.to_string() })?;
        if let Some(info) = &input.exposure {
            if let Some(ns) = info.exposure_ns {
                let (n, d) = exposure_rational(ns);
                exif.write_tag(Tag::Unknown(EXPOSURE_TIME), Rational { n, d }).map_err(io_err)?;
            }
            if let Some(f) = info.f_number {
                exif.write_tag(Tag::Unknown(F_NUMBER), rational(f)).map_err(io_err)?;
            }
            if let Some(iso) = info.iso {
                exif.write_tag(Tag::Unknown(ISO), iso as u16).map_err(io_err)?;
            }
            if let Some(mm) = info.focal_mm {
                exif.write_tag(Tag::Unknown(FOCAL_LENGTH), rational(mm)).map_err(io_err)?;
            }
            if let Some(lens) = info.lens.as_deref().filter(|s| !s.is_empty()) {
                exif.write_tag(Tag::Unknown(LENS_MODEL), &*ascii_even(lens)).map_err(io_err)?;
            }
        }
        if let Some((date, sub, off)) = &clock {
            exif.write_tag(Tag::Unknown(DATE_TIME_ORIGINAL), &*ascii_even(date)).map_err(io_err)?;
            exif.write_tag(Tag::Unknown(SUB_SEC_ORIGINAL), &*ascii_even(sub)).map_err(io_err)?;
            exif.write_tag(Tag::Unknown(OFFSET_TIME), &*ascii_even(off)).map_err(io_err)?;
            exif.write_tag(Tag::Unknown(OFFSET_TIME_ORIGINAL), &*ascii_even(off)).map_err(io_err)?;
        }
        exif.finish_with_offsets().map_err(io_err)?.offset
    };

    let mut img = enc.new_image::<Gray16>(input.width, input.height).map_err(io_err)?;
    img.rows_per_strip(input.height).map_err(io_err)?;
    {
        let d = img.encoder();
        d.write_tag(Tag::PhotometricInterpretation, CFA).map_err(io_err)?;
        d.write_tag(Tag::NewSubfileType, 0u32).map_err(io_err)?;
        d.write_tag(Tag::Orientation, orientation_tag(input.orientation)).map_err(io_err)?;
        d.write_tag(Tag::SamplesPerPixel, 1u16).map_err(io_err)?;
        d.write_tag(Tag::PlanarConfiguration, 1u16).map_err(io_err)?;
        d.write_tag(Tag::Make, &*ascii_even(&input.make)).map_err(io_err)?;
        d.write_tag(Tag::Model, &*ascii_even(&input.model)).map_err(io_err)?;
        d.write_tag(Tag::Software, &*ascii_even(concat!("Mimizan Lab ", env!("CARGO_PKG_VERSION"))))
            .map_err(io_err)?;
        if let Some((date, _, _)) = &clock {
            d.write_tag(Tag::DateTime, &*ascii_even(date)).map_err(io_err)?;
        }
        let unique = format!("{} {}", input.make.trim(), input.model.trim());
        d.write_tag(Tag::Unknown(UNIQUE_CAMERA_MODEL), &*ascii_even(unique.trim())).map_err(io_err)?;
        d.write_tag(Tag::Unknown(DNG_VERSION), &[1u8, 4, 0, 0][..]).map_err(io_err)?;
        d.write_tag(Tag::Unknown(DNG_BACKWARD), &[1u8, 1, 0, 0][..]).map_err(io_err)?;
        d.write_tag(Tag::Unknown(CFA_REPEAT), Shorts(vec![2, 2])).map_err(io_err)?;
        d.write_tag(Tag::Unknown(CFA_PATTERN), &cfa_bytes(input.pattern)[..]).map_err(io_err)?;
        d.write_tag(Tag::Unknown(CFA_PLANE_COLOR), &[0u8, 1, 2][..]).map_err(io_err)?;
        d.write_tag(Tag::Unknown(CFA_LAYOUT), 1u16).map_err(io_err)?;
        let black = black_tile(&input)?;
        d.write_tag(Tag::Unknown(BLACK_REPEAT), Shorts(vec![2, 2])).map_err(io_err)?;
        d.write_tag(Tag::Unknown(BLACK_LEVEL), Rationals(black.iter().copied().map(rational).collect()))
            .map_err(io_err)?;
        d.write_tag(Tag::Unknown(WHITE_LEVEL), white_tag(input.white_level)?).map_err(io_err)?;
        if let Some(c) = &input.crop {
            let (x, y, w, h) = (c.x, c.y, c.width, c.height);
            d.write_tag(Tag::Unknown(ACTIVE_AREA), &[y, x, y + h, x + w][..]).map_err(io_err)?;
        }
        if let Some(g) = &input.wb_gains {
            let m = as_shot_from_gains(g)?;
            // The neutral is the raw value of a white patch: inverse multipliers, G = 1.
            let n = [1.0 / m[0], 1.0 / m[1], 1.0 / m[2]];
            d.write_tag(Tag::Unknown(AS_SHOT_NEUTRAL), Rationals(n.into_iter().map(rational).collect()))
                .map_err(io_err)?;
        }
        if let Some(m) = &input.xyz_to_cam {
            if m.len() != 9 {
                return Err(MimizanError::Invalid { msg: "xyz_to_cam needs 9 values".into() });
            }
            d.write_tag(Tag::Unknown(COLOR_MATRIX_1), SRationals(m.iter().copied().map(srational).collect()))
                .map_err(io_err)?;
            if illuminant != 0 {
                d.write_tag(Tag::Unknown(CALIBRATION_ILLUMINANT_1), illuminant).map_err(io_err)?;
            }
        }
        d.write_tag(Tag::Unknown(EXIF_IFD), exif_at).map_err(io_err)?;
    }
    img.write_data(&samples).map_err(io_err)?;
    Ok(())
}

fn orientation_tag(o: u32) -> u16 {
    if (1..=8).contains(&o) {
        o as u16
    } else {
        1
    }
}

fn black_tile(input: &RawInput) -> Result<[f64; 4]> {
    match input.black_tile.as_slice() {
        [b] => Ok([*b; 4]),
        [a, b, c, d] => Ok([*a, *b, *c, *d]),
        other => {
            Err(MimizanError::Invalid { msg: format!("black_tile needs 1 or 4 values, got {}", other.len()) })
        }
    }
}

fn white_tag(white: f64) -> Result<u32> {
    if white <= 0.0 || !white.is_finite() || white > u32::MAX as f64 || white.fract() != 0.0 {
        return Err(MimizanError::Invalid { msg: format!("white level {white} is not a positive integer") });
    }
    Ok(white as u32)
}

fn io_err(e: tiff::TiffError) -> MimizanError {
    MimizanError::Io { msg: e.to_string() }
}

/// Read a DNG this crate wrote back into a `RawInput`. The balance comes
/// back as three multipliers (G = 1), which is what four Camera2 gains
/// already become inside the pipeline.
///
/// The `tiff` decoder refuses photometric CFA, so the IFD is read here.
/// The file is the one [`write_cfa_dng`] just wrote: little-endian, classic
/// TIFF, uncompressed 16-bit strips.
#[uniffi::export]
pub fn read_cfa_dng(path: String) -> Result<RawInput> {
    let mut file = File::open(&path).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
    let ifd_at = tiff_header(&mut file)?;
    let ifd = read_ifd(&mut file, ifd_at)?;
    let photo = short(&ifd, 262).unwrap_or(0);
    if photo != CFA {
        return Err(MimizanError::Unsupported { msg: format!("photometric {photo} is not CFA") });
    }
    let width = long(&ifd, 256)?;
    let height = long(&ifd, 257)?;
    let pattern = pattern_of(&bytes_of(&ifd, CFA_PATTERN)?)?;
    let black = rationals(&ifd, BLACK_LEVEL)?;
    let black_tile = match black.as_slice() {
        [b] => vec![*b; 4],
        [a, b, c, d] => vec![*a, *b, *c, *d],
        other => {
            return Err(MimizanError::Unsupported { msg: format!("black level has {} values", other.len()) })
        }
    };
    let white_level = *rationals_or_longs(&ifd, WHITE_LEVEL)?
        .first()
        .ok_or_else(|| MimizanError::Unsupported { msg: "white level is empty".into() })?;
    let orientation = short(&ifd, 274).unwrap_or(1) as u32;
    let make = ascii(&ifd, 271);
    let model = ascii(&ifd, 272);
    let crop = active_of(&ifd, width, height)?;
    let wb_gains = rationals(&ifd, AS_SHOT_NEUTRAL).ok().and_then(|n| {
        if n.len() < 3 || n.iter().any(|v| *v <= 0.0) {
            None
        } else {
            Some(vec![n[1] / n[0], 1.0, n[1] / n[2]])
        }
    });
    let xyz_to_cam =
        signed_rationals(&ifd, COLOR_MATRIX_1).ok().filter(|m| m.len() >= 9).map(|m| m[..9].to_vec());
    let exposure = exif_of(&mut file, &ifd)?;
    let px = strips(&mut file, &ifd, width, height)?;
    let mut data = Vec::with_capacity(px.len() * 2);
    for s in px {
        data.extend_from_slice(&s.to_le_bytes());
    }
    Ok(RawInput {
        make,
        model,
        width,
        height,
        pattern,
        black_tile,
        white_level,
        crop,
        orientation,
        wb_gains,
        xyz_to_cam,
        exposure: Some(exposure),
        data,
    })
}

fn tiff_header(f: &mut File) -> Result<u64> {
    let mut magic = [0u8; 8];
    f.read_exact(&mut magic).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
    if &magic[..2] != b"II" || u16::from_le_bytes([magic[2], magic[3]]) != 42 {
        return Err(MimizanError::Unsupported { msg: "not a little-endian classic TIFF".into() });
    }
    Ok(u32::from_le_bytes(magic[4..8].try_into().unwrap()) as u64)
}

fn read_ifd(f: &mut File, offset: u64) -> Result<HashMap<u16, (u16, Vec<u8>)>> {
    f.seek(SeekFrom::Start(offset)).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
    let n = read_u16(f)?;
    let mut raw = Vec::with_capacity(n as usize);
    for _ in 0..n {
        let tag = read_u16(f)?;
        let typ = read_u16(f)?;
        let count = read_u32(f)? as usize;
        let mut slot = [0u8; 4];
        f.read_exact(&mut slot).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
        raw.push((tag, typ, count, slot));
    }
    let mut out = HashMap::new();
    for (tag, typ, count, slot) in raw {
        let unit: usize = match typ {
            1 | 2 | 6 | 7 => 1,
            3 | 8 => 2,
            4 | 9 | 11 => 4,
            5 | 10 | 12 => 8,
            other => return Err(MimizanError::Unsupported { msg: format!("TIFF type {other}") }),
        };
        let size = unit
            .checked_mul(count)
            .ok_or_else(|| MimizanError::Invalid { msg: "tag size overflows".into() })?;
        let data = if size <= 4 {
            slot[..size].to_vec()
        } else {
            let off = u32::from_le_bytes(slot) as u64;
            let pos = f.stream_position().map_err(|e| MimizanError::Io { msg: e.to_string() })?;
            f.seek(SeekFrom::Start(off)).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
            let mut buf = vec![0u8; size];
            f.read_exact(&mut buf).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
            f.seek(SeekFrom::Start(pos)).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
            buf
        };
        out.insert(tag, (typ, data));
    }
    Ok(out)
}

fn read_u16(f: &mut File) -> Result<u16> {
    let mut b = [0u8; 2];
    f.read_exact(&mut b).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
    Ok(u16::from_le_bytes(b))
}

fn read_u32(f: &mut File) -> Result<u32> {
    let mut b = [0u8; 4];
    f.read_exact(&mut b).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
    Ok(u32::from_le_bytes(b))
}

fn entry(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<&(u16, Vec<u8>)> {
    ifd.get(&tag).ok_or_else(|| MimizanError::Invalid { msg: format!("missing TIFF tag {tag}") })
}

fn shorts(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<Vec<u16>> {
    let (_, data) = entry(ifd, tag)?;
    Ok(data.as_chunks::<2>().0.iter().map(|p| u16::from_le_bytes(*p)).collect())
}

fn short(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Option<u16> {
    shorts(ifd, tag).ok()?.into_iter().next()
}

fn longs(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<Vec<u32>> {
    let (typ, data) = entry(ifd, tag)?;
    if *typ == 3 {
        return Ok(shorts(ifd, tag)?.into_iter().map(u32::from).collect());
    }
    Ok(data.as_chunks::<4>().0.iter().map(|p| u32::from_le_bytes(*p)).collect())
}

fn long(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<u32> {
    longs(ifd, tag)?
        .into_iter()
        .next()
        .ok_or_else(|| MimizanError::Invalid { msg: format!("empty tag {tag}") })
}

fn rationals(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<Vec<f64>> {
    let (_, data) = entry(ifd, tag)?;
    Ok(data
        .as_chunks::<8>()
        .0
        .iter()
        .map(|p| {
            let n = u32::from_le_bytes([p[0], p[1], p[2], p[3]]) as f64;
            let d = u32::from_le_bytes([p[4], p[5], p[6], p[7]]) as f64;
            if d == 0.0 {
                0.0
            } else {
                n / d
            }
        })
        .collect())
}

fn rationals_or_longs(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<Vec<f64>> {
    let (typ, _) = entry(ifd, tag)?;
    if *typ == 5 {
        rationals(ifd, tag)
    } else {
        Ok(longs(ifd, tag)?.into_iter().map(|n| n as f64).collect())
    }
}

fn signed_rationals(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<Vec<f64>> {
    let (_, data) = entry(ifd, tag)?;
    Ok(data
        .as_chunks::<8>()
        .0
        .iter()
        .map(|p| {
            let n = i32::from_le_bytes([p[0], p[1], p[2], p[3]]) as f64;
            let d = i32::from_le_bytes([p[4], p[5], p[6], p[7]]) as f64;
            if d == 0.0 {
                0.0
            } else {
                n / d
            }
        })
        .collect())
}

fn bytes_of(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> Result<Vec<u8>> {
    Ok(entry(ifd, tag)?.1.clone())
}

fn ascii(ifd: &HashMap<u16, (u16, Vec<u8>)>, tag: u16) -> String {
    let Ok((_, data)) = entry(ifd, tag) else { return String::new() };
    String::from_utf8_lossy(data).trim_matches(|c: char| c == '\0' || c.is_whitespace()).to_string()
}

fn active_of(ifd: &HashMap<u16, (u16, Vec<u8>)>, width: u32, height: u32) -> Result<Option<RawRect>> {
    if !ifd.contains_key(&ACTIVE_AREA) {
        return Ok(None);
    }
    let a = longs(ifd, ACTIVE_AREA)?;
    if a.len() != 4 {
        return Err(MimizanError::Unsupported { msg: format!("ActiveArea has {} values", a.len()) });
    }
    let (top, left, bottom, right) = (a[0], a[1], a[2], a[3]);
    if bottom <= top || right <= left || right > width || bottom > height {
        return Err(MimizanError::Invalid { msg: format!("ActiveArea {a:?} does not fit {width}x{height}") });
    }
    let rect = RawRect { x: left, y: top, width: right - left, height: bottom - top };
    if rect.x == 0 && rect.y == 0 && rect.width == width && rect.height == height {
        return Ok(None);
    }
    Ok(Some(rect))
}

fn exif_of(f: &mut File, ifd: &HashMap<u16, (u16, Vec<u8>)>) -> Result<ExposureInfo> {
    let Ok(off) = long(ifd, EXIF_IFD) else { return Ok(ExposureInfo::default()) };
    let ex = read_ifd(f, off as u64)?;
    let num = |tag: u16| -> Option<f64> {
        rationals(&ex, tag)
            .ok()
            .and_then(|v| v.into_iter().next())
            .or_else(|| longs(&ex, tag).ok().and_then(|v| v.into_iter().next().map(|n| n as f64)))
    };
    Ok(ExposureInfo {
        iso: num(ISO).map(|v| v.round() as u32),
        exposure_ns: num(EXPOSURE_TIME).map(|sec| (sec * 1e9).round().max(0.0) as u64),
        f_number: num(F_NUMBER),
        focal_mm: num(FOCAL_LENGTH),
        lens: {
            let s = ascii(&ex, LENS_MODEL);
            (!s.is_empty()).then_some(s)
        },
    })
}

fn strips(f: &mut File, ifd: &HashMap<u16, (u16, Vec<u8>)>, width: u32, height: u32) -> Result<Vec<u16>> {
    let offs = longs(ifd, 273)?;
    let counts = longs(ifd, 279)?;
    if offs.len() != counts.len() {
        return Err(MimizanError::Invalid { msg: "strip offsets and byte counts differ".into() });
    }
    let mut bytes = Vec::new();
    for (off, n) in offs.into_iter().zip(counts) {
        f.seek(SeekFrom::Start(off as u64)).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
        let mut buf = vec![0u8; n as usize];
        f.read_exact(&mut buf).map_err(|e| MimizanError::Io { msg: e.to_string() })?;
        bytes.extend(buf);
    }
    let px: Vec<u16> = bytes.as_chunks::<2>().0.iter().map(|p| u16::from_le_bytes(*p)).collect();
    if px.len() != width as usize * height as usize {
        return Err(MimizanError::Invalid {
            msg: format!("samples {} do not match {width}x{height}", px.len()),
        });
    }
    Ok(px)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::frame::as_shot_from_gains;

    fn sample(w: u32, h: u32) -> RawInput {
        let mut data = Vec::new();
        for y in 0..h {
            for x in 0..w {
                let v = (1000 + x + 3 * y) as u16;
                data.extend_from_slice(&v.to_le_bytes());
            }
        }
        RawInput {
            make: "Google".into(),
            model: "Pixel 9".into(),
            width: w,
            height: h,
            pattern: BayerPattern::Rggb,
            black_tile: vec![64.0, 80.0, 48.0, 96.0],
            white_level: 4095.0,
            crop: Some(RawRect { x: 2, y: 4, width: w - 4, height: h - 6 }),
            orientation: 6,
            wb_gains: Some(vec![2.0, 1.0, 1.0, 1.5]),
            xyz_to_cam: Some(vec![1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0]),
            exposure: Some(ExposureInfo {
                iso: Some(100),
                exposure_ns: Some(8_000_000),
                f_number: Some(1.8),
                focal_mm: Some(24.0),
                lens: Some("Pixel 9 back".into()),
            }),
            data,
        }
    }

    #[test]
    fn round_trip_keeps_the_samples_and_the_balance() {
        let dir = std::env::temp_dir().join(format!("mimizan-cfa-dng-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("frame.dng");
        let input = sample(32, 24);
        // Epoch 0 at UTC+1 is 1970-01-01 01:00:00 local.
        write_cfa_dng(path.to_string_lossy().into_owned(), input.clone(), 21, 1, 60).unwrap();
        let header = std::fs::read(&path).unwrap();
        assert_eq!(&header[..2], b"II", "little-endian TIFF");

        let back = read_cfa_dng(path.to_string_lossy().into_owned()).unwrap();
        assert_eq!(back.data, input.data);
        assert_eq!(back.pattern, BayerPattern::Rggb);
        assert_eq!(back.orientation, 6);
        assert_eq!(back.make, "Google");
        assert_eq!(back.model, "Pixel 9");
        assert_eq!(back.white_level, 4095.0);
        assert_eq!(back.crop, input.crop);
        for (a, b) in back.black_tile.iter().zip(&input.black_tile) {
            assert!((a - b).abs() < 1e-4, "{a} vs {b}");
        }
        let want = as_shot_from_gains(input.wb_gains.as_deref().unwrap()).unwrap();
        let got = as_shot_from_gains(back.wb_gains.as_deref().unwrap()).unwrap();
        for (a, b) in got.iter().zip(want) {
            assert!((a - b).abs() < 1e-5, "balance {got:?} vs {want:?}");
        }
        let m = back.xyz_to_cam.unwrap();
        assert!((m[0] - 1.0).abs() < 1e-5 && m[4] == 1.0);
        let exp = back.exposure.unwrap();
        assert_eq!(exp.iso, Some(100));
        assert_eq!(exp.exposure_ns, Some(8_000_000));
        assert!((exp.f_number.unwrap() - 1.8).abs() < 1e-4);
        assert!((exp.focal_mm.unwrap() - 24.0).abs() < 1e-4);
        assert_eq!(exp.lens.as_deref(), Some("Pixel 9 back"));

        let mut file = File::open(&path).unwrap();
        let at = tiff_header(&mut file).unwrap();
        let ifd = read_ifd(&mut file, at).unwrap();
        assert_eq!(ascii(&ifd, 306), "1970:01:01 01:00:00");
    }

    #[test]
    fn civil_epoch_and_a_negative_offset() {
        let (y, m, d, hh, mm, ss) = civil(0);
        assert_eq!((y, m, d, hh, mm, ss), (1970, 1, 1, 0, 0, 0));
        let (date, _, off) = exif_datetime(0, -60);
        assert_eq!(date, "1969:12:31 23:00:00");
        assert_eq!(off, "-01:00");
    }
}

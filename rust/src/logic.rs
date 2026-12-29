// logic.rs — pure logic helpers for the Android video player (no dependencies).

// ---------------------------------------------------------------------------
// Codec friendly names
// ---------------------------------------------------------------------------

/// Returns a human-readable, codec "friendly" name for a given (mime, codecs)
/// pair. Falls back to "Video"/"Audio" when unknown.
pub fn codec_friendly(mime: &str, codecs: &str) -> String {
    if mime.is_empty() { return "?".into(); }
    let m = mime.to_lowercase();
    let c = codecs.to_lowercase();
    let s = |v: &str| v.to_string();
    match m.as_str() {
        "video/avc" => if c.starts_with("avc1.6e") || c.starts_with("avc3.6e") {
            s("H.264 Hi10P (10-bit)") } else { s("H.264 (AVC)") },
        "video/hevc" => if c.starts_with("hvc1.2") || c.starts_with("hev1.2") {
            s("HEVC 10-bit (H.265 Main10)") } else { s("HEVC (H.265)") },
        "video/mp4v-es" => s("MPEG-4 ASP (DivX/Xvid)"),
        "video/mpeg2" => s("MPEG-2"),
        "video/mpeg" => s("MPEG-1/2"),
        "video/vc1" => s("VC-1"),
        "video/av01" => s("AV1"),
        "video/x-vnd.on2.vp9" => {
            let p: Vec<&str> = c.split('.').collect();
            if p.len() >= 4 && p[0] == "vp09" {
                if let (Ok(pr), Ok(d)) = (p[1].parse::<i32>(), p[3].parse::<i32>()) {
                    return format!("VP9 Profile {pr} ({d}-bit)");
                }
            }
            s("VP9")
        }
        "video/x-vnd.on2.vp8" => s("VP8"),
        "video/dolby-vision" => s("Dolby Vision"),
        "video/h263" => s("H.263"),
        "video/mjpeg" => s("MJPEG"),
        "audio/vnd.dts" => s("DTS"),
        "audio/vnd.dts.hd" => s("DTS-HD"),
        "audio/vnd.dts.hd;profile=lbr" => s("DTS Express"),
        "audio/vnd.dolby.mlp" | "audio/true-hd" => s("Dolby TrueHD"),
        "audio/ac3" => s("Dolby Digital (AC3)"),
        "audio/eac3" => s("Dolby Digital Plus (E-AC3)"),
        "audio/eac3-joc" => s("Dolby Atmos (E-AC3 JOC)"),
        "audio/flac" | "audio/x-flac" => s("FLAC"),
        "audio/opus" => s("Opus"),
        "audio/vorbis" => s("Vorbis"),
        "audio/mp4a-latm" => s("AAC"),
        "audio/mpeg" => s("MP3"),
        "audio/alac" => s("ALAC"),
        "audio/amr-nb" => s("AMR-NB"),
        "audio/amr-wb" => s("AMR-WB"),
        "audio/raw" => s("PCM"),
        "audio/g711-alaw" => s("PCM A-law"),
        "audio/g711-mlaw" => s("PCM mu-law"),
        _ => if m.starts_with("video/") { format!("Video {mime}") }
             else if m.starts_with("audio/") { format!("Audio {mime}") }
             else { mime.to_string() },
    }
}

pub fn container_name(path: &str) -> String {
    if path.is_empty() { return "?".into(); }
    let n = path.to_lowercase();
    let ext = n.rsplit('.').next().filter(|_| n.contains('.')).unwrap_or("");
    match ext {
        "mkv" => "MKV (Matroska)", "mp4" | "m4v" => "MP4", "mov" => "MOV (QuickTime)",
        "avi" => "AVI", "webm" => "WebM", "ts" | "m2ts" | "mts" => "MPEG-TS",
        "mp3" => "MP3", "flac" => "FLAC", "m4a" => "M4A (MP4 audio)",
        "ogg" | "oga" => "Ogg", "opus" => "Opus (Ogg)", "wav" => "WAV",
        "aac" => "AAC (ADTS)", "wma" => "WMA", "wmv" => "WMV (ASF)",
        "flv" => "FLV", "3gp" => "3GP",
        "" => "?", other => return other.to_uppercase(),
    }.to_string()
}

// ---------------------------------------------------------------------------
// Media kind from mime
// ---------------------------------------------------------------------------

pub fn media_kind(mime: &str) -> i32 {
    let m = mime.to_ascii_lowercase();
    if m.starts_with("video/") {
        return 1;
    }
    if m.starts_with("audio/") {
        return 2;
    }
    if m.starts_with("text/") || m.contains("subtitle") || m.contains("pgs") || m.contains("vobsub") {
        return 3;
    }
    0
}

// ---------------------------------------------------------------------------
// Subtitle cleaning (ASS/SSA/SRT-ish text)
// ---------------------------------------------------------------------------

pub fn clean_subtitle(text: &str) -> String {
    let mut out = String::new();
    for raw_line in text.lines() {
        let mut line = raw_line.to_string();

        // Remove ASS drawing blocks {\p1}...{\p0} (and \p2, etc.).
        line = strip_drawing_blocks(&line);

        // Remove bare \p1 ... \p0 drawing toggles not wrapped in braces.
        line = strip_bare_drawing(&line);

        // Remove override tags {...}
        line = strip_override_blocks(&line);

        // Replace \N and \n with newline, \h with space (within braces already gone).
        line = line
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ");

        // Trim whitespace per resulting sub-line, drop empty / pure drawing.
        let mut kept: Vec<String> = Vec::new();
        for sub in line.split('\n') {
            let s = sub.trim().to_string();
            if s.is_empty() {
                continue;
            }
            if is_drawing_line(&s) {
                continue;
            }
            kept.push(s);
        }
        if kept.is_empty() {
            continue;
        }
        if !out.is_empty() {
            out.push('\n');
        }
        out.push_str(&kept.join("\n"));
    }
    out
}

fn strip_override_blocks(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut depth: i32 = 0;
    for ch in s.chars() {
        match ch {
            '{' => {
                depth += 1;
            }
            '}' => {
                if depth > 0 {
                    depth -= 1;
                } else {
                    out.push(ch);
                }
            }
            _ => {
                if depth == 0 {
                    out.push(ch);
                }
            }
        }
    }
    out
}

fn strip_drawing_blocks(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let bytes: Vec<char> = s.chars().collect();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == '{' {
            // find matching '}'
            let mut j = i + 1;
            while j < bytes.len() && bytes[j] != '}' {
                j += 1;
            }
            let block: String = bytes[i..j.min(bytes.len())].iter().collect();
            let lower = block.to_ascii_lowercase();
            let is_p1 = lower.contains("\\p1") || lower.contains("\\p2")
                || lower.contains("\\p3") || lower.contains("\\p4")
                || lower.contains("\\p5") || lower.contains("\\p6")
                || lower.contains("\\p7") || lower.contains("\\p8")
                || lower.contains("\\p9");
            let is_p0 = lower.contains("\\p0");
            if is_p1 {
                // Skip until we encounter a matching {\p0} block.
                let mut k = if j < bytes.len() { j + 1 } else { bytes.len() };
                while k < bytes.len() {
                    if bytes[k] == '{' {
                        let mut m = k + 1;
                        while m < bytes.len() && bytes[m] != '}' {
                            m += 1;
                        }
                        let inner: String = bytes[k..m.min(bytes.len())].iter().collect();
                        if inner.to_ascii_lowercase().contains("\\p0") {
                            k = if m < bytes.len() { m + 1 } else { bytes.len() };
                            break;
                        }
                    }
                    k += 1;
                }
                i = k;
                continue;
            }
            if is_p0 {
                // Drop the \p0 block itself.
                i = if j < bytes.len() { j + 1 } else { bytes.len() };
                continue;
            }
            // keep block as-is (will be stripped later by override pass)
            while i <= j && i < bytes.len() {
                out.push(bytes[i]);
                i += 1;
            }
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    out
}

fn strip_bare_drawing(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let chars: Vec<char> = s.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        if chars[i] == '\\' && i + 2 < chars.len() {
            let next = chars[i + 1];
            let digit = chars[i + 2];
            if (next == 'p' || next == 'P') && digit.is_ascii_digit() {
                let n = digit.to_digit(10).unwrap_or(0);
                if n == 0 {
                    i += 3;
                    continue;
                } else {
                    // Skip drawing data until next bare \p0
                    i += 3;
                    while i < chars.len() {
                        if chars[i] == '\\' && i + 2 < chars.len() {
                            let nx = chars[i + 1];
                            let dg = chars[i + 2];
                            if (nx == 'p' || nx == 'P') && dg == '0' {
                                i += 3;
                                break;
                            }
                        }
                        i += 1;
                    }
                    continue;
                }
            }
        }
        out.push(chars[i]);
        i += 1;
    }
    out
}

fn is_drawing_line(s: &str) -> bool {
    // Java original: [mlbsc]( number)+( [mlbsc]( number)+)*
    let toks: Vec<&str> = s.split_whitespace().collect();
    if toks.len() < 3 { return false; }
    let mut i = 0;
    while i < toks.len() {
        if toks[i].len() != 1 || !matches!(toks[i], "m"|"l"|"b"|"s"|"c"|"M"|"L"|"B"|"S"|"C") { return false; }
        i += 1;
        let mut nums = 0;
        while i < toks.len() && toks[i].parse::<f64>().is_ok() { i += 1; nums += 1; }
        if nums == 0 { return false; }
    }
    true
}

// ---------------------------------------------------------------------------
// Digit conversion for localization
// ---------------------------------------------------------------------------

fn to_digits(s: &str, map: &[char; 10]) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        if ch.is_ascii_digit() {
            out.push(map[(ch as u8 - b'0') as usize]);
        } else {
            out.push(ch);
        }
    }
    out
}

const PERSIAN_DIGITS: [char; 10] = ['۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹'];
const ARABIC_INDIC_DIGITS: [char; 10] = ['٠', '١', '٢', '٣', '٤', '٥', '٦', '٧', '٨', '٩'];

/// lang1 = Persian digits, lang2 = Arabic-Indic digits.
pub fn digits_for_lang(s: &str, lang: i32) -> String {
    match lang {
        1 => to_digits(s, &PERSIAN_DIGITS),
        2 => to_digits(s, &ARABIC_INDIC_DIGITS),
        _ => s.to_string(),
    }
}

// ---------------------------------------------------------------------------
// Localization helpers
// ---------------------------------------------------------------------------

pub fn pick_lang(lang: i32, fa: &str, en: &str, ru: &str, ar: &str) -> String {
    match lang { 1 => fa, 3 => ru, 2 => ar, _ => en }.to_string()
}

pub fn is_rtl(lang: i32) -> bool { lang == 1 || lang == 2 }

pub fn norm_path(p: &str) -> String {
    let mut out = String::with_capacity(p.len());
    let bytes: Vec<char> = p.chars().collect();
    let mut i = 0;
    while i < bytes.len() {
        let c = bytes[i];
        if c == '\\' {
            out.push('/');
        } else if c == '/' {
            // collapse multiple slashes
            if !out.ends_with('/') {
                out.push('/');
            }
        } else {
            out.push(c);
        }
        i += 1;
    }
    out
}

// ---------------------------------------------------------------------------
// Size formatting: (String, unit) where unit 0=B, 1=KB, 2=MB, 3=GB, 4=TB
// ---------------------------------------------------------------------------

pub fn format_size_parts(bytes: u64) -> (String, i32) {
    const UNITS: [(f64, i32, usize); 5] = [
        (1.0, 0, 0),
        (1024.0, 1, 0),
        (1024.0 * 1024.0, 2, 1),
        (1024.0 * 1024.0 * 1024.0, 3, 2),
        (1024.0 * 1024.0 * 1024.0 * 1024.0, 4, 2),
    ];
    let b = bytes as f64;
    let mut chosen = 0usize;
    for (i, (div, _, _)) in UNITS.iter().enumerate() {
        if b >= *div {
            chosen = i;
        }
    }
    let (div, unit, decimals) = UNITS[chosen];
    let value = b / div;
    // KB: rounded to integer (0 decimals) per spec ("KB rounded")
    let formatted = if chosen == 0 {
        format!("{}", bytes)
    } else if chosen == 1 {
        format!("{}", value.round() as i64)
    } else {
        format!("{:.*}", decimals, value)
    };
    (formatted, unit)
}

// ---------------------------------------------------------------------------
// HSV -> ARGB
// ---------------------------------------------------------------------------

pub fn hsv_to_argb(h: f32, s: f32, v: f32) -> i32 {
    let h = ((h % 360.0) + 360.0) % 360.0;
    let s = s.clamp(0.0, 1.0);
    let v = v.clamp(0.0, 1.0);
    let c = v * s;
    let hp = h / 60.0;
    let x = c * (1.0 - ((hp % 2.0) - 1.0).abs());
    let (r1, g1, b1) = if hp < 1.0 {
        (c, x, 0.0)
    } else if hp < 2.0 {
        (x, c, 0.0)
    } else if hp < 3.0 {
        (0.0, c, x)
    } else if hp < 4.0 {
        (0.0, x, c)
    } else if hp < 5.0 {
        (x, 0.0, c)
    } else {
        (c, 0.0, x)
    };
    let m = v - c;
    let r = ((r1 + m) * 255.0).round().clamp(0.0, 255.0) as i32;
    let g = ((g1 + m) * 255.0).round().clamp(0.0, 255.0) as i32;
    let b = ((b1 + m) * 255.0).round().clamp(0.0, 255.0) as i32;
    ((0xFF << 24) | (r << 16) | (g << 8) | b) as i32
}

// ---------------------------------------------------------------------------
// ARGB helpers
// ---------------------------------------------------------------------------

fn channels(c: i32) -> (i32, i32, i32, i32) {
    let a = (c >> 24) & 0xFF;
    let r = (c >> 16) & 0xFF;
    let g = (c >> 8) & 0xFF;
    let b = c & 0xFF;
    (a, r, g, b)
}

fn pack(a: i32, r: i32, g: i32, b: i32) -> i32 {
    ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF)
}

pub fn blend_argb(a: i32, b: i32, t: f32) -> i32 {
    let t = t.clamp(0.0, 1.0);
    let (aa, ar, ag, ab) = channels(a);
    let (ba, br, bg, bb) = channels(b);
    let lerp = |x: i32, y: i32| -> i32 {
        (x as f32 + (y as f32 - x as f32) * t).round() as i32
    };
    pack(lerp(aa, ba), lerp(ar, br), lerp(ag, bg), lerp(ab, bb))
}

fn srgb_to_lin(c: f64) -> f64 {
    if c <= 0.03928 {
        c / 12.92
    } else {
        ((c + 0.055) / 1.055).powf(2.4)
    }
}

fn luminance(c: i32) -> f64 {
    let (_, r, g, b) = channels(c);
    0.2126 * srgb_to_lin(r as f64 / 255.0)
        + 0.7152 * srgb_to_lin(g as f64 / 255.0)
        + 0.0722 * srgb_to_lin(b as f64 / 255.0)
}

fn contrast_ratio(a: i32, b: i32) -> f64 {
    let la = luminance(a);
    let lb = luminance(b);
    let (hi, lo) = if la > lb { (la, lb) } else { (lb, la) };
    (hi + 0.05) / (lo + 0.05)
}

/// Return a color based on `fg` adjusted toward black or white until it
/// achieves at least `min_ratio` contrast against `bg`.
pub fn readable_argb(fg: i32, bg: i32, min_ratio: f64) -> i32 {
    let (a, _, _, _) = channels(fg);
    if contrast_ratio(fg, bg) >= min_ratio {
        return fg;
    }
    let black = pack(a, 0, 0, 0);
    let white = pack(a, 255, 255, 255);
    // Try blending toward black first, then white; whichever achieves the ratio.
    let steps = 32;
    for i in 1..=steps {
        let t = i as f32 / steps as f32;
        let cand = blend_argb(fg, black, t);
        if contrast_ratio(cand, bg) >= min_ratio {
            return cand;
        }
        let cand = blend_argb(fg, white, t);
        if contrast_ratio(cand, bg) >= min_ratio {
            return cand;
        }
    }
    // Pick whichever of black/white has higher contrast.
    if contrast_ratio(black, bg) >= contrast_ratio(white, bg) {
        black
    } else {
        white
    }
}

// ---------------------------------------------------------------------------
// Theme generator
// ---------------------------------------------------------------------------

fn xorshift(state: &mut u64) -> u64 {
    let mut x = *state;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    *state = x;
    x
}

/// Returns [bg, bar, text, sub, accent, folder, folderTab, selected]

fn next_f32(state: &mut u64) -> f32 {
    (xorshift(state) >> 40) as f32 / (1u64 << 24) as f32
}

/// Random theme: [bg, bar, text, sub, accent, folder, folderTab, selected].
/// Mirrors the former Java randomizeTheme (25% light skin, readable text).
pub fn random_theme(seed: u64) -> [i32; 8] {
    let mut st = if seed == 0 { 0x9E3779B97F4A7C15 } else { seed };
    let hue = next_f32(&mut st) * 360.0;
    let light = next_f32(&mut st) < 0.25;
    let (bg, bar, mut text, mut sub);
    if light {
        bg = hsv_to_argb(hue, 0.08 + next_f32(&mut st) * 0.27, 0.82 + next_f32(&mut st) * 0.13);
        bar = hsv_to_argb(hue + 20.0, 0.18 + next_f32(&mut st) * 0.3, 0.72);
        text = hsv_to_argb(hue + 180.0, 0.35 + next_f32(&mut st) * 0.4, 0.08 + next_f32(&mut st) * 0.17);
        sub = hsv_to_argb(hue + 180.0, 0.3, 0.35 + next_f32(&mut st) * 0.15);
    } else {
        bg = hsv_to_argb(hue, 0.25 + next_f32(&mut st) * 0.5, 0.06 + next_f32(&mut st) * 0.16);
        bar = hsv_to_argb(hue + 15.0, 0.3 + next_f32(&mut st) * 0.4, 0.16 + next_f32(&mut st) * 0.14);
        text = hsv_to_argb(hue + 150.0 + next_f32(&mut st) * 60.0, next_f32(&mut st) * 0.35, 0.88 + next_f32(&mut st) * 0.12);
        sub = hsv_to_argb(hue + 150.0, 0.2 + next_f32(&mut st) * 0.3, 0.55 + next_f32(&mut st) * 0.2);
    }
    let accent = hsv_to_argb(hue + 120.0 + next_f32(&mut st) * 120.0,
        0.65 + next_f32(&mut st) * 0.35,
        if light { 0.55 + next_f32(&mut st) * 0.25 } else { 0.75 + next_f32(&mut st) * 0.25 });
    let folder = hsv_to_argb(hue + 40.0 + next_f32(&mut st) * 160.0,
        0.45 + next_f32(&mut st) * 0.4, 0.65 + next_f32(&mut st) * 0.3);
    // folderTab: same hue, slightly more saturated, darker (approx via blend to black)
    let folder_tab = blend_argb(folder, 0xFF000000u32 as i32, 0.18);
    let selected = blend_argb(bg, accent, 0.35);
    text = readable_argb(text, bg, 4.5);
    sub = readable_argb(sub, bg, 3.0);
    [bg, bar, text, sub, accent, folder, folder_tab, selected]
}

pub fn thumb_times_us(duration_ms: i64) -> Vec<i64> {
    let mut out: Vec<i64> = Vec::new();
    if duration_ms > 0 {
        let dur_us = duration_ms * 1000;
        let cand = [
            (duration_ms / 10).clamp(500, 2500),
            1000, 5000, duration_ms / 10, duration_ms / 4, 0,
        ];
        for ms in cand {
            let us = (ms * 1000).min((dur_us - 100_000).max(0));
            if !out.contains(&us) { out.push(us); }
        }
    } else {
        out = vec![1_000_000, 5_000_000, 0];
    }
    out
}

/// Thumbnail disk-cache file name (FNV-1a 128-bit-ish: two passes).
pub fn thumb_file_name(key: &str) -> String {
    let mut h1: u64 = 0xcbf29ce484222325;
    let mut h2: u64 = 0x84222325cbf29ce4;
    for &b in key.as_bytes() {
        h1 ^= b as u64; h1 = h1.wrapping_mul(0x100000001b3);
        h2 ^= (b as u64).rotate_left(17); h2 = h2.wrapping_mul(0x100000001b3);
    }
    format!("{h1:016x}{h2:016x}.jpg")
}

pub fn clamp_speed(v: f32) -> f32 { if v.is_nan() { 1.0 } else { v.clamp(0.25, 4.0) } }
pub fn clamp_zoom(v: f32) -> f32 { if v.is_nan() { 1.0 } else { v.clamp(0.5, 2.5) } }

/// Horizontal drag seek: full width = 120 seconds.
pub fn seek_target(start_ms: i64, dx_px: f32, width_px: f32, duration_ms: i64) -> i64 {
    if width_px <= 0.0 { return start_ms.max(0); }
    let delta = (dx_px / width_px * 120_000.0) as i64;
    let t = start_ms + delta;
    if duration_ms > 0 { t.clamp(0, duration_ms) } else { t.max(0) }
}

/// Vertical drag level (volume/brightness): drag up increases.
pub fn level_from_drag(start: f32, dy_px: f32, height_px: f32) -> f32 {
    if height_px <= 0.0 { return start.clamp(0.0, 1.0); }
    (start - dy_px / height_px).clamp(0.0, 1.0)
}

/// Surface size for aspect mode: 0 fit, 1 fill/crop, 2 stretch; then zoom.
pub fn aspect_size(sw: i32, sh: i32, vw: i32, vh: i32, mode: i32, zoom: f32) -> (i32, i32) {
    if sw <= 0 || sh <= 0 { return (sw.max(1), sh.max(1)); }
    let (mut w, mut h) = (sw, sh);
    if mode != 2 && vw > 0 && vh > 0 {
        let vr = vw as f32 / vh.max(1) as f32;
        let sr = sw as f32 / sh as f32;
        match mode {
            1 => { if vr > sr { h = sh; w = (sh as f32 * vr).round() as i32; }
                   else { w = sw; h = (sw as f32 / vr).round() as i32; } }
            _ => { if vr > sr { w = sw; h = (sw as f32 / vr).round() as i32; }
                   else { h = sh; w = (sh as f32 * vr).round() as i32; } }
        }
    }
    let z = clamp_zoom(zoom);
    (((w as f32 * z).round() as i32).max(1), ((h as f32 * z).round() as i32).max(1))
}

/// Case-insensitive natural sort compare (numeric chunks by value).
pub fn compare_names(a: &str, b: &str) -> i32 {
    let a: Vec<char> = a.to_lowercase().chars().collect();
    let b: Vec<char> = b.to_lowercase().chars().collect();
    let (mut i, mut j) = (0, 0);
    while i < a.len() && j < b.len() {
        if a[i].is_ascii_digit() && b[j].is_ascii_digit() {
            let (mut na, mut nb) = (0u64, 0u64);
            while i < a.len() && a[i].is_ascii_digit() { na = na.saturating_mul(10) + (a[i] as u64 - 48); i += 1; }
            while j < b.len() && b[j].is_ascii_digit() { nb = nb.saturating_mul(10) + (b[j] as u64 - 48); j += 1; }
            if na != nb { return if na < nb { -1 } else { 1 }; }
        } else {
            if a[i] != b[j] { return if a[i] < b[j] { -1 } else { 1 }; }
            i += 1; j += 1;
        }
    }
    match (a.len() - i).cmp(&(b.len() - j)) {
        std::cmp::Ordering::Less => -1,
        std::cmp::Ordering::Greater => 1,
        std::cmp::Ordering::Equal => 0,
    }
}

/// 1 video, 2 audio, 3 subtitle, 0 other — by file extension.
pub fn classify_extension(name: &str) -> i32 {
    let ext = name.rsplit('.').next().unwrap_or("").to_lowercase();
    match ext.as_str() {
        "mkv"|"mp4"|"m4v"|"mov"|"avi"|"webm"|"ts"|"m2ts"|"mts"|"wmv"|"flv"|"3gp"|"mpg"|"mpeg"|"vob"|"ogv" => 1,
        "mp3"|"flac"|"m4a"|"ogg"|"oga"|"opus"|"wav"|"aac"|"wma"|"amr"|"alac"|"aiff" => 2,
        "srt"|"vtt"|"ass"|"ssa"|"sub" => 3,
        _ => 0,
    }
}

pub fn resume_should_offer(pos_ms: i64, dur_ms: i64) -> bool {
    pos_ms > 10_000 && (dur_ms <= 0 || pos_ms < dur_ms - 10_000)
}

pub fn progress_permille(pos_ms: i64, dur_ms: i64) -> i32 {
    if dur_ms <= 0 { return 0; }
    ((pos_ms.max(0) * 1000) / dur_ms).clamp(0, 1000) as i32
}

/// Selection/file-op plan: indices to act on, skipping items already in the
/// destination folder for move (op=1), all selected for copy (op=0).
/// Encoded input: one line per item "selected(0/1)\tsameFolder(0/1)".
pub fn file_op_plan(encoded: &str, op: i32) -> Vec<i32> {
    let mut out = Vec::new();
    for (idx, line) in encoded.lines().enumerate() {
        let mut p = line.split('\t');
        let sel = p.next() == Some("1");
        let same = p.next() == Some("1");
        if sel && !(op == 1 && same) { out.push(idx as i32); }
    }
    out
}

/// Group key for library folders: parent dir of path, else folder name.
pub fn folder_group_key(path: &str, folder_name: &str) -> String {
    let p = norm_path(path);
    match p.rfind('/') {
        Some(i) if i > 0 => p[..i].to_string(),
        _ => folder_name.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn codecs() {
        assert_eq!(codec_friendly("video/hevc", "hvc1.2.4"), "HEVC 10-bit (H.265 Main10)");
        assert_eq!(codec_friendly("video/avc", "avc1.6e0033"), "H.264 Hi10P (10-bit)");
        assert_eq!(codec_friendly("audio/vnd.dts", ""), "DTS");
        assert_eq!(container_name("/x/movie.mkv"), "MKV (Matroska)");
        assert_eq!(media_kind("video/avc"), 1);
    }
    #[test] fn clean() {
        assert_eq!(clean_subtitle("{\\an8}Hello\\NWorld"), "Hello\nWorld");
        assert_eq!(clean_subtitle("{\\p1}m 0 0 l 10 10{\\p0}Hi"), "Hi");
        assert_eq!(clean_subtitle("m 0 0 l 5 5"), "");
    }
    #[test] fn misc() {
        assert_eq!(digits_for_lang("12", 1), "۱۲");
        assert_eq!(norm_path("/a//b///c"), "/a/b/c");
        assert_eq!(format_size_parts(2048).1, 1);
        assert_eq!(compare_names("ep2", "ep10"), -1);
        assert_eq!(classify_extension("a.MKV"), 1);
        assert_eq!(clamp_zoom(9.0), 2.5);
        assert_eq!(clamp_speed(0.1), 0.25);
        assert!(resume_should_offer(60_000, 3_600_000));
        assert_eq!(progress_permille(500, 1000), 500);
        let t = random_theme(42);
        assert_eq!(t.len(), 8);
        assert!(!thumb_times_us(3_600_000).is_empty());
        assert!(thumb_file_name("x").ends_with(".jpg"));
        assert_eq!(aspect_size(1000, 500, 16, 9, 0, 1.0), (889, 500));
    }
}

fn sample8(plane: &[u8], index: usize, sample_bytes: i32) -> i32 {
    if sample_bytes >= 2 {
        let lo = *plane.get(index).unwrap_or(&0) as u32;
        let hi = *plane.get(index + 1).unwrap_or(&0) as u32;
        let v = lo | (hi << 8);
        if v & 0x3F == 0 && v >= 0x400 { return ((v >> 8) & 0xFF) as i32; }
        if v < 1024 { return ((v >> 2) & 0xFF) as i32; }
        return ((v >> 8) & 0xFF) as i32;
    }
    *plane.get(index).unwrap_or(&0) as i32
}

pub fn yuv_to_argb(y: i32, u: i32, v: i32) -> i32 {
    let yy = (y - 16).max(0);
    let (uu, vv) = (u - 128, v - 128);
    let r = ((298 * yy + 409 * vv + 128) >> 8).clamp(0, 255);
    let g = ((298 * yy - 100 * uu - 208 * vv + 128) >> 8).clamp(0, 255);
    let b = ((298 * yy + 516 * uu + 128) >> 8).clamp(0, 255);
    (0xFF << 24) | (r << 16) | (g << 8) | b
}

/// YUV420 planes (8-bit or 16-bit P010-style samples) -> ARGB pixels.
#[allow(clippy::too_many_arguments)]
pub fn yuv420_to_argb(
    y: &[u8], y_rs: i32, y_ps: i32, u: &[u8], u_rs: i32, u_ps: i32,
    v: &[u8], v_rs: i32, v_ps: i32, crop_l: i32, crop_t: i32,
    w: i32, h: i32, sample_bytes: i32,
) -> Vec<i32> {
    let mut out = vec![0i32; (w.max(0) * h.max(0)) as usize];
    let (cl, ct) = (crop_l / 2, crop_t / 2);
    for row in 0..h {
        let yb = (crop_t + row) * y_rs + crop_l * y_ps;
        let ub = (ct + row / 2) * u_rs + cl * u_ps;
        let vb = (ct + row / 2) * v_rs + cl * v_ps;
        for col in 0..w {
            let yy = sample8(y, (yb + col * y_ps).max(0) as usize, sample_bytes);
            let uu = sample8(u, (ub + (col / 2) * u_ps).max(0) as usize, sample_bytes);
            let vv = sample8(v, (vb + (col / 2) * v_ps).max(0) as usize, sample_bytes);
            out[(row * w + col) as usize] = yuv_to_argb(yy, uu, vv);
        }
    }
    out
}

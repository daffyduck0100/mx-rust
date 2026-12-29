//! MX Rust core: subtitle parsing (SRT/VTT/ASS), subtitle sync/speed math,
//! gesture classification, resume keys, fuzzy search scoring, time formatting.
//! Pure Rust, no Android dependencies except the thin JNI layer at the bottom.

pub mod thumb;
pub mod logic;

#[derive(Debug, Clone, PartialEq)]
pub struct Cue {
    pub start_ms: i64,
    pub end_ms: i64,
    pub text: String,
}

fn parse_timestamp(s: &str) -> Option<i64> {
    // Accepts 00:01:02,500 / 00:01:02.500 / 01:02.500 / 0:01:02.50 (ASS centiseconds)
    let s = s.trim().replace(',', ".");
    let (hms, frac) = match s.split_once('.') {
        Some((a, b)) => (a, b),
        None => (s.as_str(), "0"),
    };
    let parts: Vec<&str> = hms.split(':').collect();
    let (h, m, sec) = match parts.len() {
        3 => (
            parts[0].parse::<i64>().ok()?,
            parts[1].parse::<i64>().ok()?,
            parts[2].parse::<i64>().ok()?,
        ),
        2 => (0, parts[0].parse::<i64>().ok()?, parts[1].parse::<i64>().ok()?),
        _ => return None,
    };
    let mut f = frac.to_string();
    while f.len() < 3 {
        f.push('0');
    }
    let ms: i64 = f[..3].parse().ok()?;
    Some(((h * 60 + m) * 60 + sec) * 1000 + ms)
}

fn strip_tags(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut in_tag = false;
    let mut in_brace = false;
    for c in text.chars() {
        match c {
            '<' => in_tag = true,
            '>' => in_tag = false,
            '{' => in_brace = true,
            '}' => in_brace = false,
            _ if !in_tag && !in_brace => out.push(c),
            _ => {}
        }
    }
    out.replace("\\N", "\n")
        .replace("\\n", "\n")
        .replace("&nbsp;", " ")
        .trim()
        .to_string()
}

pub fn parse_subtitles(content: &str, ext: &str) -> Vec<Cue> {
    let ext = ext.to_lowercase();
    let content = content.trim_start_matches('\u{feff}');
    if ext == "ass" || ext == "ssa" {
        return parse_ass(content);
    }
    // SRT and VTT share the block structure.
    let mut cues = Vec::new();
    let normalized = content.replace("\r\n", "\n").replace('\r', "\n");
    for block in normalized.split("\n\n") {
        let mut lines = block.lines().filter(|l| !l.trim().is_empty());
        let mut time_line = None;
        let mut text_lines: Vec<&str> = Vec::new();
        for line in lines.by_ref() {
            if line.contains("-->") {
                time_line = Some(line);
                break;
            }
        }
        if let Some(tl) = time_line {
            let mut it = tl.split("-->");
            let start = it.next().and_then(parse_timestamp);
            let end = it
                .next()
                .and_then(|e| parse_timestamp(e.split_whitespace().next().unwrap_or("")));
            text_lines.extend(lines);
            if let (Some(start_ms), Some(end_ms)) = (start, end) {
                let text = strip_tags(&text_lines.join("\n"));
                if !text.is_empty() && end_ms > start_ms {
                    cues.push(Cue { start_ms, end_ms, text });
                }
            }
        }
    }
    cues.sort_by_key(|c| c.start_ms);
    cues
}

fn parse_ass(content: &str) -> Vec<Cue> {
    let mut cues = Vec::new();
    let mut format: Vec<String> = Vec::new();
    for line in content.lines() {
        let line = line.trim();
        if let Some(rest) = line.strip_prefix("Format:") {
            format = rest.split(',').map(|s| s.trim().to_lowercase()).collect();
        } else if let Some(rest) = line.strip_prefix("Dialogue:") {
            let n = if format.is_empty() { 10 } else { format.len() };
            let fields: Vec<&str> = rest.splitn(n, ',').collect();
            if fields.len() < n {
                continue;
            }
            let idx = |name: &str, default: usize| {
                format.iter().position(|f| f == name).unwrap_or(default)
            };
            let start = parse_timestamp(fields[idx("start", 1)]);
            let end = parse_timestamp(fields[idx("end", 2)]);
            let text = strip_tags(fields[idx("text", n - 1)]);
            if let (Some(start_ms), Some(end_ms)) = (start, end) {
                if !text.is_empty() && end_ms > start_ms {
                    cues.push(Cue { start_ms, end_ms, text });
                }
            }
        }
    }
    cues.sort_by_key(|c| c.start_ms);
    cues
}

/// Encode cues for the Java side: one cue per line, `start\tend\ttext`
/// with embedded newlines in text replaced by \n literal.
pub fn encode_cues(cues: &[Cue]) -> String {
    let mut out = String::new();
    for c in cues {
        out.push_str(&format!(
            "{}\t{}\t{}\n",
            c.start_ms,
            c.end_ms,
            c.text.replace('\t', " ").replace('\n', "\\n")
        ));
    }
    out
}

/// Subtitle clock for a video position.
/// Sync offset shifts every cue later by `offset_ms` (positive = subtitles delayed).
/// Speed percent scales cue timestamps: at 110% cues are shown as if time runs
/// 10% faster, i.e. a cue stamped 100s appears at ~90.9s of video time.
/// Returns the cue-timeline time to look up for `video_ms`.
pub fn subtitle_lookup_time(video_ms: i64, offset_ms: i64, speed_percent: f64) -> i64 {
    let speed = if speed_percent <= 0.0 { 100.0 } else { speed_percent };
    (((video_ms - offset_ms) as f64) * speed / 100.0).round() as i64
}

/// Gesture codes returned to Java.
pub mod gesture {
    pub const NONE: i32 = 0;
    pub const TAP: i32 = 1;
    pub const HORIZONTAL_SEEK: i32 = 2;
    pub const VOLUME: i32 = 3; // vertical drag on left half
    pub const BRIGHTNESS: i32 = 4; // vertical drag on right half
}

/// Classify a finished/ongoing drag. dx/dy in px, start_x_ratio 0..1 across screen.
pub fn classify_drag(dx: f32, dy: f32, start_x_ratio: f32) -> i32 {
    let adx = dx.abs();
    let ady = dy.abs();
    if adx < 24.0 && ady < 24.0 {
        return gesture::NONE;
    }
    if adx > ady * 1.4 {
        gesture::HORIZONTAL_SEEK
    } else if ady > adx * 1.4 {
        if start_x_ratio < 0.5 {
            gesture::VOLUME
        } else {
            gesture::BRIGHTNESS
        }
    } else {
        gesture::NONE
    }
}

/// Stable resume-store key for a media file (FNV-1a over path+size+mtime).
pub fn resume_key(path: &str, size: i64, mtime: i64) -> String {
    let mut hash: u64 = 0xcbf29ce484222325;
    let mut mix = |bytes: &[u8]| {
        for &b in bytes {
            hash ^= b as u64;
            hash = hash.wrapping_mul(0x100000001b3);
        }
    };
    mix(path.as_bytes());
    mix(&size.to_le_bytes());
    mix(&mtime.to_le_bytes());
    format!("r{hash:016x}")
}

/// Fuzzy search score: higher is better, -1 = no match.
/// Substring beats subsequence; word-start and early matches score higher.
pub fn search_score(name: &str, query: &str) -> i32 {
    let name_l = name.to_lowercase();
    let query_l = query.trim().to_lowercase();
    if query_l.is_empty() {
        return 0;
    }
    if let Some(pos) = name_l.find(&query_l) {
        let mut score = 1000 - (pos as i32).min(500);
        if pos == 0 {
            score += 200;
        }
        return score;
    }
    // subsequence match
    let mut score = 0i32;
    let mut q = query_l.chars().peekable();
    let mut prev_matched = false;
    for c in name_l.chars() {
        if q.peek() == Some(&c) {
            q.next();
            score += if prev_matched { 10 } else { 4 };
            prev_matched = true;
        } else {
            prev_matched = false;
        }
    }
    if q.peek().is_none() {
        score
    } else {
        -1
    }
}

pub fn format_time(ms: i64) -> String {
    let total = (ms.max(0)) / 1000;
    let (h, m, s) = (total / 3600, (total % 3600) / 60, total % 60);
    if h > 0 {
        format!("{h}:{m:02}:{s:02}")
    } else {
        format!("{m}:{s:02}")
    }
}

// ---------------- JNI layer ----------------
use jni::objects::{JClass, JString};
use jni::sys::{jdouble, jint, jlong, jstring};
use jni::JNIEnv;

fn to_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s).map(|v| v.into()).unwrap_or_default()
}

#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_parseSubtitles(
    mut env: JNIEnv,
    _class: JClass,
    content: JString,
    ext: JString,
) -> jstring {
    let content = to_string(&mut env, &content);
    let ext = to_string(&mut env, &ext);
    let encoded = encode_cues(&parse_subtitles(&content, &ext));
    env.new_string(encoded)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_subtitleLookupTime(
    _env: JNIEnv,
    _class: JClass,
    video_ms: jlong,
    offset_ms: jlong,
    speed_percent: jdouble,
) -> jlong {
    subtitle_lookup_time(video_ms, offset_ms, speed_percent)
}

#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_classifyDrag(
    _env: JNIEnv,
    _class: JClass,
    dx: jni::sys::jfloat,
    dy: jni::sys::jfloat,
    start_x_ratio: jni::sys::jfloat,
) -> jint {
    classify_drag(dx, dy, start_x_ratio)
}

#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_resumeKey(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    size: jlong,
    mtime: jlong,
) -> jstring {
    let path = to_string(&mut env, &path);
    env.new_string(resume_key(&path, size, mtime))
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_searchScore(
    mut env: JNIEnv,
    _class: JClass,
    name: JString,
    query: JString,
) -> jint {
    let name = to_string(&mut env, &name);
    let query = to_string(&mut env, &query);
    search_score(&name, &query)
}

#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_formatTime(
    mut env: JNIEnv,
    _class: JClass,
    ms: jlong,
) -> jstring {
    env.new_string(format_time(ms))
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}


// ---- thumbnail JNI: returns byte[] RGBA with 8-byte header (w,h LE) or null ----
#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_extractThumbnail(
    mut env: JNIEnv, _class: JClass, path: JString, target_ms: jlong, max_w: jint,
) -> jni::sys::jbyteArray {
    let path = to_string(&mut env, &path);
    match thumb::extract(&path, target_ms, max_w.max(16) as u32) {
        Ok(t) => {
            let mut out = Vec::with_capacity(8 + t.rgba.len());
            out.extend_from_slice(&t.w.to_le_bytes());
            out.extend_from_slice(&t.h.to_le_bytes());
            out.extend_from_slice(&t.rgba);
            match env.byte_array_from_slice(&out) {
                Ok(a) => a.into_raw(),
                Err(_) => std::ptr::null_mut(),
            }
        }
        Err(e) => {
            *thumb::LAST_DIAG.lock().unwrap() = e;
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_thumbDiag(
    mut env: JNIEnv, _class: JClass,
) -> jstring {
    env.new_string(thumb::last_diag()).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}


// ---- logic JNI (v1.5.0: library/theme/playback/info logic in Rust) ----
macro_rules! jstr { ($env:expr, $v:expr) => {
    $env.new_string($v).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut()) } }

#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_codecFriendly(
    mut env: JNIEnv, _c: JClass, mime: JString, codecs: JString) -> jstring {
    let (m, c) = (to_string(&mut env, &mime), to_string(&mut env, &codecs));
    jstr!(env, logic::codec_friendly(&m, &c)) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_containerName(
    mut env: JNIEnv, _c: JClass, p: JString) -> jstring {
    let p = to_string(&mut env, &p); jstr!(env, logic::container_name(&p)) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_mediaKind(
    mut env: JNIEnv, _c: JClass, mime: JString) -> jint {
    let m = to_string(&mut env, &mime); logic::media_kind(&m) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_cleanSubtitle(
    mut env: JNIEnv, _c: JClass, t: JString) -> jstring {
    let t = to_string(&mut env, &t); jstr!(env, logic::clean_subtitle(&t)) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_digitsForLang(
    mut env: JNIEnv, _c: JClass, s: JString, lang: jint) -> jstring {
    let s = to_string(&mut env, &s); jstr!(env, logic::digits_for_lang(&s, lang)) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_pickLang(
    mut env: JNIEnv, _c: JClass, lang: jint, fa: JString, en: JString, ru: JString, ar: JString) -> jstring {
    let (fa, en, ru, ar) = (to_string(&mut env,&fa), to_string(&mut env,&en), to_string(&mut env,&ru), to_string(&mut env,&ar));
    jstr!(env, logic::pick_lang(lang, &fa, &en, &ru, &ar)) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_isRtlLang(
    _e: JNIEnv, _c: JClass, lang: jint) -> jint { if logic::is_rtl(lang) {1} else {0} }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_normPath(
    mut env: JNIEnv, _c: JClass, p: JString) -> jstring {
    let p = to_string(&mut env, &p); jstr!(env, logic::norm_path(&p)) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_formatSizeParts(
    mut env: JNIEnv, _c: JClass, bytes: jlong) -> jstring {
    let (v, u) = logic::format_size_parts(bytes.max(0) as u64);
    jstr!(env, format!("{v}\t{u}")) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_randomTheme(
    mut env: JNIEnv, _c: JClass, seed: jlong) -> jni::sys::jintArray {
    let t = logic::random_theme(seed as u64);
    match env.new_int_array(8) { Ok(a) => { let _ = env.set_int_array_region(&a, 0, &t); a.into_raw() }
        Err(_) => std::ptr::null_mut() } }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_readableArgb(
    _e: JNIEnv, _c: JClass, fg: jint, bg: jint, ratio: jdouble) -> jint {
    logic::readable_argb(fg, bg, ratio) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_thumbTimesUs(
    mut env: JNIEnv, _c: JClass, dur: jlong) -> jni::sys::jlongArray {
    let v = logic::thumb_times_us(dur);
    match env.new_long_array(v.len() as i32) { Ok(a) => { let _ = env.set_long_array_region(&a, 0, &v); a.into_raw() }
        Err(_) => std::ptr::null_mut() } }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_thumbFileName(
    mut env: JNIEnv, _c: JClass, k: JString) -> jstring {
    let k = to_string(&mut env, &k); jstr!(env, logic::thumb_file_name(&k)) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_clampSpeed(
    _e: JNIEnv, _c: JClass, v: jni::sys::jfloat) -> jni::sys::jfloat { logic::clamp_speed(v) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_clampZoom(
    _e: JNIEnv, _c: JClass, v: jni::sys::jfloat) -> jni::sys::jfloat { logic::clamp_zoom(v) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_seekTarget(
    _e: JNIEnv, _c: JClass, start: jlong, dx: jni::sys::jfloat, w: jni::sys::jfloat, dur: jlong) -> jlong {
    logic::seek_target(start, dx, w, dur) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_levelFromDrag(
    _e: JNIEnv, _c: JClass, start: jni::sys::jfloat, dy: jni::sys::jfloat, h: jni::sys::jfloat) -> jni::sys::jfloat {
    logic::level_from_drag(start, dy, h) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_aspectSize(
    mut env: JNIEnv, _c: JClass, sw: jint, sh: jint, vw: jint, vh: jint, mode: jint, zoom: jni::sys::jfloat) -> jni::sys::jintArray {
    let (w, h) = logic::aspect_size(sw, sh, vw, vh, mode, zoom);
    match env.new_int_array(2) { Ok(a) => { let _ = env.set_int_array_region(&a, 0, &[w, h]); a.into_raw() }
        Err(_) => std::ptr::null_mut() } }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_compareNames(
    mut env: JNIEnv, _c: JClass, a: JString, b: JString) -> jint {
    let (a, b) = (to_string(&mut env,&a), to_string(&mut env,&b)); logic::compare_names(&a, &b) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_classifyExtension(
    mut env: JNIEnv, _c: JClass, n: JString) -> jint {
    let n = to_string(&mut env, &n); logic::classify_extension(&n) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_resumeShouldOffer(
    _e: JNIEnv, _c: JClass, pos: jlong, dur: jlong) -> jint {
    if logic::resume_should_offer(pos, dur) {1} else {0} }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_progressPermille(
    _e: JNIEnv, _c: JClass, pos: jlong, dur: jlong) -> jint { logic::progress_permille(pos, dur) }
#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_folderGroupKey(
    mut env: JNIEnv, _c: JClass, p: JString, f: JString) -> jstring {
    let (p, f) = (to_string(&mut env,&p), to_string(&mut env,&f));
    jstr!(env, logic::folder_group_key(&p, &f)) }

#[no_mangle] pub extern "system" fn Java_com_duffyduck_mxrust_RustCore_yuv420ToArgb(
    mut env: JNIEnv, _c: JClass,
    y: jni::objects::JByteArray, y_rs: jint, y_ps: jint,
    u: jni::objects::JByteArray, u_rs: jint, u_ps: jint,
    v: jni::objects::JByteArray, v_rs: jint, v_ps: jint,
    crop_l: jint, crop_t: jint, w: jint, h: jint, sample_bytes: jint,
) -> jni::sys::jintArray {
    let yb = env.convert_byte_array(&y).unwrap_or_default();
    let ub = env.convert_byte_array(&u).unwrap_or_default();
    let vb = env.convert_byte_array(&v).unwrap_or_default();
    let out = logic::yuv420_to_argb(&yb, y_rs, y_ps, &ub, u_rs, u_ps, &vb, v_rs, v_ps,
        crop_l, crop_t, w, h, sample_bytes);
    match env.new_int_array(out.len() as i32) {
        Ok(a) => { let _ = env.set_int_array_region(&a, 0, &out); a.into_raw() }
        Err(_) => std::ptr::null_mut() }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_srt() {
        let srt = "1\n00:00:01,000 --> 00:00:03,500\nسلام <i>دنیا</i>\n\n2\n00:01:02,000 --> 00:01:04,000\nخط دوم\n";
        let cues = parse_subtitles(srt, "srt");
        assert_eq!(cues.len(), 2);
        assert_eq!(cues[0].start_ms, 1000);
        assert_eq!(cues[0].end_ms, 3500);
        assert_eq!(cues[0].text, "سلام دنیا");
        assert_eq!(cues[1].start_ms, 62000);
    }

    #[test]
    fn parses_vtt() {
        let vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nHello\n\n01:00.000 --> 01:02.000 align:center\nWorld\n";
        let cues = parse_subtitles(vtt, "vtt");
        assert_eq!(cues.len(), 2);
        assert_eq!(cues[0].start_ms, 500);
        assert_eq!(cues[1].start_ms, 60000);
    }

    #[test]
    fn parses_ass() {
        let ass = "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\nDialogue: 0,0:00:05.25,0:00:07.00,Default,,0,0,0,,{\\pos(10,10)}متن, با ویرگول\\Nخط دوم\n";
        let cues = parse_subtitles(ass, "ass");
        assert_eq!(cues.len(), 1);
        assert_eq!(cues[0].start_ms, 5250);
        assert_eq!(cues[0].text, "متن, با ویرگول\nخط دوم");
    }

    #[test]
    fn sync_and_speed() {
        // offset +2s delays subtitles: at video 12s we look up cue time 10s
        assert_eq!(subtitle_lookup_time(12000, 2000, 100.0), 10000);
        // speed 110%: cue stamped 110s shows at video 100s
        assert_eq!(subtitle_lookup_time(100000, 0, 110.0), 110000);
        assert_eq!(subtitle_lookup_time(5000, 0, 0.0), 5000);
    }

    #[test]
    fn gestures() {
        assert_eq!(classify_drag(200.0, 10.0, 0.5), gesture::HORIZONTAL_SEEK);
        assert_eq!(classify_drag(5.0, -200.0, 0.2), gesture::VOLUME);
        assert_eq!(classify_drag(5.0, -200.0, 0.8), gesture::BRIGHTNESS);
        assert_eq!(classify_drag(3.0, 3.0, 0.5), gesture::NONE);
    }

    #[test]
    fn keys_and_search_and_time() {
        assert_eq!(resume_key("/a/b.mkv", 10, 20), resume_key("/a/b.mkv", 10, 20));
        assert_ne!(resume_key("/a/b.mkv", 10, 20), resume_key("/a/b.mkv", 11, 20));
        assert!(search_score("Regular Show S01", "regular") > 0);
        assert_eq!(search_score("abc", "xyz"), -1);
        assert_eq!(format_time(3_723_000), "1:02:03");
        assert_eq!(format_time(65_000), "1:05");
    }
}

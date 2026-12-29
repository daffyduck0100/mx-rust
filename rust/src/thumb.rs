//! Rust-first thumbnail extraction for Matroska/WebM.
//! EBML demux (tracks, CodecPrivate, clusters, lacing) is pure Rust;
//! only codec decoding calls the already-bundled FFmpeg libavcodec
//! (dlopen, no Surface/ImageReader/ExoPlayer). YUV->RGBA + downscale
//! + black detection are Rust. Struct offsets are FFmpeg 6.0
//! (LIBAVCODEC_60, as shipped by NextLib 1.8.0-0.9.0) and verified
//! at runtime via avcodec_version(); mismatch = clean failure.

use std::ffi::{c_char, c_int, c_void, CString};
use std::fs::File;
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::sync::Mutex;

pub static LAST_DIAG: Mutex<String> = Mutex::new(String::new());
fn diag(s: String) { *LAST_DIAG.lock().unwrap() = s; }
pub fn last_diag() -> String { LAST_DIAG.lock().unwrap().clone() }

// ---------- EBML ----------
struct Rd { f: BufReader<File>, pos: u64, len: u64 }
impl Rd {
    fn open(path: &str) -> Option<Self> {
        let f = File::open(path).ok()?;
        let len = f.metadata().ok()?.len();
        Some(Self { f: BufReader::with_capacity(64 * 1024, f), pos: 0, len })
    }
    fn seek(&mut self, p: u64) { self.pos = p; let _ = self.f.seek(SeekFrom::Start(p)); }
    fn bytes(&mut self, n: usize) -> Option<Vec<u8>> {
        if n > 64 * 1024 * 1024 { return None; }
        let mut b = vec![0u8; n];
        self.f.read_exact(&mut b).ok()?;
        self.pos += n as u64;
        Some(b)
    }
    fn byte(&mut self) -> Option<u8> { Some(self.bytes(1)?[0]) }
    /// Element ID (marker bits kept).
    fn id(&mut self) -> Option<u32> {
        let first = self.byte()?;
        if first == 0 { return None; }
        let extra = first.leading_zeros() as usize;
        if extra > 3 { return None; }
        let mut v = first as u32;
        for _ in 0..extra { v = (v << 8) | self.byte()? as u32; }
        Some(v)
    }
    /// Element size (marker stripped); None = unknown size.
    fn size(&mut self) -> Option<Option<u64>> {
        let first = self.byte()?;
        if first == 0 { return None; }
        let extra = first.leading_zeros() as usize;
        if extra > 7 { return None; }
        let mut v = (first as u64) & ((1u64 << (7 - extra)) - 1);
        let mut unknown = v == (1u64 << (7 - extra)) - 1;
        for _ in 0..extra {
            let b = self.byte()?;
            if b != 0xFF { unknown = false; }
            v = (v << 8) | b as u64;
        }
        Some(if unknown { None } else { Some(v) })
    }
    fn uint(&mut self, n: u64) -> Option<u64> {
        let b = self.bytes(n as usize)?;
        Some(b.iter().fold(0u64, |a, &x| (a << 8) | x as u64))
    }
    fn float(&mut self, n: u64) -> Option<f64> {
        let b = self.bytes(n as usize)?;
        match n {
            4 => Some(f32::from_be_bytes(b.try_into().ok()?) as f64),
            8 => Some(f64::from_be_bytes(b.try_into().ok()?)),
            _ => None,
        }
    }
}

const SEGMENT: u32 = 0x18538067;
const INFO: u32 = 0x1549A966;
const TRACKS: u32 = 0x1654AE6B;
const TRACK_ENTRY: u32 = 0xAE;
const CLUSTER: u32 = 0x1F43B675;

#[derive(Default, Clone)]
struct Track { num: u64, typ: u64, codec: String, private: Vec<u8>, w: u64, h: u64 }
#[derive(Clone)]
struct ClusterInfo { content: u64, end: u64, ts_ms: i64 }
pub struct Demux {
    pub codec: String, pub private: Vec<u8>, pub w: u64, pub h: u64,
    pub duration_ms: i64, clusters: Vec<ClusterInfo>, track_num: u64,
    scale_ns: u64, path: String,
}

fn parse_track(r: &mut Rd, end: u64) -> Track {
    let mut t = Track::default();
    while r.pos < end {
        let (Some(id), Some(sz)) = (r.id(), r.size()) else { break };
        let sz = sz.unwrap_or(0);
        let next = r.pos + sz;
        match id {
            0xD7 => t.num = r.uint(sz).unwrap_or(0),
            0x83 => t.typ = r.uint(sz).unwrap_or(0),
            0x86 => t.codec = String::from_utf8_lossy(&r.bytes(sz as usize).unwrap_or_default()).into_owned(),
            0x63A2 => t.private = r.bytes(sz as usize).unwrap_or_default(),
            0xE0 => { // Video
                while r.pos < next {
                    let (Some(i2), Some(s2)) = (r.id(), r.size()) else { break };
                    let s2 = s2.unwrap_or(0); let n2 = r.pos + s2;
                    match i2 {
                        0xB0 => t.w = r.uint(s2).unwrap_or(0),
                        0xBA => t.h = r.uint(s2).unwrap_or(0),
                        _ => {}
                    }
                    r.seek(n2);
                }
            }
            _ => {}
        }
        r.seek(next);
    }
    t
}

pub fn demux(path: &str) -> Result<Demux, String> { demux_until(path, None) }

/// Like demux, but stops scanning clusters once one starts past
/// stop_after_ms (tracks already parsed): a thumbnail at 3s must not
/// walk the cluster headers of a 14-hour file.
pub fn demux_until(path: &str, stop_after_ms: Option<i64>) -> Result<Demux, String> {
    let mut r = Rd::open(path).ok_or("rust-thumb: cannot open file")?;
    // EBML header, then Segment
    let id = r.id().ok_or("rust-thumb: not EBML")?;
    if id != 0x1A45DFA3 { return Err("rust-thumb: not Matroska/WebM".into()); }
    let sz = r.size().flatten().unwrap_or(0);
    r.seek(r.pos + sz);
    let mut seg_end = r.len;
    loop {
        let p = r.pos;
        let id = r.id().ok_or("rust-thumb: no segment")?;
        let sz = r.size().ok_or("rust-thumb: bad size")?;
        if id == SEGMENT {
            seg_end = sz.map(|s| r.pos + s).unwrap_or(r.len).min(r.len);
            break;
        }
        r.seek(p + 1);
        if r.pos > 1024 * 1024 { return Err("rust-thumb: segment not found".into()); }
    }
    let mut scale_ns: u64 = 1_000_000;
    let mut duration_ms: i64 = 0;
    let mut tracks: Vec<Track> = Vec::new();
    let mut clusters: Vec<ClusterInfo> = Vec::new();
    while r.pos < seg_end {
        let start = r.pos;
        let Some(id) = r.id() else { break };
        let Some(sz) = r.size() else { break };
        let content = r.pos;
        let end = sz.map(|s| content + s).unwrap_or(seg_end).min(seg_end);
        if std::env::var("MX_THUMB_DEBUG").is_ok() { eprintln!("elem {id:x} sz={sz:?} {content}..{end}"); }
        match id {
            INFO => {
                while r.pos < end {
                    let (Some(i2), Some(s2)) = (r.id(), r.size()) else { break };
                    let s2 = s2.unwrap_or(0); let n2 = r.pos + s2;
                    match i2 {
                        0x2AD7B1 => scale_ns = r.uint(s2).unwrap_or(1_000_000).max(1),
                        0x4489 => {
                            let d = r.float(s2).unwrap_or(0.0);
                            duration_ms = (d * scale_ns as f64 / 1e6) as i64;
                        }
                        _ => {}
                    }
                    r.seek(n2);
                }
            }
            TRACKS => {
                while r.pos < end {
                    let (Some(i2), Some(s2)) = (r.id(), r.size()) else { break };
                    let s2 = s2.unwrap_or(0); let n2 = r.pos + s2;
                    if i2 == TRACK_ENTRY { tracks.push(parse_track(&mut r, n2)); }
                    r.seek(n2);
                }
            }
            CLUSTER => {
                // read Timestamp (usually first child), skip payload
                let mut ts_ms = 0i64;
                let mut p = content;
                for _ in 0..8 {
                    r.seek(p);
                    let (Some(i2), Some(s2)) = (r.id(), r.size()) else { break };
                    let s2 = s2.unwrap_or(0);
                    if i2 == 0xE7 {
                        ts_ms = (r.uint(s2).unwrap_or(0) as i128 * scale_ns as i128 / 1_000_000) as i64;
                        break;
                    }
                    if i2 == 0xA3 || i2 == 0xA0 { break; }
                    p = r.pos + s2;
                    if p >= end { break; }
                }
                clusters.push(ClusterInfo { content, end, ts_ms });
                if let Some(stop) = stop_after_ms {
                    if !tracks.is_empty() && ts_ms > stop { break; }
                }
            }
            _ => {}
        }
        if end <= start { break; }
        r.seek(end);
    }
    let track = tracks.into_iter().find(|t| t.typ == 1)
        .ok_or("rust-thumb: no video track")?;
    if clusters.is_empty() { return Err("rust-thumb: no clusters".into()); }
    Ok(Demux { codec: track.codec, private: track.private, w: track.w, h: track.h,
        duration_ms, clusters, track_num: track.num, scale_ns, path: path.to_string() })
}

/// Unlace a block payload into frames.
fn unlace(data: &[u8], lace_type: u8) -> Vec<(usize, usize)> {
    if lace_type == 0 { return vec![(0, data.len())]; }
    if data.is_empty() { return vec![]; }
    let n = data[0] as usize + 1;
    let mut sizes: Vec<usize> = Vec::new();
    let mut p = 1usize;
    match lace_type {
        1 => { // Xiph
            for _ in 0..n - 1 {
                let mut s = 0usize;
                loop {
                    if p >= data.len() { return vec![]; }
                    let b = data[p]; p += 1; s += b as usize;
                    if b < 255 { break; }
                }
                sizes.push(s);
            }
        }
        2 => { // fixed
            if n == 0 || (data.len() - 1) % n != 0 { return vec![]; }
            let s = (data.len() - 1) / n;
            return (0..n).map(|i| (1 + i * s, s)).collect();
        }
        3 => { // EBML
            let read_vint = |data: &[u8], p: &mut usize, signed: bool| -> Option<i64> {
                let first = *data.get(*p)?; *p += 1;
                if first == 0 { return None; }
                let extra = first.leading_zeros() as usize;
                let mut v = (first as i64) & ((1i64 << (7 - extra)) - 1);
                for _ in 0..extra { v = (v << 8) | *data.get(*p)? as i64; *p += 1; }
                if signed { v -= (1i64 << (7 * (extra + 1) - 1)) - 1; }
                Some(v)
            };
            let first = match read_vint(data, &mut p, false) { Some(v) => v, None => return vec![] };
            sizes.push(first as usize);
            let mut prev = first;
            for _ in 1..n - 1 {
                let d = match read_vint(data, &mut p, true) { Some(v) => v, None => return vec![] };
                prev += d;
                if prev < 0 { return vec![]; }
                sizes.push(prev as usize);
            }
        }
        _ => return vec![],
    }
    let used: usize = sizes.iter().sum();
    if p + used > data.len() { return vec![]; }
    sizes.push(data.len() - p - used);
    let mut out = Vec::new();
    let mut off = p;
    for s in sizes { out.push((off, s)); off += s; }
    out
}

struct Packet { data: Vec<u8>, ts_ms: i64, key: bool }

fn cluster_packets(d: &Demux, c: &ClusterInfo, max: usize) -> Vec<Packet> {
    let mut out = Vec::new();
    let Some(mut r) = Rd::open(&d.path) else { return out };
    r.seek(c.content);
    let mut started = false;
    while r.pos < c.end && out.len() < max {
        let (Some(id), Some(sz)) = (r.id(), r.size()) else { break };
        let sz = match sz { Some(s) => s, None => break };
        let next = r.pos + sz;
        if id == 0xA3 || id == 0xA0 {
            // BlockGroup: first child is Block A1; scan children
            let mut blocks: Vec<(u64, u64)> = Vec::new();
            if id == 0xA3 { blocks.push((r.pos, sz)); }
            else {
                while r.pos < next {
                    let (Some(i2), Some(s2)) = (r.id(), r.size()) else { break };
                    let s2 = s2.unwrap_or(0);
                    if i2 == 0xA1 { blocks.push((r.pos, s2)); }
                    r.seek(r.pos + s2);
                }
            }
            for (bp, bs) in blocks {
                r.seek(bp);
                // track number vint (marker stripped)
                let Some(first) = r.byte() else { continue };
                if first == 0 { continue; }
                let extra = first.leading_zeros() as usize;
                let mut track = (first as u64) & ((1u64 << (7 - extra)) - 1);
                for _ in 0..extra { track = (track << 8) | r.byte().unwrap_or(0) as u64; }
                let rel = i16::from_be_bytes([r.byte().unwrap_or(0), r.byte().unwrap_or(0)]) as i64;
                let flags = r.byte().unwrap_or(0);
                let header = r.pos - bp;
                if track != d.track_num || bs <= header { continue; }
                let payload = match r.bytes((bs - header) as usize) { Some(b) => b, None => continue };
                let key = flags & 0x80 != 0;
                if !started && !key { continue; }
                started = true;
                let lace = (flags >> 1) & 0x3;
                for (off, len) in unlace(&payload, lace) {
                    out.push(Packet { data: payload[off..off + len].to_vec(),
                        ts_ms: c.ts_ms + rel * (d.scale_ns as i64) / 1_000_000, key });
                    if out.len() >= max { break; }
                }
            }
        }
        r.seek(next);
    }
    out
}

// ---------- libavcodec FFI (dlopen) ----------
extern "C" {
    fn dlopen(filename: *const c_char, flags: c_int) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
}
struct Lib { h: *mut c_void }
impl Lib {
    fn open(name: &str) -> Option<Self> {
        let c = CString::new(name).ok()?;
        let h = unsafe { dlopen(c.as_ptr(), 2 | 256) }; // RTLD_NOW|GLOBAL
        if h.is_null() { None } else { Some(Self { h }) }
    }
    fn sym<T>(&self, name: &str) -> Option<T> {
        let c = CString::new(name).ok()?;
        let p = unsafe { dlsym(self.h, c.as_ptr()) };
        if p.is_null() { None } else { Some(unsafe { std::mem::transmute_copy(&p) }) }
    }
}

type FnVersion = unsafe extern "C" fn() -> c_int;
type FnFindDecoder = unsafe extern "C" fn(*const c_char) -> *mut c_void;
type FnAllocCtx = unsafe extern "C" fn(*const c_void) -> *mut c_void;
type FnParamsAlloc = unsafe extern "C" fn() -> *mut c_void;
type FnParamsFree = unsafe extern "C" fn(*mut *mut c_void);
type FnParamsToCtx = unsafe extern "C" fn(*mut c_void, *const c_void) -> c_int;
type FnOpen2 = unsafe extern "C" fn(*mut c_void, *const c_void, *mut *mut c_void) -> c_int;
type FnFreeCtx = unsafe extern "C" fn(*mut *mut c_void);
type FnPacketAlloc = unsafe extern "C" fn() -> *mut c_void;
type FnPacketFree = unsafe extern "C" fn(*mut *mut c_void);
type FnPacketFromData = unsafe extern "C" fn(*mut c_void, *mut u8, c_int) -> c_int;
type FnSend = unsafe extern "C" fn(*mut c_void, *const c_void) -> c_int;
type FnReceive = unsafe extern "C" fn(*mut c_void, *mut c_void) -> c_int;
type FnFrameAlloc = unsafe extern "C" fn() -> *mut c_void;
type FnFrameFree = unsafe extern "C" fn(*mut *mut c_void);
type FnMalloc = unsafe extern "C" fn(usize) -> *mut c_void;
type FnFree = unsafe extern "C" fn(*mut c_void);

unsafe fn put_i32(p: *mut c_void, off: usize, v: i32) {
    std::ptr::write_unaligned((p as *mut u8).add(off) as *mut i32, v);
}
unsafe fn put_ptr(p: *mut c_void, off: usize, v: *mut u8) {
    std::ptr::write_unaligned((p as *mut u8).add(off) as *mut *mut u8, v);
}
unsafe fn get_i32(p: *const c_void, off: usize) -> i32 {
    std::ptr::read_unaligned((p as *const u8).add(off) as *const i32)
}
unsafe fn get_ptr(p: *const c_void, off: usize) -> *mut u8 {
    std::ptr::read_unaligned((p as *const u8).add(off) as *const *mut u8)
}
const PTR: usize = std::mem::size_of::<usize>();

fn codec_name_id(codec: &str) -> Option<(&'static str, i32)> {
    match codec {
        "V_MPEGH/ISO/HEVC" => Some(("hevc", 173)),
        "V_MPEG4/ISO/AVC" => Some(("h264", 27)),
        "V_VP9" => Some(("libvpx-vp9", 167)),
        "V_VP8" => Some(("libvpx", 139)),
        "V_MPEG2" => Some(("mpeg2video", 2)),
        "V_MPEG4/ISO/ASP" | "V_MPEG4/ISO/SP" => Some(("mpeg4", 12)),
        "V_AV1" => Some(("libdav1d", 225)),
        _ => None,
    }
}

pub struct Thumb { pub rgba: Vec<u8>, pub w: u32, pub h: u32, pub black: bool }

/// Extract a thumbnail at/before target_ms. max_w caps output width.
pub fn extract(path: &str, target_ms: i64, max_w: u32) -> Result<Thumb, String> {
    let d = demux_until(path, Some(target_ms))?;
    let (name, codec_id) = codec_name_id(&d.codec)
        .ok_or_else(|| format!("rust-thumb: codec {} unsupported", d.codec))?;
    // cluster at/before target (timestamps may carry a start offset;
    // relative choice still lands near the requested fraction)
    let mut idx = 0usize;
    for (i, c) in d.clusters.iter().enumerate() {
        if c.ts_ms <= target_ms { idx = i; } else { break; }
    }
    let mut packets = Vec::new();
    for ci in idx..d.clusters.len().min(idx + 3) {
        packets = cluster_packets(&d, &d.clusters[ci], 48);
        if !packets.is_empty() { break; }
    }
    if packets.is_empty() { return Err("rust-thumb: no video packets".into()); }

    let avcodec = Lib::open("libavcodec.so").ok_or("rust-thumb: libavcodec.so not found")?;
    let avutil = Lib::open("libavutil.so").ok_or("rust-thumb: libavutil.so not found")?;
    unsafe {
        let version: FnVersion = avcodec.sym("avcodec_version").ok_or("rust-thumb: no avcodec_version")?;
        let major = version() >> 16;
        if major != 60 && std::env::var("MX_THUMB_ALLOW_MAJOR").is_err() {
            return Err(format!("rust-thumb: libavcodec major {major}, expected 60"));
        }
        let find: FnFindDecoder = avcodec.sym("avcodec_find_decoder_by_name").unwrap();
        let cname = CString::new(name).unwrap();
        let codec = find(cname.as_ptr());
        if codec.is_null() { return Err(format!("rust-thumb: decoder {name} not in build")); }
        let alloc_ctx: FnAllocCtx = avcodec.sym("avcodec_alloc_context3").unwrap();
        let params_alloc: FnParamsAlloc = avcodec.sym("avcodec_parameters_alloc").unwrap();
        let params_free: FnParamsFree = avcodec.sym("avcodec_parameters_free").unwrap();
        let params_to_ctx: FnParamsToCtx = avcodec.sym("avcodec_parameters_to_context").unwrap();
        let open2: FnOpen2 = avcodec.sym("avcodec_open2").unwrap();
        let free_ctx: FnFreeCtx = avcodec.sym("avcodec_free_context").unwrap();
        let packet_alloc: FnPacketAlloc = avcodec.sym("av_packet_alloc").unwrap();
        let packet_free: FnPacketFree = avcodec.sym("av_packet_free").unwrap();
        let packet_from_data: FnPacketFromData = avcodec.sym("av_packet_from_data").unwrap();
        let send: FnSend = avcodec.sym("avcodec_send_packet").unwrap();
        let receive: FnReceive = avcodec.sym("avcodec_receive_frame").unwrap();
        let frame_alloc: FnFrameAlloc = avutil.sym("av_frame_alloc").unwrap();
        let frame_free: FnFrameFree = avutil.sym("av_frame_free").unwrap();
        let av_malloc: FnMalloc = avutil.sym("av_malloc").unwrap();
        let av_free: FnFree = avutil.sym("av_free").unwrap();

        let mut ctx = alloc_ctx(codec);
        if ctx.is_null() { return Err("rust-thumb: alloc ctx failed".into()); }
        // Set extradata/dimensions directly on AVCodecContext
        // (FFmpeg 6.0 offsets; parameters_to_context proved brittle).
        let (extra_off, size_off, width_off) = if PTR == 8 { (72, 80, 112) } else { (52, 56, 88) };
        if !d.private.is_empty() && d.codec != "V_VP9" && d.codec != "V_VP8" {
            let buf = av_malloc(d.private.len() + 64) as *mut u8;
            if buf.is_null() { free_ctx(&mut ctx);
                return Err("rust-thumb: av_malloc failed".into()); }
            std::ptr::copy_nonoverlapping(d.private.as_ptr(), buf, d.private.len());
            std::ptr::write_bytes(buf.add(d.private.len()), 0, 64);
            put_ptr(ctx, extra_off, buf);
            put_i32(ctx, size_off, d.private.len() as i32);
        }
        put_i32(ctx, width_off, d.w as i32);
        put_i32(ctx, width_off + 4, d.h as i32);
        let _ = (params_alloc, params_free, params_to_ctx, codec_id);
        // thread_count: keep 1 (one GOP, low RAM); skip loop filter for speed
        // offsets are deep in AVCodecContext; leave defaults instead.
        let r = open2(ctx, codec, std::ptr::null_mut());
        if r < 0 { free_ctx(&mut ctx); return Err(format!("rust-thumb: open2 {name} {r}")); }
        let mut frame = frame_alloc();
        let mut result: Result<Thumb, String> = Err("rust-thumb: no frame decoded".into());
        let mut fed = 0usize;
        'outer: for pkt in &packets {
            let mut p = packet_alloc();
            let buf = av_malloc(pkt.data.len() + 64) as *mut u8;
            if p.is_null() || buf.is_null() {
                if !buf.is_null() { av_free(buf as *mut c_void); }
                if !p.is_null() { packet_free(&mut p); }
                break;
            }
            std::ptr::copy_nonoverlapping(pkt.data.as_ptr(), buf, pkt.data.len());
            std::ptr::write_bytes(buf.add(pkt.data.len()), 0, 64);
            if packet_from_data(p, buf, pkt.data.len() as i32) < 0 {
                av_free(buf as *mut c_void); packet_free(&mut p); break;
            }
            // AVPacket flags offset: buf*, pts, dts, data*, size, stream_index, flags
            let flags_off = if PTR == 8 { 40 } else { 32 };
            if pkt.key { put_i32(p, flags_off, 1); } // AV_PKT_FLAG_KEY
            let sr = send(ctx, p);
            packet_free(&mut p);
            fed += 1;
            if sr < 0 && sr != -11 { // not EAGAIN
                result = Err(format!("rust-thumb: send_packet {sr} after {fed}"));
                break;
            }
            loop {
                let rr = receive(ctx, frame);
                if rr == 0 {
                    match frame_to_rgba(frame, max_w) {
                        Ok(t) => { result = Ok(t); break 'outer; }
                        Err(e) => { result = Err(e); break 'outer; }
                    }
                } else if rr == -11 { break; } // EAGAIN: feed more
                else {
                    result = Err(format!("rust-thumb: receive_frame {rr} after {fed} packets"));
                    break 'outer;
                }
            }
        }
        if result.is_err() {
            // flush
            let _ = send(ctx, std::ptr::null());
            if receive(ctx, frame) == 0 {
                if let Ok(t) = frame_to_rgba(frame, max_w) { result = Ok(t); }
            }
        }
        frame_free(&mut frame);
        free_ctx(&mut ctx);
        match &result {
            Ok(t) => diag(format!("rust-thumb ok {} {}x{} black={} packets={}",
                d.codec, t.w, t.h, t.black, fed)),
            Err(e) => diag(e.clone()),
        }
        result
    }
}

unsafe fn frame_to_rgba(frame: *mut c_void, max_w: u32) -> Result<Thumb, String> {
    // AVFrame: data[8]*, linesize[8]i32, extended_data*, width, height,
    // nb_samples, format
    let data_off = 0usize;
    let linesize_off = 8 * PTR;
    let width_off = linesize_off + 32 + PTR;
    let w = get_i32(frame, width_off);
    let h = get_i32(frame, width_off + 4);
    let fmt = get_i32(frame, width_off + 12);
    if w <= 0 || h <= 0 || w > 7680 || h > 4320 {
        return Err(format!("rust-thumb: bad frame {w}x{h} fmt={fmt}"));
    }
    let plane = |i: usize| get_ptr(frame, data_off + i * PTR);
    let stride = |i: usize| get_i32(frame, linesize_off + i * 4) as isize;
    let out_w = (w as u32).min(max_w.max(16));
    let out_h = ((h as u64 * out_w as u64) / w as u64).max(1) as u32;
    let mut rgba = vec![0u8; (out_w * out_h * 4) as usize];
    let mut luma_sum: u64 = 0;
    // sample kinds: 0=planar8, 1=planar10/16le, 2=nv12, 3=nv21
    let kind = match fmt {
        0 | 12 | 33 => 0,          // yuv420p / yuvj420p / yuva420p
        60 | 61 | 62 | 63 | 64 | 65 | 66 | 67 | 44 | 45 => 1,    // yuv420p10le / 16le / 422p10le / 444p10le
        23 => 2, 24 => 3,
        _ => return Err(format!("rust-thumb: pix_fmt {fmt} unsupported")),
    };
    let full_range = fmt == 12;
    for oy in 0..out_h {
        let sy = (oy as u64 * h as u64 / out_h as u64) as isize;
        for ox in 0..out_w {
            let sx = (ox as u64 * w as u64 / out_w as u64) as isize;
            let (y, u, v): (f32, f32, f32) = match kind {
                0 => {
                    let yy = *plane(0).offset(sy * stride(0) + sx) as f32;
                    let uu = *plane(1).offset((sy / 2) * stride(1) + sx / 2) as f32;
                    let vv = *plane(2).offset((sy / 2) * stride(2) + sx / 2) as f32;
                    (yy, uu, vv)
                }
                1 => {
                    let rd = |p: *mut u8, off: isize| -> f32 {
                        let v = std::ptr::read_unaligned(p.offset(off * 2) as *const u16);
                        (v >> 2) as f32 // 10-bit in low bits -> 8-bit scale approx
                    };
                    let yy = rd(plane(0), sy * (stride(0) / 2) + sx);
                    let uu = rd(plane(1), (sy / 2) * (stride(1) / 2) + sx / 2);
                    let vv = rd(plane(2), (sy / 2) * (stride(2) / 2) + sx / 2);
                    (yy, uu, vv)
                }
                _ => {
                    let yy = *plane(0).offset(sy * stride(0) + sx) as f32;
                    let base = (sy / 2) * stride(1) + (sx & !1);
                    let a = *plane(1).offset(base) as f32;
                    let b = *plane(1).offset(base + 1) as f32;
                    if kind == 2 { (yy, a, b) } else { (yy, b, a) }
                }
            };
            luma_sum += y as u64;
            // BT.709 integer fixed-point (Q16); full-range approx.
            let (yi, ui, vi) = (y as i32, u as i32, v as i32);
            let (yy, uu, vv) = if full_range {
                (yi, ui - 128, vi - 128)
            } else {
                (((yi - 16) * 76284 + 32768) >> 16,
                 ((ui - 128) * 76284) >> 16,
                 ((vi - 128) * 76284) >> 16)
            };
            let r = yy + ((117504 * vv + 32768) >> 16);
            let g = yy - ((13959 * uu + 32768) >> 16) - ((34931 * vv + 32768) >> 16);
            let b = yy + ((138609 * uu + 32768) >> 16);
            let o = ((oy * out_w + ox) * 4) as usize;
            rgba[o] = r.clamp(0, 255) as u8;
            rgba[o + 1] = g.clamp(0, 255) as u8;
            rgba[o + 2] = b.clamp(0, 255) as u8;
            rgba[o + 3] = 255;
        }
    }
    let black = luma_sum / (out_w as u64 * out_h as u64) < 24;
    Ok(Thumb { rgba, w: out_w, h: out_h, black })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn unlace_xiph() {
        let data = [1u8, 3, 10, 11, 12, 20, 21];
        assert_eq!(unlace(&data, 1), vec![(2, 3), (5, 2)]);
    }
    #[test]
    fn extract_env_file() {
        let Ok(path) = std::env::var("MX_THUMB_TEST_FILE") else { return };
        let t = extract(&path, 5000, 384).expect("extract");
        assert!(t.w > 0 && !t.black);
        eprintln!("thumb {}x{} diag={}", t.w, t.h, last_diag());
    }
    #[test]
    fn extract_bench_env() {
        let Ok(path) = std::env::var("MX_THUMB_BENCH_FILE") else { return };
        let max_w: u32 = std::env::var("MX_THUMB_BENCH_W").ok()
            .and_then(|s| s.parse().ok()).unwrap_or(384);
        let target: i64 = std::env::var("MX_THUMB_BENCH_MS").ok()
            .and_then(|s| s.parse().ok()).unwrap_or(5000);
        let n = 20;
        let t0 = std::time::Instant::now();
        for _ in 0..n {
            let t = extract(&path, target, max_w).expect("extract");
            assert!(t.w > 0 && !t.black);
        }
        eprintln!("bench avg {:.1} ms/thumb (n={n}, max_w={max_w}, target={target}ms)",
            t0.elapsed().as_secs_f64() * 1000.0 / n as f64);
    }
}

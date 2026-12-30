#[cfg(target_os = "android")]
#[link(name = "log")]
extern "C" {
    fn __android_log_write(priority: i32, tag: *const u8, msg: *const u8) -> i32;
}
fn diag(args: std::fmt::Arguments<'_>) {
    #[cfg(target_os = "android")]
    if let Ok(msg) = std::ffi::CString::new(args.to_string()) {
        unsafe {
            __android_log_write(4, b"CarFlacDiag\0".as_ptr(), msg.as_ptr().cast());
        }
    }
    #[cfg(not(target_os = "android"))]
    eprintln!("{args}");
}
mod dsf;
mod queue;
use claxon::FlacReader;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use oboe::{
    AudioOutputCallback, AudioOutputStreamSafe, AudioStream, AudioStreamAsync, AudioStreamBuilder,
    AudioStreamSafe, DataCallbackResult, Output, PerformanceMode, SharingMode, Stereo, StreamState,
};
use queue::is_audio;
use std::collections::VecDeque;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::Duration;

struct SharedAudio {
    ring: Mutex<VecDeque<f32>>,
    playing: AtomicBool,
    stop_flag: AtomicBool,
    duck_gain_bits: AtomicU64,
    output_gain_bits: AtomicUsize,
    sample_rate: AtomicUsize,
    channels: AtomicUsize,
    bits_per_sample: AtomicUsize,
    missing_frames: AtomicU64,
    played_frames: AtomicU64,
    total_frames: AtomicU64,
    // 곡이 바뀌거나 정지할 때마다 증가. ring 잠금을 잡은 상태에서만 변경한다.
    generation: AtomicU64,
}

impl SharedAudio {
    fn new() -> Self {
        Self {
            ring: Mutex::new(VecDeque::with_capacity(48_000 * 4)),
            playing: AtomicBool::new(false),
            stop_flag: AtomicBool::new(true),
            duck_gain_bits: AtomicU64::new(1.0_f64.to_bits()),
            output_gain_bits: AtomicUsize::new(1.0_f32.to_bits() as usize),
            sample_rate: AtomicUsize::new(48_000),
            channels: AtomicUsize::new(2),
            bits_per_sample: AtomicUsize::new(24),
            missing_frames: AtomicU64::new(0),
            played_frames: AtomicU64::new(0),
            total_frames: AtomicU64::new(0),
            generation: AtomicU64::new(0),
        }
    }

    fn set_duck_gain(&self, gain: f32) {
        self.duck_gain_bits
            .store((gain as f64).to_bits(), Ordering::Relaxed);
    }

    fn duck_gain(&self) -> f32 {
        f64::from_bits(self.duck_gain_bits.load(Ordering::Relaxed)) as f32
    }
}

// Compress only the boosted peaks above the knee, leaving the 0 dB path untouched.
fn boost_sample(sample: f32, gain: f32) -> f32 {
    let amplified = sample * gain;
    let magnitude = amplified.abs();
    if magnitude <= 0.8 {
        return amplified;
    }
    let excess = magnitude - 0.8;
    (0.8 + 0.2 * excess / (0.2 + excess)).copysign(amplified)
}

struct FlacCallback {
    shared: Arc<SharedAudio>,
}

impl AudioOutputCallback for FlacCallback {
    type FrameType = (f32, Stereo);

    fn on_audio_ready(
        &mut self,
        _stream: &mut dyn AudioOutputStreamSafe,
        frames: &mut [(f32, f32)],
    ) -> DataCallbackResult {
        if !self.shared.playing.load(Ordering::Relaxed) {
            for frame in frames.iter_mut() {
                *frame = (0.0, 0.0);
            }
            return DataCallbackResult::Continue;
        }

        let gain = self.shared.duck_gain();
        let boost = f32::from_bits(self.shared.output_gain_bits.load(Ordering::Relaxed) as u32);
        let mut ring = self.shared.ring.lock().unwrap();
        // 실제로 출력한 프레임만 재생 시간에 반영
        let available = (ring.len() / 2).min(frames.len()) as u64;
        if available < frames.len() as u64 {
            self.shared
                .missing_frames
                .fetch_add(frames.len() as u64 - available, Ordering::Relaxed);
        }
        self.shared
            .played_frames
            .fetch_add(available, Ordering::Relaxed);
        for frame in frames.iter_mut() {
            let l = ring.pop_front().unwrap_or(0.0);
            let r = ring.pop_front().unwrap_or(0.0);
            *frame = if boost == 1.0 {
                (l * gain, r * gain)
            } else {
                (boost_sample(l, boost) * gain, boost_sample(r, boost) * gain)
            };
        }
        DataCallbackResult::Continue
    }
}

struct PlayerState {
    shared: Arc<SharedAudio>,
    stream: Option<AudioStreamAsync<Output, FlacCallback>>,
    stream_rate: u32,
    dsd_rate: u32,
    read_error: bool,
    playlist: Vec<PathBuf>,
    current_index: usize,
    queue_revision: u64,
    scan: Option<Arc<AtomicBool>>,
}

impl PlayerState {
    fn new() -> Self {
        Self {
            shared: Arc::new(SharedAudio::new()),
            stream: None,
            stream_rate: 0,
            dsd_rate: 0,
            read_error: false,
            playlist: Vec::new(),
            current_index: 0,
            queue_revision: 0,
            scan: None,
        }
    }

    fn ensure_stream(&mut self, target_rate: u32) -> Result<(), String> {
        if self.stream_rate == target_rate
            && self.stream.as_ref().is_some_and(|s| {
                matches!(s.get_state(), StreamState::Started | StreamState::Starting)
            })
        {
            return Ok(());
        }
        if let Some(mut old) = self.stream.take() {
            let status = old.get_state();
            diag(format_args!(
                "output_reopen previous={status:?} rate={target_rate}"
            ));
            if !matches!(
                status,
                StreamState::Closed | StreamState::Closing | StreamState::Disconnected
            ) {
                let _ = old.close();
            }
        }
        let callback = FlacCallback {
            shared: Arc::clone(&self.shared),
        };
        let mut stream = AudioStreamBuilder::default()
            .set_direction::<Output>()
            .set_channel_count::<Stereo>()
            .set_format::<f32>()
            .set_sample_rate(target_rate as i32)
            .set_performance_mode(PerformanceMode::LowLatency)
            .set_sharing_mode(SharingMode::Shared)
            .set_callback(callback)
            .open_stream()
            .map_err(|e| format!("oboe open failed: {e:?}"))?;
        stream
            .start()
            .map_err(|e| format!("oboe start failed: {e:?}"))?;
        self.stream_rate = target_rate;
        self.stream = Some(stream);
        Ok(())
    }

    fn stop(&mut self) {
        diag(format_args!(
            "reset index={} played={} short_frames={}",
            self.current_index,
            self.shared.played_frames.load(Ordering::Relaxed),
            self.shared.missing_frames.swap(0, Ordering::Relaxed)
        ));
        self.read_error = false;
        // 세대 증가와 큐 비우기를 같은 잠금 안에서 처리해야
        // 이전 디코더가 그 사이에 데이터를 넣지 못한다.
        let mut ring = self.shared.ring.lock().unwrap();
        self.shared.generation.fetch_add(1, Ordering::SeqCst);
        self.shared.stop_flag.store(true, Ordering::SeqCst);
        self.shared.playing.store(false, Ordering::SeqCst);
        self.shared.played_frames.store(0, Ordering::Relaxed);
        ring.clear();
    }

    fn play_index(&mut self, idx: usize) -> Result<(), String> {
        let result = self.open_track(idx, 0, true);
        if let Err(e) = &result {
            diag(format_args!("track_error index={idx} cause={e}"));
        }
        result
    }
    fn open_track(&mut self, idx: usize, ms: u64, resume: bool) -> Result<(), String> {
        if self.playlist.is_empty() || idx >= self.playlist.len() {
            return Err("empty playlist".to_string());
        }
        self.stop();
        self.current_index = idx;
        let path = self.playlist[idx].clone();

        self.dsd_rate = 0;
        let mut flac = None;
        let mut dsf = None;
        let (src_rate, src_ch, bps, total_samples) = if path
            .extension()
            .is_some_and(|s| s.eq_ignore_ascii_case("dsf"))
        {
            let mut reader = dsf::Dsf::open(&path).map_err(|e| e.to_string())?;
            let rate = if self.ensure_stream(88200).is_ok() {
                88200
            } else {
                self.ensure_stream(48000)?;
                48000
            };
            reader.configure(rate);
            self.dsd_rate = reader.rate;
            let info = (rate, reader.channels, 1, reader.frames);
            dsf = Some(reader);
            info
        } else {
            let reader = FlacReader::open(&path).map_err(|e| format!("flac open: {e}"))?;
            let info = reader.streaminfo();
            flac = Some(reader);
            (
                info.sample_rate,
                info.channels as usize,
                info.bits_per_sample,
                info.samples.unwrap_or(0),
            )
        };
        let target =
            (ms.saturating_mul(src_rate as u64) / 1000).min(total_samples.saturating_sub(1));
        if let Some(d) = dsf.as_mut() {
            if target > 0 {
                d.start_at(target).map_err(|e| e.to_string())?;
            }
        }
        let scale = 1.0_f32 / ((1_i64 << (bps.saturating_sub(1))) as f32);
        self.shared
            .sample_rate
            .store(src_rate as usize, Ordering::Relaxed);
        self.shared.channels.store(src_ch, Ordering::Relaxed);
        self.shared
            .bits_per_sample
            .store(bps as usize, Ordering::Relaxed);
        self.shared.stop_flag.store(false, Ordering::SeqCst);
        self.shared.played_frames.store(target, Ordering::Relaxed);
        self.shared
            .total_frames
            .store(total_samples, Ordering::Relaxed);

        if let Err(err) = self.ensure_stream(src_rate) {
            self.stop();
            return Err(err);
        }
        self.shared.playing.store(resume, Ordering::SeqCst);

        let shared = Arc::clone(&self.shared);
        diag(format_args!(
            "track_start index={idx} dsf={} rate={src_rate} frames={total_samples:?}",
            dsf.is_some()
        ));
        let max_ring = (src_rate as usize) * 2 * 2;
        let mut my_gen = self.shared.generation.load(Ordering::SeqCst);
        thread::spawn(move || watch_output(my_gen));

        thread::spawn(move || {
            let stale = |g: u64| shared.generation.load(Ordering::SeqCst) != g;
            let mut skip = 0;
            if target > 0 {
                if let Some(reader) = flac.as_mut() {
                    // Decode whole blocks without interleaving skipped audio.
                    let limit = u64::from(reader.streaminfo().max_block_size).max(1);
                    let mut left = target;
                    let mut buf = Vec::new();
                    let mut blocks = reader.blocks();
                    while left >= limit {
                        if stale(my_gen) {
                            return;
                        }
                        match blocks.read_next_or_eof(buf) {
                            Ok(Some(b)) if b.duration() > 0 && b.duration() as u64 <= left => {
                                left -= b.duration() as u64;
                                buf = b.into_buffer();
                            }
                            _ => {
                                seek_failure(my_gen);
                                return;
                            }
                        }
                    }
                    skip = left * src_ch as u64;
                }
                diag(format_args!("seek_ready frame={target}"));
            }
            let mut samples = flac.as_mut().map(|reader| reader.samples());
            if let Some(it) = samples.as_mut() {
                for _ in 0..skip {
                    if !matches!(it.next(), Some(Ok(_))) {
                        seek_failure(my_gen);
                        return;
                    }
                }
            }
            let mut frame_buf = vec![0_i32; src_ch.max(1)];

            let stale = |my_gen: u64| shared.generation.load(Ordering::SeqCst) != my_gen;

            let mut heartbeat = std::time::Instant::now();
            loop {
                if heartbeat.elapsed().as_secs() >= 30 {
                    heartbeat = std::time::Instant::now();
                    diag(format_args!(
                        "index={idx} playing={} played={} short_frames={} buffered={}",
                        shared.playing.load(Ordering::Relaxed),
                        shared.played_frames.load(Ordering::Relaxed),
                        shared.missing_frames.load(Ordering::Relaxed),
                        shared.ring.lock().unwrap().len() / 2
                    ));
                }
                if stale(my_gen) {
                    return;
                }
                if shared.ring.lock().unwrap().len() >= max_ring {
                    thread::sleep(Duration::from_millis(8));
                    continue;
                }

                let mut batch = Vec::with_capacity(2048);
                let mut ended = false;
                'fill: for _ in 0..1024 {
                    if let Some(reader) = dsf.as_mut() {
                        match reader.next_frame() {
                            Ok(Some(pair)) => {
                                batch.extend_from_slice(&pair);
                                continue;
                            }
                            Err(e) => {
                                diag(format_args!("dsf_failed index={idx} error={e:?}"));
                                let mut st = state().lock().unwrap();
                                if !stale(my_gen) {
                                    st.stop();
                                    st.read_error = true;
                                }
                                return;
                            }
                            Ok(None) => {
                                ended = true;
                                break 'fill;
                            }
                        }
                    }
                    for slot in frame_buf.iter_mut() {
                        match samples.as_mut().and_then(|s| s.next()) {
                            Some(Ok(v)) => *slot = v,
                            Some(Err(e)) => {
                                diag(format_args!("flac_error index={idx} error={e:?}"));
                                ended = true;
                                break 'fill;
                            }
                            None => {
                                ended = true;
                                break 'fill;
                            }
                        }
                    }
                    let l = (frame_buf[0] as f32) * scale;
                    let r = if src_ch >= 2 {
                        (frame_buf[1] as f32) * scale
                    } else {
                        l
                    };
                    batch.push(l);
                    batch.push(r);
                }

                // 잠금을 잡은 뒤 다시 확인하고 넣는다.
                let mut ring = shared.ring.lock().unwrap();
                if stale(my_gen) {
                    return;
                }
                ring.extend(batch);
                if ended {
                    drop(ring);
                    diag(format_args!("decoder_end index={idx}"));
                    // The decoder reaches EOF before the device consumes the final buffer.
                    loop {
                        if stale(my_gen) {
                            return;
                        }
                        let mut st = state().lock().unwrap();
                        if stale(my_gen) {
                            return;
                        }
                        if st.shared.playing.load(Ordering::SeqCst)
                            && st.shared.ring.lock().unwrap().is_empty()
                        {
                            let next = st.current_index + 1;
                            if next < st.playlist.len() {
                                diag(format_args!("auto_next index={next}"));
                                if st.play_index(next).is_ok() {
                                    return;
                                }
                                // An unreadable track must not abort the remaining queue.
                                my_gen = shared.generation.load(Ordering::SeqCst);
                                st.shared.playing.store(true, Ordering::SeqCst);
                                st.shared.stop_flag.store(false, Ordering::SeqCst);
                            } else if st.scan.is_none() {
                                st.stop();
                                diag(format_args!("queue_end"));
                                st.current_index = 0;
                                return;
                            }
                        }
                        drop(st);
                        thread::sleep(Duration::from_millis(15));
                    }
                }
            }
        });

        Ok(())
    }
}

// Never run stream close/open on the Oboe callback thread.
fn watch_output(g: u64) {
    let mut last = None;
    let mut failures = 0;
    loop {
        thread::sleep(Duration::from_millis(1200));
        let mut st = state().lock().unwrap();
        if st.shared.generation.load(Ordering::SeqCst) != g {
            return;
        }
        let played = st.shared.played_frames.load(Ordering::Relaxed);
        if !st.shared.playing.load(Ordering::SeqCst) || st.shared.ring.lock().unwrap().is_empty() {
            last = None;
            failures = 0;
            continue;
        }
        if last == Some(played) {
            if failures >= 3 {
                st.shared.playing.store(false, Ordering::SeqCst);
                st.stream_rate = 0;
                diag(format_args!("output_stalled paused frame={played}"));
                continue;
            }
            failures += 1;
            st.stream_rate = 0;
            diag(format_args!(
                "output_stalled retry={failures} frame={played}"
            ));
            if let Err(e) = st.restore_output() {
                diag(format_args!("output_failed {e}"));
            }
        } else {
            if failures > 0 {
                diag(format_args!("output_recovered frame={played}"));
            }
            failures = 0;
        }
        last = Some(played);
    }
}
impl PlayerState {
    fn restore_output(&mut self) -> Result<(), String> {
        let rate = self.shared.sample_rate.load(Ordering::Relaxed) as u32;
        self.ensure_stream(rate)
    }
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_pauseOutput(
    _env: JNIEnv,
    _cls: JClass,
    interrupt: jboolean,
) -> jboolean {
    let mut st = state().lock().unwrap();
    if interrupt == JNI_TRUE {
        st.stream_rate = 0;
    }
    let was = st.shared.playing.swap(false, Ordering::SeqCst);
    diag(format_args!(
        "pause interrupt={interrupt} playing={was} frame={}",
        st.shared.played_frames.load(Ordering::Relaxed)
    ));
    if was {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

fn state() -> &'static Mutex<PlayerState> {
    static STATE: OnceLock<Mutex<PlayerState>> = OnceLock::new();
    STATE.get_or_init(|| Mutex::new(PlayerState::new()))
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_listDirectory(
    mut env: JNIEnv,
    _cls: JClass,
    dir_path: JString,
) -> jstring {
    let input: String = env
        .get_string(&dir_path)
        .map(|s| s.into())
        .unwrap_or_else(|_| "/storage/emulated/0/Music".to_string());

    let mut dirs = Vec::new();
    let mut flacs = Vec::new();

    let failure = || {
        env.new_string("!READ_ERROR")
            .expect("jni string")
            .into_raw()
    };
    {
        let Ok(entries) = fs::read_dir(&input) else {
            return failure();
        };
        for item in entries {
            let Ok(entry) = item else { return failure() };
            let p = entry.path();
            let name = entry.file_name().to_string_lossy().to_string();
            if name.starts_with('.') {
                continue;
            }
            if p.is_dir() {
                dirs.push(format!("D\t{}\t{}", name, p.to_string_lossy()));
            } else if is_audio(&p) {
                flacs.push(format!("F\t{}\t{}", name, p.to_string_lossy()));
            }
        }
    }

    dirs.sort_by_key(|a| a.to_lowercase());
    flacs.sort_by_key(|a| a.to_lowercase());
    dirs.extend(flacs);

    let joined = dirs.join("\n");
    env.new_string(joined).expect("jni string").into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_playFileInDir(
    mut env: JNIEnv,
    _cls: JClass,
    file_path: JString,
) -> jboolean {
    let target_str: String = match env.get_string(&file_path) {
        Ok(s) => s.into(),
        Err(_) => return JNI_FALSE,
    };
    let target = PathBuf::from(&target_str);
    let parent = match target.parent() {
        Some(p) => p,
        None => return JNI_FALSE,
    };

    let Some(files) = queue::first(&target) else {
        return JNI_FALSE;
    };
    let start = parent.to_owned();
    let mut st = state().lock().unwrap();
    if let Some(old) = st.scan.take() {
        old.store(true, Ordering::Release);
    }
    st.playlist = files;
    st.queue_revision = st.queue_revision.wrapping_add(1);
    if st.play_index(0).is_err() {
        return JNI_FALSE;
    }
    let token = Arc::new(AtomicBool::new(false));
    st.scan = Some(token.clone());
    thread::spawn(move || {
        let more = queue::remaining(&queue::volume(&start), &start, || {
            token.load(Ordering::Acquire)
        });
        let mut st = state().lock().unwrap();
        if !token.load(Ordering::Acquire) {
            diag(format_args!("scan_done additional={}", more.len()));
            queue::merge_discovered(&mut st.playlist, more);
            st.queue_revision = st.queue_revision.wrapping_add(1);
            st.scan = None;
        }
    });
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_queueVersion(
    _env: JNIEnv, _cls: JClass,
) -> jlong {
    state().lock().unwrap().queue_revision as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_queueSnapshot(
    env: JNIEnv, _cls: JClass,
) -> jstring {
    // Copy only on queue changes; do the string work outside the playback mutex.
    let (revision, playlist) = {
        let st = state().lock().unwrap();
        (st.queue_revision, st.playlist.clone())
    };
    let mut snapshot = revision.to_string();
    for path in playlist {
        snapshot.push('\0');
        snapshot.push_str(&path.to_string_lossy());
    }
    env.new_string(snapshot).expect("jni queue string").into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_enqueueFile(
    mut env: JNIEnv, _cls: JClass, file_path: JString, next: jboolean,
) -> jboolean {
    let Ok(value) = env.get_string(&file_path) else { return JNI_FALSE };
    let path = PathBuf::from(String::from(value));
    if !is_audio(&path) || !path.is_file() { return JNI_FALSE; }
    let mut st = state().lock().unwrap();
    let current = st.current_index;
    queue::enqueue(&mut st.playlist, current, path, next == JNI_TRUE);
    st.queue_revision = st.queue_revision.wrapping_add(1);
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_playQueueItem(
    mut env: JNIEnv, _cls: JClass, index: jint, file_path: JString,
) -> jboolean {
    let Ok(value) = env.get_string(&file_path) else { return JNI_FALSE };
    if index < 0 { return JNI_FALSE; }
    let path = PathBuf::from(String::from(value));
    let mut st = state().lock().unwrap();
    let idx = index as usize;
    // Guard against selecting the wrong file if the queue changed while scrolling.
    if st.playlist.get(idx) != Some(&path) { return JNI_FALSE; }
    if st.play_index(idx).is_ok() { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_clearQueue(
    _env: JNIEnv, _cls: JClass,
) {
    let mut st = state().lock().unwrap();
    if let Some(scan) = st.scan.take() { scan.store(true, Ordering::Release); }
    let current = st.current_index;
    if st.shared.stop_flag.load(Ordering::Relaxed) {
        st.playlist.clear();
    } else {
        queue::retain_current(&mut st.playlist, current);
    }
    st.current_index = 0;
    st.queue_revision = st.queue_revision.wrapping_add(1);
}

fn seek_failure(g: u64) {
    let mut st = state().lock().unwrap();
    if st.shared.generation.load(Ordering::SeqCst) == g {
        diag(format_args!("seek_failed"));
        st.stop();
        st.read_error = true;
    }
}
#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_seek(
    mut env: JNIEnv,
    _cls: JClass,
    path: JString,
    ms: i64,
) -> jboolean {
    let Ok(name) = env.get_string(&path) else {
        return JNI_FALSE;
    };
    let mut st = state().lock().unwrap();
    let idx = st.current_index;
    if st.playlist.get(idx) != Some(&PathBuf::from(String::from(name)))
        || ms < 0
        || st.shared.total_frames.load(Ordering::Relaxed) == 0
    {
        return JNI_FALSE;
    }
    let play = st.shared.playing.load(Ordering::SeqCst);
    diag(format_args!("seek index={idx} ms={ms} resume={play}"));
    if let Err(e) = st.open_track(idx, ms as u64, play) {
        diag(format_args!("seek_error {e}"));
        st.stop();
        st.read_error = true;
        return JNI_FALSE;
    }
    JNI_TRUE
}
#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_togglePlayPause(
    _env: JNIEnv,
    _cls: JClass,
) -> jboolean {
    let mut st = state().lock().unwrap();
    if st.shared.stop_flag.load(Ordering::Relaxed) {
        if st.playlist.is_empty() {
            return JNI_FALSE;
        }
        let idx = st.current_index.min(st.playlist.len() - 1);
        return if st.play_index(idx).is_ok() {
            JNI_TRUE
        } else {
            JNI_FALSE
        };
    }
    let now = !st.shared.playing.load(Ordering::Relaxed);
    if now {
        if let Err(e) = st.restore_output() {
            diag(format_args!("resume_error {e}"));
            return JNI_FALSE;
        }
    }
    st.shared.playing.store(now, Ordering::SeqCst);
    if now {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_stop(_env: JNIEnv, _cls: JClass) {
    let mut st = state().lock().unwrap();
    st.stop();
}
#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_next(
    _env: JNIEnv,
    _cls: JClass,
) -> jboolean {
    let mut st = state().lock().unwrap();
    if st.playlist.is_empty() {
        return JNI_FALSE;
    }
    let next_idx = (st.current_index + 1) % st.playlist.len();
    if st.play_index(next_idx).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}
#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_prev(
    _env: JNIEnv,
    _cls: JClass,
) -> jboolean {
    let mut st = state().lock().unwrap();
    if st.playlist.is_empty() {
        return JNI_FALSE;
    }
    let prev_idx = if st.current_index == 0 {
        st.playlist.len() - 1
    } else {
        st.current_index - 1
    };
    if st.play_index(prev_idx).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}
#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_setOutputBoost(
    _env: JNIEnv,
    _cls: JClass,
    decibels: jint,
) {
    let gain = 10.0_f32.powf(decibels.clamp(0, 6) as f32 / 20.0);
    state()
        .lock()
        .unwrap()
        .shared
        .output_gain_bits
        .store(gain.to_bits() as usize, Ordering::Relaxed);
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_setDucking(
    _env: JNIEnv,
    _cls: JClass,
    ducked: jboolean,
) {
    let st = state().lock().unwrap();
    st.shared
        .set_duck_gain(if ducked == JNI_TRUE { 0.25 } else { 1.0 });
}
#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_pollStatus<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
) -> jstring {
    let st = state().lock().unwrap();
    let state_label = if st.read_error {
        "READ_ERROR"
    } else if st.shared.stop_flag.load(Ordering::Relaxed) {
        "STOP"
    } else if st.shared.playing.load(Ordering::Relaxed) {
        "PLAY"
    } else {
        "PAUSE"
    };
    let title = st
        .playlist
        .get(st.current_index)
        .and_then(|p| p.file_name())
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "---".to_string());
    let bps = st.shared.bits_per_sample.load(Ordering::Relaxed);
    let sr = st.shared.sample_rate.load(Ordering::Relaxed);
    let ch = st.shared.channels.load(Ordering::Relaxed);
    let sr_u64 = (sr.max(1)) as u64;
    let played = st.shared.played_frames.load(Ordering::Relaxed);
    let total = st.shared.total_frames.load(Ordering::Relaxed);
    let elapsed_ms = played.saturating_mul(1000) / sr_u64;
    let total_ms = total.saturating_mul(1000) / sr_u64;
    let folder = st
        .playlist
        .get(st.current_index)
        .and_then(|p| p.parent())
        .and_then(|d| d.file_name())
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "LOCAL FLAC".to_string());
    let path = st
        .playlist
        .get(st.current_index)
        .map(|p| p.to_string_lossy())
        .unwrap_or_default();
    let description = if st.dsd_rate > 0 {
        format!(
            "DSD{} {:.4}MHz → PCM {:.1}kHz F32",
            st.dsd_rate / 44100,
            st.dsd_rate as f64 / 1e6,
            sr as f64 / 1000.
        )
    } else {
        format!("{}bit/{:.1}kHz/{}ch", bps, sr as f32 / 1000., ch)
    };
    let line = format!(
        "{}|{}|{}|{}/{}|{}|{}|{}|{}",
        state_label,
        title.replace('|', "｜"),
        description,
        if st.playlist.is_empty() {
            0
        } else {
            st.current_index + 1
        },
        st.playlist.len(),
        elapsed_ms,
        total_ms,
        folder.replace('|', "｜"),
        path
    );
    env.new_string(line).unwrap().into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_carflac_tui_NativeEngine_versionCode(
    _env: JNIEnv,
    _cls: JClass,
) -> jint {
    2
}

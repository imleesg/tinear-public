// Streaming DSF v1, uncompressed mono/stereo. No allocation in the output callback.
use std::{
    f64::consts::PI,
    fs::File,
    io::{self, Read, Seek, SeekFrom},
    path::Path,
};
const MID: u64 = 352800;
const BLOCK: usize = 4096;

#[derive(Default)]
struct Cic {
    sums: [u32; 5],
    history: [u32; 5],
}
impl Cic {
    // Five box filters cascaded. Modulo arithmetic cancels in the comb stages.
    fn push(&mut self, byte: u8, lsb: bool) {
        let mut bits = if lsb { byte } else { byte.reverse_bits() };
        for _ in 0..8 {
            let mut x = if bits & 1 == 0 { u32::MAX } else { 1 };
            for a in &mut self.sums {
                *a = a.wrapping_add(x);
                x = *a;
            }
            bits >>= 1;
        }
    }
    fn take(&mut self) -> i32 {
        let mut x = self.sums[4];
        for h in &mut self.history {
            let old = *h;
            *h = x;
            x = x.wrapping_sub(old);
        }
        x as i32
    }
}
pub struct Dsf {
    file: File,
    path: std::path::PathBuf,
    header: [u8; 92],
    length: u64,
    block: Vec<u8>,
    offset: usize,
    lsb: bool,
    pub channels: usize,
    pub rate: u32,
    bits: u64,
    consumed: u64,
    cic: [Cic; 2],
    step: usize,
    coeff: Vec<Vec<f32>>,
    ring: Vec<[f32; 2]>,
    head: usize,
    filled: u64,
    pub frames: u64,
    out: u64,
    pos: u64,
}
fn bad() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid or unsupported DSF")
}
impl Dsf {
    pub fn open(path: &Path) -> io::Result<Self> {
        let mut file = File::open(path)?;
        let mut h = [0; 92];
        file.read_exact(&mut h)?;
        let u = |i: usize| u32::from_le_bytes(h[i..i + 4].try_into().unwrap());
        let q = |i: usize| u64::from_le_bytes(h[i..i + 8].try_into().unwrap());
        let channels = u(52) as usize;
        let rate = u(56);
        let bits = q(64);
        let len = file.metadata()?.len();
        if &h[..4] != b"DSD "
            || q(4) != 28
            || &h[28..32] != b"fmt "
            || q(32) != 52
            || u(40) != 1
            || u(44) != 0
            || !(1..=2).contains(&channels)
            || !matches!(rate, 2822400 | 5644800 | 11289600)
            || !matches!(u(60), 1 | 8)
            || bits == 0
            || bits > rate as u64 * 86400 * 7
            || u(72) != 4096
            || &h[80..84] != b"data"
        {
            return Err(bad());
        }
        let bytes = bits.div_ceil(32768) * 4096 * channels as u64;
        if q(84) < bytes + 12 || len < 92 + bytes || (q(20) != 0 && q(20) < 92 + bytes) {
            return Err(bad());
        }
        Ok(Self {
            file,
            path: path.to_owned(),
            header: h,
            length: len,
            block: vec![0; BLOCK * channels],
            offset: BLOCK,
            lsb: u(60) == 1,
            channels,
            rate,
            bits,
            consumed: 0,
            cic: Default::default(),
            step: rate as usize / MID as usize,
            coeff: vec![],
            ring: vec![],
            head: 0,
            filled: 0,
            frames: 0,
            out: 0,
            pos: 0,
        })
    }
    pub fn configure(&mut self, out: u32) {
        assert!(matches!(out, 88200 | 48000));
        self.out = out as u64;
        self.frames = (self.bits * self.out).div_ceil(self.rate as u64);
        let (n, cut, phases) = if out == 88200 {
            (128, 30500., 1)
        } else {
            (512, 22000., 20)
        };
        self.ring = vec![[0.; 2]; n * 2];
        // Windowed-sinc polyphase FIR. Fractional center accounts for CIC group delay.
        let delay = 1.5 * (self.step - 1) as f64 / self.step as f64;
        for phase in 0..phases {
            let mut v = Vec::with_capacity(n);
            for i in 0..n {
                let x = i as f64 - (n / 2) as f64 - delay - phase as f64 / phases as f64;
                let a = PI * x * 2. / n as f64;
                let win = 0.35875
                    + 0.48829 * a.cos()
                    + 0.14128 * (2. * a).cos()
                    + 0.01168 * (3. * a).cos();
                let z = 2. * PI * cut * x / MID as f64;
                v.push((win * if z.abs() < 1e-10 { 1. } else { z.sin() / z }) as f32)
            }
            let sum = v.iter().sum::<f32>() * (self.step as f32).powi(5);
            for w in &mut v {
                *w *= 0.8 / sum; // DSD reconstruction headroom
            }
            self.coeff.push(v);
        }
    }
    // A failed read_exact may have consumed only part of the block.
    // Reopen at the block boundary before advancing the filter state.
    fn refill(&mut self) -> io::Result<()> {
        let mut error = match self.file.read_exact(&mut self.block) {
            Ok(()) => return Ok(()),
            Err(e) => e,
        };
        let offset = 92 + self.consumed / 8 * self.channels as u64;
        for ms in [100, 300, 800] {
            #[cfg(target_os = "android")]
            crate::diag(format_args!(
                "dsf_retry offset={offset} wait_ms={ms} error={error:?}"
            ));
            std::thread::sleep(std::time::Duration::from_millis(ms));
            let retry = (|| -> io::Result<File> {
                let mut file = File::open(&self.path)?;
                let mut h = [0; 92];
                file.read_exact(&mut h)?;
                if h != self.header || file.metadata()?.len() != self.length {
                    return Err(bad());
                }
                file.seek(SeekFrom::Start(offset))?;
                file.read_exact(&mut self.block)?;
                Ok(file)
            })();
            match retry {
                Ok(file) => {
                    #[cfg(target_os = "android")]
                    crate::diag(format_args!("dsf_recovered offset={offset}"));
                    self.file = file;
                    return Ok(());
                }
                Err(e) => error = e,
            }
        }
        Err(error)
    }
    fn mid(&mut self) -> io::Result<[f32; 2]> {
        for _ in 0..self.step / 8 {
            if self.consumed < self.bits && self.offset == BLOCK {
                self.refill()?;
                self.offset = 0
            }
            let left = self.bits.saturating_sub(self.consumed);
            for c in 0..self.channels {
                if left >= 8 {
                    self.cic[c].push(self.block[c * BLOCK + self.offset], self.lsb)
                } else {
                    let b = if left == 0 {
                        0
                    } else {
                        self.block[c * BLOCK + self.offset]
                    };
                    for j in 0..8 {
                        let mut x = if j >= left {
                            0
                        } else if b & (1 << if self.lsb { j } else { 7 - j }) != 0 {
                            1
                        } else {
                            u32::MAX
                        };
                        for a in &mut self.cic[c].sums {
                            *a = a.wrapping_add(x);
                            x = *a;
                        }
                    }
                }
            }
            self.offset += 1;
            self.consumed += 8;
        }
        let l = self.cic[0].take() as f32;
        Ok([
            l,
            if self.channels == 1 {
                l
            } else {
                self.cic[1].take() as f32
            },
        ])
    }
    // On a freshly configured reader, prime both filters before the target.
    pub fn start_at(&mut self, frame: u64) -> io::Result<()> {
        let prior = (frame * MID / self.out).saturating_sub(self.ring.len() as u64 + 8);
        let block = BLOCK as u64 * 8;
        self.consumed = prior * self.step as u64 / block * block;
        self.filled = self.consumed / self.step as u64;
        self.pos = frame;
        self.file.seek(SeekFrom::Start(
            92 + self.consumed / 8 * self.channels as u64,
        ))?;
        Ok(())
    }
    pub fn next_frame(&mut self) -> io::Result<Option<[f32; 2]>> {
        if self.pos >= self.frames {
            return Ok(None);
        }
        let time = self.pos * MID;
        let n = self.ring.len() / 2;
        while self.filled < time / self.out + (n / 2) as u64 {
            let pair = self.mid()?;
            self.ring[self.head] = pair;
            self.ring[self.head + n] = pair;
            self.head = (self.head + 1) % n;
            self.filled += 1;
        }
        let phase = ((time % self.out) * self.coeff.len() as u64 / self.out) as usize;
        let mut l = 0.;
        let mut r = 0.;
        for (s, w) in self.ring[self.head..self.head + n]
            .iter()
            .zip(&self.coeff[phase])
        {
            l += s[0] * w;
            r += s[1] * w;
        }
        self.pos += 1;
        Ok(Some([l.clamp(-1., 1.), r.clamp(-1., 1.)]))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn conversion() {
        for rate in [2822400u32, 5644800, 11289600] {
            let file = std::env::temp_dir().join(format!("dsf-{}-{rate}", std::process::id()));
            let mut data = vec![0u8; 92 + 8192 * 8];
            let len = data.len() as u64;
            data[..4].copy_from_slice(b"DSD ");
            data[28..32].copy_from_slice(b"fmt ");
            data[80..84].copy_from_slice(b"data");
            for (i, v) in [
                (4, 28u64),
                (12, len),
                (32, 52),
                (64, 8 * 32768 - 17),
                (84, len - 80),
            ] {
                data[i..i + 8].copy_from_slice(&v.to_le_bytes())
            }
            for (i, v) in [
                (40, 1u32),
                (48, 2),
                (52, 2),
                (56, rate),
                (60, 1),
                (72, 4096),
            ] {
                data[i..i + 4].copy_from_slice(&v.to_le_bytes())
            }
            let mut error = 0.;
            for i in 0..8 * 32768 {
                let x = 0.4 * (2. * PI * i as f64 * 1000. / rate as f64).sin();
                error += x;
                let val = error >= 0.;
                error -= if val { 1. } else { -1. };
                let j = 92 + i / 32768 * 8192 + i % 32768 / 8;
                if val {
                    data[j] |= 1 << (i % 8)
                }
                data[j + 4096] = 0x69;
            }
            std::fs::write(&file, &data).unwrap();
            for out in [88200, 48000] {
                let mut d = Dsf::open(&file).unwrap();
                d.configure(out);
                let mut n = 0;
                let mut err = 0.;
                while let Some([l, r]) = d.next_frame().unwrap() {
                    if n == d.frames * 3 / 4 {
                        let mut seek = Dsf::open(&file).unwrap();
                        seek.configure(out);
                        seek.start_at(n).unwrap();
                        assert_eq!(seek.next_frame().unwrap(), Some([l, r]));
                    }
                    if n > 100 && n + 100 < d.frames {
                        let expected = 0.32 * (2. * PI * n as f64 * 1000. / out as f64).sin();
                        err += (l as f64 - expected).powi(2);
                        assert!(r.abs() < 0.00001);
                    }
                    n += 1;
                }
                assert_eq!(n, d.frames);
                let rms = (err / n as f64).sqrt();
                println!("{rate} -> {out} RMS error {rms}");
                assert!(rms < 0.002);
            }
            if rate == 2822400 {
                let mut d = Dsf::open(&file).unwrap();
                d.consumed = 32768;
                d.file.seek(SeekFrom::End(-12)).unwrap();
                d.refill().unwrap();
                assert_eq!(&d.block[..], &data[92 + 8192..92 + 16384]);
            }
            std::fs::write(&file, &data[..100]).unwrap();
            assert!(Dsf::open(&file).is_err());
            std::fs::remove_file(file).unwrap();
        }
    }
}

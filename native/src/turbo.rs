use super::*;
use bytes::Bytes;
use std::{
    collections::VecDeque,
    sync::{Mutex, OnceLock},
    time::Instant,
};
use tokio::sync::Semaphore;

static FREE: Mutex<Vec<Vec<u8>>> = Mutex::new(Vec::new());
static CPU: LazyLock<Semaphore> = LazyLock::new(|| Semaphore::new(cores()));
pub static SLOTS: Semaphore = Semaphore::const_new(12);
pub fn cores() -> usize {
    std::thread::available_parallelism()
        .map_or(2, usize::from)
        .clamp(1, 4)
}
pub async fn compute<T: Send + 'static>(
    job: impl FnOnce() -> Result<T> + Send + 'static,
) -> Result<T> {
    let permit = CPU.acquire().await?;
    spawn_blocking(move || {
        let _keep = permit;
        job()
    })
    .await?
}
pub fn buffer(len: usize) -> Vec<u8> {
    let mut pool = FREE.lock().unwrap();
    let mut b = pool
        .iter()
        .position(|v| v.capacity() >= len + 32 && v.capacity() <= 2 * (len + 32))
        .map(|i| pool.swap_remove(i))
        .unwrap_or_else(|| Vec::with_capacity(len + 32));
    b.resize(len, 0);
    b
}
pub fn recycle(mut data: Vec<u8>) {
    let mut pool = FREE.lock().unwrap();
    if pool.len() < 8 && data.capacity() <= MAX + 32 {
        data.clear();
        pool.push(data);
    }
}
struct Owned(Vec<u8>);
impl AsRef<[u8]> for Owned {
    fn as_ref(&self) -> &[u8] {
        &self.0
    }
}
impl Drop for Owned {
    fn drop(&mut self) {
        recycle(std::mem::take(&mut self.0));
    }
}

type Entry = ([u8; 32], i32, Arc<OnceLock<Bytes>>);
#[derive(Default)]
struct Cache {
    active: usize,
    blocks: VecDeque<Entry>,
}
static CACHE: LazyLock<Mutex<Cache>> = LazyLock::new(Default::default);
pub struct Sender;
impl Sender {
    pub fn enter() -> Self {
        CACHE.lock().unwrap().active += 1;
        Self
    }
}
impl Drop for Sender {
    fn drop(&mut self) {
        let mut c = CACHE.lock().unwrap();
        c.active -= 1;
        if c.active == 0 {
            c.blocks.clear()
        }
    }
}
pub fn encode(b: Vec<u8>, level: i32) -> Bytes {
    let h = *blake3::hash(&b).as_bytes();
    let cell = {
        let mut c = CACHE.lock().unwrap();
        if c.active < 2 {
            None
        } else if let Some(entry) = c.blocks.iter().find(|e| e.0 == h && e.1 == level) {
            Some(entry.2.clone())
        } else {
            let cell = Arc::new(OnceLock::new());
            if c.blocks.len() >= 6 {
                c.blocks.pop_front();
            }
            c.blocks.push_back((h, level, cell.clone()));
            Some(cell)
        }
    };
    let make = move || {
        let mut raw = b;
        if level > 0 {
            let mut z = buffer(raw.len());
            if let Ok(n) = zstd::bulk::compress_to_buffer(&raw, &mut z[..], level) {
                if n + 16 < raw.len() {
                    z.truncate(n);
                    std::mem::swap(&mut raw, &mut z);
                }
            }
            recycle(z);
        }
        raw.extend_from_slice(&h);
        Bytes::from_owner(Owned(raw))
    };
    if let Some(cell) = cell {
        cell.get_or_init(make).clone()
    } else {
        make()
    }
}

pub struct Tuner {
    pub width: usize,
    pub block: usize,
    pub level: i32,
    start: Instant,
    bytes: usize,
    wire: usize,
    cpu: f64,
    read: f64,
    speed: f64,
    candidate: i32,
    streak: u8,
    peer_limit: f64,
    samples: usize,
    sampled_wire: usize,
}
impl Default for Tuner {
    fn default() -> Self {
        Self {
            width: 2.min(cores()),
            block: 262144,
            level: 1,
            start: Instant::now(),
            bytes: 0,
            wire: 0,
            cpu: 0.,
            read: 0.,
            speed: 0.,
            candidate: 1,
            streak: 0,
            peer_limit: f64::INFINITY,
            samples: 0,
            sampled_wire: 0,
        }
    }
}
impl Tuner {
    pub fn read(&mut self, elapsed: Duration) {
        self.read += elapsed.as_secs_f64()
    }
    pub fn observe(
        &mut self,
        len: usize,
        wire: usize,
        cpu: Duration,
        feedback: u8,
        rtt: Duration,
        compressed: bool,
    ) {
        self.bytes += len;
        self.wire += wire;
        if compressed {
            self.cpu += cpu.as_secs_f64();
            self.samples += len;
            self.sampled_wire += wire;
        }
        if feedback > 2 {
            self.peer_limit = self.peer_limit.min((feedback - 2) as f64 * 4e6)
        }
        let dt = self.start.elapsed().as_secs_f64();
        if dt < 1. {
            return;
        }
        let network = self.wire as f64 / dt;
        self.speed = if self.speed == 0. {
            network
        } else {
            0.7 * self.speed + 0.3 * network
        };
        let storage = (self.bytes as f64 / self.read).min(self.peer_limit);
        let raw = self.speed.min(storage);
        let ratio = self.sampled_wire as f64 / self.samples.max(1) as f64;
        let z = (self.speed / ratio)
            .min(self.samples as f64 / self.cpu)
            .min(storage);
        let desired = if self.samples == 0 {
            self.level
        } else if z > raw * 1.1 && ratio < 0.8 {
            if self.level >= 3 && z > raw * 2. && self.cpu < dt * 0.2 {
                5
            } else {
                3
            }
        } else if z < raw * 0.9 || ratio > 0.96 {
            0
        } else {
            1
        };
        if self.candidate == desired {
            self.streak = self.streak.saturating_add(1)
        } else {
            self.candidate = desired;
            self.streak = 1
        }
        let useful = self.bytes as f64 / dt;
        let block = if useful > 30e6 {
            MAX
        } else if useful < 4e6 {
            65536
        } else {
            262144
        };
        let window = ((useful * rtt.as_secs_f64() * 2. / self.block as f64).ceil() as usize + 1)
            .clamp(2, 4)
            .min(cores());
        if self.streak >= 3 && desired != self.level {
            self.level = desired;
            self.streak = 0
        } else if self.block != block {
            self.block = block
        } else {
            self.width = window
        }
        self.start = Instant::now();
        self.bytes = 0;
        self.wire = 0;
        self.cpu = 0.;
        self.read = 0.;
        self.peer_limit = f64::INFINITY;
        self.samples = 0;
        self.sampled_wire = 0;
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn share_and_release() {
        let _a = Sender::enter();
        let _b = Sender::enter();
        let x = encode(vec![5; 123456], 1);
        let y = encode(vec![5; 123456], 1);
        assert_eq!(x.as_ptr(), y.as_ptr());
        assert!(x.len() < 123456);
        assert_eq!(unpack(x.to_vec(), 123456).unwrap(), vec![5; 123456]);
    }
    #[test]
    fn adaptive() {
        let mut t = Tuner::default();
        for i in 0..3 {
            t.start = Instant::now() - Duration::from_secs(1);
            t.observe(
                10000000,
                3000000,
                Duration::from_millis(50),
                1,
                Duration::from_millis(10),
                true,
            );
            assert_eq!(t.level, if i < 2 { 1 } else { 3 });
        }
    }
}

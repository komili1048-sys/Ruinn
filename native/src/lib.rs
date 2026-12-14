mod turbo;
use anyhow::{ensure, Context, Result};
use quinn::{Connection, Endpoint, RecvStream, SendStream};
use rustls::pki_types::{CertificateDer, PrivatePkcs8KeyDer};
use std::{
    net::SocketAddr,
    sync::{Arc, LazyLock},
    time::Duration,
};
use tokio::{
    fs::File,
    io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt},
    task::spawn_blocking,
};

const LIMIT: u64 = 6_000_000_000;
const MAX: usize = 1 << 20;
type Ui = Arc<dyn Fn(&str, i64) -> Result<String> + Send + Sync>;
static ID: LazyLock<Result<rcgen::CertifiedKey>> = LazyLock::new(|| {
    Ok(rcgen::generate_simple_self_signed(vec![
        "ruinn.local".into()
    ])?)
});
fn cert() -> Result<CertificateDer<'static>> {
    Ok(ID
        .as_ref()
        .map_err(|_| anyhow::anyhow!("key"))?
        .cert
        .der()
        .clone())
}
fn profile(turbo: bool) -> Arc<quinn::TransportConfig> {
    let mut c = quinn::TransportConfig::default();
    c.keep_alive_interval(Some(Duration::from_secs(3)));
    if turbo {
        c.stream_receive_window(2_097_152u32.into())
            .receive_window(8_388_608u32.into())
            .send_window(8388608)
            .initial_rtt(Duration::from_millis(15));
    }
    Arc::new(c)
}
fn endpoint(
    addr: SocketAddr,
    server: Option<quinn::ServerConfig>,
    turbo: bool,
) -> Result<Endpoint> {
    let udp = std::net::UdpSocket::bind(addr)?;
    if turbo {
        // Kernel limits and vendor policies take precedence over these hints.
        let socket = socket2::SockRef::from(&udp);
        let _ = socket.set_recv_buffer_size(4 << 20);
        let _ = socket.set_send_buffer_size(4 << 20);
    }
    Ok(Endpoint::new(
        quinn::EndpointConfig::default(),
        server,
        udp,
        Arc::new(quinn::TokioRuntime),
    )?)
}
fn server(addr: SocketAddr, turbo: bool) -> Result<Endpoint> {
    let key = ID
        .as_ref()
        .map_err(|_| anyhow::anyhow!("key"))?
        .key_pair
        .serialize_der();
    let mut cfg =
        quinn::ServerConfig::with_single_cert(vec![cert()?], PrivatePkcs8KeyDer::from(key).into())?;
    cfg.transport_config(profile(turbo));
    endpoint(addr, Some(cfg), turbo)
}
async fn client(
    local: SocketAddr,
    remote: SocketAddr,
    der: Vec<u8>,
    turbo: bool,
) -> Result<(Endpoint, Connection)> {
    let mut roots = rustls::RootCertStore::empty();
    roots.add(der.into())?;
    let mut cfg = quinn::ClientConfig::with_root_certificates(Arc::new(roots))?;
    cfg.transport_config(profile(turbo));
    let mut ep = endpoint(local, None, turbo)?;
    ep.set_default_client_config(cfg);
    let c = ep.connect(remote, "ruinn.local")?.await?;
    Ok((ep, c))
}
fn code(c: &Connection) -> Result<String> {
    let mut buf = [0; 4];
    c.export_keying_material(&mut buf, b"ruinn/2", b"pair")
        .map_err(|_| anyhow::anyhow!("tls"))?;
    Ok(format!("{:06}", u32::from_be_bytes(buf) % 1000000))
}
async fn frame(s: &mut SendStream, data: &[u8]) -> Result<()> {
    ensure!(data.len() <= 262144);
    s.write_u32(data.len() as u32).await?;
    s.write_all(data).await?;
    Ok(())
}
async fn read(r: &mut RecvStream) -> Result<String> {
    let n = r.read_u32().await?;
    ensure!(n <= 262144);
    let mut b = vec![0; n as usize];
    r.read_exact(&mut b).await?;
    Ok(String::from_utf8(b)?)
}
#[cfg(test)]
fn pack(b: Vec<u8>, try_z: bool) -> Result<Vec<u8>> {
    Ok(turbo::encode(b, i32::from(try_z)).to_vec())
}
fn unpack(mut b: Vec<u8>, len: usize) -> Result<Vec<u8>> {
    ensure!(len > 0 && len <= MAX && b.len() > 32 && b.len() <= len + 32);
    let split = b.len() - 32;
    let mut h = [0u8; 32];
    h.copy_from_slice(&b[split..]);
    b.truncate(split);
    if b.len() != len {
        let mut d = zstd::bulk::Decompressor::new()?;
        d.set_parameter(zstd::zstd_safe::DParameter::WindowLogMax(20))?;
        let mut raw = turbo::buffer(len);
        let n = d.decompress_to_buffer(&b, &mut raw[..])?;
        ensure!(n == len);
        turbo::recycle(b);
        b = raw;
    }
    ensure!(b.len() == len && blake3::hash(&b).as_bytes() == h.as_slice());
    Ok(b)
}
async fn prefix(f: &mut File, n: u64) -> Result<blake3::Hasher> {
    f.rewind().await?;
    let mut h = blake3::Hasher::new();
    if n == 0 {
        return Ok(h);
    }
    let mut b = turbo::buffer(262144);
    let mut left = n;
    while left > 0 {
        let k = left.min(b.len() as u64) as usize;
        f.read_exact(&mut b[..k]).await?;
        h.update(&b[..k]);
        left -= k as u64;
    }
    turbo::recycle(b);
    Ok(h)
}
fn valid(name: &str, size: u64) -> bool {
    size <= LIMIT
        && name.len() <= 4096
        && !name.contains(['\\', '\0', '\n', '\r', '\t'])
        && name
            .split('/')
            .all(|v| !matches!(v, "" | "." | "..") && v.len() <= 255)
}
// Only the initiator opens streams for its direction. The peer can send
// concurrently without competing for the same incoming stream queue.
async fn session(c: &Connection, ui: Ui, items: &str) -> Result<()> {
    let outgoing = !items.is_empty();
    let mut reverse = String::new();
    let duplex = if outgoing {
        let (mut tx, mut rx) = c.open_bi().await?;
        frame(&mut tx, b"ruinn/2").await?;
        frame(&mut tx, ui("proof", 0)?.as_bytes()).await?;
        ensure!(ui("pair", code(c)?.parse()?)? == "yes");
        tx.write_u8(1).await?;
        tx.finish()?;
        match rx.read_u8().await? {
            1 => false,
            2 => true,
            _ => anyhow::bail!("pair"),
        }
    } else {
        let (mut tx, mut rx) = c.accept_bi().await?;
        ensure!(read(&mut rx).await? == "ruinn/2");
        ensure!(ui(&format!("proof:{}", read(&mut rx).await?), 0)? == "yes");
        ensure!(ui("pair", code(c)?.parse()?)? == "yes" && rx.read_u8().await? == 1);
        reverse = ui("outbound", 0)?;
        let enabled = reverse.contains('\t');
        tx.write_u8(if enabled { 2 } else { 1 }).await?;
        tx.finish()?;
        enabled
    };
    let primary = async {
        if outgoing {
            send(c, ui.clone(), items).await
        } else {
            receive(c, ui.clone()).await
        }
    };
    if !duplex {
        return primary.await;
    }
    let back = c.clone();
    let target = ui.clone();
    let reverse_ui: Ui = Arc::new(move |key, n| target(&format!("reverse:{key}"), n));
    let side = tokio::spawn(async move {
        if outgoing {
            receive(&back, reverse_ui).await
        } else {
            send(&back, reverse_ui, &reverse).await
        }
    });
    primary.await?;
    side.await??;
    ui("reverse:complete", 0)?;
    Ok(())
}
const LANES: usize = 8;
// The engineering sweep can explore wider windows without increasing the
// maximum buffering advertised by this Android release.
const REORDER: usize = if cfg!(test) { 8 } else { 4 };
const SHIFT: u32 = 40;
struct Lane {
    file: File,
    size: u64,
    pos: u64,
    hash: blake3::Hasher,
}
impl Lane {
    async fn new(mut file: File, size: u64, pos: u64) -> Result<Self> {
        ensure!(pos <= size);
        let hash = prefix(&mut file, pos).await?;
        Ok(Self {
            file,
            size,
            pos,
            hash,
        })
    }
    async fn reset(&mut self) -> Result<()> {
        self.pos = 0;
        self.hash = prefix(&mut self.file, 0).await?;
        Ok(())
    }
}

async fn source(ui: &Ui, i: usize, path: &str) -> Result<File> {
    if path.starts_with('@') {
        use std::os::fd::FromRawFd;
        let fd: i32 = ui("fd", i as i64)?.parse()?;
        ensure!(fd >= 0);
        // SAFETY: Link owns a fresh ParcelFileDescriptor and calls detachFd
        // exactly once per request. The descriptor never comes from a peer.
        let f = unsafe { std::fs::File::from_raw_fd(fd) };
        Ok(File::from_std(f))
    } else {
        Ok(File::open(path).await?)
    }
}

async fn send(c: &Connection, ui: Ui, items: &str) -> Result<()> {
    send_tuned(c, ui, items, turbo::Tuner::default()).await
}
async fn send_tuned(c: &Connection, ui: Ui, items: &str, mut tune: turbo::Tuner) -> Result<()> {
    let _guard = turbo::Sender::enter();
    let (mut s, mut r) = c.open_bi().await?;
    let mut rows = items.lines().enumerate().peekable();
    while rows.peek().is_some() {
        let mut page = Vec::new();
        for (i, row) in rows.by_ref().take(32) {
            let (name, path) = row.split_once('\t').context("item")?;
            let size = if let Some(n) = path.strip_prefix('@') {
                n.parse()?
            } else {
                tokio::fs::metadata(path).await?.len()
            };
            ensure!(valid(name, size));
            page.push((i, name, path, size));
        }
        s.write_u8(page.len() as u8).await?;
        for (_, name, _, size) in &page {
            frame(&mut s, name.as_bytes()).await?;
            s.write_u64(*size).await?;
        }
        for group in page.chunks(LANES) {
            let mut files = Vec::new();
            let mut accepted = Vec::new();
            let mut versions = Vec::new();
            for &(index, _, path, size) in group {
                let start = r.read_u64().await?;
                accepted.push(start != u64::MAX);
                if start == u64::MAX {
                    continue;
                }
                let f = source(&ui, index, path).await?;
                let meta = f.metadata().await?;
                ensure!(meta.len() == size);
                versions.push(meta.modified().ok());
                let lane = Lane::new(f, size, start).await?;
                s.write_all(lane.hash.finalize().as_bytes()).await?;
                files.push(lane);
            }
            for f in &mut files {
                if r.read_u8().await? != 1 {
                    f.reset().await?
                }
            }
            let total: u64 = files.iter().map(|f| f.size).sum();
            let mut confirmed: u64 = files.iter().map(|f| f.pos).sum();
            if group.len() == 1 && !files.is_empty() {
                ui("size", total as i64)?;
            } else if !files.is_empty() {
                ui(&format!("group:{}", files.len()), total as i64)?;
            }
            let mut jobs = std::collections::VecDeque::new();
            let mut next = 0;
            let mut compress = [true; LANES];
            let mut rounds = [0usize; LANES];
            let mut peer_cool = false;
            while confirmed < total {
                let cool = ui("progress", confirmed as i64)? == "cool" || peer_cool;
                while jobs.len() < if cool { 1 } else { tune.width } {
                    let Some(idx) = (0..files.len())
                        .map(|n| (next + n) % files.len())
                        .find(|&n| files[n].pos < files[n].size)
                    else {
                        break;
                    };
                    next = (idx + 1) % files.len();
                    let f = &mut files[idx];
                    let len =
                        (f.size - f.pos).min(if cool { 65536 } else { tune.block as u64 }) as usize;
                    let permit = turbo::SLOTS.acquire().await?;
                    let mut b = turbo::buffer(len);
                    let start = std::time::Instant::now();
                    f.file.read_exact(&mut b).await?;
                    tune.read(start.elapsed());
                    f.hash.update(&b);
                    let level = if cool || len < 512 {
                        0
                    } else if rounds[idx].is_multiple_of(16) {
                        tune.level.max(1)
                    } else if compress[idx] {
                        tune.level
                    } else {
                        0
                    };
                    rounds[idx] += 1;
                    let offset = ((idx as u64) << SHIFT) | f.pos;
                    f.pos += len as u64;
                    let link = c.clone();
                    jobs.push_back(tokio::spawn(async move {
                        let _slot = permit;
                        let start = std::time::Instant::now();
                        let data = turbo::compute(move || Ok(turbo::encode(b, level))).await?;
                        let cpu = start.elapsed();
                        for _ in 0..3 {
                            let (mut tx, mut rx) = link.open_bi().await?;
                            tx.write_u64(offset).await?;
                            tx.write_u32(len as u32).await?;
                            tx.write_chunk(data.clone()).await?;
                            tx.finish()?;
                            let feedback = rx.read_u8().await?;
                            if feedback != 0 {
                                return Ok::<_, anyhow::Error>((
                                    idx,
                                    len,
                                    data.len() - 32,
                                    level,
                                    cpu,
                                    feedback,
                                ));
                            }
                        }
                        anyhow::bail!("corrupt")
                    }));
                }
                let (idx, len, wire, level, cpu, feedback) =
                    jobs.pop_front().context("window")?.await??;
                confirmed += len as u64;
                peer_cool = feedback == 2;
                if level > 0 {
                    compress[idx] = wire * 100 < len * 97
                }
                tune.observe(len, wire, cpu, feedback, c.rtt(), level > 0);
            }
            for (f, version) in files.iter().zip(versions) {
                let meta = f.file.metadata().await?;
                ensure!(meta.len() == f.size && meta.modified().ok() == version);
                s.write_all(f.hash.finalize().as_bytes()).await?;
            }
            for (row, ok) in group.iter().zip(accepted) {
                if ok {
                    ensure!(r.read_u8().await? == 1);
                    ui("done", row.3 as i64)?;
                } else {
                    ui("skip", 0)?;
                }
            }
        }
    }
    s.write_u8(0).await?;
    s.finish()?;
    ensure!(r.read_u8().await? == 1);
    Ok(())
}

async fn receive(c: &Connection, ui: Ui) -> Result<()> {
    let (mut s, mut r) = c.accept_bi().await?;
    loop {
        let count = r.read_u8().await?;
        ensure!(count <= 32);
        if count == 0 {
            s.write_u8(1).await?;
            s.finish()?;
            s.stopped().await?;
            return Ok(());
        }
        let mut page = Vec::new();
        let mut summary = String::new();
        let mut volume = 0;
        for _ in 0..count {
            let name = read(&mut r).await?;
            let size = r.read_u64().await?;
            ensure!(valid(&name, size));
            volume += size;
            summary.push_str(&format!("{name} · {size} байт\n"));
            page.push((name, size));
        }
        let accepted = count == 1 || ui(&format!("page:{summary}"), volume as i64)? == "yes";
        for group in page.chunks(LANES) {
            let mut files = Vec::new();
            for (name, size) in group {
                let key = if count == 1 { "offer" } else { "approved" };
                let path = if accepted {
                    ui(&format!("{key}:{name}"), *size as i64)?
                } else {
                    String::new()
                };
                if path.is_empty() {
                    s.write_u64(u64::MAX).await?;
                    continue;
                }
                let f = File::options()
                    .create(true)
                    .truncate(false)
                    .read(true)
                    .write(true)
                    .open(path)
                    .await?;
                let pos = f.metadata().await?.len().min(*size);
                s.write_u64(pos).await?;
                files.push(Lane::new(f, *size, pos).await?);
            }
            let mut digest = [0; 32];
            for f in &mut files {
                r.read_exact(&mut digest).await?;
                let good = f.hash.finalize().as_bytes() == &digest;
                if !good {
                    f.reset().await?
                }
                f.file.set_len(f.pos).await?;
                s.write_u8(u8::from(good)).await?;
            }
            let total: u64 = files.iter().map(|f| f.size).sum();
            let mut pos: u64 = files.iter().map(|f| f.pos).sum();
            if !files.is_empty() {
                ui(&format!("group:{}", files.len()), total as i64)?;
            }
            let mut pending = std::collections::BTreeMap::new();
            let mut work = tokio::task::JoinSet::new();
            let mut errors = 0;
            while pos < total {
                let cool = ui("progress", pos as i64)? == "cool";
                ensure!(pending.len() < REORDER);
                let (offset, mut tx, len, decoded, started) = tokio::select! {
                    stream=c.accept_bi(),if work.len()+pending.len()<REORDER=>{
                        let (tx,mut rx)=stream?;
                        work.spawn(async move{
                            let offset=rx.read_u64().await?;
                            let len=rx.read_u32().await? as usize;
                            ensure!(len>0 && len<=MAX);
                            let data=rx.read_to_end(len+32).await?;
                            let started=std::time::Instant::now();
                            let decoded=turbo::compute(move||unpack(data,len)).await;
                            Ok::<_,anyhow::Error>((offset,tx,len,decoded,started))
                        });
                        continue
                    },
                    done=work.join_next(),if !work.is_empty()=>done.context("worker")???,
                };
                let idx = (offset >> SHIFT) as usize;
                let at = offset & ((1 << SHIFT) - 1);
                let f = files.get_mut(idx).context("file")?;
                ensure!(at >= f.pos && at + len as u64 <= f.size);
                if let Ok(b) = decoded {
                    ensure!(pending.insert((idx, at), (b, tx, started)).is_none());
                    while let Some((b, mut ack, start)) = pending.remove(&(idx, f.pos)) {
                        f.file.write_all(&b).await?;
                        f.file.flush().await?;
                        f.hash.update(&b);
                        f.pos += b.len() as u64;
                        pos += b.len() as u64;
                        let rate = (b.len() as f64 / start.elapsed().as_secs_f64() / 4e6)
                            .ceil()
                            .clamp(1., 253.) as u8;
                        turbo::recycle(b);
                        ack.write_u8(if cool { 2 } else { rate + 2 }).await?;
                        ack.finish()?;
                    }
                } else {
                    errors += 1;
                    ensure!(errors <= 3);
                    tx.write_u8(0).await?;
                    tx.finish()?;
                }
            }
            ensure!(pending.is_empty() && work.is_empty());
            for mut f in files {
                r.read_exact(&mut digest).await?;
                f.file.sync_all().await?;
                ensure!(
                    f.pos == f.size
                        && f.hash.finalize().as_bytes() == &digest
                        && prefix(&mut f.file, f.size).await?.finalize().as_bytes() == &digest
                );
                drop(f.file);
                ensure!(ui("save", f.size as i64)? == "yes");
                s.write_u8(1).await?;
            }
        }
    }
}

use jni::{
    objects::{JObject, JString, JValue},
    JNIEnv,
};
#[no_mangle]
pub extern "system" fn Java_app_ruinn_android_Link_identity(
    env: JNIEnv,
    _: JObject,
) -> jni::sys::jstring {
    std::panic::catch_unwind(|| {
        cert()
            .ok()
            .and_then(|d| env.new_string(hex::encode(d)).ok())
            .map_or(std::ptr::null_mut(), |s| s.into_raw())
    })
    .unwrap_or_default()
}

#[no_mangle]
pub extern "system" fn Java_app_ruinn_android_Link_run(
    mut env: JNIEnv,
    obj: JObject,
    args: JString,
) -> i32 {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<()> {
        let args: String = env.get_string(&args)?.into();
        let mut it = args.splitn(5, '\n');
        let addr = it.next().context("address")?.parse()?;
        let peer = it.next().context("peer")?;
        let der = it.next().context("cert")?;
        let turbo = it.next() == Some("1");
        let items = it.next().context("items")?;
        let vm = env.get_java_vm()?;
        let owner = env.new_global_ref(obj)?;
        let ui: Ui = Arc::new(move |event, n| {
            let mut env = vm.attach_current_thread()?;
            env.with_local_frame(8, |env| {
                let msg = env.new_string(event)?;
                let answer = JString::from(
                    env.call_method(
                        &owner,
                        "event",
                        "(Ljava/lang/String;J)Ljava/lang/String;",
                        &[JValue::Object(&msg), JValue::Long(n)],
                    )?
                    .l()?,
                );
                let a: String = env.get_string(&answer)?.into();
                ensure!(a != "cancel");
                Ok(a)
            })
        });
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()?
            .block_on(async {
                let (ep, c) = if peer.is_empty() {
                    let ep = server(addr, turbo)?;
                    let c=tokio::time::timeout(Duration::from_secs(90),async {
                        loop {tokio::select!{
                          incoming=ep.accept()=>return Ok::<_,anyhow::Error>(incoming.context("closed")?.await?),
                          _=tokio::time::sleep(Duration::from_millis(300))=>{ui("check",0)?;}
                        }}
                    }).await??;
                    (ep, c)
                } else {
                    client(addr, peer.parse()?, hex::decode(der)?, turbo).await?
                };
                let transfer = session(&c, ui.clone(), items);
                let watch = async {
                    loop {
                        tokio::time::sleep(Duration::from_millis(300)).await;
                        ui("check", 0)?;
                    }
                    #[allow(unreachable_code)]
                    Ok::<(), anyhow::Error>(())
                };
                // Keep the endpoint alive to transmit CONNECTION_CLOSE on cancellation too.
                let result = tokio::select! {r=transfer=>r,r=watch=>r};
                if result.is_err() {
                    if matches!(c.close_reason(),Some(quinn::ConnectionError::TimedOut | quinn::ConnectionError::Reset)){
                        let _=ui("lost",0);
                    }
                    c.close(1u32.into(), b"interrupted");
                    let _ = tokio::time::timeout(Duration::from_secs(2), ep.wait_idle()).await;
                } else {
                    c.close(0u32.into(), b"");
                    ep.wait_idle().await;
                }
                result
            })
    }));
    if matches!(result, Ok(Ok(()))) {
        1
    } else {
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn android_descriptor() -> Result<()> {
        use std::os::fd::IntoRawFd;
        let ui: Ui = Arc::new(|key, index| {
            ensure!(key == "fd" && index == 7);
            Ok(std::fs::File::open("Cargo.toml")?.into_raw_fd().to_string())
        });
        let mut f = source(&ui, 7, "@100").await?;
        let mut b = [0; 9];
        f.read_exact(&mut b).await?;
        assert_eq!(&b, b"[package]");
        Ok(())
    }

    #[test]
    fn boundaries() {
        for n in [0, 1, 4294967297, LIMIT - 1, LIMIT] {
            assert!(valid("a/b", n))
        }
        assert!(!valid("a", LIMIT + 1));
        for n in ["", "../a", "/b", "a//b", "a/..", "a\\b"] {
            assert!(!valid(n, 0))
        }
    }
    #[test]
    fn integrity() -> Result<()> {
        for len in [1, 65536, 262144, MAX] {
            for z in [true, false] {
                let mut b = pack(vec![5; len], z)?;
                assert_eq!(unpack(b.clone(), len)?, vec![5; len]);
                b[0] ^= 1;
                assert!(unpack(b, len).is_err());
            }
        }
        assert!(unpack(vec![0; 33], MAX + 1).is_err());
        Ok(())
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn loopback() -> Result<()> {
        let dir = std::env::temp_dir().join(format!("ruinn-{}", std::process::id()));
        std::fs::create_dir_all(&dir)?;
        let src = dir.join("source");
        let dst = dir.join("out");
        let original = vec![73; 6_123_456];
        std::fs::write(&src, &original)?;
        for resume in [vec![], vec![73; 200000], vec![74; 200000]] {
            std::fs::write(&dst, resume)?;
            let addr = "127.0.0.1:0".parse()?;
            let ep = server(addr, true)?;
            let dest = dst.clone();
            let receive_ui: Ui = Arc::new(move |e, _| {
                Ok(if e.starts_with("offer:") {
                    dest.display().to_string()
                } else {
                    "yes".into()
                })
            });
            let sender = async {
                let (_client, c) = client(addr, ep.local_addr()?, cert()?.to_vec(), true).await?;
                session(
                    &c,
                    Arc::new(|_, _| Ok("yes".into())),
                    &format!("file\t{}", src.display()),
                )
                .await?;
                tokio::time::sleep(Duration::from_millis(100)).await;
                Ok::<_, anyhow::Error>(())
            };
            let receiver = async {
                session(&ep.accept().await.context("accept")?.await?, receive_ui, "").await
            };
            tokio::time::timeout(Duration::from_secs(10), async {
                tokio::try_join!(sender, receiver)
            })
            .await??;
            assert_eq!(std::fs::read(&dst)?, original);
        }
        std::fs::remove_dir_all(dir)?;
        Ok(())
    }
    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn retry_and_reorder() -> Result<()> {
        let addr = "127.0.0.1:0".parse()?;
        let ep = server(addr, true)?;
        let dst = std::env::temp_dir().join(format!("reorder-{}", std::process::id()));
        let path = dst.clone();
        let receiver = async {
            let c = ep.accept().await.context("closed")?.await?;
            receive(
                &c,
                Arc::new(move |e, _| {
                    Ok(if e.starts_with("offer:") {
                        path.display().to_string()
                    } else {
                        "yes".into()
                    })
                }),
            )
            .await
        };
        let sender = async {
            let (_ep, c) = client(addr, ep.local_addr()?, cert()?.to_vec(), true).await?;
            let (mut tx, mut rx) = c.open_bi().await?;
            tx.write_u8(1).await?;
            frame(&mut tx, b"data").await?;
            tx.write_u64(6).await?;
            assert_eq!(rx.read_u64().await?, 0);
            tx.write_all(blake3::hash(&[]).as_bytes()).await?;
            assert_eq!(rx.read_u8().await?, 1);
            async fn block(
                c: &Connection,
                at: u64,
                input: &[u8],
                corrupt: bool,
            ) -> Result<RecvStream> {
                let (mut tx, rx) = c.open_bi().await?;
                tx.write_u64(at).await?;
                tx.write_u32(input.len() as u32).await?;
                let mut data = pack(input.to_vec(), false)?;
                if corrupt {
                    data[0] ^= 1;
                }
                tx.write_all(&data).await?;
                tx.finish()?;
                Ok(rx)
            }
            let mut later = block(&c, 3, b"def", false).await?;
            assert_eq!(block(&c, 0, b"abc", true).await?.read_u8().await?, 0);
            assert!(block(&c, 0, b"abc", false).await?.read_u8().await? > 0);
            assert!(later.read_u8().await? > 0);
            tx.write_all(blake3::hash(b"abcdef").as_bytes()).await?;
            assert_eq!(rx.read_u8().await?, 1);
            tx.write_u8(0).await?;
            tx.finish()?;
            assert_eq!(rx.read_u8().await?, 1);
            tokio::time::sleep(Duration::from_millis(100)).await;
            Ok::<_, anyhow::Error>(())
        };
        tokio::time::timeout(Duration::from_secs(10), async {
            tokio::try_join!(sender, receiver)
        })
        .await??;
        assert_eq!(std::fs::read(&dst)?, b"abcdef");
        std::fs::remove_file(dst)?;
        Ok(())
    }

    #[test]
    fn sparse_sizes() -> Result<()> {
        let path = std::env::temp_dir().join(format!("sizes-{}", std::process::id()));
        let f = std::fs::File::create(&path)?;
        for n in [0, 1, 4294967297, LIMIT - 1, LIMIT, LIMIT + 1] {
            f.set_len(n)?;
            assert_eq!(valid("source", f.metadata()?.len()), n <= LIMIT);
        }
        std::fs::remove_file(path)?;
        Ok(())
    }
}

#[cfg(test)]
mod sweep;

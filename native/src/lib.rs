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
fn server(addr: SocketAddr, turbo: bool) -> Result<Endpoint> {
    let key = ID
        .as_ref()
        .map_err(|_| anyhow::anyhow!("key"))?
        .key_pair
        .serialize_der();
    let mut cfg =
        quinn::ServerConfig::with_single_cert(vec![cert()?], PrivatePkcs8KeyDer::from(key).into())?;
    cfg.transport_config(profile(turbo));
    Ok(Endpoint::server(cfg, addr)?)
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
    let mut ep = Endpoint::client(local)?;
    ep.set_default_client_config(cfg);
    let c = ep.connect(remote, "ruinn.local")?.await?;
    Ok((ep, c))
}
fn code(c: &Connection) -> Result<String> {
    let mut buf = [0; 4];
    c.export_keying_material(&mut buf, b"ruinn/1", b"pair")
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
fn pack(mut b: Vec<u8>, try_z: bool) -> Result<Vec<u8>> {
    let h = blake3::hash(&b);
    let len = b.len();
    if try_z {
        let z = zstd::bulk::compress(&b, 1)?;
        if z.len() + 16 < len {
            b = z;
        }
    }
    b.extend_from_slice(h.as_bytes());
    Ok(b)
}
fn unpack(mut b: Vec<u8>, len: usize) -> Result<Vec<u8>> {
    ensure!(len > 0 && len <= MAX && b.len() > 32 && b.len() <= len + 32);
    let h = b.split_off(b.len() - 32);
    if b.len() != len {
        let mut d = zstd::bulk::Decompressor::new()?;
        d.set_parameter(zstd::zstd_safe::DParameter::WindowLogMax(20))?;
        b = d.decompress(&b, len)?;
    }
    ensure!(b.len() == len && blake3::hash(&b).as_bytes() == h.as_slice());
    Ok(b)
}
async fn prefix(f: &mut File, n: u64) -> Result<blake3::Hasher> {
    f.rewind().await?;
    let mut h = blake3::Hasher::new();
    let mut b = vec![0; 262144];
    let mut left = n;
    while left > 0 {
        let k = left.min(b.len() as u64) as usize;
        f.read_exact(&mut b[..k]).await?;
        h.update(&b[..k]);
        left -= k as u64;
    }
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
        frame(&mut tx, b"ruinn/1").await?;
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
        ensure!(read(&mut rx).await? == "ruinn/1");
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
async fn send(c: &Connection, ui: Ui, items: &str) -> Result<()> {
    let (mut s, mut r) = c.open_bi().await?;
    let mut rows = items.lines().peekable();
    while rows.peek().is_some() {
        let mut page = Vec::new();
        for row in rows.by_ref().take(32) {
            let (name, path) = row.split_once('\t').context("item")?;
            let size = tokio::fs::metadata(path).await?.len();
            ensure!(valid(name, size));
            page.push((name, path, size));
        }
        s.write_u8(page.len() as u8).await?;
        for (name, _, size) in &page {
            frame(&mut s, name.as_bytes()).await?;
            s.write_u64(*size).await?;
        }
        for (_, path, size) in page {
            let mut f = File::open(path).await?;
            ensure!(f.metadata().await?.len() == size);
            let start = r.read_u64().await?;
            if start == u64::MAX {
                ui("skip", 0)?;
                continue;
            }
            ensure!(start <= size);
            let mut hash = prefix(&mut f, start).await?;
            s.write_all(hash.finalize().as_bytes()).await?;
            let mut pos = if r.read_u8().await? == 1 {
                start
            } else {
                hash = prefix(&mut f, 0).await?;
                0
            };
            ui("size", size as i64)?;
            let mut compress = true;
            let mut round = 0;
            let mut jobs = std::collections::VecDeque::new();
            let mut confirmed = pos;
            let mut spare: Option<Vec<u8>> = None;
            let mut adaptive = 262144u64;
            let mut previous = std::time::Instant::now();
            let mut rate_start = pos;
            while confirmed < size {
                let cool = ui("progress", confirmed as i64)? == "cool";
                while jobs.len() < if cool { 1 } else { 2 } {
                    if pos == size {
                        break;
                    }
                    let len = (size - pos).min(if cool { 65536 } else { adaptive }) as usize;
                    let mut b = spare.take().unwrap_or_else(|| Vec::with_capacity(len + 32));
                    b.resize(len, 0);
                    f.read_exact(&mut b).await?;
                    hash.update(&b);
                    let probe = !cool && (compress || round % 16 == 0);
                    let offset = pos;
                    pos += len as u64;
                    let link = c.clone();
                    jobs.push_back(tokio::spawn(async move {
                        let data = spawn_blocking(move || pack(b, probe)).await??;
                        for _ in 0..3 {
                            let (mut tx, mut rx) = link.open_bi().await?;
                            tx.write_u64(offset).await?;
                            tx.write_u32(len as u32).await?;
                            tx.write_all(&data).await?;
                            tx.finish()?;
                            if rx.read_u8().await? == 1 {
                                return Ok::<_, anyhow::Error>((data, len, probe));
                            }
                        }
                        anyhow::bail!("corrupt")
                    }));
                }
                let (data, len, probe) = jobs.pop_front().context("empty window")?.await??;
                confirmed += len as u64;
                if probe {
                    compress = data.len() < len;
                }
                spare = Some(data);
                round += 1;
                if previous.elapsed().as_secs() >= 1 {
                    let speed = (confirmed - rate_start) as f64 / previous.elapsed().as_secs_f64();
                    adaptive = if speed > 30e6 {
                        MAX as u64
                    } else if speed < 4e6 {
                        65536
                    } else {
                        262144
                    };
                    rate_start = confirmed;
                    previous = std::time::Instant::now();
                }
            }
            ensure!(f.metadata().await?.len() == size);
            s.write_all(hash.finalize().as_bytes()).await?;
            ensure!(r.read_u8().await? == 1);
            ui("done", size as i64)?;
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
        for (name, size) in page {
            let key = if count == 1 { "offer" } else { "approved" };
            let path = if accepted {
                ui(&format!("{key}:{name}"), size as i64)?
            } else {
                String::new()
            };
            if path.is_empty() {
                s.write_u64(u64::MAX).await?;
                continue;
            }
            let mut f = File::options()
                .create(true)
                .truncate(false)
                .read(true)
                .write(true)
                .open(path)
                .await?;
            let mut pos = f.metadata().await?.len().min(size);
            let mut hash = prefix(&mut f, pos).await?;
            s.write_u64(pos).await?;
            let mut digest = [0; 32];
            r.read_exact(&mut digest).await?;
            if hash.finalize().as_bytes() != &digest {
                pos = 0;
                hash = prefix(&mut f, 0).await?;
                s.write_u8(0).await?
            } else {
                s.write_u8(1).await?
            }
            f.set_len(pos).await?;
            let mut pending = std::collections::BTreeMap::new();
            let mut errors = 0;
            let mut work = tokio::task::JoinSet::new();
            while pos < size {
                ui("progress", pos as i64)?;
                ensure!(pending.len() < 4);
                let (offset, mut tx, decoded) = tokio::select! {
                    stream=c.accept_bi(), if work.len()+pending.len()<4=>{
                        let (tx,mut rx)=stream?;
                        work.spawn(async move{
                            let offset=rx.read_u64().await?;
                            let len=rx.read_u32().await? as usize;
                            ensure!(len>0 && len<=MAX && offset<=size && len as u64<=size-offset);
                            let data=rx.read_to_end(len+32).await?;
                            let decoded=spawn_blocking(move||unpack(data,len)).await?;
                            Ok::<_,anyhow::Error>((offset,tx,decoded))
                        });
                        continue
                    },
                    done=work.join_next(), if !work.is_empty()=>done.context("worker")???,
                };
                ensure!(offset >= pos);
                match decoded {
                    Ok(b) => {
                        ensure!(pending.insert(offset, (b, tx)).is_none());
                        while let Some((b, mut ack)) = pending.remove(&pos) {
                            f.write_all(&b).await?;
                            f.flush().await?;
                            hash.update(&b);
                            pos += b.len() as u64;
                            ack.write_u8(1).await?;
                            ack.finish()?;
                        }
                    }
                    Err(_) => {
                        errors += 1;
                        ensure!(errors <= 3);
                        tx.write_u8(0).await?;
                        tx.finish()?;
                    }
                }
            }
            r.read_exact(&mut digest).await?;
            f.sync_all().await?;
            ensure!(
                pending.is_empty()
                    && work.is_empty()
                    && hash.finalize().as_bytes() == &digest
                    && prefix(&mut f, size).await?.finalize().as_bytes() == &digest
            );
            drop(f);
            ensure!(ui("save", size as i64)? == "yes");
            s.write_u8(1).await?;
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
            assert_eq!(block(&c, 0, b"abc", false).await?.read_u8().await?, 1);
            assert_eq!(later.read_u8().await?, 1);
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

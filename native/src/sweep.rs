use super::*;
use std::time::Instant;

// Run explicitly with cargo test --release sweep -- --ignored --nocapture
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore = "transport benchmark"]
async fn sweep() -> Result<()> {
    let dir = std::env::temp_dir().join(format!("ruinn-sweep-{}", std::process::id()));
    std::fs::create_dir_all(&dir)?;
    let input = dir.join("in");
    let output = dir.join("out");
    let mut xof = blake3::Hasher::new().finalize_xof();
    let mut buf = vec![0; 262144];
    let mut f = File::create(&input).await?;
    let mut hash = blake3::Hasher::new();
    for _ in 0..64 {
        xof.fill(&mut buf);
        hash.update(&buf);
        f.write_all(&buf).await?;
    }
    f.sync_all().await?;
    drop(f);
    let local = "127.0.0.1:0".parse()?;
    let run = |turbo: bool, width, block| {
        let src = input.clone();
        let dst = output.clone();
        let expected = hash.finalize();
        async move {
            let ep = server(local, turbo)?;
            let path = dst.clone();
            let rx = async {
                let c = ep.accept().await.context("accept")?.await?;
                receive(
                    &c,
                    Arc::new(move |key, _| {
                        Ok(if key.starts_with("offer:") {
                            path.display().to_string()
                        } else {
                            "yes".into()
                        })
                    }),
                )
                .await
            };
            let tx = async {
                let (endpoint, c) =
                    client(local, ep.local_addr()?, cert()?.to_vec(), turbo).await?;
                let mut settings = turbo::Tuner::default();
                settings.width = width;
                settings.block = block;
                let start = Instant::now();
                send_tuned(
                    &c,
                    Arc::new(|_, _| Ok("yes".into())),
                    &format!("test\t{}", src.display()),
                    settings,
                )
                .await?;
                let elapsed = start.elapsed();
                Ok::<_, anyhow::Error>((elapsed, endpoint, c))
            };
            let ((elapsed, _ep, _client), _) =
                tokio::time::timeout(Duration::from_secs(30), async { tokio::try_join!(tx, rx) })
                    .await??;
            let mut f = File::open(&dst).await?;
            ensure!(prefix(&mut f, 1 << 24).await?.finalize() == expected);
            tokio::fs::remove_file(dst).await?;
            println!(
                "turbo={turbo} streams={width} block={block} us={}",
                elapsed.as_micros()
            );
            Ok::<_, anyhow::Error>(())
        }
    };
    for i in 0..5 {
        for profile in [i % 2 == 0, i % 2 != 0] {
            run(profile, 2, 262144).await?;
        }
    }
    for width in [1, 2, 4, 8] {
        for block in [65536, 262144, 1048576] {
            run(true, width, block).await?;
        }
    }
    std::fs::remove_dir_all(dir)?;
    Ok(())
}

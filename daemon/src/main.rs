//! gander-tund: honk's embedded engine on a root-owned kernel TUN device.
//!
//! Same engine and config as doona-android, but instead of Android's VpnService:
//!   * the TUN fd comes from /dev/net/tun (tun.rs);
//!   * outbound sockets are kept out of the tunnel with SO_MARK instead of VpnService.protect;
//!   * connection owners come from /proc/net instead of getConnectionOwnerUid (uid.rs);
//!   * honk's native API is served over HTTP on 127.0.0.1 so the doona web UI can drive it.
//! Routing (ip rule / ip route) is done by the module's shell script, not here.

mod reseed;
mod tun;
mod uid;

use anyhow::{Context, Result, anyhow, bail};
use axum::extract::{Request, State};
use axum::http::StatusCode;
use axum::middleware::{self, Next};
use axum::response::Response;
use honk_core::embed::{EmbedOptions, EmbeddedRuntime, TunnelConfig};
use honk_outbound::util::SocketProtector;
use std::io;
use std::net::SocketAddr;
use std::os::fd::RawFd;
use std::path::PathBuf;
use std::sync::Arc;

struct Args {
    data_dir: PathBuf,
    config: PathBuf,
    tun: String,
    mtu: u16,
    mark: u32,
    api: Option<SocketAddr>,
    secret: Option<String>,
    dns: Vec<SocketAddr>,
    threads: usize,
    /// sha256 of config.dae when it differs from the last applied one (gander.sh): import it again.
    reseed: Option<String>,
    /// Where the sha of the config the engine runs is recorded after a reseed.
    applied: Option<PathBuf>,
}

fn parse_args() -> Result<Args> {
    let mut a = Args {
        data_dir: "/data/adb/gander/data".into(),
        config: "/data/adb/gander/config.dae".into(),
        tun: "gander0".into(),
        mtu: 9000,
        mark: 0x4002_0000,
        api: Some("127.0.0.1:9090".parse()?),
        secret: None,
        dns: vec!["223.5.5.5:53".parse()?, "1.1.1.1:53".parse()?],
        threads: 2,
        reseed: None,
        applied: None,
    };
    let mut it = std::env::args().skip(1);
    while let Some(flag) = it.next() {
        let mut val = || it.next().ok_or_else(|| anyhow!("{flag} needs a value"));
        match flag.as_str() {
            "--data-dir" => a.data_dir = val()?.into(),
            "--config" => a.config = val()?.into(),
            "--tun" => a.tun = val()?,
            "--mtu" => a.mtu = val()?.parse()?,
            "--mark" => {
                let v = val()?;
                a.mark = match v.strip_prefix("0x") {
                    Some(h) => u32::from_str_radix(h, 16)?,
                    None => v.parse()?,
                }
            }
            "--api" => {
                let v = val()?;
                a.api = if v == "off" { None } else { Some(v.parse()?) }
            }
            "--secret" => a.secret = Some(val()?).filter(|s| !s.is_empty()),
            "--dns" => {
                a.dns = val()?
                    .split(',')
                    .filter(|s| !s.trim().is_empty())
                    .map(|s| s.trim().parse())
                    .collect::<Result<_, _>>()?
            }
            "--threads" => a.threads = val()?.parse()?,
            "--reseed" => a.reseed = Some(val()?).filter(|s| !s.is_empty()),
            "--applied" => a.applied = Some(val()?.into()),
            "-h" | "--help" => {
                println!(
                    "gander-tund [--config F] [--data-dir D] [--tun gander0] [--mtu 9000] \
                     [--mark 0x40020000] [--api 127.0.0.1:9090|off] [--secret S] \
                     [--dns ip:port,...] [--threads N] [--reseed SHA --applied FILE]"
                );
                std::process::exit(0);
            }
            other => bail!("unknown flag {other}"),
        }
    }
    Ok(a)
}

/// Keeps honk's own outbound sockets out of the TUN: the routing script sends every packet
/// whose mark lacks this bit to the honk table. The mark's low 16 bits stay 0, so Android's
/// netd routes the socket through the default network.
struct MarkProtector(u32);

impl SocketProtector for MarkProtector {
    fn protect(&self, fd: RawFd) -> io::Result<()> {
        let mark: libc::c_int = self.0 as libc::c_int;
        // SAFETY: SO_MARK takes an int; fd is a live socket honk lends us for the call.
        let rc = unsafe {
            libc::setsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_MARK,
                &mark as *const _ as *const libc::c_void,
                std::mem::size_of::<libc::c_int>() as libc::socklen_t,
            )
        };
        if rc < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }
}

async fn check_secret(
    State(secret): State<Arc<Option<String>>>,
    req: Request,
    next: Next,
) -> Result<Response, StatusCode> {
    if let Some(s) = secret.as_ref() {
        let bearer = format!("Bearer {s}");
        let ok = req
            .headers()
            .get("authorization")
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| v == bearer);
        if !ok {
            return Err(StatusCode::UNAUTHORIZED);
        }
    }
    Ok(next.run(req).await)
}

/// Bytes through the TUN since it was created: tx = packets the kernel hands us (apps' upload),
/// rx = packets we write back (download).
fn tun_traffic(tun: &str) -> Response {
    let read = |f: &str| {
        std::fs::read_to_string(format!("/sys/class/net/{tun}/statistics/{f}"))
            .ok()
            .and_then(|v| v.trim().parse::<u64>().ok())
    };
    let body = match (read("tx_bytes"), read("rx_bytes")) {
        (Some(up), Some(down)) => format!("{{\"upload\":{up},\"download\":{down}}}"),
        _ => "{\"upload\":null,\"download\":null}".to_string(),
    };
    Response::builder()
        .header(axum::http::header::CONTENT_TYPE, "application/json")
        .body(axum::body::Body::from(body))
        .expect("static response")
}

/// Records that the engine now runs config.dae as it was when gander.sh hashed it.
fn mark_applied(args: &Args) {
    let (Some(sha), Some(path)) = (&args.reseed, &args.applied) else {
        return;
    };
    if let Err(e) = std::fs::write(path, format!("{sha}\n")) {
        eprintln!("gander-tund: cannot write {}: {e}", path.display());
    }
    if let Some(dir) = path.parent() {
        let _ = std::fs::remove_file(dir.join("reseed.err"));
    }
    eprintln!("gander-tund: running the new config.dae");
}

/// Why config.dae could not be imported, for the app (reseed.err next to the applied file).
fn record_reseed_error(args: &Args, message: &str) {
    if let Some(dir) = args.applied.as_ref().and_then(|p| p.parent()) {
        let _ = std::fs::write(dir.join("reseed.err"), format!("{message}\n"));
    }
}

fn main() -> Result<()> {
    let args = parse_args()?;
    std::fs::create_dir_all(&args.data_dir).context("creating data dir")?;

    let options = || {
        let mut opts = EmbedOptions::new(&args.data_dir, &args.config);
        opts.worker_threads = args.threads;
        opts.fallback_dns = args.dns.clone();
        opts.tun_memory_budget_bytes = 64 << 20;
        opts
    };

    // A database written by the older side-branch engine (schema v5): take it back to v4 so honk main opens it.
    match reseed::downgrade_v5(&args.data_dir) {
        Ok(true) => {
            eprintln!("gander-tund: state db was schema v5 (older honk build); downgraded to v4, config.dae will be imported");
            // The engine will run config.dae as imported now; drop the stale record so the app re-syncs it.
            if let Some(p) = &args.applied {
                let _ = std::fs::remove_file(p);
            }
        }
        Ok(false) => {}
        Err(e) => eprintln!("gander-tund: state db downgrade failed: {e:#}"),
    }

    // config.dae changed since the engine last took it: clear the stored revisions so this start imports it.
    let reseed = match &args.reseed {
        None => None,
        Some(_) => match reseed::prepare(&args.data_dir) {
            Ok(p) => {
                eprintln!("gander-tund: config.dae changed since last apply; importing it");
                Some(p)
            }
            Err(e) => {
                eprintln!("gander-tund: reseed skipped, running the stored config: {e:#}");
                record_reseed_error(&args, &format!("无法重新导入配置：{e:#}"));
                None
            }
        },
    };
    let runtime = match EmbeddedRuntime::open(options()) {
        Ok(r) => {
            if reseed.is_some() {
                mark_applied(&args);
            }
            r
        }
        Err(e) => match reseed {
            Some(reseed::Prepared::Cleared(backup)) => {
                eprintln!("gander-tund: new config.dae failed: {e} ({e:?}); rolling back to the previous config");
                record_reseed_error(&args, &format!("{e}"));
                backup.restore().context("restoring the config db")?;
                EmbeddedRuntime::open(options())
                    .map_err(|e| anyhow!("engine open failed: {e} ({e:?})"))?
            }
            _ => bail!("engine open failed: {e} ({e:?})"),
        },
    };
    let engine = runtime.engine();
    let handle = runtime.handle().clone();

    // honk records connections only while this guard lives (Connections page in the UI).
    let tracking = engine.enable_connection_tracking();

    // API first, so the web UI can show a config error even if the tunnel can't start.
    if let Some(addr) = args.api {
        // Embedded honk never starts its traffic sampler (only NativeServer::start does), so
        // /api/v1/runtime reports no bytes or rates. Expose the TUN's own counters instead.
        let tun_name = args.tun.clone();
        let router = engine
            .api_router()
            .route(
                "/api/v1/x-gander/traffic",
                axum::routing::get(move || {
                    let tun = tun_name.clone();
                    async move { tun_traffic(&tun) }
                }),
            )
            .layer(middleware::from_fn_with_state(
                Arc::new(args.secret.clone()),
                check_secret,
            ));
        handle.spawn(async move {
            match tokio::net::TcpListener::bind(addr).await {
                Ok(l) => {
                    eprintln!("gander-tund: API on http://{addr}");
                    if let Err(e) = axum::serve(l, router).await {
                        eprintln!("gander-tund: API server stopped: {e}");
                    }
                }
                Err(e) => eprintln!("gander-tund: cannot bind API {addr}: {e}"),
            }
        });
    }

    let tun_fd = tun::open(&args.tun).with_context(|| format!("creating TUN {}", args.tun))?;
    eprintln!("gander-tund: created {}", args.tun);

    let started = handle.block_on(async {
        engine
            .set_uid_resolver(Some(Arc::new(uid::owner)))
            .await;
        engine
            .start_tunnel(TunnelConfig {
                tun_fd,
                mtu: args.mtu,
                protector: Arc::new(MarkProtector(args.mark)),
                fallback_dns: args.dns.clone(),
            })
            .await
    });
    if let Err(e) = started {
        bail!("tunnel start failed: {e} ({e:?})");
    }
    eprintln!("gander-tund: tunnel running (mark {:#x})", args.mark);

    // Run until SIGTERM/SIGINT, or exit non-zero if the packet worker fails so the
    // module's supervisor restarts us. honk main has no tunnel-state watch, so the engine
    // phase ("running" / "standby" / "failed") is polled.
    let failed = handle.block_on(async {
        use tokio::signal::unix::{SignalKind, signal};
        let mut term = signal(SignalKind::terminate()).expect("SIGTERM handler");
        let mut int = signal(SignalKind::interrupt()).expect("SIGINT handler");
        let mut tick = tokio::time::interval(std::time::Duration::from_secs(2));
        loop {
            tokio::select! {
                _ = term.recv() => break None,
                _ = int.recv() => break None,
                _ = tick.tick() => {
                    let phase = engine.state().await;
                    if phase == "failed" || phase == "closed" {
                        break Some(format!("engine phase {phase}"));
                    }
                }
            }
        }
    });

    let _ = handle.block_on(engine.stop_tunnel());
    drop(tracking);
    let _ = runtime.shutdown();
    match failed {
        Some(reason) => bail!("tunnel failed: {reason}"),
        None => Ok(()),
    }
}

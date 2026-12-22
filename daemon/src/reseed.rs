//! `--reseed`: make the engine import config.dae again.
//!
//! honk's embedded store imports `initial_config` only while its config database holds no revision;
//! after that every start runs the active revision and never reads config.dae again. A config that changed
//! while the engine could not take it through the API (restart-required settings, engine stopped) therefore
//! needs the revisions cleared before the start. Only the revision history goes: node selections, delay
//! samples, subscription bodies, DNS cache and traffic usage in the same database are kept.
//! The database files are copied aside first, so a config that fails to import is rolled back to the old one.

use anyhow::{Context, Result};
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

const FILES: [&str; 3] = ["honk.db", "honk.db-wal", "honk.db-shm"];

pub enum Prepared {
    /// No database yet: the start imports config.dae by itself.
    Fresh,
    /// Revisions cleared; the copy taken before allows a rollback.
    Cleared(Backup),
}

pub struct Backup {
    state: PathBuf,
    dir: PathBuf,
    files: Vec<&'static str>,
}

fn private(path: &Path, mode: u32) {
    let _ = fs::set_permissions(path, fs::Permissions::from_mode(mode));
}

fn fix_modes(state: &Path) {
    for f in FILES {
        let p = state.join(f);
        if p.exists() {
            private(&p, 0o600);
        }
    }
}

pub fn prepare(data_dir: &Path) -> Result<Prepared> {
    let state = data_dir.join("state");
    let db = state.join("honk.db");
    if !db.exists() {
        return Ok(Prepared::Fresh);
    }
    let dir = data_dir.join("state.reseed-bak");
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).context("creating backup dir")?;
    private(&dir, 0o700);
    let mut files = Vec::new();
    for f in FILES {
        let p = state.join(f);
        if p.exists() {
            fs::copy(&p, dir.join(f)).with_context(|| format!("backing up {f}"))?;
            files.push(f);
        }
    }
    {
        let mut c = rusqlite::Connection::open_with_flags(
            &db,
            rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE | rusqlite::OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )
        .context("opening config db")?;
        c.busy_timeout(std::time::Duration::from_secs(3))?;
        let tx = c.transaction().context("config db transaction")?;
        let revisions = tx
            .query_row("SELECT count(*) FROM revision", [], |r| r.get::<_, i64>(0))
            .context("reading revisions")?;
        tx.execute_batch(
            "DELETE FROM head; DELETE FROM revision; DELETE FROM listener_secret;",
        )
        .context("clearing revisions")?;
        tx.commit().context("commit")?;
        eprintln!("gander-tund: reseed: cleared {revisions} config revision(s); node selections and caches kept");
    }
    fix_modes(&state);
    Ok(Prepared::Cleared(Backup { state, dir, files }))
}

impl Backup {
    /// Puts the database back exactly as it was before [`prepare`].
    pub fn restore(self) -> Result<()> {
        for f in FILES {
            let _ = fs::remove_file(self.state.join(f));
        }
        for f in &self.files {
            fs::copy(self.dir.join(f), self.state.join(f)).with_context(|| format!("restoring {f}"))?;
        }
        fix_modes(&self.state);
        Ok(())
    }
}

/// honk main's state database is schema v4. Earlier gander-tund builds ran a honk side branch whose
/// v5 schema added `revision.restored_from` and `traffic_usage_hourly.connection_count`; main refuses
/// a newer schema and would start in recovery. Takes such a database back to v4: the config revisions
/// are dropped (the start then imports config.dae again), traffic usage keeps its byte counters, and
/// selections, delay samples, subscription bodies and the DNS cache are kept. The files are copied to
/// `state.v5-bak` first. Returns whether anything was changed.
pub fn downgrade_v5(data_dir: &Path) -> Result<bool> {
    let state = data_dir.join("state");
    let db = state.join("honk.db");
    if !db.exists() {
        return Ok(false);
    }
    let mut c = rusqlite::Connection::open_with_flags(
        &db,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_WRITE | rusqlite::OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .context("opening state db")?;
    c.busy_timeout(std::time::Duration::from_secs(3))?;
    let version: i64 = c
        .query_row("PRAGMA user_version", [], |r| r.get(0))
        .context("reading schema version")?;
    if version != 5 {
        return Ok(false);
    }
    let dir = data_dir.join("state.v5-bak");
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).context("creating backup dir")?;
    private(&dir, 0o700);
    for f in FILES {
        let p = state.join(f);
        if p.exists() {
            fs::copy(&p, dir.join(f)).with_context(|| format!("backing up {f}"))?;
        }
    }
    c.execute_batch("PRAGMA foreign_keys = OFF;").context("foreign keys off")?;
    let tx = c.transaction().context("state db transaction")?;
    tx.execute_batch(
        "DELETE FROM head;
         DELETE FROM listener_secret;
         DROP TABLE revision;
         CREATE TABLE revision (
           number INTEGER PRIMARY KEY AUTOINCREMENT,
           parent INTEGER REFERENCES revision(number) ON DELETE SET NULL,
           created_at INTEGER NOT NULL, principal TEXT NOT NULL,
           origin TEXT NOT NULL CHECK (origin IN ('import','write','activate')),
           root TEXT NOT NULL,
           sources TEXT NOT NULL,
           content_sha256 TEXT NOT NULL, bytes INTEGER NOT NULL, name TEXT);
         CREATE TABLE traffic_usage_v4 (bucket_start INTEGER PRIMARY KEY, upload_bytes INTEGER NOT NULL, download_bytes INTEGER NOT NULL) WITHOUT ROWID;
         INSERT INTO traffic_usage_v4 SELECT bucket_start, upload_bytes, download_bytes FROM traffic_usage_hourly;
         DROP TABLE traffic_usage_hourly;
         ALTER TABLE traffic_usage_v4 RENAME TO traffic_usage_hourly;
         PRAGMA user_version = 4;",
    )
    .context("downgrading schema v5 -> v4")?;
    tx.commit().context("commit")?;
    drop(c);
    fix_modes(&state);
    Ok(true)
}

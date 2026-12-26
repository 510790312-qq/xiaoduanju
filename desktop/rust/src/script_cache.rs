//! Freshness gate for downloaded TVBox spider scripts (py / js / jar).
//!
//! A cached script is normally served for its freshness window
//! (py/jar a day, js 30 minutes). Refreshing or re-importing a TVBox
//! config must not keep running the old script for the rest of that
//! window, so a config import bumps the generation: every cache file
//! written before the bump counts as stale and is refetched on next
//! use (the stale copy still serves as the network-failure fallback).
//! The refetched file's new mtime / content name then changes the
//! host-process fingerprint, so a running host respawns with the new
//! script instead of the one it loaded at init.

use std::path::Path;
use std::sync::atomic::{AtomicI64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

#[derive(Debug, Default)]
pub struct ScriptCacheGen {
    invalidated_at_ms: AtomicI64,
}

impl ScriptCacheGen {
    pub fn new() -> Self {
        Self::default()
    }

    /// Mark every script cached so far as stale (config refresh /
    /// re-import). Files downloaded after this call are fresh again.
    pub fn invalidate(&self) {
        self.invalidated_at_ms.store(now_ms(), Ordering::SeqCst);
    }

    pub fn invalidated_at_ms(&self) -> i64 {
        self.invalidated_at_ms.load(Ordering::SeqCst)
    }

    /// True when `path` exists, is younger than `fresh`, and was
    /// written after the last invalidation.
    pub fn file_is_fresh(&self, path: &Path, fresh: Duration) -> bool {
        let mtime_ms = path
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as i64);
        match mtime_ms {
            Some(mtime) => is_fresh_at(
                mtime,
                now_ms(),
                fresh.as_millis() as i64,
                self.invalidated_at_ms(),
            ),
            None => false,
        }
    }
}

fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Pure freshness rule: inside the window and written after the last
/// invalidation. A file written in the same millisecond as the
/// invalidation counts as stale (one extra refetch, never a stale
/// script served as new).
pub fn is_fresh_at(mtime_ms: i64, now_ms: i64, fresh_ms: i64, invalidated_at_ms: i64) -> bool {
    mtime_ms > invalidated_at_ms && now_ms - mtime_ms < fresh_ms
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fresh_inside_window_without_invalidation() {
        assert!(is_fresh_at(1_000, 2_000, 60_000, 0));
    }

    #[test]
    fn stale_after_window() {
        assert!(!is_fresh_at(1_000, 61_000, 60_000, 0));
        assert!(!is_fresh_at(1_000, 61_001, 60_000, 0));
    }

    #[test]
    fn config_refresh_invalidates_cached_script() {
        // Downloaded at t=1000, config refreshed at t=5000: still well
        // inside the daily window, but must refetch.
        assert!(!is_fresh_at(1_000, 6_000, 24 * 60 * 60 * 1000, 5_000));
        // Same-millisecond write as the invalidation is stale too.
        assert!(!is_fresh_at(5_000, 6_000, 60_000, 5_000));
        // Refetched after the refresh: fresh again.
        assert!(is_fresh_at(5_001, 6_000, 60_000, 5_000));
    }

    #[test]
    fn invalidate_bumps_generation() {
        let gen = ScriptCacheGen::new();
        assert_eq!(gen.invalidated_at_ms(), 0);
        gen.invalidate();
        assert!(gen.invalidated_at_ms() > 0);
        // A file that does not exist is never fresh.
        assert!(!gen.file_is_fresh(Path::new("/nonexistent/idj-script.py"), Duration::from_secs(60)));
    }
}

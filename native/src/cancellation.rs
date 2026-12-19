//! Shared cancellation for native operations. Token zero disables cancellation.
use std::collections::HashSet;
use std::sync::Mutex;

static CANCELLED: Mutex<Option<HashSet<i64>>> = Mutex::new(None);

pub fn cancel(token: i64) {
    if token == 0 {
        return;
    }
    if let Ok(mut guard) = CANCELLED.lock() {
        guard.get_or_insert_with(HashSet::new).insert(token);
    }
}

pub(crate) fn is_cancelled(token: i64) -> bool {
    if token == 0 {
        return false;
    }
    CANCELLED
        .lock()
        .map(|g| g.as_ref().map_or(false, |s| s.contains(&token)))
        .unwrap_or(false)
}

pub(crate) fn clear_token(token: i64) {
    if token == 0 {
        return;
    }
    if let Ok(mut guard) = CANCELLED.lock() {
        if let Some(set) = guard.as_mut() {
            set.remove(&token);
        }
    }
}

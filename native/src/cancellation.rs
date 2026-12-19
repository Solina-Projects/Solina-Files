//! Register before installing the coroutine cancellation handler. Only live
//! operations may be cancelled, even if a callback races with finish().
use std::collections::HashMap;
use std::sync::{LazyLock, Mutex};

static ACTIVE: LazyLock<Mutex<HashMap<i64, bool>>> = LazyLock::new(Default::default);

pub fn begin(token: i64) -> bool {
    if token == 0 {
        return false;
    }
    let mut active = ACTIVE.lock().unwrap_or_else(|e| e.into_inner());
    if let std::collections::hash_map::Entry::Vacant(slot) = active.entry(token) {
        slot.insert(false);
        true
    } else {
        false
    }
}

pub fn cancel(token: i64) {
    if let Some(flag) = ACTIVE.lock().unwrap_or_else(|e| e.into_inner()).get_mut(&token) {
        *flag = true;
    }
}

pub fn is_cancelled(token: i64) -> bool {
    token != 0 && ACTIVE.lock().unwrap_or_else(|e| e.into_inner()).get(&token) == Some(&true)
}

pub fn finish(token: i64) {
    ACTIVE.lock().unwrap_or_else(|e| e.into_inner()).remove(&token);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn late_cancel_cannot_recreate_finished_operation() {
        assert!(!begin(0));
        assert!(begin(81));
        assert!(begin(82));
        cancel(81);
        assert!(!begin(81));
        assert!(is_cancelled(81));
        assert!(!is_cancelled(82));
        finish(81);
        cancel(81);
        assert!(!is_cancelled(81));
        assert!(begin(81));
        finish(81);
        finish(82);
    }
}

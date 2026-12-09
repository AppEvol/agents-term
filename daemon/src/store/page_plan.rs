//! Pure, zero-dependency pagination window and log-compaction threshold planners for
//! [`super::tab_messages::TabMessageState`] and [`super::tab_messages::LogStats`].
//!
//! Kept free of external crate imports so Anneal (`specs/anneal/store_page_plan/`) verifies this
//! exact production module under `-Coverflow-checks=yes`.

pub const DEFAULT_MESSAGES_PAGE_LIMIT: usize = 20;
pub const MAX_MESSAGES_PAGE_LIMIT: usize = 200;
pub const COMPACTION_DEAD_RECORDS_THRESHOLD: usize = 16;
pub const COMPACTION_DEAD_BYTES_THRESHOLD: usize = 64 * 1024;

/// Clamps a requested page size into `[1, MAX_MESSAGES_PAGE_LIMIT]`.
#[allow(clippy::manual_clamp)] // Explicit branches stay inside Anneal's verified MIR subset.
pub fn clamp_page_limit(limit: usize) -> usize {
    if limit < 1 {
        1
    } else if limit > MAX_MESSAGES_PAGE_LIMIT {
        MAX_MESSAGES_PAGE_LIMIT
    } else {
        limit
    }
}

/// Pure slice bounds `[start, end)` and metadata for a message-history page query.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PageWindow {
    pub start: usize,
    pub end: usize,
    pub has_more: bool,
    pub incremental: bool,
    pub prev_index: Option<usize>,
}

/// Plans an `afterSeq` incremental-sync or reset-fallback page over `total_count` messages.
///
/// Guards `pos <= total_count` so a caller passing an out-of-bounds `first_pos` cannot trigger
/// `total_count - pos` underflow or an out-of-bounds slice.
#[allow(clippy::implicit_saturating_sub)] // Explicit guarded subtraction stays inside Anneal's verified MIR subset.
pub fn plan_after_seq_page(
    total_count: usize,
    tab_seq: u64,
    after_seq: u64,
    first_pos: Option<usize>,
    limit: Option<usize>,
) -> PageWindow {
    if after_seq == tab_seq {
        return PageWindow {
            start: total_count,
            end: total_count,
            has_more: false,
            incremental: true,
            prev_index: total_count.checked_sub(1),
        };
    }

    if after_seq < tab_seq {
        match first_pos {
            None => {
                return PageWindow {
                    start: total_count,
                    end: total_count,
                    has_more: false,
                    incremental: true,
                    prev_index: total_count.checked_sub(1),
                };
            }
            Some(pos) => {
                let max_inc = match limit {
                    Some(n) => clamp_page_limit(n),
                    None => MAX_MESSAGES_PAGE_LIMIT,
                };
                if pos <= total_count && total_count - pos <= max_inc {
                    return PageWindow {
                        start: pos,
                        end: total_count,
                        has_more: pos > 0,
                        incremental: true,
                        prev_index: pos.checked_sub(1),
                    };
                }
            }
        }
    }

    let page_size = match limit {
        Some(n) => clamp_page_limit(n),
        None => DEFAULT_MESSAGES_PAGE_LIMIT,
    };
    let start = if total_count > page_size {
        total_count - page_size
    } else {
        0
    };
    PageWindow {
        start,
        end: total_count,
        has_more: start > 0,
        incremental: false,
        prev_index: None,
    }
}

/// Plans a backward-pagination page strictly before `before_pos` in a `total_count` list.
#[allow(clippy::implicit_saturating_sub)] // Explicit guarded subtraction stays inside Anneal's verified MIR subset.
pub fn plan_before_page(
    total_count: usize,
    before_pos: Option<usize>,
    limit: Option<usize>,
) -> PageWindow {
    let pos = match before_pos {
        Some(p) => {
            if p > total_count {
                total_count
            } else {
                p
            }
        }
        None => {
            return PageWindow {
                start: 0,
                end: 0,
                has_more: false,
                incremental: false,
                prev_index: None,
            };
        }
    };
    let page_size = match limit {
        Some(n) => clamp_page_limit(n),
        None => DEFAULT_MESSAGES_PAGE_LIMIT,
    };
    let start = if pos > page_size { pos - page_size } else { 0 };
    PageWindow {
        start,
        end: pos,
        has_more: start > 0,
        incremental: false,
        prev_index: None,
    }
}

/// Plans a latest-messages page (or full history when `limit` is `None`).
#[allow(clippy::implicit_saturating_sub)] // Explicit guarded subtraction stays inside Anneal's verified MIR subset.
pub fn plan_latest_page(total_count: usize, limit: Option<usize>) -> PageWindow {
    match limit {
        Some(n) => {
            let page_size = clamp_page_limit(n);
            let start = if total_count > page_size {
                total_count - page_size
            } else {
                0
            };
            PageWindow {
                start,
                end: total_count,
                has_more: start > 0,
                incremental: false,
                prev_index: None,
            }
        }
        None => PageWindow {
            start: 0,
            end: total_count,
            has_more: false,
            incremental: false,
            prev_index: None,
        },
    }
}

/// Returns `true` iff the on-disk append-only message log has crossed a compaction threshold:
/// at least `COMPACTION_DEAD_RECORDS_THRESHOLD` dead records, or at least
/// `COMPACTION_DEAD_BYTES_THRESHOLD` dead bytes with `dead_bytes >= live_bytes` (equivalently
/// `total_bytes >= 2 * live_bytes` in exact arithmetic, without `live_bytes * 2` saturation).
#[allow(clippy::implicit_saturating_sub)] // Explicit guarded subtraction stays inside Anneal's verified MIR subset.
pub fn should_compact_log(
    live_records: usize,
    live_bytes: usize,
    total_records: usize,
    total_bytes: usize,
) -> bool {
    let dead_records = if total_records > live_records {
        total_records - live_records
    } else {
        0
    };
    let dead_bytes = if total_bytes > live_bytes {
        total_bytes - live_bytes
    } else {
        0
    };
    dead_records >= COMPACTION_DEAD_RECORDS_THRESHOLD
        || (dead_bytes >= COMPACTION_DEAD_BYTES_THRESHOLD && dead_bytes >= live_bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plan_after_seq_page_guards_out_of_bounds_first_pos() {
        // Previously `total_count - pos` panicked if `first_pos > total_count`.
        let w = plan_after_seq_page(5, 10, 3, Some(99), Some(10));
        assert!(!w.incremental);
        assert_eq!(w.start, 0);
        assert_eq!(w.end, 5);
        assert!(!w.has_more);
        assert_eq!(w.prev_index, None);
    }

    #[test]
    fn should_compact_log_matches_exact_ratio_without_mul_saturation() {
        // Previously `total_bytes >= live_bytes.saturating_mul(2)` falsely returned true when
        // `live_bytes > usize::MAX / 2` and `total_bytes == usize::MAX` even with dead < live.
        let live_bytes = (usize::MAX / 2) + 2;
        let total_bytes = usize::MAX;
        assert!(total_bytes - live_bytes < live_bytes);
        assert!(!should_compact_log(1, live_bytes, 2, total_bytes));
    }
}

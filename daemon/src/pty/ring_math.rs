//! Pure, zero-dependency windowing and bounds arithmetic for [`super::PtyRingBuffer`] and
//! PTY terminal dimensions.
//!
//! Kept free of external crate imports so Anneal (`specs/anneal/pty_ring_math/`) verifies this
//! exact production module under `-Coverflow-checks=yes`.

pub const PTY_MIN_COLS: u16 = 10;
pub const PTY_MAX_COLS: u16 = 512;
pub const PTY_MIN_ROWS: u16 = 4;
pub const PTY_MAX_ROWS: u16 = 256;

/// Clamps terminal columns into `[PTY_MIN_COLS, PTY_MAX_COLS]`.
#[allow(clippy::manual_clamp)] // Explicit branches stay inside Anneal's verified MIR subset.
pub fn clamp_cols(cols: u16) -> u16 {
    if cols < PTY_MIN_COLS {
        PTY_MIN_COLS
    } else if cols > PTY_MAX_COLS {
        PTY_MAX_COLS
    } else {
        cols
    }
}

/// Clamps terminal rows into `[PTY_MIN_ROWS, PTY_MAX_ROWS]`.
#[allow(clippy::manual_clamp)] // Explicit branches stay inside Anneal's verified MIR subset.
pub fn clamp_rows(rows: u16) -> u16 {
    if rows < PTY_MIN_ROWS {
        PTY_MIN_ROWS
    } else if rows > PTY_MAX_ROWS {
        PTY_MAX_ROWS
    } else {
        rows
    }
}

/// Pure buffer-mutation and sequence-number plan for [`super::PtyRingBuffer::append`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct AppendPlan {
    /// Whether existing buffered bytes must be cleared before extending.
    pub clear_existing: bool,
    /// Number of leading buffered bytes to drain when `clear_existing` is false.
    pub drop_existing: usize,
    /// Byte offset into the incoming `chunk` from which bytes are appended (`chunk[keep_from..]`).
    pub keep_from: usize,
    /// Resulting buffer length after applying this plan.
    pub new_len: usize,
    /// Updated `base_seq` after the append.
    pub new_base_seq: u64,
    /// Updated `next_seq` after the append.
    pub new_next_seq: u64,
}

/// Computes the overflow-free mutation and sequence plan for appending `chunk_len` bytes to a
/// ring buffer with `capacity`, current buffered length `buf_len`, and sequence window
/// `[base_seq, next_seq)`.
///
/// When `buf_len <= capacity` and `next_seq - base_seq == buf_len as u64`, the returned plan
/// guarantees:
/// - `new_len <= capacity`
/// - `new_base_seq <= new_next_seq` and `new_next_seq - new_base_seq == new_len as u64`
/// - `drop_existing <= buf_len` and `keep_from <= chunk_len`
/// - no `usize` or `u64` overflow under `-Coverflow-checks=yes`.
#[allow(clippy::implicit_saturating_sub)] // Explicit guarded subtraction stays inside Anneal's verified MIR subset.
pub fn plan_append(
    capacity: usize,
    buf_len: usize,
    base_seq: u64,
    next_seq: u64,
    chunk_len: usize,
) -> AppendPlan {
    let cur_len = if buf_len > capacity {
        capacity
    } else {
        buf_len
    };
    let new_next_seq = next_seq.saturating_add(chunk_len as u64);

    if capacity == 0 {
        return AppendPlan {
            clear_existing: true,
            drop_existing: 0,
            keep_from: chunk_len,
            new_len: 0,
            new_base_seq: new_next_seq,
            new_next_seq,
        };
    }

    if chunk_len >= capacity {
        let keep_from = chunk_len - capacity;
        let new_len = capacity;
        let new_base_seq = if new_next_seq >= new_len as u64 {
            new_next_seq - new_len as u64
        } else {
            0
        };
        return AppendPlan {
            clear_existing: true,
            drop_existing: 0,
            keep_from,
            new_len,
            new_base_seq,
            new_next_seq,
        };
    }

    let avail = capacity - cur_len;
    let (drop_existing, new_len) = if chunk_len > avail {
        (chunk_len - avail, capacity)
    } else {
        (0, cur_len + chunk_len)
    };
    let new_base_seq = if new_next_seq >= new_len as u64 {
        new_next_seq - new_len as u64
    } else {
        base_seq
    };
    AppendPlan {
        clear_existing: false,
        drop_existing,
        keep_from: 0,
        new_len,
        new_base_seq,
        new_next_seq,
    }
}

/// Pure replay start point and truncation decision for [`super::PtyRingBuffer::replay`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ReplayPlan {
    pub replay_from: u64,
    pub truncated: bool,
    pub start_idx: usize,
}

/// Computes where a PTY replay starts in `[base_seq, next_seq]` and the corresponding in-bounds
/// buffer offset `start_idx <= buf_len`.
pub fn plan_replay(
    base_seq: u64,
    next_seq: u64,
    buf_len: usize,
    session_mismatch: bool,
    after_seq: u64,
) -> ReplayPlan {
    let out_of_range = after_seq < base_seq || after_seq > next_seq;
    let truncated = session_mismatch || out_of_range;
    let replay_from = if truncated { base_seq } else { after_seq };
    let offset = if replay_from >= base_seq {
        (replay_from - base_seq) as usize
    } else {
        0
    };
    let start_idx = if offset > buf_len { buf_len } else { offset };
    ReplayPlan {
        replay_from,
        truncated,
        start_idx,
    }
}

/// One replay slice step `[cursor, end)` and the sequence number following it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ReplayChunkSpan {
    pub end: usize,
    pub next_seq: u64,
}

/// Advances a replay cursor by `max(1, chunk_bytes)` without overflowing `cursor + chunk_bytes`
/// or `chunk_seq + emitted_len`, clamping `end` to `buf_len`.
#[allow(clippy::implicit_saturating_sub)] // Explicit guarded subtraction stays inside Anneal's verified MIR subset.
pub fn next_replay_chunk(
    cursor: usize,
    buf_len: usize,
    chunk_bytes: usize,
    chunk_seq: u64,
) -> ReplayChunkSpan {
    let step = if chunk_bytes == 0 { 1 } else { chunk_bytes };
    let raw_end = cursor.saturating_add(step);
    let end = if raw_end > buf_len { buf_len } else { raw_end };
    let emitted = if end >= cursor { end - cursor } else { 0 };
    let next_seq = chunk_seq.saturating_add(emitted as u64);
    ReplayChunkSpan { end, next_seq }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn next_replay_chunk_never_overflows_on_max_chunk_bytes_or_seq() {
        // Previously `(cursor + chunk_bytes)` overflowed when `cursor > 0` and `chunk_bytes == usize::MAX`.
        let step = next_replay_chunk(5, 20, usize::MAX, u64::MAX - 3);
        assert_eq!(step.end, 20);
        assert_eq!(step.next_seq, u64::MAX);

        // Zero chunk_bytes must still advance by at least 1 byte to guarantee termination.
        let step_zero = next_replay_chunk(5, 20, 0, 100);
        assert_eq!(step_zero.end, 6);
        assert_eq!(step_zero.next_seq, 101);
    }

    #[test]
    fn plan_append_never_overflows_near_usize_max_or_u64_max() {
        // Previously `buf_len + chunk_len` overflowed when `capacity > usize::MAX / 2`.
        let cap = usize::MAX - 10;
        let buf_len = usize::MAX - 20;
        let chunk_len = 100;
        let plan = plan_append(cap, buf_len, 0, buf_len as u64, chunk_len);
        assert!(!plan.clear_existing);
        assert_eq!(plan.drop_existing, 90);
        assert_eq!(plan.new_len, cap);
        assert_eq!(plan.new_next_seq - plan.new_base_seq, plan.new_len as u64);

        // Near u64::MAX, `new_next_seq - new_base_seq == new_len` must still hold.
        let sat = plan_append(64, 32, u64::MAX - 35, u64::MAX - 3, 10);
        assert_eq!(sat.new_next_seq, u64::MAX);
        assert_eq!(sat.new_len, 42);
        assert_eq!(sat.new_next_seq - sat.new_base_seq, sat.new_len as u64);
    }
}

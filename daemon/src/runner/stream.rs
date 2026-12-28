//! Size limits and buffering for process output: capped tails and bounded JSONL line splitting.
//!
//! Filtering of task-summary and work-done tags is per turn and lives in `turns.rs`.

/// Maximum trailing stderr bytes retained for error summaries on turn exit.
pub(crate) const MAX_STDERR_SUMMARY_BYTES: usize = 64 * 1024;
/// Maximum bytes buffered for a single unterminated JSONL stdout line from a harness CLI.
pub(crate) const MAX_HARNESS_STDOUT_LINE_BYTES: usize = 8 * 1024 * 1024;
/// Maximum bytes buffered for a single unterminated stderr line from a harness CLI.
pub(crate) const MAX_HARNESS_STDERR_LINE_BYTES: usize = 64 * 1024;

/// Appends `chunk` to `buf` while retaining at most the trailing `max_bytes` (aligned to UTF-8).
pub(crate) fn push_capped_tail(buf: &mut String, chunk: &str, max_bytes: usize) {
    if chunk.is_empty() || max_bytes == 0 {
        return;
    }
    if chunk.len() >= max_bytes {
        buf.clear();
        let mut start = chunk.len() - max_bytes;
        while start < chunk.len() && !chunk.is_char_boundary(start) {
            start += 1;
        }
        buf.push_str(&chunk[start..]);
        return;
    }
    buf.push_str(chunk);
    if buf.len() > max_bytes {
        let mut drop_len = buf.len() - max_bytes;
        while drop_len < buf.len() && !buf.is_char_boundary(drop_len) {
            drop_len += 1;
        }
        buf.drain(..drop_len);
    }
}

/// Splits a stream of UTF-8 chunks into `\n`-delimited lines while enforcing a hard per-line byte
/// cap. Lines exceeding `max_bytes` are discarded up to the next newline instead of growing RAM.
pub(crate) struct BoundedLineSplitter {
    buf: String,
    max_bytes: usize,
    discarding: bool,
    dropped_lines: usize,
}

impl BoundedLineSplitter {
    pub(crate) fn new(max_bytes: usize) -> Self {
        Self {
            buf: String::new(),
            max_bytes,
            discarding: false,
            dropped_lines: 0,
        }
    }

    pub(crate) fn push_chunk(&mut self, chunk: &str, mut on_line: impl FnMut(&str)) {
        let mut rest = chunk;
        while let Some(idx) = rest.find('\n') {
            let segment = &rest[..idx];
            rest = &rest[idx + 1..];
            if self.discarding {
                self.discarding = false;
                self.buf.clear();
                continue;
            }
            if self.buf.len().saturating_add(segment.len()) > self.max_bytes {
                self.buf.clear();
                self.dropped_lines += 1;
                continue;
            }
            self.buf.push_str(segment);
            if self.buf.ends_with('\r') {
                self.buf.pop();
            }
            let line = std::mem::take(&mut self.buf);
            on_line(&line);
        }
        if rest.is_empty() || self.discarding {
            return;
        }
        if self.buf.len().saturating_add(rest.len()) > self.max_bytes {
            self.buf.clear();
            self.discarding = true;
            self.dropped_lines += 1;
        } else {
            self.buf.push_str(rest);
        }
    }

    pub(crate) fn finish(&mut self, mut on_line: impl FnMut(&str)) {
        if self.discarding {
            self.discarding = false;
            self.buf.clear();
            return;
        }
        let tail = std::mem::take(&mut self.buf);
        if !tail.trim().is_empty() {
            on_line(tail.trim_end_matches('\r'));
        }
    }

    pub(crate) fn dropped_lines(&self) -> usize {
        self.dropped_lines
    }
}

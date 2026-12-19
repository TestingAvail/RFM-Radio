//! Band spectrum sweep helpers (50 kHz step, multi-sample median filtering).

/// Fixed frequency step used for band spectrum sweeps (50 kHz gives 4–5 points
/// across a 200 kHz FM broadcast channel for smooth peak profiles).
pub const SPECTRUM_STEP_KHZ: u32 = 50;

/// Number of signal metric readings taken per frequency point.
pub const SPECTRUM_SAMPLES_PER_FREQ: usize = 3;

/// Delay after tuning before the first metric sample so AGC/RSSI settles.
pub const SPECTRUM_SETTLE_MS: u64 = 15;

/// Delay between repeated metric readings on the same frequency point.
pub const SPECTRUM_SAMPLE_GAP_MS: u64 = 5;

/// Generates inclusive band frequencies from `lower_khz` to `upper_khz` at `step_khz`.
pub fn spectrum_frequencies(lower_khz: u32, upper_khz: u32, step_khz: u32) -> Vec<u32> {
    if step_khz == 0 || lower_khz > upper_khz {
        return Vec::new();
    }

    let count = ((upper_khz - lower_khz) / step_khz) as usize + 1;
    let mut freqs = Vec::with_capacity(count);
    let mut freq = lower_khz;

    while freq <= upper_khz {
        freqs.push(freq);
        match freq.checked_add(step_khz) {
            Some(next) => freq = next,
            None => break,
        }
    }

    freqs
}

/// Returns the median of `values` (sorts in place), or `None` if empty.
/// For 3 samples this rejects a single transient spike without distorting steady readings.
pub fn median_i32(values: &mut [i32]) -> Option<i32> {
    if values.is_empty() {
        return None;
    }

    values.sort_unstable();
    let mid = values.len() / 2;

    if values.len() % 2 == 1 {
        Some(values[mid])
    } else {
        Some((values[mid - 1] + values[mid]) / 2)
    }
}

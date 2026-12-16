//! Finds water and lava sources whose fluid tick cannot change the world.
//!
//! Request buffer, little-endian:
//! - 4 x i32: sections per chunk, position count, offset of positions, offset of output
//! - 5 x sections slots of 4 x i32: bits per entry, offset of words, offset of flags, flag count.
//!   Chunks are ordered centre, -x, +x, -z, +z. Bits < 0 means "unknown": never settled.
//! - positions: u32 = y in chunk << 8 | z << 4 | x
//! - output: one byte per position, 1 = settled

pub const WATER: u8 = 1;
pub const WATER_SOURCE: u8 = 2;
pub const LAVA: u8 = 4;
pub const LAVA_SOURCE: u8 = 8;
/// The block cannot hold fluid, whatever its position.
pub const NO_HOLD: u8 = 16;
/// Holds water and never has a collision shape.
pub const OPEN_WATER: u8 = 32;

const HEADER: usize = 16;
const SLOT: usize = 16;
const WORDS: usize = 4096;

#[derive(Clone, Copy)]
struct Section<'a> {
    words: &'a [u8],
    flags: &'a [u8],
    bits: u32,
    per_word: u32,
}

const UNKNOWN: Section<'static> = Section { words: &[], flags: &[], bits: 0, per_word: 1 };

impl Section<'_> {
    /// Anything outside the supplied data reads as 0, which is never settled.
    #[inline(always)]
    fn get(&self, index: u32) -> u8 {
        if self.bits == 0 {
            return self.flags.first().copied().unwrap_or(0);
        }
        let word = index / self.per_word;
        let at = word as usize * 8;
        let Some(bytes) = self.words.get(at..at + 8) else { return 0 };
        let value = u64::from_le_bytes(bytes.try_into().unwrap());
        let entry = value >> ((index - word * self.per_word) * self.bits) & ((1 << self.bits) - 1);
        self.flags.get(entry as usize).copied().unwrap_or(0)
    }
}

fn int(buffer: &[u8], at: usize) -> Option<i32> {
    Some(i32::from_le_bytes(buffer.get(at..at + 4)?.try_into().ok()?))
}

fn size(buffer: &[u8], at: usize) -> Option<usize> {
    usize::try_from(int(buffer, at)?).ok()
}

fn range(buffer: &[u8], from: usize, len: usize) -> Option<&[u8]> {
    buffer.get(from..from.checked_add(len)?)
}

pub fn scan(buffer: &mut [u8]) -> Option<()> {
    let sections = size(buffer, 0)?;
    let count = size(buffer, 4)?;
    let positions_at = size(buffer, 8)?;
    let output_at = size(buffer, 12)?;
    // The output comes last, so the input can be borrowed beside it.
    let (input, output) = buffer.split_at_mut_checked(output_at)?;
    let output = output.get_mut(..count)?;
    let positions = range(input, positions_at, count.checked_mul(4)?)?;

    let mut slots = Vec::with_capacity(sections.checked_mul(5)?.min(4096));
    for i in 0..sections * 5 {
        let at = HEADER + i * SLOT;
        let bits = int(input, at)?;
        slots.push(if bits < 0 {
            UNKNOWN
        } else {
            if bits > 16 {
                return None;
            }
            let bits = bits as u32;
            let per_word = if bits == 0 { 1 } else { 64 / bits };
            let words = if bits == 0 { 0 } else { WORDS.div_ceil(per_word as usize) * 8 };
            Section {
                words: range(input, size(input, at + 4)?, words)?,
                flags: range(input, size(input, at + 8)?, size(input, at + 12)?)?,
                bits,
                per_word,
            }
        });
    }
    for (out, p) in output.iter_mut().zip(positions.chunks_exact(4)) {
        let p = u32::from_le_bytes(p.try_into().unwrap());
        *out = settled(&slots, sections, p)? as u8;
    }
    Some(())
}

/// Returns None if the position lies outside the chunk.
#[inline(always)]
fn settled(slots: &[Section], sections: usize, p: u32) -> Option<bool> {
    let sy = (p >> 12) as usize;
    if sy >= sections {
        return None;
    }
    let i = p & 0xfff;
    let centre = &slots[sy];
    let own = centre.get(i);
    let (below_ok, side_ok) = if own & WATER_SOURCE != 0 {
        (if own & OPEN_WATER != 0 { OPEN_WATER | NO_HOLD } else { NO_HOLD }, WATER | NO_HOLD)
    } else if own & LAVA_SOURCE != 0 {
        (LAVA | NO_HOLD, LAVA | WATER | NO_HOLD)
    } else {
        return Some(false);
    };
    let below = if i >= 256 {
        centre.get(i - 256)
    } else if sy > 0 {
        slots[sy - 1].get(i | 0xf00)
    } else {
        return Some(false);
    };
    let side = |chunk: usize, index: u32| slots[chunk * sections + sy].get(index) & side_ok != 0;
    Some(
        below & below_ok != 0
            && if i & 15 != 0 { side(0, i - 1) } else { side(1, i | 15) }
            && if i & 15 != 15 { side(0, i + 1) } else { side(2, i & !15) }
            && if i & 0xf0 != 0 { side(0, i - 16) } else { side(3, i | 0xf0) }
            && if i & 0xf0 != 0xf0 { side(0, i + 16) } else { side(4, i & !0xf0) },
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    const PALETTE: [u8; 7] = [
        0,
        NO_HOLD,
        WATER | WATER_SOURCE | OPEN_WATER,
        WATER,
        LAVA | LAVA_SOURCE,
        LAVA,
        WATER | WATER_SOURCE,
    ];

    struct Rng(u64);
    impl Rng {
        fn next(&mut self, n: u64) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0 % n
        }
    }

    /// cells[chunk][y << 8 | z << 4 | x] holds palette indexes.
    fn request(cells: &[Vec<u8>], sections: usize, bits: usize) -> (Vec<u8>, usize) {
        let count = sections * 4096;
        let mut b = vec![0u8; HEADER + sections * 5 * SLOT];
        let flags_at = b.len();
        b.extend(PALETTE);
        b.resize(b.len().next_multiple_of(8), 0);
        let per = 64 / bits;
        for c in 0..5 {
            for s in 0..sections {
                let at = HEADER + (c * sections + s) * SLOT;
                let start = b.len();
                for word in cells[c][s * 4096..][..4096].chunks(per) {
                    let v = word.iter().enumerate().fold(0u64, |v, (i, &e)| v | (e as u64) << (i * bits));
                    b.extend(v.to_le_bytes());
                }
                for (k, v) in [bits, start, flags_at, PALETTE.len()].into_iter().enumerate() {
                    b[at + k * 4..][..4].copy_from_slice(&(v as i32).to_le_bytes());
                }
            }
        }
        let positions_at = b.len();
        for p in 0..count as u32 {
            b.extend(p.to_le_bytes());
        }
        let output_at = b.len();
        b.resize(output_at + count, 9);
        for (k, v) in [sections, count, positions_at, output_at].into_iter().enumerate() {
            b[k * 4..][..4].copy_from_slice(&(v as i32).to_le_bytes());
        }
        (b, output_at)
    }

    fn reference(cells: &[Vec<u8>], x: i32, y: i32, z: i32) -> bool {
        let at = |x: i32, y: i32, z: i32| {
            let c = if x < 0 { 1 } else if x > 15 { 2 } else if z < 0 { 3 } else if z > 15 { 4 } else { 0 };
            PALETTE[cells[c][(y << 8 | (z & 15) << 4 | x & 15) as usize] as usize]
        };
        if y == 0 {
            return false;
        }
        let own = at(x, y, z);
        let below = at(x, y - 1, z);
        let sides = [at(x - 1, y, z), at(x + 1, y, z), at(x, y, z - 1), at(x, y, z + 1)];
        if own & WATER_SOURCE != 0 {
            (below & NO_HOLD != 0 || own & below & OPEN_WATER != 0)
                && sides.iter().all(|s| s & (WATER | NO_HOLD) != 0)
        } else if own & LAVA_SOURCE != 0 {
            below & (LAVA | NO_HOLD) != 0 && sides.iter().all(|s| s & (LAVA | WATER | NO_HOLD) != 0)
        } else {
            false
        }
    }

    #[test]
    fn matches_plain_version() {
        let mut rng = Rng(0x9e3779b97f4a7c15);
        let mut hits = 0;
        for (round, bits) in [3, 4, 5, 6, 7, 8, 13, 16].into_iter().enumerate() {
            let sections = 1 + round % 3;
            // Few air cells, so that settled positions are common.
            let cells: Vec<Vec<u8>> = (0..5)
                .map(|_| (0..sections * 4096).map(|_| if rng.next(12) == 0 { 0 } else { 1 + rng.next(6) as u8 }).collect())
                .collect();
            let (mut b, out) = request(&cells, sections, bits);
            assert_eq!(scan(&mut b), Some(()));
            for p in 0..sections * 4096 {
                let want = reference(&cells, (p & 15) as i32, (p >> 8) as i32, (p >> 4 & 15) as i32);
                assert_eq!(b[out + p], want as u8, "bits {bits} position {p}");
                hits += want as usize;
            }
        }
        assert!(hits > 1000);
    }

    #[test]
    fn damaged_requests_never_panic_or_invent_settled() {
        let mut rng = Rng(77);
        let cells = vec![vec![2u8; 4096]; 5];
        let (good, out) = request(&cells, 1, 4);
        for _ in 0..20_000 {
            let mut b = good.clone();
            let at = rng.next((HEADER + 5 * SLOT) as u64) as usize;
            b[at] = rng.next(256) as u8;
            b.truncate(b.len() - rng.next(64) as usize);
            let _ = scan(&mut b);
        }
        let mut b = good;
        b[HEADER..HEADER + 4].copy_from_slice(&(-1i32).to_le_bytes());
        assert_eq!(scan(&mut b), Some(()));
        assert!(b[out..].iter().all(|&v| v == 0));
    }
}

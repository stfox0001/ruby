//! Finds which entity boxes of one section touch a search box.
//!
//! The table holds six columns of `capacity` doubles: minX, minY, minZ, maxX, maxY, maxZ. An empty
//! row holds NaN and never matches, because every comparison with NaN is false.

pub const COLUMNS: usize = 6;

/// `query` is minX, minY, minZ, maxX, maxY, maxZ. Writes the matching rows in order and returns
/// how many there are. Same comparisons as `AABB.intersects`.
pub fn find(table: &[f64], capacity: usize, rows: usize, query: &[f64; COLUMNS], out: &mut [u32]) -> Option<usize> {
    if rows > capacity || out.len() < rows || table.len() < capacity.checked_mul(COLUMNS)? {
        return None;
    }
    #[cfg(target_arch = "x86_64")]
    if is_x86_feature_detected!("avx2") {
        // SAFETY: AVX2 is present and the sizes were checked above.
        return Some(unsafe { find_avx2(table, capacity, rows, query, out) });
    }
    Some(find_from(0, 0, table, capacity, rows, query, out))
}

fn find_from(start: usize, mut count: usize, table: &[f64], capacity: usize, rows: usize, q: &[f64; COLUMNS], out: &mut [u32]) -> usize {
    let at = |column: usize, row: usize| table[column * capacity + row];
    for row in start..rows {
        // `&` instead of `&&`: in a crowd these branches cannot be predicted.
        let hit = (at(0, row) < q[3]) & (at(3, row) > q[0]) & (at(1, row) < q[4]) & (at(4, row) > q[1]) & (at(2, row) < q[5]) & (at(5, row) > q[2]);
        out[count.min(rows - 1)] = row as u32;
        count += hit as usize;
    }
    count
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
unsafe fn find_avx2(table: &[f64], capacity: usize, rows: usize, q: &[f64; COLUMNS], out: &mut [u32]) -> usize {
    use std::arch::x86_64::*;
    let mut count = 0;
    let whole = rows & !3;
    let columns: [*const f64; COLUMNS] = std::array::from_fn(|c| table.as_ptr().add(c * capacity));
    let q = q.map(|v| _mm256_set1_pd(v));
    for row in (0..whole).step_by(4) {
        let mut hits = _mm256_castsi256_pd(_mm256_set1_epi64x(-1));
        for axis in 0..3 {
            let low = _mm256_loadu_pd(columns[axis].add(row));
            let high = _mm256_loadu_pd(columns[axis + 3].add(row));
            hits = _mm256_and_pd(hits, _mm256_cmp_pd::<_CMP_LT_OQ>(low, q[axis + 3]));
            hits = _mm256_and_pd(hits, _mm256_cmp_pd::<_CMP_GT_OQ>(high, q[axis]));
        }
        let mut mask = _mm256_movemask_pd(hits) as u32;
        while mask != 0 {
            // There are never more matches than rows, so this stays inside `out`.
            *out.get_unchecked_mut(count) = row as u32 + mask.trailing_zeros();
            count += 1;
            mask &= mask - 1;
        }
    }
    let q: [f64; COLUMNS] = q.map(|v| _mm256_cvtsd_f64(v));
    find_from(whole, count, table, capacity, rows, &q, out)
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Rng(u64);
    impl Rng {
        fn next(&mut self) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0
        }
        /// Few distinct values, so touching edges happen often. Some are special.
        fn value(&mut self) -> f64 {
            match self.next() % 40 {
                0 => f64::NAN,
                1 => f64::INFINITY,
                2 => f64::NEG_INFINITY,
                3 => -0.0,
                n => (n as f64 - 20.0) * 0.5,
            }
        }
    }

    fn intersects(b: [f64; 6], q: [f64; 6]) -> bool {
        b[0] < q[3] && b[3] > q[0] && b[1] < q[4] && b[4] > q[1] && b[2] < q[5] && b[5] > q[2]
    }

    #[test]
    fn same_as_the_java_comparison() {
        let mut rng = Rng(0x9E37_79B9_7F4A_7C15);
        let mut total = 0;
        for round in 0..20_000 {
            let rows = round % 70;
            let capacity = rows + (rng.next() % 5) as usize;
            let table: Vec<f64> = (0..capacity * 6).map(|_| rng.value()).collect();
            let query: [f64; 6] = std::array::from_fn(|i| if i < 3 { rng.value() - 4.0 } else { rng.value() + 4.0 });
            let expected: Vec<u32> = (0..rows).filter(|&r| intersects(std::array::from_fn(|c| table[c * capacity + r]), query)).map(|r| r as u32).collect();
            let mut out = vec![0; rows];
            let n = find(&table, capacity, rows, &query, &mut out).unwrap();
            assert_eq!(out[..n], expected[..]);
            let n = if rows == 0 { 0 } else { find_from(0, 0, &table, capacity, rows, &query, &mut out) };
            assert_eq!(out[..n], expected[..]);
            total += n;
        }
        assert!(total > 10_000, "the test must produce matches: {total}");
    }

    #[test]
    fn refuses_wrong_sizes() {
        assert_eq!(find(&[0.0; 6], 1, 2, &[0.0; 6], &mut [0; 2]), None);
        assert_eq!(find(&[0.0; 6], 2, 1, &[0.0; 6], &mut [0; 2]), None);
        assert_eq!(find(&[0.0; 6], 1, 1, &[0.0; 6], &mut []), None);
    }
}

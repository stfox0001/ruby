//! Evaluates a formula for many heights of one column at a time. What only depends on x and z is done once, and heights
//! in the same cell of a noise share its gradients. The operations on each value stay those of the original, in its order.
use super::*;

pub(super) const LANES: usize = 64;
pub(super) type Lanes = [f64; LANES];
const ZERO: Lanes = [0.0; LANES];

/// Up to 64 heights of a column.
#[derive(Clone, Copy)]
pub(super) struct Heights {
    pub x: i32,
    pub z: i32,
    pub first: i32,
    pub step: i32,
    pub count: usize,
}

impl Heights {
    fn y(&self, i: usize) -> i32 {
        self.first.wrapping_add(self.step.wrapping_mul(i as i32))
    }

    fn at(&self, i: usize) -> Pos {
        Pos { x: self.x, y: self.y(i), z: self.z }
    }

    pub fn all(&self) -> u64 {
        u64::MAX >> (LANES - self.count)
    }

    fn scaled(&self, f: impl Fn(f64) -> f64) -> Lanes {
        let mut out = ZERO;
        for (i, v) in out[..self.count].iter_mut().enumerate() {
            *v = f(self.y(i) as f64);
        }
        out
    }
}

/// The values of a part that is used more than once, as far as they were needed in this call.
pub(super) struct Shared {
    pub call: u64,
    pub known: u64,
    pub values: Lanes,
}

fn lanes(mut mask: u64) -> impl Iterator<Item = usize> {
    std::iter::from_fn(move || {
        let i = mask.trailing_zeros() as usize;
        mask &= mask.wrapping_sub(1);
        (i < LANES).then_some(i)
    })
}

fn where_lanes(want: u64, values: &Lanes, f: impl Fn(f64) -> bool) -> u64 {
    let mut mask = 0;
    for (i, v) in values.iter().enumerate() {
        mask |= (f(*v) as u64) << i;
    }
    mask & want
}

/// The repeated heights of the old noise.
struct Smear<'a> {
    step: f64,
    limit: &'a Lanes,
}

impl Improved {
    /// `y * scale` is wrapped here, `x` and `z` already are. Fills every lane whose cell has a wanted one.
    #[inline(always)]
    #[allow(clippy::too_many_arguments)]
    fn lanes(&self, x: f64, y: &Lanes, scale: f64, z: f64, smear: Option<Smear>, count: usize, want: u64, out: &mut Lanes) {
        let (x, z) = (x + self.xo, z + self.zo);
        let (i, k) = (floor(x), floor(z));
        let (fx, fz) = (x - i as f64, z - k as f64);
        let (sx, sz) = (smooth(fx), smooth(fz));
        let (fx1, fz1) = (fx - 1.0, fz - 1.0);
        let (pa, pb, k) = (self.p(i), self.p(i.wrapping_add(1)), k & 255);
        let (mut cell, mut fy, mut dy) = (ZERO, ZERO, ZERO);
        for n in 0..count {
            // Saturating like Mth.lfloor and Mth.floor: a plain f64 floor differs once |v| passes the long/int range.
            let v = wrap(y[n] * scale) + self.yo;
            cell[n] = floor(v) as f64;
            fy[n] = v - cell[n];
        }
        match smear {
            Some(s) if s.step != 0.0 => {
                for n in 0..count {
                    let limit = s.limit[n];
                    let t = if limit >= 0.0 && limit < fy[n] { limit } else { fy[n] };
                    dy[n] = fy[n] - floor(t / s.step + 1.0E-7f32 as f64) as f64 * s.step;
                }
            }
            _ => dy = fy,
        }
        let mut start = 0;
        while start < count {
            let this = cell[start];
            let mut end = start + 1;
            while end < count && cell[end] == this {
                end += 1;
            }
            let run = (u64::MAX >> (LANES - (end - start))) << start;
            if want & run != 0 {
                let j = this as i32 & 255;
                let (aa, ab) = (self.p(pa + j) + k, self.p(pa + j + 1) + k);
                let (ba, bb) = (self.p(pb + j) + k, self.p(pb + j + 1) + k);
                let corner = |i: i32, x: f64, z: f64| {
                    let g = &GRADIENT[(self.p(i) & 15) as usize];
                    (g[0] * x, g[1], g[2] * z)
                };
                let c0 = corner(aa, fx, fz);
                let c1 = corner(ba, fx1, fz);
                let c2 = corner(ab, fx, fz);
                let c3 = corner(bb, fx1, fz);
                let c4 = corner(aa + 1, fx, fz1);
                let c5 = corner(ba + 1, fx1, fz1);
                let c6 = corner(ab + 1, fx, fz1);
                let c7 = corner(bb + 1, fx1, fz1);
                let dot = |c: (f64, f64, f64), y: f64| c.0 + c.1 * y + c.2;
                for ((v, &y), &fy) in out[start..end].iter_mut().zip(&dy[start..end]).zip(&fy[start..end]) {
                    let y1 = y - 1.0;
                    let sy = smooth(fy);
                    let near = lerp(sy, lerp(sx, dot(c0, y), dot(c1, y)), lerp(sx, dot(c2, y1), dot(c3, y1)));
                    let far = lerp(sy, lerp(sx, dot(c4, y), dot(c5, y)), lerp(sx, dot(c6, y1), dot(c7, y1)));
                    *v = lerp(sz, near, far);
                }
            }
            start = end;
        }
    }
}

impl Program {
    #[inline(always)]
    #[allow(clippy::too_many_arguments)]
    fn perlin_lanes(&self, n: u32, x: f64, y: &Lanes, z: f64, count: usize, want: u64, sum: &mut Lanes) {
        let mut v = ZERO;
        for o in &self.perlins[n as usize].octaves {
            let noise = &self.improved[o.noise as usize];
            noise.lanes(wrap(x * o.input), y, o.input, wrap(z * o.input), None, count, want, &mut v);
            for i in 0..count {
                sum[i] += o.amplitude * v[i] * o.value;
            }
        }
    }

    #[inline(always)]
    #[allow(clippy::too_many_arguments)]
    fn normal_lanes_any(&self, n: u32, x: f64, y: &Lanes, z: f64, count: usize, want: u64, out: &mut Lanes) {
        let n = &self.normals[n as usize];
        let (mut first, mut second, mut far) = (ZERO, ZERO, ZERO);
        for i in 0..count {
            far[i] = y[i] * SECOND;
        }
        self.perlin_lanes(n.first, x, y, z, count, want, &mut first);
        self.perlin_lanes(n.second, x * SECOND, &far, z * SECOND, count, want, &mut second);
        for i in 0..count {
            out[i] = (first[i] + second[i]) * n.factor;
        }
    }

    #[inline(always)]
    fn blended_lanes_any(&self, b: &Blended, h: &Heights, want: u64, out: &mut Lanes) {
        let count = h.count;
        let (x, z) = (h.x as f64 * b.xz, h.z as f64 * b.xz);
        let y = h.scaled(|y| y * b.y);
        let main_y = h.scaled(|v| v * b.y / b.y_factor);
        let (mx, mz) = (x / b.xz_factor, z / b.xz_factor);
        let step = b.y * b.smear;
        let main_step = step / b.y_factor;
        let (mut v, mut limit, mut main) = (ZERO, ZERO, ZERO);
        let mut f = 1.0;
        for i in 0..8 {
            if let Some(noise) = self.octave(b.main, i) {
                for n in 0..count {
                    limit[n] = main_y[n] * f;
                }
                let smear = Smear { step: main_step * f, limit: &limit };
                noise.lanes(wrap(mx * f), &main_y, f, wrap(mz * f), Some(smear), count, want, &mut v);
                for n in 0..count {
                    main[n] += v[n] / f;
                }
            }
            f /= 2.0;
        }
        for t in &mut main[..count] {
            *t = (*t / 10.0 + 1.0) / 2.0;
        }
        let want_low = want & !where_lanes(want, &main, |t| t >= 1.0);
        let want_high = want & !where_lanes(want, &main, |t| t <= 0.0);
        let mut sums = [ZERO; 2];
        for ((perlin, want), sum) in [(b.low, want_low), (b.high, want_high)].into_iter().zip(&mut sums) {
            if want == 0 {
                continue;
            }
            f = 1.0;
            for i in 0..16 {
                if let Some(noise) = self.octave(perlin, i) {
                    for n in 0..count {
                        limit[n] = y[n] * f;
                    }
                    let smear = Smear { step: step * f, limit: &limit };
                    noise.lanes(wrap(x * f), &y, f, wrap(z * f), Some(smear), count, want, &mut v);
                    for n in 0..count {
                        sum[n] += v[n] / f;
                    }
                }
                f /= 2.0;
            }
        }
        for i in lanes(want) {
            // The original leaves the sum that it does not need at 0.
            let low = if want_low >> i & 1 != 0 { sums[0][i] } else { 0.0 };
            let high = if want_high >> i & 1 != 0 { sums[1][i] } else { 0.0 };
            out[i] = clamped_lerp(low / 512.0, high / 512.0, main[i]) / 128.0;
        }
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx2")]
    #[allow(clippy::too_many_arguments)]
    unsafe fn normal_lanes_avx2(&self, n: u32, x: f64, y: &Lanes, z: f64, count: usize, want: u64, out: &mut Lanes) {
        self.normal_lanes_any(n, x, y, z, count, want, out)
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx2")]
    unsafe fn blended_lanes_avx2(&self, b: &Blended, h: &Heights, want: u64, out: &mut Lanes) {
        self.blended_lanes_any(b, h, want, out)
    }

    #[allow(clippy::too_many_arguments)]
    fn normal_lanes(&self, n: u32, x: f64, y: &Lanes, z: f64, count: usize, want: u64, out: &mut Lanes) {
        #[cfg(target_arch = "x86_64")]
        if is_x86_feature_detected!("avx2") {
            // SAFETY: the processor has AVX2.
            return unsafe { self.normal_lanes_avx2(n, x, y, z, count, want, out) };
        }
        self.normal_lanes_any(n, x, y, z, count, want, out)
    }

    fn blended_lanes(&self, b: &Blended, h: &Heights, want: u64, out: &mut Lanes) {
        #[cfg(target_arch = "x86_64")]
        if is_x86_feature_detected!("avx2") {
            // SAFETY: the processor has AVX2.
            return unsafe { self.blended_lanes_avx2(b, h, want, out) };
        }
        self.blended_lanes_any(b, h, want, out)
    }

    /// Fills the wanted lanes of `out`; the others may hold anything.
    pub(super) fn lanes(&self, s: &mut State, n: u32, h: &Heights, area: Area, want: u64, out: &mut Lanes) {
        let node = &self.nodes[n as usize];
        if want == 0 {
            return;
        }
        if !node.tall {
            *out = [self.eval(s, n, h.at(want.trailing_zeros() as usize), area); LANES];
            return;
        }
        if node.depth > MAX_COLUMN_DEPTH {
            lanes(want).for_each(|i| out[i] = self.eval(s, n, h.at(i), area));
            return;
        }
        if node.memo == NONE {
            return self.calculate_lanes(s, node, h, area, want, out);
        }
        let memo = node.memo as usize;
        let call = s.call;
        let shared = s.shared[memo].get_or_insert_with(|| Box::new(Shared { call: 0, known: 0, values: ZERO }));
        if shared.call != call {
            shared.call = call;
            shared.known = 0;
        }
        let missing = want & !shared.known;
        if missing != 0 {
            let mut fresh = ZERO;
            self.calculate_lanes(s, node, h, area, missing, &mut fresh);
            if let Some(shared) = &mut s.shared[memo] {
                shared.known |= missing;
                lanes(missing).for_each(|i| shared.values[i] = fresh[i]);
            }
        }
        if let Some(shared) = &s.shared[memo] {
            *out = shared.values;
        }
    }

    fn calculate_lanes(&self, s: &mut State, node: &Node, h: &Heights, area: Area, want: u64, out: &mut Lanes) {
        let (x, z, count) = (h.x as f64, h.z as f64, h.count);
        match node.op {
            Op::Noise { noise, xz, y } => self.normal_lanes(noise, x * xz, &h.scaled(|v| v * y), z * xz, count, want, out),
            Op::Shift(noise) => {
                self.normal_lanes(noise, x * 0.25, &h.scaled(|v| v * 0.25), z * 0.25, count, want, out);
                out.iter_mut().for_each(|v| *v *= 4.0);
            }
            Op::Shifted { shift, xz, y, noise } if !self.nodes[shift[0] as usize].tall && !self.nodes[shift[2] as usize].tall => {
                let a = x * xz + self.eval(s, shift[0], h.at(0), area);
                let c = z * xz + self.eval(s, shift[2], h.at(0), area);
                let mut b = ZERO;
                self.lanes(s, shift[1], h, area, want, &mut b);
                let ys = h.scaled(|v| v * y);
                for i in 0..count {
                    b[i] += ys[i];
                }
                self.normal_lanes(noise, a, &b, c, count, want, out);
            }
            Op::Weird { input, noise, second } => {
                let mut rarity = ZERO;
                self.lanes(s, input, h, area, want, &mut rarity);
                rarity.iter_mut().for_each(|v| *v = if second { rarity_2d(*v) } else { rarity_3d(*v) });
                let mut left = want;
                while left != 0 {
                    let r = rarity[left.trailing_zeros() as usize];
                    let same = where_lanes(left, &rarity, |v| v == r);
                    let mut v = ZERO;
                    self.normal_lanes(noise, x / r, &h.scaled(|y| y / r), z / r, count, same, &mut v);
                    lanes(same).for_each(|i| out[i] = r * v[i].abs());
                    left &= !same;
                }
            }
            Op::Range { input, low, high, inside, outside } => {
                let mut v = ZERO;
                self.lanes(s, input, h, area, want, &mut v);
                let chosen = where_lanes(want, &v, |v| v >= low && v < high);
                self.lanes(s, inside, h, area, chosen, out);
                let other = want & !chosen;
                if other != 0 {
                    self.lanes(s, outside, h, area, other, &mut v);
                    lanes(other).for_each(|i| out[i] = v[i]);
                }
            }
            Op::Gradient { from, to, from_value, to_value } => *out = h.scaled(|y| clamped_lerp(from_value, to_value, (y - from) / (to - from))),
            Op::Blended(ref b) => self.blended_lanes(b, h, want, out),
            Op::Add(a, b) => {
                let mut v = ZERO;
                self.lanes(s, a, h, area, want, out);
                self.lanes(s, b, h, area, want, &mut v);
                out.iter_mut().zip(&v).for_each(|(a, b)| *a += b);
            }
            Op::Mul(a, b) => {
                let mut v = ZERO;
                self.lanes(s, a, h, area, want, out);
                self.lanes(s, b, h, area, where_lanes(want, out, |v| v != 0.0), &mut v);
                out.iter_mut().zip(&v).for_each(|(a, b)| *a = if *a == 0.0 { 0.0 } else { *a * b });
            }
            Op::Min(a, b, lowest) => {
                let mut v = ZERO;
                self.lanes(s, a, h, area, want, out);
                let open = want & !where_lanes(want, out, |v| v < lowest);
                self.lanes(s, b, h, area, open, &mut v);
                lanes(open).for_each(|i| out[i] = min(out[i], v[i]));
            }
            Op::Max(a, b, highest) => {
                let mut v = ZERO;
                self.lanes(s, a, h, area, want, out);
                let open = want & !where_lanes(want, out, |v| v > highest);
                self.lanes(s, b, h, area, open, &mut v);
                lanes(open).for_each(|i| out[i] = max(out[i], v[i]));
            }
            Op::MulBy(a, by) => {
                self.lanes(s, a, h, area, want, out);
                out.iter_mut().for_each(|v| *v *= by);
            }
            Op::AddTo(a, to) => {
                self.lanes(s, a, h, area, want, out);
                out.iter_mut().for_each(|v| *v += to);
            }
            Op::Map(kind, a) => {
                self.lanes(s, a, h, area, want, out);
                out.iter_mut().for_each(|v| *v = map(kind, *v));
            }
            Op::Clamp(a, low, high) => {
                self.lanes(s, a, h, area, want, out);
                out.iter_mut().for_each(|v| *v = clamp(*v, low, high));
            }
            Op::Flat(a) if !area.contains(h.x, h.z) => self.lanes(s, a, h, area, want, out),
            Op::Flat(_) => *out = [self.calculate(s, node, h.at(0), area); LANES],
            // Splines along the height and noise that is shifted differently at each height.
            _ => lanes(want).for_each(|i| out[i] = self.calculate(s, node, h.at(i), area)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// ImprovedNoise(new LegacyRandomSource(1)), sampled by vanilla 1.20.1 at x = 0.3, z = 0.7 and y = PerlinNoise.wrap(v):
    /// (v, noise(x, y, z) bits, noise(x, y, z, 0.5, -1.0) bits). Huge v keeps a huge y, as Mth.lfloor saturates.
    const VANILLA: [(f64, u64, u64); 7] = [
        (1.0e27, 0xe16fb8192d7014b0, 0xe16fb8192d7014b0),
        (-1.0e27, 0xe1c70d4657ef04e9, 0xe1c70d4657ef04e9),
        (4.0e26, 0xe05517868b4226b4, 0xe05517868b4226b4),
        (3.0e26, 0x3fb62a0151198dec, 0x3fda419b2e98e762),
        (1.0e20, 0x3fb62a01535147bc, 0x3fda419b2f273bc7),
        (123.4, 0x3fd8f44eeaeaddf8, 0x3fd8f44eeaeaddf8),
        (-5.5, 0xbfc180ce1dfad62c, 0xbfc180ce1dfad62c),
    ];

    #[rustfmt::skip]
    const P: [u8; 256] = [
        85,92,42,62,65,212,73,40,50,246,162,18,80,234,20,200,206,187,148,177,82,74,151,84,141,12,166,122,171,72,191,226,
        59,96,221,149,93,97,79,63,52,139,21,216,240,251,252,194,15,104,49,255,156,225,160,86,142,153,218,83,23,215,195,161,
        227,56,111,39,238,24,68,207,185,123,13,51,237,172,137,180,235,45,64,102,253,118,170,31,69,189,249,152,144,204,208,
        233,190,61,33,3,196,179,95,230,71,130,8,250,76,103,143,131,58,242,55,138,146,213,124,29,181,37,136,243,44,94,7,81,
        199,186,168,77,38,140,220,88,247,1,201,35,17,116,114,164,154,158,128,70,241,66,60,132,14,163,53,165,117,182,223,
        198,133,5,112,174,115,203,248,176,0,183,2,99,75,67,4,126,30,87,109,210,22,98,192,155,127,48,36,175,78,119,32,231,
        100,121,232,157,135,244,47,224,228,150,105,167,57,25,113,205,236,245,211,219,9,169,202,229,188,222,147,159,178,217,
        11,28,10,26,125,16,91,184,110,239,101,193,120,173,254,19,54,145,90,6,197,108,129,89,41,34,214,27,134,107,43,106,46,
        209,
    ];

    #[test]
    fn lanes_wrap_huge_heights_like_vanilla() {
        let n = Improved { xo: 187.10481682004246, yo: 104.98068774200362, zo: 53.17499937528757, p: P };
        let (x, z) = (wrap(0.3), wrap(0.7));
        let limit = [-1.0; LANES];
        for (v, plain, smeared) in VANILLA {
            assert_eq!(n.plain(x, wrap(v), z).to_bits(), plain, "scalar {v:e}");
            assert_eq!(n.smeared(x, wrap(v), z, 0.5, -1.0).to_bits(), smeared, "scalar smeared {v:e}");
            let y = [v; LANES];
            let mut out = ZERO;
            n.lanes(x, &y, 1.0, z, None, 3, 0b111, &mut out);
            for o in &out[..3] {
                assert_eq!(o.to_bits(), plain, "lanes {v:e}");
            }
            let mut out = ZERO;
            n.lanes(x, &y, 1.0, z, Some(Smear { step: 0.5, limit: &limit }), 3, 0b111, &mut out);
            for o in &out[..3] {
                assert_eq!(o.to_bits(), smeared, "lanes smeared {v:e}");
            }
        }
    }
}

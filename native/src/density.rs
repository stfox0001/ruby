//! The terrain formulas of a dimension, translated once and then evaluated without Java objects.
//! Every operation is done in the order of the original, because the results have to be equal bit by bit.
mod columns;

use columns::{Heights, Shared, LANES};
use std::cell::RefCell;
use std::cell::Cell;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Mutex;

const NONE: u32 = u32::MAX;
/// Formulas are evaluated recursively on the stacks of Java threads.
const MAX_DEPTH: u32 = 200;
/// Columns need about 7 KB of stack for each step inside of another. Java threads have 1 MB.
const MAX_COLUMN_DEPTH: u32 = 48;
/// The second half of a noise is sampled at slightly larger distances.
const SECOND: f64 = 1.0181268882175227;

const GRADIENT: [[f64; 4]; 16] = [
    [1., 1., 0., 0.],
    [-1., 1., 0., 0.],
    [1., -1., 0., 0.],
    [-1., -1., 0., 0.],
    [1., 0., 1., 0.],
    [-1., 0., 1., 0.],
    [1., 0., -1., 0.],
    [-1., 0., -1., 0.],
    [0., 1., 1., 0.],
    [0., -1., 1., 0.],
    [0., 1., -1., 0.],
    [0., -1., -1., 0.],
    [1., 1., 0., 0.],
    [0., -1., 1., 0.],
    [-1., 1., 0., 0.],
    [0., -1., -1., 0.],
];

#[inline(always)]
fn floor(v: f64) -> i32 {
    let i = v as i32;
    if v < i as f64 {
        i.wrapping_sub(1)
    } else {
        i
    }
}

#[inline(always)]
fn wrap(v: f64) -> f64 {
    let t = v / 3.3554432E7 + 0.5;
    let i = t as i64;
    let i = if t < i as f64 { i.wrapping_sub(1) } else { i };
    v - i as f64 * 3.3554432E7
}

#[inline(always)]
fn lerp(t: f64, a: f64, b: f64) -> f64 {
    a + t * (b - a)
}

#[inline(always)]
fn smooth(v: f64) -> f64 {
    v * v * v * (v * (v * 6.0 - 15.0) + 10.0)
}

/// Java's Math.min: NaN wins and -0.0 is below 0.0.
#[inline(always)]
fn min(a: f64, b: f64) -> f64 {
    if a.is_nan() {
        a
    } else if a == 0.0 && b == 0.0 {
        if b.is_sign_negative() {
            b
        } else {
            a
        }
    } else if a <= b {
        a
    } else {
        b
    }
}

#[inline(always)]
fn max(a: f64, b: f64) -> f64 {
    if a.is_nan() {
        a
    } else if a == 0.0 && b == 0.0 {
        if a.is_sign_negative() {
            b
        } else {
            a
        }
    } else if a >= b {
        a
    } else {
        b
    }
}

#[inline(always)]
fn clamp(v: f64, low: f64, high: f64) -> f64 {
    if v < low {
        low
    } else {
        min(v, high)
    }
}

#[inline(always)]
fn clamped_lerp(a: f64, b: f64, t: f64) -> f64 {
    if t < 0.0 {
        a
    } else if t > 1.0 {
        b
    } else {
        lerp(t, a, b)
    }
}

struct Improved {
    xo: f64,
    yo: f64,
    zo: f64,
    p: [u8; 256],
}

impl Improved {
    #[inline(always)]
    fn p(&self, i: i32) -> i32 {
        self.p[(i & 255) as usize] as i32
    }

    #[inline(always)]
    fn dot(&self, i: i32, x: f64, y: f64, z: f64) -> f64 {
        let g = &GRADIENT[(self.p(i) & 15) as usize];
        g[0] * x + g[1] * y + g[2] * z
    }

    #[inline(always)]
    fn plain(&self, x: f64, y: f64, z: f64) -> f64 {
        let (x, y, z) = (x + self.xo, y + self.yo, z + self.zo);
        let (i, j, k) = (floor(x), floor(y), floor(z));
        let fy = y - j as f64;
        self.sample([i, j, k], x - i as f64, fy, z - k as f64, fy)
    }

    /// The old noise, which repeats heights in steps of `step`.
    #[inline]
    fn smeared(&self, x: f64, y: f64, z: f64, step: f64, limit: f64) -> f64 {
        let (x, y, z) = (x + self.xo, y + self.yo, z + self.zo);
        let (i, j, k) = (floor(x), floor(y), floor(z));
        let fy = y - j as f64;
        let down = if step != 0.0 {
            let t = if limit >= 0.0 && limit < fy { limit } else { fy };
            floor(t / step + 1.0E-7f32 as f64) as f64 * step
        } else {
            0.0
        };
        self.sample([i, j, k], x - i as f64, fy - down, z - k as f64, fy)
    }

    #[inline(always)]
    fn sample(&self, [i, j, k]: [i32; 3], x: f64, y: f64, z: f64, y_smooth: f64) -> f64 {
        let (j, k) = (j & 255, k & 255);
        let a = self.p(i) + j;
        let b = self.p(i.wrapping_add(1)) + j;
        let (aa, ab) = (self.p(a) + k, self.p(a + 1) + k);
        let (ba, bb) = (self.p(b) + k, self.p(b + 1) + k);
        let (x1, y1, z1) = (x - 1.0, y - 1.0, z - 1.0);
        let d0 = self.dot(aa, x, y, z);
        let d1 = self.dot(ba, x1, y, z);
        let d2 = self.dot(ab, x, y1, z);
        let d3 = self.dot(bb, x1, y1, z);
        let d4 = self.dot(aa + 1, x, y, z1);
        let d5 = self.dot(ba + 1, x1, y, z1);
        let d6 = self.dot(ab + 1, x, y1, z1);
        let d7 = self.dot(bb + 1, x1, y1, z1);
        let (sx, sy, sz) = (smooth(x), smooth(y_smooth), smooth(z));
        let near = lerp(sy, lerp(sx, d0, d1), lerp(sx, d2, d3));
        let far = lerp(sy, lerp(sx, d4, d5), lerp(sx, d6, d7));
        lerp(sz, near, far)
    }
}

struct Octave {
    noise: u32,
    input: f64,
    amplitude: f64,
    value: f64,
}

struct Perlin {
    octaves: Vec<Octave>,
    /// The noise of each level as the original numbers them, or NONE.
    levels: Vec<u32>,
}

struct Normal {
    first: u32,
    second: u32,
    factor: f64,
}

struct SplinePoint {
    at: f32,
    slope: f32,
    value: u32,
}

enum Spline {
    Constant(f32),
    Points { coordinate: u32, points: Vec<SplinePoint> },
}

struct Blended {
    low: u32,
    high: u32,
    main: u32,
    xz: f64,
    y: f64,
    xz_factor: f64,
    y_factor: f64,
    smear: f64,
}

enum Op {
    Constant(f64),
    Noise { noise: u32, xz: f64, y: f64 },
    ShiftA(u32),
    ShiftB(u32),
    Shift(u32),
    Shifted { shift: [u32; 3], xz: f64, y: f64, noise: u32 },
    Weird { input: u32, noise: u32, second: bool },
    Range { input: u32, low: f64, high: f64, inside: u32, outside: u32 },
    Gradient { from: f64, to: f64, from_value: f64, to_value: f64 },
    Blended(Box<Blended>),
    End(u32),
    Add(u32, u32),
    Mul(u32, u32),
    Min(u32, u32, f64),
    Max(u32, u32, f64),
    MulBy(u32, f64),
    AddTo(u32, f64),
    Map(u8, u32),
    Clamp(u32, f64, f64),
    Flat(u32),
    Column(u32),
    Spline(u32),
}

struct Node {
    op: Op,
    /// The value depends on the height.
    tall: bool,
    /// Contains a part that is sampled every 4 blocks inside of the chunk.
    flat: bool,
    memo: u32,
    cache: u32,
    depth: u32,
}

#[derive(Clone, Copy, PartialEq)]
struct Pos {
    x: i32,
    y: i32,
    z: i32,
}

/// The chunk in steps of 4 blocks. `size` is negative for values outside of chunks.
#[derive(Clone, Copy)]
pub struct Area {
    pub x: i32,
    pub z: i32,
    pub size: i32,
}

impl Area {
    fn contains(&self, x: i32, z: i32) -> bool {
        let (i, k) = ((x >> 2).wrapping_sub(self.x), (z >> 2).wrapping_sub(self.z));
        i >= 0 && k >= 0 && i <= self.size && k <= self.size
    }
}

#[derive(Clone, Copy)]
struct Memo {
    call: u64,
    pos: Pos,
    value: f64,
}

#[derive(Clone, Copy)]
struct Column {
    x: i32,
    z: i32,
    value: f64,
}

/// A new box: each slot gets a key whose x is in another slot, so no column ever finds an empty slot as its own.
fn empty_columns() -> Box<[Column; 256]> {
    Box::new(std::array::from_fn(|slot| Column { x: (((slot >> 4) ^ 1) << 2) as i32, z: 0, value: 0.0 }))
}

struct State {
    call: u64,
    memos: Vec<Memo>,
    /// The same parts as in `memos`, for calls with many heights.
    shared: Vec<Option<Box<Shared>>>,
    /// 256 columns for each cached part, made when first needed. The last ones are for whole formulas.
    caches: Vec<Option<Box<[Column; 256]>>>,
}

#[derive(Default)]
pub struct Program {
    id: usize,
    improved: Vec<Improved>,
    perlins: Vec<Perlin>,
    normals: Vec<Normal>,
    simplexes: Vec<[u8; 256]>,
    splines: Vec<Spline>,
    spline_depths: Vec<u32>,
    nodes: Vec<Node>,
    memos: usize,
    caches: usize,
}

static NEXT: AtomicUsize = AtomicUsize::new(0);
/// Ids of freed programs, in the order they were freed. Each thread drops its states of these ids.
static FREED: Mutex<Vec<usize>> = Mutex::new(Vec::new());
/// The length of `FREED`, read without the lock.
static FREED_COUNT: AtomicUsize = AtomicUsize::new(0);

thread_local! {
    static STATES: RefCell<Vec<Option<Box<State>>>> = const { RefCell::new(Vec::new()) };
    /// How many entries of `FREED` this thread has already dropped.
    static FREED_SEEN: Cell<usize> = const { Cell::new(0) };
}

/// Frees a program. Every thread drops its states of it the next time it evaluates any program.
pub fn free(program: Box<Program>) {
    let mut freed = FREED.lock().unwrap_or_else(|e| e.into_inner());
    freed.push(program.id);
    FREED_COUNT.store(freed.len(), Ordering::Release);
    drop(program);
}

struct Reader<'a> {
    words: &'a [u64],
    at: usize,
}

impl Reader<'_> {
    fn word(&mut self) -> Option<u64> {
        let w = *self.words.get(self.at)?;
        self.at += 1;
        Some(w)
    }

    fn double(&mut self) -> Option<f64> {
        self.word().map(f64::from_bits)
    }

    fn float(&mut self) -> Option<f32> {
        self.word().map(|w| f32::from_bits(w as u32))
    }

    fn index(&mut self, len: usize) -> Option<u32> {
        let w = self.word()?;
        (w < len as u64).then_some(w as u32)
    }

    fn bytes(&mut self) -> Option<[u8; 256]> {
        let mut p = [0; 256];
        for part in p.chunks_exact_mut(8) {
            part.copy_from_slice(&self.word()?.to_le_bytes());
        }
        Some(p)
    }
}

impl Program {
    /// Reads what `TerrainProgram` in Java wrote. None when anything is not as expected.
    pub fn load(words: &[u64]) -> Option<Program> {
        let mut r = Reader { words, at: 0 };
        let mut p = Program::default();
        while r.at < words.len() {
            p.record(&mut r)?;
        }
        p.place_memos();
        p.id = NEXT.fetch_add(1, Ordering::Relaxed);
        Some(p)
    }

    /// Every record only refers to earlier ones, so there are no circles.
    fn record(&mut self, r: &mut Reader) -> Option<()> {
        let head = r.word()?;
        let (tall, flat) = (head & 256 != 0, head & 512 != 0);
        let (n, normals, perlins) = (self.nodes.len(), self.normals.len(), self.perlins.len());
        let op = match head & 255 {
            0 => {
                let (xo, yo, zo) = (r.double()?, r.double()?, r.double()?);
                self.improved.push(Improved { xo, yo, zo, p: r.bytes()? });
                return Some(());
            }
            1 => {
                let (mut input, mut value) = (r.double()?, r.double()?);
                let mut perlin = Perlin { octaves: vec![], levels: vec![] };
                for _ in 0..r.word()? {
                    let (noise, amplitude) = (r.word()?, r.double()?);
                    if noise == u64::MAX {
                        perlin.levels.push(NONE);
                    } else if noise < self.improved.len() as u64 {
                        perlin.levels.push(noise as u32);
                        perlin.octaves.push(Octave { noise: noise as u32, input, amplitude, value });
                    } else {
                        return None;
                    }
                    input *= 2.0;
                    value /= 2.0;
                }
                self.perlins.push(perlin);
                return Some(());
            }
            2 => {
                let (first, second) = (r.index(perlins)?, r.index(perlins)?);
                self.normals.push(Normal { first, second, factor: r.double()? });
                return Some(());
            }
            3 => {
                self.simplexes.push(r.bytes()?);
                return Some(());
            }
            4 => {
                self.splines.push(Spline::Constant(r.float()?));
                self.spline_depths.push(0);
                return Some(());
            }
            5 => {
                let coordinate = r.index(n)?;
                let mut points = vec![];
                let mut depth = self.nodes[coordinate as usize].depth;
                for _ in 0..r.word()? {
                    let (at, slope, value) = (r.float()?, r.float()?, r.index(self.splines.len())?);
                    depth = depth.max(self.spline_depths[value as usize]);
                    points.push(SplinePoint { at, slope, value });
                }
                if points.is_empty() {
                    return None;
                }
                self.splines.push(Spline::Points { coordinate, points });
                self.spline_depths.push(depth + 1);
                return Some(());
            }
            16 => Op::Constant(r.double()?),
            17 => Op::Noise { noise: r.index(normals)?, xz: r.double()?, y: r.double()? },
            18 => Op::ShiftA(r.index(normals)?),
            19 => Op::ShiftB(r.index(normals)?),
            20 => Op::Shift(r.index(normals)?),
            21 => Op::Shifted {
                shift: [r.index(n)?, r.index(n)?, r.index(n)?],
                xz: r.double()?,
                y: r.double()?,
                noise: r.index(normals)?,
            },
            22 => Op::Weird { input: r.index(n)?, noise: r.index(normals)?, second: r.index(2)? == 1 },
            23 => Op::Range { input: r.index(n)?, low: r.double()?, high: r.double()?, inside: r.index(n)?, outside: r.index(n)? },
            24 => Op::Gradient { from: r.double()?, to: r.double()?, from_value: r.double()?, to_value: r.double()? },
            25 => {
                let b = Blended {
                    low: r.index(perlins)?,
                    high: r.index(perlins)?,
                    main: r.index(perlins)?,
                    xz: r.double()?,
                    y: r.double()?,
                    xz_factor: r.double()?,
                    y_factor: r.double()?,
                    smear: r.double()?,
                };
                let levels = |i: u32| self.perlins[i as usize].levels.len();
                if levels(b.low) < 16 || levels(b.high) < 16 || levels(b.main) < 8 {
                    return None;
                }
                Op::Blended(Box::new(b))
            }
            26 => Op::End(r.index(self.simplexes.len())?),
            27 => Op::Add(r.index(n)?, r.index(n)?),
            28 => Op::Mul(r.index(n)?, r.index(n)?),
            29 => Op::Min(r.index(n)?, r.index(n)?, r.double()?),
            30 => Op::Max(r.index(n)?, r.index(n)?, r.double()?),
            31 => Op::MulBy(r.index(n)?, r.double()?),
            32 => Op::AddTo(r.index(n)?, r.double()?),
            33 => Op::Map(r.index(6)? as u8, r.index(n)?),
            34 => Op::Clamp(r.index(n)?, r.double()?, r.double()?),
            35 => Op::Flat(r.index(n)?),
            36 => Op::Column(r.index(n)?),
            37 => Op::Spline(r.index(self.splines.len())?),
            _ => return None,
        };
        let mut cache = NONE;
        if matches!(op, Op::Flat(_) | Op::Column(_)) {
            cache = self.caches as u32;
            self.caches += 1;
        }
        let mut depth = 0;
        each_child(&op, |c| depth = depth.max(self.nodes[c as usize].depth));
        if let Op::Spline(s) = op {
            depth = self.spline_depths[s as usize];
        }
        if depth >= MAX_DEPTH {
            return None;
        }
        self.nodes.push(Node { op, tall, flat, memo: NONE, cache, depth: depth + 1 });
        Some(())
    }

    /// A part that is used twice, or that stays the same along a column, is remembered during a call.
    fn place_memos(&mut self) {
        let mut uses = vec![0u32; self.nodes.len()];
        let mut same = vec![false; self.nodes.len()];
        for node in &self.nodes {
            each_child(&node.op, |c| {
                uses[c as usize] += 1;
                same[c as usize] |= node.tall && !self.nodes[c as usize].tall;
            });
        }
        for spline in &self.splines {
            if let Spline::Points { coordinate, .. } = spline {
                // Neighbouring points of a spline ask for the same coordinates.
                uses[*coordinate as usize] += 2;
            }
        }
        for (i, node) in self.nodes.iter_mut().enumerate() {
            let cheap = matches!(node.op, Op::Constant(_) | Op::Gradient { .. } | Op::Flat(_) | Op::Column(_));
            if !cheap && (uses[i] > 1 || same[i]) {
                node.memo = self.memos as u32;
                self.memos += 1;
            }
        }
    }

    fn with_state(&self, f: impl FnOnce(&mut State)) {
        STATES.with_borrow_mut(|states| {
            let seen = FREED_SEEN.get();
            if FREED_COUNT.load(Ordering::Acquire) != seen {
                let freed = FREED.lock().unwrap_or_else(|e| e.into_inner());
                for &id in &freed[seen..] {
                    if let Some(state) = states.get_mut(id) {
                        *state = None;
                    }
                }
                FREED_SEEN.set(freed.len());
            }
            if states.len() <= self.id {
                states.resize_with(self.id + 1, || None);
            }
            let state = states[self.id].get_or_insert_with(|| {
                let empty = Memo { call: 0, pos: Pos { x: 0, y: 0, z: 0 }, value: 0.0 };
                let caches = (0..self.caches + self.nodes.len()).map(|_| None).collect();
                let shared = (0..self.memos).map(|_| None).collect();
                Box::new(State { call: 0, memos: vec![empty; self.memos], shared, caches })
            });
            state.call += 1;
            f(state)
        })
    }

    pub fn at(&self, node: u32, [x, y, z]: [i32; 3], area: Area) -> f64 {
        let mut value = 0.0;
        let cache = self.caches as u32 + node;
        // Biomes ask for every height although most of these formulas are equal at all of them.
        self.with_state(|s| value = self.column_value(s, cache, node, Pos { x, y, z }, area));
        value
    }

    /// Fills `out` with the values at `first` and at each block that is `step` higher than the one before.
    pub fn column(&self, node: u32, [x, mut y, z]: [i32; 3], step: i32, area: Area, out: &mut [f64]) {
        self.with_state(|s| {
            for part in out.chunks_mut(LANES) {
                let h = Heights { x, z, first: y, step, count: part.len() };
                let mut values = [0.0; LANES];
                self.lanes(s, node, &h, area, h.all(), &mut values);
                part.copy_from_slice(&values[..part.len()]);
                y = y.wrapping_add(step.wrapping_mul(LANES as i32));
                // The next part has other heights.
                s.call += 1;
            }
        })
    }

    /// The highest of the blocks `top`, `top - step`, ... down to `bottom` whose value is above `limit`.
    pub fn highest(&self, node: u32, [x, z]: [i32; 2], [top, bottom, step]: [i32; 3], area: Area, limit: f64) -> Option<i32> {
        let mut found = None;
        self.with_state(|s| {
            let mut y = top;
            while y >= bottom && found.is_none() {
                let count = (((y - bottom) / step + 1) as usize).min(16);
                let h = Heights { x, z, first: y, step: -step, count };
                let mut values = [0.0; LANES];
                self.lanes(s, node, &h, area, h.all(), &mut values);
                found = values[..count].iter().position(|v| *v > limit).map(|i| y - step * i as i32);
                y -= step * count as i32;
                s.call += 1;
            }
        });
        found
    }

    pub fn points(&self, node: u32, points: &[[i32; 3]], area: Area, out: &mut [f64]) {
        self.with_state(|s| {
            for (v, &[x, y, z]) in out.iter_mut().zip(points) {
                *v = self.eval(s, node, Pos { x, y, z }, area);
            }
        })
    }

    fn eval(&self, s: &mut State, n: u32, p: Pos, area: Area) -> f64 {
        let node = &self.nodes[n as usize];
        if node.memo == NONE {
            return self.calculate(s, node, p, area);
        }
        let key = if node.tall { p } else { Pos { y: 0, ..p } };
        let memo = &s.memos[node.memo as usize];
        if memo.call == s.call && memo.pos == key {
            return memo.value;
        }
        let value = self.calculate(s, node, p, area);
        s.memos[node.memo as usize] = Memo { call: s.call, pos: key, value };
        value
    }

    /// The value of `n` in a column, kept over calls. Only for parts that are equal at all heights, or for height 0,
    /// and only where the value does not depend on the chunk that asks.
    fn cached(&self, s: &mut State, cache: u32, n: u32, p: Pos, area: Area) -> f64 {
        let slot = ((((p.x >> 2) & 15) << 4) | ((p.z >> 2) & 15)) as usize;
        if let Some(columns) = &s.caches[cache as usize] {
            let c = &columns[slot];
            if c.x == p.x && c.z == p.z {
                return c.value;
            }
        }
        let value = self.eval(s, n, p, area);
        let columns = s.caches[cache as usize].get_or_insert_with(empty_columns);
        columns[slot] = Column { x: p.x, z: p.z, value };
        value
    }

    fn column_value(&self, s: &mut State, cache: u32, n: u32, p: Pos, area: Area) -> f64 {
        let inner = &self.nodes[n as usize];
        if !inner.tall && (!inner.flat || (p.x | p.z) & 3 == 0) {
            self.cached(s, cache, n, p, area)
        } else {
            self.eval(s, n, p, area)
        }
    }

    fn calculate(&self, s: &mut State, node: &Node, p: Pos, area: Area) -> f64 {
        let (x, y, z) = (p.x as f64, p.y as f64, p.z as f64);
        match node.op {
            Op::Constant(v) => v,
            Op::Noise { noise, xz, y: ys } => self.normal(noise, x * xz, y * ys, z * xz),
            Op::ShiftA(n) => self.normal(n, x * 0.25, 0.0, z * 0.25) * 4.0,
            Op::ShiftB(n) => self.normal(n, z * 0.25, x * 0.25, 0.0) * 4.0,
            Op::Shift(n) => self.normal(n, x * 0.25, y * 0.25, z * 0.25) * 4.0,
            Op::Shifted { shift, xz, y: ys, noise } => {
                let a = x * xz + self.eval(s, shift[0], p, area);
                let b = y * ys + self.eval(s, shift[1], p, area);
                let c = z * xz + self.eval(s, shift[2], p, area);
                self.normal(noise, a, b, c)
            }
            Op::Weird { input, noise, second } => {
                let v = self.eval(s, input, p, area);
                let rarity = if second { rarity_2d(v) } else { rarity_3d(v) };
                rarity * self.normal(noise, x / rarity, y / rarity, z / rarity).abs()
            }
            Op::Range { input, low, high, inside, outside } => {
                let v = self.eval(s, input, p, area);
                self.eval(s, if v >= low && v < high { inside } else { outside }, p, area)
            }
            Op::Gradient { from, to, from_value, to_value } => clamped_lerp(from_value, to_value, (y - from) / (to - from)),
            Op::Blended(ref b) => self.blended(b, x, y, z),
            Op::End(n) => (end_height(&self.simplexes[n as usize], p.x / 8, p.z / 8) as f64 - 8.0) / 128.0,
            Op::Add(a, b) => self.eval(s, a, p, area) + self.eval(s, b, p, area),
            Op::Mul(a, b) => {
                let v = self.eval(s, a, p, area);
                if v == 0.0 {
                    0.0
                } else {
                    v * self.eval(s, b, p, area)
                }
            }
            Op::Min(a, b, lowest) => {
                let v = self.eval(s, a, p, area);
                if v < lowest {
                    v
                } else {
                    min(v, self.eval(s, b, p, area))
                }
            }
            Op::Max(a, b, highest) => {
                let v = self.eval(s, a, p, area);
                if v > highest {
                    v
                } else {
                    max(v, self.eval(s, b, p, area))
                }
            }
            Op::MulBy(a, v) => self.eval(s, a, p, area) * v,
            Op::AddTo(a, v) => self.eval(s, a, p, area) + v,
            Op::Map(kind, a) => map(kind, self.eval(s, a, p, area)),
            Op::Clamp(a, low, high) => clamp(self.eval(s, a, p, area), low, high),
            Op::Flat(a) => {
                if area.contains(p.x, p.z) {
                    self.cached(s, node.cache, a, Pos { x: p.x & !3, y: 0, z: p.z & !3 }, area)
                } else {
                    self.column_value(s, node.cache, a, p, area)
                }
            }
            Op::Column(a) => self.column_value(s, node.cache, a, p, area),
            Op::Spline(n) => self.spline(s, n, p, area) as f64,
        }
    }

    fn normal(&self, n: u32, x: f64, y: f64, z: f64) -> f64 {
        let n = &self.normals[n as usize];
        (self.perlin(n.first, x, y, z) + self.perlin(n.second, x * SECOND, y * SECOND, z * SECOND)) * n.factor
    }

    #[inline]
    fn perlin(&self, n: u32, x: f64, y: f64, z: f64) -> f64 {
        let mut sum = 0.0;
        for o in &self.perlins[n as usize].octaves {
            let v = self.improved[o.noise as usize].plain(wrap(x * o.input), wrap(y * o.input), wrap(z * o.input));
            sum += o.amplitude * v * o.value;
        }
        sum
    }

    fn octave(&self, perlin: u32, i: usize) -> Option<&Improved> {
        let levels = &self.perlins[perlin as usize].levels;
        self.improved.get(levels[levels.len() - 1 - i] as usize)
    }

    fn blended(&self, b: &Blended, x: f64, y: f64, z: f64) -> f64 {
        let (x, y, z) = (x * b.xz, y * b.y, z * b.xz);
        let (mx, my, mz) = (x / b.xz_factor, y / b.y_factor, z / b.xz_factor);
        let step = b.y * b.smear;
        let main_step = step / b.y_factor;
        let (mut low, mut high, mut main) = (0.0, 0.0, 0.0);
        let mut f = 1.0;
        for i in 0..8 {
            if let Some(noise) = self.octave(b.main, i) {
                main += noise.smeared(wrap(mx * f), wrap(my * f), wrap(mz * f), main_step * f, my * f) / f;
            }
            f /= 2.0;
        }
        let t = (main / 10.0 + 1.0) / 2.0;
        let (no_low, no_high) = (t >= 1.0, t <= 0.0);
        f = 1.0;
        for i in 0..16 {
            let (wx, wy, wz) = (wrap(x * f), wrap(y * f), wrap(z * f));
            if !no_low {
                if let Some(noise) = self.octave(b.low, i) {
                    low += noise.smeared(wx, wy, wz, step * f, y * f) / f;
                }
            }
            if !no_high {
                if let Some(noise) = self.octave(b.high, i) {
                    high += noise.smeared(wx, wy, wz, step * f, y * f) / f;
                }
            }
            f /= 2.0;
        }
        clamped_lerp(low / 512.0, high / 512.0, t) / 128.0
    }

    fn spline(&self, s: &mut State, n: u32, p: Pos, area: Area) -> f32 {
        let (coordinate, points) = match &self.splines[n as usize] {
            Spline::Constant(v) => return *v,
            Spline::Points { coordinate, points } => (*coordinate, points),
        };
        let v = self.eval(s, coordinate, p, area) as f32;
        // Searches as the original does, so that NaN ends at the same point.
        let (mut start, mut left) = (0, points.len());
        while left > 0 {
            let half = left / 2;
            if v < points[start + half].at {
                left = half;
            } else {
                start += half + 1;
                left -= half + 1;
            }
        }
        if start == 0 || start == points.len() {
            let end = &points[start.saturating_sub(1)];
            let value = self.spline(s, end.value, p, area);
            return if end.slope == 0.0 { value } else { value + end.slope * (v - end.at) };
        }
        let (a, b) = (&points[start - 1], &points[start]);
        let t = (v - a.at) / (b.at - a.at);
        let va = self.spline(s, a.value, p, area);
        let vb = self.spline(s, b.value, p, area);
        let da = a.slope * (b.at - a.at) - (vb - va);
        let db = -b.slope * (b.at - a.at) + (vb - va);
        (va + t * (vb - va)) + t * (1.0 - t) * (da + t * (db - da))
    }
}

fn each_child(op: &Op, mut f: impl FnMut(u32)) {
    match *op {
        Op::Shifted { shift, .. } => shift.into_iter().for_each(f),
        Op::Range { input, inside, outside, .. } => [input, inside, outside].into_iter().for_each(f),
        Op::Add(a, b) | Op::Mul(a, b) | Op::Min(a, b, _) | Op::Max(a, b, _) => [a, b].into_iter().for_each(f),
        Op::Weird { input: a, .. } | Op::MulBy(a, _) | Op::AddTo(a, _) | Op::Map(_, a) => f(a),
        Op::Clamp(a, ..) | Op::Flat(a) | Op::Column(a) => f(a),
        Op::Constant(_) | Op::Noise { .. } | Op::ShiftA(_) | Op::ShiftB(_) | Op::Shift(_) => {}
        Op::Gradient { .. } | Op::Blended(_) | Op::End(_) | Op::Spline(_) => {}
    }
}

fn map(kind: u8, v: f64) -> f64 {
    match kind {
        0 => v.abs(),
        1 => v * v,
        2 => v * v * v,
        3 if v > 0.0 => v,
        3 => v * 0.5,
        4 if v > 0.0 => v,
        4 => v * 0.25,
        _ => {
            let c = clamp(v, -1.0, 1.0);
            c / 2.0 - c * c * c / 24.0
        }
    }
}

fn rarity_2d(v: f64) -> f64 {
    if v < -0.75 {
        0.5
    } else if v < -0.5 {
        0.75
    } else if v < 0.5 {
        1.0
    } else if v < 0.75 {
        2.0
    } else {
        3.0
    }
}

fn rarity_3d(v: f64) -> f64 {
    if v < -0.5 {
        0.75
    } else if v < 0.0 {
        1.0
    } else if v < 0.5 {
        1.5
    } else {
        2.0
    }
}

fn end_height(p: &[u8; 256], x: i32, z: i32) -> f32 {
    let (i, j, k, l) = (x / 2, z / 2, x % 2, z % 2);
    // The overflow far away is part of the original.
    let far = x.wrapping_mul(x).wrapping_add(z.wrapping_mul(z)) as f32;
    let mut height = island(100.0 - (far as f64).sqrt() as f32 * 8.0);
    for dx in -12..=12 {
        for dz in -12..=12 {
            let (a, b) = ((i + dx) as i64, (j + dz) as i64);
            if a * a + b * b > 4096 && simplex(p, a as f64, b as f64) < -0.9f32 as f64 {
                let size = ((a as f32).abs() * 3439.0 + (b as f32).abs() * 147.0) % 13.0 + 9.0;
                let (fx, fz) = ((k - dx * 2) as f32, (l - dz * 2) as f32);
                let h = island(100.0 - ((fx * fx + fz * fz) as f64).sqrt() as f32 * size);
                height = join(height, h);
            }
        }
    }
    height
}

fn island(v: f32) -> f32 {
    if v < -100.0 {
        -100.0
    } else if v > 80.0 {
        80.0
    } else {
        v
    }
}

/// Math.max, where the overflow above makes NaN that has to stay.
fn join(a: f32, b: f32) -> f32 {
    if a.is_nan() || a >= b {
        a
    } else {
        b
    }
}

fn simplex(p: &[u8; 256], x: f64, y: f64) -> f64 {
    let root = 3.0f64.sqrt();
    let (f2, g2) = (0.5 * (root - 1.0), (3.0 - root) / 6.0);
    let at = |i: i32| p[(i & 255) as usize] as i32;
    let d = (x + y) * f2;
    let (i, j) = (floor(x + d), floor(y + d));
    let back = i.wrapping_add(j) as f64 * g2;
    let (x0, y0) = (x - (i as f64 - back), y - (j as f64 - back));
    let (k, l) = if x0 > y0 { (1, 0) } else { (0, 1) };
    let (x1, y1) = (x0 - k as f64 + g2, y0 - l as f64 + g2);
    let (x2, y2) = (x0 - 1.0 + 2.0 * g2, y0 - 1.0 + 2.0 * g2);
    let (i, j) = (i & 255, j & 255);
    let corner = |gradient: i32, x: f64, y: f64| {
        let mut d = 0.5 - x * x - y * y;
        if d < 0.0 {
            return 0.0;
        }
        d *= d;
        let g = &GRADIENT[(gradient % 12) as usize];
        d * d * (g[0] * x + g[1] * y + g[2] * 0.0)
    };
    let a = corner(at(i + at(j)), x0, y0);
    let b = corner(at(i + k + at(j + l)), x1, y1);
    let c = corner(at(i + 1 + at(j + 1)), x2, y2);
    70.0 * (a + b + c)
}

#[cfg(test)]
mod tests {
    use super::*;

    const OUTSIDE: Area = Area { x: 0, z: 0, size: -1 };

    fn d(v: f64) -> u64 {
        v.to_bits()
    }

    /// One noise with the numbers 0 to 255 in order.
    fn noise() -> Vec<u64> {
        let mut w = vec![0, d(0.3), d(0.7), d(0.1)];
        w.extend((0..32u64).map(|i| u64::from_le_bytes(std::array::from_fn(|b| (i * 8) as u8 + b as u8))));
        w.extend([1, d(0.0625), d(1.0), 1, 0, d(1.0)]);
        w.extend([2, 0, 0, d(1.5)]);
        w
    }

    #[test]
    fn calculates_like_java() {
        assert!(min(0.0, -0.0).is_sign_negative() && min(-0.0, 0.0).is_sign_negative());
        assert!(max(0.0, -0.0).is_sign_positive() && max(-0.0, 0.0).is_sign_positive());
        assert!(min(1.0, f64::NAN).is_nan() && max(f64::NAN, 1.0).is_nan());
        assert_eq!((floor(-0.5), floor(-1.0), floor(1.9)), (-1, -1, 1));
        assert_eq!(wrap(3.3554432E7), 0.0);
    }

    #[test]
    fn freed_programs_leave_no_state_in_other_threads() {
        use std::sync::mpsc::channel;
        // Some(address): evaluate that program. None: evaluate another one. Each time, answer if the first has a state.
        let (ask, asks) = channel::<Option<usize>>();
        let (reply, answers) = channel();
        let thread = std::thread::spawn(move || {
            let other = Program::load(&[16, d(1.0)]).unwrap();
            let mut id = 0;
            for address in asks {
                match address {
                    Some(address) => {
                        // SAFETY: the main thread frees the program only after this answer.
                        let p = unsafe { &*(address as *const Program) };
                        p.at(0, [1, 2, 3], OUTSIDE);
                        id = p.id;
                    }
                    None => {
                        other.at(0, [1, 2, 3], OUTSIDE);
                    }
                }
                reply.send(STATES.with_borrow(|s| s[id].is_some())).unwrap();
            }
        });
        let mut w = noise();
        w.extend([17, 0, d(1.0), d(0.0)]);
        let program = Box::new(Program::load(&w).unwrap());
        ask.send(Some(&*program as *const Program as usize)).unwrap();
        assert!(answers.recv().unwrap(), "the thread made a state");
        free(program);
        ask.send(None).unwrap();
        assert!(!answers.recv().unwrap(), "the state of the freed program is gone");
        drop(ask);
        thread.join().unwrap();
    }

    #[test]
    fn refuses_broken_programs() {
        assert!(Program::load(&[16]).is_none());
        assert!(Program::load(&[27, 0, 0]).is_none());
        assert!(Program::load(&[99]).is_none());
        assert!(Program::load(&[17 | 256, 0, d(1.0), d(1.0)]).is_none());
    }

    #[test]
    fn refuses_endless_depth() {
        let mut w = vec![16, d(1.0)];
        for i in 0..500 {
            w.extend([32, i, d(1.0)]);
        }
        assert!(Program::load(&w).is_none());
    }

    #[test]
    fn deep_columns_fit_on_a_small_stack() {
        let mut w = noise();
        w.extend([17 | 256, 0, d(1.0), d(1.0)]);
        for i in 0..MAX_DEPTH as u64 - 1 {
            w.extend([32 | 256, i, d(0.125)]);
        }
        let p = Program::load(&w).unwrap();
        let run = move || {
            let (node, mut out) = (MAX_DEPTH - 1, [0.0; 64]);
            p.column(node, [5, -64, -7], 1, OUTSIDE, &mut out);
            assert!(out.iter().enumerate().all(|(i, v)| *v == p.at(node, [5, i as i32 - 64, -7], OUTSIDE)));
            assert_eq!(p.highest(node, [5, -7], [0, -64, 8], OUTSIDE, 0.0), Some(0));
        };
        std::thread::Builder::new().stack_size(640 << 10).spawn(run).unwrap().join().unwrap();
    }

    #[test]
    fn flat_parts_use_the_corner_inside_of_the_chunk_only() {
        let mut w = noise();
        w.extend([17, 0, d(1.0), d(0.0)]);
        w.extend([35 | 512, 0]);
        let p = Program::load(&w).unwrap();
        let chunk = Area { x: 0, z: 0, size: 4 };
        assert_eq!(p.at(1, [6, 70, 9], chunk), p.at(0, [4, 0, 8], OUTSIDE));
        assert_eq!(p.at(1, [6, 70, 9], OUTSIDE), p.at(0, [6, 70, 9], OUTSIDE));
        assert_ne!(p.at(1, [6, 70, 9], chunk), p.at(1, [6, 70, 9], OUTSIDE));
        assert_eq!(p.at(1, [21, 70, 9], chunk), p.at(0, [21, 70, 9], OUTSIDE));
    }

    /// Op 31 is MulOrAdd: a plain product, so 0 times NaN is NaN and +0 times -2 is -0. Op 28 is Ap2, which skips its
    /// second part after a 0. TerrainProgram uses op 31 where NoiseChunk turns a mul with a constant into a MulOrAdd.
    #[test]
    fn mul_by_a_constant_is_a_plain_product() {
        let mut w = vec![24 | 256, d(0.0), d(0.0), d(0.0), d(1.0)];
        w.extend([31 | 256, 0, d(0.0)]);
        w.extend([16, d(0.0)]);
        w.extend([28 | 256, 2, 0]);
        w.extend([24 | 256, d(-10.0), d(10.0), d(-1.0), d(1.0)]);
        w.extend([31 | 256, 4, d(-2.0)]);
        w.extend([28 | 256, 4, 2]);
        w.extend([32 | 256, 1, d(0.1)]);
        let p = Program::load(&w).unwrap();
        assert!(p.at(0, [5, 0, 7], OUTSIDE).is_nan());
        assert!(p.at(1, [5, 0, 7], OUTSIDE).is_nan());
        assert!(p.at(7, [5, 0, 7], OUTSIDE).is_nan());
        assert_eq!(d(p.at(3, [5, 0, 7], OUTSIDE)), d(0.0));
        assert_eq!(d(p.at(5, [5, 0, 7], OUTSIDE)), d(-0.0));
        let mut out = [0.0; 3];
        p.column(5, [5, -8, 7], 8, OUTSIDE, &mut out);
        assert_eq!(out.map(d), [-8, 0, 8].map(|y| d(p.at(5, [5, y, 7], OUTSIDE))));
        assert_eq!(d(out[1]), d(-0.0));
        p.column(7, [5, -8, 7], 8, OUTSIDE, &mut out);
        assert!(out[1].is_nan());
    }

    #[test]
    fn columns_and_points_equal_single_values() {
        let mut w = noise();
        w.extend([17 | 256, 0, d(1.0), d(1.0)]);
        w.extend([18, 0]);
        w.extend([27 | 256, 0, 1]);
        w.extend([28 | 256, 2, 2]);
        let p = Program::load(&w).unwrap();
        let mut out = [0.0; 20];
        p.column(3, [5, -64, -7], 8, OUTSIDE, &mut out);
        for (i, v) in out.iter().enumerate() {
            assert_eq!(*v, p.at(3, [5, -64 + 8 * i as i32, -7], OUTSIDE));
        }
        assert_eq!(p.highest(3, [5, -7], [88, -64, 8], OUTSIDE, 0.1), (0..20).rev().find(|i| out[*i] > 0.1).map(|i| -64 + 8 * i as i32));
        let points = [[1, 2, 3], [1, 5, 3], [-9, 5, 3]];
        p.points(3, &points, OUTSIDE, &mut out[..3]);
        for (v, q) in out.iter().zip(points) {
            assert_eq!(*v, p.at(3, q, OUTSIDE));
        }
    }

    /// A new column cache box holds keys that belong to no column of their slot: block column (i32::MIN, i32::MIN)
    /// lands in slot 0 and must be calculated, not taken from the empty slot (N9).
    #[test]
    fn empty_cache_slots_are_never_hits() {
        let mut w = noise();
        w.extend([17, 0, d(1.0), d(0.0)]);
        w.extend([35 | 512, 0]);
        let m = i32::MIN;
        let fresh = |node, q| Program::load(&w).unwrap().at(node, q, OUTSIDE);
        assert_ne!(fresh(0, [m, 70, m]), 0.0);
        let primed = Program::load(&w).unwrap();
        primed.at(0, [4, 70, 0], OUTSIDE);
        primed.at(1, [4, 70, 0], OUTSIDE);
        let columns = [[m, 70, m], [m + 3, 9, m + 2], [m, 70, 4], [4, 70, m], [0, 70, 0], [4, 70, 0], [-5, 70, 17], [64, 70, -64]];
        for node in [0, 1] {
            for q in columns {
                let want = d(fresh(node, q));
                assert_eq!(d(primed.at(node, q, OUTSIDE)), want, "{node} {q:?}");
                assert_eq!(d(primed.at(node, q, OUTSIDE)), want, "{node} {q:?} again");
            }
        }
        let mut out = [0.0; 2];
        let points = Program::load(&w).unwrap();
        points.points(1, &[[4, 70, 0], [m, 70, m]], OUTSIDE, &mut out);
        assert_eq!(d(out[1]), d(fresh(0, [m, 70, m])));
    }
}

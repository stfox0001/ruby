//! Time of NativeLib.look for slab batches, through the exported JNI function itself.
//! `cargo run --release --example look_bench [threads]`
use std::sync::atomic::{AtomicU16, AtomicU32, AtomicU64};
use std::time::Instant;

#[repr(C)]
struct Section {
    version: AtomicU64,
    generation: AtomicU32,
    wide: AtomicU32,
    states: [AtomicU16; 4096],
}

#[repr(C)]
struct State {
    raw: u8,
    adjacent: u8,
    collision: u8,
    flags: u8,
    boxes: u32,
    floor: f64,
    shape: *const [f64; 6],
    unused: [u64; 2],
}

const SECTIONS: usize = 24;
const MIN_Y: i32 = -64;

fn main() {
    let threads: usize = std::env::args().nth(1).and_then(|a| a.parse().ok()).unwrap_or(1);
    let states: Vec<State> = (0..200)
        .map(|i| State { raw: (i % 3) as u8, adjacent: 254, collision: 0, flags: 0, boxes: 0, floor: 0.0, shape: std::ptr::null(), unused: [0; 2] })
        .collect();
    let sections: Vec<Box<Section>> = (0..4 * SECTIONS)
        .map(|n| {
            Box::new(Section {
                version: AtomicU64::new(1),
                generation: AtomicU32::new(1),
                wide: AtomicU32::new(0),
                states: std::array::from_fn(|i| AtomicU16::new(((i * 31 + n * 7) % 200) as u16)),
            })
        })
        .collect();
    let lists: Vec<Vec<*const Section>> = (0..4).map(|c| (0..SECTIONS).map(|s| &*sections[c * SECTIONS + s] as *const Section).collect()).collect();
    let columns: Vec<u64> = lists.iter().map(|l| l.as_ptr() as u64).collect();
    let columns = columns.as_ptr() as u64;
    let states_at = states.as_ptr() as u64;
    let report = |name: &str, size: [u8; 3]| {
        let started = Instant::now();
        let per_thread = 200_000 / threads;
        std::thread::scope(|scope| {
            for t in 0..threads {
                scope.spawn(move || run(t, per_thread, size, columns, states_at));
            }
        });
        let ns = started.elapsed().as_nanos() as f64;
        let batches = (per_thread * threads) as f64;
        println!(
            "{name:<8} {}x{}x{} slabs, {threads} thread(s): {:.0} ns per batch of 32, {:.0} ns per slab, {:.1} M slabs/s",
            size[0],
            size[1],
            size[2],
            ns / batches * threads as f64,
            ns / batches / 32.0 * threads as f64,
            batches * 32.0 / ns * 1000.0
        );
    };
    report("zombie", [3, 5, 3]);
    report("moving", [4, 5, 4]);
    report("largest", [8, 8, 8]);
}

/// `count` batches of 32 slabs spread over the 2 x 2 chunks, as a window of a horde would make them.
fn run(seed: usize, count: usize, size: [u8; 3], columns: u64, states: u64) {
    let cells = size.iter().map(|s| *s as usize).product::<usize>();
    let mut outs = vec![0u16; 32 * cells];
    let mut reads = vec![0u64; 32 * 33];
    let mut memory = vec![0u64; 4 + 32 * 11];
    let items = memory.as_ptr() as u64 + 32;
    let mut sum = 0u64;
    for b in 0..count {
        for i in 0..32 {
            let at = 4 + i * 11;
            let n = (b * 32 + i + seed * 7919) as i32;
            let (x, y, z) = (n * 7 % (32 - size[0] as i32), 60 + n % 20, n * 13 % (32 - size[2] as i32));
            memory[at] = 1;
            memory[at + 1] = 88;
            memory[at + 2] = (x as u32 as u64) | (y as u32 as u64) << 32;
            memory[at + 3] = (z as u32 as u64) | (size[0] as u64) << 32 | (size[1] as u64) << 40 | (size[2] as u64) << 48;
            memory[at + 4] = 0;
            memory[at + 5] = 2 | 2 << 32;
            memory[at + 6] = (MIN_Y as u32 as u64) | (SECTIONS as u64) << 32;
            memory[at + 7] = columns;
            memory[at + 8] = outs[i * cells..].as_mut_ptr() as u64;
            memory[at + 9] = reads[i * 33..].as_mut_ptr() as u64;
            memory[at + 10] = 1;
        }
        memory[0] = 0x4C4F_4F4B | 1 << 32;
        memory[1] = 32;
        memory[2] = items;
        memory[3] = 0;
        let null = std::ptr::null_mut();
        // SAFETY: the batch, the outputs, the columns and the states are alive for the call.
        let r = unsafe { rustcore::Java_rustcore_NativeLib_look(null, null, memory.as_ptr() as i64, states as i64, 200) };
        assert_eq!(r, 0);
        assert_eq!(memory[4] >> 32, 0, "status OK");
        sum += outs[b % outs.len()] as u64;
    }
    std::hint::black_box(sum);
}

//! cargo run --release --features dump --example terrain -- <recorded formulas>...
//! Fills the corners of chunks as the server does, once one by one and once in columns, and compares every value.
use rustcore::density::{Area, Program};
use std::time::Instant;

const CHUNKS: i32 = 60;
const HEIGHTS: usize = 49;

fn main() {
    for file in std::env::args().skip(1) {
        let bytes = std::fs::read(&file).expect("readable recording");
        let words: Vec<u64> = bytes.chunks_exact(8).map(|b| u64::from_le_bytes(b.try_into().unwrap())).collect();
        let (nodes, program) = words[1..].split_at(words[0] as usize);
        let program = Program::load(program).expect("a whole program");
        let mut results = [vec![], vec![]];
        let mut times = [0.0; 2];
        for (way, (values, time)) in results.iter_mut().zip(&mut times).enumerate() {
            let start = Instant::now();
            for c in 0..CHUNKS {
                let (cx, cz) = (c * 97 - 2000, c * 53 + 100);
                let area = Area { x: cx * 4, z: cz * 4, size: 4 };
                for corner in 0..25 {
                    let (x, z) = (cx * 16 + corner / 5 * 4, cz * 16 + corner % 5 * 4);
                    for &node in nodes {
                        let mut out = [0.0; HEIGHTS];
                        if way == 0 {
                            let points: [[i32; 3]; HEIGHTS] = std::array::from_fn(|i| [x, i as i32 * 8 - 64, z]);
                            program.points(node as u32, &points, area, &mut out);
                        } else {
                            program.column(node as u32, [x, -64, z], 8, area, &mut out);
                        }
                        values.extend_from_slice(&out);
                    }
                }
            }
            *time = start.elapsed().as_secs_f64() * 1000.0 / CHUNKS as f64;
        }
        let wrong = results[0].iter().zip(&results[1]).filter(|(a, b)| a.to_bits() != b.to_bits()).count();
        let name = file.rsplit(['/', '\\']).next().unwrap_or(&file);
        println!("{name:28} {:3} fills, {wrong} of {} differ, per chunk: single {:.3} ms, columns {:.3} ms", nodes.len(), results[0].len(), times[0], times[1]);
    }
}

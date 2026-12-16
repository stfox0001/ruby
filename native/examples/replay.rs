//! cargo run --release --features dump --example replay -- <file> [rounds]
use rustcore::{dump, path::Scratch};
use std::time::Instant;

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let all = dump::load(&args[1]).expect("readable recording");
    let rounds: usize = args.get(2).map_or(20, |r| r.parse().expect("a number"));
    let (mut out, mut reads) = dump::buffers();
    let mut s = Scratch::new();
    let wrong = all.iter().filter(|r| r.play(&mut s, &mut out, &mut reads) != Ok(true)).count();
    let start = Instant::now();
    for r in (0..rounds).flat_map(|_| &all) {
        let _ = std::hint::black_box(r.play(&mut s, &mut out, &mut reads));
    }
    let each = start.elapsed().as_secs_f64() * 1e6 / (rounds * all.len()) as f64;
    println!("{} searches, {wrong} wrong, {each:.1} us each", all.len());
}

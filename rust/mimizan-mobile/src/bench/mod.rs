//! Experimental Dubois benchmark. Only the comparison builds link this module.
//! Both FP32 implementations run the same schedule. The reference is always
//! the unmodified, pinned core, not a double-precision rewrite of this code.

mod cpu;
mod gpu;
mod report;
#[cfg(test)]
mod tests;

use mimizan_core::cfa::BayerPhase;
use mimizan_core::dubois::DuboisParams;
use mimizan_core::filter::{gaussian_kernel, LowpassSpec};
use mimizan_core::ingest::Mosaic;
use mimizan_core::plane::Plane;
use mimizan_core::separate::{Separation, FIXED_MASK_VALUE};

pub(crate) use report::compare;

// Even tile origins keep the sensor phase. The default bands have radius 5;
// the widest Gaussian adds 14. Use the core's conservative margin of 64.
const TILE: usize = 1024;
const MARGIN: usize = 64;
const SIDE: usize = TILE + 2 * MARGIN;

// Plane slots in a tile. The first three become the contiguous readback.
const M: usize = 0;
const C1: usize = 1;
const C2: usize = 2;
const T: usize = 3;
const W: usize = 4;
const A: usize = 5;
const B: usize = 6;
const RA: usize = 7;
const RB: usize = 8;
const AW: usize = 9;
const BW: usize = 10;
const TMP: usize = 11;
const PLANES: usize = 12;

#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
enum Mod {
    Plain,
    X,
    Y,
    NegY,
    Square,
}

#[derive(Clone, Copy)]
enum Op {
    Conv { src: usize, dst: usize, vertical: bool, kernel: usize, modulation: Mod },
    Dx,
    Dy,
    Orientation,
    Weight,
    RingA,
    RingB,
    Product,
    MergeC2,
    Finish,
}

struct Plan {
    kernels: Vec<Vec<f32>>,
    steps: Vec<Op>,
    a: f32,
    b: f32,
    beta: f32,
    gamma: f32,
    power: f32,
}

impl Plan {
    fn new(phase: BayerPhase) -> Self {
        use Mod::*;
        use Op::*;
        let p = DuboisParams::default();
        let low = |cutoff| {
            LowpassSpec { cutoff, transition: p.transition, attenuation_db: p.attenuation_db }.kernel()
        };
        // Round the original coefficients once, including the correction
        // for unity gain and the null at Nyquist.
        let mut kernels = Vec::new();
        let mut add = |k: Vec<f64>| {
            kernels.push(k.into_iter().map(|x| x as f32).collect());
            kernels.len() - 1
        };
        let base = add(low(p.tensor_band));
        let tensor = add(gaussian_kernel(p.tensor_sigma));
        let g = add(gaussian_kernel(p.energy_sigma));
        let wide = add(low(p.ring_wide));
        let n = add(low(p.c2_narrow));
        let w = add(low(p.c2_wide));
        let n1 = add(low(p.c1_narrow));
        let w1 = add(low(p.c1_wide));
        let row = |src, kernel, modulation| Conv { src, dst: TMP, vertical: false, kernel, modulation };
        let col = |dst, kernel, modulation| Conv { src: TMP, dst, vertical: true, kernel, modulation };
        let steps = vec![
            // Baseband structure tensor. C1 and T double as Jxx and Jyy.
            row(M, base, Plain),
            col(A, base, Plain),
            Dx,
            Dy,
            row(C1, tensor, Plain),
            col(C1, tensor, Plain),
            row(T, tensor, Plain),
            col(T, tensor, Plain),
            Orientation,
            // Directional copies of C2, their energies and hypothesis weight.
            row(M, n, X),
            col(A, w, Plain),
            col(RA, n, Plain),
            row(M, w, Plain),
            col(B, n, Y),
            row(A, g, Square),
            col(W, g, Plain),
            row(B, g, Square),
            col(C1, g, Plain),
            Weight,
            // Keep both wide copies on the tile instead of filtering twice.
            // a * (-b) is the diagonal carrier sign for all four Bayer phases.
            row(M, wide, X),
            col(AW, wide, Plain),
            col(C1, wide, NegY),
            RingA,
            row(M, n, Plain),
            col(RB, n, Y),
            row(M, wide, Plain),
            col(BW, wide, Y),
            RingB,
            Product,
            row(C2, g, Plain),
            col(C2, g, Plain),
            row(RA, g, Square),
            col(RA, g, Plain),
            row(RB, g, Square),
            col(RB, g, Plain),
            MergeC2,
            // A and B can now be reused for C1. T holds its ring gain.
            row(M, n1, X),
            col(A, w1, NegY),
            row(M, w1, X),
            col(B, n1, NegY),
            Finish,
        ];
        let c = phase.carriers();
        Self {
            steps,
            kernels,
            a: c.a as f32,
            b: c.b as f32,
            beta: p.tensor_power as f32,
            gamma: p.ring_tensor as f32,
            power: p.ring_power as f32,
        }
    }
}

trait Backend {
    /// Input: one balanced mosaic window. Output: L, C1, C2, all full window size.
    fn estimate(
        &mut self,
        plan: &Plan,
        w: usize,
        h: usize,
        input: &[f32],
        output: &mut [f32],
    ) -> Result<(), String>;
}

/// A full separation, including staging and conversion back to the core's
/// f64 planes. Neither the benchmark nor a failure can replace a negative.
fn tiled(mosaic: &Mosaic, backend: &mut impl Backend) -> Result<Separation, String> {
    let phase = mosaic.phase.ok_or("Not a Bayer frame")?;
    let plan = Plan::new(phase);
    let m = &mosaic.plane;
    let (w, h) = (m.width, m.height);
    let mut lum = Plane::zeros(w, h);
    let mut c1 = Plane::zeros(w, h);
    let mut c2 = Plane::zeros(w, h);
    let mut input = Vec::new();
    let mut output = Vec::new();
    let top = mosaic.colour_ceiling.unwrap_or(f64::INFINITY);
    for y in (0..h).step_by(TILE) {
        for x in (0..w).step_by(TILE) {
            let (x0, y0) = (x.saturating_sub(MARGIN), y.saturating_sub(MARGIN));
            let (x1, y1) = ((x + TILE + MARGIN).min(w), (y + TILE + MARGIN).min(h));
            let (tw, th) = (x1 - x0, y1 - y0);
            let n = tw * th;
            input.clear();
            let mut clipped = false;
            for j in y0..y1 {
                input.extend(m.row(j)[x0..x1].iter().map(|&v| {
                    clipped |= v > top;
                    v as f32
                }));
            }
            output.resize(3 * n, 0.0);
            backend.estimate(&plan, tw, th, &input, &mut output)?;
            let copy = |dst: &mut Plane, src: &[f32]| {
                for j in y..(y + TILE).min(h) {
                    let start = (j - y0) * tw + x - x0;
                    let row = &mut dst.data[j * w + x..j * w + (x + TILE).min(w)];
                    for (d, &s) in row.iter_mut().zip(&src[start..]) {
                        *d = f64::from(s);
                    }
                }
            };
            copy(&mut lum, &output);
            if clipped {
                // Highlights retain their measured luminance. Only the
                // chrominances come from the ceiling-limited second pass.
                for v in &mut input {
                    *v = v.min(top as f32);
                }
                backend.estimate(&plan, tw, th, &input, &mut output)?;
            }
            copy(&mut c1, &output[n..]);
            copy(&mut c2, &output[2 * n..]);
        }
    }
    let mask_max = Plane::from_vec(w, h, vec![FIXED_MASK_VALUE; w * h]);
    Ok(Separation { lum, c1, c2, mask_max, rounds: 1, phase })
}

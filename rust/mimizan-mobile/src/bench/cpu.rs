//! FP32 execution of the same separation passes as the GPU.

use super::*;
use rayon::prelude::*;

#[derive(Default)]
pub(super) struct Cpu {
    scratch: [Vec<f32>; PLANES],
}

// Each pass names distinct slots, including when it updates one of them in place.
fn slots<'a, const N: usize>(planes: &'a mut [&mut [f32]], ids: [usize; N]) -> [&'a mut [f32]; N] {
    planes.get_disjoint_mut(ids).expect("distinct plan slots").map(|p| &mut **p)
}

#[inline]
fn sign(i: usize) -> f32 {
    if i & 1 == 0 {
        1.0
    } else {
        -1.0
    }
}

#[inline]
fn share(a: f32, b: f32) -> f32 {
    let sum = a + b;
    if sum > 1e-18 {
        b / sum
    } else {
        0.5
    }
}

impl super::Backend for Cpu {
    fn estimate(
        &mut self,
        plan: &Plan,
        w: usize,
        h: usize,
        input: &[f32],
        output: &mut [f32],
    ) -> Result<(), String> {
        let n = input.len();
        if w.checked_mul(h) != Some(n) || n.checked_mul(3) != Some(output.len()) {
            return Err("FP32 tile size mismatch".into());
        }
        if n == 0 {
            return Ok(());
        }

        // The first three slots are already in the caller's output layout.
        // Read M directly from input until Finish writes the luminance.
        for plane in &mut self.scratch[T..] {
            plane.resize(n, 0.0);
        }
        let mut planes = self.scratch.each_mut().map(Vec::as_mut_slice);
        let (lum, chroma) = output.split_at_mut(n);
        let (c1, c2) = chroma.split_at_mut(n);
        planes[M] = lum;
        planes[C1] = c1;
        planes[C2] = c2;

        for &op in &plan.steps {
            match op {
                Op::Conv { src, dst, vertical, kernel, modulation } => {
                    let [source, out] = slots(&mut planes, [src, dst]);
                    let source = if src == M { input } else { &*source };
                    let k = &plan.kernels[kernel];
                    if vertical {
                        cols(source, out, w, h, k, plan, modulation);
                    } else {
                        rows(source, out, w, k, plan, modulation);
                    }
                }
                Op::Dx | Op::Dy => {
                    let horizontal = matches!(op, Op::Dx);
                    let [base, out] = slots(&mut planes, [A, if horizontal { C1 } else { T }]);
                    out.par_chunks_mut(w).enumerate().for_each(|(y, row)| {
                        let center = &base[y * w..][..w];
                        let above = &base[y.saturating_sub(1) * w..][..w];
                        let below = &base[(y + 1).min(h - 1) * w..][..w];
                        for x in 0..w {
                            let d = if horizontal {
                                center[(x + 1).min(w - 1)] - 2.0 * center[x] + center[x.saturating_sub(1)]
                            } else {
                                below[x] - 2.0 * center[x] + above[x]
                            };
                            row[x] = d * d;
                        }
                    });
                }
                Op::Orientation => {
                    let [xx, yy] = slots(&mut planes, [C1, T]);
                    yy.par_iter_mut().zip(&*xx).for_each(|(y, &x)| *y = share(x, *y));
                }
                Op::Weight => {
                    let [wa, eb, t] = slots(&mut planes, [W, C1, T]);
                    (wa, &*eb, &*t).into_par_iter().for_each(|(a, &b, &t)| {
                        *a = share(*a * (1.0 - t).powf(plan.beta), b * t.powf(plan.beta));
                    });
                }
                Op::RingA | Op::RingB => {
                    let ids = if matches!(op, Op::RingA) { [RA, AW] } else { [RB, BW] };
                    let [ring, wide] = slots(&mut planes, ids);
                    ring.par_iter_mut().zip(&*wide).for_each(|(r, &v)| *r = v - *r);
                }
                Op::Product => {
                    let [cross, ra, rb] = slots(&mut planes, [C2, RA, RB]);
                    (cross, &*ra, &*rb).into_par_iter().for_each(|(c, &a, &b)| *c = a * b);
                }
                Op::MergeC2 => {
                    let [cross, t, wa, ra, rb, a, b, aw, bw] =
                        slots(&mut planes, [C2, T, W, RA, RB, A, B, AW, BW]);
                    (cross, t, &*wa, &*ra, &*rb, &*a, &*b, &*aw, &*bw).into_par_iter().for_each(
                        |(c, t, &wa, &ra, &rb, &a, &b, &aw, &bw)| {
                            let d = (ra * rb).sqrt();
                            let k = if d > 1e-18 { (*c / d).clamp(0.0, 1.0).powf(plan.power) } else { 0.0 };
                            let boost = (1.0 - k) * (plan.gamma * (2.0 * *t - 1.0).abs()).min(1.0);
                            let wb = 1.0 - wa;
                            let (ga, gb) = (k + boost * wa, k + boost * wb);
                            *c = wa * (a + ga * (aw - a)) + wb * (b + gb * (bw - b));
                            *t = wa * ga + wb * gb;
                        },
                    );
                }
                Op::Finish => {
                    let [lum, c1, c2, gain, wa, a, b] = slots(&mut planes, [M, C1, C2, T, W, A, B]);
                    lum.par_chunks_mut(w).zip(c1.par_chunks_mut(w)).enumerate().for_each(|(y, (l, c1))| {
                        let by = plan.b * sign(y);
                        for x in 0..w {
                            let i = y * w + x;
                            let ax = plan.a * sign(x);
                            let blend = wa[i] * a[i] + (1.0 - wa[i]) * b[i];
                            c1[x] = blend + gain[i] * (c1[x] - blend);
                            // The diagonal carrier is -ax * by.
                            l[x] = input[i] + ax * by * c1[x] - (ax + by) * c2[i];
                        }
                    });
                }
            }
        }
        Ok(())
    }
}

// Reflect-101 at coordinate i - radius, even when the halo spans several periods.
#[inline]
fn reflect(i: usize, radius: usize, len: usize) -> usize {
    if len <= 1 {
        return 0;
    }
    let period = 2 * (len - 1);
    let j = i.abs_diff(radius) % period;
    j.min(period - j)
}

const LANES: usize = 32;
const X_STRIP: usize = 512;
const Y_BAND: usize = 16;

// A tap names a contiguous run of source pixels and its signed coefficient.
// Vectorize across outputs, keeping the original tap order within each sum.
#[inline]
fn strip(
    src: &[f32],
    dst: &mut [f32],
    taps: impl Iterator<Item = (usize, f32)> + Clone,
    sample: impl Fn(usize, f32) -> f32,
) {
    let width = dst.len();
    let mut blocks = dst.chunks_exact_mut(LANES);
    for (block, out) in blocks.by_ref().enumerate() {
        let x = block * LANES;
        let mut acc = [0.0; LANES];
        for (offset, k) in taps.clone() {
            let s = &src[offset + x..][..LANES];
            for j in 0..LANES {
                acc[j] += k * sample(x + j, s[j]);
            }
        }
        out.copy_from_slice(&acc);
    }
    let tail = blocks.into_remainder();
    if !tail.is_empty() {
        let x = width - tail.len();
        tail.fill(0.0);
        for (offset, k) in taps {
            let s = &src[offset + x..][..tail.len()];
            for j in 0..tail.len() {
                tail[j] += k * sample(x + j, s[j]);
            }
        }
    }
}

fn rows(src: &[f32], dst: &mut [f32], w: usize, k: &[f32], plan: &Plan, modulation: Mod) {
    let r = k.len() / 2;
    dst.par_chunks_mut(w).enumerate().for_each_init(
        || vec![0.0; w + 2 * r],
        |pad, (y, row)| {
            let source = &src[y * w..][..w];
            // Modulate once per sample. Reflect the modulated row, not the carrier.
            for (x, (v, &s)) in pad[r..r + w].iter_mut().zip(source).enumerate() {
                *v = match modulation {
                    Mod::Plain => s,
                    Mod::X => plan.a * sign(x) * s,
                    Mod::Y => plan.b * sign(y) * s,
                    Mod::NegY => -plan.b * sign(y) * s,
                    Mod::Square => s * s,
                };
            }
            for i in (0..r).chain(r + w..w + 2 * r) {
                pad[i] = pad[r + reflect(i, r, w)];
            }
            strip(pad, row, k.iter().copied().enumerate(), |_, v| v);
        },
    );
}

fn cols(src: &[f32], dst: &mut [f32], w: usize, h: usize, k: &[f32], plan: &Plan, modulation: Mod) {
    let r = k.len() / 2;
    dst.par_chunks_mut(w * Y_BAND).enumerate().for_each_init(
        || Vec::with_capacity(Y_BAND * k.len()),
        |table, (band, out)| {
            // Fold the reflected source row's sign into each tap once per band.
            table.clear();
            for y in band * Y_BAND..band * Y_BAND + out.len() / w {
                for (i, &coeff) in k.iter().enumerate() {
                    let sy = reflect(y + i, r, h);
                    let signed = match modulation {
                        Mod::Y => plan.b * sign(sy) * coeff,
                        Mod::NegY => -plan.b * sign(sy) * coeff,
                        _ => coeff,
                    };
                    table.push((sy * w, signed));
                }
            }
            // Reuse the same source strip across neighboring output rows.
            for x in (0..w).step_by(X_STRIP) {
                for (row, taps) in out.chunks_mut(w).zip(table.chunks(k.len())) {
                    let dest = &mut row[x..(x + X_STRIP).min(w)];
                    let taps = taps.iter().copied();
                    match modulation {
                        Mod::X => strip(&src[x..], dest, taps, |j, v| plan.a * sign(x + j) * v),
                        Mod::Square => strip(&src[x..], dest, taps, |_, v| v * v),
                        _ => strip(&src[x..], dest, taps, |_, v| v),
                    }
                }
            }
        },
    );
}

use super::{cpu::Cpu, gpu::Gpu, tiled, Plan};
use crate::{session, DevelopParams, MimizanError, Result, SeparationMode};
use mimizan_core::decode::{RawFrame, SensorKind};
use mimizan_core::ingest::ingest;
use mimizan_core::mix::mix;
use mimizan_core::pipeline::{mask_sidecar, scene_range};
use mimizan_core::separate::{separate, Separation};
use rayon::prelude::*;
use std::fmt::Write;
use std::hint::black_box;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::time::{Duration, Instant};

// A comparison holds the FP64 reference beside one candidate, in addition
// to the app's active negative. Refuse large imports instead of binning.
const MAX_PIXELS: usize = 16 * 1024 * 1024;

#[derive(Default, Clone, Copy)]
struct ErrorStats {
    max: f64,
    squared: f64,
    above_one: usize,
    count: usize,
}

impl ErrorStats {
    fn merge(self, b: Self) -> Self {
        Self {
            max: self.max.max(b.max),
            squared: self.squared + b.squared,
            above_one: self.above_one + b.above_one,
            count: self.count + b.count,
        }
    }

    fn measure(reference: &[f64], candidate: &[f64]) -> Option<Self> {
        if reference.len() != candidate.len() || candidate.is_empty() {
            return None;
        }
        reference
            .par_iter()
            .zip(candidate)
            .try_fold(Self::default, |mut s, (r, c)| {
                let d = (r - c).abs() * 65535.0;
                if !d.is_finite() {
                    return None;
                }
                s.max = s.max.max(d);
                s.squared += d * d;
                s.above_one += usize::from(d > 1.0);
                s.count += 1;
                Some(s)
            })
            .try_reduce(Self::default, |a, b| Some(a.merge(b)))
    }
}

#[derive(Default)]
struct Runs {
    separation: [Duration; 3],
    total: [Duration; 3],
    errors: [ErrorStats; 3],
    failed: Option<String>,
}

fn median(mut samples: [Duration; 3]) -> f64 {
    samples.sort_unstable();
    ms(samples[1])
}

fn ms(d: Duration) -> f64 {
    d.as_secs_f64() * 1000.0
}

impl Runs {
    fn verify(&mut self, reference: &Separation, candidate: &Separation) {
        let pairs = [
            (&reference.lum, &candidate.lum),
            (&reference.c1, &candidate.c1),
            (&reference.c2, &candidate.c2),
        ];
        for (stats, (r, c)) in self.errors.iter_mut().zip(pairs) {
            let Some(delta) = ErrorStats::measure(&r.data, &c.data) else {
                self.failed = Some("Invalid dimensions or non-finite values".into());
                return;
            };
            *stats = stats.merge(delta);
        }
    }

    fn describe(&self, name: &str, reference: Option<&Self>, report: &mut String) {
        if let Some(reason) = &self.failed {
            let _ = writeln!(report, "\n{name} unavailable: {reason}");
            return;
        }
        let sep = median(self.separation);
        let total = median(self.total);
        let _ = writeln!(report, "\n{name}\nSeparate {sep:.1} ms · Develop {total:.1} ms");
        let [a, b, c] = self.separation.map(ms);
        let _ = writeln!(report, "Separate runs: {a:.1} / {b:.1} / {c:.1} ms");
        if let Some(r) = reference {
            let speed = median(r.separation) / sep;
            let saved = 100.0 * (1.0 - total / median(r.total));
            let _ = writeln!(report, "{speed:.2}× separation · {saved:+.1}% time saved overall");
            for (plane, e) in ["L", "C1", "C2"].into_iter().zip(self.errors) {
                let rms = (e.squared / e.count as f64).sqrt();
                let _ = writeln!(report, "{plane} max {:.4} · RMS {rms:.4} · >1: {}", e.max, e.above_one);
            }
            if self.errors.iter().any(|e| e.above_one != 0) {
                report.push_str("Check precision: difference exceeds one linear 16-bit step.\n");
            }
        }
    }
}

pub(crate) fn compare(frame: RawFrame, mut params: DevelopParams) -> Result<String> {
    let SensorKind::Bayer(sensor) = frame.kind else {
        return Err(MimizanError::Unsupported { msg: "A Bayer RAW is required".into() });
    };
    if frame.width.saturating_mul(frame.height) > MAX_PIXELS {
        return Err(MimizanError::Unsupported {
            msg: "Benchmark limited to 16 Mi pixels. No downsampling.".into(),
        });
    }
    params.separation = SeparationMode::Dubois;
    params.demosaic = crate::Demosaic::Separation;
    let p = session::negative_params(&params)?;
    if p.camera_file.as_ref().is_some_and(|cam| cam.phase() != sensor) {
        return Err(MimizanError::Invalid { msg: "Camera profile does not match the Bayer phase".into() });
    }
    let start = Instant::now();
    let mosaic = ingest(&frame, &p.ingest)?;
    let ingest_time = start.elapsed();
    drop(frame);
    let phase = mosaic.phase.ok_or_else(|| MimizanError::Invalid { msg: "Missing Bayer phase".into() })?;
    let (weights, space) = params
        .weights
        .map(|w| (w.core(), params.weights_space.core()))
        .unwrap_or((p.weights, p.weights_space));
    weights.validate()?;
    let weights = weights.to_balanced(space, mosaic.wb);
    weights.validate()?;
    let weights = weights.filtered(params.filter.core());
    weights.validate()?;

    let start = Instant::now();
    let mut gpu = catch_unwind(|| Gpu::open(&Plan::new(phase), false))
        .unwrap_or_else(|_| Err("GPU initialization failed".into()));
    let setup = start.elapsed();
    let mut cpu = Cpu::default();
    let mut runs: [Runs; 3] = Default::default();
    let mut reference = None;
    // Rotate first/last place across three rounds to reduce order bias.
    // Each total uses the same ingest, plus measured separation, sidecar,
    // first mix, range and preview. The quality scan is never timed.
    for round in 0..3 {
        for offset in 0..3 {
            let index = (round + offset) % 3;
            let result = &mut runs[index];
            if result.failed.is_some() {
                continue;
            }
            if index == 0 {
                // Don't retain the old reference while the core builds a new one.
                drop(reference.take());
            }
            let start = Instant::now();
            let sep = match index {
                0 => Ok(separate(&mosaic, &p.separate)?),
                1 => tiled(&mosaic, &mut cpu),
                _ => match &mut gpu {
                    // A failed device is not used again in this comparison.
                    Ok(g) => catch_unwind(AssertUnwindSafe(|| tiled(&mosaic, g)))
                        .unwrap_or_else(|_| Err("GPU execution failed".into())),
                    Err(e) => Err(e.clone()),
                },
            };
            result.separation[round] = start.elapsed();
            let mut sep = match sep {
                Ok(s) => s,
                Err(e) => {
                    result.failed = Some(e);
                    continue;
                }
            };
            let sidecar = mask_sidecar(&sep.mask_max, &mosaic.saturated)?;
            sep.mask_max = super::Plane::zeros(0, 0);
            black_box(scene_range(&mix(&sep, &weights)));
            if params.preview_long_edge > 0 {
                black_box(session::preview_planes(
                    &sep,
                    mosaic.orientation,
                    params.preview_long_edge as usize,
                ));
            }
            result.total[round] = ingest_time + start.elapsed();
            drop(sidecar);
            if index == 0 {
                reference = Some(sep);
            } else if let Some(r) = &reference {
                result.verify(r, &sep);
            }
        }
    }
    let mut report = format!(
        "Dubois · {} × {} · {phase} · {} threads\nMedian of 3 · shared ingest {:.1} ms\n",
        mosaic.plane.width,
        mosaic.plane.height,
        crate::worker_threads(),
        ms(ingest_time)
    );
    if let Ok(g) = &gpu {
        let _ = writeln!(report, "{} · setup {:.1} ms (excluded)", g.name, ms(setup));
    }
    runs[0].describe("CPU FP64 · reference", None, &mut report);
    runs[1].describe("CPU FP32", Some(&runs[0]), &mut report);
    runs[2].describe("GPU FP32", Some(&runs[0]), &mut report);
    if runs[2].failed.is_none() {
        let cold = ms(setup + runs[2].total[0]);
        let _ = writeln!(report, "First GPU develop incl. setup: {cold:.1} ms");
        if runs[1].failed.is_none() {
            let saved = 100.0 * (1.0 - median(runs[2].total) / median(runs[1].total));
            let _ = writeln!(report, "GPU vs CPU FP32: {saved:+.1}% time saved overall");
        }
    }
    report.push_str("\nDevelop includes mix and preview planes, not RAW decoding, Peak or export. GPU includes transfers and wait. Errors vs FP64 in linear 16-bit steps; >1 counts samples across all runs.");
    Ok(report)
}

use super::*;
use crate::{frame::to_raw_frame, BayerPattern, DevelopParams, RawInput};
use mimizan_core::ingest::ingest;
use mimizan_core::separate::separate;

fn raw(width: u32, height: u32) -> RawInput {
    let mut data = Vec::new();
    for y in 0..height {
        for x in 0..width {
            // Fine texture, flat field, saturated bar across the internal
            // seam and highlights that cross the ceiling only after WB.
            let sample = match (x, y) {
                (1020..=1027, _) => 1023,
                (_, 0..=8) => 225,
                (17..=28, _) => 850,
                _ => 64 + (x * 491 + y * 193 + x * y * 71) % 452,
            };
            data.extend_from_slice(&(sample as u16).to_le_bytes());
        }
    }
    RawInput {
        make: "Test".into(),
        model: "Bayer".into(),
        width,
        height,
        pattern: BayerPattern::Rggb,
        black_tile: vec![64.0; 4],
        white_level: 1023.0,
        crop: None,
        orientation: 6,
        wb_gains: Some(vec![1.9, 1.0, 1.4]),
        xyz_to_cam: None,
        exposure: None,
        data,
    }
}

fn check(backend: &mut impl Backend) {
    for phase in BayerPhase::ALL {
        let mut input = raw(1075, 59);
        input.pattern = BayerPattern::from_phase(phase);
        let frame = to_raw_frame(&input).unwrap();
        let mosaic = ingest(&frame, &Default::default()).unwrap();
        assert!(mosaic.report.above_ceiling > 0);
        check_planes(backend, &mosaic);
    }
    let frame = to_raw_frame(&raw(89, 1051)).unwrap();
    let mut mosaic = ingest(&frame, &Default::default()).unwrap();
    for v in &mut mosaic.plane.data {
        *v *= 0.25;
    }
    check_planes(backend, &mosaic);
    // Just outside the second tile: its halo must still see the highlight.
    mosaic.plane.row_mut(1021)[41] = 1.7;
    check_planes(backend, &mosaic);
    let small = to_raw_frame(&raw(7, 5)).unwrap();
    check_planes(backend, &ingest(&small, &Default::default()).unwrap());
}

fn check_planes(backend: &mut impl Backend, mosaic: &Mosaic) {
    let phase = mosaic.phase.unwrap();
    let reference = separate(mosaic, &Default::default()).unwrap();
    let result = tiled(mosaic, backend).unwrap();
    assert_eq!(reference.phase, result.phase);
    assert_eq!(reference.mask_max, result.mask_max);
    for (name, r, v) in [
        ("L", &reference.lum, &result.lum),
        ("C1", &reference.c1, &result.c1),
        ("C2", &reference.c2, &result.c2),
    ] {
        assert_eq!(r.data.len(), v.data.len());
        let mut max = 0.0_f64;
        for (&a, &b) in r.data.iter().zip(&v.data) {
            assert!(b.is_finite());
            max = max.max((a - b).abs());
        }
        eprintln!("{phase} {name}: max error {max:.3e}");
        assert!(max < 1.0 / 65535.0, "{phase} {name}: max {max}");
    }
}

#[test]
fn cpu_all_phases_with_clipping_and_tile_seam() {
    check(&mut cpu::Cpu::default());
}

#[test]
#[ignore = "requires Vulkan or Metal; accepts software Vulkan for correctness only"]
fn shader_all_phases_with_clipping_and_tile_seam() {
    let mut gpu = gpu::Gpu::open(&Plan::new(BayerPhase::RGGB), true).unwrap();
    eprintln!("Shader test on {}", gpu.name);
    check(&mut gpu);
}

#[test]
fn report_keeps_cpu_results_without_a_gpu() {
    let report = crate::benchmark_separation(raw(96, 64), DevelopParams::default()).unwrap();
    for name in ["CPU FP64", "CPU FP32", "GPU FP32", "C2 max", "Separate runs:"] {
        assert!(report.contains(name), "{report}");
    }
}

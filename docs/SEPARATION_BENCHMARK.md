# Dubois on the phone

This is an opt-in experiment, not a new developer for saved pictures.
Ordinary builds leave out `wgpu` and the settings entry. Even in a benchmark
build the shutter, negative, review and exports use the production engine.

## Run

* Android: from `android`, run
  `./gradlew -Pmimizan.separationBench=true assembleGithubDebug`.
  Install `app/build/outputs/apk/github/debug/app-github-debug.apk` on
  arm64. **Mimizan Bench** has its own app ID and preferences, but uses the
  same public `Pictures/Mimizan Lab` album as the camera. Don't clear the
  album for a test. Rust is built with release optimizations by default.
  For a GitHub test release, tag `android-<version>-bench` using the current
  Android `versionName` as `<version>`. This builds `assembleGithubRelease`
  with the same benchmark flag and publishes an Android-only prerelease.
  The regular release tags do not enable the benchmark.
* iOS: on a Mac use `scripts/build_ios.sh --benchmark` in place of the
  normal core build, then build the app in Xcode. Rebuild without the flag
  to remove the experiment.

Take a Bayer RAW and wait for the darkroom to finish. Open Settings →
Separation benchmark, check the filename, run and share the text report.
The comparison reads the RAW once. It doesn't export, change the shot, or
replace the active negative. It reserves the development worker, so keep
the app in the foreground and avoid shooting during the test.
Full frames above 16,777,216 pixels are refused, not resized. The reference
and one candidate are in memory together; use a device with ample RAM.

## What the numbers mean

* CPU FP64 calls the pinned `mimizan-core` separation. Both FP32 paths use
  the same filter coefficients rounded once, Bayer carrier signs, tile
  layout and operation order. Unlike the reference they retain wide-band
  copies instead of recomputing them. The GPU runs the passes in a single
  compute pass per window, over one device-resident scratch buffer.
* Each 1024-pixel tile has up to 64 extra pixels on each side. Where white
  balance takes a sample above the colour ceiling, luminance is retained
  and chroma is re-estimated with the ceiling applied. How much of the
  frame clips affects the timings.
* Each path runs three times in rotating order. `Separate` includes tile
  preparation, FP32 conversions, uploads, synchronization, readback and
  rebuilding full-resolution FP64 planes. `Develop` is the median of
  per-run totals: one shared measured ingest plus separation, mask sidecar,
  first monochrome mix, scene range and configured preview planes. It is
  not shutter latency. It excludes file I/O, RAW decoding, the error scan,
  Peak, preview rendering and export. GPU setup is shown separately and
  included in the first-use figure. An unavailable GPU is not timed as CPU.
* Errors are absolute differences from FP64 on **linear** L, C1 and C2,
  multiplied by 65,535. `>1` counts samples across three runs, not unique
  pixels. A small RMS can hide isolated large errors. This is neither an
  assertion of bit identity nor a comparison of finished prints.
* Thermal state and memory are snapshots around the whole comparison.
  Android's peak RSS, when available, is a process-lifetime high water
  mark, not GPU memory or a per-path measurement.

Compare cold and repeated runs on fine fabrics, foliage, smooth gradients,
high-ISO shadows and clipped edges. A useful target is at least 30% less
`Develop` time vs the reference, without a quality regression or sustained
thermal penalty. Check the gain over CPU FP32 too: a win from changing
precision alone isn't evidence for a GPU implementation.

## Host checks

From `rust/mimizan-mobile`:

```sh
cargo test --locked --features separation-bench --lib
cargo test --locked --features separation-bench --lib bench::tests::shader -- --ignored --nocapture
cargo run --locked --release --features separation-bench --bin spike -- 4080 3072 --benchmark
```

The explicit shader test requires Vulkan or Metal and permits a software
adapter for correctness. The synthetic timing tool and both apps reject
CPU adapters as GPU timing sources.

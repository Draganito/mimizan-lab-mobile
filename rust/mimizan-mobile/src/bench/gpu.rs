//! One upload and one readback per window; no CPU barriers between filters.
use super::{Backend, Op, Plan, PLANES, SIDE};
use std::sync::{mpsc, Arc};
use std::time::Duration;
use wgpu::BufferUsages as Usage;

// Uniform offsets are aligned to 256 bytes. The first 16 words describe
// the dispatch, the next 32 hold up to 29 filter taps as vec4s.
const STRIDE: usize = 64;
const TIMEOUT: Duration = Duration::from_secs(15);

fn uniforms(plan: &Plan, w: usize, h: usize) -> Vec<[u32; STRIDE]> {
    plan.steps
        .iter()
        .map(|&op| {
            let mut u = [0; STRIDE];
            u[0] = w as u32;
            u[1] = h as u32;
            u[2] = match op {
                Op::Conv { src, dst, vertical, kernel, modulation } => {
                    let k = &plan.kernels[kernel];
                    u[3..8].copy_from_slice(&[
                        src as u32,
                        dst as u32,
                        vertical as u32,
                        modulation as u32,
                        k.len() as u32,
                    ]);
                    u[16..16 + k.len()].copy_from_slice(bytemuck::cast_slice(k));
                    0
                }
                Op::Dx => 1,
                Op::Dy => 2,
                Op::Orientation => 3,
                Op::Weight => 4,
                Op::RingA => 5,
                Op::RingB => 6,
                Op::Product => 7,
                Op::MergeC2 => 8,
                Op::Finish => 9,
            };
            u[8..13]
                .copy_from_slice(bytemuck::cast_slice(&[plan.a, plan.b, plan.beta, plan.gamma, plan.power]));
            u
        })
        .collect()
}

pub(super) struct Gpu {
    pub name: String,
    device: wgpu::Device,
    queue: wgpu::Queue,
    pipeline: wgpu::ComputePipeline,
    groups: Vec<wgpu::BindGroup>,
    params: wgpu::Buffer,
    arena: wgpu::Buffer,
    readback: wgpu::Buffer,
    errors: mpsc::Receiver<String>,
}

impl Gpu {
    pub fn open(plan: &Plan, software: bool) -> Result<Self, String> {
        if plan.kernels.iter().any(|k| k.len() > 29) {
            return Err("Filter exceeds the shader halo".into());
        }
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN | wgpu::Backends::METAL,
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions::default()))
            .map_err(|e| e.to_string())?;
        let info = adapter.get_info();
        if info.device_type == wgpu::DeviceType::Cpu && !software {
            return Err(format!("{} is a software renderer", info.name));
        }
        let name = format!("{} · {:?}", info.name, info.backend);
        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("Dubois comparison"),
            ..Default::default()
        }))
        .map_err(|e| format!("{name}: {e}"))?;
        let (send, errors) = mpsc::channel();
        let lost = send.clone();
        device.set_device_lost_callback(move |_, message| {
            let _ = lost.send(message);
        });
        device.on_uncaptured_error(Arc::new(move |e: wgpu::Error| {
            let _ = send.send(e.to_string());
        }));
        let module = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Dubois FP32"),
            source: wgpu::ShaderSource::Wgsl(include_str!("dubois.wgsl").into()),
        });
        if let Ok(e) = errors.try_recv() {
            return Err(e);
        }
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: Some("Dubois FP32"),
            layout: None,
            module: &module,
            entry_point: Some("main"),
            compilation_options: Default::default(),
            cache: None,
        });
        if let Ok(e) = errors.try_recv() {
            return Err(e);
        }
        let buffer = |label, count: usize, usage| {
            device.create_buffer(&wgpu::BufferDescriptor {
                label: Some(label),
                size: (count * 4) as u64,
                usage,
                mapped_at_creation: false,
            })
        };
        let arena = buffer("Tile", SIDE * SIDE * PLANES, Usage::STORAGE | Usage::COPY_SRC | Usage::COPY_DST);
        let readback = buffer("L C1 C2", SIDE * SIDE * 3, Usage::COPY_DST | Usage::MAP_READ);
        let params = buffer("Operations", plan.steps.len() * STRIDE, Usage::UNIFORM | Usage::COPY_DST);
        if let Ok(e) = errors.try_recv() {
            return Err(e);
        }
        let layout = pipeline.get_bind_group_layout(0);
        let groups = (0..plan.steps.len())
            .map(|i| {
                let binding = wgpu::BufferBinding {
                    buffer: &params,
                    offset: (i * STRIDE * 4) as u64,
                    size: wgpu::BufferSize::new((STRIDE * 4) as u64),
                };
                device.create_bind_group(&wgpu::BindGroupDescriptor {
                    label: None,
                    layout: &layout,
                    entries: &[
                        wgpu::BindGroupEntry { binding: 0, resource: arena.as_entire_binding() },
                        wgpu::BindGroupEntry { binding: 1, resource: wgpu::BindingResource::Buffer(binding) },
                    ],
                })
            })
            .collect();
        if let Ok(e) = errors.try_recv() {
            return Err(e);
        }
        Ok(Self { name, device, queue, pipeline, groups, params, arena, readback, errors })
    }
}

impl Backend for Gpu {
    fn estimate(
        &mut self,
        plan: &Plan,
        w: usize,
        h: usize,
        input: &[f32],
        output: &mut [f32],
    ) -> Result<(), String> {
        self.queue.write_buffer(&self.arena, 0, bytemuck::cast_slice(input));
        self.queue.write_buffer(&self.params, 0, bytemuck::cast_slice(&uniforms(plan, w, h)));
        let mut encoder = self.device.create_command_encoder(&Default::default());
        {
            let mut pass = encoder.begin_compute_pass(&Default::default());
            pass.set_pipeline(&self.pipeline);
            for group in &self.groups {
                pass.set_bind_group(0, group, &[]);
                pass.dispatch_workgroups(w.div_ceil(16) as u32, h.div_ceil(8) as u32, 1);
            }
        }
        let size = std::mem::size_of_val(output) as u64;
        encoder.copy_buffer_to_buffer(&self.arena, 0, &self.readback, 0, size);
        let index = self.queue.submit([encoder.finish()]);
        let slice = self.readback.slice(..size);
        let (send, status) = mpsc::channel();
        slice.map_async(wgpu::MapMode::Read, move |result| {
            let _ = send.send(result);
        });
        self.device
            .poll(wgpu::PollType::Wait { submission_index: index, timeout: Some(TIMEOUT) })
            .map_err(|e| e.to_string())?;
        if let Ok(e) = self.errors.try_recv() {
            return Err(e);
        }
        status.recv_timeout(TIMEOUT).map_err(|e| e.to_string())?.map_err(|e| e.to_string())?;
        bytemuck::cast_slice_mut(output)
            .copy_from_slice(&slice.get_mapped_range().map_err(|e| e.to_string())?);
        self.readback.unmap();
        Ok(())
    }
}

// One dispatch per operation, all intermediate planes in one tile arena.
// The coefficients are the core's own Kaiser and Gaussian kernels.
struct Params {
    size: vec2<u32>,
    op: u32,
    src: u32,
    dst: u32,
    vertical: u32,
    modulation: u32,
    taps: u32,
    signs: vec2<f32>,
    beta: f32,
    gamma: f32,
    power: f32,
    weights: array<vec4<f32>, 8>,
}
@group(0) @binding(0) var<storage, read_write> planes: array<f32>;
@group(0) @binding(1) var<uniform> p: Params;

// Each 16 x 8 workgroup reads the source and its halo once. A vertical
// pass needs at most 16 x (8 + 28) values, a horizontal one (16 + 28) x 8.
var<workgroup> strip: array<f32, 576>;

fn reflect101(i: i32, n: u32) -> u32 {
    if n <= 1u { return 0u; }
    let period = 2u * (n - 1u);
    let j = u32(abs(i)) % period;
    return min(j, period - j);
}

fn carrier(i: u32) -> f32 {
    return select(1.0, -1.0, (i & 1u) != 0u);
}

fn convolve(pos: vec2<u32>, local: vec2<u32>, n: u32) {
    let vertical = p.vertical != 0u;
    let extra = p.taps - 1u;
    let stride = select(16u + extra, 16u, vertical);
    let count = stride * select(8u, 8u + extra, vertical);
    let origin = vec2<i32>(pos - local) - select(vec2<i32>(1,0), vec2<i32>(0,1), vertical) * i32(extra/2u);
    for (var j = local.y * 16u + local.x; j < count; j += 128u) {
        let x = reflect101(origin.x + i32(j % stride), p.size.x);
        let y = reflect101(origin.y + i32(j / stride), p.size.y);
        var sample = planes[p.src*n + y*p.size.x + x];
        switch p.modulation {
            case 1u: { sample *= p.signs.x * carrier(x); }
            case 2u: { sample *= p.signs.y * carrier(y); }
            case 3u: { sample *= -p.signs.y * carrier(y); }
            case 4u: { sample *= sample; }
            default: {}
        }
        strip[j] = sample;
    }
    workgroupBarrier();
    if any(pos >= p.size) { return; }
    let start = local.y * stride + local.x;
    let step = select(1u, stride, vertical);
    var sum = 0.0;
    for (var k = 0u; k < p.taps; k++) {
        sum += strip[start + step*k] * p.weights[k/4u][k%4u];
    }
    planes[p.dst*n + pos.y*p.size.x + pos.x] = sum;
}

@compute @workgroup_size(16,8)
fn main(@builtin(global_invocation_id) gid: vec3<u32>, @builtin(local_invocation_id) lid: vec3<u32>) {
    let n = p.size.x*p.size.y;
    if p.op == 0u {
        convolve(gid.xy, lid.xy, n);
        return;
    }
    if any(gid.xy >= p.size) { return; }
    let i = gid.y*p.size.x + gid.x;
    // Same slots as bench/mod.rs. Pixel operations may update a plane in
    // place only when no neighbour reads it in the same dispatch.
    let c1 = n+i;
    let c2 = 2u*n+i;
    let t = 3u*n+i;
    let w = 4u*n+i;
    let a = 5u*n+i;
    let b = 6u*n+i;
    let ra = 7u*n+i;
    let rb = 8u*n+i;
    let aw = 9u*n+i;
    let bw = 10u*n+i;
    switch p.op {
        case 1u, 2u: {
            let along_y = p.op == 2u;
            let step = select(1u, p.size.x, along_y);
            let axis = select(0u, 1u, along_y);
            let lo = select(a-step, a, gid[axis] == 0u);
            let hi = select(a+step, a, gid[axis]+1u == p.size[axis]);
            let d = planes[hi] - 2.0*planes[a] + planes[lo];
            planes[select(c1,t,along_y)] = d*d;
        }
        case 3u: {
            let sum = planes[c1] + planes[t];
            var v = 0.5;
            if sum > 1e-18 { v = planes[t]/sum; }
            planes[t] = v;
        }
        case 4u: {
            let v = clamp(planes[t], 0.0, 1.0);
            let ea = planes[w] * pow(1.0-v, p.beta);
            let eb = planes[c1] * pow(v, p.beta);
            var weight = 0.5;
            if ea+eb > 1e-18 { weight = eb/(ea+eb); }
            planes[w] = weight;
        }
        case 5u: { planes[ra] = planes[aw] - planes[ra]; }
        case 6u: { planes[rb] = planes[bw] - planes[rb]; }
        case 7u: { planes[c2] = planes[ra] * planes[rb]; }
        case 8u: {
            let d = sqrt(planes[ra]*planes[rb]);
            var k = 0.0;
            if d > 1e-18 { k = pow(clamp(planes[c2]/d, 0.0, 1.0), p.power); }
            let c = min(1.0, p.gamma * abs(2.0*planes[t]-1.0));
            let weight = planes[w];
            let ga = k + (1.0-k)*c*weight;
            let gb = k + (1.0-k)*c*(1.0-weight);
            let ca = planes[a] + ga*(planes[aw]-planes[a]);
            let cb = planes[b] + gb*(planes[bw]-planes[b]);
            planes[c2] = weight*ca + (1.0-weight)*cb;
            planes[t] = weight*ga + (1.0-weight)*gb;
        }
        case 9u: {
            let blend = planes[w]*planes[a] + (1.0-planes[w])*planes[b];
            let chroma = blend + planes[t]*(planes[c1]-blend);
            let sx = p.signs.x * carrier(gid.x);
            let sy = p.signs.y * carrier(gid.y);
            planes[c1] = chroma;
            planes[i] = planes[i] + sx*sy*chroma - (sx+sy)*planes[c2];
        }
        default: {}
    }
}

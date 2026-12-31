//! Pure-Rust YUYV422 helpers shared across Linux, Windows, and UI preview.

/// Generate a uniform YUYV422 frame (`width` must be even).
pub fn make_solid_yuyv(width: usize, height: usize, y: u8, u: u8, v: u8) -> Vec<u8> {
    let pairs = (width / 2).saturating_mul(height);
    let mut buf = Vec::with_capacity(pairs.saturating_mul(4));
    let macro_px = [y, u, y, v];
    for _ in 0..pairs {
        buf.extend_from_slice(&macro_px);
    }
    buf
}

/// Generate a clean Swiss-minimal standby frame (`#111110` canvas + subtle orange tally bar).
pub fn make_standby_yuyv(width: usize, height: usize) -> Vec<u8> {
    let mut buf = make_solid_yuyv(width, height, 30, 128, 128);
    if width < 4 || height < 4 {
        return buf;
    }
    let mut bar_w = (width / 10).min(120);
    bar_w -= bar_w % 2;
    let bar_h = (height / 90).max(8).min(height);
    let mut x0 = (width.saturating_sub(bar_w)) / 2;
    x0 -= x0 % 2;
    let y0 = (height.saturating_sub(bar_h)) / 2;
    // Packed YUYV macro-pixel [Y0, U, Y1, V] for #ff551a (255, 85, 26) in BT.601 limited range.
    let orange = [127u8, 77u8, 127u8, 207u8];
    let stride = width * 2;
    for row in y0..y0 + bar_h {
        let row_start = row * stride + x0 * 2;
        for col in (0..bar_w * 2).step_by(4) {
            let off = row_start + col;
            if off + 4 <= buf.len() {
                buf[off..off + 4].copy_from_slice(&orange);
            }
        }
    }
    buf
}

/// Convert packed YUYV422 (BT.601 limited range) to RGBA8888 so the UI preview
/// can reuse the exact same single video decode as the virtual camera.
pub fn yuyv_to_rgba(yuyv: &[u8], width: usize, height: usize, out: &mut Vec<u8>) {
    let expected = width.saturating_mul(height).saturating_mul(2);
    out.clear();
    if yuyv.len() < expected || width == 0 || height == 0 || !width.is_multiple_of(2) {
        return;
    }
    out.reserve(width.saturating_mul(height).saturating_mul(4));
    for px in yuyv[..expected].as_chunks::<4>().0 {
        let y0 = px[0] as i32 - 16;
        let u = px[1] as i32 - 128;
        let y1 = px[2] as i32 - 16;
        let v = px[3] as i32 - 128;

        let c0 = (298 * y0).max(0);
        let c1 = (298 * y1).max(0);
        let r_uv = 409 * v;
        let g_uv = -100 * u - 208 * v;
        let b_uv = 516 * u;

        let r0 = ((c0 + r_uv + 128) >> 8).clamp(0, 255) as u8;
        let g0 = ((c0 + g_uv + 128) >> 8).clamp(0, 255) as u8;
        let b0 = ((c0 + b_uv + 128) >> 8).clamp(0, 255) as u8;

        let r1 = ((c1 + r_uv + 128) >> 8).clamp(0, 255) as u8;
        let g1 = ((c1 + g_uv + 128) >> 8).clamp(0, 255) as u8;
        let b1 = ((c1 + b_uv + 128) >> 8).clamp(0, 255) as u8;

        out.extend_from_slice(&[r0, g0, b0, 255, r1, g1, b1, 255]);
    }
}

/// Convert packed YUYV422 (BT.601 limited range) to RGBX (`[R, G, B, 255]`) scaled
/// directly to `dst_w × dst_h` without spawning an extra FFmpeg pass.
pub fn yuyv_to_rgba_scaled(
    yuyv: &[u8],
    src_w: usize,
    src_h: usize,
    dst_w: usize,
    dst_h: usize,
    out: &mut Vec<u8>,
) {
    if src_w == dst_w && src_h == dst_h {
        yuyv_to_rgba(yuyv, src_w, src_h, out);
        return;
    }
    let expected = src_w.saturating_mul(src_h).saturating_mul(2);
    out.clear();
    if yuyv.len() < expected
        || src_w == 0
        || src_h == 0
        || dst_w == 0
        || dst_h == 0
        || !src_w.is_multiple_of(2)
    {
        return;
    }
    let src_stride = src_w * 2;
    out.reserve(dst_w.saturating_mul(dst_h).saturating_mul(4));
    for dy in 0..dst_h {
        let sy = (dy * src_h) / dst_h;
        let row_off = sy * src_stride;
        for dx in 0..dst_w {
            let sx = (dx * src_w) / dst_w;
            let pair_off = row_off + (sx & !1) * 2;
            let y = if sx & 1 == 0 {
                yuyv[pair_off]
            } else {
                yuyv[pair_off + 2]
            } as i32
                - 16;
            let u = yuyv[pair_off + 1] as i32 - 128;
            let v = yuyv[pair_off + 3] as i32 - 128;
            let c = (298 * y).max(0);
            let r = ((c + 409 * v + 128) >> 8).clamp(0, 255) as u8;
            let g = ((c - 100 * u - 208 * v + 128) >> 8).clamp(0, 255) as u8;
            let b = ((c + 516 * u + 128) >> 8).clamp(0, 255) as u8;
            out.extend_from_slice(&[r, g, b, 255]);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn standby_frame_and_yuyv_to_rgba_dimensions() {
        let frame = make_standby_yuyv(320, 180);
        assert_eq!(frame.len(), 320 * 180 * 2);
        let mut rgba = Vec::new();
        yuyv_to_rgba(&frame, 320, 180, &mut rgba);
        assert_eq!(rgba.len(), 320 * 180 * 4);
        // Top-left pixel should be dark (#101010-ish, opaque).
        assert!(rgba[0] < 32 && rgba[1] < 32 && rgba[2] < 32 && rgba[3] == 255);
        // Center tally bar should be solid #ff551a across even/odd pixels (no Y0/Y1 striping).
        let mid_off = ((90 * 320) + 160) * 4;
        let (r0, g0, b0) = (rgba[mid_off], rgba[mid_off + 1], rgba[mid_off + 2]);
        let (r1, g1, b1) = (rgba[mid_off + 4], rgba[mid_off + 5], rgba[mid_off + 6]);
        assert_eq!((r0, g0, b0), (r1, g1, b1));
        assert!(r0 >= 253 && (83..=87).contains(&g0) && (24..=28).contains(&b0));
    }

    #[test]
    fn yuyv_scaled_conversion_preserves_dimensions_and_colors() {
        let frame = make_standby_yuyv(1280, 720);
        let mut rgba = Vec::new();
        yuyv_to_rgba_scaled(&frame, 1280, 720, 640, 360, &mut rgba);
        assert_eq!(rgba.len(), 640 * 360 * 4);
        assert!(rgba[0] < 32 && rgba[3] == 255);
        let mid_off = ((180 * 640) + 320) * 4;
        assert!(rgba[mid_off] >= 253 && (83..=87).contains(&rgba[mid_off + 1]));
    }
}

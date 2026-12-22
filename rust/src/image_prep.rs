use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use fast_image_resize::images::Image;
use fast_image_resize::{FilterType as FirFilterType, PixelType, ResizeAlg, ResizeOptions, Resizer};
use image::codecs::jpeg::JpegEncoder;
use image::{DynamicImage, ExtendedColorType};
use std::io::Cursor;

/// Downscales an RGBA buffer (e.g., OnePlus Pad 3 2400×3392 capture) using SIMD-accelerated
/// `fast_image_resize` (ARM NEON on Snapdragon 8 Elite Oryon cores) and encodes to compact JPEG.
pub fn downscale_rgba_to_jpeg(
    rgba: &[u8],
    width: u32,
    height: u32,
    max_edge: u32,
    quality: u8,
) -> Result<Vec<u8>, String> {
    let expected = (width as usize)
        .checked_mul(height as usize)
        .and_then(|v| v.checked_mul(4))
        .ok_or_else(|| "Image dimensions overflow".to_string())?;
    if rgba.len() < expected {
        return Err(format!("RGBA buffer too small: got {}, expected {expected}", rgba.len()));
    }
    let max_edge = max_edge.clamp(256, 1536);
    let quality = quality.clamp(35, 95);

    let long_edge = width.max(height);
    let (dst_w, dst_h) = if long_edge > max_edge {
        let scale = max_edge as f32 / long_edge as f32;
        (
            ((width as f32 * scale).round() as u32).max(1),
            ((height as f32 * scale).round() as u32).max(1),
        )
    } else {
        (width, height)
    };

    let mut rgba_owned = rgba[..expected].to_vec();
    let src_img = Image::from_slice_u8(width, height, &mut rgba_owned, PixelType::U8x4)
        .map_err(|e| format!("fast_image_resize src error: {e}"))?;
    let mut dst_img = Image::new(dst_w, dst_h, PixelType::U8x4);

    let options = ResizeOptions::new()
        .resize_alg(ResizeAlg::Convolution(FirFilterType::Bilinear));
    let mut resizer = Resizer::new();
    resizer
        .resize(&src_img, &mut dst_img, &options)
        .map_err(|e| format!("fast_image_resize error: {e}"))?;

    // Convert RGBA -> RGB tightly without extra DynamicImage clone.
    let dst_bytes = dst_img.buffer();
    let mut rgb = Vec::with_capacity((dst_w as usize) * (dst_h as usize) * 3);
    for px in dst_bytes.chunks_exact(4) {
        rgb.push(px[0]);
        rgb.push(px[1]);
        rgb.push(px[2]);
    }

    let mut out = Vec::with_capacity(64 * 1024);
    let mut encoder = JpegEncoder::new_with_quality(Cursor::new(&mut out), quality);
    encoder
        .encode(&rgb, dst_w, dst_h, ExtendedColorType::Rgb8)
        .map_err(|e| format!("JPEG encode failed: {e}"))?;
    Ok(out)
}

/// Downscales encoded PNG/JPEG bytes so the long edge is at most `max_edge` and re-encodes to JPEG.
pub fn downscale_encoded_to_jpeg(bytes: &[u8], max_edge: u32, quality: u8) -> Result<Vec<u8>, String> {
    let dyn_img: DynamicImage =
        image::load_from_memory(bytes).map_err(|e| format!("Image decode failed: {e}"))?;
    let rgba = dyn_img.to_rgba8();
    downscale_rgba_to_jpeg(rgba.as_raw(), rgba.width(), rgba.height(), max_edge, quality)
}

pub fn encode_base64(bytes: &[u8]) -> String {
    STANDARD.encode(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn simd_downscales_large_rgba_buffer_to_compact_jpeg() {
        let w = 2400u32;
        let h = 1600u32;
        let buf = vec![128u8; (w * h * 4) as usize];
        let jpeg = downscale_rgba_to_jpeg(&buf, w, h, 768, 75).unwrap();
        assert!(jpeg.len() > 100);
        assert_eq!(&jpeg[..2], &[0xFF, 0xD8]);
        let decoded = image::load_from_memory(&jpeg).unwrap();
        assert_eq!(decoded.width(), 768);
        assert_eq!(decoded.height(), 512);
    }
}

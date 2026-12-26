//! Decode + sink (spec §11, M1). Feature-gated behind `playback`.
//!
//! Takes decrypted Ogg Vorbis bytes in memory and plays them through the device
//! audio stack (cpal backend via rodio: decode Ogg -> resample to device rate
//! -> sink). No file is on the playback path (spec §11).

use std::io::Cursor;
use std::time::Duration;

use crate::error::{Error, Result};

/// Play decrypted Ogg Vorbis bytes to the default output device, blocking until
/// playback finishes or `max` elapses. This is the real sink used by the M1
/// acceptance self-test (audible output).
pub fn play_ogg_blocking(ogg: Vec<u8>, max: Option<Duration>) -> Result<()> {
    use rodio::{Decoder, OutputStream, Sink};

    let (_stream, handle) = OutputStream::try_default()
        .map_err(|e| Error::Audio(format!("open output device: {e}")))?;
    let sink = Sink::try_new(&handle).map_err(|e| Error::Audio(format!("create sink: {e}")))?;

    let decoder =
        Decoder::new(Cursor::new(ogg)).map_err(|e| Error::Audio(format!("decode ogg: {e}")))?;
    sink.append(decoder);

    match max {
        Some(d) => {
            sink.sleep_until_end_or(d);
        }
        None => sink.sleep_until_end(),
    }
    Ok(())
}

/// Decode-only probe: confirms the Ogg bytes decode to PCM frames, returning
/// `(channels, sample_rate, frame_count)` without opening an output device.
/// Used in CI where there is no audio hardware (spec §18 fixture replay).
pub fn probe_ogg(ogg: Vec<u8>) -> Result<(u16, u32, u64)> {
    use rodio::{Decoder, Source};

    let decoder =
        Decoder::new(Cursor::new(ogg)).map_err(|e| Error::Audio(format!("decode ogg: {e}")))?;
    let channels = decoder.channels();
    let rate = decoder.sample_rate();
    let frames = decoder.count() as u64;
    Ok((channels, rate, frames))
}

// Small helper on Sink since older rodio lacks sleep_until_end_or.
trait SinkExt {
    fn sleep_until_end_or(&self, max: Duration);
}

impl SinkExt for rodio::Sink {
    fn sleep_until_end_or(&self, max: Duration) {
        let start = std::time::Instant::now();
        while !self.empty() && start.elapsed() < max {
            std::thread::sleep(Duration::from_millis(50));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn synthesized_ogg_decodes_to_pcm() {
        // Synthesized Ogg + stub-key round-trip, decoded without hardware.
        let ogg = include_bytes!("../fixtures/tone_440.ogg").to_vec();

        // Exercise the real decrypt path: encrypt with a stub key, then decrypt.
        let key = [0x11u8; 16];
        let mut enc = ogg.clone();
        crate::crypto::decrypt(&key, &crate::crypto::AUDIO_AES_IV, 0, &mut enc);
        crate::crypto::decrypt(&key, &crate::crypto::AUDIO_AES_IV, 0, &mut enc);
        assert_eq!(enc, ogg, "decrypt round-trip must reproduce the Ogg");

        let (channels, rate, frames) = probe_ogg(enc).expect("decode synthesized ogg");
        assert_eq!(channels, 2);
        assert_eq!(rate, 44_100);
        assert!(
            frames > 44_100,
            "~3s of stereo frames expected, got {frames}"
        );
    }
}

const FADE_MILLIS: u32 = 40;

pub struct GainRamp {
    current: f32,
    target: f32,
    step: f32,
    remaining: u32,
}

impl GainRamp {
    pub fn new(gain: f32) -> Self {
        Self {
            current: gain,
            target: gain,
            step: 0.0,
            remaining: 0,
        }
    }

    pub fn set_target(&mut self, gain: f32, sample_rate: u32) {
        if self.target != gain {
            self.target = gain;
            self.remaining = (sample_rate * FADE_MILLIS / 1000).max(1);
            self.step = (gain - self.current) / self.remaining as f32;
        }
    }

    pub fn next_frame(&mut self) -> f32 {
        if self.remaining > 0 {
            self.remaining -= 1;
            self.current = if self.remaining == 0 {
                self.target
            } else {
                self.current + self.step
            };
        }
        self.current
    }
}

pub fn apply_gain(sample: f32, gain: f32) -> f32 {
    if gain == 1.0 {
        return sample;
    }
    let amplified = sample * gain;
    let magnitude = amplified.abs();
    // Introduce the limiter gradually as gain rises from unity.
    let headroom = (gain - 1.0).min(0.2);
    let knee = 1.0 - headroom;
    if magnitude <= knee {
        return amplified;
    }
    let excess = magnitude - knee;
    (knee + headroom * excess / (headroom + excess)).copysign(amplified)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reaches_target_in_40_ms_at_both_sample_rates() {
        for rate in [44_100, 192_000] {
            let mut ramp = GainRamp::new(1.0);
            ramp.set_target(2.0, rate);
            let frames = rate * 40 / 1000;
            for _ in 0..frames / 2 {
                ramp.next_frame();
            }
            assert!((ramp.current - 1.5).abs() < 0.001);
            // Refreshing the same target must not restart the fade.
            ramp.set_target(2.0, rate);
            for _ in frames / 2..frames {
                ramp.next_frame();
            }
            assert_eq!(ramp.next_frame(), 2.0);
        }
    }

    #[test]
    fn changing_target_mid_fade_continues_from_the_current_gain() {
        let mut ramp = GainRamp::new(1.0);
        ramp.set_target(2.0, 48_000);
        for _ in 0..600 {
            ramp.next_frame();
        }
        let before = ramp.current;
        ramp.set_target(1.0, 48_000);
        let after = ramp.next_frame();
        assert!(after < before && before - after < 0.001);
        for _ in 1..1920 {
            ramp.next_frame();
        }
        assert_eq!(ramp.current, 1.0);
    }

    #[test]
    fn unity_is_unchanged_and_boosted_peaks_remain_bounded() {
        for sample in [-1.0, -0.4, 0.0, 0.4, 1.0] {
            assert_eq!(apply_gain(sample, 1.0), sample);
            assert!((apply_gain(sample, 1.0001) - sample).abs() < 0.001);
            assert!(apply_gain(sample, 2.0).abs() <= 1.0);
        }
        assert_eq!(apply_gain(0.2, 2.0), 0.4);
    }
}

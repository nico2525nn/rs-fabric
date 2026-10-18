//! Bounded primitive kernels for pinned Create kinetic-network work.

pub const MAX_STRESS_CONTRIBUTIONS: usize = 262_144;

/// Calculate Create's ordered `stress += impact * abs(speed)` reduction.
///
/// The Java frontend must supply members in the same iteration order as Create's map and must
/// retain world-identity pruning on the Java side. Non-finite values retain Java float propagation
/// semantics; only malformed or oversized snapshots are rejected.
pub fn calculate_stress(contributions: &[f32], unloaded_stress: f32) -> Result<f32, String> {
    if contributions.len() % 2 != 0 {
        return Err("Create stress snapshot must contain impact/speed pairs".into());
    }
    let count = contributions.len() / 2;
    if count > MAX_STRESS_CONTRIBUTIONS {
        return Err(format!(
            "Create stress snapshot has {count} contributors, maximum is {MAX_STRESS_CONTRIBUTIONS}"
        ));
    }
    let mut present_stress = 0.0_f32;
    for pair in contributions.chunks_exact(2) {
        present_stress += pair[0] * pair[1].abs();
    }
    Ok(present_stress + unloaded_stress)
}

#[cfg(test)]
mod tests {
    use super::{calculate_stress, MAX_STRESS_CONTRIBUTIONS};

    #[test]
    fn ordered_reduction_matches_create_float_operations() {
        let contributions = [1.25_f32, -4.0_f32, 3.5_f32, 2.0_f32, 0.125_f32, -16.0_f32];
        let mut expected = 0.0_f32;
        for pair in contributions.chunks_exact(2) {
            expected += pair[0] * pair[1].abs();
        }
        expected += 7.75_f32;
        let actual = calculate_stress(&contributions, 7.75_f32).unwrap();
        assert_eq!(actual.to_bits(), expected.to_bits());
    }

    #[test]
    fn empty_snapshot_returns_unloaded_stress() {
        assert_eq!(calculate_stress(&[], 3.5).unwrap(), 3.5);
    }

    #[test]
    fn malformed_or_oversized_snapshots_are_rejected() {
        assert!(calculate_stress(&[1.0], 0.0).unwrap_err().contains("pairs"));
        let oversized = vec![1.0_f32; (MAX_STRESS_CONTRIBUTIONS + 1) * 2];
        assert!(calculate_stress(&oversized, 0.0)
            .unwrap_err()
            .contains("maximum"));
    }

    #[test]
    fn non_finite_inputs_keep_java_float_classification() {
        assert!(calculate_stress(&[f32::NAN, 1.0], 0.0).unwrap().is_nan());
        assert_eq!(
            calculate_stress(&[2.0, f32::INFINITY], 3.0),
            Ok(f32::INFINITY)
        );
        assert!(calculate_stress(&[], f32::NAN).unwrap().is_nan());
    }

    #[test]
    fn signed_zero_and_infinity_match_java_raw_bits() {
        assert_eq!(
            calculate_stress(&[2.0, 0.0], 0.0).unwrap().to_bits(),
            0.0_f32.to_bits()
        );
        assert_eq!(
            calculate_stress(&[2.0, -0.0], 0.0).unwrap().to_bits(),
            0.0_f32.to_bits()
        );
        assert_eq!(
            calculate_stress(&[2.0, f32::NEG_INFINITY], 3.0)
                .unwrap()
                .to_bits(),
            f32::INFINITY.to_bits()
        );
    }

    #[test]
    fn negative_payload_nan_speed_and_unloaded_stress_remain_nan() {
        let negative_payload_nan = f32::from_bits(0xffc0_1234);
        let speed_result = calculate_stress(&[2.0, negative_payload_nan], 0.0).unwrap();
        assert!(speed_result.is_nan());

        let negative_unloaded_nan = f32::from_bits(0xffc0_5678);
        let unloaded_result = calculate_stress(&[], negative_unloaded_nan).unwrap();
        assert!(unloaded_result.is_nan());
    }
}

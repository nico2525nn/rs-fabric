use std::sync::OnceLock;

const MAXIMUM_REQUIREMENT_SUBJECT_BYTES: usize = 256;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RuntimeRequirementKind {
    UnplannedClassDefinition,
    ClassRetransformation,
    UnknownThread,
    ObserverCapacityExceeded,
    ObserverFailure,
}

impl RuntimeRequirementKind {
    pub fn parse(value: &str) -> Self {
        match value {
            "unplanned-class-definition" => Self::UnplannedClassDefinition,
            "class-retransformation" => Self::ClassRetransformation,
            "unknown-thread" => Self::UnknownThread,
            "observer-capacity-exceeded" => Self::ObserverCapacityExceeded,
            _ => Self::ObserverFailure,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::UnplannedClassDefinition => "unplanned-class-definition",
            Self::ClassRetransformation => "class-retransformation",
            Self::UnknownThread => "unknown-thread",
            Self::ObserverCapacityExceeded => "observer-capacity-exceeded",
            Self::ObserverFailure => "observer-failure",
        }
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct RuntimeRequirement {
    pub kind: RuntimeRequirementKind,
    pub subject: String,
}

/// A monotonic, first-event-wins invalidation latch shared by observer callbacks
/// and the runtime supervisor. Requirements cannot be cleared after publication.
#[derive(Debug, Default)]
pub struct RuntimeGuard {
    requirement: OnceLock<RuntimeRequirement>,
}

impl RuntimeGuard {
    /// Records the first requirement and permanently closes Java event dispatch.
    pub fn invalidate(&self, kind: RuntimeRequirementKind, subject: &str) -> bool {
        let subject = bounded_subject(subject);
        self.requirement
            .set(RuntimeRequirement { kind, subject })
            .is_ok()
    }

    pub fn is_safe(&self) -> bool {
        self.requirement.get().is_none()
    }

    pub fn requirement(&self) -> Option<RuntimeRequirement> {
        self.requirement.get().cloned()
    }
}

fn bounded_subject(subject: &str) -> String {
    let mut bounded = String::with_capacity(subject.len().min(MAXIMUM_REQUIREMENT_SUBJECT_BYTES));
    for character in subject.chars() {
        if bounded.len() + character.len_utf8() > MAXIMUM_REQUIREMENT_SUBJECT_BYTES {
            break;
        }
        bounded.push(if character.is_control() {
            '?'
        } else {
            character
        });
    }
    if bounded.is_empty() {
        "unspecified".into()
    } else {
        bounded
    }
}

#[cfg(test)]
mod tests {
    use super::{RuntimeGuard, RuntimeRequirement, RuntimeRequirementKind};

    #[test]
    fn first_runtime_requirement_closes_the_gate_and_is_never_overwritten() {
        let guard = RuntimeGuard::default();
        assert!(guard.is_safe());
        assert!(guard.invalidate(RuntimeRequirementKind::UnknownThread, "mod-worker"));
        assert!(!guard.is_safe());
        assert!(!guard.invalidate(
            RuntimeRequirementKind::UnplannedClassDefinition,
            "late/GeneratedClass"
        ));
        assert_eq!(
            guard.requirement(),
            Some(RuntimeRequirement {
                kind: RuntimeRequirementKind::UnknownThread,
                subject: "mod-worker".into(),
            })
        );
    }

    #[test]
    fn unknown_observer_reasons_fail_closed_and_subjects_are_bounded() {
        assert_eq!(
            RuntimeRequirementKind::parse("unexpected"),
            RuntimeRequirementKind::ObserverFailure
        );
        assert_eq!(
            RuntimeRequirementKind::ObserverCapacityExceeded.as_str(),
            "observer-capacity-exceeded"
        );

        let guard = RuntimeGuard::default();
        let oversized = "雪".repeat(200);
        assert!(guard.invalidate(RuntimeRequirementKind::UnplannedClassDefinition, &oversized));
        let requirement = guard.requirement().unwrap();
        assert_eq!(requirement.subject.len(), 255);
        assert!(requirement
            .subject
            .is_char_boundary(requirement.subject.len()));
    }

    #[test]
    fn concurrent_invalidations_publish_exactly_one_complete_requirement() {
        use std::sync::Arc;
        use std::thread;

        let guard = Arc::new(RuntimeGuard::default());
        let writers = (0..16)
            .map(|index| {
                let guard = Arc::clone(&guard);
                thread::spawn(move || {
                    guard.invalidate(
                        RuntimeRequirementKind::UnplannedClassDefinition,
                        &format!("generated/Class{index}"),
                    )
                })
            })
            .collect::<Vec<_>>();
        let successful_writers = writers
            .into_iter()
            .map(|writer| writer.join().unwrap())
            .filter(|succeeded| *succeeded)
            .count();

        assert_eq!(successful_writers, 1);
        let requirement = guard.requirement().unwrap();
        assert!(requirement.subject.starts_with("generated/Class"));
        assert!(!guard.is_safe());
    }
}

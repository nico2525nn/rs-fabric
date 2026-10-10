use std::sync::{
    atomic::{AtomicBool, Ordering},
    Mutex,
};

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

/// A first-event-wins invalidation latch shared by JVMTI/JNI observer threads and the supervisor.
#[derive(Debug, Default)]
pub struct RuntimeGuard {
    invalidated: AtomicBool,
    requirement: Mutex<Option<RuntimeRequirement>>,
}

impl RuntimeGuard {
    /// Records one bounded event and permanently closes the Hybrid execution gate.
    pub fn invalidate(&self, requirement: RuntimeRequirement) -> bool {
        let Ok(mut first) = self.requirement.lock() else {
            self.invalidated.store(true, Ordering::Release);
            return false;
        };
        if first.is_some() {
            return false;
        }
        *first = Some(requirement);
        self.invalidated.store(true, Ordering::Release);
        true
    }

    pub fn is_safe(&self) -> bool {
        !self.invalidated.load(Ordering::Acquire)
    }

    pub fn requirement(&self) -> Option<RuntimeRequirement> {
        if !self.invalidated.load(Ordering::Acquire) {
            return None;
        }
        self.requirement
            .lock()
            .ok()
            .and_then(|first| first.clone())
            .or_else(|| {
                Some(RuntimeRequirement {
                    kind: RuntimeRequirementKind::ObserverFailure,
                    subject: "runtime guard state is unavailable".into(),
                })
            })
    }
}

#[cfg(test)]
mod tests {
    use super::{RuntimeGuard, RuntimeRequirement, RuntimeRequirementKind};

    #[test]
    fn first_runtime_requirement_closes_the_gate_and_is_never_overwritten() {
        let guard = RuntimeGuard::default();
        assert!(guard.is_safe());
        assert!(guard.invalidate(RuntimeRequirement {
            kind: RuntimeRequirementKind::UnknownThread,
            subject: "mod-worker".into(),
        }));
        assert!(!guard.is_safe());
        assert!(!guard.invalidate(RuntimeRequirement {
            kind: RuntimeRequirementKind::UnplannedClassDefinition,
            subject: "late/GeneratedClass".into(),
        }));
        assert_eq!(
            guard.requirement(),
            Some(RuntimeRequirement {
                kind: RuntimeRequirementKind::UnknownThread,
                subject: "mod-worker".into(),
            })
        );
    }

    #[test]
    fn unknown_observer_reason_fails_closed() {
        assert_eq!(
            RuntimeRequirementKind::parse("unexpected"),
            RuntimeRequirementKind::ObserverFailure
        );
        assert_eq!(
            RuntimeRequirementKind::ObserverCapacityExceeded.as_str(),
            "observer-capacity-exceeded"
        );
    }
}

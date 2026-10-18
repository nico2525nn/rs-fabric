use std::collections::HashMap;

#[derive(Clone, Debug, Eq, Hash, Ord, PartialEq, PartialOrd)]
pub struct TypeKey {
    registry: String,
    id: String,
}

impl TypeKey {
    pub fn parse(registry: &str, id: &str) -> Result<Self, String> {
        Ok(Self {
            registry: parse_identifier(registry)
                .ok_or_else(|| format!("invalid Minecraft registry key {registry:?}"))?,
            id: parse_identifier(id)
                .ok_or_else(|| format!("invalid Minecraft type identifier {id:?}"))?,
        })
    }

    pub fn registry(&self) -> &str {
        &self.registry
    }

    pub fn id(&self) -> &str {
        &self.id
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum OwnershipDecision {
    Unclassified,
    JavaOwned,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct JavaOwnedType {
    runtime_class: String,
    contamination_mask: u32,
    observed_instances: u64,
}

/// Exact registry type declarations received from the active Fabric runtime.
/// Unknown keys deliberately stay unclassified; they are never inferred to be Rust-owned.
#[derive(Default)]
pub struct TypeOwnershipRegistry {
    java_owned: HashMap<TypeKey, JavaOwnedType>,
}

impl TypeOwnershipRegistry {
    pub fn registration_count(&self) -> usize {
        self.java_owned.len()
    }

    pub fn register_java_owned(
        &mut self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<(), String> {
        self.register_java_owned_with_mask(registry, id, runtime_class, 1)
    }

    pub fn register_java_owned_with_mask(
        &mut self,
        registry: &str,
        id: &str,
        runtime_class: &str,
        contamination_mask: u32,
    ) -> Result<(), String> {
        let key = TypeKey::parse(registry, id)?;
        if !valid_java_class_name(runtime_class) {
            return Err(format!("invalid Java runtime class name {runtime_class:?}"));
        }
        if contamination_mask == 0 {
            return Err("Java-owned type needs at least one contamination domain bit".into());
        }

        if let Some(existing) = self.java_owned.get(&key) {
            if existing.runtime_class == runtime_class
                && existing.contamination_mask == contamination_mask
            {
                return Err(format!(
                    "duplicate Java-owned type declaration for {} in {}",
                    key.id, key.registry
                ));
            }
            return Err(format!(
                "conflicting Java-owned type declaration for {} in {}",
                key.id, key.registry
            ));
        }

        self.java_owned.insert(
            key,
            JavaOwnedType {
                runtime_class: runtime_class.to_owned(),
                contamination_mask,
                observed_instances: 0,
            },
        );
        Ok(())
    }

    pub fn classify(&self, registry: &str, id: &str) -> OwnershipDecision {
        let Ok(key) = TypeKey::parse(registry, id) else {
            return OwnershipDecision::Unclassified;
        };
        self.classify_key(&key)
    }

    pub fn classify_key(&self, key: &TypeKey) -> OwnershipDecision {
        if self.java_owned.contains_key(key) {
            OwnershipDecision::JavaOwned
        } else {
            OwnershipDecision::Unclassified
        }
    }

    pub fn contamination_mask(&self, registry: &str, id: &str) -> Option<u32> {
        let key = TypeKey::parse(registry, id).ok()?;
        self.java_owned
            .get(&key)
            .map(|entry| entry.contamination_mask)
    }

    /// Validate a live JNI object's actual class without retaining its reference.
    pub fn observe_java_instance(
        &mut self,
        registry: &str,
        id: &str,
        runtime_class: &str,
    ) -> Result<OwnershipDecision, String> {
        let registry = parse_identifier(registry)
            .ok_or_else(|| format!("invalid Minecraft registry key {registry:?}"))?;
        let id = parse_identifier(id)
            .ok_or_else(|| format!("invalid Minecraft type identifier {id:?}"))?;
        let key = TypeKey { registry, id };
        let entry = self.java_owned.get_mut(&key).ok_or_else(|| {
            format!(
                "live Java instance has no exact Java-owned type declaration: {} in {}",
                key.id, key.registry
            )
        })?;
        if entry.runtime_class != runtime_class {
            return Err(format!(
                "Java-owned type {} in {} produced {}, expected {}",
                key.id, key.registry, runtime_class, entry.runtime_class
            ));
        }
        entry.observed_instances = entry
            .observed_instances
            .checked_add(1)
            .ok_or_else(|| "Java-owned instance observation counter overflowed".to_string())?;
        Ok(OwnershipDecision::JavaOwned)
    }

    pub fn observed_instance_count(&self, registry: &str, id: &str) -> u64 {
        let (Some(registry), Some(id)) = (parse_identifier(registry), parse_identifier(id)) else {
            return 0;
        };
        self.java_owned
            .get(&TypeKey { registry, id })
            .map(|entry| entry.observed_instances)
            .unwrap_or(0)
    }
}

pub(crate) fn parse_identifier(value: &str) -> Option<String> {
    let (namespace, path) = value.split_once(':')?;
    if namespace.is_empty()
        || path.is_empty()
        || path.contains(':')
        || !namespace.bytes().all(|byte| {
            byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_.-".contains(&byte)
        })
        || !path.bytes().all(|byte| {
            byte.is_ascii_lowercase() || byte.is_ascii_digit() || b"_./-".contains(&byte)
        })
        || path.starts_with('/')
        || path.ends_with('/')
        || path
            .split('/')
            .any(|segment| segment.is_empty() || segment == "." || segment == "..")
    {
        return None;
    }
    Some(value.to_owned())
}

fn valid_java_class_name(value: &str) -> bool {
    !value.is_empty()
        && value.split('.').all(|component| {
            let mut bytes = component.bytes();
            bytes
                .next()
                .is_some_and(|first| first.is_ascii_alphabetic() || b"_$".contains(&first))
                && bytes.all(|byte| byte.is_ascii_alphanumeric() || b"_$".contains(&byte))
        })
}

#[cfg(test)]
mod tests {
    use super::{OwnershipDecision, TypeOwnershipRegistry};

    const REGISTRY: &str = "minecraft:block_entity_type";
    const CUSTOM_TYPE: &str = "rsfabric:ownership_probe";
    const CUSTOM_CLASS: &str = "dev.rsfabric.phase5.Phase5ProbeBlockEntity";

    fn registry_with_probe() -> TypeOwnershipRegistry {
        let mut registry = TypeOwnershipRegistry::default();
        registry
            .register_java_owned(REGISTRY, CUSTOM_TYPE, CUSTOM_CLASS)
            .unwrap();
        registry
    }

    #[test]
    fn only_the_exact_declared_registry_type_is_java_owned() {
        let registry = registry_with_probe();
        assert_eq!(
            registry.classify(REGISTRY, CUSTOM_TYPE),
            OwnershipDecision::JavaOwned
        );
        assert_eq!(
            registry.classify(REGISTRY, "minecraft:furnace"),
            OwnershipDecision::Unclassified
        );
        assert_eq!(
            registry.classify(REGISTRY, "minecraft:chest"),
            OwnershipDecision::Unclassified
        );
        assert_eq!(
            registry.classify("minecraft:block", CUSTOM_TYPE),
            OwnershipDecision::Unclassified
        );
        assert_eq!(
            registry.classify("invalid", CUSTOM_TYPE),
            OwnershipDecision::Unclassified
        );
    }

    #[test]
    fn duplicate_and_conflicting_declarations_fail_closed() {
        let mut registry = registry_with_probe();
        assert!(registry
            .register_java_owned(REGISTRY, CUSTOM_TYPE, CUSTOM_CLASS)
            .unwrap_err()
            .contains("duplicate"));
        assert!(registry
            .register_java_owned(REGISTRY, CUSTOM_TYPE, "other.ProbeBlockEntity")
            .unwrap_err()
            .contains("conflicting"));
        assert_eq!(
            registry.classify(REGISTRY, CUSTOM_TYPE),
            OwnershipDecision::JavaOwned
        );
    }

    #[test]
    fn domain_mask_is_bound_to_the_exact_type_declaration() {
        let mut registry = TypeOwnershipRegistry::default();
        registry
            .register_java_owned_with_mask(REGISTRY, CUSTOM_TYPE, CUSTOM_CLASS, 3)
            .unwrap();
        assert_eq!(registry.contamination_mask(REGISTRY, CUSTOM_TYPE), Some(3));
        assert_eq!(
            registry.contamination_mask(REGISTRY, "minecraft:furnace"),
            None
        );
        assert!(registry
            .register_java_owned_with_mask(REGISTRY, CUSTOM_TYPE, CUSTOM_CLASS, 3)
            .unwrap_err()
            .contains("duplicate"));
        assert!(registry
            .register_java_owned_with_mask(REGISTRY, CUSTOM_TYPE, CUSTOM_CLASS, 1)
            .unwrap_err()
            .contains("conflicting"));
    }

    #[test]
    fn invalid_registry_type_and_class_names_are_rejected() {
        let mut registry = TypeOwnershipRegistry::default();
        for (registry_key, id, class_name) in [
            ("minecraft:block_entity_type", "rsfabric:", CUSTOM_CLASS),
            (
                "minecraft:block_entity_type:extra",
                CUSTOM_TYPE,
                CUSTOM_CLASS,
            ),
            (
                "minecraft:block_entity_type",
                "RSFabric:probe",
                CUSTOM_CLASS,
            ),
            ("minecraft:block_entity_type", CUSTOM_TYPE, "[Lbad;"),
        ] {
            assert!(registry
                .register_java_owned(registry_key, id, class_name)
                .is_err());
        }
        assert_eq!(
            registry.classify(REGISTRY, CUSTOM_TYPE),
            OwnershipDecision::Unclassified
        );
    }

    #[test]
    fn live_instance_must_match_the_registered_class() {
        let mut registry = registry_with_probe();
        assert!(registry
            .observe_java_instance(REGISTRY, CUSTOM_TYPE, "other.BlockEntity")
            .is_err());
        assert_eq!(registry.observed_instance_count(REGISTRY, CUSTOM_TYPE), 0);
        assert_eq!(
            registry
                .observe_java_instance(REGISTRY, CUSTOM_TYPE, CUSTOM_CLASS)
                .unwrap(),
            OwnershipDecision::JavaOwned
        );
        assert_eq!(registry.observed_instance_count(REGISTRY, CUSTOM_TYPE), 1);
        assert!(registry
            .observe_java_instance(REGISTRY, "minecraft:furnace", CUSTOM_CLASS)
            .is_err());
    }
}

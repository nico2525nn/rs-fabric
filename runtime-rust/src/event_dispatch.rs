use bevy_ecs::prelude::Resource;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum DispatchMode {
    #[default]
    Native,
    Hybrid,
    Quiescing,
}

/// Tracks whether any Fabric listener has activated Rust-originated Java dispatch.
/// A zero interest bit stays entirely on the native tick path.
#[derive(Debug, Default, Resource)]
pub struct GuardedEventDispatcher {
    mode: DispatchMode,
    generation: u64,
    last_runtime_tick: u64,
    native_ticks: u64,
    hybrid_ticks: u64,
}

impl GuardedEventDispatcher {
    pub fn quiesce(&mut self) {
        self.mode = DispatchMode::Quiescing;
    }

    pub fn observe_interest(&mut self, listener_interest: u64) {
        if listener_interest > 0 && self.mode == DispatchMode::Native {
            self.mode = DispatchMode::Hybrid;
            self.generation = self.generation.saturating_add(1);
        }
    }

    pub fn advance_to(&mut self, runtime_tick: u64) {
        let steps = runtime_tick.saturating_sub(self.last_runtime_tick);
        match self.mode {
            DispatchMode::Native => {
                self.native_ticks = self.native_ticks.saturating_add(steps);
            }
            DispatchMode::Hybrid => {
                self.hybrid_ticks = self.hybrid_ticks.saturating_add(steps);
            }
            DispatchMode::Quiescing => {}
        }
        self.last_runtime_tick = runtime_tick;
    }

    pub fn mode(&self) -> DispatchMode {
        self.mode
    }

    pub fn generation(&self) -> u64 {
        self.generation
    }

    pub fn native_ticks(&self) -> u64 {
        self.native_ticks
    }

    pub fn hybrid_ticks(&self) -> u64 {
        self.hybrid_ticks
    }

    pub fn last_runtime_tick(&self) -> u64 {
        self.last_runtime_tick
    }
}

#[cfg(test)]
mod tests {
    use super::{DispatchMode, GuardedEventDispatcher};

    #[test]
    fn no_listener_preserves_the_native_tick_fast_path() {
        let mut dispatcher = GuardedEventDispatcher::default();
        dispatcher.advance_to(80);
        dispatcher.observe_interest(0);
        dispatcher.advance_to(81);

        assert_eq!(dispatcher.mode(), DispatchMode::Native);
        assert_eq!(dispatcher.generation(), 0);
        assert_eq!(dispatcher.native_ticks(), 81);
        assert_eq!(dispatcher.hybrid_ticks(), 0);
    }

    #[test]
    fn first_successful_dispatch_promotes_only_the_next_tick_boundary() {
        let mut dispatcher = GuardedEventDispatcher::default();
        dispatcher.advance_to(40);

        // The first Java event runs against the current Native tick.
        assert_eq!(dispatcher.mode(), DispatchMode::Native);
        assert_eq!(dispatcher.native_ticks(), 40);

        // Runtime code records listener interest only after that event succeeds.
        dispatcher.observe_interest(1);
        assert_eq!(dispatcher.mode(), DispatchMode::Hybrid);
        assert_eq!(dispatcher.generation(), 1);

        dispatcher.advance_to(41);
        dispatcher.observe_interest(2);
        dispatcher.advance_to(42);

        assert_eq!(dispatcher.mode(), DispatchMode::Hybrid);
        assert_eq!(dispatcher.generation(), 1);
        assert_eq!(dispatcher.native_ticks(), 40);
        assert_eq!(dispatcher.hybrid_ticks(), 2);
    }
}

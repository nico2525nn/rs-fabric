use std::time::{Duration, Instant};

use valence::prelude::{Event, EventWriter, ResMut, Resource};

const TICK_NANOS: u128 = 50_000_000;

#[derive(Event, Clone, Copy, Debug, PartialEq, Eq)]
pub struct RuntimeTick(pub u64);

#[derive(Resource, Debug)]
pub struct FixedTickClock {
    last_update: Instant,
    remainder: Duration,
    tick: u64,
}

impl Default for FixedTickClock {
    fn default() -> Self {
        Self {
            last_update: Instant::now(),
            remainder: Duration::ZERO,
            tick: 0,
        }
    }
}

impl FixedTickClock {
    pub fn tick(&self) -> u64 {
        self.tick
    }

    fn advance_by(&mut self, elapsed: Duration) -> u64 {
        let total_nanos = self.remainder.as_nanos().saturating_add(elapsed.as_nanos());
        let steps = total_nanos / TICK_NANOS;
        let steps_u64 = u64::try_from(steps).unwrap_or(u64::MAX);
        let remainder_nanos = total_nanos - steps * TICK_NANOS;

        self.tick = self.tick.saturating_add(steps_u64);
        self.remainder = Duration::from_nanos(remainder_nanos as u64);
        steps_u64
    }

    fn update(&mut self, now: Instant) -> u64 {
        let elapsed = now.saturating_duration_since(self.last_update);
        self.last_update = now;
        self.advance_by(elapsed)
    }
}

pub fn advance_runtime_tick(
    mut clock: ResMut<FixedTickClock>,
    mut ticks: EventWriter<RuntimeTick>,
) {
    let previous = clock.tick();
    let steps = clock.update(Instant::now());
    for offset in 0..steps {
        ticks.send(RuntimeTick(
            previous.saturating_add(offset).saturating_add(1),
        ));
    }

    if clock.tick() / 20 > previous / 20 {
        log::info!("runtime basic tick {}", clock.tick());
    }
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use super::FixedTickClock;

    #[test]
    fn tick_clock_emits_one_tick_per_fifty_milliseconds() {
        let mut clock = FixedTickClock::default();

        assert_eq!(clock.advance_by(Duration::from_millis(49)), 0);
        assert_eq!(clock.advance_by(Duration::from_millis(1)), 1);
        assert_eq!(clock.advance_by(Duration::from_millis(175)), 3);
        assert_eq!(clock.tick(), 4);
    }

    #[test]
    fn tick_clock_keeps_fractional_time_between_updates() {
        let mut clock = FixedTickClock::default();

        assert_eq!(clock.advance_by(Duration::from_millis(25)), 0);
        assert_eq!(clock.advance_by(Duration::from_millis(25)), 1);
        assert_eq!(clock.advance_by(Duration::from_millis(25)), 0);
        assert_eq!(clock.advance_by(Duration::from_millis(25)), 1);
    }
}

# M3 mutation persistence progress r1 — 2026-10-24 (historical initial checkpoint)
> Historical checkpoint for source commit `1486ec08b90d0d3e10c687175aafe95155186d86`; superseded by `m3-production-mutation-progress-r2.md` and the current exact-head evidence in `VERIFICATION.md`. Its test totals and “no live cross-target restart yet” statements describe only that earlier checkpoint.

- Private Draft PR: [#177](https://github.com/nico2525nn/rs-fabric/pull/177)
- Base `main`: `fea8a68382cbe8490947a6ef5d279768ff307abc`
- Product source: `1486ec08b90d0d3e10c687175aafe95155186d86` / tree `187d3516dc24922981dfa8536c516861ec5c625d`
- Worktree: `/home/nico/dev/rs-fabric-m3-production-mutation`
- `PLAN.md` remains unchanged.

## Verified

- Clean Gradle test/build: 329 tests / 51 suites, zero failures, errors, or skips.
- Python phase-4: 115 passed.
- Real Minecraft/Fabric: player-action rollback crash recovery, queued serializer-write discard, completed-region-write promotion, and region-directory force-failure/restart recovery all reached their expected completion markers.
- Test commands, environment, raw-log byte counts and SHA-256 values are in `docs/goal/evidence/m3-production-mutation-final.json` and `docs/goal/VERIFICATION.md`.
- No Actions workflow was manually dispatched. The repository automatically started `phase4-smoke-selection` twice for the PR path filter; both runs failed with zero steps and no retrievable diagnostic, so no hosted test ran. All actual verification is local. Caches, logs and `TMPDIR` are on local storage under `/home/nico/dev` or `/home/nico/.cache`; the old external volume was not used.

## Scope limit

This remains an opt-in Java persistence-participant fixture; Java still performs physical region writes. The live restart scenarios cover one controlled Overworld target at a time. Different-target admission and journal recovery have unit/serialized-state coverage, but no separate live cross-target restart yet. This does not complete M3 or any M4–M12 acceptance condition.

## Next actions

1. Update PR #177 with this verification ledger and machine-readable evidence.
2. Request independent strict review of the final pushed PR head.
3. Fix every actionable finding and rerun the affected local gates before considering merge; keep the Goal active through M12.

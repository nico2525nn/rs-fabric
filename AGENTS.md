# Agent rules

This repository is public. Everything you commit, push, or write in a PR, issue or comment is world-readable and stays in history.

## Never publish

- Personal email addresses. Commit only as `173241093+nico2525nn@users.noreply.github.com`; check `git config user.email` before committing.
- Secrets of any kind: tokens, keys, passwords, cookies, session IDs, Minecraft account data. If one appears in a file or log, stop and report it. Do not commit it, even redacted later.
- Absolute home paths (`/home/<user>/...`, `/run/media/<user>/...`). Code uses `Path.home()`, `$HOME`, or a CLI option; docs use `~/...` or repo-relative paths; test fixtures use `/home/user/...`.
- Host details beyond what a result needs: hostnames, LAN IPs, MAC addresses, serial numbers.
- Mojang or other third-party binaries (Minecraft jars, assets, worlds from other people). Only this project's own build outputs may be committed as evidence.

## Before you push

Run this on the diff you are about to push. It must print nothing:

```
git diff origin/main... | grep -nE '^\+.*(/home/[a-z]|/run/media/[a-z]|@gmail\.com|gh[pousr]_[A-Za-z0-9]{30}|github_pat_|BEGIN [A-Z ]*PRIVATE KEY)' | grep -vE '/(home|run/media)/user/'
```

Retained evidence logs (`docs/goal/evidence/`, `docs/goal/swarm/*-evidence/`) must be scrubbed the same way before they are hashed and committed, because a hash pins the file and it cannot be cleaned afterwards.

## History

Commit hashes before 2026-12-10 were rewritten to remove a personal email. `docs/goal/history-rewrite-2026-12-10.tsv` maps each old hash to its new one; older hashes in docs and evidence are old hashes.

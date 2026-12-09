Fresh-world spawn preparation, ordinary hybrid profile (--m3-hybrid-server <dir> 1 --offline-loopback), no world directory,
default world type, same jars and pins as the head. The process is stopped after "Done (".

pre-fix-dd51723e-result.json  source dd51723e (before the lookup fix)
  Done reached; spawn preparation 0% to 98%; 10,592 DIRECT_CHUNK_BLOCK_WRITE_REFUSED lines (REFUSE_UNVERIFIABLE, on_server_thread=false,
  before the state registered); the server stopped with exit 1 (fail-closed; "direct-chunk-write-tracked-state-unverifiable").

fix-9b10cb9d-result.json      source 9b10cb9d (admit an unregistered off-thread lookup only when no participant file exists)
  Done reached (27.7 s); spawn preparation 0% to 95%; zero refusals; tick gate lines 3; exit 0.

final-5b9c64ab-result.json    source 5b9c64ab (merged head, rebased onto main 748ecda6)
  Done reached (14.649 s); spawn preparation 0% to 97%; zero refusals; tick gate lines 3; exit 0; no panics.

final-7d51befa-result.json    source 7d51befa (head after the rebase onto main 3bb99bfe6, #482)
  Done reached (15.4 s); spawn preparation 0% to 95%; zero refusals; tick gate lines 3; exit 0; no panics.
  Run on fresh-template (no world directory, level-name rs-fresh-spawn-world).

final-213f4ef5-result.json    source 213f4ef5 (head of the #469 follow-up: shutdown recursion, owner-keyed refusals, pins re-derived)
  Done reached (17.8 s); spawn preparation reached 95%; zero refusals; tick gate lines 3; exit 0; no panics.
  Run on fresh-template (no world directory, level-name rs-fresh-spawn-world).

Raw logs (not in git): runs/W04B/evidence-fresh-spawn/<run>/server.log (hashes in ../RAW_LOG_MANIFEST.txt).
